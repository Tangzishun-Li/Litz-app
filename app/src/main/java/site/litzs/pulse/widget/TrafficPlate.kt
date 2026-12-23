package site.litzs.pulse.widget

import androidx.compose.ui.graphics.Color
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

internal data class TrafficBands(
    val headerBand: Float,
    val headerY: Float,
    val headerSize: Float,
    val showMeta: Boolean,
    val metaBand: Float,
    val metaY: Float,
    val metaSize: Float,
    val mainTop: Float,
    val mainBottom: Float,
    val mainBand: Float,
    val mainY: Float,
    val mainSize: Float,
    val dueBand: Float,
    val dueY: Float,
    val dueSize: Float,
    val gap: Float,
)

internal fun trafficBands(area: Float, textScale: Float): TrafficBands {
    val padY = min(10f, area * .08f)
    val gap = min(4f, area * .02f)
    val headerDesired = min(14f, area * .145f)
    val headerBand =
        min(headerDesired * 1.35f * textScale, area * .22f).coerceAtLeast(0f)
    val dueDesired = min(13f, area * .136f)
    val dueBand =
        min(dueDesired * 1.35f * textScale, area * .18f).coerceAtLeast(0f)
    val showMeta = area >= 119f
    val metaBand =
        if (showMeta) min(11f * 1.35f * textScale, area * .14f).coerceAtLeast(0f) else 0f
    val metaTop = padY + headerBand + gap
    val mainTop = if (showMeta) metaTop + metaBand + gap else padY + headerBand + gap
    val mainBottom = area - padY - dueBand - gap
    val mainBand = (mainBottom - mainTop).coerceAtLeast(0f)
    return TrafficBands(
        headerBand = headerBand,
        headerY = padY + headerBand * .5f,
        headerSize = compactFont(headerDesired, headerBand, textScale),
        showMeta = showMeta,
        metaBand = metaBand,
        metaY = metaTop + metaBand * .5f,
        metaSize = compactFont(11f, metaBand, textScale),
        mainTop = mainTop,
        mainBottom = mainBottom,
        mainBand = mainBand,
        mainY = (mainTop + mainBottom) * .5f,
        mainSize = compactFont(min(31f, area * .197f), mainBand, textScale),
        dueBand = dueBand,
        dueY = area - padY - dueBand * .5f,
        dueSize = compactFont(dueDesired, dueBand, textScale),
        gap = gap,
    )
}

internal data class GroupTrafficPlan(
    val headerBand: Float,
    val headerY: Float,
    val headerSize: Float,
    val headerMax: Float,
    val columns: Int,
    val shown: Int,
    val rows: Int,
    val contentTop: Float,
    val rowGap: Float,
    val rowBand: Float,
    val innerGap: Float,
    val nameBand: Float,
    val mainBand: Float,
    val barH: Float,
    val nameSize: Float,
    val metaSize: Float,
    val mainSize: Float,
    val auxSize: Float,
)

internal fun groupTrafficPlan(
    width: Float,
    height: Float,
    textScale: Float,
    count: Int,
    noticeActive: Boolean = false,
    editVisible: Boolean = false,
): GroupTrafficPlan {
    val n = count.coerceAtLeast(0)
    val pad = min(18f, max(10f, width * .05f))
    val room = width - 2f * pad
    val editShift = if (editVisible) 32f else 0f
    val timeReserve =
        when {
            noticeActive -> if (width > 202f) 104f else 58f
            else -> if (width > 202f) 74f else 0f
        }
    val headerMax = max(18f, room - editShift - timeReserve - 24f)
    val headerDesired = if (height < 95f) 11f else 13f
    val headerBand =
        min(headerDesired * 1.35f * textScale, height * .20f).coerceAtLeast(0f)
    val headerSize = compactFont(headerDesired, headerBand, textScale)
    val padY = min(10f, height * .06f)
    val bottomPad = min(8f, height * .05f)
    val headerGap = min(4f, height * .025f)
    val contentTop = padY + headerBand + headerGap
    val available = (height - bottomPad - contentTop).coerceAtLeast(1f)
    val legacyHeader = if (height < 95f) 19f else 29f
    val legacyRows =
        WidgetCards.trafficGroupMaxRows(height, legacyHeader, textScale).coerceAtLeast(1)
    val minLine = 6f * 1.35f * textScale.coerceAtLeast(1f)
    val rowGap = min(4f, available * .03f)
    val innerGap = min(3f, available * .02f)
    val maxBar = 3.5f
    val minCell = minLine * 2f + maxBar + innerGap * 2f
    val fitRows = ((available + rowGap) / (minCell + rowGap)).toInt().coerceAtLeast(1)
    val maxRows = minOf(legacyRows, fitRows).coerceAtLeast(1)
    val columns =
        WidgetCards.trafficGroupColumns(width, n, maxRows, height, textScale).coerceAtLeast(1)
    val shown = minOf(n, maxRows * columns, if (textScale > 1.25f) 4 else 6)
    val headerY = padY + headerBand * .5f
    if (shown <= 0) {
        return GroupTrafficPlan(
            headerBand, headerY, headerSize, headerMax, columns, 0, 0, contentTop,
            rowGap, 0f, innerGap, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        )
    }
    val rows = (shown + columns - 1) / columns
    val rowBand = ((available - rowGap * (rows - 1)) / rows).coerceAtLeast(1f)
    val barH = min(maxBar, max(2f, rowBand * .08f))
    val textTotal = (rowBand - barH - innerGap * 2f).coerceAtLeast(0f)
    val nameBand =
        max(minLine, textTotal * .42f)
            .coerceAtMost((textTotal - minLine).coerceAtLeast(minLine))
            .coerceAtMost(textTotal)
    val mainBand = (textTotal - nameBand).coerceAtLeast(0f)
    return GroupTrafficPlan(
        headerBand = headerBand,
        headerY = headerY,
        headerSize = headerSize,
        headerMax = headerMax,
        columns = columns,
        shown = shown,
        rows = rows,
        contentTop = contentTop,
        rowGap = rowGap,
        rowBand = rowBand,
        innerGap = innerGap,
        nameBand = nameBand,
        mainBand = mainBand,
        barH = barH,
        nameSize = compactFont(min(13f, rowBand * .28f), nameBand, textScale),
        metaSize = compactFont(min(11f, rowBand * .245f), nameBand, textScale),
        mainSize = compactFont(min(23f, rowBand * .33f), mainBand, textScale),
        auxSize = compactFont(min(12f, rowBand * .245f), mainBand, textScale),
    )
}

