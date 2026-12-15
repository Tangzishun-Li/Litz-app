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

import site.litzs.pulse.reader.BookFiles.readLimited

internal suspend fun writeBookText(c:android.content.Context,target:Uri,text:String)=withContext(Dispatchers.IO) {
    requireNotNull(c.contentResolver.openOutputStream(target,"wt")).bufferedWriter().use {it.write(text)}
}

@Composable
internal fun SourceFilePreview(sites:List<ReadingSource>,close:()->Unit,done:(String)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var busy by remember {mutableStateOf(false)}
    var show by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    val result by produceState<SourcePackage?>(null,sites){
        try {value=withContext(Dispatchers.IO){SharedBooks.sources(sites)}}
        catch(e:CancellationException){throw e}
        catch(_:Exception){error="无法整理所选的书源，未输出任何文件"}
    }
    val data=result
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {uri->
        if(uri!=null && data!=null)scope.launch {
            busy=true
            try {writeBookText(c,uri,data.data);done("已导出 "+data.accepted+" 个脱敏书源")}
            catch(e:CancellationException){throw e}
            catch(_:Exception){error="无法保存，请重新选择可写位置"}
            finally{busy=false}
        }
    }
    LibrarySheet("导出书源",close,"只生成可分享的规则副本") {
        if(error.isNotBlank())Notice(error,true)
        if((data==null && error.isBlank()) || busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(data!=null) {
            PanelBox(color=SoftSea,pad=15) {
                Strong("可导出 "+data.accepted+" 个",18,Tide)
                Small("清理字段 "+data.stripped+" 个书源  ·  跳过 "+data.skipped+" 个")
                Small("不导出请求头、登录、脚本权限或变量。依赖私有字段的规则可能无法独立工作。导出前请核对站点名称与地址。",lines=5)
            }
            Row {
                Button({export.launch("Litz-分享书源.json")},enabled=data.accepted>0 && !busy){Text("保存 JSON")}
                TextButton({show=!show}){Text(if(show)"收起预览" else "预览文件")}
            }
            if(show && data.accepted>0) {
                SourceShareRow(data){error=it}
                val lines=remember(data){data.data.lines()}
                LazyColumn(Modifier.weight(1f)) {items(lines){line->Small(line,Print,lines=15)}}
            }
        }
    }
}

@Composable
internal fun BookListDesk(books:List<Volume>,initial:List<Volume>,close:()->Unit,open:(Volume)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var tab by remember {mutableIntStateOf(0)}
    var raw by remember {mutableStateOf("")}
    var found by remember {mutableStateOf<BookChecklist?>(null)}
    var selected by remember {mutableStateOf(initial.filterNot {it.secret}.map {it.id}.toSet())}
    var filter by remember {mutableStateOf("")}
    var pending by remember {mutableStateOf<BookCard?>(null)}
    var progress by remember {mutableStateOf(false)}
    var issue by remember {mutableStateOf("")}
    var note by remember {mutableStateOf("")}
    var content by remember {mutableStateOf("")}
    var mode by remember {mutableIntStateOf(0)}
    var target by remember {mutableStateOf<BookCard?>(null)}
    val visible=remember(books){books.filterNot {it.secret || it.archived}}
    val index=remember(visible){visible.groupBy {it.title.searchText()}}
    val favorites=remember(visible){visible.filter {it.favorite}.mapTo(hashSetOf()){it.id}}
    val range=remember {SearchMemory(c).pinned}
    val label by produceState("当前搜索范围",range){
        value=withContext(Dispatchers.IO) {
            val table=SourceIndex(Sources.list(c),c)
            (range?:SearchScope.default(table)).title(table)
        }
    }
    fun work(block:suspend ()->Unit) {
        if(progress)return
        progress=true;issue="";note=""
        scope.launch {
            try{block()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){issue=sourceError(e)}
            finally{progress=false}
        }
    }
    val load=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)work {found=SharedBooks.from(c,file=uri);filter="";mode=0}
    }
    val save=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
        if(uri!=null && content.isNotBlank())work {writeBookText(c,uri,content);note="书单已保存";content=""}
    }
    val current=found
    fun up(){when {content.isNotBlank()->content="";tab==0 && current!=null->{found=null;filter=""};else->close()}}
    LibrarySheet("书单互通",::up,"兼容「阅读」的书名、作者、简介三字段") {
        Options(listOf("导入书单","导出书单"),tab){if(!progress){tab=it;filter="";issue="";note="";content=""}}
        if(progress)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(issue.isNotBlank())Notice(issue,true)
        if(note.isNotBlank())Notice(note)
        if(tab==0 && current==null) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Small("粘贴 JSON、书单网址，或打开文件。先在手机上比对，选择「找版本」才向选定书源发送书名。",lines=4)
                OutlinedTextField(raw,{raw=it.take(256*1024)},Modifier.fillMaxWidth(),shape=Corners,
                    minLines=3,maxLines=6,label={Text("书单地址或 JSON")})
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button({work {found=SharedBooks.from(c,raw);mode=0;raw=""}},enabled=!progress && raw.isNotBlank()){Text("预览书单")}
                    OutlinedButton({load.launch(arrayOf("*/*"))},enabled=!progress){Text("打开文件")}
                }
                Small("完整备份和书单分开管理。书单不会覆盖原书、账号、分组或阅读进度。",lines=3)
            }
        }else if(tab==0 && current!=null) {
            val rows=remember(index,current,filter,mode){
                val q=filter.searchText()
                current.books.map {row->
                    val same=index[row.name.searchText()].orEmpty()
                    val local=same.filter {it.author.searchText()==row.author.searchText() && row.author.isNotBlank()}.singleOrNull()
                    Triple(row,local,when {
                        local!=null->"已在书架"
                        row.author.isBlank()->"无作者 · 待确认"
                        same.isNotEmpty()->"同名 · 待确认"
                        else->"未入架"
                    })
                }.filter {(r,v,_)->(mode==0 || (v==null)==(mode==1)) &&
                    (q.isBlank() || r.key.contains(q))}
            }
            Small("原始 "+current.total+"  ·  重复 "+current.duplicates+"  ·  无效 "+current.invalid+"  ·  显示 "+rows.size,Tide)
            Small("找版本范围  ·  "+label,lines=1)
            Options(listOf("全部","未入架","已在书架"),mode){mode=it}
            OutlinedTextField(filter,{filter=it.take(100)},Modifier.fillMaxWidth(),placeholder={Text("筛选书名或作者")},singleLine=true,shape=Corners)
            LazyColumn(Modifier.weight(1f)) {
                items(rows,key={it.first.key}) { (row,local,state) ->
                    Row(Modifier.fillMaxWidth().clickable {target=row}.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Strong(row.name,16,lines=2)
                            Small(row.author.ifBlank {"未知作者"}+"  ·  "+state,if(local!=null)Tide else Quiet)
                            if(row.intro.isNotBlank())Small(row.intro,lines=1)
                        }
                        TextButton({if(local!=null)open(local) else pending=row}){Text(if(local==null)"找版本" else "继续读")}
                    }
                }
            }
        }else if(content.isNotBlank()) {
            val lines=remember(content){content.lines()}
            Strong("预览书单",17,Tide)
            Small("只含书名、作者和简介。请核对后保存。",lines=3)
            LazyColumn(Modifier.weight(1f)){items(lines){Small(it,Print,lines=10)}}
            Row {TextButton({content=""}){Text("返回选择")};Button({save.launch("books.json")},enabled=!progress){Text("保存书单")}}
        }else {
            val rows=remember(visible,filter){visible.filter {(it.title+" "+it.author).contains(filter.trim(),true)}}
            OutlinedTextField(filter,{filter=it.take(100)},Modifier.fillMaxWidth(),placeholder={Text("筛选书名或作者")},singleLine=true,shape=Corners)
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                Button({work {content=withContext(Dispatchers.IO){SharedBooks.export(visible.filter {it.id in selected}.map(SharedBooks::card))}}},
                    enabled=selected.isNotEmpty() && !progress){Text("预览 "+selected.size+" 本")}
                TextButton({selected=selected+rows.map {it.id}}){Text("全选结果")}
                TextButton({selected=favorites}){Text("只选收藏")}
                TextButton({selected=emptySet()}){Text("全不选")}
            }
            Small("私密和下架书籍不参与公开书单。")
            LazyColumn(Modifier.weight(1f)) {
                items(rows,key={it.id}) {v->
                    fun toggle(){selected=if(v.id in selected)selected-v.id else selected+v.id}
                    Row(Modifier.fillMaxWidth().clickable {toggle()},verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(v.id in selected,{toggle()})
                        Column {Strong(v.title,16); Small(v.author)}
                    }
                }
            }
        }
    }
    target?.let {row->AlertDialog(onDismissRequest={target=null},title={Text(row.name)},
        text={Column(Modifier.verticalScroll(rememberScrollState())) {Strong(row.author.ifBlank {"未标注作者"});Text(row.intro)}},
        confirmButton={TextButton({target=null;pending=row}){Text("查找版本")}},dismissButton={TextButton({target=null}){Text("关闭")}})}
    pending?.let {row->OnlineLibrary(false,{pending=null},open,term=row.name,fromList=row)}
}

