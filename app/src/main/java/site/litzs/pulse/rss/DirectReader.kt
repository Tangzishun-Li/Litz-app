package site.litzs.pulse.rss

import android.content.Context
import java.util.concurrent.CancellationException
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import site.litzs.pulse.data.*

internal enum class ReaderService(val title: String) {
    Fresh("FreshRSS"), Local("本地"), Google("Google Reader"), Fever("Fever"),
}

internal fun serviceRoot(address: String): String {
    val value = address.trim()
    require(value.length in 9..2048 && value.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
    val root = requireNotNull(value.toHttpUrlOrNull())
    require(root.isHttps && root.username.isEmpty() && root.password.isEmpty())
    require(root.query == null && root.fragment == null)
    return root.toString().trimEnd('/')
}

internal fun freshEndpoint(address: String) =
    serviceRoot(address).removeSuffix("/api/greader.php") + "/api/greader.php"

internal class ReaderLogin(
    val endpoint: String, val user: String, val auth: String,
    val service: ReaderService = ReaderService.Fresh,
) {
    init {
        require(when (service) {
            ReaderService.Fresh -> endpoint == freshEndpoint(endpoint)
            ReaderService.Local -> endpoint == "device" && auth == "local"
            else -> endpoint == serviceRoot(endpoint)
        })
        require(user.length in 1..256 && user.none(Char::isISOControl))
        require(auth.length in 1..4096 && auth.all { it in '!'..'~' })
    }
    val id = readerScope(if (service == ReaderService.Fresh) "direct" else service.name, endpoint, user)
    override fun toString() = "ReaderLogin(private)"
}

internal data class ReaderAccounts(val direct: List<ReaderLogin> = emptyList(), val selected: String? = null) {
    val login get() = direct.firstOrNull { it.id == selected }
    init {
        require(direct.size <= 8 && direct.distinctBy { it.id }.size == direct.size)
        require(selected == null || login != null)
    }
    fun withLogin(value: ReaderLogin) = ReaderAccounts(listOf(value) + direct.filterNot { it.id == value.id }, value.id)
    fun without(id: String) = ReaderAccounts(direct.filterNot { it.id == id }, selected?.takeUnless { it == id })

    fun save(c: Context, ticket: Long) {
        val rows = JSONArray()
        for (entry in direct) rows.put(JSONObject().put("api", entry.endpoint)
            .put("user", entry.user).put("auth", entry.auth).put("service", entry.service.name))
        val value = JSONObject().put("selected", selected).put("accounts", rows).toString()
        synchronized(RssRequests) {
            if (!RssRequests.reading.active(c, ticket)) throw CancellationException("RSS 连接已变化")
            LocalSecret(c, VAULT).save(value.takeIf { direct.isNotEmpty() })
            ReaderSchedule.changed(c, selected)
        }
    }

    companion object {
        private const val VAULT = "rss-read-you-v1"
        fun load(c: Context): ReaderAccounts {
            val json = LocalSecret(c, VAULT).load()?.let(::JSONObject) ?: return ReaderAccounts()
            val rows = json.getJSONArray("accounts")
            return ReaderAccounts(List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                ReaderLogin(row.getString("api"), row.getString("user"), row.getString("auth"),
                    ReaderService.valueOf(row.optString("service", ReaderService.Fresh.name)))
            }, json.opt("selected") as? String)
        }
    }
}

