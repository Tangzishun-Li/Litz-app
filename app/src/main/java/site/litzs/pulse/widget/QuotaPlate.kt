package site.litzs.pulse.widget

import androidx.compose.ui.graphics.Color
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

private val Glass = Color(0xff29324b)
private val Rail = Color(0xff465067)
private val Light = Color(0xfff6f8ff)
private val Grey = Color(0xffc8cfe3)
private val Series = listOf(Foam, Lilac, Apricot, Color(0xffddaedd), Color(0xffbfdfb6))

private fun Board.dial(
    x: Float,
    y: Float,
    r: Float,
    tint: Color,
    win: QuotaWindow?,
    extra: QuotaWindow?,
    amount: String,
    key: String,
) {
    val stroke = (r * .15f).coerceIn(2.2f, 8f)
    if (win == null) circle(x, y, r, Rail, max(1.1f, stroke * .38f))
    else {
        arc(x, y, r, -90f, 360f, Rail, stroke)
        arc(x, y, r, -90f, 3.6f * win.remaining.coerceIn(0.0, 100.0).toFloat(), tint, stroke)
        if (extra != null && r > 17f) {
            arc(x, y, r * .78f, -90f, 360f, Rail, stroke * .72f)
            arc(
                x,
                y,
                r * .78f,
                -90f,
                3.6f * extra.remaining.coerceIn(0.0, 100.0).toFloat(),
                Grey,
                stroke * .72f,
            )
        }
    }
    val dual = extra != null
    val k = if (dual) 1.24f else 1.56f
    val detail = r >= 22
    val showKey = detail && r * .29f >= 8.1f * textScale.coerceAtLeast(1f)
    val amountBand = if (showKey) r * .54f else r * 1.20f
    center(
        amount,
        x,
        if (showKey) y - r * .17f else y,
        compactFont(min(35f, r * if (dual) .51f else .58f), amountBand, textScale),
        Light,
        k * r,
        true,
    )
    if (showKey)
        center(
            key,
            x,
            y + r * .33f,
            compactFont(min(13.5f, r * .32f), r * .29f, textScale),
            Grey,
            k * r,
        )
}

