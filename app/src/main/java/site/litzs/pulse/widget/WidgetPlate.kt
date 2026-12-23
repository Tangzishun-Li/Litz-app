package site.litzs.pulse.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import androidx.compose.ui.graphics.Color
import kotlin.math.*
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.data.savedPcMetrics
import site.litzs.pulse.ui.*

internal data class DeviceReading(
    val device: Device,
    val cpu: Double?,
    val ram: Double?,
    val at: Long?,
    val history: List<Float>,
    val disk: Double? = null,
)

internal fun widgetReadings(settings: SettingsState, devices: List<Device>) =
    devices.map { device ->
        if (device.node == "pc") {
            val pc = settings.savedPcMetrics
            DeviceReading(device, pc?.cpu, pc?.memoryPercent?.toDouble(), pc?.at, emptyList())
        } else {
            val n = settings.fleet?.nodes?.get(device.node)
            DeviceReading(device, n?.cpu, n?.memory, n?.seen, n?.history.orEmpty(), n?.disk)
        }
    }

private fun percent(v: Double?) = v?.roundToInt()?.toString()?.plus("%") ?: "—"

internal fun deviceDescription(rows: List<DeviceReading>) =
    rows.joinToString("。") {
        "${it.device.title}，CPU ${percent(it.cpu)}，内存 ${percent(it.ram)}，最近采样 ${pulseTime(it.at)}"
    }

/** Per-card data fingerprint: only a real device reading change completes a pending refresh. */
internal fun deviceDataToken(settings: SettingsState): String = buildString {
    val pc = settings.savedPcMetrics
    append(pc?.id).append('|').append(pc?.at).append('|').append(pc?.cpu).append('|')
        .append(pc?.memoryPercent)
    settings.fleet?.nodes?.toSortedMap()?.forEach { (key, node) ->
        append('|').append(key).append(':').append(node?.seen).append(':')
            .append(node?.cpu).append(':').append(node?.memory).append(':').append(node?.disk)
    }
}

