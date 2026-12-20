package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*
import site.litzs.pulse.data.*

internal val Paper = Color(0xfff2f4f8)
internal val Print = Color(0xff19283d)
internal val Quiet = Color(0xff617086)
internal val Ink = Paper
internal val Panel = Color.White
internal val Line = Color(0xffe1e6ef)
internal val Fog = Quiet
internal val Lime = Color(0xff3959a5)
internal val Iris = Color(0xff16746c)
internal val Tide = Color(0xff087865)
internal val Copper = Color(0xffac482d)
internal val Plum = Color(0xff765286)
internal val Navy = Color(0xff17283e)
internal val Lilac = Color(0xffabbcff)
internal val Foam = Color(0xff85ddc4)
internal val Apricot = Color(0xffffbd99)
internal val SoftBlue = Color(0xffe4eafa)
internal val SoftSea = Color(0xffd9f2e9)
internal val SoftOrange = Color(0xfffce9dd)
internal val SoftPlum = Color(0xffeee6f4)
internal val Corners = RoundedCornerShape(24.dp)
internal val Cloud = Color(0xffa8b8ce)

internal enum class Mark {
    GRID,
    QUOTA,
    DEVICE,
    MUSIC,
    LIBRARY,
    FOLDER,
    READ,
    WIDGET,
    SETTINGS,
    RSS,
    PC,
    SERVER,
    PLAY,
    PAUSE,
    NEXT,
    BACK,
    DOWN,
    ADD,
    REFRESH,
    MORE,
    HEART,
    CLOCK,
    CLOSE,
    SEARCH,
    EDIT,
    DONE,
    BOOKMARK,
    EYE,
    SORT,
    SEND,
    CLOUD,
    HEADSET,
    NOTE,
    ALERT,
    PIN,
    CHART,
    TRAFFIC,
    COPY,
    SCAN,
    RESET,
    TARGET,
}

/** Shared with the home-screen bitmap. Arrowheads meet the curves at the same point. */
internal fun refreshShape() = Path().apply {
    moveTo(3.9f, 9.1f)
    cubicTo(6.2f, 2.5f, 14.5f, 1.6f, 19f, 7.4f)
    lineTo(20.6f, 9.3f)
    moveTo(15.3f, 9.3f)
    lineTo(20.6f, 9.3f)
    lineTo(20.6f, 4f)
    moveTo(20.1f, 14.9f)
    cubicTo(17.8f, 21.5f, 9.5f, 22.4f, 5f, 16.6f)
    lineTo(3.4f, 14.7f)
    moveTo(8.7f, 14.7f)
    lineTo(3.4f, 14.7f)
    lineTo(3.4f, 20f)
}

private fun resetShape() = Path().apply {
    moveTo(3.4f, 4f)
    lineTo(3.4f, 9.3f)
    lineTo(8.7f, 9.3f)
    moveTo(3.4f, 9.3f)
    lineTo(5f, 7.3f)
    cubicTo(10f, 0.6f, 20.6f, 4f, 20.6f, 12.3f)
    cubicTo(20.6f, 21.7f, 7.2f, 24f, 4.2f, 15.1f)
}

@Composable
internal fun ResetLabel(label: String = "重置") {
    Glyph(Mark.RESET, LocalContentColor.current, 18.dp)
    Spacer(Modifier.width(5.dp))
    Text(label)
}

