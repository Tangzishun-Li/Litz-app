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
    return if (url.username.isEmpty() && url.password.isEmpty() && !GatewayImages.embeddedIn(url)) url.toString() else ""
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
        // A control reference is only accepted in the three negotiated fields. It must not come
        // from a forged figure, a Markdown image, a link, or text from a third-party page.
        val incoming = row.opt("content") as? String ?: ""
        val raw = GatewayImages.visible(incoming.take(96000)).replace(Regex("(?i)<figure\\b(?!></figure>)[^<>]*>"), "")
        val images = row.optJSONArray("images")
        var thumbnail: String? = null
        var ordinal = 0
        var remaining = 96000 - raw.length
        // Match by ordinal before validating. A rejected address cannot shift later pictures.
        val html = if (images == null) raw else Regex("<figure></figure>").replace(raw) { marker ->
            val index = ordinal++
            if (index >= INLINE_FEED_IMAGE_LIMIT) return@replace ""
            val image = images.optJSONObject(index) ?: return@replace ""
            val ref = readerFigure("image", image.optString("src"), image.optString("alt"), gateway = true)
                ?: return@replace ""
            // Long escaped attributes must never displace the text at the end of an issue.
            val figure = ref.element().outerHtml()
            val extra = figure.length - marker.value.length
            if (extra > remaining) return@replace ""
            remaining -= extra
            if (thumbnail == null) thumbnail = ref.url
            figure
        }
        RssEntry(id, feed, GatewayImages.visible(row.getString("title")).take(500), articleUrl(row.optString("link")),
            row.optLong("published").takeIf { it in 1..253402300799L } ?: 0,
            GatewayImages.visible(row.optString("summary")).take(1000), row.getBoolean("unread"), row.getBoolean("starred"),
            html.take(96000), thumbnail ?: GatewayImages.image(row.opt("thumbnail") as? String, gateway = true),
            row.optBoolean("truncated") || incoming.length > 96000 || html.length > 96000,
            GatewayImages.visible(articleAuthor(row.opt("author") as? String)),
            GatewayImages.image(row.opt("sourceIcon") as? String, gateway = true))
    }
    return RssBatch(rows, json.opt("next") as? String)
}

/** The mobile signature is only sent to the configured Litz gateway. Never to a feed or direct account. */
internal class GatewayReader(
    private val context: Context, private val profile: Pairing, private val bound: FeedIndex,
    private val transport: okhttp3.Call.Factory? = null,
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
            .put("inlineImages", true).put("inlineImageLimit", INLINE_FEED_IMAGE_LIMIT)
            .put("includeAuthor", true).put("includeMedia", true)
            .put("includePrivateImages", true)
        val result = RssRequests.call(context, profile, "/rss/inbox", request, ticket, reader = true, transport = transport)
        return decodeInbox(JSONObject(result), owner, query)
    }

    suspend fun image(reference: String, checkImage: () -> Unit): ByteArray {
        val id = requireNotNull(GatewayImages.id(reference))
        return RssRequests.gatewayImage(context, profile, ticket, owner, id, transport) {
            checkImage()
            if (!current()) throw kotlinx.coroutines.CancellationException("阅读账号已变化")
        }
    }

    override suspend fun submit(batch: FlagBatch): Set<String> {
        check(current() && writable)
        val rows = JSONArray()
        for (target in batch.targets) rows.put(JSONObject().put("feed", target.feed).put("id", target.id))
        val request = JSONObject().put("account", owner).put("field", batch.field.wire)
            .put("value", batch.value).put("items", rows)
        val result = RssRequests.call(context, profile, "/rss/flags", request, ticket,
            transport = transport, reader = true)
        return acceptedFlags(JSONObject(result), owner, batch)
    }
}
