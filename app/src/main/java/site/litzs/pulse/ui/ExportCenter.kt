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

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@Composable
internal fun ExportCenter(books:List<Volume>,close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val selected=remember {books.distinctBy {it.id}}
    val modes=remember {ReadingExport.allowed(selected)}
    val secret=selected.any {it.secret}
    var accepted by remember {mutableStateOf(!secret)}
    var journal by remember {mutableStateOf(false)}
    if(accepted && journal)ReadingJournalDesk({journal=false},public=selected.map {it.id}.toSet(),initial=LibraryOperation.EXPORT.label)
    var options by remember {mutableStateOf(BookOutputOptions(if(modes.contains(BookOutput.TEXT) &&
        selected.any {it.online})BookOutput.TEXT else BookOutput.ORIGINAL))}
    var parallel by remember {mutableStateOf(false)}
    var start by remember {mutableStateOf("1")}
    var finish by remember {mutableStateOf("")}
    var preview by remember {mutableStateOf<List<ExportEntry>?>(null)}
    var active by remember {mutableStateOf<Job?>(null)}
    var status by remember {mutableStateOf("")}
    var error by remember {mutableStateOf("")}
    var remote by remember {mutableStateOf(false)}
    var server by remember {mutableStateOf<DavTarget?>(null)}
    var folder by remember {mutableStateOf<Uri?>(null)}
    var rules by remember {mutableStateOf<List<ReadingSource>?>(null)}
    var report by remember {mutableStateOf<List<Pair<String,String>>>(emptyList())}
    val busy=active!=null
    val entries=preview
    val dest=server
    val tree=folder
    val target=dest?.label?:tree?.let {runCatching {android.provider.DocumentsContract.getTreeDocumentId(it)
        .substringAfterLast(':').ifBlank {"所选目录"}}.getOrDefault("所选目录")}?:if(selected.size==1)"下一步选文件位置" else "选择一个目标文件夹"
    fun run(task:suspend ()->Unit) {
        if(active!=null)return
        status="";error=""
        val job=scope.launch(start=CoroutineStart.LAZY) {
            try{task()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=sourceError(e)}
            finally{active=null}
        }
        active=job;job.start()
    }
    fun up() {
        when {
            busy->{active?.cancel();status="已停止，完成的文件保留"}
            entries!=null->{preview=null;report=emptyList();status="";error=""}
            else->close()
        }
    }
    fun deliver(uri:Uri?=null) {
        val rows=entries?:return
        val config=options
        run {
            val limit=Semaphore(if(parallel && dest==null)2 else 1)
            var n=0
            val results=coroutineScope {
                rows.map {row->async {
                    limit.withPermit {
                        val result=try {
                            ReadingJournal.files(LibraryOperation.EXPORT,row.book.id){
                                val temp=ReadingExport.stage(c,row,config)
                                try {
                                    when {
                                        dest!=null->dest.bookcase.create(c,dest.folder,row.name,temp)
                                        tree!=null->ReadingExport.createIn(c,tree,row.name,temp)
                                        else->ReadingExport.save(c,temp,requireNotNull(uri))
                                    }
                                    ""
                                }finally{temp.delete()}
                            }
                        }catch(e:CancellationException){throw e}
                        catch(_:java.nio.charset.CharacterCodingException){"此编码无法表示部分字符，请改用 UTF-8"}
                        catch(e:Exception){sourceError(e)}
                        n++;status="已处理 "+n+" / "+rows.size
                        row.name to result
                    }
                }}.awaitAll()
            }
            report=results
            status="完成 "+results.count {it.second.isBlank()}+"  ·  失败 "+results.count {it.second.isNotBlank()}
        }
    }
    val file=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {uri->
        if(uri!=null)deliver(uri)
    }
    val directory=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->
        if(uri!=null){folder=uri;server=null}
    }
    LibrarySheet("导出书籍",::up,selected.singleOrNull()?.title?:"已选 "+selected.size+" 本") {
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(accepted && entries!=null)TextButton({journal=true}){Text("导出日志")}
        if(status.isNotEmpty())Small(status,Tide,lines=3)
        if(error.isNotBlank())Notice(error,true)
        if(!accepted) {
            Notice("这里包含私密书。导出的文件不受书架锁保护，任何能够访问该位置的人都可查看内容。",true)
            Button({accepted=true}){Text("我了解，继续导出")}
        }else if(entries==null) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Strong("内容与格式",17,Tide,Modifier.weight(1f))
                    TextButton({journal=true}){Text("导出日志")}
                }
                Options(modes.map {it.label},modes.indexOf(options.type).coerceAtLeast(0)){i->
                    options=options.copy(type=modes[i]);error=""
                }
                if(options.type!=BookOutput.ORIGINAL) {
                    Row(horizontalArrangement=Arrangement.spacedBy(9.dp)){
                        OutlinedTextField(start,{start=it.filter(Char::isDigit).take(5)},Modifier.weight(1f),
                            label={Text("从第几"+if(options.images)"页" else "章")},singleLine=true)
                        OutlinedTextField(finish,{finish=it.filter(Char::isDigit).take(5)},Modifier.weight(1f),
                            label={Text("到 · 留空至最后")},singleLine=true)
                    }
                }
                when{
                    options.text->{
                        if(options.type!=BookOutput.EPUB)Options(ReadingExport.encodings,
                            ReadingExport.encodings.indexOf(options.charset)){options=options.copy(charset=ReadingExport.encodings[it])}
                        else Small("生成可跳转目录的 UTF-8 文字版。保留原书插图与版式请选「保留原格式」。",lines=3)
                        BookSwitch("写入章名",options.headings){options=options.copy(headings=it)}
                        BookSwitch("应用正文替换",options.clean,"按每本书的规则处理副本，原文不变"){options=options.copy(clean=it)}
                    }
                    options.images->Small("按原始页码打包图片，不缩放、不重新压缩。")
                    options.type==BookOutput.ORIGINAL->Small("本地书保留原文件。连载生成整本 TXT，图漫生成 CBZ，缺章会先提示。",lines=4)
                    else->Small("包含已保存的选文和批注，分享前请确认内容。",lines=3)
                }
                OutlinedTextField(options.title,{options=options.copy(title=it.take(100))},Modifier.fillMaxWidth(),shape=Corners,
                    label={Text("文件名 · 支持 {书名} 和 {作者}")},singleLine=true,placeholder={Text("{书名}")})
                Strong("保存到",17,Tide)
                Small(target,lines=3)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())){
                    TextButton({directory.launch(null)}){Text("本地文件夹")}
                    TextButton({remote=true}){Text("WebDAV")}
                    if(selected.size==1 && (tree!=null || dest!=null))TextButton({folder=null;server=null}){Text("单独选文件")}
                }
                if(selected.size>1 && dest==null)BookSwitch("同时处理两本",parallel,"手机空间有限时建议顺序导出。"){parallel=it}
                if(selected.any {it.online && !it.secret})Shortcut(Mark.CLOUD,"导出用到的书源","单独预览已脱敏的规则，不随书输出") {
                    run {val sites=ReadingExport.used(c,selected)
                        if(sites.isEmpty())error="没有仍在本机的已用书源" else rules=sites}
                }
                Small("请仅导出你有权保存的内容。生成的文件未加密。",lines=2)
            }
            Button({
                run {
                    val whole=options.type==BookOutput.ORIGINAL
                    val cfg=options.copy(start=if(whole)1 else start.toIntOrNull()?:0,
                        finish=if(whole)null else finish.toIntOrNull(),headings=whole || options.headings,clean=!whole && options.clean,
                        charset=if(whole || options.type==BookOutput.EPUB)"UTF-8" else options.charset)
                    val plan=ReadingExport.plan(c,selected,cfg)
                    options=cfg;preview=plan;report=emptyList()
                }
            },enabled=!busy && selected.isNotEmpty(),modifier=Modifier.fillMaxWidth()){Text("预览导出清单")}
        }else {
            PanelBox(color=SoftSea,pad=13) {
                Strong(options.type.label+"  ·  "+entries.size+" 份",17,Tide)
                Small(target,lines=3)
                if(options.text)Small(options.charset+"  ·  "+(if(options.headings)"含章名" else "不含章名")+"  ·  "+
                    if(options.clean)"应用替换" else "原文")
                if(dest!=null)Small("将发送未加密文件到这个目录，不覆盖已有同名文件。",Copper,lines=2)
            }
            if(selected.size>1 && dest==null && tree==null)Small("请选择目标文件夹",Copper)
            val results=remember(report){report.toMap()}
            LazyColumn(Modifier.weight(1f)) {
                items(entries,key={it.book.id}){row->
                    Column(Modifier.fillMaxWidth().padding(vertical=9.dp)) {
                        Strong(row.name,16,lines=2)
                        if(row.problem.isNotBlank())Small(row.problem,Copper)
                        else Small(row.book.kind+"  ·  "+(row.range.first+1)+" – "+(row.range.last+1))
                        results[row.name]?.let {Small(it.ifBlank {"已保存"},if(it.isBlank())Tide else Copper,lines=4)}
                    }
                }
            }
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                TextButton(::up){Text(if(busy)"停止" else "调整")}
                if(dest==null && tree==null && selected.size>1)Button({directory.launch(null)}){Text("选择文件夹")}
                else if(report.isEmpty())Button({
                    if(tree==null && dest==null)file.launch(entries.single().name) else deliver()
                },enabled=!busy && entries.none {it.problem.isNotBlank()}){Text(if(dest==null)"开始导出" else "确认上传")}
                else Button(close){Text("完成")}
            }
        }
    }
    if(remote)RemoteLibraryDesk({remote=false},choose={server=it;folder=null;remote=false})
    rules?.let {data->SourceFilePreview(data,{rules=null}){rules=null;status=it}}
}
