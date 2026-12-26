package site.litzs.pulse.beecount

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import java.math.RoundingMode
import java.time.LocalDateTime
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*

internal fun LazyListScope.localFlow(ui: BeeLocalState) {
    val find = ui.filter
    val rows = find.rows(ui.book).let { list ->
        when (ui.ordering) {
            1 -> list.sortedBy { it.date }
            2 -> list.sortedByDescending { it.baseAmount }
            3 -> list.sortedBy { it.baseAmount }
            else -> list.sortedByDescending { it.date }
        }
    }
    val range = find.range
    item {
        PanelBox {
            Section(if (find.rent) "租金流水" else "流水 · ${rows.size} 笔", "筛选与搜索") { ui.open(BeePane.Filter) }
            Small(range?.let { "${it.from} 至 ${it.to}" } ?: "全部日期", lines = 2)
            val details = listOfNotNull(
                when (find.kind) { "income" -> "收入"; "expense" -> "支出"; "transfer" -> "转账"; else -> null },
                find.category, find.account, find.tag, find.query.takeUnless { ui.hidden }, if (find.stats) "计入统计" else null,
                if (find.budget) "计入预算" else null, if (find.onlyReceipts) "有附件" else null,
                if (find.uncategorized) "未分类" else null, if (find.unassigned) "未指定账户" else null,
                if (find.floor != null || find.ceiling != null) "金额区间" else null,
            ).filter { it.isNotBlank() } + find.advanced.summary()
            if (details.isNotEmpty()) Small(details.joinToString(" · "), Tide, lines = 4)
            val totals = rows.beeFigures()
            LocalPair("筛选合计", "+${ui.mask(totals.income)}   −${ui.mask(totals.expense)}")
            LocalStrip {
                LocalChip("本期", range == ui.book.period(ui.today)) { ui.flow(find.copy(range = ui.book.period(ui.today))) }
                LocalChip("全部日期", range == null) { ui.flow(find.copy(range = null)) }
                LocalChip("租金", find.rent) { ui.flow(find.copy(rent = !find.rent)) }
                if (rows.isNotEmpty()) LocalChip(if (ui.selection.size == rows.size) "取消全选" else "全选") {
                    ui.selection = if (ui.selection.size == rows.size) emptySet() else rows.mapTo(hashSetOf()) { it.id }
                }
                if (rows.isNotEmpty()) LocalChip("反选") {
                    ui.selection = rows.filterNot { it.id in ui.selection }.mapTo(hashSetOf()) { it.id }
                }
                if (find != BeeFind()) LocalChip("清除条件", color = 1) { ui.flow(BeeFind()) }
            }
            Spacer(Modifier.height(10.dp))
            Options(listOf("最新", "最早", "金额降序", "金额升序"), ui.ordering) { ui.ordering = it }
            if (find.rent) Small("按分类、标签或备注中的房租、租金和 rent 匹配，排除转账。", lines = 4)
        }
    }
    if (rows.isEmpty()) item { Notice("没有匹配的流水。可选择全部日期，或调整筛选条件。") }
    if (ui.ordering <= 1) {
        rows.groupBy { it.day }.forEach { (day, daily) ->
            item(key = "flow-day-$day") {
                val sum = daily.beeFigures()
                LocalPair(day.toString(), "+${ui.mask(sum.income)}   −${ui.mask(sum.expense)}") {
                    val ids = daily.mapTo(hashSetOf()) { it.id }
                    ui.selection = if (ui.selection.containsAll(ids)) ui.selection - ids else ui.selection + ids
                }
            }
            items(daily, key = { "flow-${it.id}" }) { row ->
                PanelBox(pad = 9) { LocalRow(ui, row, selectable = true) }
            }
        }
    } else {
        items(rows, key = { "flow-${it.id}" }) { row ->
            PanelBox(pad = 9) { LocalRow(ui, row, date = true, selectable = true) }
        }
    }
}

@Composable
internal fun LocalRow(ui: BeeLocalState, row: BeeRow, date: Boolean = false, selectable: Boolean = false) {
    val selected = selectable && row.id in ui.selection
    val color = if (row.transfer) Lime else if (row.expense) Copper else Tide
    val prefix = if (row.transfer) "转 " else if (row.expense) "−" else "+"
    val details = listOfNotNull(
        if (date) beeStamp.format(row.date) else beeClock.format(row.date),
        if (row.transfer) null else row.account, if (row.receipt != null && !ui.hidden) "小票 × ${row.receipt.imageCount}" else null,
        if (row.noStats && !row.transfer) "不计统计" else null,
        if (row.noBudget && row.expense) "不计预算" else null,
    ).filter { it.isNotBlank() }
    Row(Modifier.fillMaxWidth().clickable {
        if (selectable && ui.selection.isNotEmpty()) ui.selection = ui.selection.beeToggle(row.id)
        else ui.open(BeePane.Detail(row))
    }.padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (selectable) Checkbox(selected, {
            ui.selection = if (it) ui.selection + row.id else ui.selection - row.id
        })
        Column(Modifier.weight(1f)) {
            Strong(row.title, 15, lines = 2)
            Small(details.joinToString(" · "), lines = 2)
            if (!ui.hidden && row.note.isNotBlank()) Small(row.note, lines = 1)
            if (row.tags.isNotEmpty()) Small(row.tags.joinToString(" · ") { "#$it" }, Tide, lines = 2)
        }
        Column(horizontalAlignment = Alignment.End) {
            Strong(prefix + ui.mask(row.amount, row.currency), 15, color, lines = 2)
            if (row.currency != ui.book.currency) Small("≈ " + ui.mask(row.baseAmount), lines = 2)
        }
    }
}

