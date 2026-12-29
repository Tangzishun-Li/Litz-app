package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.*
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.Color
import java.io.File
import java.time.LocalDate
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.JSONObject
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.*

internal data class ReadingFace(
    val kind: Int = 0,
    val id: String = "",
    val annotation: String = "",
    val detail: Boolean = false,
) {
    val label
        get() = BookWidgets.names[kind]
}

internal data class ReadingCardPlan(
    val compact: Boolean,
    val denseText: Boolean,
    val showCover: Boolean,
    val showIntro: Boolean,
    val showNote: Boolean,
    val showDayLabels: Boolean,
    val showDetail: Boolean,
)

internal fun readingCardPlan(
    widthDp: Float,
    heightDp: Float,
    fontScale: Float,
    detail: Boolean = false,
): ReadingCardPlan {
    val compact = widthDp < 142f || heightDp < 82f
    val dense = fontScale >= 1.3f
    return ReadingCardPlan(
        compact = compact,
        denseText = dense,
        // Cover, label and progress stay; compact only thins secondary captions.
        showCover = widthDp >= 120f,
        showIntro = true,
        showNote = !compact,
        showDayLabels = !compact,
        showDetail = detail && !compact && widthDp >= 150f && heightDp >= 124f,
    )
}

internal fun readingExcerptRows(heightDp: Float, detail: Boolean): Int {
    val height = heightDp.toDouble()
    val lineH = min(30.0, max(14.0, height * .18))
    val fits = (height * .72 / (lineH * .80) + 1e-6).toInt().coerceIn(1, 6)
    val base = (height * .56 / lineH + 1e-6).toInt().coerceIn(1, fits)
    return if (detail) (base + 2).coerceAtMost(fits) else base
}

internal data class ReadingTextSlot(val centerY: Float, val size: Float) {
    val top: Float get() = centerY - size / 2f
    val bottom: Float get() = centerY + size / 2f
}

internal data class ReadingContinuationGeometry(
    val intro: ReadingTextSlot?,
    val title: ReadingTextSlot,
    val note: ReadingTextSlot?,
    val detail: ReadingTextSlot?,
    val progress: ReadingTextSlot,
) {
    val slots: List<ReadingTextSlot>
        get() = listOfNotNull(intro, title, note, detail, progress)
}

/**
 * Stack continuation text by actual canvas height. Centers never come closer
 * than half of the two effective glyph heights; secondary text can shrink first
 * but progress and title keep their hierarchy.
 */
internal fun readingContinuationGeometry(
    heightDp: Float,
    textScale: Float,
    plan: ReadingCardPlan,
): ReadingContinuationGeometry {
    val ts = textScale.coerceAtLeast(.01f)
    val padY = max(4f, heightDp * .055f)
    val progressSize = 12f * ts
    val progressCenter = (heightDp - padY - progressSize / 2f).coerceAtLeast(padY + progressSize / 2f)
    val progress = ReadingTextSlot(progressCenter, progressSize)
    val gap = max(1.2f, heightDp * .014f)
    val areaTop = padY
    val areaBottom =
        (progress.top - progressSize * .15f - max(2f, heightDp * .022f)).coerceAtLeast(areaTop + 1f)
    val specs = buildList {
        if (plan.showIntro) add("intro" to min(13f, heightDp * .15f) * ts)
        add("title" to min(23f, heightDp * .20f) * ts)
        if (plan.showNote) add("note" to 12f * ts)
        if (plan.showDetail) add("detail" to min(11f, heightDp * .09f) * ts)
    }
    val available = (areaBottom - areaTop).coerceAtLeast(1f)
    val gaps = gap * (specs.size - 1).coerceAtLeast(0)
    var rawSum = 0f
    for (spec in specs) rawSum += spec.second
    rawSum *= 1.25f
    val factor =
        if (rawSum + gaps > available)
            ((available - gaps).coerceAtLeast(1f) / rawSum).coerceIn(.45f, 1f)
        else 1f
    val sized = specs.map { it.first to it.second * factor }
    val heights = sized.map { it.second * 1.25f }
    val total = heights.sum() + gaps
    var cursor = areaTop + ((available - total) / 2f).coerceAtLeast(0f)
    val centers = mutableMapOf<String, ReadingTextSlot>()
    sized.forEachIndexed { i, pair ->
        val name = pair.first
        val size = pair.second
        val h = heights[i]
        centers[name] = ReadingTextSlot(cursor + h / 2f, size)
        cursor += h + gap
    }
    return ReadingContinuationGeometry(
        intro = centers["intro"],
        title = centers.getValue("title"),
        note = centers["note"],
        detail = centers["detail"],
        progress = progress,
    )
}

