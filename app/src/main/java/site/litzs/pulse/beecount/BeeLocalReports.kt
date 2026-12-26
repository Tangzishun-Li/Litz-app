package site.litzs.pulse.beecount

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

internal fun LazyListScope.localHome(ui: BeeLocalState) {
    val book = ui.book
    val range = BeeDates.month(ui.month, book.startDay)
    val rows = book.entries.filter { it.day in range }
    val summary = rows.beeFigures()
    val habits by lazy { BeeActivitySummary(book, ui.today) }
    item { LocalMonth(ui) }
    if (book.entries.isEmpty()) item {
        PanelBox(color = SoftSea) {
            Strong("开始记录第一笔收支", 18, Tide, lines = 2)
            Small("可直接记一笔，也可先添加常用账户、导入微信或支付宝账单。", Print, lines = 4)
            Spacer(Modifier.height(10.dp))
            LocalStrip {
                LocalChip("记一笔", true) { ui.open(BeePane.Edit()) }
                LocalChip("新建账户") { ui.open(BeePane.Wallet()) }
                LocalChip("导入账单") { ui.select(BeeArea.DATA) }
            }
        }
    }
    if (!ui.hidden && book.overBudget(ui.today)) item { Notice("当前账期已有预算达到上限，请到预算页核对。", true) }
    items(book.cards, key = { "home-$it" }) { card ->
        when (card) {
            "本期收支" -> when (book.summaryStyle) {
                1 -> BeeSummaryRing(ui, summary, range)
                2 -> PanelBox(click = { ui.flow(BeeFind(range, stats = true)) }) {
                    LocalPair("本期结余", ui.mask(summary.income - summary.expense), Tide)
                    Small("收入 ${ui.mask(summary.income)}  ·  支出 ${ui.mask(summary.expense)}", lines = 3)
                }
                else -> LocalTotals(ui, summary, range)
            }
            "常用分类" -> if (!ui.hidden) FastCategories(ui, habits) else Small("常用分类已隐藏")
            "消费节奏" -> SpendingPace(ui, habits)
            "今日与本周" -> PanelBox {
                Strong("近期收支", 17)
                val day = ui.today
                val yesterday = day.minusDays(1)
                listOf("今天" to BeeDates(day, day), "昨天" to BeeDates(yesterday, yesterday),
                    "本周" to BeeDates.week(day)).forEach { (label, dates) ->
                    val f = book.entries.filter { it.day in dates }.beeFigures()
                    LocalPair(label, "+${ui.mask(f.income)}   −${ui.mask(f.expense)}") {
                        ui.flow(BeeFind(dates))
                    }
                }
            }
            "净资产" -> {
                val totals = remember(book, ui.today) { book.totals(ui.today) }
                PanelBox(click = { ui.select(BeeArea.MONEY) }) {
                    Small("净资产 · 截至今日")
                    Strong(ui.mask(totals.net), 24, lines = 2)
                    LocalPair("资产", ui.mask(totals.assets), Tide)
                    LocalPair("负债", ui.mask(totals.debts), Copper)
                    if (book.accounts.isEmpty()) Small("先添加账户。未指定账户的流水仅计入收支。", lines = 3)
                }
            }
            "预算" -> PanelBox(click = { ui.select(BeeArea.BUDGET) }) {
                Strong("月度预算", 17)
                if (book.budget == 0L) Small("尚未设定，点此设置总预算和分类预算。", lines = 3)
                else LocalLimit(ui, book.budget, summary.spent, range)
            }
            "最近流水" -> PanelBox {
                Section("最近流水", "本期全部") { ui.flow(BeeFind(range)) }
                if (rows.isEmpty()) Small("所选账期还没有流水。")
                rows.sortedByDescending { it.date }.take(5).forEach { LocalRow(ui, it, date = true) }
            }
            "支出排行" -> PanelBox {
                Section("支出排行", "统计") {
                    ui.reportDate = range.from
                    ui.reportSpan = 2
                    ui.select(BeeArea.REPORT)
                }
                val ranked = rows.filter { it.counted && it.expense }.groupBy { it.category }
                    .mapValues { it.value.sumOf(BeeRow::baseAmount) }.entries.sortedByDescending { it.value }
                if (ranked.isEmpty()) Small("暂无支出。")
                ranked.take(5).forEach { (name, amount) ->
                    LocalPair(name.ifBlank { "未分类" }, ui.mask(amount), Copper) {
                        ui.flow(BeeFind(range, kind = "expense", category = name, stats = true,
                            uncategorized = name.isBlank()))
                    }
                }
            }
            "记账日历" -> if (!ui.hidden) HabitDays(ui, habits) else Small("打卡记录已隐藏")
            "即将入账" -> PanelBox {
                Section("即将入账", "周期") { ui.select(BeeArea.REPEAT) }
                val due = book.schedules.filter { it.active }.sortedBy { it.next }.take(3)
                if (due.isEmpty()) Small("设置工资、房租或订阅续费，每期自动记入本机。", lines = 3)
                due.forEach { rule ->
                    val edit = BeePane.Edit(rule = rule, repeat = true)
                    val openRule: (() -> Unit)? = if (ui.requiresVisibleAmounts(edit)) null else ({ ui.open(edit) })
                    LocalPair("${rule.next} · ${rule.template.title}",
                        ui.mask(rule.template.amount, rule.template.currency), tap = openRule)
                }
                if (due.isNotEmpty() && ui.hidden) Small(BEE_HIDDEN_EDIT_HINT, lines = 4)
            }
        }
    }
    item {
        LocalStrip {
            LocalChip("自定义概览") { ui.open(BeePane.Cards) }
            LocalChip("租金流水", color = 2) { ui.flow(BeeFind(range, rent = true)) }
            LocalChip("跨模块记账", color = 2) { ui.select(BeeArea.DATA) }
        }
    }
}

