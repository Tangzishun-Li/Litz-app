package site.litzs.pulse.rss

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*

/** Fever is a separate read/mark protocol. It does not expose subscription editing. */
internal class FeverReader(
    private val login: ReaderLogin, private val active: () -> Boolean,
    private val exchange: suspend (Request) -> String,
) : ReaderRemote, ReaderSubscriptions {
    init { require(login.service == ReaderService.Fever) }
    override val account = login.id
    override val writable = true
    override val editable = false
    override fun current() = active()

    private suspend fun call(query: String): JSONObject {
        if (!current()) throw CancellationException("已离开账号")
        val request = Request.Builder().url(login.endpoint + "?api=&" + query)
            .post(FormBody.Builder().add("api_key", login.auth).build()).build()
        val data = JSONObject(exchange(request))
        if (!current()) throw CancellationException("已离开账号")
        if (data.optInt("auth") != 1) throw PulseServiceError("Fever 未授权，请核对 API 地址和登录信息")
        return data
    }

    private fun ids(raw: String) = raw.split(',').mapNotNull { it.trim().toLongOrNull()?.takeIf { n -> n > 0 } }
    private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

    private var icons = emptyMap<Long, String?>()

    override suspend fun sources(): List<ReaderSource> {
        val group = call("groups")
        val feeds = call("feeds")
        val labels = group.getJSONArray("groups").objects().associate { it.getLong("id") to it.getString("title") }
        val folders = mutableMapOf<Long, Long>()
        for (doc in listOf(group, feeds)) for (row in doc.optJSONArray("feeds_groups")?.objects().orEmpty()) {
            val id = row.getLong("group_id")
            for (feed in ids(row.optString("feed_ids"))) folders.putIfAbsent(feed, id)
        }
        return feeds.getJSONArray("feeds").objects().map { row ->
            val id = row.getLong("id")
            require(id > 0)
            val owner = folders[id] ?: 0L
            ReaderSource(row.optString("title").take(256).ifBlank { "未命名" }, httpsSource(row.optString("url")),
                labels[owner].orEmpty().take(256), id = id, category = owner.toString(),
                sourceIcon = ReaderWeb.icon(null, row.optString("site_url")))
        }.also { sources -> icons = sources.associate { it.id to it.sourceIcon } }
    }

    override suspend fun directory(): RssSnapshot {
        val sources = sources()
        val categories = sources.map { FeedCategory(it.category.toLong(), it.folder.ifBlank { "未分类" }) }
            .distinctBy { it.id }
        val feeds = sources.map { row -> Feed(row.id, row.title, "", 0, false, row.category.toLong(),
            kind = Kind.guess(row.title, row.address).code) }
        return RssSnapshot(categories, feeds, System.currentTimeMillis() / 1000)
    }

    override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch {
        val ceiling = query.cursor?.toLong()?.also { require(it > 0) }
        val filter = when {
            query.starredOnly -> "saved_item_ids"
            query.unreadOnly -> "unread_item_ids"
            else -> null
        }
        val selected = filter?.let { key ->
            ids(call(key).getString(key)).filter { ceiling == null || it < ceiling }.distinct().sortedDescending()
        }
        val params = when {
            selected != null && selected.isEmpty() -> return RssBatch(emptyList(), null)
            selected != null -> "&with_ids=" + selected.take(query.limit).joinToString(",")
            ceiling != null -> "&max_id=" + ceiling
            else -> ""
        }
        val raw = call("items" + params).getJSONArray("items").objects()
            .filter { ceiling == null || it.getLong("id") < ceiling }.sortedByDescending { it.getLong("id") }
        val allowed = directory.feeds.mapTo(hashSetOf()) { it.id }
        val rows = mutableListOf<RssEntry>()
        var cursor: String? = null
        for (row in raw) {
            val id = row.getLong("id")
            require(id > 0 && (selected == null || id in selected.take(query.limit)))
            cursor = id.toString()
            val feed = row.getLong("feed_id")
            if (feed !in allowed || (query.feed != null && feed != query.feed)) continue
            val unread = row.optInt("is_read") == 0
            val starred = row.optInt("is_saved") == 1
            if ((query.unreadOnly && !unread) || (query.starredOnly && !starred)) continue
            val url = articleUrl(row.optString("url"))
            val body = readerContent(row.optString("html"), url)
            rows.add(RssEntry(id.toString(), feed, row.optString("title").take(240).ifBlank { "无标题" }, url,
                row.optLong("created_on_time").coerceIn(0, 253402300799L), body.summary, unread, starred,
                body.html, body.images.firstOrNull(), body.truncated, articleAuthor(row.opt("author") as? String),
                icons[feed]))
            if (rows.size == query.limit) break
        }
        return RssBatch(rows, if (selected != null && selected.size <= query.limit) null else cursor)
    }

    override suspend fun submit(batch: FlagBatch): Set<String> {
        val ids = batch.targets.map { it.id.toLong().also { id -> require(id > 0) } }
        val subscribed = sources().mapTo(hashSetOf()) { it.id }
        require(batch.targets.all { it.feed in subscribed })
        val actual = call("items&with_ids=" + ids.joinToString(",")).getJSONArray("items").objects()
            .map { ArticleTarget(it.getLong("id").toString(), it.getLong("feed_id")) }
        check(actual.size == batch.targets.size && actual.toSet() == batch.targets.toSet())
        val status = when (batch.field) {
            Flag.Read -> if (batch.value) "read" else "unread"
            Flag.Star -> if (batch.value) "saved" else "unsaved"
        }
        ids.forEach { call("mark=item&as=" + status + "&id=" + it) }
        return batch.ids
    }

    override suspend fun subscribe(rows: List<ReaderSource>) = error("Fever 订阅请在服务端管理")
    override suspend fun edit(before: ReaderSource, after: ReaderSource?) = error("Fever 订阅请在服务端管理")

    companion object {
        suspend fun connect(root: String, user: String, password: String, active: () -> Boolean,
                            exchange: suspend (Request) -> String): ReaderLogin {
            // The wire format is specified by Fever. Treat the resulting key as a password.
            val key = MessageDigest.getInstance("MD5").digest((user + ":" + password).toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            val login = ReaderLogin(root, user, key, ReaderService.Fever)
            FeverReader(login, active, exchange).directory()
            return login
        }
    }
}
