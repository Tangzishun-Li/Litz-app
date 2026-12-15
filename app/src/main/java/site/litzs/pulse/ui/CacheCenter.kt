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


@Composable
internal fun CacheCenter(books:List<Volume>,initial:List<Volume>,close:()->Unit,initialMode:Int=0) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val pref=remember {ReaderStore.prefs(c)}
    val all=remember(books){books.filter {it.online && !it.secret && !it.archived}.distinctBy {it.id}}
    val byId=remember(all){all.associateBy {it.id}}
    val picked=remember {initial.mapTo(hashSetOf()){it.id}}
    val groups=remember(all){all.flatMap {it.groups}.distinct().sorted()}
    val rev by ChapterCache.revision.collectAsState()
    val records by produceState(emptyList<CacheEntry>(),rev,byId) {
        value=withContext(Dispatchers.IO){ ChapterCache.list(c).filter {it.id in byId} }
    }
    var selected by remember {mutableStateOf(picked.toSet())}
    var tab by remember {mutableIntStateOf(if(initial.none {it.online && !it.secret})1 else 0)}
    var mode by remember {mutableIntStateOf(initialMode)}
    var first by remember {mutableStateOf("1")}
    var last by remember {mutableStateOf("10")}
    var wifi by remember {mutableStateOf(pref.getBoolean("cache-wifi",true))}
    var query by remember {mutableStateOf("")}
    var confirm by remember {mutableStateOf<List<Volume>?>(null)}
    var preview by remember {mutableStateOf<List<CacheRange>?>(null)}
    var running by remember {mutableStateOf<Job?>(null)}
    var text by remember {mutableStateOf("")}
    var error by remember {mutableStateOf("")}
    val chosen=remember(byId,selected){selected.mapNotNull {byId[it]}}
    val filtered=remember(all,query){all.filter {(it.title+" "+it.author).contains(query.trim(),true)}}
    val busy=running!=null
    fun work(task:suspend ()->Unit) {
        if(running?.isActive==true)return
        text="";error=""
        val job=scope.launch(start=CoroutineStart.LAZY) {
            try {task()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=sourceError(e)}
            finally{running=null}
        }
        running=job;job.start()
    }
    fun prepare()=work {
        val a=if(mode==3)requireNotNull(first.toIntOrNull()){"请填写起始章"}-1 else if(mode==0)0 else null
        val b=if(mode==3)requireNotNull(last.toIntOrNull()){"请填写结束章"} else null
        val next=mutableListOf<CacheRange>()
        for((i,v) in chosen.withIndex()) {
            text="核对目录与本机空间  "+(i+1)+" / "+chosen.size
            val range=if(mode==1) {
                val start=ChapterCache.range(c,v,null,null,wifi).request.start
                ChapterCache.range(c,v,start,start+10,wifi)
            }else ChapterCache.range(c,v,a,b,wifi)
            next+=range
        }
        text=""
        preview=next
    }
    fun up(){if(busy)running?.cancel() else if(preview!=null)preview=null else close()}
    fun format(size:Long)=android.text.format.Formatter.formatShortFileSize(c,size)
    LibrarySheet("离线缓存",::up,"只下载缺少的章节，保留原目录和阅读进度") {
        Options(listOf("选择范围","任务  "+records.size),tab){if(!busy){tab=it;error="";text="";preview=null}}
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(text.isNotEmpty())Small(text,Tide,lines=3)
        if(error.isNotEmpty())Notice(error,true)
        val plan=preview
        if(tab==0 && plan!=null) {
            val total=plan.sumOf {it.request.count}
            val cached=plan.sumOf {it.cached}
            val estimate=plan.sumOf {it.estimate}
            val available=remember(plan){c.filesDir.usableSpace}
            PanelBox(color=SoftSea,pad=14) {
                Strong("已缓存 "+cached+" / "+total+" 章",18,Tide)
                Small("预计再用 "+format(estimate)+"  ·  可用 "+format(available))
                Small("按已有缓存平均大小估算。没有样本时每章文字约 12 KB、图漫约 6 MB，实际大小可能不同。",lines=4)
                if(estimate>available)Small("空间可能不足，建议缩小范围。",Copper)
                if(plan.any {r->records.any {it.id==r.request.id && it.pending}})Small("加入后会替换同一本书原有的缓存任务。",Copper)
            }
            LazyColumn(Modifier.weight(1f)){
                items(plan,key={it.request.id}){p->
                    Column(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
                        Strong(byId[p.request.id]?.title?:"已移出可缓存范围",16)
                        Small("第 "+(p.request.start+1)+" 至 "+p.request.end+" 章  ·  还需 "+(p.request.count-p.cached)+" 章")
                    }
                }
            }
            Row(horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                TextButton({preview=null},enabled=!busy){Text("调整")}
                Button({work {
                    ChapterCache.enqueue(c,plan.map {it.request})
                    text="已加入 "+plan.size+" 个任务";preview=null;tab=1
                }},enabled=!busy){Text(if(wifi)"加入 Wi-Fi 队列" else "确认使用当前网络")}
            }
        }else if(tab==0) {
            if(all.isEmpty())Small("请先把连载或图漫加入普通书架。本地文件已可离线阅读，私密书可在本书详情手动缓存。",lines=4)
            else{
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    item {
                        Options(listOf("全本","接着 10 章","从当前到结尾","指定区间"),mode){if(!busy)mode=it}
                        if(mode==3)Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(first,{first=it.filter(Char::isDigit).take(5)},Modifier.weight(1f),
                                label={Text("起始章")},singleLine=true)
                            OutlinedTextField(last,{last=it.filter(Char::isDigit).take(5)},Modifier.weight(1f),
                                label={Text("结束章")},singleLine=true)
                        }
                        BookSwitch("仅 Wi-Fi 或有线网络",wifi,"等待非计费网络，任务可在离开页面后继续。") {
                            wifi=it;pref.edit().putBoolean("cache-wifi",it).apply()
                        }
                        OutlinedTextField(query,{query=it.take(100)},Modifier.fillMaxWidth(),placeholder={Text("书名或作者")},singleLine=true,shape=Corners)
                    }
                    item {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                            TextButton({selected=filtered.map {it.id}.toSet()}){Text("全选结果")}
                            TextButton({selected=picked.toSet()}){Text("原选择")}
                            TextButton({selected=emptySet()}){Text("全不选")}
                            groups.forEach {g->TextButton({selected=all.filter {g in it.groups}.map {it.id}.toSet()}){Text(g)}}
                        }
                    }
                    items(filtered,key={it.id}) {v->
                        fun toggle(){selected=if(v.id in selected)selected-v.id else selected+v.id}
                        Row(Modifier.fillMaxWidth().clickable {toggle()},verticalAlignment=Alignment.CenterVertically) {
                            Checkbox(v.id in selected,{toggle()})
                            Column(Modifier.weight(1f)){Strong(v.title,16);Small(v.sourceName.ifBlank {v.kind}+"  ·  "+v.progress+"%")}
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    TextButton({confirm=chosen},enabled=chosen.isNotEmpty() && !busy){Text("清理所选缓存",color=Copper)}
                    Button(::prepare,enabled=chosen.isNotEmpty() && !busy){Text("预估 "+chosen.size+" 本")}
                }
            }
        }else{
            val list=records
            if(list.isEmpty())Small("后台缓存任务会在这里显示。可以从「选择范围」加入一本书或一组连载。",lines=4)
            else Row {
                TextButton({work {withContext(Dispatchers.IO){ChapterCache.pauseAll(c)}}},enabled=!busy && list.any {it.pending}){Text("全部暂停")}
                TextButton({work {list.filter {it.state==CacheState.FAILED}.forEach {ChapterCache.toggle(c,it,true)}}},
                    enabled=!busy && list.any {it.state==CacheState.FAILED}){Text("重试失败任务")}
            }
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(10.dp)){
                items(list,key={it.id}) {row->
                    val v=byId[row.id]?:return@items
                    PanelBox(color=Panel,pad=14) {
                        Strong(v.title,17)
                        Small(row.state.label+"  ·  第 "+(row.start+1)+" 至 "+row.end+" 章  ·  "+(if(row.wifi)"仅 Wi-Fi" else "任意网络"),
                            if(row.state==CacheState.FAILED)Copper else Tide)
                        LinearProgressIndicator(progress={row.finished.toFloat()/row.count},modifier=Modifier.fillMaxWidth(),color=Tide)
                        Small(row.finished.toString()+" / "+row.count+"  "+row.notice,lines=3)
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            if(row.state!=CacheState.COMPLETE)
                                TextButton({work {ChapterCache.toggle(c,row,!row.pending)}},enabled=!busy) {
                                    Text(if(row.pending)"暂停" else if(row.state==CacheState.PAUSED)"继续" else "重试")
                                }
                            TextButton({selected=setOf(v.id);tab=0}){Text("重新选章")}
                            TextButton({ChapterCache.forget(c,row.id)}){Text("移除任务")}
                            TextButton({confirm=listOf(v)}){Text("清缓存",color=Copper)}
                        }
                    }
                }
            }
        }
    }
    confirm?.let {targets->AlertDialog(onDismissRequest={confirm=null},title={Text("清理 "+targets.size+" 本书的缓存？")},
        text={Text("移除所选书的下载任务和已存的网络正文或图片。书籍、目录、进度、书签、笔记及本地原件都会保留。")},
        confirmButton={TextButton({confirm=null;work {
            val total=ChapterCache.clear(c,targets)
            text="已释放 "+format(total)
        }}){Text("确认清理",color=Copper)}},dismissButton={TextButton({confirm=null}){Text("取消")}})}
}
