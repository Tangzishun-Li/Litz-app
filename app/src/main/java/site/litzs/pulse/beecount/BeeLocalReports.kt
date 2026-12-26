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
    if (book.overBudget(ui.today)) item { Notice("当前账期已有预算达到上限，请到预算页核对。", true) }
    items(book.cards, key = { "home-$it" }) { card ->
        when (card) {
            "本期收支" -> LocalTotals(ui, summary, range)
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
            "记账日历" -> PanelBox(click = { ui.select(BeeArea.DAYS) }) {
                val unique = book.entries.mapTo(mutableSetOf()) { it.day }
                var day = if (ui.today in unique) ui.today else ui.today.minusDays(1)
                var streak = 0
                while (day in unique) {
                    streak++
                    day = day.minusDays(1)
                }
                Strong("连续记账 $streak 天", 17)
                Small("本期已记录 ${rows.distinctBy { it.day }.size} 天 · 共 ${rows.size} 笔 · 查看日历", lines = 3)
            }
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

internal fun LazyListScope.localCalendar(ui: BeeLocalState) {
    val day = ui.day
    val month = YearMonth.from(day)
    val entries = ui.book.entries.filter { YearMonth.from(it.day) == month }.groupBy { it.day }
    item {
        LocalPager("${month.year} 年 ${month.monthValue} 月", "点按回到今天",
            previous = { if (day.year > 1900 || day.monthValue > 1) ui.day = day.minusMonths(1) },
            next = { if (day.year < 2200 || day.monthValue < 12) ui.day = day.plusMonths(1) },
            focus = { ui.day = ui.today })
    }
    item {
        PanelBox(pad = 9) {
            Row(Modifier.fillMaxWidth()) {
                "一二三四五六日".forEach {
                    Box(Modifier.weight(1f).padding(vertical = 4.dp), contentAlignment = Alignment.Center) { Small(it.toString()) }
                }
            }
            val start = month.atDay(1).dayOfWeek.value - 1
            val count = ((month.lengthOfMonth() + start + 6) / 7) * 7
            (0 until count).chunked(7).forEach { week ->
                Row(Modifier.fillMaxWidth()) {
                    week.forEach { position ->
                        val number = position - start + 1
                        if (number !in 1..month.lengthOfMonth()) Spacer(Modifier.weight(1f))
                        else {
                            val date = month.atDay(number)
                            val n = entries[date]?.size ?: 0
                            val selected = date == day
                            Column(Modifier.weight(1f).padding(1.dp).clip(RoundedCornerShape(11.dp))
                                .background(if (selected) Tide else if (n > 0) SoftSea else Panel)
                                .clickable(onClickLabel = "查看 $date 的 $n 笔流水") { ui.day = date }
                                .heightIn(min = 48.dp).padding(vertical = 5.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Strong(number.toString(), 14, if (selected) Color.White else if (date == ui.today) Copper else Print)
                                Small(if (n == 0) " " else "$n 笔", if (selected) Foam else Tide)
                            }
                        }
                    }
                }
            }
        }
    }
    val rows = entries[day].orEmpty().sortedByDescending { it.date }
    item {
        Section(day.toString(), "记一笔") { ui.open(BeePane.Edit(day = day)) }
        val f = rows.beeFigures()
        LocalPair("收入与支出", "+${ui.mask(f.income)}   −${ui.mask(f.expense)}")
        if (rows.isEmpty()) Small("当天没有流水。")
    }
    items(rows, key = { "day-${it.id}" }) { row -> PanelBox(pad = 13) { LocalRow(ui, row) } }
}

private val beeSpans = listOf("日", "周", "月", "季度", "年", "自选")
private fun reportRange(ui: BeeLocalState, date: LocalDate): BeeDates = when (ui.reportSpan) {
    0 -> BeeDates(date, date)
    1 -> BeeDates.week(date)
    2 -> ui.book.period(date)
    3 -> LocalDate.of(date.year, (date.monthValue - 1) / 3 * 3 + 1, 1).let {
        BeeDates(it, it.plusMonths(3).minusDays(1))
    }
    4 -> BeeDates(date.withDayOfYear(1), date.withDayOfYear(date.lengthOfYear()))
    else -> ui.custom
}

private fun shiftReport(ui: BeeLocalState, by: Long): LocalDate = when (ui.reportSpan) {
    0 -> ui.reportDate.plusDays(by)
    1 -> ui.reportDate.plusWeeks(by)
    2 -> ui.reportDate.plusMonths(by)
    3 -> ui.reportDate.plusMonths(by * 3)
    4 -> ui.reportDate.plusYears(by)
    else -> ui.reportDate
}

private fun beePercent(value: Long, base: Long): String {
    if (base == 0L) return "—"
    return BigDecimal.valueOf(value).movePointRight(2).divide(BigDecimal.valueOf(base), 1, RoundingMode.HALF_UP).toPlainString() + "%"
}

internal fun LazyListScope.localReport(ui: BeeLocalState) {
    val range = reportRange(ui, ui.reportDate)
    val previous = if (ui.reportSpan == 5) range.previous() else reportRange(ui, shiftReport(ui, -1))
    val yearAgo = BeeDates(range.from.minusYears(1), range.to.minusYears(1))
    val rows = ui.book.entries.filter { it.counted && it.day in range }
    val totals = rows.beeFigures()
    val costs = rows.filter { it.expense }
    val max = costs.maxByOrNull { it.baseAmount }
    item {
        Options(beeSpans, ui.reportSpan) { ui.reportSpan = it }
        if (ui.reportSpan == 5) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LocalDay("从", range.from, Modifier.weight(1f)) { ui.custom = BeeDates(it, maxOf(it, range.to)) }
                LocalDay("到", range.to, Modifier.weight(1f)) { ui.custom = BeeDates(minOf(it, range.from), it) }
            }
        } else {
            LocalPager("${range.from} 至 ${range.to}", "点按回到当前周期",
                previous = { shiftReport(ui, -1).takeIf { it.year >= 1900 }?.let { ui.reportDate = it } },
                next = { shiftReport(ui, 1).takeIf { it.year <= 2200 }?.let { ui.reportDate = it } },
                focus = { ui.reportDate = ui.today })
            LocalDay("定位日期", ui.reportDate, Modifier.fillMaxWidth()) { ui.reportDate = it }
        }
    }
    item { LocalTotals(ui, totals, range) }
    item {
        PanelBox {
            Strong(if (ui.reportSpan == 4) "${range.from.year} 年度报告" else "收支分析", 18)
            LocalPair("计入统计的收支", "${rows.size} 笔") { ui.flow(BeeFind(range, stats = true)) }
            LocalPair("支出笔数", "${costs.size} 笔") { ui.flow(BeeFind(range, kind = "expense", stats = true)) }
            val elapsed = if (ui.today in range) ChronoUnit.DAYS.between(range.from, ui.today) + 1 else range.length
            LocalPair("日均支出 · $elapsed 天", ui.dailyAverage(totals.expense, elapsed))
            if (max != null) LocalPair("最大支出 · ${max.title}", ui.mask(max.baseAmount)) { ui.open(BeePane.Detail(max)) }
            listOf("环比" to previous, "同比" to yearAgo).forEach { (name, interval) ->
                val old = ui.book.entries.filter { it.day in interval }.beeFigures()
                val delta = if (ui.hidden) "••••" else
                    "收入 ${beePercent(totals.income - old.income, old.income)}   支出 ${beePercent(totals.expense - old.expense, old.expense)}"
                LocalPair(name, delta) { ui.flow(BeeFind(interval, stats = true)) }
            }
            Small("按账本币种折算，排除转账及不计入统计的记录。对比期金额为零时显示横线。", lines = 4)
        }
    }
    item { LocalRank(ui, rows, range) }
    val monthly = range.length > 45
    val breakdown = rows.groupBy { if (monthly) it.day.withDayOfMonth(1) else it.day }
    item { Section(if (monthly) "按月汇总" else "按日汇总") }
    items(breakdown.keys.sortedDescending()) { d ->
        val summary = breakdown.getValue(d).beeFigures()
        val end = if (monthly) minOf(range.to, YearMonth.from(d).atEndOfMonth()) else d
        LocalPair(if (monthly) YearMonth.from(d).toString() else d.toString(),
            "+${ui.mask(summary.income)}   −${ui.mask(summary.expense)}") {
            ui.flow(BeeFind(BeeDates(maxOf(d, range.from), end), stats = true))
        }
    }
}

@Composable
private fun LocalRank(ui: BeeLocalState, rows: List<BeeRow>, range: BeeDates) {
    var group by remember { mutableIntStateOf(0) }
    var income by remember { mutableStateOf(false) }
    var limit by remember(group, income, range) { mutableIntStateOf(12) }
    val filtered = rows.filter { it.expense != income }
    val total = filtered.sumOf { it.baseAmount }
    val amounts = mutableMapOf<String, Long>()
    filtered.forEach { row ->
        val keys = when (group) {
            0 -> listOf(row.category)
            1 -> listOf(row.account)
            else -> row.tags
        }
        keys.forEach { amounts[it] = (amounts[it] ?: 0L) + row.baseAmount }
    }
    PanelBox {
        Section("收支排行", if (income) "切至支出" else "切至收入") { income = !income }
        Options(listOf("分类", "账户", "标签"), group) { group = it }
        if (group == 2) Small("同一笔流水可有多个标签，各标签占比合计可能超过 100%。", lines = 3)
        if (amounts.isEmpty()) Small("当前没有可汇总的流水。")
        amounts.entries.sortedByDescending { it.value }.take(limit).forEach { (name, amount) ->
            val percent = if (ui.hidden) "" else beePercent(amount, total)
            LocalPair(name.ifEmpty { if (group == 0) "未分类" else "未指定账户" },
                "${ui.mask(amount)}   $percent", if (income) Tide else Copper) {
                ui.flow(BeeFind(range, kind = if (income) "income" else "expense", stats = true,
                    category = if (group == 0) name else "", account = if (group == 1) name else "",
                    tag = if (group == 2) name else "", uncategorized = group == 0 && name.isEmpty(),
                    unassigned = group == 1 && name.isEmpty()))
            }
        }
        if (amounts.size > limit) LocalChip("更多") { limit += 20 }
    }
}
