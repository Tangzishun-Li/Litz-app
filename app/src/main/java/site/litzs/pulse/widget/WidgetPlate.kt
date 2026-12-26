package site.litzs.pulse.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import androidx.compose.ui.graphics.Color
import kotlin.math.*
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.data.savedPcMetrics
import site.litzs.pulse.data.FleetClock
import site.litzs.pulse.data.FleetWrites
import site.litzs.pulse.data.Freshness
import site.litzs.pulse.data.clockAt
import site.litzs.pulse.data.receiptClock
import site.litzs.pulse.ui.*

internal data class DeviceReading(
    val device: Device,
    val cpu: Double?,
    val ram: Double?,
    val at: Long?,
    val history: List<Float>,
    val disk: Double? = null,
    val status: String = "",
    val badge: String = "",
) {
    val displayName: String get() = if (badge.isBlank()) device.short else badge + "·" + device.short
}

internal fun widgetReadings(
    settings: SettingsState,
    devices: List<Device>,
    clock: FleetClock = settings.fleet?.let {
        if (it.receivedElapsed > 0L) it.receiptClock(
            android.os.SystemClock.elapsedRealtime(), failedReceipt = FleetWrites.failedReceipt.value,
        )
        else it.clockAt()
    } ?: FleetClock(0L, 0L),
): List<DeviceReading> = devices.map { device ->
    val row = HostView(device, settings, clock.reference, clock.expired || settings.fleet?.cached == true)
    val badge = when {
        row.entry?.pending == true -> row.state
        row.hostStatus == Freshness.Offline -> "离线"
        row.sourceMissing -> if (row.at != null) "缓存" else "未知"
        row.hostStatus == Freshness.Missing -> "未知"
        row.stale -> "缓存"
        row.hostStatus == Freshness.Stale -> "过期"
        else -> ""
    }
    // Keep the PC's on-demand metrics separate from its desktop reachability.
    val pc = settings.savedPcMetrics.takeIf { row.pc }
    DeviceReading(
        device,
        if (row.pc) pc?.cpu else row.cpu,
        if (row.pc) pc?.memoryPercent?.toDouble() else row.ram,
        if (row.pc) pc?.at else row.at,
        if (row.pc) emptyList() else row.host?.history.orEmpty(),
        disk = row.disk.takeUnless { row.pc },
        status = row.state,
        badge = badge,
    )
}

private fun percent(v: Double?) = v?.roundToInt()?.toString()?.plus("%") ?: "—"

internal fun deviceDescription(rows: List<DeviceReading>) =
    rows.joinToString("。") {
        val status = listOf(it.badge, it.status).filter(String::isNotBlank).joinToString(" · ")
        "${it.device.title}，$status，CPU ${percent(it.cpu)}，内存 ${percent(it.ram)}，磁盘 ${percent(it.disk)}，最近采样 ${pulseTime(it.at)}"
    }

/**
 * Per-card device fingerprint. A single-PC sample only tracks the PC reading
 * (and its legacy node slot); multi-device cards pass their own device list so
 * an unrelated fleet node update can never invalidate a pending refresh.
 */
internal fun deviceDataToken(
    settings: SettingsState,
    devices: List<Device> = listOf(Device.PC),
): String = buildString {
    val nodes = devices.map { it.node }.distinct().sorted()
    for (node in nodes) {
        append(node).append('|')
        if (node == "pc") {
            val pc = settings.savedPcMetrics
            append(pc?.id).append('|').append(pc?.at).append('|').append(pc?.cpu).append('|')
                .append(pc?.memoryPercent).append('|')
        }
        // Include the legacy PC slot, and distinguish omitted metrics from measured zeros.
        val sample = settings.fleet?.nodes?.get(node)
        append(sample?.seen).append('|')
            .append(sample?.cpuKnown).append('|').append(sample?.cpu).append('|')
            .append(sample?.memoryKnown).append('|').append(sample?.memory).append('|')
            .append(sample?.diskKnown).append('|').append(sample?.disk).append(';')
    }
}

