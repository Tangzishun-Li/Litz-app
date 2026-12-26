package site.litzs.pulse.beecount

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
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
                find.category, find.account, find.tag, find.query, if (find.stats) "计入统计" else null,
                if (find.budget) "计入预算" else null, if (find.onlyReceipts) "有附件" else null,
                if (find.uncategorized) "未分类" else null, if (find.unassigned) "未指定账户" else null,
                if (find.floor != null || find.ceiling != null) "金额区间" else null,
            ).filter { it.isNotBlank() }
            if (details.isNotEmpty()) Small(details.joinToString(" · "), Tide, lines = 4)
            val totals = rows.beeFigures()
            LocalPair("筛选合计", "+${ui.mask(totals.income)}   −${ui.mask(totals.expense)}")
            LocalStrip {
                LocalChip("本期") { ui.flow(BeeFind(ui.book.period(ui.today))) }
                LocalChip("全部日期") { ui.flow(BeeFind()) }
                LocalChip("租金", find.rent) { ui.flow(find.copy(rent = !find.rent)) }
                if (rows.isNotEmpty()) LocalChip("全选") { ui.selection = rows.map { it.id }.toSet() }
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
                LocalPair(day.toString(), "+${ui.mask(sum.income)}   −${ui.mask(sum.expense)}")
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
    val selected = row.id in ui.selection
    val color = if (row.transfer) Lime else if (row.expense) Copper else Tide
    val prefix = if (row.transfer) "转 " else if (row.expense) "−" else "+"
    val details = listOfNotNull(
        if (date) beeStamp.format(row.date) else beeClock.format(row.date),
        if (row.transfer) null else row.account, if (row.receipt != null) "附件" else null,
        if (row.noStats && !row.transfer) "不计统计" else null,
        if (row.noBudget && row.expense) "不计预算" else null,
    ).filter { it.isNotBlank() }
    Row(Modifier.fillMaxWidth().clickable { ui.open(BeePane.Detail(row)) }.padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (selectable) Checkbox(selected, {
            ui.selection = if (it) ui.selection + row.id else ui.selection - row.id
        })
        Column(Modifier.weight(1f)) {
            Strong(row.title, 15, lines = 2)
            Small(details.joinToString(" · "), lines = 2)
            if (!ui.hidden && row.note.isNotBlank()) Small(row.note, lines = 1)
        }
        Strong(prefix + ui.mask(row.amount, row.currency), 15, color, lines = 2)
    }
}

@Composable
internal fun LocalDetail(ui: BeeLocalState, row: BeeRow) {
    PanelBox {
        Strong(row.title, 18, lines = 3)
        Strong(ui.mask(row.amount, row.currency), 26, if (row.expense) Copper else Tide, lines = 2)
        LocalPair("类型", if (row.transfer) "转账" else if (row.expense) "支出" else "收入")
        LocalPair("发生时间", beeStamp.format(row.date))
        if (row.currency != ui.book.currency) LocalPair("折合", ui.mask(row.baseAmount))
        if (row.account.isNotBlank()) LocalPair(if (row.transfer) "转出" else "账户", row.account) {
            ui.flow(BeeFind(account = row.account))
        }
        if (row.transfer) {
            val target = ui.book.accounts.single { it.name == row.toAccount }
            LocalPair("转入 · ${target.name}", ui.mask(row.toAmount, target.currency)) {
                ui.flow(BeeFind(account = target.name))
            }
        }
        if (row.category.isNotBlank()) LocalPair("分类", row.category) {
            ui.flow(BeeFind(kind = row.kind, category = row.category))
        }
        if (!row.transfer) LocalPair("计入统计", if (row.counted) "是" else "否")
        if (row.expense) LocalPair("计入预算", if (row.budgeted) "是" else "否")
        LocalStrip {
            row.tags.forEach { tag -> LocalChip(tag, color = ui.book.tags.firstOrNull { it.name == tag }?.color ?: 0) {
                ui.flow(BeeFind(tag = tag))
            } }
        }
        if (row.note.isNotBlank()) Small(if (ui.hidden) "备注已隐藏" else row.note, Print, lines = 64)
        if (row.receipt != null) {
            if (ui.hidden) Small("附件已隐藏")
            else LocalReceiptPreview(row.receipt)
        }
    }
    if (ui.hidden) Notice(BEE_HIDDEN_EDIT_HINT)
    else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        BeeAction("编辑", Modifier.weight(1f), mark = Mark.EDIT) { ui.open(BeePane.Edit(row)) }
        BeeAction("复制一笔", Modifier.weight(1f), SoftSea, Tide, mark = Mark.COPY) {
            ui.open(BeePane.Edit(row.copy(id = beeId(), date = java.time.LocalDateTime.now(), receipt = null)))
        }
    }
    BeeAction("删除本笔", Modifier.fillMaxWidth(), SoftOrange, Copper) {
        ui.confirm("将删除此笔流水并更新相关账户余额。无法撤销。") {
            ui.update(ui.book.copy(entries = ui.book.entries.filterNot { it.id == row.id }), "已删除流水")
        }
    }
}

