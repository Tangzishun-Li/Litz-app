package site.litzs.pulse.beecount

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import site.litzs.pulse.ui.*

@Composable
internal fun BeeTotals(summary: Summary, book: Ledger) {
    PanelBox(Modifier.testTag("bee-summary"), color = Navy, pad = 19) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Small("云端月报结余  ·  ${book.currency}", Cloud)
                Text(money(summary.balance, book.currency), fontSize = 29.sp, lineHeight = 36.sp,
                    color = Color.White, fontWeight = FontWeight.Bold)
                Small("计入统计 ${summary.count} 笔", Cloud)
            }
            Canvas(Modifier.size(59.dp)) {
                val edge = size.minDimension / 6.1f
                val palette = listOf(Apricot, Foam, Lilac, Foam, Apricot, Lilac, Apricot)
                val centers = listOf(0 to 0, -2 to 0, 2 to 0, 1 to -1, -1 to -1, 1 to 1, -1 to 1)
                centers.forEachIndexed { index, (x, y) ->
                    val mid = center + Offset(x * .865f * edge, y * 1.5f * edge)
                    val honey = Path()
                    repeat(6) { i ->
                        val angle = Math.PI / 3 * i + Math.PI / 6
                        val dx = mid.x + edge * .86f * cos(angle).toFloat()
                        val dy = mid.y + edge * .86f * sin(angle).toFloat()
                        if (i == 0) honey.moveTo(dx, dy) else honey.lineTo(dx, dy)
                    }
                    honey.close()
                    if (index == 0 || index == 4) drawPath(honey, palette[index])
                    else drawPath(honey, palette[index], style = Stroke(width = 1.2.dp.toPx()))
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BeeAmount("收入", money(summary.income, book.currency), Foam, Modifier.weight(1f))
            BeeAmount("支出", money(summary.expense, book.currency), Apricot, Modifier.weight(1f))
        }
        val sum = summary.income.abs() + summary.expense.abs()
        if (sum.signum() > 0) {
            Spacer(Modifier.height(13.dp))
            Box(Modifier.fillMaxWidth().height(7.dp).clip(CircleShape).background(Apricot)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(ratio(summary.income.abs(), sum)).background(Foam))
            }
        }
    }
}

private fun ratio(value: BigDecimal, total: BigDecimal) =
    if (total.signum() <= 0) 0f else (value.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)

@Composable
internal fun BeeTrends(summary: Summary, book: Ledger) {
    val values = summary.series
    val peak = values.maxOf { maxOf(it.expense, it.income) }
    val currency = book.currency
    PanelBox {
        Strong("月报收支走势", 17)
        Small("有流水的日期 · 每组左侧为收入，右侧为支出", lines = 3)
        Spacer(Modifier.height(16.dp))
        Canvas(Modifier.fillMaxWidth().height(92.dp)) {
            val step = size.width / values.size
            val col = minOf(step * .31f, 13.dp.toPx())
            for (index in 0..3) {
                val y = size.height * index / 3
                drawLine(Line, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            }
            values.forEachIndexed { i, point ->
                val mid = step * (i + .5f)
                val base = size.height
                val left = mid - col * .64f
                val right = mid + col * .64f
                if (point.income.signum() > 0) drawLine(Tide, Offset(left, base),
                    Offset(left, base * (1f - ratio(point.income, peak))), col)
                if (point.expense.signum() > 0) drawLine(Copper, Offset(right, base),
                    Offset(right, base * (1f - ratio(point.expense, peak))), col)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 9.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Small(values.first().label.takeLast(5))
            if (values.size > 1) Small(values.last().label.takeLast(5))
        }
        val largest = values.maxBy { it.expense }
        if (largest.expense.signum() > 0) {
            Small("支出最高日　${largest.label}　${money(largest.expense, currency)}", Copper, lines = 4)
        }
        var expanded by remember(summary) { mutableStateOf(false) }
        BeeAction(if (expanded) "收起日期" else "按日看金额", Modifier.padding(top = 9.dp).fillMaxWidth(),
            SoftBlue, Lime) { expanded = !expanded }
        if (expanded) values.forEach {
            Row(Modifier.padding(top = 9.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Small(it.label.takeLast(5), Print)
                Small("收 " + money(it.income, currency), Tide, Modifier.weight(1f), lines = 4)
                Small("支 " + money(it.expense, currency), Copper, Modifier.weight(1f), lines = 4)
            }
        }
    }
}

@Composable
private fun Meter(ratio: Float, color: Color) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Paper)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(ratio).clip(CircleShape).background(color))
    }
}

