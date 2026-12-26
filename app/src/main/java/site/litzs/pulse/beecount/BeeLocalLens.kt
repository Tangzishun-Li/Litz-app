package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth

private fun BeeBookData.lookup(panel: BeePane.Lens, range: BeeDates?, children: Boolean): BeeFind {
    val category = panel.category
    return if (category != null) BeeFind(range, kind = category.kind, category = category.name, includeChildren = children)
        else BeeFind(range, tag = requireNotNull(panel.tag).name)
}

@Composable
internal fun LocalLens(ui: BeeLocalState, panel: BeePane.Lens) {
    val book = ui.book
    val category = panel.category
    val tag = panel.tag
    val title = category?.label ?: tag?.name ?: return
    val children = remember(book, category) { book.categories.filter { category != null && it.kind == category.kind && it.parent == category.name } }
    var direct by remember { mutableStateOf(false) }
    var span by remember { mutableIntStateOf(0) }
    var anchor by remember { mutableStateOf(book.period(ui.today).from) }
    var custom by remember { mutableStateOf(book.period(ui.today)) }
    var order by remember { mutableIntStateOf(0) }
    var migrating by remember { mutableStateOf(false) }
    val range = when (span) {
        1 -> BeeDates.month(YearMonth.from(anchor), book.startDay)
        2 -> LocalDate.of(anchor.year, 1, book.startDay).let { BeeDates(it, it.plusYears(1).minusDays(1)) }
        3 -> custom
        else -> null
    }
    val find = book.lookup(panel, range, !direct)
    val matches = remember(book, find) { find.rows(book) }
    val rows = remember(matches, order) {
        when (order) {
            1 -> matches.sortedBy { it.date }
            2 -> matches.sortedByDescending { it.baseAmount }
            3 -> matches.sortedBy { it.baseAmount }
            else -> matches.sortedByDescending { it.date }
        }
    }
    val summary = remember(rows) { rows.beeFigures() }
    val count = remember(rows) { rows.count { it.counted } }
    val type = if (category == null) "标签" else if (category.kind == "income") "收入" else "支出"
    Section("$type · $title", "编辑") {
        if (category != null) ui.open(BeePane.Group(category, category.kind))
        else ui.open(BeePane.Label(tag))
    }
    val options = listOf("全部", "按月", "按年", "自选")
    LocalGrid(options, 4) { name, m ->
        val index = options.indexOf(name)
        LocalChip(name, span == index, m) { span = index }
    }
    if (range != null && span != 3) {
        val step = if (span == 1) 1L else 12L
        LocalPager(if (span == 1) "${anchor.year} 年 ${anchor.monthValue} 月" else "${anchor.year} 年",
            "${range.from} 至 ${range.to}",
            previous = { anchor.minusMonths(step).takeIf { it.year >= 1900 }?.let { anchor = it } },
            next = { anchor.plusMonths(step).takeIf { it.year <= 2200 }?.let { anchor = it } },
            focus = { anchor = book.period(ui.today).from })
    }
    if (span == 3) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LocalDay("从", custom.from, Modifier.weight(1f)) { custom = BeeDates(it, maxOf(it, custom.to)) }
        LocalDay("至", custom.to, Modifier.weight(1f)) { custom = BeeDates(minOf(custom.from, it), it) }
    }
    if (children.isNotEmpty()) LocalToggle("只统计直接记入此分类的流水", direct) { direct = it }
    PanelBox {
        Strong("${rows.size} 笔 · 其中 $count 笔计入统计", 16, lines = 2)
        if (category == null) {
            LocalPair("收入", ui.mask(summary.income), Tide)
            LocalPair("支出", ui.mask(summary.expense), Copper)
            LocalPair("结余", ui.mask(summary.income - summary.expense))
        } else {
            val amount = summary.income + summary.expense
            val all = remember(book, range, category.kind) {
                book.entries.sumOf { if (it.kind == category.kind && it.counted && (range == null || it.day in range)) it.baseAmount else 0L }
            }
            val share = if (all == 0L) "—" else if (ui.hidden) "••••" else
                amount.toBigDecimal().movePointRight(2).divide(all.toBigDecimal(), 1, RoundingMode.HALF_UP).toPlainString() + "%"
            LocalPair("${type}合计", ui.mask(amount), if (category.kind == "income") Tide else Copper)
            LocalPair("占同期全部$type", share)
            if (count > 0) LocalPair("平均每笔", ui.dailyAverage(amount, count.toLong()))
        }
        if (rows.size != count) Small("汇总排除转账和不计入统计的收支，明细仍显示全部匹配流水。", lines = 4)
    }
    LocalStrip {
        LocalChip("查看全部明细", true) { ui.ordering = order; ui.flow(find) }
        if (!ui.hidden && rows.isNotEmpty()) LocalChip("批量管理", color = 2) {
            ui.flow(find)
            ui.selection = rows.mapTo(hashSetOf()) { it.id }
            ui.open(BeePane.Batch)
        }
        if (!ui.hidden) LocalChip("迁移${if (category != null) "分类" else "标签"}", migrating, color = 1) { migrating = !migrating }
    }
    if (migrating && !ui.hidden) key(find) { LensMigration(ui, panel, rows, range == null) }
    if (children.isNotEmpty() && !direct && category != null) {
        val groups = remember(rows) { rows.groupBy { it.category } }
        val active = children.filter { it.name in groups }
        Section("分类构成")
        fun totals(name: String): String {
            val bucket = groups[name].orEmpty()
            val amount = bucket.sumOf { if (it.counted) it.baseAmount else 0L }
            return "${bucket.size} 笔 · ${ui.mask(amount)}"
        }
        LocalPair("直接记入", totals(category.name)) { direct = true }
        if (active.size <= 8) active.forEach { child ->
            LocalPair(child.name, totals(child.name), beeColors[child.color]) { ui.flow(find.copy(category = child.name, includeChildren = false)) }
        }
        if (active.size > 8) LocalChoices(active, { it.name }, { false }, { it.color }) {
            ui.flow(find.copy(category = it.name, includeChildren = false))
        }
    }
    if (rows.isNotEmpty()) {
        val months = remember(rows, book.startDay) { rows.groupBy { MonthWindow.current(it.day, book.startDay) }.toSortedMap(reverseOrder()) }
        if (months.size > 1) {
            Section("分月收支")
            months.entries.take(6).forEach { (month, entries) ->
                val f = entries.beeFigures()
                LocalPair(month.toString(), "+${ui.mask(f.income)}   −${ui.mask(f.expense)}") {
                    val full = BeeDates.month(month, book.startDay)
                    ui.flow(find.copy(range = range?.let { BeeDates(maxOf(it.from, full.from), minOf(it.to, full.to)) } ?: full))
                }
            }
        }
        Options(listOf("最新", "最早", "金额降序", "金额升序"), order) { order = it }
        rows.take(10).forEach { row -> PanelBox(pad = 10) { LocalRow(ui, row, date = true) } }
        if (rows.size > 10) BeeAction("查看全部 ${rows.size} 笔", Modifier.fillMaxWidth()) { ui.ordering = order; ui.flow(find) }
    } else Notice("所选时段没有匹配的流水。")
}

