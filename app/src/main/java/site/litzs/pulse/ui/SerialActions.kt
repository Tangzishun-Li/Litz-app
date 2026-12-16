package site.litzs.pulse.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

internal fun sourceError(e: Exception) =
    when (e) {
        is java.net.SocketTimeoutException -> "连接超时，请稍后重试"
        is java.net.UnknownHostException -> "无法解析书源地址，请检查网络或网址"
        is javax.net.ssl.SSLException -> "无法建立受信任的加密连接"
        is org.json.JSONException -> "无法解析 JSON，请检查导入格式"
        is IllegalStateException,
        is IllegalArgumentException ->
            e.message?.take(130)?.takeUnless { it.contains("://") } ?: "书源规则无法解析"
        else -> "暂时无法读取，请检查网络、文件或书源规则"
    }

@Composable
internal fun SerialReader(r: ReadingSession) {
    val index = r.pendingSection
    if(r.changeAt in r.book.pages.indices)EditionPicker(r.book,r.changeAt,{r.changeAt=-1},reader=r,done=r::applyEdition)
    var fail by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var sourceMenu by remember(index) {mutableStateOf(false)}
    var request by remember(index) {mutableStateOf<Pair<ReadingSource,String>?>(null)}
    var grant by remember(index) {mutableStateOf(false)}
    LaunchedEffect(index, retry) {
        if (index < 0) return@LaunchedEffect
        fail = "";request=null;grant=false
        try {
            val destination=r.position.takeIf {it.section==index}?:Pointer(index)
            val updated = Serials.page(r.context, r.book, index)
            r.book = updated
            r.chapters = updated.pages.mapIndexed { i, leaf -> Chapter(i, leaf.title) }
            r.count = updated.pages.size
            r.pendingSection = -1
            if (updated.fixed) {
                r.version++
                r.jumping = destination
            } else if (r.error.isNotEmpty() || r.busy) {
                r.position = destination.copy(title=updated.pages[index].title)
                r.reload()
            } else r.jump(destination, track=index!=r.position.section)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            request=when(e){
                is StepApproval->e.site to ""
                is ExtraOrigin->e.site to e.origin
                else->null
            }
            fail = sourceError(e)
            r.busy = false
        }
    }
    if (index >= 0 && fail.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { r.pendingSection = -1 },
            title = { Text("这一节尚未缓存") },
            text = { Column {
                Text(fail)
                    if(request!=null)TextButton({grant=true}) {Text("查看所需权限")}
                    TextButton({sourceMenu=true}) {Text("当前书源与登录")}
                    TextButton({r.swap(index)}) {Text("只换这一章或整本换源")}
            } },
            confirmButton = { TextButton(onClick = { retry++ }) { Text("重试") } },
            dismissButton = {
                TextButton(
                    onClick = {
                        r.pendingSection = -1
                        r.page = ReaderSheet.CONTENTS
                    }
                ) {
                    Text("返回目录")
                }
            },
        )
    }
    if(index>=0 && sourceMenu)SerialSourceDesk(r.book,index){sourceMenu=false}
    if(index>=0 && grant)request?.let {(site,origin)->
        RulePermissionDialog(site,origin,{grant=false}) {approved->
            grant=false
            if(approved || (origin.isEmpty() && RuleAccess.granted(r.context,site)))retry++
        }
    }
    if (index >= 0 && fail.isEmpty()) {
        Box(
            Modifier.fillMaxSize().systemBarsPadding().padding(bottom = 46.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Row(
                Modifier.background(Navy, RoundedCornerShape(18.dp)).padding(horizontal = 17.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Foam)
                Spacer(Modifier.width(10.dp))
                Small("正在缓存", Color.White)
                TextButton(onClick = { r.pendingSection = -1 }) { Text("停止", color = Foam) }
            }
        }
    }
}