@Composable
internal fun BeeRanks(summary: Summary, book: Ledger, books: Books, model: BeeState) {
    PanelBox {
        Strong("支出分类", 17)
        Small("月报占比 · 最多列出前十项。点箭头按当地日期查分类流水。", lines = 4)
        summary.ranks.forEachIndexed { index, rank ->
            val weight = ratio(rank.amount, summary.expense)
            val color = listOf(Tide, Lime, Copper, Plum)[index % 4]
            val category = books.categories.singleOrNull { it.kind == "expense" && it.name == rank.name }
            val drillDown = if (category == null) Modifier else Modifier.clickable(
                enabled = !model.busy, onClickLabel = "查看分类流水",
            ) {
                model.search(Filter(kind = EntryType.EXPENSE, categoryId = category.id))
            }
            Row(Modifier.fillMaxWidth().then(drillDown).heightIn(min = 48.dp).padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Strong(rank.name, 14, Print, Modifier.weight(1f), 3)
                Small("${money(rank.amount, book.currency)} · ${(weight * 100).toInt()}%", color, lines = 3)
                if (category != null) Glyph(Mark.NEXT, Quiet, 16.dp)
            }
            Meter(weight, color)
        }
    }
}

@Composable
internal fun BeeQuery(model: BeeState) {
    val f = model.filter
    val set = model.books ?: return
    val labels = listOfNotNull(
        f.text.ifBlank { null },
        f.kind.takeIf { it != EntryType.ALL }?.title,
        set.categories.find { it.id == f.categoryId }?.label,
        set.accounts.find { it.id == f.accountId }?.name,
        set.tags.find { it.id == f.tagId }?.name,
        f.min?.let { "金额 ≥ " + it.toPlainString() },
        f.max?.let { "金额 ≤ " + it.toPlainString() },
    )
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            BeeAction(if (f.rent) "仅看租金" else "租金", Modifier.weight(1f).testTag("bee-rent"),
                if (f.rent) Tide else SoftSea, if (f.rent) Color.White else Tide, !model.busy, Mark.FOLDER) {
                model.search(f.copy(rent = !f.rent, kind = if (f.kind == EntryType.TRANSFER) EntryType.ALL else f.kind))
            }
            BeeAction("检索与筛选", Modifier.weight(1.2f).testTag("bee-filter"), Panel, Lime, !model.busy,
                Mark.SEARCH) { model.sheet = BeeSheet.FILTER }
        }
        if (labels.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Small(labels.joinToString(" · "), Print, Modifier.weight(1f), 4)
                BeeAction("重置", color = Paper, ink = Lime, enabled = !model.busy) {
                    model.search(Filter())
                }
            }
        }
        if (f.rent) Small("收支的分类、标签或备注含「${rentTerms.joinToString("、")}」之一即列出。关键词可能误判，不计转账。",
            Quiet, lines = 6)
    }
}

