package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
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
    val lineH = min(30f, max(14f, heightDp * .18f))
    val fits = (heightDp * .72f / (lineH * .80f)).toInt().coerceIn(1, 6)
    val base = (heightDp * .56f / lineH).toInt().coerceIn(1, fits)
    return if (detail) (base + 2).coerceAtMost(fits) else base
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
    val names = listOf("续读", "摘录", "七日足迹")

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
            opt.optInt("kind").coerceIn(0, 2),
            opt.optString("book"),
            opt.optString("mark"),
            opt.optBoolean("detail", false),
        )
    }

    fun save(c: Context, id: Int, config: ReadingFace) {
        if (!owns(c, id)) return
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
        ShelfCards.redraw(c, Part.READER)
        WidgetListChanges.invalidate()
    }

    fun forget(c: Context, id: Int) {
        prefs(c).edit().remove(id.toString()).apply()
    }

    fun current(c: Context, config: ReadingFace, default: Glimpse): Glimpse {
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
        val note = Notebook.byId(c, config.id, config.annotation)
        return g.copy(note = note?.text.orEmpty().take(320), a = note?.point?.percent ?: 0)
    }

    suspend fun target(c: Context, id: Int): Volume? =
        withContext(Dispatchers.IO) {
            if (!owns(c, id)) return@withContext null
            val face = face(c, id)
            if (site.litzs.pulse.reader.ShelfFolders.hidden(c,face.id.ifBlank { ReaderStore.last(c) })) return@withContext null
            val v =
                runCatching { ReaderStore.load(c, face.id) }.getOrNull() ?: return@withContext null
            if (face.kind != 1) return@withContext v
            val entry = Notebook.byId(c, v.id, face.annotation) ?: return@withContext v
            val p = entry.point
            v.copy(
                page = p.section.coerceIn(v.pages.indices),
                offset = p.offset,
                location = p.cfi,
                percent = p.percent,
            )
        }
}

internal fun Board.reading(ctx: Context, face: ReadingFace, g: Glimpse) {
    val ink = Color(0xff193a3b)
    val vanilla = Color(0xfffff1d8)
    val accent = Color(0xfff8c684)
    val muted = Color(0xffc4dace)
    val plan = readingCardPlan(w, h, ctx.resources.configuration.fontScale, face.detail)
    val small = h < 94f || w < 142f || plan.compact
    if (face.kind == 2) {
        base(Color(0xffe0eded))
        label(
            if (plan.showDetail) ("近七天 · " + readingDaySummary(g.values))
            else "近七天",
            pad,
            h * .18f,
            if (small) 10f else 13f,
            Tide,
            room,
        )
        literary = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
        label(g.title, pad, h * .40f, min(24f, h * .20f), ink, room, true)
        literary = null
        val step = room / 7
        val peak = max(60, g.values.maxOrNull() ?: 1)
        g.values.take(7).forEachIndexed { i, value ->
            val y = h * (if (small) .88f else .78f)
            val x = pad + (i + .5f) * step
            val ht = max(3f, h * .24f * value / peak)
            val bw = min(step * .58f, 20f)
            box(
                x - bw / 2,
                y - ht,
                bw,
                ht,
                if (i == 6) Copper else if (value > 0) Tide else Tide.copy(.22f),
                6f,
            )
            if (plan.showDayLabels)
                center(
                    if (i == 6) "今" else g.labels.getOrNull(i).orEmpty(),
                    x,
                    h * .88f,
                    10f,
                    ink,
                    step,
                )
        }
        return
    }
    if (face.kind == 1) {
        base(Color(0xfffaf1dd))
        val paper = Color(0xffb58048)
        val body = g.note.replace(Regex("\\s+"), " ").trim().ifBlank { "选择一段喜欢的摘录" }
        val left = pad + 8f
        box(pad, h * .16f, 2.5f, h * .49f, paper, 1.5f)
        literary = ctx.resources.getFont(R.font.lxgw_wenkai_regular)
        val lineH = min(30f, max(14f, h * .18f))
        val rows = readingExcerptRows(h, plan.showDetail)
        val brush =
            TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                typeface = literary
                textSize = lineH * .72f * textScale
                color = android.graphics.Color.rgb(25, 58, 59)
            }
        val block =
            StaticLayout.Builder.obtain(body, 0, body.length, brush, max(4, (room - 10).toInt()))
                .setMaxLines(rows)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.11f)
                .build()
        c.save()
        c.translate(left, max(3f, (h * .79f - block.height) / 2))
        block.draw(c)
        c.restore()
        literary = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
        label(
            "《" + g.title.ifBlank { "读书摘录" } + "》",
            pad + 2,
            h * .84f,
            min(if (plan.denseText) 12f else 14f, h * .14f),
            paper,
            room,
        )
        return
    }
    base(ink)
    val key = face.id.ifBlank { ReaderStore.last(ctx) }.takeUnless {
        site.litzs.pulse.reader.ShelfFolders.hidden(ctx,it)
    }.orEmpty()
    val cw = min(w * .295f, (h - 22f) * .7f)
    val ch = cw * 1.435f
    val top = (h - ch) * .5f
    var offset = pad
    if (plan.showCover && cw > 22f) {
        val cover =
            if (key.matches(Regex("[0-9a-f]{32}")))
                File(ReaderStore.folder(ctx, key), "widget-cover")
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
    label(
        if (face.id.isEmpty()) "继续阅读" else "在读",
        offset,
        h * .20f,
        min(13f, h * .15f),
        muted,
        space,
    )
    literary = ctx.resources.getFont(R.font.lxgw_wenkai_medium)
    label(
        g.title.ifBlank { "打开书房" },
        offset,
        h * (if (small) .49f else .415f),
        min(23f, h * .2f),
        vanilla,
        space,
        true,
    )
    literary = null
    if (plan.showNote) label(g.note.ifBlank { "选择一本书" }, offset, h * .62f, 12f, muted, space)
    if (plan.showDetail && g.at > 0)
        label("上次 " + site.litzs.pulse.ui.minuteTime(g.at), offset, h * .715f, min(11f, h * .09f), muted, space)
    val track = space - 40
    if (track > 12) {
        box(offset, h * .813f - 2, track, 4f, muted.copy(.25f), 3f)
        box(offset, h * .813f - 2, track * g.a.coerceIn(0, 100) / 100, 4f, accent, 3f)
    }
    right(g.a.toString() + "%", w - pad, h * .815f, 12f, accent, min(space, 38f), true)
}
