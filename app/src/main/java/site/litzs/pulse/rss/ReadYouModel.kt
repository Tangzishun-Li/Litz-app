// Adapted from Read You · Litz Timeline.kt and PersonalItem.kt by the Read You and Litz contributors.
// https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53
// GPL-3.0-only. Modified 2026-12-16 for Litz: use native Litz IDs and a local display model.
// Modified 2026-12-31: match the current and previous names of the repository briefing.
package site.litzs.pulse.rss

import java.util.Locale
import site.litzs.pulse.data.Feed
import site.litzs.pulse.data.RssEntry

/** A presentation category is independent of how an item was collected. */
internal enum class Kind(val label: String) {
    Article("文章"), Social("社交"), Image("图片"), Video("视频");

    val code get() = name.lowercase(Locale.ROOT)

    companion object {
        fun parse(value: String?) = entries.find { it.code == value }

        fun guess(name: String, url: String): Kind {
            val tag = (name + " " + url).lowercase(Locale.ROOT)
            return when {
                listOf("youtube.com/", "bilibili.com/", "哔哩哔哩", "/bilibili/user/video/",
                    "/reader-v1/video/", "youtube ·", "视频").any(tag::contains) -> Video
                listOf("pixiv", "unsplash", "instagram.com", "摄影", "图片", "壁纸","iotd-feed",
                    "wallhaven", "flickr.com").any(tag::contains) -> Image
                listOf("weibo.com/", "微博", "/twitter/user/", "://x.com/", "threads.net/",
                    "bsky.app/", "mastodon", "即刻", "社交媒体").any(tag::contains) -> Social
                else -> Article
            }
        }
    }
}

internal enum class Marker(val label: String, val light: Long, val dark: Long) {
    Coral("朱红", 0xffb33737, 0xffff8c83),
    Amber("琥珀", 0xffa35d00, 0xffffbd64),
    Jade("青绿", 0xff007560, 0xff57d6ad),
    Sky("湖蓝", 0xff2764bc, 0xff83bdff),
    Iris("紫藤", 0xff7842b2, 0xffc99bff);

    companion object {
        fun parse(name: String?) = entries.firstOrNull { it.name == name }
    }
}

internal data class InterestEvent(
    val accountId: String, val articleId: String, val heading: String,
    val focus: String, val positive: Boolean, val features: String,
    val created: Long, val expires: Long,
) {
    override fun toString() = "InterestEvent(private)"
}

internal fun Feed.defaultKind() = if (kind == "youtube" || kind == "bili") Kind.Video
    else Kind.parse(kind) ?: Kind.guess(title, "")

internal data class Story(
    val entry: RssEntry,
    val source: String,
    val folder: String,
    val category: Long,
    val sourceKind: Kind,
    val section: Kind? = null,
    val marker: Marker? = null,
    val pending: Boolean = false,
    val position: Int = 0,
) {
    val kind get() = section ?: sourceKind
    override fun toString() = "Story(private)"
}

internal enum class ViewMode(val label: String) {
    All("全部"), Unread("未读"), Stars("星标"), Marked("标记")
}

internal enum class SwipeAction(val label: String) { None("无操作"), Read("切换已读"), Star("切换星标") }

internal data class ReadingStyle(
    val size: Int = 19,
    val height: Float = 1.65f,
    val gap: Int = 12,
    val spacing: Float = 0f,
    val indent: Int = 16,
    val bold: Boolean = false,
    val font: Int = 8,
    val paper: Int = 0,
    val markdown: Boolean = true,
    val left: SwipeAction = SwipeAction.Star,
    val right: SwipeAction = SwipeAction.Read,
    val markOnOpen: Boolean = true,
    val compact: Boolean = false,
    val recommend: Boolean = true,
    val showSource: Boolean = true,
    val showTime: Boolean = true,
    val longSummary: Boolean = false,
    val readIndicator: Int = 1,
    val showIcon: Boolean = true,
    val showImage: Boolean = true,
    val oldestUnread: Boolean = false,
    val stickyDate: Boolean = false,
    val align: Int = 0,
    val titleAlign: Int = 0,
    val titleBold: Boolean = true,
    val titleUppercase: Boolean = false,
    val subheadAlign: Int = 0,
    val subheadBold: Boolean = true,
    val subheadUppercase: Boolean = false,
    val focusWords: Boolean = false,
    val hideBars: Boolean = false,
    val picturePadding: Int = 0,
    val pictureCorners: Int = 0,
    val maximize: Boolean = false,
    val shareLinkOnly: Boolean = false,
    val margin: Int = 23,
    val subscriptionsFirst: Boolean = false,
    val initial: ViewMode = ViewMode.All,
    val markOnScroll: Boolean = false,
    val swipeNext: Boolean = true,
    val nextSource: Int = 1,
    val preferFull: Boolean = false,
    val voteDays: Int = 7,
    val readSpeed: Float = 1f,
    val autoImages: Boolean = true,
    val autoFull: Boolean = true,
)

internal data class ReaderProfile(val nickname: String = "", val bio: String = "", val portrait: String = "") {
    override fun toString() = "ReaderProfile(private)"
}

internal data class SourceRule(
    val priority: ReaderPriority = ReaderPriority.Normal,
    val notify: Boolean = false,
    val fullContent: Boolean = false,
    val browser: Boolean = false,
    val reminders: Set<Int> = emptySet(),
)

internal data class InboxFilter(
    val kind: Kind? = null,
    val mode: ViewMode = ViewMode.All,
    val source: Long? = null,
    val folder: Long? = null,
    val query: String = "",
    val oldest: Boolean = false,
) {
    fun includes(item: Story): Boolean {
        if (source != null && item.entry.feed != source) return false
        if (folder != null && item.category != folder) return false
        // Opening a source shows every item even when an article was moved to a different section.
        if (source == null && kind != null && kind != item.kind) return false
        if (mode == ViewMode.Unread && !item.entry.unread ||
            mode == ViewMode.Stars && !item.entry.starred ||
            mode == ViewMode.Marked && item.marker == null) return false
        val term = query.trim()
        return term.isEmpty() || item.entry.title.contains(term, true) ||
            BriefSource.matchesSource(item.source, term) || item.entry.summary.contains(term, true) ||
            (BriefSource.isBriefFeed(item.source) && item.articleLabel.contains(term, true))
    }
    fun select(items: List<Story>): List<Story> {
        val rows = items.filter(::includes)
        return if (oldest) rows.asReversed() else rows
    }
}