@Composable
internal fun BeeCoverage(page: Page, shown: List<Entry>, rent: Boolean, book: Ledger) {
    if (!rent) {
        Small("已加载 ${page.entries.size} / ${page.total} 笔 · 含不计入统计的流水")
        return
    }
    val ledgerAmounts = shown.mapNotNull { row ->
        (row.native ?: row.amount.takeIf { row.currency == book.currency })?.let { row.kind to it }
    }
    val income = ledgerAmounts.filter { it.first == EntryType.INCOME }.sumOf { it.second }
    val expense = ledgerAmounts.filter { it.first == EntryType.EXPENSE }.sumOf { it.second }
    PanelBox(color = SoftSea, pad = 15) {
        Strong("${if (page.cursor == null) "租金流水小计" else "租金流水 · 部分结果"} · ${shown.size} 笔", 16, Tide, lines = 2)
        Small("已检查 ${page.entries.size} / ${page.total} 笔 · 仅合计已加载的匹配流水", Tide, lines = 4)
        if (ledgerAmounts.size == shown.size) {
            Spacer(Modifier.height(11.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BeeAmount("收入", money(income, book.currency), Tide, Modifier.weight(1f))
                BeeAmount("支出", money(expense, book.currency), Print, Modifier.weight(1f))
            }
            if (shown.any { it.noStats }) Small("含标记为不计入统计的流水", Tide)
        } else Small("有外币流水缺少折算金额，暂不合计。", Tide, lines = 4)
    }
}

@Composable
internal fun BeeTransaction(row: Entry, books: Books, rent: Boolean, onClick: () -> Unit) {
    val tint = when (row.kind) {
        EntryType.INCOME -> Tide
        EntryType.EXPENSE -> Copper
        else -> Lime
    }
    val time = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT).format(row.time.atZone(books.zone))
    PanelBox(pad = 15, click = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Column(Modifier.weight(1f)) {
                Strong(row.category.ifBlank { row.kind.title }, 16, lines = 3)
                Small(when {
                    row.note.isNotBlank() -> row.note
                    row.account.isNotBlank() -> row.account
                    else -> row.kind.title
                }, lines = 3)
            }
            Column(Modifier.weight(.9f), horizontalAlignment = Alignment.End) {
                Strong(money(row.amount, row.currency), 16, tint, lines = 3)
                Small(row.kind.title, tint)
            }
        }
        Spacer(Modifier.height(7.dp))
        Small(listOf(time, row.account, row.tags).filter(String::isNotBlank).joinToString(" · "), lines = 3)
        if (rent) Small("命中 " + row.rentReason().orEmpty(), Tide, lines = 3)
    }
}

internal fun LazyListScope.beeResources(model: BeeState, book: Ledger, books: Books) {
    val accounts = model.balances
    val budgets = model.budgets
    item { Section("账户余额") }
    item { Small("仅含本账本流水和账户期初值，按币种显示。这里显示当前余额，与所选月份无关。", lines = 5) }
    if (accounts != null) {
        if (accounts.isEmpty()) item { Notice("这个账本暂无账户。") }
        items(accounts) { account ->
            PanelBox(pad = 15, click = {
                if (!model.busy) model.search(Filter(accountId = account.id))
            }) {
                Strong(account.name + if (account.hidden) " · 已隐藏" else "", 16, lines = 3)
                Strong(money(account.amount, account.currency), 22, if (account.amount.signum() < 0) Copper else Tide,
                    lines = 3)
                Small("收入 ${money(account.income, account.currency)} · 支出 ${money(account.expense, account.currency)}",
                    lines = 4)
                Small("查看所选账期流水", Lime)
            }
        }
    }
    item { Section("预算进度") }
    item { Small("按云端当前预算周期计算，切换历史月份不会改变此处的用量。", lines = 4) }
    if (budgets != null) {
        if (budgets.isEmpty()) item { Notice("当前没有预算。可在原版设置。") }
        items(budgets) { value ->
            val exceeded = value.spent > value.amount
            val tint = if (!value.enabled) Quiet else if (exceeded) Copper else Tide
            val period = when (value.period) {
                "monthly" -> "每月"
                "yearly" -> "每年"
                "weekly" -> "每周"
                else -> value.period
            }
            PanelBox(pad = 15) {
                Strong(value.name, 16, lines = 3)
                Small("$period · " + if (value.enabled) "已启用" else "已停用", tint)
                Spacer(Modifier.height(8.dp))
                Meter(ratio(value.spent, value.amount), tint)
                Spacer(Modifier.height(8.dp))
                Small("已用 ${money(value.spent, book.currency)} / ${money(value.amount, book.currency)}",
                    Print, lines = 3)
                Small((if (exceeded) "超出 " else "剩余 ") + money((value.amount - value.spent).abs(), book.currency),
                    tint, lines = 3)
            }
        }
    }
    item { Section("分类 · ${books.categories.size}") }
    if (books.categories.isEmpty()) item { Notice("这个账本暂无收入或支出分类。") }
    items(books.categories) { category ->
        PanelBox(pad = 13, click = {
            if (!model.busy) model.search(Filter(categoryId = category.id))
        }) {
            Strong(category.label, 15, lines = 3)
            Small((if (category.kind == "income") "收入" else "支出") + " · 查看所选账期流水", Lime)
        }
    }
    item { Section("标签 · ${books.tags.size}") }
    items(books.tags) { tag ->
        PanelBox(pad = 13, click = {
            if (!model.busy) model.search(Filter(tagId = tag.id))
        }) { Strong(tag.name, 15, lines = 3) }
    }
}
