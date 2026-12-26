package site.litzs.pulse.beecount

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

internal data class BeeReportPoint(
    val range: BeeDates, val label: String, val figures: BeeFigures, val count: Int,
) {
    val fullLabel get() = if (range.length == 1L) range.from.toString() else "${range.from} 至 ${range.to}"
}

// Keep empty days and months in the series. The first/last buckets of custom
// intervals are clipped so their drill-down never includes a neighbouring day.
internal fun beeReportPoints(rows: List<BeeRow>, range: BeeDates, startDay: Int): List<BeeReportPoint> {
    val unit = when {
        range.length <= 45L -> 0
        range.length <= 732L -> 1
        else -> 2
    }
    fun start(d: LocalDate): LocalDate = when (unit) {
        0 -> d
        1 -> MonthWindow.current(d, startDay).atDay(startDay)
        else -> LocalDate.of(MonthWindow.current(d, startDay).year, 1, startDay)
    }
    val groups = rows.groupBy { start(it.day) }
    val result = ArrayList<BeeReportPoint>()
    var cursor = start(range.from)
    while (cursor <= range.to) {
        val next = when (unit) {
            0 -> cursor.plusDays(1)
            1 -> cursor.plusMonths(1)
            else -> cursor.plusYears(1)
        }
        val dates = BeeDates(maxOf(cursor, range.from), minOf(next.minusDays(1), range.to))
        val label = when (unit) {
            0 -> "${cursor.dayOfMonth}日"
            1 -> "${cursor.monthValue}月"
            else -> cursor.year.toString()
        }
        val entries = groups[cursor].orEmpty()
        result.add(BeeReportPoint(dates, label, entries.beeFigures(), entries.size))
        cursor = next
    }
    return result
}

@Composable
internal fun ReportTrend(ui: BeeLocalState, points: List<BeeReportPoint>, range: BeeDates) {
    if (ui.hidden || points.isEmpty()) return
    var net by remember { mutableStateOf(false) }
    var expanded by remember(range) { mutableStateOf(false) }
    var index by remember(range) { mutableIntStateOf(points.indexOfLast { it.count > 0 }.coerceAtLeast(0)) }
    val at = index.coerceIn(points.indices)
    val selected = points[at]
    val state = rememberLazyListState()
    val maximum = points.maxOf { p ->
        val f = p.figures
        if (net) abs(f.income - f.expense) else maxOf(f.income, f.expense)
    }.coerceAtLeast(1L)
    val compact = points.size > 6 && !expanded
    LaunchedEffect(range, compact) {
        if (!compact) state.scrollToItem((at - 4).coerceAtLeast(0))
    }
    PanelBox(pad = 15) {
        Section(if (net) "结余趋势" else "收支趋势", if (net) "对比收支" else "看结余") { net = !net }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Dot(Tide, 8)
            Small(if (net) "结余" else "收入")
            Dot(Copper, 8)
            Small(if (net) "超支" else "支出")
            Spacer(Modifier.weight(1f))
            if (points.size > 6) {
                LocalChip(if (compact) "展开明细" else "全期趋势", color = 2) { expanded = !expanded }
            } else Small("点选查看")
        }
        Spacer(Modifier.height(9.dp))
        if (compact) OverviewBars(points, at, net, maximum) { index = it }
        else LazyRow(Modifier.fillMaxWidth(), state = state, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(points) { i, point ->
                val f = point.figures
                val delta = f.income - f.expense
                val description = "${point.fullLabel} 收入 ${ui.mask(f.income)} 支出 ${ui.mask(f.expense)}"
                Column(Modifier.width(42.dp).clip(RoundedCornerShape(11.dp))
                    .background(if (i == at) SoftBlue else Paper)
                    .semantics(mergeDescendants = true) { contentDescription = description }
                    .clickable { index = i }.padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (net) {
                        Box(Modifier.height(54.dp), contentAlignment = Alignment.BottomCenter) {
                            TrendBar(maxOf(0L, delta), maximum, Tide, 54)
                        }
                        Spacer(Modifier.fillMaxWidth().height(1.dp).background(Quiet))
                        Box(Modifier.height(54.dp), contentAlignment = Alignment.TopCenter) {
                            TrendBar(maxOf(0L, -delta), maximum, Copper, 54)
                        }
                    } else {
                        Row(Modifier.height(109.dp), verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            TrendBar(f.income, maximum, Tide, 108)
                            TrendBar(f.expense, maximum, Copper, 108)
                        }
                    }
                    Small(point.label, if (i == at) Navy else Quiet)
                }
            }
        }
        LocalPair(selected.fullLabel, "${selected.count} 笔") { ui.flow(BeeFind(selected.range, stats = true)) }
        if (net) LocalPair("结余", ui.mask(selected.figures.income - selected.figures.expense))
        else {
            LocalPair("收入", ui.mask(selected.figures.income), Tide) {
                ui.flow(BeeFind(selected.range, kind = "income", stats = true))
            }
            LocalPair("支出", ui.mask(selected.figures.expense), Copper) {
                ui.flow(BeeFind(selected.range, kind = "expense", stats = true))
            }
        }
    }
}

