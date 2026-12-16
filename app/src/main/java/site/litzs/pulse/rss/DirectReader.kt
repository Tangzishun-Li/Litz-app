package site.litzs.pulse.rss

import android.content.Context
import java.util.concurrent.CancellationException
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.safety.Safelist
import site.litzs.pulse.data.*

internal fun freshEndpoint(address: String): String {
    val value = address.trim()
    require(value.length in 9..2048 && value.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
    val root = requireNotNull(value.toHttpUrlOrNull())
    require(root.isHttps && root.username.isEmpty() && root.password.isEmpty())
    require(root.query == null && root.fragment == null)
    return root.toString().trimEnd('/').removeSuffix("/api/greader.php") + "/api/greader.php"
}

internal class ReaderLogin(val endpoint: String, val user: String, val auth: String) {
    init {
        require(endpoint == freshEndpoint(endpoint))
        require(user.length in 1..256 && user.none(Char::isISOControl))
        require(auth.length in 1..4096 && auth.all { it in '!'..'~' })
    }
    val id = readerScope("direct", endpoint, user)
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
            .put("user", entry.user).put("auth", entry.auth))
        val value = JSONObject().put("selected", selected).put("accounts", rows).toString()
        synchronized(RssRequests) {
            if (!RssRequests.active(c, ticket)) throw CancellationException("RSS 连接已变化")
            LocalSecret(c, VAULT).save(value.takeIf { direct.isNotEmpty() })
        }
    }

    companion object {
        private const val VAULT = "rss-read-you-v1"
        fun load(c: Context): ReaderAccounts {
            val json = LocalSecret(c, VAULT).load()?.let(::JSONObject) ?: return ReaderAccounts()
            val rows = json.getJSONArray("accounts")
            return ReaderAccounts(List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                ReaderLogin(row.getString("api"), row.getString("user"), row.getString("auth"))
            }, json.opt("selected") as? String)
        }
    }
}

internal class DirectReader(
    private val login: ReaderLogin,
    private val active: () -> Boolean,
    private val exchange: suspend (Request) -> String,
) : ReaderRemote {
    override val account = login.id
    override val writable = true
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

    override suspend fun directory(): RssSnapshot {
        val subscriptions = JSONObject(call("subscription/list?output=json")).getJSONArray("subscriptions")
        val folders = linkedMapOf<Long, FeedCategory>()
        val feeds = List(subscriptions.length()) { i ->
            val row = subscriptions.getJSONObject(i)
            val feed = streamId(row.getString("id"))
            val title = row.optString("title").take(256).ifBlank { "未命名" }
            val label = row.optJSONArray("categories")?.optJSONObject(0)?.optString("label").orEmpty()
                .take(256).ifBlank { "Uncategorized" }
            val folder = readerScope("category", account, label).take(12).toLong(16) + 1
            val name = if (label == "Uncategorized") "未分类" else label
            check(folders.getOrPut(folder) { FeedCategory(folder, name) }.title == name)
            Feed(feed, title, "", 0, false, folder, kind = Kind.guess(title, row.optString("url")).code)
        }
        check(feeds.distinctBy { it.id }.size == feeds.size)
        return RssSnapshot(folders.values.toList(), feeds, System.currentTimeMillis() / 1000)
    }

    override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch {
        val stream = query.feed?.let { "feed/" + it } ?: "user/-/state/com.google/reading-list"
        val path = buildString {
            append("stream/contents/").append(stream).append("?output=json&n=").append(query.limit)
            query.cursor?.let { require(it.matches(Regex("[0-9]{1,64}"))); append("&c=").append(it) }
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
                val entry = readArticle(row, feed)
                if (query.unreadOnly && !entry.unread || query.starredOnly && !entry.starred) continue
                add(entry)
            }
        }
        return RssBatch(rows, json.opt("continuation") as? String)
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

    companion object {
        fun open(c: Context, login: ReaderLogin, ticket: Long) =
            DirectReader(login, { RssRequests.active(c, ticket) }) { RssRequests.direct(c, ticket, it) }

        suspend fun connect(
            address: String, name: String, password: String,
            active: () -> Boolean, exchange: suspend (Request) -> String,
        ): ReaderLogin {
            val root = freshEndpoint(address)
            val user = name.trim()
            require(user.length in 1..256 && user.none(Char::isISOControl) && password.length in 1..4096)
            val form = FormBody.Builder().add("Email", user).add("Passwd", password).build()
            if (!active()) throw CancellationException("已退出登录")
            val result = exchange(Request.Builder().url(root + "/accounts/ClientLogin").post(form).build())
            val auth = result.lineSequence().firstOrNull { it.startsWith("Auth=") }?.substring(5)
                ?: throw PulseServiceError("未取得登录授权，请检查 API 开关、用户名和 API 密码")
            val login = ReaderLogin(root, user, auth)
            DirectReader(login, active, exchange).directory()
            return login
        }

        private fun streamId(stream: String): Long {
            require(stream.matches(Regex("feed/[1-9][0-9]{0,12}")))
            return stream.substringAfter('/').toLong()
        }

        private val allowed = Safelist.none().addTags(
            "p","div","br","hr","h1","h2","h3","h4","h5","h6","ol","ul","li","blockquote",
            "pre","code","b","strong","em","i","s","del","table","tr","th","td","tbody","thead",
        )
        private fun readArticle(row: JSONObject, feed: Long): RssEntry {
            val id = row.get("id")
            check(id is String && id.validId())
            val states = row.optJSONArray("categories") ?: JSONArray()
            fun tagged(tag: String) = (0 until states.length()).any {
                states.optString(it).endsWith("/state/com.google/" + tag)
            }
            val original = (row.optJSONObject("summary") ?: row.optJSONObject("content"))
                ?.optString("content").orEmpty()
            val body = Jsoup.parseBodyFragment(original.take(96000))
            body.select("script,style,noscript,template,iframe,object,form,svg,canvas,[hidden],[aria-hidden=true]").remove()
            body.select("[style]").asSequence().filter { node ->
                val style = node.attr("style").lowercase().filterNot(Char::isWhitespace)
                "display:none" in style || "visibility:hidden" in style
            }.forEach { it.remove() }
            body.outputSettings().prettyPrint(false)
            val safe = Jsoup.clean(body.body().html(), "", allowed, Document.OutputSettings().prettyPrint(false))
            val link = row.optJSONArray("alternate")?.optJSONObject(0)?.optString("href").orEmpty()
            val title = Jsoup.parseBodyFragment(row.optString("title").take(2048)).text().take(240)
            return RssEntry(id, feed, title.ifBlank { "无标题" }, articleUrl(link),
                row.optLong("published").takeIf { it in 1..253402300799L } ?: 0,
                body.body().text().take(480), !tagged("read"), tagged("starred"),
                safe.take(48000), truncated = original.length > 96000 || safe.length > 48000)
        }
    }
}
