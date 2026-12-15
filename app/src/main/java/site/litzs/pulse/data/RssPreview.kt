package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import site.litzs.pulse.widget.SourceSchedule

internal data class PreviewPage(val account: String, val feed: Long, val batch: RssBatch)

/** Read-only subset of v1. The callback belongs to one mounted source, never a global article cache. */
internal class ScopedPreview(
    private val owner: String,
    private val source: Long,
    private val current: () -> Boolean,
    private val fetch: suspend (RssQuery) -> PreviewPage,
) : RssEntrySource {
    override suspend fun entries(account: String, query: RssQuery): RssBatch {
        require(account.isNotBlank() && owner == account && source > 0L && query.feed == source)
        require(query.limit <= 12 && query.category == null && query.search.isBlank())
        require(!(query.unreadOnly && query.starredOnly))
        require(query.cursor == null || query.cursor.matches(Regex("[0-9]{1,64}")))
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("已离开订阅")
        val page = fetch(query)
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("已离开订阅")
        check(page.account == owner && page.feed == source)
        val rows = page.batch.items
        check(rows.size <= query.limit && rows.all {
            it.feed == source && it.id.isNotBlank() && it.id.length <= 1024 &&
                (!query.unreadOnly || it.unread) && (!query.starredOnly || it.starred)
        })
        return RssBatch(rows.distinctBy { it.id }, page.batch.next?.takeIf {
            it != query.cursor && it.matches(Regex("[0-9]{1,64}"))
        })
    }
}

internal data class PreviewList(
    val items: List<RssEntry> = emptyList(),
    val next: String? = null,
    private val seen: Set<String> = emptySet(),
) {
    fun append(batch: RssBatch): PreviewList {
        val used = if (next == null) seen else seen + next
        return PreviewList((items + batch.items).distinctBy { it.id }, batch.next?.takeUnless { it in used }, used)
    }
}

internal fun parsePreview(data: JSONObject): PreviewPage {
    val entries = data.getJSONArray("items")
    check(entries.length() <= 12)
    val articles = List(entries.length()) { i ->
        val row = entries.getJSONObject(i)
        val id = row.get("id")
        check(id is String)
        RssEntry(id, row.getLong("feed"), row.getString("title").take(500), "",
            row.optLong("published").takeIf { it in 1..253402300799L } ?: 0L,
            row.optString("summary").take(8100), row.getBoolean("unread"), row.getBoolean("starred"))
    }
    return PreviewPage(data.getString("account"), data.getLong("feed"),
        RssBatch(articles, data.opt("next") as? String))
}

internal fun freshPreview(
    ctx: Context, profile: Pairing, index: FeedIndex, source: Long,
): RssEntrySource {
    val owner = checkNotNull(index.account)
    check(index.supports("preview") && !index.feedUnavailable && !index.cached && index.feeds.any { it.id == source })
    val route = SourceSchedule.scope()
    val ticket = RssRequests.generation.value
    return ScopedPreview(owner, source, {
        RssRequests.active(ctx, ticket) && SourceSchedule.scope() == route && SourceSchedule.account(ctx) == owner
    }) { query ->
        val view = when {
            query.unreadOnly -> "unread"
            query.starredOnly -> "starred"
            else -> "recent"
        }
        val request = JSONObject().put("account", owner).put("feed", source).put("view", view)
            .put("limit", query.limit).put("cursor", query.cursor)
        val raw = RssRequests.call(ctx, profile, "/rss/preview", request, ticket)
        parsePreview(JSONObject(raw))
    }
}