@Composable
internal fun DetailLinksDesk(close:()->Unit,open:(Volume)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var addresses by remember {mutableStateOf("")}
    var reviews by remember {mutableStateOf(emptyList<LinkReview>())}
    var loading by remember {mutableStateOf<Job?>(null)}
    var issue by remember {mutableStateOf("")}
    var filter by remember {mutableStateOf("")}
    val choices=remember {mutableStateMapOf<Int,ReadingSource>()}
    var selecting by remember {mutableIntStateOf(-1)}
    var permission by remember {mutableStateOf<Pair<ReadingSource,String>?>(null)}
    var retry by remember {mutableIntStateOf(-1)}
    var direct by remember {mutableStateOf<SearchEdition?>(null)}
    val sources by produceState(emptyList<ReadingSource>()) {
        value=withContext(Dispatchers.IO){Sources.list(c).filter {it.mode=="legado" && it.enabled}}
    }
    fun work(i:Int=-1,block:suspend ()->Unit) {
        if(loading!=null)return
        issue=""
        val pendingJob=scope.launch(start=CoroutineStart.LAZY) {
            try{block()}
            catch(e:CancellationException){throw e}
            catch(e:ExtraOrigin){permission=e.site to e.origin;retry=i}
            catch(e:StepApproval){permission=e.site to "";retry=i}
            catch(e:Exception){issue=(if(i>=0)"第 "+(i+1)+" 条  ·  " else "")+sourceError(e)}
            finally{loading=null}
        }
        loading=pendingJob
        pendingJob.start()
    }
    fun inspect(i:Int) {
        val row=reviews[i]
        val site=choices[i]?:row.matched.singleOrNull()
        if(site==null){selecting=i;return}
        work(i) {
            val profile=WebRules.details(c,site,row.address)
            direct=SearchEdition(site,profile.hit)
        }
    }
    fun up(){
        when {loading?.isActive==true->loading?.cancel()
            reviews.isNotEmpty()->{reviews=emptyList();choices.clear();issue="";selecting=-1;filter=""}
            else->close()}
    }
    LibrarySheet("从详情地址添加",::up,"每行一个网址，逐条确认书源") {
        if(issue.isNotEmpty())Notice(issue,true)
        if(loading!=null)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(reviews.isEmpty()) {
            OutlinedTextField(addresses,{addresses=it.take(512*1024)},Modifier.fillMaxWidth(),
                minLines=4,maxLines=7,label={Text("书籍详情页网址")},shape=Corners)
            Small("先按已启用的书源和站点在手机上匹配。点「查看」时才访问原地址，之后可以试读或加入分组。",lines=4)
            Button({work {reviews=withContext(Dispatchers.IO){SharedBooks.previewLinks(addresses,sources)}}},
                enabled=addresses.isNotBlank() && loading==null){Text("匹配书源")}
        }else{
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    Small("共 "+reviews.size+" 条  ·  已匹配 "+reviews.indices.count {it in choices || reviews[it].matched.size==1}+
                        "  ·  重复或无效 "+reviews.count {it.problem.isNotBlank()},Tide,lines=3)
                }
                TextButton({up()},enabled=loading==null){Text("修改地址")}
            }
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                itemsIndexed(reviews) {i,row->
                    val site=choices[i]?:row.matched.singleOrNull()
                    PanelBox(color=Panel,pad=12) {
                        Strong((i+1).toString()+"   "+row.host.ifBlank {"未识别地址"})
                        Small(SharedBooks.shareLink(row.address).ifBlank {"含私人参数，预览已隐藏"},lines=2)
                        if(row.problem.isNotEmpty())Small(row.problem,Copper)
                        else {
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).clickable {selecting=i;filter=""}) {
                                    Strong(site?.name?:if(row.matched.isEmpty())"未匹配，选择书源" else "可选 "+row.matched.size+" 个书源",15,Tide)
                                    Small("点此更换书源")
                                }
                                TextButton({inspect(i)},enabled=loading==null){Text(if(site==null)"选择" else "查看")}
                            }
                        }
                    }
                }
            }
        }
    }
    if(selecting in reviews.indices) {
        val row=reviews[selecting]
        val pool=remember(row,sources,filter){
            (row.matched+sources).distinctBy {it.id}.filter {it.matchesQuery(filter.trim())}
        }
        LibrarySheet("选择书源",{selecting=-1},row.host) {
            OutlinedTextField(filter,{filter=it.take(80)},Modifier.fillMaxWidth(),singleLine=true,placeholder={Text("筛选书源或站点")})
            if(pool.isEmpty())Small("没有匹配的启用书源。可以先在书源管理里导入或启用。")
            LazyColumn(Modifier.weight(1f)) {
                items(pool,key={it.id}) {site->
                    Column(Modifier.fillMaxWidth().clickable {choices[selecting]=site;selecting=-1;filter=""}
                        .padding(vertical=10.dp)) {
                        Strong(site.name,16,if(site in row.matched)Tide else Print)
                        Small(site.host+"  ·  "+site.kind)
                    }
                }
            }
        }
    }
    permission?.let {(s,origin)->
        RulePermissionDialog(s,origin,{permission=null}) {approved->
            permission=null
            if(approved && retry in reviews.indices)inspect(retry)
        }
    }
    direct?.let {edition->OnlineLibrary(false,{direct=null},open,directBook=edition)}
}