/** High-contrast flat data bars stay aligned at small launcher cell sizes. */
private fun Board.groupTraffic(g: Glimpse) {
    val bg = Color(0xff102f32)
    val dark = Color(0xff244347)
    val sand = Color(0xfff6eddc)
    val light = Color(0xffbad0ca)
    val mint = Color(0xff8ed9b5)
    val now = System.currentTimeMillis() / 1000
    base(bg)
    val count = g.traffic.size
    val plan =
        groupTrafficPlan(
            w, h, textScale, count,
            noticeActive = notice?.visible == true,
            editVisible = editVisible,
        )
    val title = if (w < 170f) "套餐" else "套餐余量"
    val editShift = if (editVisible) 32f else 0f
    if (editVisible)
        label(
            "编辑", pad, plan.headerY,
            compactFont(9.5f, plan.headerBand, textScale), light, 30f, true,
        )
    label(
        title + if (count > plan.shown) "  +" + (count - plan.shown) else "   " + count,
        pad + editShift, plan.headerY, plan.headerSize, sand, plan.headerMax, true,
    )
    time(plan.headerY, g.at, light)
    if (plan.shown == 0) {
        center("添加节点订阅", w * .5f, h * .60f, 16f, mint, room, true)
        return
    }
    val cols = plan.columns
    val lane = (room + 10f) / cols
    g.traffic.take(plan.shown).forEachIndexed { i, v ->
        val span = cols == 2 && i == plan.shown - 1 && plan.shown % 2 != 0
        val cell = if (span) room else lane - 10f
        val x = pad + (i % cols) * lane
        val row = i / cols
        val rowTop = plan.contentTop + row * (plan.rowBand + plan.rowGap)
        val nameY = rowTop + plan.nameBand * .5f
        val mainY = rowTop + plan.nameBand + plan.innerGap + plan.mainBand * .5f
        val barY = rowTop + plan.rowBand - plan.barH
        val due = v.expires?.let { it > 0 && it - now <= 259200 } == true
        val tint = if (v.failed || due || (v.fraction ?: 1f) < .15f) Apricot else mint
        val date = expiryLabel(v.expires, now)
        val old = v.failed && v.at > 0L
        val full =
            if (v.expires != null && v.expires > 0 && cell > 202)
                date + "  ·  " + expiryDate(v.expires).substring(5, 10)
            else date
        val x2 = x + cell
        label(v.label, x, nameY, plan.nameSize, sand, cell * .56f, true)
        right(
            if (old) "上次记录" else full,
            x2, nameY, plan.metaSize,
            if (due || v.failed) Apricot else light, cell * .40f,
        )
        label(v.left, x, mainY, plan.mainSize, tint, cell * (if (old) .58f else .66f), true)
        if (old) right(date, x2, mainY, plan.auxSize, light, cell * .36f)
        else v.fraction?.let {
            right(
                (it * 100).roundToInt().toString() + "%",
                x2, mainY, plan.auxSize, sand, cell * .28f, true,
            )
        }
        box(x, barY, cell, plan.barH, dark, plan.barH)
        v.fraction?.takeIf { it > 0f }?.let {
            box(x, barY, (it * cell).coerceAtLeast(1f), plan.barH, tint, plan.barH)
        }
    }
}

