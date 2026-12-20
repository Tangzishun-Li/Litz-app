package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.data.*

/** Monthly/annual report read from the existing local listening table, with explicit coverage limits. */
@Composable
internal fun ListeningReportSheet(
    load: (suspend (ListeningReportSpan, LocalDate) -> ListeningReport)? = null,
    close: () -> Unit,
) {
    val c = LocalContext.current
    val revision by ListeningLibrary.revision.collectAsStateWithLifecycle()
    val today = LocalDate.now()
    var span by rememberSaveable { mutableStateOf(ListeningReportSpan.MONTH) }
    var epochDay by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf("") }
    val anchor = LocalDate.ofEpochDay(epochDay)
    val report by produceState<ListeningReport?>(null, span, anchor, revision, attempt) {
        failure = ""
        try {
            value = load?.invoke(span, anchor) ?: ListeningLibrary.report(c, span, anchor)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            value = null
            failure = "暂时无法读取本机听歌记录，请稍后重试"
        }
    }
    val nextEnabled = when (span) {
        ListeningReportSpan.MONTH -> YearMonth.from(anchor).isBefore(YearMonth.from(today))
        ListeningReportSpan.YEAR -> anchor.year < today.year
    }
    fun shift(step: Long) {
        val next = if (span == ListeningReportSpan.MONTH) anchor.plusMonths(step) else anchor.plusYears(step)
        if (step > 0 && next.isAfter(today)) return
        epochDay = next.toEpochDay()
    }
    val title = if (span == ListeningReportSpan.MONTH) anchor.year.toString() + " 年 " + anchor.monthValue + " 月"
        else anchor.year.toString() + " 年"
    LibrarySheet("听歌报告", close, "只统计本机实际记录的播放时长") {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                ListeningReportSpan.entries.forEach { option ->
                    FilterChip(span == option, { span = option }, label = { Text(option.title) })
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ shift(-1) }) {
                    Glyph(Mark.BACK, Tide, 19.dp, if (span == ListeningReportSpan.MONTH) "上个月" else "上一年")
                }
                Strong(title, 19, modifier = Modifier.weight(1f))
                IconButton({ shift(1) }, enabled = nextEnabled) {
                    Glyph(Mark.NEXT, if (nextEnabled) Tide else Line, 19.dp,
                        if (span == ListeningReportSpan.MONTH) "下个月" else "下一年")
                }
            }
            val current = report
            if (current == null) {
                if (failure.isNotBlank()) {
                    Notice(failure, true)
                    TextButton({ attempt++ }) { Text("重试") }
                } else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            else {
                PanelBox(color = SoftSea, pad = 15) {
                    Row(Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Small(if (span == ListeningReportSpan.MONTH) "本月有效播放" else "本年有效播放")
                            Strong(heardText(current.total), 22, Tide)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Small("有记录天数")
                            Strong(current.activeDays.toString() + " 天", 22, Tide)
                        }
                    }
                    Small("统计区间  " + current.from.toString() + " 至 " + current.to.toString(), lines = 2)
                }
                val peak = (current.buckets.maxOfOrNull { it.millis } ?: 1L).coerceAtLeast(1L)
                PanelBox(pad = 15) {
                    Strong(if (span == ListeningReportSpan.MONTH) "每日记录" else "每月记录", 17, Tide)
                    Row(Modifier.fillMaxWidth().height(68.dp).padding(top = 9.dp),
                        verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        current.buckets.forEach { bucket ->
                            Box(Modifier.weight(1f).height((3f + bucket.millis.toFloat() / peak.toFloat() * 52f).dp)
                                .background(if (bucket.millis == 0L) Line else Tide, RoundedCornerShape(3.dp)))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        val marks = if (span == ListeningReportSpan.MONTH)
                            listOf("1 日", "10 日", "20 日", current.buckets.size.toString() + " 日")
                        else listOf("1 月", "4 月", "8 月", "12 月")
                        marks.forEach { Small(it, lines = 1) }
                    }
                }
                if (current.tracks.isEmpty()) Notice("这个时段还没有本机听歌记录。")
                else {
                    Strong("常听歌曲", 17, Tide)
                    current.tracks.take(10).forEachIndexed { index, row ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel)
                            .padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val t = row.track
                            if (t != null) Cover(t, 42.dp)
                            else Box(Modifier.size(42.dp).background(SoftSea, RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center) { Glyph(Mark.MUSIC, Tide, 18.dp) }
                            Column(Modifier.weight(1f)) {
                                Small((index + 1).toString().padStart(2, '0'), Tide)
                                Strong(t?.name ?: "未知曲目", 15, lines = 2)
                                if (t != null) Small(t.searchSourceLabel() + "  ·  " + t.artist, lines = 2)
                                else Small("曲目资料已不在本机曲库，时长仍计入总时长", lines = 2)
                            }
                            Text(heardText(row.millis), color = Print, fontSize = 13.sp)
                        }
                    }
                    if (current.tracks.size > 10)
                        Small("只列出前 10 首，共 " + current.tracks.size + " 首有记录。", lines = 2)
                }
            }
            PanelBox(color = Paper, pad = 14) {
                Strong("统计范围与边界", 16, Tide)
                Small("只统计本机 listening 表实际记录的有效播放时长：暂停、缓冲和拖动进度不计入。", lines = 4)
                Small("按写入时的系统本地日期归入自然月或自然年；后来更改时区不会重算历史日归属。", lines = 4)
                Small("关闭「记录听歌」期间不新增记录；其他设备、账号、云端、导入或清空应用数据不包含，本机备份与恢复也不保留这部分历史。", lines = 5)
                Small("旧版本未保存的时段无法回填。月报按自然月、年报按自然年，只做本机统计，不合并同名歌曲或其他设备。", lines = 5)
            }
        }
    }
}
