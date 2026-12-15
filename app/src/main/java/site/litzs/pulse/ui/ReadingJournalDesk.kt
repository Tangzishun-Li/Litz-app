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

import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.time.format.DateTimeFormatter

@Composable
internal fun ReadingJournalDesk(close:()->Unit,public:Set<String>?=null,book:String?=null,site:String?=null,initial:String?=null) {
    val c=LocalContext.current
    val recent by ReadingJournal.events.collectAsState()
    val stages=remember {ReadingStep.entries.map {it.label}+LibraryOperation.entries.map {it.label}}
    var stage by remember(initial) {mutableStateOf(initial)}
    var errors by remember {mutableStateOf(false)}
    var query by remember {mutableStateOf("")}
    var clear by remember {mutableStateOf(false)}
    var status by remember {mutableStateOf("")}
    val clock=remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    fun row(event:ReadEvent)=clock.format(Instant.ofEpochMilli(event.time))+"  ·  "+event.line()
    val results=remember(recent,public,site,book,stage,errors,query){
        recent.filter { it.belongs(site,book,public) && (!errors || it.outcome !in setOf(Outcome.OK,Outcome.ABORT)) &&
            (stage==null || it.heading==stage) && (query.isBlank() || row(it).contains(query.trim(),true)) }
    }
    val all=results.toList()
    var draft by remember {mutableStateOf("")}
    val scope=rememberCoroutineScope()
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")){uri->
        val text=draft;draft=""
        if(uri!=null && text.isNotEmpty())scope.launch {
            try{
                writeBookText(c,uri,text)
                status="已保存脱敏日志"
            }catch(e:CancellationException){throw e}
            catch(_:Exception){status="未写入，请检查文件位置"}
        }
    }
    val title=when {initial!=null && stage!=null->stage.orEmpty()+"日志";book!=null->"本书日志";site!=null->"当前书源日志";else->"书架日志"}
    LibrarySheet(title,close,"本次进程  ·  最多 200 条") {
        Small("只记录阶段、状态、数量和耗时。搜索词、链接、书名、会话与页面内容均不入日志。",lines=3)
        OutlinedTextField(query,{query=it.take(50)},Modifier.fillMaxWidth(),singleLine=true,
            placeholder={Text("搜索时间、状态、耗时")},shape=RoundedCornerShape(18.dp))
        LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            item { FilterChip(!errors && stage==null,{errors=false;stage=null},label={Text("全部")}) }
            item { FilterChip(errors,{errors=!errors},label={Text("仅异常")}) }
            items(stages){s->FilterChip(s==stage,{stage=if(s==stage)null else s},label={Text(s)})}
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            Strong("\u5171 "+results.size+" 条",16,Tide,Modifier.weight(1f))
            TextButton({draft=all.joinToString("\n"){row(it)};create.launch("Litz-阅读诊断.txt")},enabled=results.isNotEmpty()){
                Text("导出当前")
            }
            TextButton({clear=true},enabled=results.isNotEmpty()){Text("清除当前")}
        }
        if(status.isNotBlank())Small(status,Tide)
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)){
            if(results.isEmpty()) item { Notice("暂无匹配记录。完成对应操作后可在这里查看。") }
            items(results){event->
                Column(Modifier.fillMaxWidth().clip(Corners).background(Paper).padding(13.dp)){
                    Small(clock.format(Instant.ofEpochMilli(event.time)),Quiet)
                    Small(event.line(),if(event.outcome==Outcome.OK)Tide else Copper,lines=3)
                }
            }
        }
        if(clear)AlertDialog(onDismissRequest={clear=false},title={Text("清除当前筛选的日志？")},
            text={Text("仅清除当前列表中的 "+all.size+" 条记录，不影响书籍和书源。")},
            confirmButton={TextButton({ReadingJournal.clear(all);clear=false}){Text("清除")}},
            dismissButton={TextButton({clear=false}){Text("取消")}})
    }
}

/** Plain text only. No WebView, link detection, sharing or state restoration. */
@Composable
internal fun LocalResponse(title:String,pages:List<ResponseWindow.Sample>,close:()->Unit) {
    var num by remember {mutableIntStateOf(0)}
    val page=pages.getOrNull(num)?:return
    Dialog(onDismissRequest=close,properties=DialogProperties(
        usePlatformDefaultWidth=false,securePolicy=SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.fillMaxSize(),color=Panel) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Row(verticalAlignment=Alignment.CenterVertically){
                    IconButton(close){Glyph(Mark.BACK,Tide,22.dp,"返回调试")}
                    Strong(title+"响应",19,Tide)
                }
                Small("仅在本机临时显示，每步最多 4 页，每页保留前 24,576 字符。内容可能含个人信息，请勿转发。",lines=4)
                if(pages.size>1) LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    itemsIndexed(pages){i,_-> FilterChip(i==num,{num=i},label={Text("响应 "+(i+1))}) }
                }
                Small("HTTP "+page.code+"  ·  "+page.size+" 字符"+if(page.size>page.text.length)"  ·  已截取" else "",Tide)
                key(page) {
                    val parts=remember(page){page.text.chunked(1500)}
                    LazyColumn(Modifier.fillMaxWidth().weight(1f).clip(Corners).background(Paper),
                        contentPadding=PaddingValues(14.dp)){
                        items(parts){part->Text(part,fontFamily=FontFamily.Monospace,fontSize=13.sp,color=Print,lineHeight=20.sp)}
                    }
                }
            }
        }
    }
}

@Composable
internal fun CheckSelectedSources(sites:List<ReadingSource>,close:()->Unit,diagnose:(ReadingSource)->Unit) {
    val c=LocalContext.current
    var onlyIssues by remember {mutableStateOf(false)}
    val rows by produceState<List<Pair<ReadingSource,List<String>>>?>(null,sites) {
        value=withContext(Dispatchers.Default){
            sites.map {site->
                val issues=buildList {
                    if(!site.enabled)add("已停用")
                    for(step in ReadingStep.entries){
                        if(step==ReadingStep.DISCOVER && site.discover.isBlank())continue
                        val error=step.problem(site)
                        if(error.isNotEmpty())add(step.label+" · "+error)
                        else if(step.scripted(site) && !RuleAccess.granted(c,site))add(step.label+" · 待授权")
                    }
                }
                site to issues
            }
        }
    }
    LibrarySheet("检查所选书源",close,"本机检查  ·  "+sites.size+" 个") {
        Small("只检查字段和权限，不发起网络请求。条目没有提示也可能需要登录，或网站结构已有变化。",lines=4)
        val list=rows
        if(list==null)LinearProgressIndicator(Modifier.fillMaxWidth()) else {
            val issues=remember(list) {list.filter {it.second.isNotEmpty()} }
            FilterChip(onlyIssues,{onlyIssues=!onlyIssues},label={Text("仅看有提示  "+issues.size)})
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                items(if(onlyIssues)issues else list,key={it.first.id}){(site,notes)->
                    Column(Modifier.fillMaxWidth().clip(Corners).background(Paper).padding(13.dp)){
                        Row(verticalAlignment=Alignment.CenterVertically){
                            Strong(site.name,16,Print,Modifier.weight(1f))
                            if(site.mode=="legado")TextButton({diagnose(site)}){Text("单源调试")}
                        }
                        if(notes.isEmpty())Small("已填写必要字段",Tide)
                        notes.forEach {Small(it,Copper,lines=3)}
                    }
                }
            }
        }
    }
}