@Composable
internal fun Glyph(
    mark: Mark,
    tint: Color = Print,
    size: Dp = 23.dp,
    desc: String? = null,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier
            .size(size)
            .then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)
    ) {
        val u = this.size.minDimension / 24
        scale(u, u, Offset.Zero) {
            val st = Stroke(1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun ln(x: Number, y: Number, x2: Number, y2: Number, w: Float = 1.85f) =
                drawLine(
                    tint,
                    Offset(x.toFloat(), y.toFloat()),
                    Offset(x2.toFloat(), y2.toFloat()),
                    w,
                    StrokeCap.Round,
                )
            fun rect(x: Number, y: Number, w: Number, h: Number, r: Float = 2f) =
                drawRoundRect(
                    tint,
                    Offset(x.toFloat(), y.toFloat()),
                    Size(w.toFloat(), h.toFloat()),
                    CornerRadius(r),
                    style = st,
                )
            fun cir(x: Number, y: Number, r: Number, solid: Boolean = false) =
                drawCircle(
                    tint,
                    r.toFloat(),
                    Offset(x.toFloat(), y.toFloat()),
                    style = if (solid) Fill else st,
                )
            fun path(vararg a: Number) {
                val p = Path()
                p.moveTo(a[0].toFloat(), a[1].toFloat())
                for (i in 2 until a.size step 2) p.lineTo(a[i].toFloat(), a[i + 1].toFloat())
                drawPath(p, tint, style = st)
            }
            when (mark) {
                Mark.QUOTA -> {
                    // An open usage dial with a live reading at its centre.
                    drawArc(tint, 136f, 268f, false, Offset(2.25f, 3.25f),
                        Size(19.5f, 19.5f), style = st)
                    ln(12, 13, 16.9, 8.1)
                    cir(12, 13, 2.05, true)
                    ln(9, 20.2, 15, 20.2)
                }
                Mark.TRAFFIC -> {
                    cir(5, 17, 2.65)
                    cir(19, 17, 2.65)
                    cir(12, 5, 2.65)
                    ln(6.4, 14.5, 10.6, 7.5)
                    ln(13.4, 7.5, 17.6, 14.5)
                    ln(8, 17, 16, 17)
                }
                Mark.SCAN -> {
                    path(3, 8, 3, 3, 8, 3)
                    path(16, 3, 21, 3, 21, 8)
                    path(3, 16, 3, 21, 8, 21)
                    path(16, 21, 21, 21, 21, 16)
                    rect(7, 7, 3, 3, .5f)
                    rect(14, 7, 3, 3, .5f)
                    rect(7, 14, 3, 3, .5f)
                    path(14, 14, 14, 17, 17, 17)
                    cir(17, 14, .9, true)
                }
                Mark.COPY -> {
                    rect(8, 8, 12, 13, 2.3f)
                    path(4, 15, 3, 15, 3, 3, 14, 3, 14, 4)
                }
                Mark.GRID -> {
                    rect(3, 3, 7, 7)
                    rect(14, 3, 7, 7)
                    rect(3, 14, 7, 7)
                    rect(14, 14, 7, 7)
                }
                Mark.DEVICE -> {
                    rect(2, 4, 20, 14, 3f)
                    path(5, 12, 8, 12, 10, 8, 13, 15, 16, 10, 19, 10)
                    ln(9, 21, 15, 21)
                }
                Mark.FOLDER -> {
                    path(2.5, 8, 2.5, 5, 9.5, 5, 12, 7.5, 21.5, 7.5, 21.5, 19, 2.5, 19, 2.5, 8)
                    ln(3, 10.5, 21, 10.5)
                }
                Mark.LIBRARY -> {
                    rect(3, 4, 5, 16, 1.4f)
                    ln(12, 4, 12, 20, 2.5f)
                    path(16, 5, 19, 4, 22, 19, 19, 20, 16, 5)
                }
                Mark.MUSIC -> {
                    cir(6, 17, 3)
                    cir(17, 15, 3)
                    path(9, 17, 9, 6, 20, 3, 20, 15)
                    ln(9, 10, 20, 7)
                }
                Mark.READ -> {
                    path(
                        12,
                        20,
                        8,
                        18,
                        2,
                        18,
                        2,
                        4,
                        8,
                        4,
                        12,
                        6,
                        16,
                        4,
                        22,
                        4,
                        22,
                        18,
                        16,
                        18,
                        12,
                        20,
                    )
                    ln(12, 6, 12, 20)
                }
                Mark.WIDGET -> {
                    rect(3, 3, 8, 18, 2.5f)
                    rect(15, 3, 6, 7)
                    rect(15, 14, 6, 7)
                }
                Mark.SETTINGS -> {
                    ln(3, 7, 7, 7)
                    ln(13, 7, 21, 7)
                    cir(10, 7, 3)
                    ln(3, 17, 11, 17)
                    ln(17, 17, 21, 17)
                    cir(14, 17, 3)
                }
                Mark.RSS -> {
                    cir(5, 19, 2, true)
                    listOf(9, 16).forEach { r ->
                        drawArc(
                            tint,
                            -90f,
                            90f,
                            false,
                            Offset(4f - r, 20f - r),
                            Size(2f * r, 2f * r),
                            style = Stroke(2.35f, cap = StrokeCap.Round),
                        )
                    }
                }
                Mark.PC -> {
                    rect(2, 4, 20, 13)
                    ln(12, 17, 12, 21)
                    ln(8, 21, 16, 21)
                }
                Mark.SERVER -> {
                    for (i in listOf(4, 14)) {
                        rect(3, i, 18, 6)
                        cir(7, i + 3, 1, true)
                        ln(13, i + 3, 17, i + 3, 1.35f)
                    }
                }
                Mark.PLAY -> {
                    val p = Path()
                    p.moveTo(7f, 4f)
                    p.lineTo(20f, 12f)
                    p.lineTo(7f, 20f)
                    p.close()
                    drawPath(p, tint)
                }
                Mark.PAUSE -> {
                    ln(8, 6, 8, 18, 3.5f)
                    ln(16, 6, 16, 18, 3.5f)
                }
                Mark.NEXT -> path(9, 5, 16, 12, 9, 19)
                Mark.BACK -> path(15, 5, 8, 12, 15, 19)
                Mark.DOWN -> path(5, 9, 12, 16, 19, 9)
                Mark.ADD -> {
                    ln(4, 12, 20, 12)
                    ln(12, 4, 12, 20)
                }
                Mark.REFRESH -> drawPath(refreshShape(), tint, style = st)
                Mark.RESET -> drawPath(resetShape(), tint, style = st)
                Mark.MORE -> listOf(5, 12, 19).forEach { cir(it, 12, 1.6, true) }
                Mark.CLOCK -> {
                    cir(12, 12, 9)
                    path(12, 7, 12, 12, 16, 14)
                }
                Mark.CLOSE -> {
                    ln(6, 6, 18, 18)
                    ln(6, 18, 18, 6)
                }
                Mark.SEARCH -> {
                    cir(10, 10, 7)
                    ln(15, 15, 21, 21)
                }
                Mark.EDIT -> {
                    path(4, 15, 16, 3, 21, 8, 9, 20, 3, 21, 4, 15)
                    ln(13, 6, 18, 11)
                }
                Mark.DONE -> path(4, 12, 10, 18, 20, 6)
                Mark.BOOKMARK -> path(5, 3, 19, 3, 19, 21, 12, 16, 5, 21, 5, 3)
                Mark.EYE -> {
                    path(2, 12, 7, 6, 17, 6, 22, 12, 17, 18, 7, 18, 2, 12)
                    cir(12, 12, 3)
                }
                Mark.SORT -> {
                    ln(4, 6, 20, 6)
                    ln(4, 12, 15, 12)
                    ln(4, 18, 10, 18)
                }
                Mark.SEND -> {
                    path(6, 10, 12, 16, 18, 10)
                    ln(12, 16, 12, 3)
                    path(3, 16, 3, 21, 21, 21, 21, 16)
                }
                Mark.HEART -> {
                    val p = Path()
                    p.moveTo(12f, 21f)
                    p.cubicTo(-5f, 11f, 4f, -2f, 12f, 7f)
                    p.cubicTo(20f, -2f, 29f, 11f, 12f, 21f)
                    drawPath(p, tint, style = st)
                }
                Mark.CLOUD -> {
                    val p = Path()
                    p.moveTo(7f, 19f)
                    p.cubicTo(-1f, 19f, 1f, 9f, 6f, 9f)
                    p.cubicTo(6f, 1f, 18f, 2f, 18f, 10f)
                    p.cubicTo(24f, 10f, 24f, 19f, 17f, 19f)
                    p.close()
                    drawPath(p, tint, style = st)
                }
                Mark.HEADSET -> {
                    drawArc(tint, 180f, 180f, false, Offset(3f, 3f), Size(18f, 18f), style = st)
                    rect(3, 12, 5, 8)
                    rect(16, 12, 5, 8)
                }
                Mark.NOTE -> {
                    rect(4, 3, 16, 18)
                    ln(8, 8, 16, 8)
                    ln(8, 12, 16, 12)
                    ln(8, 16, 13, 16)
                }
                Mark.ALERT -> {
                    cir(12, 12, 9)
                    ln(12, 7, 12, 13)
                    cir(12, 17, 1, true)
                }
                Mark.PIN ->
                    path(6, 3, 18, 3, 16, 6, 16, 10, 20, 14, 4, 14, 8, 10, 8, 6, 6, 3, 12, 3, 12, 3)
                Mark.CHART -> path(3, 17, 9, 10, 13, 14, 21, 5)
                Mark.TARGET -> {
                    cir(12, 12, 7.5)
                    cir(12, 12, 1.5, true)
                    ln(12, 2, 12, 6)
                    ln(12, 18, 12, 22)
                    ln(2, 12, 6, 12)
                    ln(18, 12, 22, 12)
                }
            }
            if (mark == Mark.PIN) ln(12, 14, 12, 22)
        }
    }
}

