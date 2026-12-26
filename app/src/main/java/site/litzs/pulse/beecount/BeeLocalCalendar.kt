package site.litzs.pulse.beecount

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import site.litzs.pulse.ui.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth

private fun compactMoney(value: Long, sign: String): String {
    val amount = BigDecimal.valueOf(value, 4)
    if (value in 1L..9_999L) return "$sign<1"
    val (shift, unit) = when {
        value >= 1_000_000_000_000L -> 8 to "亿"
        value >= 100_000_000L -> 4 to "万"
        value >= 10_000_000L -> 3 to "k"
        else -> 0 to ""
    }
    val scaled = amount.movePointLeft(shift)
    val decimals = if (scaled < BigDecimal.TEN && shift > 0) 1 else 0
    return sign + scaled.setScale(decimals, RoundingMode.DOWN).stripTrailingZeros().toPlainString() + unit
}

internal fun LazyListScope.localCalendar(ui: BeeLocalState) {
    val day = ui.day
    val month = YearMonth.from(day)
    val period = BeeDates(month.atDay(1), month.atEndOfMonth())
    val entries = ui.book.entries.filter { it.day in period }
    val byDay = entries.groupBy { it.day }
    val plans = ui.book.schedules.filter { it.active && it.next in period }.groupBy { it.next }
    val totals = entries.beeFigures()
    val chosen = byDay[day].orEmpty().sortedByDescending { it.date }
    val metrics = chosen.beeFigures()
    fun change(step: Long) {
        day.plusMonths(step).takeIf { it.year in 1900..2200 }?.let { ui.day = it }
    }
    item {
        LocalPager("${month.year} 年 ${month.monthValue} 月", "点按回到今天 · 左右滑动换月",
            previous = { change(-1) }, next = { change(1) }, focus = { ui.day = ui.today })
        LocalStrip {
            LocalDay("跳至", day) { ui.day = it }
            LocalChip("今天", day == ui.today) { ui.day = ui.today }
            LocalChip("本月统计", color = 2) {
                if (ui.book.startDay == 1) {
                    ui.reportDate = day
                    ui.reportSpan = 2
                } else {
                    ui.custom = period
                    ui.reportSpan = 5
                }
                ui.select(BeeArea.REPORT)
            }
        }
    }
    item {
        PanelBox(pad = 12) {
            LocalPair("本月 · ${byDay.size} 天 ${entries.size} 笔", "+${ui.mask(totals.income)}   −${ui.mask(totals.expense)}") {
                ui.flow(BeeFind(period))
            }
            LocalPair("自然月结余", ui.mask(totals.income - totals.expense), Tide) { ui.flow(BeeFind(period, stats = true)) }
            if (ui.book.startDay != 1) Small("按自然月展示，账期从每月 ${ui.book.startDay} 日开始。", lines = 2)
        }
    }
    item {
        var mode by remember { mutableIntStateOf(0) }
        PanelBox(pad = 8) {
            if (!ui.hidden) {
                Options(listOf("收支", "净额", "笔数"), mode) { mode = it }
                Spacer(Modifier.height(7.dp))
            }
            Row(Modifier.fillMaxWidth()) {
                "一二三四五六日".forEachIndexed { i, text ->
                    Box(Modifier.weight(1f).padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                        Small(text.toString(), if (i >= 5) Copper else Quiet)
                    }
                }
            }
            val start = month.atDay(1).dayOfWeek.value - 1
            val count = ((month.lengthOfMonth() + start + 6) / 7) * 7
            Column(Modifier.fillMaxWidth().pointerInput(day) {
                var distance = 0f
                detectHorizontalDragGestures(
                    onDragStart = { distance = 0f },
                    onHorizontalDrag = { change, dx -> change.consume(); distance += dx },
                    onDragEnd = {
                        if (distance > 54.dp.toPx()) change(-1)
                        if (distance < -54.dp.toPx()) change(1)
                    },
                )
            }) {
                (0 until count).chunked(7).forEach { week ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        week.forEach { index ->
                            val date = month.atDay(1).plusDays((index - start).toLong())
                            if (date !in period) Spacer(Modifier.weight(1f))
                            else CalendarDay(ui, date, byDay[date].orEmpty(), date in plans, if (ui.hidden) 2 else mode, Modifier.weight(1f))
                        }
                    }
                }
            }
            if (plans.isNotEmpty()) Small("圆点表示周期计划的下次入账日期。", lines = 2)
            if (!ui.hidden && mode != 2) Small("格内为简写，k 表示千。点日期查看准确金额。", lines = 3)
        }
    }
    item {
        Section(day.toString(), "记一笔") { ui.open(BeePane.Edit(day = day)) }
        LocalPair("当天 ${chosen.size} 笔", "+${ui.mask(metrics.income)}   −${ui.mask(metrics.expense)}") {
            ui.flow(BeeFind(BeeDates(day, day)))
        }
        if (chosen.isEmpty()) Small("当天没有流水。")
        plans[day].orEmpty().forEach { rule ->
            LocalPair("计划 · ${rule.template.title}", ui.mask(rule.template.amount, rule.template.currency), Lime) {
                ui.select(BeeArea.REPEAT)
            }
        }
    }
    items(chosen, key = { "day-${it.id}" }) { row -> PanelBox(pad = 13) { LocalRow(ui, row) } }
}

@Composable
private fun CalendarDay(ui: BeeLocalState, day: LocalDate, rows: List<BeeRow>, planned: Boolean, mode: Int, m: Modifier) {
    val selected = ui.day == day
    val f = rows.beeFigures()
    val background = if (selected) Tide else if (rows.isNotEmpty()) SoftSea else Panel
    val semantic = if (ui.hidden) "$day · ${rows.size} 笔"
        else "$day · 收入 ${ui.mask(f.income)} · 支出 ${ui.mask(f.expense)} · ${rows.size} 笔"
    Column(m.padding(1.dp).clip(RoundedCornerShape(10.dp)).background(background)
        .semantics(mergeDescendants = true) { contentDescription = semantic + if (planned) " · 有周期计划" else "" }
        .clickable(onClickLabel = "查看当天明细") { ui.day = day }
        .heightIn(min = if (mode == 0) 62.dp else 48.dp).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Strong(day.dayOfMonth.toString(), 14, if (selected) Color.White else if (day == ui.today) Copper else Print)
            if (planned) Dot(if (selected) Foam else Lime, 4)
        }
        val color = if (selected) Foam else Tide
        val negative = if (selected) Apricot else Copper
        when {
            mode == 2 || rows.isNotEmpty() && f.income == 0L && f.expense == 0L ->
                Small(if (rows.isEmpty()) "" else "${rows.size} 笔", color)
            mode == 1 -> {
                val net = f.income - f.expense
                if (net == 0L && rows.isNotEmpty()) Small("0", color)
                else if (net >= 0) CalendarAmount(net, "+", color) else CalendarAmount(-net, "−", negative)
            }
            else -> {
                CalendarAmount(f.income, "+", color)
                CalendarAmount(f.expense, "−", negative)
            }
        }
    }
}

@Composable
private fun CalendarAmount(value: Long, sign: String, tint: Color) {
    Text(if (value == 0L) "" else compactMoney(value, sign), fontSize = 10.sp, lineHeight = 14.sp,
        color = tint, maxLines = 1)
}
