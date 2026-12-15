package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.theme.WenKai

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONObject

import androidx.compose.foundation.text.KeyboardOptions

@Composable
internal fun ColumnScope.ChapterPaceDesk(r:ReadingSession) {
    val today=LocalDate.now()
    var enabled by rememberSaveable {mutableStateOf(r.paced)}
    var start by rememberSaveable {mutableLongStateOf((r.pace.starts?:today).toEpochDay())}
    var initial by rememberSaveable {mutableStateOf((if(r.paced)r.pace.initial else r.position.section).toString())}
    var daily by rememberSaveable {mutableStateOf(r.pace.daily.toString())}
    val date=LocalDate.ofEpochDay(start)
    val first=initial.toIntOrNull()
    val step=daily.toIntOrNull()
    val good=!enabled || (first!=null && first in 0..r.count && step!=null && step in 1..10000)
    val plan=r.pace.copy(starts=date.takeIf { enabled },initial=first?:0,daily=step?.coerceIn(1,10000)?:1)
    val now=plan.limit(r.count,r.position.section,today)
    val later=plan.limit(r.count,r.position.section,today.plusDays(1))
    val c=LocalContext.current
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)) {
        BookSwitch("按天开放章节",enabled,"先留出一部分章节，从起始日当天起每天增加指定章数。仅对这本书生效。"){enabled=it}
        if(enabled) {
            Row(Modifier.fillMaxWidth().background(SoftSea,RoundedCornerShape(18.dp)).padding(16.dp),
                verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Small("今日可读",Tide)
                    Strong(if(good)"$now / ${r.count} 章" else "检查章数",21,Tide)
                    if(good)Small(if(later==now)"明日不变" else "明日开放至第 $later 章",Tide)
                }
                TextButton({start=today.toEpochDay()}){Text("从今天起")}
            }
            OutlinedButton({
                android.app.DatePickerDialog(c,{_,year,month,day->
                    start=LocalDate.of(year,month+1,day).toEpochDay()
                },date.year,date.monthValue-1,date.dayOfMonth).show()
            },Modifier.fillMaxWidth()) {Text("起始日   "+date)}
            OutlinedTextField(initial,{initial=it.filter(Char::isDigit).take(6)},Modifier.fillMaxWidth(),
                singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                label={Text("起始日前已开放的章数")},isError=first==null || first !in 0..r.count)
            OutlinedTextField(daily,{daily=it.filter(Char::isDigit).take(5)},Modifier.fillMaxWidth(),
                singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                label={Text("每天新增章数")},isError=step==null || step !in 1..10000)
        }
        Notice("至少保留当前章节。模拟阅读只调整阅读页和目录的可读范围，原书、缓存和笔记会保留。关掉即可恢复完整目录。")
    }
    Button({r.setSchedule(plan);r.page=null;r.message(if(enabled)r.paceLabel else "已恢复完整目录")},
        Modifier.fillMaxWidth(),enabled=good){Text("保存本书设置")}
}

@Composable
internal fun ColumnScope.ChapterComments(r:ReadingSession) {
    val rows=remember(r.notes,r.position.section){r.chapterComments()}
    Section("本章共 "+rows.size+" 条","写段评") {
        r.draft=Jot(r.position,r.position.excerpt)
    }
    LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(9.dp)) {
        item { Small("段评就是这本书里你写下的文字笔记。点段落返回原文，也可以在正文中长按选字添加。",lines=4) }
        items(rows,key={it.id}) { item->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel)
                .clickable{r.jump(item.point,hit=true)}.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                if(item.text.isNotBlank())Small(item.text,lines=3)
                Text(item.note,fontSize=16.sp,lineHeight=24.sp)
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Small("阅读至 "+item.point.percent+"%",Tide,Modifier.weight(1f))
                    TextButton({r.draft=item}){Text("编辑段评")}
                }
            }
        }
    }
}