internal data class ReadingExcerptGeometry(
    val textTop: Float,
    val textBottom: Float,
    val blockTop: Float,
    val blockHeight: Float,
    val rows: Int,
    val lineH: Float,
    val textSize: Float,
    val label: ReadingTextSlot,
    val barTop: Float,
    val barBottom: Float,
)

internal fun readingExcerptGeometry(
    heightDp: Float,
    textScale: Float,
    plan: ReadingCardPlan,
): ReadingExcerptGeometry {
    val ts = textScale.coerceAtLeast(.01f)
    val padY = max(4f, heightDp * .05f)
    val labelBase = min(if (plan.denseText) 12f else 14f, heightDp * .14f)
    val labelSize = labelBase * ts
    val labelCenter = (heightDp - padY - labelSize / 2f).coerceAtLeast(labelSize / 2f)
    val label = ReadingTextSlot(labelCenter, labelSize)
    val gap = max(1.5f, heightDp * .018f)
    val textTop = padY
    val textBottom = (label.top - gap).coerceAtLeast(textTop + 1f)
    val lineH = min(30f, max(14f, heightDp * .18f))
    val textSize = lineH * .72f * ts
    val lineBlock = (textSize * 1.35f).coerceAtLeast(1f)
    val fits = ((textBottom - textTop) / lineBlock).toInt().coerceAtLeast(1)
    val rows = readingExcerptRows(heightDp, plan.showDetail).coerceAtMost(fits).coerceAtLeast(1)
    val blockHeight = rows * lineBlock
    val blockTop = textTop + ((textBottom - textTop - blockHeight) / 2f).coerceAtLeast(0f)
    val barTop = max(textTop, heightDp * .16f).coerceAtMost((textBottom - 1f).coerceAtLeast(textTop))
    val barBottom =
        min(textBottom, max(heightDp * .65f, blockTop + blockHeight))
            .coerceAtLeast(barTop + 1f)
            .coerceAtMost(textBottom.coerceAtLeast(barTop + 1f))
    return ReadingExcerptGeometry(
        textTop = textTop,
        textBottom = textBottom,
        blockTop = blockTop,
        blockHeight = blockHeight,
        rows = rows,
        lineH = lineH,
        textSize = textSize,
        label = label,
        barTop = barTop,
        barBottom = barBottom,
    )
}

internal data class ReadingFootprintGeometry(
    val label: ReadingTextSlot,
    val title: ReadingTextSlot,
    val day: ReadingTextSlot?,
    val barTopMin: Float,
    val barBottom: Float,
    val barMaxHeight: Float,
)

internal fun readingFootprintGeometry(
    widthDp: Float,
    heightDp: Float,
    textScale: Float,
    plan: ReadingCardPlan,
): ReadingFootprintGeometry {
    val ts = textScale.coerceAtLeast(.01f)
    val padY = max(4f, heightDp * .05f)
    val small = heightDp < 94f || widthDp < 142f || plan.compact
    val headerGap = max(1.5f, heightDp * .015f)
    val barGap = max(1.5f, heightDp * .02f)
    val minBarSpan = max(6f, heightDp * .08f)
    val rawLabel = (if (small) 10f else 13f) * ts
    val rawTitle = min(24f, heightDp * .20f) * ts
    val rawDay = if (plan.showDayLabels) 10f * ts else 0f
    val available = (heightDp - 2f * padY).coerceAtLeast(1f)
    val gaps = headerGap + barGap + if (plan.showDayLabels) barGap else 0f
    val rawText = (rawLabel + rawTitle + rawDay).coerceAtLeast(.01f)
    val factor =
        if (rawText + gaps + minBarSpan > available)
            ((available - gaps - minBarSpan).coerceAtLeast(1f) / rawText).coerceIn(.45f, 1f)
        else 1f
    val labelSize = rawLabel * factor
    val label = ReadingTextSlot(padY + labelSize / 2f, labelSize)
    val titleSize = rawTitle * factor
    val title = ReadingTextSlot(label.bottom + headerGap + titleSize / 2f, titleSize)
    val daySize = rawDay * factor
    val day =
        if (plan.showDayLabels)
            ReadingTextSlot(heightDp - padY - daySize / 2f, daySize)
        else null
    val barTopMin = title.bottom + barGap
    val barBottom =
        if (day != null) day.top - barGap
        else heightDp - padY
    val area = (barBottom - barTopMin).coerceAtLeast(1f)
    val barMaxHeight = min(heightDp * .24f, area).coerceAtLeast(2f)
    return ReadingFootprintGeometry(label, title, day, barTopMin, barBottom, barMaxHeight)
}