internal fun Board.traffic(g: Glimpse) {
    if(g.d==1)return groupTraffic(g)
    val bg = Color(0xfff8efd8)
    val ink = Color(0xff343426)
    val sub = Color(0xff766a54)
    val rail = Color(0xffe2d9c1)
    val green = Color(0xff186857)
    val now = System.currentTimeMillis() / 1000
    val first = g.traffic.firstOrNull()
    val narrow = w < 203f
    val compact = narrow || textScale > 1.25f
    base(bg)
    val name = first?.label ?: "节点流量"
    val others =
        if (first == null) emptyList()
        else g.traffic.drop(1).take(WidgetCards.trafficOthers(w, h, textScale))
    val more =
        if (first == null || others.isEmpty()) 0f
        else (h * .43f).coerceAtMost(others.size * 43f + 7f)
    val area = h - more
    val bands = trafficBands(area, textScale)
    val editShift = if (editVisible) 32f else 0f
    val editSize = compactFont(9.5f, bands.headerBand, textScale)
    if (editVisible) label("编辑", pad, bands.headerY, editSize, ink, 30f, true)
    val noticeActive = notice?.visible == true
    val timeReserve =
        when {
            noticeActive -> if (w > 202f) 104f else 58f
            else -> if (w > 202f) 74f else 0f
        }
    val headerMax = max(20f, room - editShift - timeReserve - 24f)
    label(name, pad + editShift, bands.headerY, bands.headerSize, ink, headerMax, true)
    time(bands.headerY, first?.at, if (first?.failed == true) Copper else sub)
    fun gauge(x: Float, y: Float, r: Float, amount: Float?) {
        val tint = if (amount != null && amount < .15) Copper else green
        val step = if (r < 30) 20 else 32
        for (i in 0 until step) {
            val a = (133f + 274f * i / (step - 1)) * PI / 180
            val v = i.toFloat() / step
            val inner = if (i % 4 == 0) .68f else .76f
            val dx = cos(a).toFloat() * r
            val dy = sin(a).toFloat() * r
            val color = if (amount == null || v >= amount) rail else tint
            line(
                x + dx,
                y + dy,
                x + dx * inner,
                y + dy * inner,
                color,
                (r * .069f).coerceIn(1.7f, 4f),
            )
        }
        center(
            amount?.let { (it * 100).roundToInt().toString() + "%" } ?: "—",
            x,
            y,
            compactFont(min(r * .40f, 26f), if (r > 26f) r * .66f else r * 1.1f, textScale),
            ink,
            r * 1.15f,
            true,
        )
        if (r > 26) center("剩余", x, y + r * .59f, compactFont(min(12f, r * .263f), r * .28f, textScale), sub, r * 1.24f)
    }
    if (first == null) {
        if (!compact) gauge(w - pad - room * .19f, area * .56f, min(area * .31f, room * .18f), null)
        label(
            "添加订阅", pad, bands.mainY,
            compactFont(min(21f, area * .22f), bands.mainBand, textScale),
            ink, room * .61f, true,
        )
        label("流量与到期提醒", pad, bands.dueY, bands.dueSize, sub, room * .8f)
        return
    }
    val limit = if (compact) room else room * .59f
    val due = first.expires?.let { it > 0 && it - now <= 3 * 86400 } == true
    if (!compact)
        gauge(w - pad - room * .196f, area * .579f, min(area * .339f, room * .185f), first.fraction)
    if (bands.showMeta)
        label(
            if (first.failed) "上次记录"
            else if (first.quota.isEmpty()) "剩余流量" else "套餐流量  " + first.quota,
            pad,
            bands.metaY,
            bands.metaSize,
            if (first.failed) Copper else sub,
            limit,
        )
    label(first.left, pad, bands.mainY, bands.mainSize, ink, limit, true)
    val dueText = expiryLabel(first.expires, now)
    val stamp =
        if (!compact && first.expires != null && first.expires > 0 && w >= 258)
            "  ·  " + expiryDate(first.expires).substring(5, 10)
        else ""
    label(
        dueText + stamp,
        pad,
        bands.dueY,
        bands.dueSize,
        if (due) Copper else green,
        limit,
        true,
    )
    if (others.isNotEmpty()) {
        val inc = (more - 6) / others.size
        line(pad, area, w - pad, area, rail, .9f)
        others.forEachIndexed { i, t ->
            val y = area + inc * (i + .5f)
            label(t.label, pad, y, 12f, ink, room * .32f, true)
            val urgent = t.expires?.let { it > 0 && it - now <= 259200L } == true
            right(
                t.left,
                pad + room * .67f,
                y,
                12.5f,
                if (t.failed) Copper else green,
                room * .34f,
                true,
            )
            right(
                expiryLabel(t.expires, now),
                w - pad,
                y,
                11.5f,
                if (urgent) Copper else sub,
                room * .30f,
            )
        }
    }
}
