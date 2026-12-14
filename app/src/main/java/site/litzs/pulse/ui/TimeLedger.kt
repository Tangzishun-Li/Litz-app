package site.litzs.pulse.ui

import android.app.DatePickerDialog
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import site.litzs.pulse.data.*

private fun lengthText(millis: Long): String {
    val secs = millis / 1000
    return when {
        secs >= 3600 -> (secs / 3600).toString() + " 小时 " + (secs / 60 % 60) + " 分"
        secs >= 60 -> (secs / 60).toString() + " 分钟"
        secs > 0 -> secs.toString() + " 秒"
        millis > 0 -> "不足 1 秒"
        else -> "0 分钟"
    }
}

private fun DateWindow.title(): String {
    fun day(d: LocalDate) = d.format(DateTimeFormatter.ofPattern("M 月 d 日"))
    return when {
        first == last -> first.year.toString() + " 年 " + day(first)
        first.year != last.year -> first.toString() + " – " + last.toString()
        else -> day(first) + " – " + day(last)
    }
}

@Composable
private fun PeriodRow(range: DateWindow, span: TimeSpan, today: LocalDate, set: (DateWindow) -> Unit) {
    val c = LocalContext.current
    val zone = ZoneId.systemDefault()
    fun select(day: LocalDate, min: LocalDate, max: LocalDate, action: (LocalDate) -> Unit) {
        val dialog = DatePickerDialog(c, { _, y, m, d -> action(LocalDate.of(y, m+1, d)) },
            day.year, day.monthValue-1, day.dayOfMonth)
        dialog.datePicker.minDate = min.atStartOfDay(zone).toInstant().toEpochMilli()
        dialog.datePicker.maxDate = max.atStartOfDay(zone).toInstant().toEpochMilli()
        dialog.show()
    }
    fun move(delta: Int) {
        if (span == TimeSpan.CUSTOM) {
            val offset = minOf((range.count * delta).toLong(), today.toEpochDay() - range.last.toEpochDay())
            set(range.shift(offset))
        } else set(DateWindow.calendar(span, if (delta < 0) range.first.minusDays(1) else range.last.plusDays(1)))
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ move(-1) }, enabled = range.first.year > 1901) {
            Glyph(Mark.BACK, Tide, 20.dp, "上一周期")
        }
        Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable(enabled = span != TimeSpan.CUSTOM) {
            select(minOf(today, range.last), LocalDate.of(1901,1,1), today) {
                set(DateWindow.calendar(span, it))
            }
        }.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (span != TimeSpan.DAY && range.first.year == range.last.year) Small(range.first.year.toString() + " 年")
            Strong(range.title(), 16, lines = 2)
        }
        IconButton({ move(1) }, enabled = range.last < today) {
            Glyph(Mark.NEXT, if (range.last < today) Tide else Line, 20.dp, "下一周期")
        }
    }
    if (span == TimeSpan.CUSTOM) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                select(range.first, LocalDate.of(1901,1,1), today) { d ->
                    set(DateWindow(d, range.last.coerceIn(d, minOf(today, d.plusDays(365)))))
                }
            }, Modifier.weight(1f)) { Text("起始日期") }
            OutlinedButton({
                select(range.last, range.first, minOf(today, range.first.plusDays(365))) { d ->
                    set(DateWindow(range.first, d))
                }
            }, Modifier.weight(1f)) { Text("结束日期") }
        }
        Small("可选连续 1 至 366 天。更改起始日期时，结束日期会随范围调整。", lines = 2)
    }
}