internal fun readingDuration(seconds: Int): String =
    when {
        seconds <= 0 -> "0 分"
        seconds >= 3600 -> {
            val minutes = seconds % 3600 / 60
            (seconds / 3600).toString() + " 时 " + minutes + " 分"
        }
        seconds >= 60 -> (seconds / 60).toString() + " 分"
        else -> seconds.toString() + " 秒"
    }

internal fun readingDaySummary(values: List<Int>): String {
    val active = values.count { it > 0 }
    return if (active == 0) "暂无记录" else active.toString() + " 天 · " + readingDuration(values.sum())
}

internal object BookWidgets {
    val names = listOf("续读", "摘录", "七日足迹", FOLLOW_TAB)

    private fun prefs(c: Context) = c.getSharedPreferences("reading-cards", 0)

    fun owns(c: Context, id: Int) =
        id > 0 &&
            AppWidgetManager.getInstance(c).getAppWidgetInfo(id)?.provider ==
                ShelfCards.provider(c, Part.READER)

    fun face(c: Context, id: Int): ReadingFace {
        val opt =
            runCatching { JSONObject(prefs(c).getString(id.toString(), null).orEmpty()) }
                .getOrNull() ?: return ReadingFace()
        return ReadingFace(
            opt.optInt("kind").takeIf { it in names.indices } ?: 0,
            opt.optString("book"),
            opt.optString("mark"),
            opt.optBoolean("detail", false),
        )
    }

    fun save(c: Context, id: Int, config: ReadingFace, receiver: BroadcastReceiver? = null) {
        if (!Part.READER.enabled(c) || !owns(c, id) || config.kind !in names.indices) return
        prefs(c)
            .edit()
            .putString(
                id.toString(),
                JSONObject()
                    .put("kind", config.kind)
                    .put("book", config.id)
                    .put("mark", config.annotation)
                    .put("detail", config.detail)
                    .toString(),
            )
            .apply()
        ShelfCards.redraw(c, Part.READER, receiver)
        WidgetListChanges.invalidate()
    }

    fun forget(c: Context, id: Int) {
        prefs(c).edit().remove(id.toString()).apply()
    }

    fun visibleBook(c: Context, face: ReadingFace, last: String = ReaderStore.last(c)): String =
        when (face.kind) {
            0 -> face.id.ifBlank { last }
            1 -> face.id
            else -> ""
        }.takeUnless { ShelfFolders.hidden(c, it) }.orEmpty()

    fun current(c: Context, config: ReadingFace, default: Glimpse): Glimpse {
        if (config.kind == READING_FOLLOW) return Glimpse()
        val p = ReaderStore.prefs(c)
        if (config.kind == 2) {
            val dates = (6 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }
            val stats = dates.map { p.getLong("day-$it", 0L).coerceIn(0, 86400).toInt() }
            return Glimpse(
                Notebook.duration(stats.sum().toLong()),
                "近七天",
                values = stats,
                labels = dates.map { it.dayOfMonth.toString() },
            )
        }
        if (config.kind == 1 && (config.id.isEmpty() || config.annotation.isEmpty()))
            return Glimpse()
        if (site.litzs.pulse.reader.ShelfFolders.hidden(c,config.id.ifBlank {ReaderStore.last(c)})) return Glimpse()
        if (config.id.isEmpty()) return default
        if (!config.id.matches(Regex("[0-9a-f]{32}")) || !ReaderStore.meta(c, config.id).isFile)
            return Glimpse()
        val g =
            p.getString(config.id + "tiny", null)?.let(Glimpse::parse)
                ?: runCatching {
                        val v = ReaderStore.load(c, config.id)
                        Glimpse(v.title, v.pages[v.page].title, v.at, v.progress)
                    }
                    .getOrDefault(Glimpse())
        if (config.kind != 1) return g
        val note = Notebook.byId(c, config.id, config.annotation) ?: return Glimpse()
        return g.copy(note = note.text.take(320), a = note.point.percent)
    }