internal object WidgetPlate {
    fun render(
        context: Context,
        face: Face,
        rows: List<DeviceReading>,
        width: Float,
        height: Float,
        now: Long = System.currentTimeMillis() / 1000,
        style: PlateStyle = PlateStyle(),
        budget: Int = widgetPixels(context, 1),
        notice: RefreshNotice? = null,
        refreshEnabled: Boolean = true,
    ): Bitmap =
        Board.render(context, width, height, budget, notice = notice, refreshEnabled = refreshEnabled) {
            if (rows.isEmpty()) {
                dormant(Part.DEVICES, "请选择显示的设备")
                return@render
            }
            val f = face
            base(face.bg)
            val ink = f.ink
            val muted = ink.copy(alpha = .68f)
            val accent = f.accent
            val title = style.title(face)
            val n = rows.size
            val compactMode = h < 90f
            val titleText = compactDeviceTitle(title, n, compactMode)
            val header = min(32f, h * .24f)
            val headerY = header * .59f
            val top = header + 2f
            val usable = h - top - min(14f, h * .08f)
            val stamp = rows.mapNotNull { it.at }.maxOrNull()
            val bigText = textScale > 1.22f
            val noticeActive = notice?.visible == true
            if (style.showArt && f == Face.PAPER) {
                for (i in 0..11) {
                    val path = Path()
                    path.moveTo(w * .46f + i * 7f, -5f)
                    path.cubicTo(
                        w * .67f + i * 6f,
                        h * .20f,
                        w * .91f + i * 4f,
                        h * .05f,
                        w + i * 6f,
                        h * .55f,
                    )
                    linePath(path, accent.copy(alpha = .11f), .8f)
                }
            }
            if (style.showArt && f == Face.TERMINAL) {
                for (i in 1..4) circle(
                    w * .68f,
                    h * .73f,
                    (.32f + i * .06f) * w,
                    accent.copy(alpha = .10f),
                    .8f,
                )
            }
            if (style.showArt && f == Face.ORBIT) {
                for (i in 0..4) {
                    val path = Path()
                    path.moveTo(w * .41f, -7f + i * 4f)
                    path.cubicTo(w * .54f, 20f + i * 4, w * .6f, -14f + i * 4, w * .78f, 4f + i * 4)
                    linePath(path, accent.copy(alpha = .12f), 1.05f)
                }
            }
            val pc = rows.firstOrNull { it.device.node == "pc" }
            val pcTag = pc != null && rows.size > 1 && room > 227f
            if (titleText.isNotEmpty())
                label(
                    titleText,
                    pad,
                    headerY,
                    min(14f, header * .52f),
                    ink,
                    room - when {
                        pcTag -> 162f
                        w > 202 -> if (noticeActive) 98f else 74f
                        else -> if (noticeActive) 58f else 30f
                    },
                    true,
                )
            else if (w > 160f) {
                listOf(4, 12, 7, 16, 10, 4).forEachIndexed { i, v ->
                    line(
                        pad + i * 4,
                        headerY - v * .35f,
                        pad + i * 4,
                        headerY + v * .35f,
                        accent,
                        2f,
                    )
                }
            }
            if (pcTag)
                right(
                    "主电脑 " + (pc?.at?.let(::minuteTime) ?: "待采样"),
                    w - pad - 67,
                    headerY,
                    10f,
                    muted,
                    88f,
                )
            time(headerY, stamp, muted)
            fun age(r: DeviceReading): String {
                val t = r.at ?: return "待采样"
                return if (now - t > 75 || r.device.node == "pc") "上次 " + minuteTime(t)
                else minuteTime(t)
            }
            fun marker(r: DeviceReading) = if (r.at == null || now - r.at > 75) muted else accent
            fun seg(x: Float, y: Float, l: Float, th: Float, v: Double?, color: Color, num: Int) {
                val k = l / num
                for (i in 0 until num) {
                    val fill = ((v ?: 0.0) / 100 * num - i).toFloat().coerceIn(0f, 1f)
                    box(x + i * k, y, k * .78f, th, face.surface, 1.5f)
                    box(x + i * k, y, k * .78f * fill, th, color, 1.5f)
                }
            }
            val palette =
                listOf(
                    SoftBlue,
                    SoftSea,
                    SoftOrange,
                    SoftPlum,
                    Color(0xffe1efee),
                    Color(0xfff7e4ec),
                )
            if (compactMode) {
                // The Glance action bar reserves its own 48dp below this bitmap.
                // Keep each face's identity and several devices instead of one uniform strip.
                val shown = rows.take(WidgetCards.deviceCompactShown(f, n))
                val count = shown.size.coerceAtLeast(1)
                val bottom = h - min(14f, h * .08f)
                val areaH = (bottom - top).coerceAtLeast(18f)
                val coral = if (f == Face.TERMINAL) Apricot else Copper
                when (f) {
                    Face.ORBIT -> {
                        val colW = room / count
                        val cy = top + areaH * .42f
                        val radius = min(areaH * .31f, colW * .27f).coerceAtLeast(5f)
                        val stroke = max(1.4f, radius * .23f)
                        val innerStroke = max(1.2f, stroke * .72f)
                        shown.forEachIndexed { i, r ->
                            val cx = pad + colW * (i + .5f)
                            arc(cx, cy, radius, -90f, 360f, f.surface, stroke)
                            r.cpu?.let {
                                arc(cx, cy, radius, -90f, (it.coerceIn(0.0, 100.0) * 3.6).toFloat(), accent, stroke)
                            }
                            val inner = radius * .68f
                            arc(cx, cy, inner, -90f, 360f, f.surface, innerStroke)
                            r.ram?.let {
                                arc(cx, cy, inner, -90f, (it.coerceIn(0.0, 100.0) * 3.6).toFloat(), coral, innerStroke)
                            }
                            center(percent(r.cpu), cx, cy, min(9f, radius * .58f), ink, radius * 1.6f, true)
                            center(
                                r.device.short,
                                cx,
                                top + areaH * .89f,
                                min(9.5f, colW * .17f),
                                ink,
                                colW - 3f,
                                true,
                            )
                        }
                    }
                    Face.PAPER -> {
                        val rowH = areaH / count
                        val valueW = room * .24f
                        val barX = pad + room * .22f
                        val barW = (room - room * .22f - valueW - 4f).coerceAtLeast(18f)
                        val th = min(3.4f, rowH * .17f).coerceAtLeast(1.8f)
                        shown.forEachIndexed { i, r ->
                            val y = top + rowH * (i + .5f)
                            label(r.device.short, pad, y, min(9.5f, rowH * .42f), ink, room * .21f, true)
                            seg(barX, y - rowH * .16f - th / 2, barW, th, r.cpu, accent, 12)
                            seg(barX, y + rowH * .16f - th / 2, barW, th, r.ram, coral, 12)
                            right(
                                percent(r.cpu) + "/" + percent(r.ram),
                                w - pad,
                                y,
                                min(9f, rowH * .38f),
                                ink,
                                valueW,
                                true,
                            )
                        }
                    }
                    Face.TERMINAL -> {
                        val colW = room / count
                        val barTop = top + areaH * .18f
                        val barBottom = top + areaH * .72f
                        val barH = (barBottom - barTop).coerceAtLeast(8f)
                        val bw = min(6.5f, colW * .13f).coerceAtLeast(3f)
                        shown.forEachIndexed { i, r ->
                            val x = pad + colW * i + colW * .14f
                            label(r.device.short, x, top + areaH * .09f, min(9f, colW * .18f), ink, colW - 5f, true)
                            box(x, barBottom - barH, bw, barH, f.surface, 2f)
                            val cf = barH * ((r.cpu ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
                            box(x, barBottom - cf, bw, cf, accent, 2f)
                            val rx = x + bw + 2f
                            box(rx, barBottom - barH, bw, barH, f.surface, 2f)
                            val rf = barH * ((r.ram ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
                            box(rx, barBottom - rf, bw, rf, Apricot, 2f)
                            label(
                                percent(r.cpu) + "·" + percent(r.ram),
                                x,
                                top + areaH * .91f,
                                min(8.5f, colW * .17f),
                                ink,
                                colW - 4f,
                            )
                        }
                    }
                    Face.GRAPH -> {
                        val rowH = areaH / count
                        val waveX = pad + room * .20f
                        val valueW = room * .27f
                        val waveW = (room - room * .20f - valueW - 4f).coerceAtLeast(20f)
                        val tones = listOf(Foam, Lilac, Apricot, accent)
                        val wh = (rowH * .54f).coerceAtLeast(4f)
                        shown.forEachIndexed { i, r ->
                            val y = top + rowH * (i + .5f)
                            label(r.device.short, pad, y, min(9.5f, rowH * .42f), ink, room * .19f, true)
                            wave(r.history, waveX, y - wh * .5f, waveW, wh, tones[i % tones.size])
                            right(
                                percent(r.cpu) + "/" + percent(r.ram),
                                w - pad,
                                y,
                                min(9f, rowH * .38f),
                                ink,
                                valueW,
                                true,
                            )
                        }
                    }
                    Face.BLOCKS -> {
                        val gap = 3f
                        val cellW = ((room - gap * (count - 1)) / count).coerceAtLeast(18f)
                        shown.forEachIndexed { i, r ->
                            val x = pad + i * (cellW + gap)
                            box(x, top, cellW, areaH, palette[i % palette.size], min(areaH * .27f, 10f))
                            label(
                                r.device.short,
                                x + 4f,
                                top + areaH * .25f,
                                min(9.5f, areaH * .185f),
                                ink,
                                cellW - 7f,
                                true,
                            )
                            label(
                                "C " + percent(r.cpu),
                                x + 4f,
                                top + areaH * .55f,
                                min(9f, areaH * .17f),
                                ink,
                                cellW - 7f,
                                true,
                            )
                            label(
                                "M " + percent(r.ram),
                                x + 4f,
                                top + areaH * .80f,
                                min(8.5f, areaH * .16f),
                                Lime,
                                cellW - 7f,
                            )
                        }
                    }
                    Face.TABLE -> {
                        val rowH = areaH / count
                        val colW = room * .17f
                        val startX = w - pad - colW * 3f
                        val nameW = (startX - pad - 4f).coerceAtLeast(24f)
                        shown.forEachIndexed { i, r ->
                            val y = top + rowH * (i + .5f)
                            if (i > 0) line(pad, top + rowH * i, w - pad, top + rowH * i, face.surface, .7f)
                            label(r.device.short, pad, y, min(9.5f, rowH * .46f), ink, nameW, true)
                            listOf(percent(r.cpu), percent(r.ram), percent(r.disk)).forEachIndexed { j, value ->
                                right(
                                    value,
                                    startX + colW * (j + 1) - 2f,
                                    y,
                                    min(9f, rowH * .42f),
                                    ink,
                                    colW - 2f,
                                    j == 0,
                                )
                            }
                        }
                    }
                }
                return@render
            }
            val cells = WidgetCards.deviceCells(n, room, h, f, textScale)
            val cellW = room / cells
            val cellH = usable / ceil(n.toFloat() / cells)
            val tight = cellW < (if (bigText) 82f else 60f) || cellH < (if (bigText) 52f else 39f)
            val low = h < (if (bigText) 102f else 93f)
            if (!tight && !low && f in listOf(Face.ORBIT, Face.TERMINAL, Face.BLOCKS)) {
                rows.forEachIndexed { i, r ->
                    val row = i / cells
                    val last = min(cells, n - row * cells)
                    val cw = room / last
                    val cx = pad + cw * ((i % cells) + .5f)
                    val cy = top + cellH * row
                    val tall = cellH >= 98
                    val cluster = n == 1 || last == 1
                    val labelW = cw - 7
                    val number = if (cluster) min(35f, cellH * .27f) else min(22f, cellH * .22f)
                    val cpu = percent(r.cpu)
                    val ram = percent(r.ram)
                    val coral = if (f == Face.TERMINAL) Apricot else Copper
                    if (cellH < 73f && f != Face.BLOCKS) {
                        val rad = min(cellH * .32f, cw * .162f)
                        val x = cx - cw * .48f
                        val y = cy + cellH * .5f
                        val meter = x + rad + 1
                        val tx = meter + rad + 5
                        val tw = cx + cw * .48f - tx
                        if (f == Face.ORBIT) {
                            listOf(r.cpu, r.ram).forEachIndexed { j, v ->
                                val rr = rad - j * rad * .34f
                                arc(meter, y, rr, -90f, 360f, f.surface, rad * .226f)
                                if (v != null)
                                    arc(
                                        meter,
                                        y,
                                        rr,
                                        -90f,
                                        (v * 3.6).toFloat(),
                                        if (j == 0) accent else coral,
                                        rad * .226f,
                                    )
                            }
                        } else {
                            listOf(r.cpu, r.ram).forEachIndexed { j, v ->
                                val xx = x + rad * (.22f + j)
                                val ht = rad * 2.15f
                                val fill = ht * ((v ?: 0.0) / 100f).toFloat()
                                box(xx, y - ht / 2, rad * .58f, ht, f.surface, 3f)
                                box(
                                    xx,
                                    y + ht / 2 - fill,
                                    rad * .58f,
                                    fill,
                                    if (j == 0) accent else coral,
                                    3f,
                                )
                            }
                        }
                        label(
                            r.device.short,
                            tx,
                            cy + cellH * .21f,
                            min(12f, cellH * .24f),
                            ink,
                            tw,
                            true,
                        )
                        label(
                            "CPU " + cpu,
                            tx,
                            cy + cellH * .51f,
                            min(11.5f, cellH * .23f),
                            accent,
                            tw,
                            true,
                        )
                        label(
                            "内存 " + ram,
                            tx,
                            cy + cellH * .79f,
                            min(11.5f, cellH * .23f),
                            coral,
                            tw,
                        )
                    } else if (f == Face.BLOCKS) {
                        val l = cx - cw / 2 + 3
                        box(
                            l,
                            cy + 2,
                            cw - 6,
                            cellH - 4,
                            palette[i % palette.size],
                            min(cellH * .21f, 17f),
                        )
                        val inner = cw - 22
                        label(
                            r.device.short,
                            l + 8,
                            cy + cellH * .2f,
                            min(14f, cellH * .21f),
                            ink,
                            inner,
                            true,
                        )
                        if (cluster && cw >= 190f)
                            wave(
                                r.history,
                                cx + 6,
                                cy + cellH * .23f,
                                cw * .40f,
                                cellH * .47f,
                                Lime,
                            )
                        label(
                            "CPU  " + cpu,
                            l + 8,
                            cy + cellH * .51f,
                            min(number, cw * .135f),
                            ink,
                            inner,
                            true,
                        )
                        label(
                            "内存  " + ram,
                            l + 8,
                            cy + cellH * .79f,
                            min(cw * .14f, min(14f, cellH * .19f)),
                            Lime,
                            inner,
                        )
                        if (tall && cluster && cw > 210)
                            right(
                                age(r),
                                cx + cw / 2 - 14,
                                cy + cellH * .82f,
                                10.5f,
                                Quiet,
                                cw * .46f,
                            )
                    } else if (f == Face.ORBIT) {
                        val horizontal = cluster && cw > 164
                        val radius =
                            if (horizontal) min(cellH * .385f, cw * .19f)
                            else min(cw * .335f, cellH * .285f)
                        val dx = if (horizontal) pad + cw * .24f else cx
                        val dy = cy + cellH * .50f
                        val width = min(radius * .2f, 6.5f)
                        fun meter(rad: Float, v: Double?, tone: Color) {
                            arc(dx, dy, rad, -90f, 360f, face.surface, width)
                            if (v != null) arc(dx, dy, rad, -90f, (3.6 * v).toFloat(), tone, width)
                        }
                        meter(radius, r.cpu, accent)
                        meter(radius - width * 1.56f, r.ram, coral)
                        if (horizontal) {
                            center(
                                cpu,
                                dx,
                                dy,
                                min(number, radius * .52f),
                                ink,
                                radius * 1.35f,
                                true,
                            )
                            val tx = cx + 1
                            val tw = cw * .49f
                            label(
                                r.device.short,
                                tx,
                                cy + cellH * .15f,
                                min(18f, cellH * .17f),
                                ink,
                                tw,
                                true,
                            )
                            label(
                                "CPU   " + cpu,
                                tx,
                                cy + cellH * .4f,
                                min(20f, cellH * .18f),
                                accent,
                                tw,
                                true,
                            )
                            label(
                                "内存   " + ram,
                                tx,
                                cy + cellH * .62f,
                                min(20f, cellH * .18f),
                                coral,
                                tw,
                                true,
                            )
                            label(age(r), tx, cy + cellH * .85f, min(12f, cellH * .14f), muted, tw)
                        } else {
                            center(
                                r.device.short,
                                cx,
                                cy + cellH * .09f,
                                min(13.5f, cellH * .165f),
                                ink,
                                labelW,
                                true,
                            )
                            if (radius >= 23f) {
                                center("CPU", dx, dy - radius * .25f, 8.5f, accent, radius * 1.3f)
                                center(
                                    cpu,
                                    dx,
                                    dy + radius * .18f,
                                    min(16f, radius * .45f),
                                    ink,
                                    radius * 1.35f,
                                    true,
                                )
                            } else
                                center(
                                    cpu,
                                    dx,
                                    dy,
                                    min(13f, radius * .52f),
                                    ink,
                                    radius * 1.25f,
                                    true,
                                )
                            center(
                                "内存 " + ram,
                                cx,
                                cy + cellH * .9f,
                                min(12.5f, cellH * .17f),
                                coral,
                                labelW,
                                true,
                            )
                        }
                    } else {
                        if (i % cells > 0)
                            line(cx - cw / 2, cy + 5, cx - cw / 2, cy + cellH - 5, f.surface)
                        val dx = cx - cw * .41f
                        val bw = cw * .82f
                        label(
                            r.device.short,
                            dx,
                            cy + cellH * .12f,
                            min(15f, cellH * .19f),
                            ink,
                            bw,
                            true,
                        )
                        val block = tall || bw > 130
                        if (block) {
                            val left = dx + bw * .70f
                            for (b in 0..1) {
                                val ratio = if (b == 0) r.cpu else r.ram
                                val x = left + bw * .155f * b
                                val ht = cellH * .55f
                                box(x, cy + cellH * .28f, bw * .096f, ht, face.surface, 3f)
                                val portion = ht * ((ratio ?: 0.0) / 100).toFloat()
                                box(
                                    x,
                                    cy + cellH * .83f - portion,
                                    bw * .096f,
                                    portion,
                                    if (b == 0) accent else coral,
                                    3f,
                                )
                            }
                        }
                        if (block && bw < 145) {
                            label("CPU", dx, cy + cellH * .32f, 9.5f, muted, bw * .67f)
                            label(cpu, dx, cy + cellH * .49f, number, accent, bw * .69f, true)
                            label("内存", dx, cy + cellH * .69f, 9.5f, muted, bw * .67f)
                            label(ram, dx, cy + cellH * .85f, number * .86f, coral, bw * .69f, true)
                        } else {
                            label(
                                "CPU " + cpu,
                                dx,
                                cy + cellH * .46f,
                                number * .82f,
                                accent,
                                bw * if (block) .69f else 1f,
                                true,
                            )
                            label(
                                "内存 " + ram,
                                dx,
                                cy + cellH * .76f,
                                number * .78f,
                                coral,
                                bw * if (block) .69f else 1f,
                                true,
                            )
                        }
                    }
                }
            } else {
                val grid = usable / n < 14f && n >= 3 && w > 230f
                val rowH = if (grid) usable / ceil(n / 2f) else usable / n
                rows.forEachIndexed { i, r ->
                    val width = if (grid) room * .49f else room
                    val x = pad + if (grid && i % 2 == 1) room * .51f else 0f
                    val l = top + rowH * (if (grid) i / 2 else i)
                    val cy = l + rowH * .5f
                    val dot = marker(r)
                    val labelWidth = width * if (width > 205f) .32f else .40f
                    val singleLine = rowH < 33f || width < 184f
                    val txt = min(if (n == 1) 19f else 15f, rowH * .65f)
                    if (i >= (if (grid) 2 else 1) && rowH > 23)
                        line(x, l, x + width, l, face.surface, .8f)
                    if (width > 184) circle(x + 3, cy, 2.6f, dot)
                    val origin = x + if (width > 184) 12f else 0f
                    val long = rowH >= 46 && width > 205
                    label(
                        r.device.short,
                        origin,
                        if (long) l + rowH * .33f else cy,
                        txt,
                        ink,
                        labelWidth - (origin - x) - 4f,
                        true,
                    )
                    if (long) label(age(r), origin, l + rowH * .71f, 10.5f, muted, labelWidth - 9f)
                    val mid = x + labelWidth
                    val right = x + width
                    val remaining = width - labelWidth
                    if (grid || width < 174f) {
                        val cell = remaining / 2
                        val k = min(rowH * .45f, cell * .226f).coerceAtMost(12f)
                        right("C" + percent(r.cpu), mid + cell, cy, k, accent, cell - 1, true)
                        right("M" + percent(r.ram), right - 1, cy, k, ink, cell - 2, true)
                    } else if (f == Face.GRAPH && width > 219f) {
                        val available = remaining * if (singleLine) .411f else .52f
                        val color = listOf(Foam, Lilac, Apricot, Color(0xffdaa9dd))[i % 4]
                        wave(r.history, mid, l + rowH * .19f, available - 5, rowH * .62f, color)
                        if (singleLine) {
                            right(
                                "CPU " + percent(r.cpu) + "   内存 " + percent(r.ram),
                                right,
                                cy,
                                min(12.5f, txt),
                                ink,
                                remaining - available,
                                true,
                            )
                        } else {
                            right(
                                "CPU  " + percent(r.cpu),
                                right,
                                l + rowH * .31f,
                                min(19f, txt + 2),
                                ink,
                                remaining - available,
                                true,
                            )
                            right(
                                "内存  " + percent(r.ram),
                                right,
                                l + rowH * .73f,
                                min(14f, txt),
                                color,
                                remaining - available,
                            )
                        }
                    } else if (f == Face.PAPER && width > 190 && rowH >= 31) {
                        val lab = min(75f, remaining * .46f)
                        for (b in 0..1) {
                            val v = if (b == 0) r.cpu else r.ram
                            val color = if (b == 0) accent else Copper
                            val yy = l + rowH * (.29f + b * .43f)
                            label(
                                (if (b == 0) "CPU " else "内存 ") + percent(v),
                                mid,
                                yy,
                                min(14f, rowH * .34f),
                                color,
                                lab,
                                true,
                            )
                            seg(
                                mid + lab,
                                yy - rowH * .08f,
                                remaining - lab,
                                min(13f, rowH * .16f),
                                v,
                                color,
                                20,
                            )
                        }
                    } else {
                        val count = if (f == Face.TABLE && width >= 249f) 3 else 2
                        val cell = remaining / count
                        for (b in 0 until count) {
                            val v = listOf(r.cpu, r.ram, r.disk)[b]
                            val k = listOf("CPU", "内存", "磁盘")[b]
                            val text = if (cell < 60) listOf("C", "M", "D")[b] else k
                            val dx = mid + cell * (b + 1)
                            if (rowH >= 42f) {
                                right(k, dx, l + rowH * .28f, 11f, muted, cell - 3)
                                right(
                                    percent(v),
                                    dx,
                                    l + rowH * .65f,
                                    min(23f, rowH * .37f),
                                    ink,
                                    cell - 3,
                                    true,
                                )
                            } else if (f == Face.PAPER && rowH >= 15) {
                                val color = if (b == 0) accent else Copper
                                label(
                                    text + " " + percent(v),
                                    dx - cell,
                                    cy,
                                    min(12f, txt),
                                    color,
                                    cell * .60f,
                                    true,
                                )
                                seg(dx - cell * .41f, cy - 3, cell * .35f, 6f, v, color, 8)
                            } else
                                right(
                                    text + " " + percent(v),
                                    dx,
                                    cy,
                                    min(14f, min(txt, cell * .195f)),
                                    ink,
                                    cell - 3,
                                    true,
                                )
                        }
                    }
                }
            }
        }
}

// RemoteViews counts all layouts in an update together. Reserve headroom for icons and padding.
internal fun widgetPixels(context: Context, variants: Int): Int {
    val dm = context.resources.displayMetrics
    return WidgetSizing.pixels(dm.widthPixels, dm.heightPixels, variants)
}
