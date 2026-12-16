package site.litzs.pulse.widget

import android.content.Context
import android.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

internal class Board(val c: Canvas, val w: Float, val h: Float, val textScale: Float = 1f) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    var literary: Typeface? = null
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val heavy = Typeface.create("sans-serif", Typeface.BOLD)
    val pad = min(18f, max(10f, w * .05f))
    val room = w - 2 * pad

    private fun paint(color: Color, stroke: Float = 0f): Paint {
        p.color = color.toArgb()
        p.style = if (stroke == 0f) Paint.Style.FILL else Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = stroke
        return p
    }

    fun box(x: Float, y: Float, width: Float, height: Float, color: Color, r: Float = 0f) {
        if (width > 0 && height > 0)
            c.drawRoundRect(x, y, x + width, y + height, r, r, paint(color))
    }

    fun line(x: Float, y: Float, x1: Float, y1: Float, color: Color, thick: Float = 1f) {
        c.drawLine(x, y, x1, y1, paint(color, thick))
    }

    fun circle(x: Float, y: Float, r: Float, color: Color, stroke: Float = 0f) {
        if (r > 0) c.drawCircle(x, y, r, paint(color, stroke))
    }

    fun linePath(path: Path, color: Color, stroke: Float) {
        c.drawPath(path, paint(color, stroke))
    }

    fun arc(x: Float, y: Float, r: Float, start: Float, sweep: Float, color: Color, stroke: Float) {
        if (r > 0 && sweep > 0)
            c.drawArc(x - r, y - r, x + r, y + r, start, sweep, false, paint(color, stroke))
    }

    fun label(
        str: String,
        x: Float,
        y: Float,
        size: Float,
        color: Color,
        max: Float,
        bold: Boolean = false,
        align: Paint.Align = Paint.Align.LEFT,
    ) {
        if (str.isEmpty() || max <= 3f) return
        paint(color)
        p.typeface = literary ?: if (bold) heavy else medium
        p.textSize = size.coerceAtLeast(6f) * textScale
        p.textAlign = align
        val measured = p.measureText(str)
        if (measured > max)
            p.textSize *=
                if (str.contains("%")) (max / measured * .98f).coerceAtLeast(.55f)
                else max(.8f, max / measured)
        val fits = p.measureText(str) <= max
        val text =
            if (fits) str
            else
                str.take(
                    p.breakText(str, true, (max - p.measureText("…")).coerceAtLeast(0f), null)
                ) + "…"
        c.drawText(text, x, y - (p.ascent() + p.descent()) / 2, p)
    }

    fun center(
        s: String,
        x: Float,
        y: Float,
        size: Float,
        color: Color,
        width: Float,
        bold: Boolean = false,
    ) = label(s, x, y, size, color, width, bold, Paint.Align.CENTER)

    fun right(
        s: String,
        x: Float,
        y: Float,
        size: Float,
        color: Color,
        width: Float,
        bold: Boolean = false,
    ) = label(s, x, y, size, color, width, bold, Paint.Align.RIGHT)

    fun time(y: Float, at: Long?, tint: Color) {
        val x = w - pad - 6
        val checkpoint = c.save()
        c.translate(x - 8f, y - 8f)
        c.scale(2f / 3f, 2f / 3f)
        linePath(refreshShape().asAndroidPath(), tint, 2f)
        c.restoreToCount(checkpoint)
        if (w > 202)
            right(if (at != null && at > 0) minuteTime(at) else "待更新", x - 12, y, 10.6f, tint, 74f)
    }

    fun wave(values: List<Float>, x: Float, y: Float, width: Float, height: Float, tint: Color) {
        if (width < 9 || height < 5) return
        if (values.isEmpty()) {
            line(x, y + height * .5f, x + width, y + height * .5f, tint.copy(alpha = .28f), 1.1f)
            return
        }
        val hi = max(8f, (values.maxOrNull() ?: 0f) * 1.1f)
        val path = Path()
        var end = 0f
        values.forEachIndexed { i, v ->
            val xx = x + width * i / (values.size - 1).coerceAtLeast(1)
            end = y + height * (1 - (v / hi).coerceIn(0f, 1f))
            if (i == 0) path.moveTo(xx, end) else path.lineTo(xx, end)
        }
        linePath(path, tint, min(2.6f, max(1.5f, height * .034f)))
        if (values.size > 1) {
            path.lineTo(x + width, y + height)
            path.lineTo(x, y + height)
            path.close()
            linePath(path, tint.copy(alpha = .135f), 0f)
            circle(x + width, end, 2.1f, tint)
        }
    }

    fun base(color: Color) {
        val r = min(24f, h * .19f)
        c.clipPath(Path().apply { addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW) })
        c.drawColor(color.toArgb())
    }

    fun dormant(part: Part, msg: String = "已关闭") {
        base(Navy)
        center(part.title, w * .5f, h * .38f, 16f, Color.White, room, true)
        center(msg, w * .5f, h * .65f, 12f, Cloud, room)
    }

    fun shelf(part: Part, g: Glimpse) {
        if (part == Part.TRAFFIC) {
            traffic(g)
            return
        }
        val reader = part == Part.READER
        val music = part == Part.MUSIC
        val bg =
            when (part) {
                Part.READER -> Color(0xffede6f6)
                Part.MUSIC -> Color(0xfff5dfd1)
                else -> Color(0xff153d3a)
            }
        val ink = if (reader || music) Print else Color.White
        val tint =
            when (part) {
                Part.READER -> Plum
                Part.MUSIC -> Copper
                else -> Foam
            }
        val small = w < 205f
        val top = min(22f, h * .19f)
        val big = h >= 116f
        base(bg)
        if (reader) {
            val a = if (small) w * .72f else w * .67f
            for (i in 0..5) {
                val x = a + i * (w - a) / 7
                val t = h * (.14f + .04f * (i % 3))
                val color =
                    listOf(Plum, Color(0xff51699a), Color(0xffb3665c), Color(0xff527779))[i % 4]
                val bw = (w - a) / 8.3f
                c.save()
                if (i == 4) c.rotate(-9f, x, h * .8f)
                box(x, t, bw, h * .85f - t, color, bw * .22f)
                if (i % 2 == 0) box(x + bw * .17f, t + 6, bw * .66f, 2f, bg, 1f)
                box(x + bw * .18f, h * .77f, bw * .64f, 2f, bg, 1f)
                c.restore()
            }
            val l = a - pad - 10
            label("继续阅读", pad, top, 12f, Plum, l, true)
            label(g.title.ifBlank { "打开书架" }, pad, h * .44f, min(21f, h * .17f), ink, l, true)
            if (big) label(g.note, pad, h * .60f, 11f, tint, l)
            label(if (g.at == 0L) "导入电子书" else "已读 " + g.a + "%", pad, h * .77f, 12f, tint, l, true)
            box(pad, h * .89f, room, 3.5f, tint.copy(alpha = .17f), 4f)
            box(pad, h * .89f, room * g.a / 100f, 3.5f, tint, 4f)
        } else if (music) {
            val r = min(h * .39f, w * .234f)
            val x = w - .87f * r
            val y = h * .655f
            circle(x, y, r, Navy)
            for (i in 0..13) circle(
                x,
                y,
                r * (.43f + i * .04f),
                Color.White.copy(alpha = .16f),
                .6f,
            )
            circle(x, y, .38f * r, Apricot)
            circle(x, y, .08f * r, Navy)
            arc(x, y, r * .60f, 183f, 54f, Color.White.copy(alpha = .08f), .43f * r)
            val l = w - pad - r * 1.95f
            label("音乐库", pad, top, 12.5f, tint, l, true)
            time(top, g.at, tint)
            label((g.b + g.a).toString() + " 首待入库", pad, h * .44f, min(h * .18f, 22f), ink, l, true)
            if (big)
                label(g.title.ifEmpty { g.note.ifEmpty { "打开选曲" } }, pad, h * .61f, 12f, ink, l)
            label(
                "已入库 " + g.c + if (g.d > 0) "  ·  失败 " + g.d else "",
                pad,
                h * .81f,
                11.5f,
                tint,
                l,
            )
        } else {
            label("FreshRSS", pad, top, 13f, ink, room * .6f, true)
            time(top, g.at, tint)
            val detail = h >= 186f && !small
            val main = if (g.at > 0) g.a.toString() else "—"
            val stats =
                if (g.at > 0) g.d.toString() + " 组  ·  " + g.c + " 源  ·  " + g.b + " 异常"
                else "打开订阅维护"
            val vals = g.values
            val high = vals.firstOrNull()?.coerceAtLeast(1) ?: 1
            if (detail) {
                label(main, pad, h * .278f, min(h * .206f, 54f), ink, room * .51f, true)
                label("未读文章", pad, h * .427f, 12f, tint, room * .46f)
                val start = pad + room * .5f
                val length = w - pad - start
                label(
                    if (g.services > 0) "服务  " + g.ready + " / " + g.services else "服务器",
                    start,
                    h * .235f,
                    13f,
                    if (g.ready < g.services) Apricot else tint,
                    length,
                    true,
                )
                label(
                    g.note.ifBlank { g.videoCount.toString() + " 个视频源" },
                    start,
                    h * .379f,
                    12f,
                    ink,
                    length,
                )
                val n = vals.size.coerceAtMost(if (h > 253) 4 else 3)
                if (n == 0) label("同步后查看分类未读", pad, h * .65f, 12f, tint, room)
                for (i in 0 until n) {
                    val yy = h * (.5f + .33f * (i + .5f) / n)
                    val x = pad + room * .375f
                    val len = room * .466f
                    val color = if (i == 0) Apricot else Foam
                    val th = min(8f, h * .025f)
                    label(
                        g.labels.getOrNull(i) ?: "分类 " + (i + 1),
                        pad,
                        yy,
                        11.8f,
                        ink,
                        room * .342f,
                    )
                    box(x, yy - th / 2, len, th, ink.copy(alpha = .12f), 6f)
                    box(x, yy - th / 2, len * vals[i] / high, th, color, 6f)
                    right(vals[i].toString(), w - pad, yy, 12.5f, color, room * .15f, true)
                }
                label(stats, pad, h * .916f, 11.8f, if (g.b > 0) Apricot else tint, room)
            } else {
                val start = if (small) w * .56f else w * .44f
                val width = w - pad - start
                val n = if (small) 0 else min(3, vals.size)
                label(main, pad, h * .46f, min(h * .264f, 38f), ink, start - pad - 4, true)
                if (big) label("未读文章", pad, h * .654f, 11f, tint, start - pad)
                if (n > 0 && h >= 105f && g.labels.size >= n) {
                    for (i in 0 until n) {
                        val yy = h * (.275f + .475f * (i + .5f) / n)
                        val col = if (i == 0) Apricot else Foam
                        label(g.labels[i], start, yy, 10.5f, ink, width * .45f)
                        val x = start + width * .5f
                        box(x, yy - 2.4f, width * .3f, 4.8f, ink.copy(alpha = .12f), 3f)
                        box(x, yy - 2.4f, width * .3f * vals[i] / high, 4.8f, col, 3f)
                        right(vals[i].toString(), w - pad, yy, 11.5f, col, width * .19f, true)
                    }
                } else if (vals.isNotEmpty()) {
                    val bar = width / min(9, vals.size)
                    vals.take(9).forEachIndexed { i, v ->
                        val height = 2 + h * .35f * v / high
                        box(
                            start + bar * i,
                            h * .705f - height,
                            min(19f, bar * .64f),
                            height,
                            if (i == 0) Apricot else Foam,
                            3f,
                        )
                    }
                }
                label(stats, pad, h * .86f, 11.6f, if (g.b > 0) Apricot else tint, room)
            }
        }
    }

    companion object {
        fun render(
            context: Context,
            width: Float,
            height: Float,
            budget: Int,
            draw: Board.() -> Unit,
        ): Bitmap {
            val w = width.coerceIn(75f, 920f)
            val h = height.coerceIn(52f, 730f)
            val scale =
                min(
                    context.resources.displayMetrics.density,
                    sqrt(budget.coerceAtLeast(5000) / (w * h)),
                )
            val b =
                Bitmap.createBitmap(
                    max(1, (w * scale).roundToInt()),
                    max(1, (h * scale).roundToInt()),
                    Bitmap.Config.ARGB_8888,
                )
            val c = Canvas(b)
            c.scale(b.width / w, b.height / h)
            Board(c, w, h, context.resources.configuration.fontScale.coerceIn(.94f, 1.13f)).draw()
            return b
        }
    }
}