internal class DirectReader(
    private val login: ReaderLogin,
    private val active: () -> Boolean,
    private val exchange: suspend (Request) -> String,
) : ReaderRemote, ReaderSubscriptions {
    init { require(login.service == ReaderService.Fresh || login.service == ReaderService.Google) }
    override val account = login.id
    val companionApi = if (login.service == ReaderService.Fresh) ReaderCompanion(login, exchange) else null
    override val writable = true
    override val editable = true
    private var streams = emptyMap<Long, ReaderSource>()
    override fun validCursor(cursor: String) = if (login.service == ReaderService.Google)
        cursor.length in 1..512 && cursor.none(Char::isISOControl) else super.validCursor(cursor)
    override fun current() = active()

    private suspend fun call(path: String, form: FormBody? = null): String {
        if (!current()) throw CancellationException("已离开账号")
        val request = Request.Builder().url(login.endpoint + "/reader/api/0/" + path)
            .header("Authorization", "GoogleLogin auth=" + login.auth)
        if (form != null) request.post(form)
        val result = exchange(request.build())
        if (!current()) throw CancellationException("已离开账号")
        return result
    }

    private fun streamId(stream: String): Long {
        require(stream.startsWith("feed/") && stream.length in 6..2100 && stream.none(Char::isISOControl))
        return if (stream.matches(Regex("feed/[1-9][0-9]{0,12}"))) stream.substringAfter('/').toLong()
            else {
                require(login.service == ReaderService.Google)
                sourceId(account, stream)
            }
    }

    override suspend fun sources(): List<ReaderSource> {
        val subscriptions = JSONObject(call("subscription/list?output=json")).getJSONArray("subscriptions")
        val sources = List(subscriptions.length()) { i ->
            val row = subscriptions.getJSONObject(i)
            val stream = row.getString("id")
            val title = row.optString("title").take(256).ifBlank { "未命名" }
            val cat = row.optJSONArray("categories")?.optJSONObject(0)
            val label = cat?.optString("label").orEmpty().take(256)
            val address = row.optString("url").ifBlank { stream.removePrefix("feed/") }
            ReaderSource(title, httpsSource(address), label.takeUnless { it == "Uncategorized" }.orEmpty(),
                id = streamId(stream), stream = stream, category = cat?.optString("id").orEmpty(),
                sourceIcon = ReaderWeb.icon(row.optString("iconUrl"), row.optString("htmlUrl"), login.endpoint))
        }
        check(sources.distinctBy { it.id }.size == sources.size)
        streams = sources.associateBy { it.id }
        return sources
    }

    override suspend fun directory(): RssSnapshot {
        val folders = linkedMapOf<Long, FeedCategory>()
        val feeds = sources().map { source ->
            val label = source.folder.ifBlank { "Uncategorized" }
            val folder = readerScope("category", account, label).take(12).toLong(16) + 1
            val name = if (label == "Uncategorized") "未分类" else label
            check(folders.getOrPut(folder) { FeedCategory(folder, name) }.title == name)
            Feed(source.id, source.title, "", 0, false, folder, kind = Kind.guess(source.title, source.address).code)
        }
        check(feeds.distinctBy { it.id }.size == feeds.size)
        return RssSnapshot(folders.values.toList(), feeds, System.currentTimeMillis() / 1000)
    }

    override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch {
        val stream = query.feed?.let {
            val raw = streams.getValue(it).stream
            if (raw == "feed/" + it) raw else "feed/" + android.net.Uri.encode(raw.removePrefix("feed/"))
        } ?: "user/-/state/com.google/reading-list"
        val path = buildString {
            append("stream/contents/").append(stream).append("?output=json&n=").append(query.limit)
            query.cursor?.let { require(validCursor(it)); append("&c=").append(android.net.Uri.encode(it)) }
            if (query.unreadOnly) append("&xt=user/-/state/com.google/read")
            if (query.starredOnly) append("&it=user/-/state/com.google/starred")
        }
        val json = JSONObject(call(path))
        val raw = json.getJSONArray("items")
        check(raw.length() <= query.limit)
        val allowed = directory.feeds.mapTo(hashSetOf()) { it.id }
        val rows = buildList {
            for (i in 0 until raw.length()) {
                val row = raw.getJSONObject(i)
                val feed = streamId(row.getJSONObject("origin").getString("streamId"))
                if (feed !in allowed) continue
                check(query.feed == null || query.feed == feed)
                val entry = readArticle(row, feed).copy(sourceIcon = streams[feed]?.sourceIcon)
                if (query.unreadOnly && !entry.unread || query.starredOnly && !entry.starred) continue
                add(entry)
            }
        }
        return RssBatch(rows, json.opt("continuation") as? String)
    }

    suspend fun bodies(rows: List<ArticleTarget>): List<RssEntry> {
        require(rows.size in 1..12)
        val form = FormBody.Builder().apply { rows.forEach { add("i", it.id) } }.build()
        val items = JSONObject(call("stream/items/contents?output=json", form)).getJSONArray("items")
        val verified = rows.associate { it.id to it.feed }
        return List(items.length()) { i ->
            val row = items.getJSONObject(i)
            val feed = streamId(row.getJSONObject("origin").getString("streamId"))
            check(verified[row.getString("id")] == feed && feed in streams)
            readArticle(row, feed)
        }.distinctBy { it.id }
    }

    override suspend fun submit(batch: FlagBatch): Set<String> {
        fun form() = FormBody.Builder().apply { batch.targets.forEach { add("i", it.id) } }
        val subscribed = directory().feeds.mapTo(hashSetOf()) { it.id }
        if (batch.targets.any { it.feed !in subscribed }) throw PulseServiceError("原订阅已移除，标记留在本机")
        val entries = JSONObject(call("stream/items/contents?output=json", form().build())).getJSONArray("items")
        val verified = List(entries.length()) { i ->
            val row = entries.getJSONObject(i)
            ArticleTarget(row.get("id") as String, streamId(row.getJSONObject("origin").getString("streamId")))
        }
        if (verified.size != batch.targets.size || verified.toSet() != batch.targets.toSet())
            throw PulseServiceError("原文章或来源已变化，标记留在本机")
        val token = call("token").trim()
        check(token.isNotEmpty() && token.length <= 4096)
        val payload = form().add(if (batch.value) "a" else "r", "user/-/state/com.google/" + batch.field.wire)
            .add("T", token).build()
        if (call("edit-tag", payload).trim() != "OK") throw PulseServiceError("FreshRSS 未确认标记，可稍后重试")
        return batch.ids
    }

    private suspend fun subscription(action: String, stream: String, entry: ReaderSource?, from: String = "") {
        val token = call("token").trim()
        require(token.isNotEmpty() && token.length <= 4096)
        val form = FormBody.Builder().add("T", token).add("ac", action).add("s", stream)
        if (entry != null) {
            val name = entry.title.trim()
            val group = entry.folder.trim()
            require(name.length in 1..256 && group.length <= 256)
            form.add("t", name)
            if (group.isNotBlank()) form.add("a", "user/-/label/" + group)
            if (from.isNotBlank() && from != "user/-/label/" + group) form.add("r", from)
        }
        if (call("subscription/edit", form.build()).trim() != "OK")
            throw PulseServiceError("服务器没有确认订阅变更，请重新读取来源")
    }

    override suspend fun subscribe(rows: List<ReaderSource>) {
        val current = sources().mapTo(hashSetOf()) { it.address }
        for (row in rows) {
            require(row.address.isNotEmpty() && httpsSource(row.address) == row.address)
            if (current.add(row.address)) subscription("subscribe", "feed/" + row.address, row)
        }
    }

    override suspend fun edit(before: ReaderSource, after: ReaderSource?) {
        check(sources().singleOrNull { it.id == before.id } == before)
        require(after == null || (after.address == before.address && after.id == before.id))
        if (after == null) subscription("unsubscribe", before.stream, null)
        else subscription("edit", before.stream, after, before.category.takeIf { before.folder != after.folder }.orEmpty())
    }

    companion object {
        fun open(c: Context, login: ReaderLogin, ticket: Long): ReaderRemote {
            val active = { RssRequests.reading.active(c, ticket) }
            val send: suspend (Request) -> String = { RssRequests.direct(c, ticket, it) }
            return when (login.service) {
                ReaderService.Local -> DeviceReader(c, login, active) {
                    RssRequests.publisher(c, ticket, it.url.toString()).toString(Charsets.UTF_8)
                }
                ReaderService.Fever -> FeverReader(login, active, send)
                else -> DirectReader(login, active, send)
            }
        }

        suspend fun connect(
            address: String, name: String, password: String,
            active: () -> Boolean, exchange: suspend (Request) -> String, service: ReaderService = ReaderService.Fresh,
        ): ReaderLogin {
            val user = name.trim()
            if (service == ReaderService.Local) return ReaderLogin("device", user, "local", service)
            val root = if (service == ReaderService.Fresh) freshEndpoint(address) else serviceRoot(address)
            require(user.length in 1..256 && user.none(Char::isISOControl) && password.length in 1..4096)
            if (!active()) throw CancellationException("已退出登录")
            if (service == ReaderService.Fever) return FeverReader.connect(root, user, password, active, exchange)
            val form = FormBody.Builder().add("Email", user).add("Passwd", password).add("service", "reader").build()
            val result = exchange(Request.Builder().url(root + "/accounts/ClientLogin").post(form).build())
            val auth = result.lineSequence().firstOrNull { it.startsWith("Auth=") }?.substring(5)
                ?: throw PulseServiceError("未取得登录授权，请检查 API 开关、用户名和 API 密码")
            val login = ReaderLogin(root, user, auth, service)
            DirectReader(login, active, exchange).directory()
            return login
        }

        private fun readArticle(row: JSONObject, feed: Long): RssEntry {
            val id = row.get("id")
            check(id is String && id.validId())
            val states = row.optJSONArray("categories") ?: JSONArray()
            fun tagged(tag: String) = (0 until states.length()).any {
                states.optString(it).endsWith("/state/com.google/" + tag)
            }
            val summary = row.optJSONObject("summary")?.optString("content").orEmpty()
            val original = row.optJSONObject("content")?.optString("content").orEmpty()
            val link = row.optJSONArray("alternate")?.optJSONObject(0)?.optString("href").orEmpty()
            val excerpt = readerContent(summary, articleUrl(link))
            val article = if (original.isBlank() || original == summary) excerpt else readerContent(original, articleUrl(link))
            val body = if (article.summary.length > excerpt.summary.length ||
                article.summary.length == excerpt.summary.length && article.html.length > excerpt.html.length)
                article else excerpt
            val title = Jsoup.parseBodyFragment(row.optString("title").take(2048)).text().take(240)
            return RssEntry(id, feed, title.ifBlank { "无标题" }, articleUrl(link),
                row.optLong("published").takeIf { it in 1..253402300799L } ?: 0,
                body.summary, !tagged("read"), tagged("starred"),
                body.html, body.images.firstOrNull() ?: excerpt.images.firstOrNull() ?: article.images.firstOrNull()
                    ?: enclosureImage(row, articleUrl(link)),
                body.truncated, articleAuthor(row.opt("author") as? String))
        }
    }
}