@Composable
private fun Totals(report: TimeReport, parts: Set<Part>) {
    val total = report.total
    val delta = total.all - report.previous.all
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Navy).padding(17.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Small("累计时长", Color(0xffc6d6ea), Modifier.weight(1f))
            Small("有记录 " + report.active + " 天", Color(0xffc6d6ea))
        }
        Strong(lengthText(total.all), 28, Color.White)
        val share = (total.read.toFloat() / total.all.coerceAtLeast(1)).coerceIn(0f, 1f)
        val portion by animateFloatAsState(share, label = "阅读比例")
        Box(Modifier.fillMaxWidth().height(7.dp).clip(CircleShape)
            .background(if (total.all == 0L) Color(0xff36485e) else Color(0xffd4bae6))) {
            Box(Modifier.fillMaxWidth(portion.coerceIn(0f,1f)).fillMaxHeight().background(Color(0xff86dbc8)))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (Part.READER in parts) Column(Modifier.weight(1f)) {
                Small("阅读", Color(0xff86dbc8))
                Strong(lengthText(total.read), 16, Color.White, lines = 2)
            }
            if (Part.MUSIC in parts) Column(Modifier.weight(1f)) {
                Small("听歌", Color(0xffd4bae6))
                Strong(lengthText(total.music), 16, Color.White, lines = 2)
            }
        }
        HorizontalDivider(color = Color(0xff36485e))
        val diff = (if (delta > 0L) "多 " else "少 ") + lengthText(kotlin.math.abs(delta))
        Small("日均 " + lengthText(total.all / report.window.count) + "  ·  较此前 " +
            report.window.count + " 天" + (if (delta == 0L) "持平" else diff), Color(0xffd5e0ef), lines = 3)
    }
}

@Composable
private fun Distribution(rows: List<TimeBar>, parts: Set<Part>) {
    val high = rows.maxOf { it.value.all }.coerceAtLeast(1L)
    var chosen by rememberSaveable(rows.map { it.label }) {
        mutableIntStateOf(rows.indices.maxByOrNull { rows[it].value.all } ?: 0)
    }
    fun select(x: Float, width: Int) { chosen = (x * rows.size / width.coerceAtLeast(1)).toInt().coerceIn(rows.indices) }
    val active = rows[chosen.coerceIn(rows.indices)]
    fun description(row: TimeBar) = listOfNotNull(
        if (Part.READER in parts) "阅读 " + lengthText(row.value.read) else null,
        if (Part.MUSIC in parts) "听歌 " + lengthText(row.value.music) else null
    ).joinToString("  ·  ")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Paper).padding(13.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Strong(active.label + if (high > 1 && active.value.all == high) "  ·  高峰" else "", 17)
                Small(description(active), lines = 2)
            }
            IconButton({ chosen-- }, enabled = chosen > 0) { Glyph(Mark.BACK, if (chosen > 0) Tide else Quiet, 18.dp, "上一时段") }
            IconButton({ chosen++ }, enabled = chosen < rows.lastIndex) { Glyph(Mark.NEXT, if (chosen < rows.lastIndex) Tide else Quiet, 18.dp, "下一时段") }
        }
        Spacer(Modifier.height(8.dp))
        Canvas(Modifier.fillMaxWidth().height(136.dp)
            .semantics { contentDescription = "时长分布图，左右划动选择时段" }
            .pointerInput(rows.size) { detectTapGestures { select(it.x,size.width) } }
            .pointerInput(rows.size) { detectHorizontalDragGestures { e,_ -> e.consume(); select(e.position.x,size.width) } }
        ) {
            val gap = size.width / rows.size
            val width = (gap * .68f).coerceAtMost(29.dp.toPx())
            val radius = CornerRadius(minOf(width * .42f, 5.dp.toPx()))
            val floor = size.height - 4.dp.toPx()
            for (n in 0..3) {
                val y = floor * n / 3f
                drawLine(Line, Offset(0f,y), Offset(size.width,y), 1.dp.toPx())
            }
            for ((i, bar) in rows.withIndex()) {
                val x = gap * (i + .5f) - width * .5f
                val scale = (floor - 4.dp.toPx()) / high
                var y = floor
                if (i == chosen) drawRoundRect(Navy.copy(.08f), Offset(gap * i,0f), Size(gap, size.height), radius)
                for ((v, ink) in listOf(bar.value.read to Tide, bar.value.music to Plum)) {
                    if (v <= 0L) continue
                    val height = maxOf(1.5.dp.toPx(), v * scale)
                    y -= height
                    drawRoundRect(ink.copy(if (chosen == i) 1f else .69f), Offset(x,y), Size(width,height),radius)
                }
                if (bar.value.all == 0L) drawRoundRect(Quiet.copy(.26f),Offset(x,floor-3f),Size(width,3f),radius)
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
            for (i in listOf(0,rows.size / 2,rows.lastIndex).distinct()) Small(rows[i].label)
        }
    }
    Small("点按或左右滑动图表，可查看每个时段。",lines=2)
    var details by rememberSaveable { mutableStateOf(false) }
    TextButton({ details = !details }) { Text(if (details) "收起明细" else "展开时段明细") }
    if (details) rows.forEachIndexed { i,row ->
        Row(Modifier.fillMaxWidth().clickable { chosen=i }.padding(vertical=8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),verticalAlignment = Alignment.CenterVertically) {
            Strong(row.label, 14, if (i == chosen) Tide else Print, Modifier.widthIn(min=53.dp,max=108.dp))
            Small(description(row), modifier = Modifier.weight(1f), lines = 3)
        }
    }
}