@Composable
internal fun LocalDetail(ui: BeeLocalState, row: BeeRow) {
    val book = ui.book
    val category = book.categories.firstOrNull { it.kind == row.kind && it.name == row.category }
    val target = book.accounts.firstOrNull { it.name == row.toAccount }
    val source = book.accounts.firstOrNull { it.name == row.account }
    val tint = if (row.transfer) Lime else if (row.expense) Copper else Tide
    val noDraft = ui.hidden || ui.busy
    fun rate(amount: Long, base: Long) = if (ui.hidden) "••••" else base.toBigDecimal()
        .divide(amount.toBigDecimal(), 10, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    PanelBox {
        Strong(category?.label ?: row.title, 18, lines = 4)
        Strong(ui.mask(row.amount, row.currency), 26, tint, lines = 2)
        LocalPair("账本", book.name)
        LocalPair("类型", if (row.transfer) "转账" else if (row.expense) "支出" else "收入")
        LocalPair("发生时间", beeStamp.format(row.date))
        LocalPair("原币", row.currency)
        if (row.currency != book.currency) {
            LocalPair("折合 · ${book.currency}", ui.mask(row.baseAmount))
            LocalPair("每 1 ${row.currency}", "${rate(row.amount, row.baseAmount)} ${book.currency}")
            Small("按保存的金额反推汇率，仅用于核对这笔流水。", lines = 3)
        }
        if (source != null) {
            LocalPair(if (row.transfer) "转出账户" else "账户", source.name + if (source.hidden) " · 已隐藏" else "") {
                ui.flow(BeeFind(account = source.name))
            }
        } else LocalPair("账户", "未指定") { ui.flow(BeeFind(unassigned = true)) }
        if (row.transfer && target != null) {
            LocalPair("转入账户", target.name + if (target.hidden) " · 已隐藏" else "") {
                ui.flow(BeeFind(account = target.name))
            }
            LocalPair("实际到账", ui.mask(row.toAmount, target.currency), Tide)
            if (target.currency != row.currency) LocalPair("到账汇率", "1 ${row.currency} ≈ ${rate(row.amount, row.toAmount)} ${target.currency}")
            Small("仅更新转出和转入账户，不计入收支和预算。", lines = 3)
        }
        if (category != null) LocalPair("分类", category.label) { ui.open(BeePane.Lens(category = category)) }
        if (!row.transfer) LocalPair("计入统计", if (row.counted) "是" else "否")
        if (row.expense) LocalPair("计入预算", if (row.budgeted) "是" else "否")
        if (row.tags.isNotEmpty()) LocalStrip {
            row.tags.forEach { name ->
                val tag = book.tags.firstOrNull { it.name == name }
                LocalChip(name, color = tag?.color ?: 0) {
                    if (tag != null) ui.open(BeePane.Lens(tag = tag)) else ui.flow(BeeFind(tag = name))
                }
            }
        }
        if (row.note.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Small(if (ui.hidden) "备注已隐藏" else row.note, Print, lines = 1024)
        }
        if (row.receipt != null) {
            if (ui.hidden) Small("附件已隐藏")
            else LocalReceiptPreview(row.receipt, exportable = true)
        }
        var showId by remember { mutableStateOf(false) }
        val origin = when {
            row.id.startsWith("auto-") -> "周期入账"
            beeImportKey(row.id) != null -> "账单导入"
            else -> "流水单号"
        }
        if (!ui.hidden) LocalPair(origin, if (showId) "收起单号" else "查看单号") { showId = !showId }
        if (!ui.hidden && showId) Small(row.id, Print, lines = 8)
    }
    if (ui.hidden) {
        Notice(BEE_HIDDEN_EDIT_HINT)
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        BeeAction("编辑", Modifier.weight(1f), enabled = !noDraft, mark = Mark.EDIT) { ui.open(BeePane.Edit(row)) }
        BeeAction("复制一笔", Modifier.weight(1f), SoftSea, Tide, !noDraft, Mark.COPY) {
            ui.open(BeePane.Edit(row.copy(id = beeId(), date = LocalDateTime.now().withSecond(0).withNano(0),
                receipt = null), duplicate = true))
        }
    }
    LocalStrip {
        LocalChip("移至其他账本", color = 2) { ui.open(BeePane.Move(setOf(row.id))) }
        LocalChip("设为周期") {
            val next = maxOf(ui.today, row.day).plusMonths(1)
            ui.open(BeePane.Edit(row = row.copy(id = beeId(), receipt = null), repeat = true, day = next))
        }
        if (row.receipt != null) LocalChip("连同 ${row.receipt.imageCount} 张小票复制") {
            ui.open(BeePane.Edit(row.copy(id = beeId(), date = LocalDateTime.now().withSecond(0).withNano(0)), duplicate = true))
        }
    }
    BeeAction("删除本笔", Modifier.fillMaxWidth(), SoftOrange, Copper) {
        ui.confirm("将删除 ${row.day} 的${row.title} ${ui.mask(row.amount, row.currency)}，附件随流水删除，无法撤销。") {
            ui.update(book.copy(entries = book.entries.filterNot { it.id == row.id }), "已删除流水")
        }
    }
}