internal const val DEVICE_ACTION_WIDTH = 48f
internal const val DEVICE_ACTION_TOUCH = 48f
internal const val DEVICE_ACTION_HEADER = 44f
internal const val DEVICE_ACTION_INSET = 56f

internal fun deviceHeaderHeight(actionHeader: Boolean, height: Float): Float =
    if (actionHeader) DEVICE_ACTION_HEADER else min(32f, height * .24f)

internal fun deviceContentTop(header: Float, actionHeader: Boolean = false): Float =
    header + (if (actionHeader) DEVICE_ACTION_TOUCH - DEVICE_ACTION_HEADER else 2f)

internal fun deviceContentUsable(height: Float, header: Float, actionHeader: Boolean = false): Float =
    (height - deviceContentTop(header, actionHeader) - min(14f, height * .08f)).coerceAtLeast(0f)

internal fun deviceTitleWidth(width: Float, notice: Boolean, pcTag: Boolean): Float {
    val pad = min(18f, max(10f, width * .05f))
    val room = width - 2 * pad
    return room - when {
        pcTag -> 162f
        width > 202f -> if (notice) 98f else 74f
        else -> if (notice) 58f else 30f
    }
}

internal fun deviceActionTitleWidth(width: Float, timeWidth: Float, pcTag: Boolean): Float =
    (width - DEVICE_ACTION_INSET - timeWidth - (if (pcTag) 92f else 0f) - 6f - DEVICE_ACTION_INSET)
        .coerceAtLeast(16f)

internal fun deviceActionTitleEnd(width: Float, timeWidth: Float, pcTag: Boolean): Float =
    DEVICE_ACTION_INSET + deviceActionTitleWidth(width, timeWidth, pcTag)

internal fun deviceActionTimeLeft(width: Float, timeWidth: Float): Float =
    width - DEVICE_ACTION_INSET - timeWidth

internal fun compactFont(desired: Float, band: Float, textScale: Float): Float =
    min(desired, band / (1.35f * max(1f, textScale))).coerceAtLeast(0.1f)