    suspend fun target(c: Context, id: Int): Volume? =
        withContext(Dispatchers.IO) {
            if (!Part.READER.enabled(c) || !owns(c, id)) return@withContext null
            val face = face(c, id)
            if (face.kind !in 0..1 || (face.kind == 1 && face.id.isBlank())) return@withContext null
            val book = face.id.ifBlank { ReaderStore.last(c) }
            if (ShelfFolders.hidden(c, book)) return@withContext null
            val v = runCatching { ReaderStore.load(c, book) }.getOrNull() ?: return@withContext null
            if (v.secret || v.archived || v.quiet) return@withContext null
            if (face.kind != 1) return@withContext v
            val entry = Notebook.byId(c, v.id, face.annotation) ?: return@withContext null
            val p = entry.point
            v.copy(
                page = p.section.coerceIn(v.pages.indices),
                offset = p.offset,
                location = p.cfi,
                percent = p.percent,
            )
        }
}

internal fun Board.reading(
    ctx: Context, face: ReadingFace, g: Glimpse, updates: ReadingUpdates = ReadingUpdates(),
    coverBook: String = BookWidgets.visibleBook(ctx, face),
) {
    if (face.kind == READING_FOLLOW) return readingFollow(ctx, face.detail, updates)
    val ink = Color(0xff193a3b)
    val vanilla = Color(0xfffff1d8)
    val accent = Color(0xfff8c684)
    val muted = Color(0xffc4dace)
    val plan = readingCardPlan(w, h, textScale, face.detail)
    if (face.kind == 2) {
        base(Color(0xffe0eded))
        val geo = readingFootprintGeometry(w, h, textScale, plan)
        label(
            if (plan.showDetail) ("近七天 · " + readingDaySummary(g.values))
            else "近七天",
            pad,
            geo.label.centerY,
            geo.label.size / textScale,
            Tide,
            room,
        )
        literary = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
        label(g.title, pad, geo.title.centerY, geo.title.size / textScale, ink, room, true)
        literary = null
        val step = room / 7
        val peak = max(60, g.values.maxOrNull() ?: 1)
        val barSpan = (geo.barBottom - geo.barTopMin).coerceAtLeast(1f)
        g.values.take(7).forEachIndexed { i, value ->
            val y = geo.barBottom
            val x = pad + (i + .5f) * step
            val ht = max(if (value > 0) 3f else 2f, geo.barMaxHeight * value / peak).coerceAtMost(barSpan)
            val bw = min(step * .58f, 20f)
            box(
                x - bw / 2,
                y - ht,
                bw,
                ht,
                if (i == 6) Copper else if (value > 0) Tide else Tide.copy(.22f),
                6f,
            )
            geo.day?.let { day ->
                center(
                    if (i == 6) "今" else g.labels.getOrNull(i).orEmpty(),
                    x,
                    day.centerY,
                    day.size / textScale,
                    ink,
                    step,
                )
            }
        }
        return
    }
    if (face.kind == 1) {
        base(Color(0xfffaf1dd))
        val paper = Color(0xffb58048)
        val body = g.note.replace(Regex("\\s+"), " ").trim().ifBlank { "选择一段喜欢的摘录" }
        val geo = readingExcerptGeometry(h, textScale, plan)
        val left = pad + 8f
        box(pad, geo.barTop, 2.5f, geo.barBottom - geo.barTop, paper, 1.5f)
        literary = ctx.resources.getFont(R.font.lxgw_wenkai_regular)
        val brush =
            TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                typeface = literary
                textSize = geo.textSize
                color = android.graphics.Color.rgb(25, 58, 59)
            }
        val block =
            StaticLayout.Builder.obtain(body, 0, body.length, brush, max(4, (room - 10).toInt()))
                .setMaxLines(geo.rows)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.11f)
                .build()
        c.save()
        val actualTop =
            if (block.height <= geo.blockHeight + .5f)
                geo.blockTop + (geo.blockHeight - block.height) / 2f
            else geo.textTop
        val maxTop = (geo.textBottom - block.height).coerceAtLeast(geo.textTop)
        c.translate(left, actualTop.coerceIn(geo.textTop, maxTop))
        block.draw(c)
        c.restore()
        literary = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
        label(
            "《" + g.title.ifBlank { "读书摘录" } + "》",
            pad + 2,
            geo.label.centerY,
            geo.label.size / textScale,
            paper,
            room,
        )
        return
    }
    base(ink)
    val cw = min(w * .295f, (h - 22f) * .7f)
    val ch = cw * 1.435f
    val top = (h - ch) * .5f
    var offset = pad
    if (plan.showCover && cw > 22f) {
        val cover =
            if (coverBook.matches(Regex("[0-9a-f]{32}")))
                File(ReaderStore.folder(ctx, coverBook), "widget-cover")
                    .takeIf { it.exists() }
                    ?.let { BitmapFactory.decodeFile(it.path) }
            else null
        c.save()
        val rect = RectF(pad, top, pad + cw, top + ch)
        c.clipPath(Path().apply { addRoundRect(rect, 4f, 4f, Path.Direction.CW) })
        if (cover != null) {
            val scale = max(cw / cover.width, ch / cover.height)
            val width = cover.width * scale
            val height = cover.height * scale
            val mid = pad + cw / 2
            c.drawBitmap(
                cover,
                null,
                RectF(mid - width / 2, top, mid + width / 2, top + height),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
            )
        } else {
            box(pad, top, cw, ch, Color(0xff82a995))
            circle(pad + cw * .63f, top + ch * .40f, cw * .21f, vanilla)
            for (i in 0..3) {
                val path =
                    Path().apply {
                        moveTo(pad, top + ch)
                        for (k in 0..35) lineTo(
                            pad + cw * k / 35,
                            top + ch * (.55f + i * .112f + .105f * sin(k * .15f + i * 1.9f)),
                        )
                        lineTo(pad + cw, top + ch)
                        close()
                    }
                linePath(
                    path,
                    listOf(
                        Color(0xff558777),
                        Color(0xff467665),
                        Color(0xff285b53),
                        Color(0xff143836),
                    )[i],
                    0f,
                )
            }
            box(pad + 3f, top, 1f, ch, Color.White.copy(.27f))
        }
        c.restore()
        offset += cw + min(16f, w * .045f)
    }
    val space = w - offset - pad
    val geo = readingContinuationGeometry(h, textScale, plan)
    geo.intro?.let { slot ->
    label(
        if (face.id.isEmpty()) "继续阅读" else "在读",
        offset,
        slot.centerY,
        slot.size / textScale,
        muted,
        space,
    )
    }
    literary = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
    label(
        g.title.ifBlank { "打开书房" },
        offset,
        geo.title.centerY,
        geo.title.size / textScale,
        vanilla,
        space,
        true,
    )
    literary = null
    geo.note?.let { label(g.note.ifBlank { "选择一本书" }, offset, it.centerY, it.size / textScale, muted, space) }
    geo.detail?.let { slot ->
        if (g.at > 0)
            label("上次 " + site.litzs.pulse.ui.minuteTime(g.at), offset, slot.centerY, slot.size / textScale, muted, space)
    }
    val track = space - 40
    if (track > 12) {
        box(offset, geo.progress.centerY - 2, track, 4f, muted.copy(.25f), 3f)
        box(offset, geo.progress.centerY - 2, track * g.a.coerceIn(0, 100) / 100, 4f, accent, 3f)
    }
    right(g.a.toString() + "%", w - pad, geo.progress.centerY, geo.progress.size / textScale, accent, min(space, 38f), true)
}
