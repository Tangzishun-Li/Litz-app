package site.litzs.pulse.beecount

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal class BeeActivitySummary(book: BeeBookData, val today: LocalDate) {
    val counts = IntArray(30)
    val spending = LongArray(30)
    val frequent: List<String>
    val streak: Int
    val totalDays: Int
    val incomeToday: Long
    val recorded get() = counts.takeLast(28).count { it > 0 }
    val recent get() = spending.takeLast(7).sum()
    val prior get() = spending.dropLast(7).takeLast(7).sum()

    init {
        val days = hashSetOf<LocalDate>()
        val groups = mutableMapOf<String, Int>()
        var income = 0L
        for (row in book.entries) {
            val day = row.day
            if (day > today) continue
            days.add(day)
            val ago = ChronoUnit.DAYS.between(day, today).toInt()
            if (ago in 0..29) {
                counts[29 - ago]++
                if (row.counted && row.expense) spending[29 - ago] += row.baseAmount
                if (row.counted && !row.expense && ago == 0) income += row.baseAmount
            }
            if (ago < 90 && row.expense && row.counted && row.category.isNotBlank())
                groups[row.category] = groups.getOrDefault(row.category, 0) + 1
        }
        val valid = book.categories.filter { it.kind == "expense" }.mapTo(hashSetOf()) { it.name }
        frequent = groups.entries.filter { it.key in valid }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(5).map { it.key }
        var cursor = if (today in days) today else today.minusDays(1)
        var n = 0
        while (cursor in days) { n++; cursor = cursor.minusDays(1) }
        totalDays = days.size
        streak = n
        incomeToday = income
    }

    val rhythm get() = when {
        spending.all { it == 0L } -> "近 30 天暂无消费"
        recent > prior -> "近 7 天比前一周多"
        recent < prior -> "近 7 天比前一周少"
        else -> "近 7 天与前一周持平"
    }
}

@Composable
internal fun HabitDays(ui: BeeLocalState, summary: BeeActivitySummary) {
    PanelBox(click = { ui.select(BeeArea.DAYS) }) {
        Section("连续记账 ${summary.streak} 天", "日历") { ui.select(BeeArea.DAYS) }
        Small("近 28 天记录 ${summary.recorded} 天  ·  累计 ${summary.totalDays} 天", lines = 2)
        Spacer(Modifier.height(12.dp))
        Canvas(Modifier.fillMaxWidth().height(49.dp)) {
            val w = size.width / 14
            val h = size.height / 2
            summary.counts.takeLast(28).forEachIndexed { i, count ->
                val shade = when { count == 0 -> Line; count < 3 -> Tide.copy(alpha = .46f); else -> Tide }
                drawRoundRect(shade, Offset(i % 14 * w + 2.dp.toPx(), i / 14 * h),
                    Size((w - 4.dp.toPx()).coerceAtLeast(1f), h - 4.dp.toPx()), CornerRadius(4.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Small(ui.today.minusDays(27).toString())
            Small(if (summary.counts.last() > 0) "今天已记录" else "今天还没记账")
        }
    }
}

@Composable
internal fun SpendingPace(ui: BeeLocalState, summary: BeeActivitySummary) {
    PanelBox(click = { ui.flow(BeeFind(BeeDates(ui.today.minusDays(29), ui.today), kind = "expense", stats = true)) }) {
        Strong("近 30 天消费", 17)
        if (ui.hidden) Small("已隐藏金额") else {
            val max = summary.spending.max().coerceAtLeast(1)
            val tint = if (summary.recent > summary.prior) Copper else Tide
            LocalPair(summary.rhythm, ui.mask(kotlin.math.abs(summary.recent - summary.prior)), tint)
            Canvas(Modifier.fillMaxWidth().height(62.dp)) {
                val slot = size.width / 30f
                summary.spending.forEachIndexed { i, amount ->
                    val h = (size.height * (amount.toDouble() / max)).toFloat().coerceAtLeast(2.dp.toPx())
                    val color = when { amount == 0L -> Line; i >= 23 -> tint; else -> tint.copy(alpha = .38f) }
                    drawRoundRect(color, Offset(slot * i + slot * .12f, size.height - h),
                        Size(slot * .76f, h), CornerRadius(2.dp.toPx()))
                }
            }
            LocalPair("近 7 天合计", ui.mask(summary.recent))
        }
    }
}

@Composable
internal fun FastCategories(ui: BeeLocalState, summary: BeeActivitySummary) {
    val groups = summary.frequent.ifEmpty { ui.book.categories.filter { it.kind == "expense" && it.parent.isBlank() }.take(5).map { it.name } }
    PanelBox {
        Section("常用支出", "分类") { ui.select(BeeArea.GROUPS) }
        if (groups.isEmpty()) Small("添加支出分类后可在这里快捷记账。")
        else LocalStrip {
            groups.forEach { category ->
                val info = ui.book.categories.firstOrNull { it.kind == "expense" && it.name == category }
                LocalChip(category, color = info?.color ?: 3, icon = info?.icon) { ui.open(BeePane.Edit(category = category)) }
            }
        }
    }
}

@Composable
internal fun BeeSummaryRing(ui: BeeLocalState, f: BeeFigures, range: BeeDates) {
    val cap = ui.book.budget
    val color = if (!ui.hidden && f.spent > cap && cap > 0L) Apricot else Foam
    PanelBox(color = Navy, click = { ui.select(BeeArea.BUDGET) }) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Box(Modifier.size(94.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Canvas(Modifier.fillMaxSize().padding(5.dp)) {
                    val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 7.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    drawCircle(Color.White.copy(alpha = .18f), style = stroke)
                    if (!ui.hidden && cap > 0) drawArc(color, -90f,
                        360f * (f.spent.toDouble() / cap).coerceIn(0.0, 1.0).toFloat(), false, style = stroke)
                }
                Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                    Small(if (cap > 0L) "预算已用" else "预算", Cloud)
                    Strong(when {
                        ui.hidden -> "••••"
                        cap == 0L -> "未设置"
                        f.spent.toDouble() / cap >= 10 -> ">999%"
                        else -> "${(f.spent.toDouble() * 100 / cap).toInt()}%"
                    }, 17, color)
                }
            }
            Column(Modifier.weight(1f)) {
                Small("本期结余", Cloud)
                Strong(ui.mask(f.income - f.expense), 23, Color.White, lines = 2)
                Small("收入  ${ui.mask(f.income)}", Foam, lines = 2)
                Small("支出  ${ui.mask(f.expense)}", Apricot, lines = 2)
            }
        }
        Spacer(Modifier.height(10.dp))
        Small("${range.from} 至 ${range.to}  ·  " + if (ui.hidden) "预算 ••••" else if (cap > 0L)
            (if (f.spent > cap) "超支 " else "可用 ") + ui.mask(kotlin.math.abs(cap - f.spent)) else "设置预算", color, lines = 3)
    }
}
