package site.litzs.pulse.rss

import android.content.Context
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.SourceSchedule

internal fun readerScope(provider: String, server: String, owner: String): String {
    require(server.isNotBlank() && owner.isNotBlank())
    val key = listOf(provider, server, owner).joinToString("\u0000")
    return MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

internal fun articleUrl(value: String): String {
    if (value.length !in 1..2048 || value.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return ""
    val url = value.toHttpUrlOrNull() ?: return ""
    return if (url.username.isEmpty() && url.password.isEmpty()) url.toString() else ""
}

internal fun String.validId() = length in 1..1024 && trim() == this && none(Char::isISOControl)

internal data class ArticleTarget(val id: String, val feed: Long) {
    init { require(id.validId() && feed > 0) }
    override fun toString() = "ArticleTarget(private)"
}

internal enum class Flag(val wire: String) { Read("read"), Star("starred") }

internal data class FlagBatch(val field: Flag, val value: Boolean, val targets: List<ArticleTarget>) {
    init {
        require(targets.size in 1..12 && targets.distinctBy { it.id }.size == targets.size)
    }
    val ids get() = targets.map { it.id }.toSet()
}

internal interface ReaderRemote {
    val account: String
    val writable: Boolean
    val localOnly: Boolean get() = false
    fun validCursor(cursor: String) = cursor.matches(Regex("[0-9]{1,64}"))
    fun current(): Boolean
    suspend fun directory(): RssSnapshot
    suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch
    suspend fun submit(batch: FlagBatch): Set<String>
}

internal val RssQuery.streamName: String get() = when {
    unreadOnly -> "unread"
    starredOnly -> "starred"
    else -> "recent"
}

internal fun acceptedFlags(json: JSONObject, owner: String, batch: FlagBatch): Set<String> {
    check(json.get("account") == owner)
    val accepted = json.getJSONArray("accepted")
    check(accepted.length() == batch.targets.size)
    val ids = List(accepted.length()) { index ->
        val id = accepted.get(index)
        check(id is String)
        id
    }.toSet()
    check(ids == batch.ids)
    return ids
}

internal fun decodeInbox(json: JSONObject, owner: String, query: RssQuery): RssBatch {
    check(json.get("account") == owner)
    check(if (query.feed == null) json.has("feed") && json.isNull("feed") else json.getLong("feed") == query.feed)
    val entries = json.getJSONArray("items")
    check(entries.length() <= query.limit)
    val rows = List(entries.length()) { i ->
        val row = entries.getJSONObject(i)
        val id = row.get("id")
        check(id is String && id.validId())
        val feed = row.getLong("feed")
        check(feed > 0 && (query.feed == null || feed == query.feed))
        check(row.get("unread") is Boolean && row.get("starred") is Boolean)
        val raw = row.opt("content") as? String ?: ""
        val images = row.optJSONArray("images")
        var thumbnail: String? = null
        var ordinal = 0
        // Match by ordinal before validating. A rejected address cannot shift later pictures.
        val html = if (images == null) raw.take(96000) else Regex("<figure></figure>").replace(raw.take(96000)) {
            val index = ordinal++
            val image = images.optJSONObject(index)?.takeIf { index < 16 } ?: return@replace ""
            val ref = readerFigure("image", image.optString("src"), image.optString("alt")) ?: return@replace ""
            if (thumbnail == null) thumbnail = ref.url
            ref.element().outerHtml()
        }
        RssEntry(id, feed, row.getString("title").take(500), articleUrl(row.optString("link")),
            row.optLong("published").takeIf { it in 1..253402300799L } ?: 0,
            row.optString("summary").take(1000), row.getBoolean("unread"), row.getBoolean("starred"),
            html.take(96000), thumbnail ?: ReaderWeb.address(row.opt("thumbnail") as? String, true),
            row.optBoolean("truncated") || raw.length > 96000 || html.length > 96000,
            articleAuthor(row.opt("author") as? String), ReaderWeb.address(row.opt("sourceIcon") as? String, true))
    }
    return RssBatch(rows, json.opt("next") as? String)
}

/** The mobile signature is only sent to the configured Litz gateway. Never to a feed or direct account. */
internal class GatewayReader(
    private val context: Context, private val profile: Pairing, private val bound: FeedIndex,
) : ReaderRemote {
    private val ticket = RssRequests.reading.generation.value
    private val route = SourceSchedule.scope()
    private val owner = checkNotNull(bound.account)
    override val account = readerScope("gateway", route, owner)
    override val writable = bound.supports("articleFlags")
    override fun current() = RssRequests.reading.active(context, ticket) &&
        route == SourceSchedule.scope() && bound.readableBy(context)

    override suspend fun directory(): RssSnapshot {
        check(current())
        val index = PulseService.readerFeeds(profile, context, ticket)
        check(current() && index.account == owner)
        if (index.feedUnavailable) throw PulseServiceError("订阅服务暂不可用，已保留本机文章")
        if (!index.supports("inbox")) throw PulseServiceError("当前网关尚未开放订阅阅读")
        return RssSnapshot(index.categories, index.feeds, index.syncedAt)
    }

    override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch {
        check(current() && bound.supports("inbox"))
        val request = JSONObject().put("account", owner).put("feed", query.feed)
            .put("view", query.streamName).put("cursor", query.cursor).put("limit", query.limit)
            .put("inlineImages", true).put("includeAuthor", true).put("includeMedia", true)
        val result = RssRequests.call(context, profile, "/rss/inbox", request, ticket, reader = true)
        return decodeInbox(JSONObject(result), owner, query)
    }

    override suspend fun submit(batch: FlagBatch): Set<String> {
        check(current() && writable)
        val rows = JSONArray()
        for (target in batch.targets) rows.put(JSONObject().put("feed", target.feed).put("id", target.id))
        val request = JSONObject().put("account", owner).put("field", batch.field.wire)
            .put("value", batch.value).put("items", rows)
        val result = RssRequests.call(context, profile, "/rss/flags", request, ticket, reader = true)
        return acceptedFlags(JSONObject(result), owner, batch)
    }
}
