package site.litzs.pulse.ui

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

private data class DayBook(val volume: Volume, val seconds: Long)

@Composable
internal fun ReadingCalendar(books: List<Volume>, onRead: (Volume) -> Unit) {
    val c = LocalContext.current
    val p = ReaderStore.prefs(c)
    val today = LocalDate.now()
    val months = YearMonth.from(today)
    var delta by rememberSaveable { mutableIntStateOf(0) }
    val month = months.plusMonths(delta.toLong())
    var day by
        rememberSaveable(delta) { mutableIntStateOf(if (delta == 0) today.dayOfMonth else 1) }
    val date = month.atDay(day.coerceIn(1, month.lengthOfMonth()))
    val goalOptions = listOf(0, 5, 10, 15, 20, 30, 45, 60, 90, 120)
    var goal by remember { mutableIntStateOf(p.getInt("daily-target", 0)) }
    var editing by remember { mutableStateOf(false) }
    val counts =
        remember(month, books) {
            List(month.lengthOfMonth()) { i -> p.getLong("day-" + month.atDay(i + 1), 0L) }
        }
    val titles =
        remember(date, books) {
            books
                .mapNotNull { book ->
                    val seconds = p.getLong(book.id + "day-" + date, 0L)
                    if (seconds <= 0L) null else DayBook(book, seconds)
                }
                .sortedByDescending { it.seconds }
        }
    val first = month.atDay(1).dayOfWeek.value - 1
    val daysRead = counts.count { it > 0 }
    val finished = if (goal == 0) daysRead else counts.count { it >= goal * 60 }
    val full = if (goal > 0) goal * 60f else max(60L, counts.maxOrNull() ?: 0L).toFloat()
    Column(
        Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(23.dp)).padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { delta-- }) { Glyph(Mark.BACK, Print, 19.dp, "上个月") }
            Column(
                Modifier.weight(1f).clickable {
                    delta = 0
                    day = today.dayOfMonth
                },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Strong(month.year.toString() + " 年 " + month.monthValue + " 月", 18)
                if (delta != 0) Small("回到今天", Tide)
            }
            IconButton(onClick = { delta++ }, enabled = delta < 0) {
                Glyph(Mark.NEXT, if (delta < 0) Print else Line, 19.dp, "下个月")
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Small("本月阅读")
                Strong(Notebook.duration(counts.sum()), 20, Tide)
            }
            Column(horizontalAlignment = Alignment.End) {
                Small(if (goal == 0) "阅读天数" else "达到目标")
                Strong(
                    finished.toString() + if (goal == 0) " 天" else " / " + daysRead + " 天",
                    20,
                    Tide,
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            for (name in "一二三四五六日") Text(
                name.toString(),
                Modifier.weight(1f),
                color = Quiet,
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
        }
        for (week in 0 until (first + counts.size + 6) / 7) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (col in 0..6) {
                    val i = week * 7 + col - first
                    val box = Modifier.weight(1f).aspectRatio(1f)
                    if (i !in counts.indices) Spacer(box)
                    else {
                        val span = counts[i]
                        val current = month.atDay(i + 1)
                        val on = i + 1 == date.dayOfMonth
                        val shade = (span / full).coerceIn(0f, 1f)
                        val tile =
                            if (span > 0) lerp(Color(0xffcde9de), Color(0xff176357), shade)
                            else Panel
                        val label =
                            if (current > today) Quiet.copy(.45f)
                            else if (shade > .53f) Color.White else Print
                        val outline = RoundedCornerShape(12.dp)
                        Box(
                            box.clip(outline)
                                .background(tile)
                                .then(if (on) Modifier.border(2.dp, Copper, outline) else Modifier)
                                .semantics {
                                    contentDescription =
                                        current.toString() + "  " + Notebook.duration(span)
                                    selected = on
                                }
                                .clickable(enabled = current <= today) { day = i + 1 },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                (i + 1).toString(),
                                fontSize = 14.sp,
                                color = label,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Small(
                if (goal == 0) "色块越深，阅读越久" else "每日目标  " + goal + " 分钟",
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { editing = !editing }) { Text(if (editing) "收起" else "设定目标") }
        }
        if (editing) {
            ChoiceRow(
                goalOptions.map { if (it == 0) "关闭" else it.toString() + " 分钟" },
                goalOptions.indexOf(goal),
            ) {
                goal = goalOptions[it]
                p.edit().putInt("daily-target", goal).apply()
                editing = false
            }
            Small("目标仅用于日历统计，不会启用提醒或后台计时。", lines = 2)
        }
    }
    Spacer(Modifier.height(14.dp))
    Section(
        date.format(DateTimeFormatter.ofPattern("M 月 d 日")) +
            "   ·   " +
            Notebook.duration(counts[date.dayOfMonth - 1])
    )
    if (titles.isEmpty()) Small(if (counts[date.dayOfMonth - 1] > 0) "当天的书已从书架移除。" else "当天没有阅读记录。")
    for ((book, time) in titles) Shortcut(
        Mark.READ,
        book.title,
        Notebook.duration(time),
        Tide,
        SoftSea,
        book.progress.toString() + "%",
    ) {
        onRead(book)
    }
}