@Composable
internal fun SerialActions(v: Volume) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val rev by ReaderStore.rev.collectAsState()
    var sourceMenu by remember {mutableStateOf(false)}
    if(sourceMenu)SerialSourceDesk(v,null){sourceMenu=false}
    var cachePanel by remember {mutableStateOf(false)}
    if(cachePanel)CacheCenter(listOf(v),listOf(v),{cachePanel=false},1)
    var swapping by remember {mutableStateOf(false)}
    if(swapping)EditionPicker(v,v.page,{swapping=false}){swapping=false}
    var label by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(v, rev) { label = runCatching { Serials.status(c, v) }.getOrDefault("书源信息不完整") }
    fun go(task: suspend () -> String) {
        if (running) return
        running = true
        message = "正在处理…"
        job =
            scope.launch {
                try {
                    message = task()
                } catch (e: CancellationException) {
                    message = "已停止，完成的章节已保留"
                    throw e
                } catch (e: Exception) {
                    message = sourceError(e)
                } finally {
                    running = false
                }
            }
    }
    var export by remember {mutableStateOf(false)}
    if(export)ExportCenter(listOf(v)){export=false}
    PanelBox(color = SoftSea, pad = 15) {
        Strong("连载管理", 17, Tide)
        Small(label, Tide)
        if (running) TextButton(onClick = { job?.cancel() }) { Text("停止") }
        else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                TextButton({swapping=true}){Text("换源")}
                TextButton({sourceMenu=true}){Text("当前书源")}
                TextButton(onClick = { go { "新增 " + Serials.update(c, v.id) + " 章" } }) {
                    Text("查更新")
                }
                if(!v.secret)TextButton({cachePanel=true}){Text("缓存与清理")}
                else {
                    TextButton(onClick={ go { Serials.cache(c,v,10){message=it} } }){Text("缓存 10 章")}
                    TextButton(onClick={ go { Serials.cache(c,v,-1){message=it} } }){Text("缓存全本")}
                }
                TextButton(onClick = { export=true }) {
                    Text("导出")
                }
            }
        }
        if (message.isNotBlank()) Small(message, Tide, lines = 4)
    }
}

@Composable
private fun RowScope.CatalogAction(mark:Mark,label:String,enabled:Boolean=true,primary:Boolean=false,
    compact:Boolean=false,click:()->Unit) {
    val tint=when { !enabled->Quiet;primary->Tide;else->Print }
    Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
        .background(if(primary)SoftSea else Paper).clickable(enabled=enabled,role=Role.Button,onClick=click)
        .heightIn(min=48.dp).padding(horizontal=4.dp,vertical=5.dp),
        verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally)) {
        if(!compact)Glyph(mark,if(enabled)Tide else Quiet,19.dp)
        Strong(label,if(compact)14 else 16,tint,lines=2)
    }
}

/** Expose source actions at the point of use. No fetch on opening this menu. */
@Composable
internal fun SerialTools(r:ReadingSession,inDirectory:Boolean) {
    val scope=rememberCoroutineScope()
    var origin by remember {mutableStateOf(false)}
    var journal by remember {mutableStateOf(false)}
    var job by remember {mutableStateOf<Job?>(null)}
    var prompt by remember {mutableStateOf<Pair<ReadingSource,String>?>(null)}
    var note by remember {mutableStateOf("")}
    var issue by remember {mutableStateOf(false)}
    fun check() {
        if(job!=null)return
        r.auto=false
        r.persist(false)
        val id=r.book.id
        issue=false
        note=""
        val task=scope.launch(start=CoroutineStart.LAZY) {
            try {
                val count=Serials.update(r.context,id)
                val latest=withContext(Dispatchers.IO) { ReaderStore.load(r.context,id) }
                r.applyDirectory(latest)
                note=if(count==0)"已是最新目录" else "新增 "+count+" 章"
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                issue=true
                note=sourceError(e)
                prompt=when(e) {
                    is StepApproval->e.site to ""
                    is ExtraOrigin->e.site to e.origin
                    else->null
                }
            } finally {job=null}
        }
        job=task
        task.start()
    }
    if(origin)SerialSourceDesk(r.book,r.position.section){origin=false}
    if(journal)ReadingJournalDesk({journal=false},book=r.book.id,initial=ReadingStep.TOC.label)
    prompt?.let {(site,host)->
        RulePermissionDialog(site,host,{prompt=null}) {approved->
            prompt=null
            if(approved || (host.isEmpty() && RuleAccess.granted(r.context,site)))check()
        }
    }
    Column(Modifier.fillMaxWidth().padding(top=if(inDirectory)6.dp else 0.dp),
        verticalArrangement=Arrangement.spacedBy(7.dp)) {
        if(!inDirectory)Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            CatalogAction(Mark.LIBRARY,"当前书源",job==null){r.auto=false;origin=true}
            CatalogAction(Mark.SEARCH,"换源",job==null,primary=true){r.swap()}
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            if(inDirectory)CatalogAction(Mark.LIBRARY,"当前书源",job==null,compact=true){r.auto=false;origin=true}
            if(job==null)CatalogAction(Mark.REFRESH,"更新目录",compact=inDirectory,click=::check)
            else CatalogAction(Mark.CLOSE,"停止",primary=true,compact=inDirectory){job?.cancel()}
            CatalogAction(Mark.NOTE,"目录日志",compact=inDirectory){journal=true}
        }
        if(job!=null)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(!inDirectory && r.editions.status.isNotBlank()) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Small(r.editions.status,Tide,Modifier.weight(1f),lines=2)
                if(r.editions.running)TextButton({r.editions.stop()}){Text("停止搜索")}
                TextButton({r.swap()},enabled=job==null){Text("查看版本")}
            }
        }
        if(note.isNotBlank())Small(note,if(issue)Copper else Tide,lines=2)
    }
}