@Composable
internal fun TimeLedger(parts: Set<Part>, revision: Int, today: LocalDate, close: () -> Unit) {
    val c = LocalContext.current
    var span by rememberSaveable { mutableStateOf(TimeSpan.DAY) }
    var start by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    var end by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    var mode by rememberSaveable { mutableIntStateOf(1) }
    val range = DateWindow(LocalDate.ofEpochDay(start), LocalDate.ofEpochDay(end))
    val visible = DateWindow(range.first, minOf(today,range.last).coerceAtLeast(range.first))
    fun set(value: DateWindow) { start = value.first.toEpochDay(); end = value.last.toEpochDay() }
    LibrarySheet("时光统计", close, "本机记录 · 不含暂停与拖动进度") {
        // Keep the read and its result in the same window. The dashboard item can be
        // temporarily detached while a different panel is finishing its transition.
        var retry by remember { mutableIntStateOf(0) }
        var report by remember(visible, parts) { mutableStateOf<TimeReport?>(null) }
        var failed by remember(visible, parts) { mutableStateOf(false) }
        LaunchedEffect(visible, parts, revision, retry) {
            failed = false
            val loaded = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(5_000L) { ActivityTime.report(c, visible, parts) }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                null
            }
            if (loaded == null) failed = true else report = loaded
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(9.dp)) {
            ChoiceRow(TimeSpan.entries.map { it.label },span.ordinal) {
                span = TimeSpan.entries[it]
                mode = if (span == TimeSpan.DAY) 1 else 0
                set(DateWindow.calendar(span,today))
            }
            PeriodRow(range, span, today) { set(it) }
            if (failed) {
                Notice(if (report == null) "暂时读不到本机时长，记录仍保留。" else "更新失败，当前仍显示上次统计。")
                OutlinedButton({ retry++ }) { Text("重试读取") }
            }
            report?.takeIf { it.window == visible }?.let { value ->
                Totals(value,parts)
                if (range.last > today) Small("当前周期统计至今天，未来日期不参与日均值。")
                if (span != TimeSpan.DAY)
                    ChoiceRow(listOf(value.unit,"按小时","星期分布"),mode) { mode = it }
                else Section("每小时")
                val bars = when (mode) { 1 -> value.hourly; 2 -> value.weekdays; else -> value.days }
                key(range,mode) { Distribution(bars,parts) }
                if (mode == 1 && value.unplaced.all > 0L) Notice(
                    "旧记录中有 " + lengthText(value.unplaced.all) + " 只有日总量，未分配到小时图。")
                if (value.total.all == 0L) Small("所选周期内还没有时长记录。")
                Small("阅读按阅读页的前台时间统计，听歌只记录实际播放的时间。两项可以重叠，累计值是两项相加。",lines=4)
            }
            if (report == null && !failed) LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(20.dp))
        }
    }
}
