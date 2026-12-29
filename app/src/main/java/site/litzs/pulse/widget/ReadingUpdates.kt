package site.litzs.pulse.widget

import android.content.Context
import android.graphics.Paint
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.min
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.reader.ShelfFolders
import site.litzs.pulse.reader.ShelfLogic

internal const val READING_FOLLOW = 3
internal const val FOLLOW_TAB = "追更"

internal data class ReadingUpdate(
    val id: String,
    val title: String,
    val chapter: String,
    val added: Int,
    val failed: Boolean,
)

/** A transient projection of the shelf. No chapter text, URLs or titles go into widget preferences. */
internal data class ReadingUpdates(
    val books: List<ReadingUpdate> = emptyList(),
    val total: Int = 0,
) {
    fun visible(c: Context): Boolean =
        Part.READER.enabled(c) && books.all {
            eligible(c, it.id) && ReaderStore.prefs(c).getInt(it.id + "new", 0) == it.added
        }

    fun description(detail: Boolean): String {
        if (books.isEmpty()) return "追更，暂无新章"
        val rows = books.take(if (detail) books.size else 1).joinToString("。") {
            it.title + "，新增 " + it.added + " 章，" + it.chapter +
                if (it.failed) "，上次查更失败" else ""
        }
        return "追更，" + total + " 本有更新。" + rows
    }

    companion object {
        private val newKey = Regex("[0-9a-f]{32}new")
        private val spaces = Regex("\\s+")
        private fun clean(value: String) = value.take(240).replace(spaces, " ").trim()

        private fun eligible(c: Context, id: String): Boolean =
            !ShelfFolders.hidden(c, id) &&
                ShelfFolders.groups(ReaderStore.prefs(c), id).all { ShelfFolders.style(c, it).visible }

        // Called on IO. Only online books with pending chapter updates have a positive "new" key.
        // First filter the local counters, then read at most one card's worth of catalogues.
        fun load(c: Context): ReadingUpdates {
            if (!Part.READER.enabled(c)) return ReadingUpdates()
            val prefs = ReaderStore.prefs(c).all
            val ids = prefs.asSequence()
                .filter { (key, value) -> value is Int && value > 0 && newKey.matches(key) }
                .map { it.key.take(32) }
                .filter { eligible(c, it) && ReaderStore.meta(c, it).isFile }
                .sortedWith(compareByDescending<String> { prefs[it + "updateTime"] as? Long ?: 0L }
                    .thenBy { it })
                .toList()
            val rows = ids.asSequence().mapNotNull { id ->
                val book = runCatching { ReaderStore.load(c, id) }.getOrNull() ?: return@mapNotNull null
                if (book.secret || book.archived || book.quiet || !ShelfLogic.matches(book, FOLLOW_TAB))
                    return@mapNotNull null
                ReadingUpdate(
                    id, clean(book.title).ifBlank { "未命名" },
                    clean(book.pages.last().title).ifBlank { "新增 ${book.newChapters} 章" },
                    book.newChapters, book.failed,
                )
            }.take(5).toList()
            return ReadingUpdates(rows, if (rows.size < 5) rows.size else ids.size)
        }
    }
}

internal fun Board.readingFollow(ctx: Context, multiple: Boolean, updates: ReadingUpdates) {
    val ink = Color(0xff183b36)
    val muted = Color(0xff425f59)
    val accent = Color(0xff8b421c)
    base(Color(0xfff3f5e9))
    val edge = (h * .07f).coerceIn(6f, 16f)
    val scale = min(textScale, (h / 68f).coerceAtLeast(.84f))
    val head = 14f * scale
    val showHead = h >= 78f * scale || updates.books.isEmpty()
    val top = edge + if (showHead) head * 1.6f else 0f
    if (showHead) {
        val y = edge + head * .6f
        box(pad, y - head * .43f, 3f, head * .86f, accent, 2f)
        label(FOLLOW_TAB, pad + 9f, y, head / textScale, ink, room - 9f, true)
        if (updates.total > 0 && room >= head * 7f)
            right("${updates.total} 本有更新", w - pad, y, head / textScale, muted, room - 9f - head * 2.6f)
    }
    if (updates.books.isEmpty()) {
        label("暂无新章", pad, (top + h - edge) / 2f, 20f * scale / textScale, ink, room, true)
        return
    }
    val available = h - edge - top
    val count = if (multiple) (available / (47f * scale)).toInt().coerceIn(1, updates.books.size) else 1
    val stride = available / count
    val titleSize = minOf((if (count == 1) 23f else 19f) * scale, stride * .40f, (room / 5f).coerceAtLeast(16f))
    val bodySize = minOf((if (count == 1) 17f else 15f) * scale, stride * .31f, (room / 6f).coerceAtLeast(14f))
    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
        textSize = titleSize
        color = ink.toArgb()
    }
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = ctx.resources.getFont(R.font.lxgw_wenkai_regular)
        textSize = bodySize
        color = muted.toArgb()
    }
    updates.books.take(count).forEachIndexed { i, book ->
        val start = top + stride * i
        if (i > 0) line(pad, start, w - pad, start, ink.copy(alpha = .14f))
        val badgeSize = bodySize / textScale
        val badge = if (book.failed) "查更失败" else "+${book.added} 章"
        val badgeWidth = measure(badge, badgeSize, true) + 10f
        val beside = room - badgeWidth >= 4f * titleSize
        val chapter = when {
            beside -> book.chapter
            book.failed -> "查更失败 · ${book.chapter}"
            room >= bodySize * 9f -> "$badge · ${book.chapter}"
            else -> book.chapter
        }
        val titleWidth = if (beside) room - badgeWidth else room
        val titleLines = if (stride >= titleSize * 2.65f + bodySize * 1.35f + 2f) 2 else 1
        val title = StaticLayout.Builder.obtain(book.title, 0, book.title.length, titlePaint, titleWidth.toInt())
            .setIncludePad(false).setMaxLines(titleLines).setEllipsize(TextUtils.TruncateAt.END).build()
        val titleHeight = title.height + 2f
        val chapterHeight = stride - titleHeight
        val lines = (chapterHeight / (bodySize * 1.28f)).toInt().coerceIn(1, 4)
        val layout = StaticLayout.Builder.obtain(chapter, 0, chapter.length, paint, room.toInt())
            .setIncludePad(false).setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).build()
        val offset = ((chapterHeight - layout.height) / 2f).coerceAtLeast(0f)
        val titleY = start + offset + title.getLineBottom(0) / 2f
        if (beside) right(badge, w - pad, titleY, badgeSize, accent, badgeWidth, true)
        val saved = c.save()
        c.clipRect(pad, start, w - pad, start + stride)
        c.translate(pad, start + offset)
        title.draw(c)
        c.translate(0f, titleHeight)
        layout.draw(c)
        c.restoreToCount(saved)
    }
}