@Composable
private fun LensMigration(ui: BeeLocalState, panel: BeePane.Lens, rows: List<BeeRow>, allTime: Boolean) {
    val book = ui.book
    val fromCategory = panel.category
    val tag = panel.tag
    val ids = remember(rows) { rows.mapTo(hashSetOf()) { it.id } }
    var destination by remember { mutableStateOf("") }
    var includeRules by remember { mutableStateOf(false) }
    val names = when {
        fromCategory != null -> book.categories.filter { it.kind == fromCategory.kind && it.name != fromCategory.name }
            .associate { it.name to it.label }
        else -> book.tags.filter { it.name != tag?.name }.associate { it.name to it.name }
    }
    if (names.isEmpty()) {
        Notice("请先创建另一个可用的目标。")
        return
    }
    val kind = if (fromCategory != null) "分类" else "标签"
    Strong("迁移到其他$kind")
    Small("仅迁移这些明细，保留原${kind}、层级与预算。目标已有相同标签时将去重。", lines = 4)
    LocalChoices(names.keys.toList(), { names.getValue(it) }, { it == destination }, columns = 2) { destination = it }
    fun match(row: BeeRow) = if (fromCategory != null) row.kind == fromCategory.kind && row.category == fromCategory.name
        else tag != null && tag.name in row.tags
    val rules = book.schedules.count { match(it.template) }
    if (allTime && rules > 0) LocalToggle("一并迁移直接关联的 $rules 个周期计划", includeRules) { includeRules = it }
    val count = if (fromCategory == null) rows.size else rows.count { it.category != destination }
    val linked = if (allTime && includeRules) rules else 0
    BeeAction("核对 $count 笔明细和 $linked 个周期计划", Modifier.fillMaxWidth(), SoftOrange, Copper,
        enabled = destination.isNotEmpty() && (count > 0 || linked > 0)) {
        val source = fromCategory?.label ?: tag?.name.orEmpty()
        val target = names.getValue(destination)
        fun update(row: BeeRow) = if (fromCategory != null) row.copy(category = destination)
            else row.copy(tags = row.tags.map { if (it == tag?.name) destination else it }.distinct())
        val next = book.copy(
            entries = book.entries.map { if (it.id in ids) update(it) else it },
            schedules = if (linked == 0) book.schedules else book.schedules.map {
                if (match(it.template)) it.copy(template = update(it.template)) else it
            },
        )
        ui.confirm("将「$source」所选范围内的 $count 笔明细和 $linked 个直接关联计划迁移到「$target」。两个${kind}都会保留。") {
            ui.update(next, "已迁移 $count 笔流水和 $linked 个计划")
        }
    }
}
