package site.litzs.pulse.beecount

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

internal class BeeForecast(book: BeeBookData, val range: BeeDates, today: LocalDate) {
    val dates = (5L downTo 0L).map { n ->
        BeeDates(range.from.minusMonths(n), range.from.minusMonths(n).plusMonths(1).minusDays(1))
    }
    val spending = LongArray(6)
    val counts = IntArray(6)
    val upcoming = mutableListOf<BeePeriodical>()
    var missed = false
        private set

    init {
        for (row in book.entries) {
            if (!row.budgeted || row.day !in dates.first().from..range.to) continue
            val i = ChronoUnit.MONTHS.between(dates.first().from, row.day).toInt()
            if (i in 0..5) {
                spending[i] += row.baseAmount
                counts[i]++
            }
        }
        if (today in range) {
            for (rule in book.schedules) {
                if (!rule.active || !rule.template.budgeted) continue
                if (rule.next < today) { missed = true; continue }
                var next = rule
                while (next.next in range && (rule.until == null || rule.until >= next.next)) {
                    upcoming.add(next)
                    next = next.copy(next = next.following())
                }
            }
            upcoming.sortBy { it.next }
        }
    }
}

@Composable
internal fun BeeBudgetForecast(ui: BeeLocalState, range: BeeDates, used: Long) {
    val book = ui.book
    val data = remember(book, range, ui.today) { BeeForecast(book, range, ui.today) }
    var selected by remember(range) { mutableIntStateOf(5) }
    var expanded by remember(range) { mutableStateOf(false) }
    PanelBox {
        Strong("近六期预算支出", 17)
        val peak = data.spending.max().coerceAtLeast(1L)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.Bottom) {
            data.dates.forEachIndexed { i, period ->
                val tint = if (selected == i) Tide else Tide.copy(alpha = .35f)
                Column(Modifier.weight(1f).clickable { selected = i }, horizontalAlignment = Alignment.CenterHorizontally) {
                    val height = (80.0 * data.spending[i] / peak).toFloat().coerceAtLeast(3f)
                    Box(Modifier.fillMaxWidth(.68f).height(height.dp).background(tint, RoundedCornerShape(6.dp)))
                    Spacer(Modifier.height(4.dp))
                    Small("${period.from.monthValue}月", if (selected == i) Tide else Quiet)
                }
            }
        }
        val period = data.dates[selected]
        LocalPair("${period.from} 起 · ${data.counts[selected]} 笔", ui.mask(data.spending[selected]), Tide) {
            ui.flow(BeeFind(range = period, kind = "expense", budget = true))
        }
        val prior = data.spending[4]
        val change = used - prior
        LocalPair(if (change > 0) "较上期多" else "较上期少", ui.mask(abs(change)), if (change > 0) Copper else Tide)
        if (ui.today in range) {
            if (data.missed) {
                Small("有待补记的周期支出，处理后可查看预计可用金额。", Copper, lines = 3)
                LocalChip("周期记账") { ui.select(BeeArea.REPEAT) }
            } else if (data.upcoming.isNotEmpty()) {
                val reserved = data.upcoming.sumOf { it.template.baseAmount }
                LocalPair("待记周期支出 · ${data.upcoming.size} 笔", ui.mask(reserved), Copper) { expanded = !expanded }
                if (book.budget > 0L) {
                    val after = book.budget - used - reserved
                    val days = ChronoUnit.DAYS.between(ui.today, range.to) + 1
                    if (after < 0L) LocalPair("预留后将超支", ui.mask(-after), Copper)
                    else LocalPair("预留后日均可用", ui.dailyAverage(after, days), Tide)
                }
                if (expanded) {
                    data.upcoming.take(12).forEach { item ->
                        LocalPair("${item.next.monthValue}/${item.next.dayOfMonth} · ${item.template.title}",
                            ui.mask(item.template.baseAmount))
                    }
                    LocalChip("查看全部计划") { ui.select(BeeArea.REPEAT) }
                }
                Small("按计划折算金额预估。预留不计入已用预算，不发起付款。", lines = 4)
            }
        }
    }
}