@Composable
private fun LocalTotals(ui: BeeLocalState, f: BeeFigures, range: BeeDates) {
    PanelBox(color = Navy, click = { ui.flow(BeeFind(range, stats = true)) }) {
        Small("结余 · ${ui.book.currency}", Foam)
        Strong(ui.mask(f.income - f.expense), 27, Color.White, lines = 2)
        Spacer(Modifier.height(13.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BeeAmount("收入", ui.mask(f.income), Foam, Modifier.weight(1f))
            BeeAmount("支出", ui.mask(f.expense), Apricot, Modifier.weight(1f))
        }
    }
}

private val beeSpans = listOf("日", "周", "月", "季度", "年", "自选", "全部")

private fun reportRange(ui: BeeLocalState, date: LocalDate): BeeDates {
    val book = ui.book
    val monthStart = book.period(date).from
    return when (ui.reportSpan) {
        0 -> BeeDates(date, date)
        1 -> BeeDates.week(date)
        2 -> book.period(date)
        3 -> monthStart.withMonth((monthStart.monthValue - 1) / 3 * 3 + 1).let {
            BeeDates(it, it.plusMonths(3).minusDays(1))
        }
        4 -> monthStart.withMonth(1).let { BeeDates(it, it.plusYears(1).minusDays(1)) }
        6 -> BeeDates(book.entries.minOfOrNull { it.day } ?: ui.today, book.entries.maxOfOrNull { it.day } ?: ui.today)
        else -> ui.custom
    }
}

private fun shiftReport(ui: BeeLocalState, by: Long): LocalDate = when (ui.reportSpan) {
    0 -> ui.reportDate.plusDays(by)
    1 -> ui.reportDate.plusWeeks(by)
    2 -> ui.reportDate.plusMonths(by)
    3 -> ui.reportDate.plusMonths(by * 3)
    4 -> ui.reportDate.plusYears(by)
    else -> ui.reportDate
}

internal fun beePercent(value: Long, base: Long): String {
    if (base == 0L) return "—"
    return BigDecimal.valueOf(value).movePointRight(2).divide(BigDecimal.valueOf(base), 1, RoundingMode.HALF_UP).toPlainString() + "%"
}

@Composable
private fun ReportDates(ui: BeeLocalState, range: BeeDates) {
    LocalStrip {
        beeSpans.forEachIndexed { i, name ->
            LocalChip(name, ui.reportSpan == i, color = if (ui.reportSpan == i) 0 else 5) {
                if (i == 5 && ui.reportSpan != 5) ui.custom = range
                ui.reportSpan = i
            }
        }
    }
    if (ui.reportSpan == 5) {
        val today = ui.today
        val quarter = LocalDate.of(today.year, (today.monthValue - 1) / 3 * 3 + 1, 1)
        LocalStrip {
            listOf("近 7 天" to BeeDates(today.minusDays(6), today),
                "近 30 天" to BeeDates(today.minusDays(29), today),
                "本季至今" to BeeDates(quarter, today),
                "上季度" to BeeDates(quarter.minusMonths(3), quarter.minusDays(1)),
                "近半年" to BeeDates(today.minusMonths(6).plusDays(1), today),
                "近一年" to BeeDates(today.minusYears(1).plusDays(1), today),
                "今年至今" to BeeDates(today.withDayOfYear(1), today)).forEach { (name, dates) ->
                LocalChip(name, dates == range) { ui.custom = dates }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LocalDay("从", range.from, Modifier.weight(1f)) { ui.custom = BeeDates(it, maxOf(it, range.to)) }
            LocalDay("到", range.to, Modifier.weight(1f)) { ui.custom = BeeDates(minOf(it, range.from), it) }
        }
    } else if (ui.reportSpan == 6) {
        Small("本账本全部流水 · ${range.from} 至 ${range.to}", lines = 3)
    } else {
        LocalPager("${range.from} 至 ${range.to}", "点按回到当前周期",
            previous = { shiftReport(ui, -1).takeIf { it.year >= 1900 }?.let { ui.reportDate = it } },
            next = { shiftReport(ui, 1).takeIf { it.year <= 2200 }?.let { ui.reportDate = it } },
            focus = { ui.reportDate = ui.today })
        LocalStrip {
            LocalDay("定位日期", ui.reportDate) { ui.reportDate = it }
            if (ui.reportSpan != 4) LocalChip("年度报告", color = 2) { ui.reportSpan = 4 }
            if (!ui.hidden && (ui.reportSpan == 2 || ui.reportSpan == 4)) {
                LocalChip("分享卡片") { ui.open(BeePane.Poster(range, ui.reportSpan == 4)) }
            }
        }
    }
}

internal fun LazyListScope.localReport(ui: BeeLocalState) {
    val range = reportRange(ui, ui.reportDate)
    val book = ui.book
    val all = book.entries.filter { it.day in range }
    val rows = all.filter { it.counted }
    val totals = rows.beeFigures()
    val annual = ui.reportSpan == 4
    val points = beeReportPoints(rows, range, book.startDay)
    item { Column(verticalArrangement = Arrangement.spacedBy(7.dp)) { ReportDates(ui, range) } }
    if (annual) item { Section("${range.from.year} 年度报告") }
    item { LocalTotals(ui, totals, range) }
    if (all.isEmpty()) {
        item { Notice("本期没有流水。可切换周期，或通过自选日期查看其他时间。") }
        return
    }
    if (rows.isNotEmpty()) item { ReportTrend(ui, points, range) }
    else item { Notice("本期只有转账或不计入统计的记录。") }
    if (annual) annualHighlights(ui, range, all, rows, totals, points)
    item {
        PanelBox {
            Strong("收支分析", 18)
            LocalPair("计入统计的收支", "${rows.size} 笔") { ui.flow(BeeFind(range, stats = true)) }
            val costs = rows.filter { it.expense }
            LocalPair("支出笔数", "${costs.size} 笔") { ui.flow(BeeFind(range, kind = "expense", stats = true)) }
            LocalPair("收入笔数", "${rows.size - costs.size} 笔") { ui.flow(BeeFind(range, kind = "income", stats = true)) }
            val elapsed = if (ui.today in range) ChronoUnit.DAYS.between(range.from, ui.today) + 1 else range.length
            LocalPair("日均支出 · $elapsed 天", ui.dailyAverage(totals.expense, elapsed))
            if (costs.isNotEmpty()) LocalPair("平均每笔支出", ui.dailyAverage(totals.expense, costs.size.toLong()))
            if (!annual) costs.maxByOrNull { it.baseAmount }?.let { max ->
                LocalPair("最大支出 · ${max.title}", ui.mask(max.baseAmount)) { ui.open(BeePane.Detail(max)) }
            }
            if (ui.reportSpan != 6) {
                val previous = if (ui.reportSpan == 5) range.previous() else reportRange(ui, shiftReport(ui, -1))
                val yearAgo = if (ui.reportSpan in 2..4) reportRange(ui, ui.reportDate.minusYears(1))
                    else BeeDates(range.from.minusYears(1), range.to.minusYears(1))
                val comparisons = listOf("环比" to previous, "同比" to yearAgo)
                comparisons.forEach { (label, interval) ->
                    val old = book.entries.filter { it.day in interval }.beeFigures()
                    val delta = if (ui.hidden) "••••" else
                        "收入 ${beePercent(totals.income - old.income, old.income)}   支出 ${beePercent(totals.expense - old.expense, old.expense)}"
                    LocalPair(label, delta) { ui.flow(BeeFind(interval, stats = true)) }
                    Small("${interval.from} 至 ${interval.to} · +${ui.mask(old.income)}   −${ui.mask(old.expense)}", lines = 3)
                }
            }
            Small("金额按保存时的账本币种折算，排除转账和不计入统计的收支。对比基数为零时显示横线。", lines = 4)
        }
    }
    if (rows.isEmpty()) return
    item { ReportRank(ui, rows, range) }
    item { Section("分段汇总") }
    items(points.asReversed()) { point ->
        val figures = point.figures
        LocalPair(point.fullLabel, "+${ui.mask(figures.income)}   −${ui.mask(figures.expense)}") {
            ui.flow(BeeFind(point.range, stats = true))
        }
    }
}