@Composable
internal fun Tool(
    mark: Mark,
    desc: String,
    tint: Color = Print,
    bg: Color = Panel,
    click: () -> Unit,
) {
    Box(
        Modifier.size(44.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClickLabel = desc, onClick = click),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(mark, tint, 21.dp, desc)
    }
}

@Composable
internal fun Badge(mark: Mark, color: Color = Lime, bg: Color = SoftBlue, size: Dp = 44.dp) {
    Box(
        Modifier.size(size).background(bg, RoundedCornerShape(size * .34f)),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(mark, color, size * .54f)
    }
}

@Composable
internal fun Small(
    text: String,
    color: Color = Quiet,
    modifier: Modifier = Modifier,
    lines: Int = 2,
) {
    Text(
        text,
        modifier,
        color,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 18.sp,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun Strong(
    text: String,
    size: Int = 16,
    color: Color = Print,
    modifier: Modifier = Modifier,
    lines: Int = 1,
) {
    Text(
        text,
        modifier,
        color,
        fontSize = size.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = (size + 6).sp,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun Caption(text: String, color: Color = Quiet, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        color,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = .8.sp,
        lineHeight = 15.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun PanelBox(
    modifier: Modifier = Modifier,
    color: Color = Panel,
    pad: Int = 18,
    click: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(Corners)
            .background(color)
            .then(if (click != null) Modifier.clickable(onClick = click) else Modifier)
            .padding(pad.dp),
        content = content,
    )
}

@Composable
internal fun Dot(color: Color, diameter: Int = 7) {
    Box(Modifier.size(diameter.dp).background(color, CircleShape))
}

@Composable
internal fun Tag(label: String, tint: Color = Lime, bg: Color = SoftBlue) {
    Box(Modifier.background(bg, CircleShape).padding(horizontal = 10.dp, vertical = 5.dp)) {
        Small(label, tint, lines = 1)
    }
}

@Composable
internal fun Heading(
    label: String,
    meta: String = "",
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Strong(label, 28)
            if (meta.isNotEmpty()) {
                Spacer(Modifier.height(3.dp))
                Small(meta)
            }
        }
        actions()
    }
}

@Composable
internal fun Section(label: String, link: String = "", click: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Strong(label, 18, modifier = Modifier.weight(1f))
        if (link.isNotEmpty())
            Row(
                Modifier.clip(CircleShape).clickable(onClick = click).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Small(link, Lime)
                Spacer(Modifier.width(4.dp))
                Glyph(Mark.NEXT, Lime, 13.dp)
            }
    }
}

@Composable
internal fun Options(labels: List<String>, chosen: Int, select: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        labels.forEachIndexed { i, name ->
            val on = i == chosen
            Box(
                Modifier.clip(CircleShape)
                    .background(if (on) Navy else Panel)
                    .clickable { select(i) }
                    .padding(horizontal = 15.dp, vertical = 10.dp)
            ) {
                Text(
                    name,
                    color = if (on) Color.White else Quiet,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 19.sp,
                )
            }
        }
    }
}