internal object WidgetPlate {
    fun render(
        context: Context,
        face: Face,
        rows: List<DeviceReading>,
        width: Float,
        height: Float,
        @Suppress("UNUSED_PARAMETER") now: Long = 0L,
        style: PlateStyle = PlateStyle(),
        budget: Int = widgetPixels(context, 1),
        notice: RefreshNotice? = null,
        refreshEnabled: Boolean = true,
        actionHeader: Boolean = false,
    ): Bitmap =
        Board.render(
            context,
            width,
            height,
            budget,
            notice = notice,
            refreshEnabled = refreshEnabled && !actionHeader,
            endInset = if (actionHeader) DEVICE_ACTION_INSET - 4f else 0f,
        ) {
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
            val header = deviceHeaderHeight(actionHeader, h)
            val headerY = if (actionHeader) header * .5f else header * .59f
            val top = deviceContentTop(header, actionHeader)
            val usable = deviceContentUsable(h, header, actionHeader)
            val compactMode = h < 90f || (actionHeader && usable < 75f)
            val compactPlan =
                if (compactMode) WidgetCards.deviceCompactPlan(f, n, textScale, usable)
                else CompactDevicePlan(n, n, 1)
            val titleText = compactDeviceTitle(title, n, compactMode, compactPlan.shown)
            val stamp = rows.mapNotNull { it.at }.maxOrNull()
            val bigText = textScale > 1.22f
            val noticeActive = notice?.visible == true
            val timeSize = if (w > 202f) 10.6f else 9.3f
            val timeText =
                if (noticeActive) {
                    when (notice?.phase) {
                        RefreshPhase.REFRESHING -> "更新中"
                        RefreshPhase.FAILED -> "刷新失败"
                        RefreshPhase.STALE, RefreshPhase.MISSING -> "待更新"
                        else -> ""
                    }
                } else if (stamp != null && stamp > 0) minuteTime(stamp)
                else "待更新"
            val timeBold =
                noticeActive &&
                    (notice?.phase == RefreshPhase.FAILED || notice?.phase == RefreshPhase.REFRESHING)
            val timeWidth =
                if (actionHeader && w > 202f) {
                    (measure(timeText, timeSize, timeBold) + 10f).coerceIn(32f, 88f)
                } else 0f
            if (actionHeader) timeMaxWidth = timeWidth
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
            val pcTag =
                pc != null && rows.size > 1 &&
                    (if (actionHeader) w >= 360f && !noticeActive else room > 227f)
            if (actionHeader) {
                val buttonBg = face.surface.copy(alpha = .92f)
                box(4f, 0f, DEVICE_ACTION_WIDTH, header, buttonBg, 14f)
                center("编辑", 28f, headerY, min(11f, header * .25f), ink, 42f, true)
                box(w - 4f - DEVICE_ACTION_WIDTH, 0f, DEVICE_ACTION_WIDTH, header, buttonBg, 14f)
                val primary =
                    if (rows.singleOrNull()?.device?.node == "pc" && Part.TOOLS.enabled(context)) "采样"
                    else "刷新"
                center(primary, w - 28f, headerY, min(11f, header * .25f), accent, 42f, true)
            }
            val titleX = if (actionHeader) DEVICE_ACTION_INSET else pad
            val titleMax =
                if (actionHeader) deviceActionTitleWidth(w, timeWidth, pcTag)
                else deviceTitleWidth(w, noticeActive, pcTag)
            val titleDesired =
                if (actionHeader) min(12f, header * .30f) else min(14f, header * .52f)
            val titleBase =
                if (actionHeader && titleText.isNotEmpty()) {
                    val measured = measure(titleText, titleDesired, true)
                    if (measured > titleMax && measured > 0f) {
                        (titleDesired * titleMax / measured * .96f).coerceIn(6f, titleDesired)
                    } else titleDesired
                } else titleDesired
            if (titleText.isNotEmpty())
                label(
                    titleText,
                    titleX,
                    headerY,
                    titleBase,
                    ink,
                    titleMax,
                    true,
                )
            else if (w > 160f) {
                listOf(4, 12, 7, 16, 10, 4).forEachIndexed { i, v ->
                    line(
                        titleX + i * 4,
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
                    if (actionHeader) w - DEVICE_ACTION_INSET - timeWidth - 6f else w - pad - 67,
                    headerY,
                    if (actionHeader) 9.5f else 10f,
                    muted,
                    88f,
                )
            time(headerY, stamp, muted)
            fun age(r: DeviceReading): String {
                val t = r.at ?: return "待采样"
                return if (r.badge.isNotEmpty() || r.device.node == "pc") "上次 " + minuteTime(t)
                else minuteTime(t)
            }
            fun marker(r: DeviceReading) = if (r.at == null || r.badge.isNotEmpty()) muted else accent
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
                val plan = compactPlan
                val shown = rows.take(plan.shown)
                val cols = plan.columns.coerceAtLeast(1)
                val gridRows = plan.rows.coerceAtLeast(1)
                val gridH = usable / gridRows
                val coral = if (f == Face.TERMINAL) Apricot else Copper
                val tones = listOf(Foam, Lilac, Apricot, Color(0xffdaa9dd))
                fun cellWidth(i: Int, size: Int): Float {
                    val row = i / cols
                    return room / min(cols, size - row * cols).coerceAtLeast(1)
                }
                fun cellX(i: Int, size: Int): Float = pad + cellWidth(i, size) * (i % cols)
                fun cellY(i: Int): Float = top + gridH * (i / cols)
                fun metricTexts(
                    cpu: String,
                    ram: String,
                    maxWidth: Float,
                    base: Float,
                ): Pair<String, String> {
                    val fullCpu = "CPU " + cpu
                    val fullRam = "内存 " + ram
                    val full =
                        measure(fullCpu, base, true) <= maxWidth &&
                            measure(fullRam, base, true) <= maxWidth
                    return if (full) fullCpu to fullRam else "C$cpu" to "M$ram"
                }
                when (f) {
                    Face.ORBIT -> {
                        val nameBand = gridH * .30f
                        val memBand = gridH * .30f
                        val nameBase = compactFont(9.5f, nameBand, textScale)
                        val memBase = compactFont(8.5f, memBand, textScale)
                        shown.forEachIndexed { i, r ->
                            val cw = cellWidth(i, shown.size)
                            val x = cellX(i, shown.size)
                            val y = cellY(i)
                            val cx = x + cw * .5f
                            val radius = min(gridH * .18f, cw * .22f).coerceAtLeast(4f)
                            val ringY = y + gridH * .50f
                            val stroke = max(1.3f, radius * .24f)
                            val inner = radius * .66f
                            arc(cx, ringY, radius, -90f, 360f, f.surface, stroke)
                            r.cpu?.let {
                                arc(cx, ringY, radius, -90f, (it.coerceIn(0.0, 100.0) * 3.6).toFloat(), accent, stroke)
                            }
                            arc(cx, ringY, inner, -90f, 360f, f.surface, max(1.1f, stroke * .7f))
                            r.ram?.let {
                                arc(
                                    cx, ringY, inner, -90f,
                                    (it.coerceIn(0.0, 100.0) * 3.6).toFloat(), coral,
                                    max(1.1f, stroke * .7f),
                                )
                            }
                            center(
                                percent(r.cpu), cx, ringY,
                                compactFont(10f, radius * 1.5f, textScale), ink, radius * 2f, true,
                            )
                            center(
                                r.displayName, cx, y + gridH * .16f,
                                nameBase, ink, cw - 4f, true,
                            )
                            center(
                                "内存 " + percent(r.ram), cx, y + gridH * .84f,
                                memBase, coral, cw - 4f, true,
                            )
                        }
                    }
                    Face.PAPER -> {
                        val nameBand = gridH * .30f
                        val metricBand = gridH * .26f
                        val nameBase = compactFont(9.5f, nameBand, textScale)
                        val metricBase = compactFont(8f, metricBand, textScale)
                        val barH = min(3f, gridH * .08f).coerceAtLeast(1f)
                        shown.forEachIndexed { i, r ->
                            val cw = cellWidth(i, shown.size)
                            val x = cellX(i, shown.size)
                            val y = cellY(i)
                            label(r.displayName, x + 3f, y + gridH * .16f, nameBase, ink, cw - 6f, true)
                            val metricY = y + gridH * .50f
                            val (cpuText, ramText) =
                                metricTexts(
                                    percent(r.cpu), percent(r.ram), cw * .5f - 5f, metricBase,
                                )
                            label(
                                cpuText, x + 3f, metricY, metricBase,
                                accent, cw * .5f - 5f, true,
                            )
                            right(
                                ramText, x + cw - 3f, metricY, metricBase,
                                coral, cw * .5f - 5f, true,
                            )
                            seg(x + 3f, y + gridH * .76f, cw - 6f, barH, r.cpu, accent, 10)
                            seg(x + 3f, y + gridH * .89f, cw - 6f, barH, r.ram, coral, 10)
                        }
                    }
                    Face.TERMINAL -> {
                        val nameBand = gridH * .30f
                        val metricBand = gridH * .26f
                        val nameBase = compactFont(9.5f, nameBand, textScale)
                        val metricBase = compactFont(8f, metricBand, textScale)
                        shown.forEachIndexed { i, r ->
                            val cw = cellWidth(i, shown.size)
                            val x = cellX(i, shown.size)
                            val y = cellY(i)
                            val textW = (cw - 20f).coerceAtLeast(18f)
                            label(
                                r.displayName, x + 3f, y + gridH * .18f, nameBase, ink,
                                textW, true,
                            )
                            val metricY = y + gridH * .50f
                            val half = (textW * .5f - 2f).coerceAtLeast(8f)
                            val (cpuText, ramText) =
                                metricTexts(percent(r.cpu), percent(r.ram), half, metricBase)
                            label(
                                cpuText, x + 3f, metricY, metricBase,
                                accent, half, true,
                            )
                            label(
                                ramText, x + 3f + textW * .5f + 1f, metricY, metricBase,
                                coral, half,
                            )
                            val bw = min(4.5f, cw * .07f).coerceAtLeast(2f)
                            val barTop = y + gridH * .28f
                            val barH = gridH * .56f
                            val first = x + cw - 14f
                            for (b in 0..1) {
                                val bx = first + b * (bw + 2.4f)
                                val ratio = if (b == 0) r.cpu else r.ram
                                box(bx, barTop, bw, barH, f.surface, 2f)
                                val fill = barH * ((ratio ?: 0.0).coerceIn(0.0, 100.0) / 100.0).toFloat()
                                box(bx, barTop + barH - fill, bw, fill, if (b == 0) accent else Apricot, 2f)
                            }
                        }
                    }
                    Face.GRAPH -> {
                        val nameBand = gridH * .26f
                        val metricBand = gridH * .26f
                        val nameBase = compactFont(9.5f, nameBand, textScale)
                        val metricBase = compactFont(8f, metricBand, textScale)
                        shown.forEachIndexed { i, r ->
                            val cw = cellWidth(i, shown.size)
                            val x = cellX(i, shown.size)
                            val y = cellY(i)
                            label(r.displayName, x + 3f, y + gridH * .16f, nameBase, ink, cw - 6f, true)
                            val wh = (gridH * .24f).coerceAtLeast(3f)
                            wave(r.history, x + 3f, y + gridH * .34f, cw - 6f, wh, tones[i % tones.size])
                            val metricY = y + gridH * .80f
                            val (cpuText, ramText) =
                                metricTexts(
                                    percent(r.cpu), percent(r.ram), cw * .5f - 5f, metricBase,
                                )
                            label(
                                cpuText, x + 3f, metricY, metricBase,
                                accent, cw * .5f - 5f, true,
                            )
                            right(
                                ramText, x + cw - 3f, metricY, metricBase,
                                ink, cw * .5f - 5f, true,
                            )
                        }
                    }
                    Face.BLOCKS -> {
                        val nameBand = gridH * .32f
                        val metricBand = gridH * .30f
                        val nameBase = compactFont(9.5f, nameBand, textScale)
                        val metricBase = compactFont(8f, metricBand, textScale)
                        shown.forEachIndexed { i, r ->
                            val cw = cellWidth(i, shown.size)
                            val x = cellX(i, shown.size)
                            val y = cellY(i)
                            box(
                                x + 1.5f, y + 1.5f, cw - 3f, (gridH - 3f).coerceAtLeast(8f),
                                palette[i % palette.size], min(gridH * .25f, 10f),
                            )
                            val nameY = y + gridH * .28f
                            label(r.displayName, x + 5f, nameY, nameBase, ink, cw - 9f, true)
                            val metricY = y + gridH * .72f
                            val (cpuText, ramText) =
                                metricTexts(
                                    percent(r.cpu), percent(r.ram), cw * .5f - 7f, metricBase,
                                )
                            label(
                                cpuText, x + 5f, metricY, metricBase,
                                ink, cw * .5f - 7f, true,
                            )
                            right(
                                ramText, x + cw - 5f, metricY, metricBase,
                                Lime, cw * .5f - 7f, true,
                            )
                        }
                    }
                    Face.TABLE -> {
                        shown.forEachIndexed { i, r ->
                            val cw = cellWidth(i, shown.size)
                            val x = cellX(i, shown.size)
                            val y = cellY(i)
                            val row = i / cols
                            val col = i % cols
                            if (row > 0) line(x, y, x + cw, y, face.surface, .7f)
                            if (col > 0) line(x, y + 2f, x, y + gridH - 2f, face.surface, .7f)
                            val fontBase = compactFont(9.5f, gridH * .72f, textScale)
                            label(
                                r.displayName, x + 3f, y + gridH * .5f, fontBase, ink,
                                cw * .36f, true,
                            )
                            val colW = cw * .20f
                            val start = x + cw * .38f
                            listOf(percent(r.cpu), percent(r.ram), percent(r.disk)).forEachIndexed { j, value ->
                                right(
                                    value,
                                    start + colW * (j + 1) - 2f,
                                    y + gridH * .5f,
                                    fontBase,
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
                            r.displayName,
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
                            r.displayName,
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
                                r.displayName,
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
                                r.displayName,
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
                            r.displayName,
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
                        r.displayName,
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
