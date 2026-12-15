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

import okhttp3.HttpUrl

internal class DavTarget(val bookcase:DavLibrary,val folder:HttpUrl) {
    val label get()=bookcase.name+"  /  "+folder.pathSegments.drop(bookcase.base.pathSegments.size-1)
        .filter {it.isNotEmpty()}.joinToString(" / ").ifBlank {"根目录"}
}

@Composable
internal fun RemoteLibraryDesk(close:()->Unit,choose:((DavTarget)->Unit)?=null,goShelf:(()->Unit)?=null) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var journal by remember {mutableStateOf(false)}
    if(journal)ReadingJournalDesk({journal=false},initial=LibraryOperation.DAV.label)
    var saved by remember {mutableStateOf(emptyList<DavLibrary>())}
    var ready by remember {mutableStateOf(false)}
    var editor by remember {mutableStateOf(false)}
    var current by remember {mutableStateOf<DavLibrary?>(null)}
    var name by remember {mutableStateOf("")}
    var address by remember {mutableStateOf("")}
    var user by remember {mutableStateOf("")}
    var secret by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf<Job?>(null)}
    var message by remember {mutableStateOf("")}
    var error by remember {mutableStateOf("")}
    var path by remember {mutableStateOf(emptyList<HttpUrl>())}
    var listing by remember {mutableStateOf(emptyList<DavFile>())}
    var selected by remember {mutableStateOf(setOf<HttpUrl>())}
    var q by remember {mutableStateOf("")}
    var order by remember {mutableIntStateOf(0)}
    var removing by remember {mutableStateOf<DavLibrary?>(null)}
    var help by remember {mutableStateOf(false)}
    val active=current
    val folder=path.lastOrNull()
    val free=busy==null
    val state=rememberLazyListState()
    val rows=remember(listing,order,q,choose!=null) {
        val sort:Comparator<DavFile> = when(order){
            1->compareByDescending<DavFile> {it.modified}
            2->compareByDescending<DavFile> {it.bytes}
            else->compareBy<DavFile> {ReaderStore.natural(it.name)}
        }
        listing.filter {(it.folder || choose==null) && it.name.contains(q.trim(),true)}
            .sortedWith(compareByDescending<DavFile>{it.folder}.then(sort))
    }
    fun clear(){secret="";user="";name="";address=""}
    fun begin(d:DavLibrary?){
        clear();message="";error="";current=d
        if(d!=null){name=d.name;address=d.base.toString();user=d.user}
        editor=true
    }
    fun work(task:suspend ()->Unit) {
        if(!free)return
        error="";message=""
        val job=scope.launch(start=CoroutineStart.LAZY){
            try{task()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=sourceError(e)}
            finally{busy=null}
        }
        busy=job;job.start()
    }
    suspend fun read(d:DavLibrary,next:List<HttpUrl>,save:Boolean=false) {
        val files=ReadingJournal.files(LibraryOperation.DAV){d.list(c,next.last())}
        if(save) {
            saved=withContext(Dispatchers.IO){DavLibrary.store(c,d);DavLibrary.saved(c)}
            editor=false;clear()
        }
        listing=files;path=next;current=d;selected=emptySet();q="";state.requestScrollToItem(0)
    }
    fun up(){
        when {
            busy!=null->busy?.cancel()
            editor->{editor=false;clear();current=null;message="";error=""}
            active!=null && path.size>1->work {read(active,path.dropLast(1))}
            active!=null->{current=null;listing=emptyList();path=emptyList();message="";error="";selected=emptySet()}
            else->close()
        }
    }
    LaunchedEffect(Unit) {
        try {saved=withContext(Dispatchers.IO){DavLibrary.saved(c)};if(saved.isEmpty())begin(null)}
        catch(e:CancellationException){throw e}
        catch(_:Exception){error="无法读取已保存连接，原设置未被覆盖"}
        finally{ready=true}
    }
    LibrarySheet(if(editor)"WebDAV 连接" else if(folder!=null)active?.name.orEmpty() else "远程书库",::up,
        if(choose!=null)"选择导出目录" else "WebDAV  ·  保留服务器上的原件") {
        if(!ready || !free)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(message.isNotBlank())Notice(message)
        if(error.isNotBlank())Notice(error,true)
        if(!free)TextButton({busy?.cancel()}){Text("停止")}
        if(editor) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name,{name=it.take(72)},Modifier.fillMaxWidth(),shape=Corners,singleLine=true,label={Text("书库名称")},enabled=free)
                OutlinedTextField(address,{address=it.take(2048)},Modifier.fillMaxWidth(),shape=Corners,label={Text("HTTPS 目录地址")},
                    placeholder={Text("https://books.example.org/dav/")},maxLines=3,enabled=free)
                OutlinedTextField(user,{user=it.take(160)},Modifier.fillMaxWidth(),shape=Corners,singleLine=true,label={Text("账号 · 可选")},enabled=free)
                PasswordField(secret,if(active?.protected==true)"留空沿用原密码" else "应用专用密码 · 可选",free){secret=it.take(2048)}
                Small("使用书库提供的 WebDAV 目录地址。仅接受 HTTPS，不跟随跳转。验证成功才加密保存在本机。",lines=4)
                Button({
                    work {
                        val d=active?.edit(name.trim(),address,user,secret,secret.isEmpty() && active.protected && user.isNotBlank())
                            ?:DavLibrary(name.trim(),address,user,secret)
                        read(d,listOf(d.base),true)
                    }
                },enabled=free && name.isNotBlank() && address.isNotBlank(),modifier=Modifier.fillMaxWidth()){Text("验证并打开")}
                Row {
                    TextButton({help=true}){Text("使用说明")}
                    TextButton({journal=true}){Text("连接日志")}
                }
            }
        }else if(active==null || folder==null) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                Button({begin(null)},enabled=free){Text("添加连接")}
                TextButton({help=true}){Text("使用说明")}
                TextButton({journal=true}){Text("连接日志")}
            }
            LazyColumn(Modifier.weight(1f)) {
                items(saved,key={it.id}){d->
                    Row(Modifier.fillMaxWidth().clickable(enabled=free){work{read(d,listOf(d.base))}}.padding(vertical=10.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)){Strong(d.name);Small(d.base.host)}
                        IconButton({begin(d)},enabled=free){Glyph(Mark.EDIT,Tide,20.dp,"编辑连接")}
                        IconButton({removing=d},enabled=free){Glyph(Mark.CLOSE,Copper,19.dp,"移除连接")}
                    }
                }
            }
        }else{
            Row(verticalAlignment=Alignment.CenterVertically) {
                IconButton(::up,enabled=free){Glyph(Mark.BACK,Tide,19.dp,"返回上一级目录")}
                Small(DavTarget(active,folder).label,Tide,Modifier.weight(1f))
                IconButton({journal=true}){Glyph(Mark.NOTE,Tide,19.dp,"连接日志")}
                IconButton({work{read(active,path)}},enabled=free){Glyph(Mark.REFRESH,Tide,19.dp,"刷新目录")}
                TextButton({current=null;path=emptyList();listing=emptyList();selected=emptySet();error="";message=""},enabled=free){Text("连接")}
            }
            OutlinedTextField(q,{q=it.take(120)},Modifier.fillMaxWidth(),singleLine=true,shape=Corners,placeholder={Text("筛选当前目录")})
            Options(listOf("文件名","最近修改","文件大小"),order){order=it}
            if(rows.isEmpty())Small(if(choose!=null)"当前目录下没有其他文件夹。" else "没有匹配文件，可刷新或返回上一级。")
            LazyColumn(Modifier.weight(1f),state=state) {
                items(rows,key={it.url.toString()}) {entry->
                    fun select(){
                        if(entry.folder)work {read(active,path+entry.url)}
                        else selected=if(entry.url in selected)selected-entry.url else selected+entry.url
                    }
                    Row(Modifier.fillMaxWidth().clickable(enabled=free){select()}.padding(vertical=6.dp),
                        horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                        Glyph(if(entry.folder)Mark.FOLDER else Mark.READ,Tide,19.dp)
                        Column(Modifier.weight(1f)){
                            Strong(entry.name,15,lines=2)
                            val detail=buildList {
                                if(entry.bytes>0)add(android.text.format.Formatter.formatShortFileSize(c,entry.bytes))
                                if(entry.modified>0)add(Instant.ofEpochMilli(entry.modified).atZone(ZoneId.systemDefault()).toLocalDate().toString())
                            }
                            if(detail.isNotEmpty())Small(detail.joinToString(" · "))
                        }
                        if(entry.folder)Glyph(Mark.NEXT,Quiet,18.dp)
                        else Checkbox(entry.url in selected,{select()},enabled=free)
                    }
                }
            }
            if(choose!=null)Button({choose(DavTarget(active,folder))},enabled=free,modifier=Modifier.fillMaxWidth()){Text("选用此目录")}
            else Row(verticalAlignment=Alignment.CenterVertically) {
                TextButton({selected=if(selected.isEmpty())rows.filterNot {it.folder}.map {it.url}.toSet() else emptySet()},enabled=free){
                    Text(if(selected.isEmpty())"全选结果" else "全不选")
                }
                if(goShelf!=null)TextButton(goShelf,enabled=free){Text("回书架")}
                Spacer(Modifier.weight(1f))
                Button({work {
                    val entries=listing.filter {it.url in selected}
                    var imported=0;var repeated=0;var failed=0
                    for((i,entry) in entries.withIndex()) {
                        message="下载 "+(i+1)+" / "+entries.size
                        try {
                            if(ReadingJournal.files(LibraryOperation.DAV){active.download(c,entry)}.startsWith("已在书架"))repeated++ else imported++
                            selected=selected-entry.url
                        }catch(e:CancellationException){throw e}
                        catch(e:Exception){failed++;error=sourceError(e)}
                    }
                    message="导入 "+imported+"  ·  重复 "+repeated+"  ·  失败 "+failed
                }},enabled=free && selected.isNotEmpty()){Text("导入 "+selected.size+" 本")}
            }
        }
    }
    if(help)AlertDialog(onDismissRequest={help=false},title={Text("连接自己的书库")},
        text={Text("在 NAS 或云盘启用 WebDAV，获取 HTTPS 目录地址并创建专用账号。浏览和导入只需要读取权限。导出到书库需额外允许写入，Litz 不会发出删除请求。OPDS 仍在「添加书源」里。")},
        confirmButton={TextButton({help=false}){Text("知道了")}})
    removing?.let {d->AlertDialog(onDismissRequest={removing=null},title={Text("移除这个连接？")},
        text={Text("只删除本机保存的账号和地址，不移除已导入的书或远端文件。")},
        confirmButton={TextButton({removing=null;work {saved=withContext(Dispatchers.IO){DavLibrary.store(c,d,true);DavLibrary.saved(c)}}}){Text("移除")}},
        dismissButton={TextButton({removing=null}){Text("取消")}})}
}