@Composable
private fun OverviewBars(
    points: List<BeeReportPoint>, index: Int, net: Boolean, maximum: Long, choose: (Int) -> Unit,
) {
    Canvas(Modifier.fillMaxWidth().height(104.dp)
        .semantics { contentDescription = "全期趋势，共 ${points.size} 个区间，可展开明细逐项查看" }
        .pointerInput(points.size) {
            detectTapGestures { tap ->
                val i = (tap.x * points.size / size.width.coerceAtLeast(1)).toInt()
                choose(i.coerceIn(points.indices))
            }
        }) {
        val step = size.width / points.size
        val barWidth = if (net) step * .6f else step * .35f
        val axis = if (net) size.height / 2f else size.height
        drawRect(SoftBlue, Offset(step * index, 0f), Size(step, size.height))
        drawLine(Line, Offset(0f, axis), Offset(size.width, axis), 1.dp.toPx())
        fun bar(left: Float, amount: Long, color: Color) {
            if (amount == 0L) return
            val height = (axis * (abs(amount).toDouble() / maximum)).toFloat().coerceAtLeast(1.5.dp.toPx())
            drawRect(color, Offset(left, if (amount > 0) axis - height else axis), Size(barWidth, height))
        }
        points.forEachIndexed { i, point ->
            val f = point.figures
            val center = (i + .5f) * step
            if (net) {
                val delta = f.income - f.expense
                bar(center - barWidth / 2f, delta, if (delta >= 0) Tide else Copper)
            } else {
                bar(center - step * .4f, f.income, Tide)
                bar(center + step * .05f, f.expense, Copper)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf(0, points.lastIndex / 4, points.lastIndex / 2, points.lastIndex * 3 / 4, points.lastIndex)
            .forEach { i -> Small(points[i].label, if (i == index) Navy else Quiet) }
    }
}

@Composable
private fun TrendBar(price: Long, top: Long, color: Color, height: Int) {
    val bar = if (price == 0L) 0f else (height * (price.toDouble() / top)).toFloat().coerceAtLeast(2f)
    Spacer(Modifier.width(10.dp).height(bar.dp).background(color, RoundedCornerShape(4.dp)))
}

private data class Ranking(val title: String, val amount: Long, val count: Int, val find: BeeFind)
private val rankColors = listOf(Tide, Copper, Lime, Plum, Color(0xffad771d), Color(0xff22819c), Quiet)

private fun rankRows(book: BeeBookData, rows: List<BeeRow>, range: BeeDates, group: Int, kind: String): List<Ranking> {
    val parents = book.categories.filter { it.kind == kind }.associate { it.name to it.parent.ifBlank { it.name } }
    val sums = linkedMapOf<String, Long>()
    val counts = hashMapOf<String, Int>()
    rows.forEach { row ->
        val keys = when (group) {
            0 -> listOf(parents[row.category] ?: row.category)
            1 -> listOf(row.category)
            2 -> listOf(row.account)
            else -> row.tags.ifEmpty { listOf("") }
        }
        keys.forEach { name ->
            sums[name] = (sums[name] ?: 0L) + row.baseAmount
            counts[name] = (counts[name] ?: 0) + 1
        }
    }
    return sums.map { (key, amount) ->
        val title = key.ifEmpty { when (group) { 2 -> "未指定账户"; 3 -> "无标签"; else -> "未分类" } }
        Ranking(title, amount, counts.getValue(key), BeeFind(range, stats = true, kind = kind,
            category = if (group <= 1) key else "", includeChildren = group == 0 && key.isNotEmpty(),
            account = if (group == 2) key else "", tag = if (group == 3) key else "",
            uncategorized = group <= 1 && key.isEmpty(), unassigned = group == 2 && key.isEmpty(),
            advanced = BeeAdvanced(untagged = group == 3 && key.isEmpty())))
    }.sortedByDescending { it.amount }
}

@Composable
internal fun ReportRank(ui: BeeLocalState, rows: List<BeeRow>, range: BeeDates) {
    var group by remember { mutableIntStateOf(0) }
    var income by remember { mutableStateOf(false) }
    var limit by remember(group, income, range) { mutableIntStateOf(10) }
    val kind = if (income) "income" else "expense"
    val filtered = remember(rows, kind) { rows.filter { it.kind == kind } }
    val total = remember(filtered) { filtered.sumOf { it.baseAmount } }
    val ranked = remember(ui.book, filtered, range, group, kind) { rankRows(ui.book, filtered, range, group, kind) }
    PanelBox {
        Section(if (income) "收入排行" else "支出排行", if (income) "切至支出" else "切至收入") { income = !income }
        Options(listOf("主分类", "细分", "账户", "标签"), group) { group = it }
        if (group == 3) Small("一笔流水可有多个标签，各项占比之和可能超过 100%。", lines = 3)
        if (ranked.isEmpty()) Small("当前没有可汇总的流水。")
        if (!ui.hidden && group <= 1 && total > 0L) {
            CategoryRing(ranked, total, ui)
            Small("点圆环或下方条目查看流水。主分类包含直接记入和所有子分类。", lines = 3)
        }
        ranked.take(limit).forEachIndexed { i, item ->
            val percent = if (ui.hidden) "" else beePercent(item.amount, total)
            val color = rankColors[i.coerceAtMost(rankColors.lastIndex)]
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { ui.flow(item.find) }
                .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Dot(color, 9)
                Column(Modifier.weight(1f)) {
                    Strong(item.title, 15, lines = 2)
                    Small("${item.count} 笔  $percent")
                }
                Strong(ui.mask(item.amount), 15, if (income) Tide else Copper, lines = 2)
                Glyph(Mark.NEXT, Quiet, 14.dp)
            }
            if (!ui.hidden && total > 0) Box(Modifier.fillMaxWidth().height(4.dp).background(Line, Corners)) {
                Spacer(Modifier.fillMaxHeight().fillMaxWidth((item.amount.toDouble() / total).toFloat()).background(color, Corners))
            }
        }
        if (ranked.size > limit) LocalChip("更多 · 剩余 ${ranked.size - limit} 项") { limit += 20 }
        else if (limit > 10) LocalChip("收起") { limit = 10 }
    }
}

@Composable
private fun CategoryRing(items: List<Ranking>, total: Long, ui: BeeLocalState) {
    val segments = items.take(6)
    val portions = segments.map { (it.amount.toDouble() / total * 360.0).toFloat() }
    val other = items.drop(6)
    val angles = if (other.isEmpty()) portions else portions + (360f - portions.sum()).coerceAtLeast(0f)
    fun open(i: Int) {
        if (i in segments.indices) ui.flow(segments[i].find)
        else if (other.isNotEmpty()) {
            val sample = other.first().find
            val names = other.map { it.find.category }.toSet()
            ui.flow(BeeFind(sample.range, kind = sample.kind, stats = true,
                advanced = BeeAdvanced(categories = names.mapTo(hashSetOf()) { sample.kind to it },
                    children = other.any { it.find.includeChildren })))
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(128.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize().pointerInput(items) {
                detectTapGestures { hit ->
                    val x = hit.x - size.width / 2f
                    val y = hit.y - size.height / 2f
                    val diameter = minOf(size.width, size.height)
                    val distance = hypot(x.toDouble(), y.toDouble())
                    if (distance in diameter * 0.22..diameter * 0.5) {
                        val degrees = (Math.toDegrees(atan2(y.toDouble(), x.toDouble())) + 450) % 360
                        var sum = 0f
                        val i = angles.indexOfFirst { sum += it; sum > degrees }
                        open(if (i < 0) angles.lastIndex else i)
                    }
                }
            }) {
                val stroke = size.minDimension * .18f
                val inset = stroke / 2f
                var start = -90f
                angles.forEachIndexed { i, angle ->
                    drawArc(rankColors[i], start, angle, false,
                        topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                        size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke), style = Stroke(stroke))
                    start += angle
                }
            }
            Strong("${items.size} 类", 15)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            segments.take(4).forEachIndexed { i, row ->
                Row(Modifier.clickable { open(i) }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Dot(rankColors[i], 7)
                    Small(row.title, Print, Modifier.weight(1f), lines = 2)
                    Small(beePercent(row.amount, total))
                }
            }
            if (other.isNotEmpty()) Small("灰色 · 其他 ${other.size} 类", lines = 2)
        }
    }
}