@Composable
internal fun LocalFilter(ui: BeeLocalState) {
    val hidden = ui.hidden
    var find by remember { mutableStateOf(ui.filter) }
    var min by remember { mutableStateOf(if (hidden) "" else find.floor?.let(::beePlain).orEmpty()) }
    var max by remember { mutableStateOf(if (hidden) "" else find.ceiling?.let(::beePlain).orEmpty()) }
    val range = find.range
    LocalField("搜索分类、账户、标签或备注", find.query, limit = 150) { find = find.copy(query = it) }
    LocalStrip {
        LocalChip("全时段", range == null) { find = find.copy(range = null) }
        LocalChip("本月") { find = find.copy(range = ui.book.period(ui.today)) }
        LocalChip("自选", range != null) { find = find.copy(range = range ?: ui.book.period(ui.today)) }
    }
    if (range != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LocalDay("从", range.from, Modifier.weight(1f)) { find = find.copy(range = BeeDates(it, maxOf(it, range.to))) }
        LocalDay("到", range.to, Modifier.weight(1f)) { find = find.copy(range = BeeDates(minOf(it, range.from), it)) }
    }
    LocalStrip {
        listOf("" to "全部", "income" to "收入", "expense" to "支出", "transfer" to "转账").forEach { (kind, label) ->
            LocalChip(label, find.kind == kind) {
                find = find.copy(kind = kind, category = "", groupKind = "", uncategorized = false, includeChildren = false)
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LocalField("最低 · ${ui.book.currency}", min, Modifier.weight(1f), 16, KeyboardType.Decimal,
            enabled = !hidden) { min = it }
        LocalField("最高 · ${ui.book.currency}", max, Modifier.weight(1f), 16, KeyboardType.Decimal,
            enabled = !hidden) { max = it }
    }
    if (hidden) Small(BEE_HIDDEN_FILTER_HINT, Copper, lines = 3)
    if (ui.book.accounts.isNotEmpty()) {
        Small("账户")
        LocalStrip {
            LocalChip("不限", find.account.isBlank() && !find.unassigned) { find = find.copy(account = "", unassigned = false) }
            LocalChip("未指定", find.unassigned) { find = find.copy(account = "", unassigned = true) }
            ui.book.accounts.forEach { wallet ->
                LocalChip(wallet.name, wallet.name == find.account, color = wallet.color) {
                    find = find.copy(account = wallet.name, unassigned = false)
                }
            }
        }
    }
    if (find.kind != "transfer") {
        Small("分类")
        LocalStrip {
            LocalChip("不限", find.category.isBlank() && !find.uncategorized) {
                find = find.copy(category = "", groupKind = "", uncategorized = false)
            }
            ui.book.categories.filter { find.kind.isBlank() || it.kind == find.kind }.forEach { cat ->
                val name = if (find.kind.isBlank()) (if (cat.kind == "income") "收 · " else "支 · ") + cat.label else cat.label
                LocalChip(name, find.category == cat.name && find.groupKind.ifBlank { find.kind } == cat.kind,
                    color = cat.color) {
                    find = find.copy(category = cat.name, groupKind = cat.kind, includeChildren = true, uncategorized = false)
                }
            }
        }
        if (find.category.isNotBlank()) LocalToggle("包含子分类", find.includeChildren) { find = find.copy(includeChildren = it) }
    }
    if (ui.book.tags.isNotEmpty()) {
        Small("标签")
        LocalStrip {
            LocalChip("不限", find.tag.isBlank()) { find = find.copy(tag = "") }
            ui.book.tags.forEach { tag ->
                LocalChip(tag.name, find.tag == tag.name, color = tag.color) { find = find.copy(tag = tag.name) }
            }
        }
    }
    LocalToggle("仅显示租金", find.rent) { find = find.copy(rent = it) }
    LocalToggle("仅显示有附件的流水", find.onlyReceipts) { find = find.copy(onlyReceipts = it) }
    LocalToggle("仅计入统计", find.stats) { find = find.copy(stats = it) }
    LocalToggle("仅计入预算", find.budget) { find = find.copy(budget = it) }
    BeeAction("应用筛选", Modifier.fillMaxWidth()) {
        val floor = if (hidden) find.floor else beeUnits(min)
        val ceiling = if (hidden) find.ceiling else beeUnits(max)
        if (!hidden && (min.isNotBlank() && (floor == null || floor < 0) ||
                max.isNotBlank() && (ceiling == null || ceiling < 0) ||
                floor != null && ceiling != null && floor > ceiling)) ui.problem = "请核对金额范围。"
        else ui.flow(find.copy(query = find.query.trim(), floor = floor, ceiling = ceiling))
    }
    BeeAction("清除全部筛选", Modifier.fillMaxWidth(), Panel, Print) { ui.flow(BeeFind()) }
}

@Composable
internal fun LocalBatch(ui: BeeLocalState) {
    val ids = ui.selection
    val chosen = ui.book.entries.filter { it.id in ids }
    val kind = chosen.map { it.kind }.distinct().singleOrNull()
    var group by remember { mutableStateOf("") }
    Strong("已选 ${chosen.size} 笔", 17)
    if (kind == "expense" || kind == "income") {
        LocalGrid(ui.book.categories.filter { it.kind == kind }) { category, m ->
            LocalChip(category.label, group == category.name, m, category.color) { group = category.name }
        }
        BeeAction("统一修改分类", Modifier.fillMaxWidth(), enabled = group.isNotBlank()) {
            ui.confirm("将所选 ${chosen.size} 笔流水改为「$group」。") {
                ui.update(ui.book.copy(entries = ui.book.entries.map { if (it.id in ids) it.copy(category = group) else it }),
                    "已更新分类")
            }
        }
    } else Small("选择同一类型的收入或支出才可以批量修改分类。", lines = 3)
    BeeAction("批量删除", Modifier.fillMaxWidth(), SoftOrange, Copper, enabled = chosen.isNotEmpty()) {
        ui.confirm("将永久删除所选 ${chosen.size} 笔流水并更新余额，无法撤销。") {
            ui.update(ui.book.copy(entries = ui.book.entries.filterNot { it.id in ids }), "已删除 ${chosen.size} 笔流水")
        }
    }
}