internal fun Board.quota(
    all: List<Subscription>,
    linked: Boolean,
    now: Long = System.currentTimeMillis() / 1000,
    failures: Set<String> = emptySet(),
) {
    base(Glass)
    val big = textScale > 1.25f
    val noticeActive = notice?.visible == true
    val top = min(20f, h * .172f)
    val hasTime = linked && all.isNotEmpty()
    val cap = when {
        hasTime && w >= 203 -> if (noticeActive) 88f else 74f
        noticeActive -> 50f
        else -> 21f
    }
    val single = all.singleOrNull()
    val title = single?.name ?: if (all.size > 7) "AI 订阅   7 / " + all.size else "AI 订阅"
    label(title, pad, top, WidgetCards.quotaHeaderSize(h, textScale), Light, room - cap, true)
    if (hasTime) time(top, all.mapNotNull { it.measuredAt }.minOrNull(), Grey)
    val start = top * 1.75f
    val available = h - start - min(h * .085f, 13f)
    if (all.isEmpty()) {
        val y = start + available * .5f
        val r = min(available * .38f, room * .16f)
        for (i in 0..2) {
            val rr = r * (1f - i * .268f)
            arc(pad + r, y, rr, 0f, 360f, Rail, r * .143f)
            arc(pad + r, y, rr, -90f, 269f - i * 43, Series[i], r * .143f)
        }
        val x = pad + r * 2.45f
        label("选择服务", x, y - available * .1f, min(20f, available * .27f), Light, w - pad - x, true)
        label("额度与余额", x, y + available * .2f, min(12f, available * .20f), Grey, w - pad - x)
        return
    }
    val ordered =
        single?.let { it.quotaCardWindows(now, failed = it.id in failures) }.orEmpty()
    if (single != null && ordered.size == 1 && w >= 184 && h >= 85) {
        val win = ordered.first()
        val failed = single.id in failures
        val tint = if (failed) Grey else if (win.remaining <= 25) Apricot else Foam
        val r = min(available * .425f, room * .197f)
        val y = start + available * .48f
        val x = pad + r * 2.47f
        val space = w - pad - x
        dial(
            pad + r * 1.16f,
            y,
            r,
            tint,
            win,
            null,
            quotaPercent(win.remaining),
            if (failed) "上次剩余" else "剩余",
        )
        val details = win.resetsAt != null && WidgetCards.quotaSingleDetails(available, textScale)
        if (!big) label(
            quotaPeriod(win.label),
            x,
            start + available * .15f,
            min(15f, available * .17f),
            Grey,
            space,
        )
        val reset = win.resetsAt
        val hint =
            when {
                failed -> "同步失败"
                reset == null -> "暂无重置时间"
                else -> resetHint(reset, now)
            }
        val mainText =
            (if (failed) "上次已用 " else "已用 ") + quotaPercent(100 - win.remaining)
        if (big) {
            val info =
                WidgetCards.quotaDetailBands(
                    available,
                    textScale,
                    mainDesired = min(26f, available * .258f),
                    hintDesired = min(15f, available * .162f),
                )
            label(mainText, x, start + info.mainY, info.mainSize, Light, space, true)
            label(
                hint,
                x,
                start + info.hintY,
                info.hintSize,
                if (failed) Apricot else tint,
                space,
                true,
            )
        } else {
            label(
                mainText,
                x,
                start + available * if (details) .395f else .47f,
                min(26f, available * .258f),
                Light,
                space,
                true,
            )
            label(
                hint,
                x,
                start + available * if (details) .64f else .805f,
                min(15f, available * .162f),
                if (failed) Apricot else tint,
                space,
                true,
            )
            if (details)
                label("重置  " + conciseTime(reset!!), x, start + available * .84f, 12f, Grey, space)
        }
        return
    }
    val split = single != null && ordered.size > 1
    val items =
        if (split)
            ordered.take(3).map {
                single!!.copy(
                    name = quotaPeriod(it.label).replace("（7 天）", ""),
                    windows = listOf(it),
                )
            }
        else all.take(7)
    val n = items.size
    val cols = WidgetCards.quotaColumns(n, available, room, textScale)
    val levels = ceil(n.toFloat() / cols)
    val gap = if (levels > 1 && available > 165f) 10f else 0f
    val cellH = (available - gap * (levels - 1)) / levels
    val compact = WidgetCards.quotaCompact(cellH, room / cols, textScale)
    if (compact) {
        val plan = WidgetCards.quotaCompactPlan(n, available, room, textScale)
        val visible = items.take(plan.shown)
        val offset = start + ((available - plan.totalHeight) * .5f).coerceAtLeast(0f)
        visible.forEachIndexed { i, sub ->
            val x = pad + (i % plan.columns) * plan.cellWidth
            val y =
                offset + plan.rowBand * .5f +
                    (i / plan.columns) * (plan.rowBand + plan.rowGap)
            val reading = sub.quotaReading(now, failed = sub.id in failures)
            val failed = reading.failed
            val fresh = reading.freshness == Freshness.Valid
            val low = reading.windows.minByOrNull { it.remaining }
            val text = when {
                failed -> "同步失败"
                !split && low != null && (low.label == "5h" || low.label == "7d") ->
                    quotaPercent(low.remaining) + " · " + low.label
                low != null -> quotaPercent(low.remaining)
                sub.balance.isNotEmpty() ->
                    if (quotaBalancePrefix(failed, fresh) == "余额") sub.balance
                    else "上次 " + sub.balance
                else -> "—"
            }
            val sz = plan.fontSize
            label(sub.name, x, y, sz, Grey, plan.cellWidth * .51f, true)
            right(
                text,
                x + plan.cellWidth - 5f,
                y,
                sz,
                if (failed) Apricot else Series[i % Series.size],
                plan.cellWidth * .45f,
                true,
            )
        }
        return
    }
    items.forEachIndexed { i, sub ->
        val row = i / cols
        val columns = min(cols, n - row * cols)
        val cw = room / columns
        val x = pad + cw * (i % cols + .5f)
        val y = start + (cellH + gap) * row
        val failed = sub.id in failures
        val reading = sub.quotaReading(now, failed)
        val windows = reading.windows.sortedBy { it.remaining }
        val fresh = reading.freshness == Freshness.Valid
        val balancePrefix = quotaBalancePrefix(failed, fresh)
        val win = windows.firstOrNull()
        val extra = windows.getOrNull(1)
        val tint =
            if (failed) Grey
            else if (win != null && win.remaining <= 25) Apricot else Series[i % Series.size]
        val amount =
            when {
                win != null -> quotaPercent(win.remaining)
                sub.balance.isNotEmpty() -> sub.balance
                failed || sub.windows.isNotEmpty() -> "—"
                else -> sub.daysLeft()?.let { if (it < 0) "已到期" else it.toString() + "天" } ?: "—"
            }
        val key =
            when {
                failed && win != null -> "上次剩余"
                sub.balance.isNotEmpty() && balancePrefix == "上次余额" -> "上次余额"
                win != null && !split ->
                    when (win.label) {
                        "7d" -> "周剩余"
                        "5h" -> "5h 剩余"
                        else -> if (extra != null) win.label else "剩余"
                    }
                win != null -> "剩余"
                failed || sub.windows.isNotEmpty() -> "暂无读数"
                else -> sub.currency.ifBlank { if (sub.expireDate.isNotEmpty()) "到期" else "待连接" }
            }
        val hint =
            when {
                failed -> "同步失败"
                extra != null -> extra.label + "  " + quotaPercent(extra.remaining)
                win?.resetsAt != null -> {
                    val until = (win.resetsAt - now).coerceAtLeast(0)
                    val duration =
                        when {
                            until >= 86400 ->
                                (until / 86400).toString() +
                                    "天" +
                                    if (until % 86400 >= 3600) (until / 3600 % 24).toString() + "时"
                                    else ""
                            until >= 3600 ->
                                (until / 3600).toString() +
                                    "时" +
                                    if (until % 3600 >= 60) (until / 60 % 60).toString() + "分"
                                    else ""
                            else -> ((until + 59) / 60).toString() + "分"
                        }
                    duration + if (cw > 105f) "后重置" else "重置"
                }
                win != null -> quotaPeriod(win.label)
                sub.balance.isNotEmpty() ->
                    when {
                        fresh -> "账户余额"
                        reading.freshness == Freshness.Stale -> "采样已过期"
                        else -> "缺少采样时间"
                    }
                sub.windows.isNotEmpty() -> "暂无有效读数"
                sub.expireDate.isNotEmpty() -> sub.expireDate
                sub.id == "qwen" -> "官方控制台"
                else -> "待连接"
            }
        val hasName = n > 1
        val rad = min(cw * .382f, cellH * if (hasName) .285f else .34f)
        if (hasName)
            center(
                sub.name,
                x,
                y + cellH * .10f,
                compactFont(min(15f, cellH * .144f), cellH * .16f, textScale),
                Light,
                cw - 6,
                true,
            )
        dial(x, y + cellH * .50f, rad, tint, win, extra, amount, key)
        center(
            hint,
            x,
            y + cellH * .91f,
            compactFont(min(12f, cellH * .126f), cellH * .16f, textScale),
            if (failed) Apricot else Grey,
            cw - 5,
        )
    }
}
