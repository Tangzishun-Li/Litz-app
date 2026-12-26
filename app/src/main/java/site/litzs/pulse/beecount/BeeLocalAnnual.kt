package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDate

internal fun longestBeeStreak(days: Collection<LocalDate>): BeeDates? {
    var best: BeeDates? = null
    var start: LocalDate? = null
    var previous: LocalDate? = null
    for (day in days.toSortedSet()) {
        if (previous?.plusDays(1) != day) start = day
        val current = BeeDates(checkNotNull(start), day)
        if (current.length > (best?.length ?: 0L)) best = current
        previous = day
    }
    return best
}

internal fun LazyListScope.annualHighlights(
    ui: BeeLocalState, range: BeeDates, all: List<BeeRow>, counted: List<BeeRow>, totals: BeeFigures,
    points: List<BeeReportPoint>,
) {
    val recorded = all.filter { it.day <= ui.today }
    val days = recorded.mapTo(sortedSetOf()) { it.day }
    val streak = longestBeeStreak(days)
    val longest = streak?.length ?: 0L
    val current = points.filter { it.range.from <= ui.today || it.count > 0 }
    val activeMonths = current.filter { it.count > 0 }
    val net = totals.income - totals.expense
    val richest = activeMonths.maxByOrNull { it.figures.income }?.takeIf { it.figures.income > 0 }
    val highest = activeMonths.maxByOrNull { it.figures.expense }?.takeIf { it.figures.expense > 0 }
    val lowest = activeMonths.filter { it.figures.expense > 0 }.minByOrNull { it.figures.expense }
    val busiest = activeMonths.maxByOrNull { it.count }
    val costs = counted.filter { it.expense }
    val gains = counted.filterNot { it.expense }
    item {
        PanelBox {
            Strong("年度概况", 18)
            LocalPair("收支记录", "${counted.size} 笔") { ui.flow(BeeFind(range, stats = true)) }
            LocalPair("支出分类", "${costs.map { it.category }.distinct().size} 类") {
                ui.flow(BeeFind(range, kind = "expense", stats = true))
            }
            if (current.isNotEmpty()) LocalPair("月均支出 · ${current.size} 月", ui.dailyAverage(totals.expense, current.size.toLong()))
            LocalPair("净结余", ui.mask(net))
            if (!ui.hidden) LocalPair("结余率", beePercent(net, totals.income))
            if (busiest != null) LocalPair("记录最多的月份", "${busiest.label} · ${busiest.count} 笔") {
                ui.flow(BeeFind(busiest.range, stats = true))
            }
            if (!ui.hidden) {
                if (richest != null) MonthHighlight(ui, richest, "收入最高", true)
                if (highest != null) MonthHighlight(ui, highest, "支出最高", false)
                if (lowest != null && lowest != highest) MonthHighlight(ui, lowest, "有支出月份中最低", false)
            }
            Small("按账本起始日划分月份，月均值计入已到达的月份以及有记录的后续月份。", lines = 4)
        }
    }
    item {
        PanelBox {
            Strong("记账习惯", 18)
            LocalPair("记账天数", "${days.size} 天")
            LocalPair("累计记账", "${recorded.size} 笔") {
                if (recorded.isNotEmpty()) ui.flow(BeeFind(BeeDates(range.from, minOf(range.to, ui.today))))
            }
            if (streak != null) {
                LocalPair("最长连续", "$longest 天") { ui.flow(BeeFind(streak)) }
                Small("${streak.from} 至 ${streak.to}")
            }
            recorded.groupingBy { it.day.dayOfWeek }.eachCount().maxByOrNull { it.value }?.let { (day, count) ->
                val dayName = "一二三四五六日"[day.value - 1]
                LocalPair("最常记账", "周$dayName · $count 笔")
            }
            recorded.groupingBy { it.date.hour / 6 }.eachCount().maxByOrNull { it.value }?.let { (index, count) ->
                val hour = listOf("凌晨", "上午", "下午", "晚上")[index]
                LocalPair("高频时段", "$hour · $count 笔")
            }
            Small("习惯按发生日期统计到今天，包含转账和不计入统计的流水。", lines = 3)
        }
    }
    item {
        PanelBox {
            Strong("值得记住的几笔", 18)
            recorded.minByOrNull { it.date }?.let { AnnualEntry(ui, "首笔记录", it) }
            if (!ui.hidden) {
                costs.maxByOrNull { it.baseAmount }?.let { AnnualEntry(ui, "最大支出", it) }
                gains.maxByOrNull { it.baseAmount }?.let { AnnualEntry(ui, "最大收入", it) }
            }
            if (costs.isNotEmpty()) LocalPair("大额支出", "按折合金额排序") {
                ui.ordering = 2
                ui.flow(BeeFind(range, kind = "expense", stats = true))
            }
        }
    }
    item {
        PanelBox(color = SoftSea) {
            Strong("年度成就", 18, Tide)
            Achievement("连续记账 7 天", "最长 $longest 天", longest >= 7L)
            Achievement("累计记录 100 笔", "已记录 ${recorded.size} 笔", recorded.size >= 100)
            if (!ui.hidden) {
                Achievement("年度结余为正", ui.mask(net), net > 0)
                Spacer(Modifier.height(10.dp))
                BeeAction("生成年度分享卡片", Modifier.fillMaxWidth(), color = Tide) { ui.open(BeePane.Poster(range, true)) }
            }
        }
    }
}

@Composable
private fun MonthHighlight(ui: BeeLocalState, point: BeeReportPoint, label: String, income: Boolean) {
    val n = if (income) point.figures.income else point.figures.expense
    LocalPair(label, point.label + " · " + ui.mask(n), if (income) Tide else Copper) {
        ui.flow(BeeFind(point.range, kind = if (income) "income" else "expense", stats = true))
    }
}

@Composable
private fun AnnualEntry(ui: BeeLocalState, label: String, row: BeeRow) {
    LocalPair(label, "${row.day} · ${ui.mask(row.amount, row.currency)}") { ui.open(BeePane.Detail(row)) }
    Small(row.title + if (row.currency != ui.book.currency) " · 折合 ${ui.mask(row.baseAmount)}" else "", lines = 2)
}

@Composable
private fun Achievement(name: String, progress: String, reached: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Glyph(if (reached) Mark.DONE else Mark.TARGET, if (reached) Tide else Quiet, 20.dp)
        Column(Modifier.weight(1f)) {
            Strong(name, 15, lines = 2)
            Small(progress)
        }
        Small(if (reached) "已达成" else "进行中", if (reached) Tide else Quiet)
    }
}