@Composable
internal fun Notice(message: String, danger: Boolean = false, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .background(if (danger) SoftOrange else SoftBlue, RoundedCornerShape(16.dp))
            .padding(13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val tint = if (danger) Copper else Lime
        Glyph(if (danger) Mark.ALERT else Mark.NOTE, tint, 18.dp)
        Small(message, tint, Modifier.weight(1f), 6)
    }
}

@Composable
internal fun Spark(
    values: List<Float>,
    tint: Color,
    modifier: Modifier,
    area: Boolean = true,
    fixed: Boolean = false,
) {
    Canvas(modifier) {
        if (values.isEmpty()) return@Canvas
        val hi = if (fixed) 100f else max(10f, (values.maxOrNull() ?: 100f) * 1.13f)
        val w = size.width - 6.dp.toPx()
        val step = w / (values.size - 1).coerceAtLeast(1)
        val p = Path()
        fun py(v: Float) =
            size.height - 3.dp.toPx() - (v / hi).coerceIn(0f, 1f) * (size.height - 6.dp.toPx())
        values.forEachIndexed { i, v ->
            val x = 3.dp.toPx() + i * step
            if (i == 0) p.moveTo(x, py(v)) else p.lineTo(x, py(v))
        }
        drawPath(
            p,
            tint,
            style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        val end = Offset(3.dp.toPx() + step * values.lastIndex, py(values.last()))
        if (area) {
            p.lineTo(end.x, size.height)
            p.lineTo(3.dp.toPx(), size.height)
            p.close()
            drawPath(
                p,
                Brush.verticalGradient(listOf(tint.copy(alpha = .26f), tint.copy(alpha = .015f))),
            )
        }
        drawCircle(tint, 2.8.dp.toPx(), end)
    }
}

internal fun minuteTime(t: Long?): String {
    if (t == null || t <= 0) return "暂无记录"
    val dt = Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault())
    return DateTimeFormatter.ofPattern(
            if (dt.toLocalDate() == LocalDate.now()) "HH:mm" else "MM/dd HH:mm"
        )
        .format(dt)
}

internal fun value(v: Double?) = v?.let { it.roundToInt().toString() + "%" } ?: "—"

internal fun formatTraffic(k: Double) =
    if (k >= 1024) "%.1f MB/s".format(k / 1024) else k.roundToInt().toString() + " KB/s"

internal val screenPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 9.dp, bottom = 26.dp)
