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
import androidx.compose.foundation.selection.toggleable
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
import kotlinx.coroutines.flow.collect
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

/** Keep list rows reachable in landscape and above the keyboard. */
@Composable
private fun EditionHeader(reserve:Dp,content:@Composable ColumnScope.(Boolean)->Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val limit=maxHeight-minOf(reserve,maxHeight*.65f)
        Column(Modifier.fillMaxWidth().heightIn(max=limit).verticalScroll(rememberScrollState())) {
            content(limit<150.dp)
        }
    }
}

@Composable
private fun SourceVoteButtons(label:String,score:Int,enabled:Boolean,change:(Int)->Unit) {
    Row(horizontalArrangement=Arrangement.spacedBy(2.dp)) {
        for(direction in listOf(1,-1)) {
            val on=score==direction
            val action=if(direction==1)"赞" else "踩"
            val color=if(direction==1)Tide else Copper
            val surface=if(direction==1)SoftSea else SoftOrange
            Box(Modifier.clip(RoundedCornerShape(13.dp)).background(if(on)surface else Quiet.copy(alpha=.06f))
                .semantics {contentDescription=(if(on)"撤回" else "")+action+" "+label}
                .toggleable(on,enabled=enabled,role=Role.Button){change(if(it)direction else 0)}
                .sizeIn(minWidth=44.dp,minHeight=44.dp).padding(horizontal=5.dp),contentAlignment=Alignment.Center) {
                Text((if(on)"已" else "")+action,color=if(on)color else Quiet,fontSize=14.sp,
                    fontWeight=if(on)FontWeight.Bold else FontWeight.Medium,maxLines=1)
            }
        }
    }
}

@Composable
internal fun EditionPicker(v:Volume,at:Int,close:()->Unit,initial:EditionPreview?=null,
                           reader:ReadingSession?=null,done:(Volume)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val lookup=reader?.editions?:remember(v.id){EditionLookup(c.applicationContext,scope,v.id)}
    var old by remember(v.id,at){mutableStateOf(initial?.old)}
    var sites by remember {mutableStateOf(emptyList<ReadingSource>())}
    var keyword by remember {mutableStateOf("")}
    var filter by lookup.filter
    var group by lookup.group
    var exactAuthor by lookup.sameAuthor
    val choices=lookup.choices
    val pages=lookup.pages
    var menu by remember {mutableStateOf<SearchEdition?>(null)}
    var current by remember {mutableStateOf(initial)}
    var loading by remember {mutableStateOf(if(initial==null)"读取原版目录" else "")}
    var note by remember {mutableStateOf("")}
    var job by remember {mutableStateOf<Job?>(null)}
    var saving by remember {mutableStateOf(false)}
    var confirm by remember {mutableStateOf("")}
    var selected by remember {mutableIntStateOf(initial?.suggested ?: -1)}
    var sample by remember {mutableStateOf("")}
    var prompt by remember {mutableStateOf<Pair<ReadingSource,String>?>(null)}
    var ratings by remember(c) { mutableStateOf(SourceRatings.read(c)) }
    // Keep the row under the user's finger stable until an explicit new search.
    var ranking by remember(c) { mutableStateOf(ratings) }
    fun rate(id:String,score:Int) {
        if(!SourceRatings.valid(id) || !Part.READER.enabled(c))return
        SourceRatings.set(c,id,score)
        ratings=if(score==0)ratings-id else ratings+(id to score)
    }
    LaunchedEffect(v.id,at) {
        if(initial!=null)return@LaunchedEffect
        try {
            val (info,available)=withContext(Dispatchers.IO) {
                val fresh=ReaderStore.load(c,v.id)
                require(Part.READER.enabled(c) && !fresh.archived && (!fresh.secret || PrivateShelf.unlocked.value)
                    && fresh.pages.getOrNull(at)?.src==v.pages[at].src){"目录或书架状态已变，请重新打开"}
                val original=Editions.details(c,fresh,at)
                original to Editions.available(c,original)
            }
            lookup.bind(info)
            old=info
            keyword=lookup.searched.ifBlank {info.title}
            sites=available
            if(sites.isEmpty())note="暂无启用的同类型书源，请先在书源管理检查搜索规则及授权"
        } catch(e:CancellationException){throw e}
        catch(e:Exception){lookup.clear();note=sourceError(e)}
        finally {loading=""}
    }
    fun work(message:String,commit:Boolean=false,block:suspend ()->Unit) {
        if(loading.isNotBlank())return
        lookup.stop("")
        note="";loading=message
        saving=commit
        if(commit)reader?.savingEdition=true
        val pendingJob=scope.launch(start=CoroutineStart.LAZY) {
            try {block()}
            catch(e:CancellationException){note="已停止，已找到的结果仍可选";throw e}
            catch(e:Exception){
                note=sourceError(e)
                prompt=when(e) {
                    is StepApproval->e.site to ""
                    is ExtraOrigin->e.site to e.origin
                    else->null
                }
            } finally {
                if(commit)reader?.savingEdition=false
                saving=false
                loading=""
                job=null
            }
        }
        job=pendingJob
        pendingJob.start()
    }
    fun back() {
        if(saving)return
        if(job!=null) {job?.cancel();return}
        if(current!=null && initial==null) {current=null;sample="";note="";selected=-1}
        else close()
    }
    val original=old
    val preview=current
    val priorities=remember(sites){sites.mapIndexed {i,site->site.id to i}.toMap()}
    val shown by produceState(emptyList<SearchEdition>(),exactAuthor,original,filter,priorities,group,ranking) {
        val query=filter.trim()
        val exact=exactAuthor
        val groupName=group
        val order=SourceRatings.rank(original,priorities,ranking)
        snapshotFlow {choices.toList()}.collect {snapshot->
            value=withContext(Dispatchers.Default) {
                snapshot.filter {item->
                    (groupName.isBlank() || groupName in item.site.groups) &&
                    (!exact || original==null || original.author.isBlank() || original.matches(item)) &&
                    (item.hit.title.contains(query,true) || item.hit.author.contains(query,true) || item.site.name.contains(query,true))
                }.sortedWith(order)
            }
            if(snapshot.size>200)delay(80)
        }
    }
    val listState=rememberLazyListState()
    fun find(input:List<ReadingSource>,reset:Boolean) {
        val base=original?:return
        if(loading.isNotBlank())return
        note=""
        if(reset) {
            ranking=ratings
            listState.requestScrollToItem(0)
        }
        lookup.find(base,input,keyword,reset)
    }
    LibrarySheet(if(preview==null)"切换书源" else "核对新目录",::back,v.title+" · "+v.pages[at].title) {
        if(note.isNotBlank())Small(note,Tide,lines=3)
        if(loading.isNotBlank())Row(verticalAlignment=Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(19.dp), strokeWidth=2.dp)
            Spacer(Modifier.width(10.dp));Small(loading,Tide,modifier=Modifier.weight(1f))
            if(job!=null && !saving)TextButton({job?.cancel()}){Text("停止")}
        }
        if(original==null)return@LibrarySheet
        if(preview==null) {
            val groups=remember(sites){sites.flatMap {it.groups}.distinct().sorted()}
            val searchSites=remember(group,sites){sites.filter {group.isEmpty() || group in it.groups}}
            val idle=loading.isBlank() && !lookup.running
            EditionHeader(104.dp) {
                if(SourceRatings.valid(original.chapterSite)) {
                    val name=original.overrideName.ifBlank { original.book.sourceName }.ifBlank { "未命名" }
                    Row(Modifier.fillMaxWidth().padding(bottom=6.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Strong("当前书源 · "+name,15)
                            Small("再点撤回，影响下次换源排序",lines=2)
                        }
                        SourceVoteButtons("当前书源 "+name,ratings[original.chapterSite] ?: 0,loading.isBlank()) {
                            rate(original.chapterSite,it)
                        }
                    }
                }
                Row(verticalAlignment=Alignment.CenterVertically) {
                    OutlinedTextField(keyword,{keyword=it.take(120)},Modifier.weight(1f),singleLine=true,
                        label={Text("用原书名搜索")},shape=RoundedCornerShape(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Button({find(searchSites,true)},enabled=loading.isBlank() && keyword.isNotBlank() && searchSites.isNotEmpty()){
                        Text(if(lookup.running)"重新找" else "找版本")
                    }
                }
                LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    item {EditionInterval(idle)}
                    if(original.author.isNotBlank()) item {
                        FilterChip(exactAuthor,{exactAuthor=!exactAuthor},label={Text("同作者")})
                    }
                    item {FilterChip(group=="",{group=""},label={Text("全部书源 · "+sites.size)})}
                    items(groups){g->FilterChip(g==group,{group=g},label={Text(g)})}
                }
                if(original.undoable || original.overrideName.isNotBlank())Row(Modifier.horizontalScroll(rememberScrollState())) {
                    if(original.overrideName.isNotBlank())TextButton({confirm="还原本章"},enabled=idle){Text("还原本章 · "+original.overrideName)}
                    if(original.undoable)TextButton({confirm="撤销整本换源"},enabled=idle){Text("撤销整本换源")}
                }
                if(lookup.running) {
                    LinearProgressIndicator(progress={lookup.completed.toFloat()/lookup.total.coerceAtLeast(1)},
                        modifier=Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Small(lookup.status,Tide,Modifier.weight(1f),lines=2)
                        TextButton({lookup.stop()}){Text("停止")}
                        if(reader!=null)FilledTonalButton({close()}){Text("继续阅读")}
                    }
                } else if(lookup.notice.isNotBlank())Small(lookup.notice,Tide,lines=2)
                if(idle && (lookup.total>0 || lookup.deferred.isNotEmpty())) {
                    val unfinished=lookup.started.filter {it.id !in pages}
                    val errors=pages.values.filter {it.problem.isNotEmpty()}
                    val next=pages.values.filter {it.problem.isBlank() && it.hasNext && (group.isBlank() || group in it.site.groups)}.map {it.site}
                    Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                        Small("显示 "+shown.size+" / "+choices.size+" 个版本",Tide)
                        errors.firstOrNull {it.origin.isNotBlank() || it.problem==Outcome.ACCESS.display}?.let {blocked->
                            TextButton({prompt=blocked.site to blocked.origin}){Text("查看所需权限")}
                        }
                        if(errors.isNotEmpty())TextButton({find(errors.map {it.site},false)}){Text("重试失败 "+errors.size)}
                        if(unfinished.isNotEmpty())TextButton({find(unfinished,false)}){Text("继续 "+unfinished.size+" 个来源")}
                        if(lookup.deferred.isNotEmpty())TextButton({find(lookup.deferred,false)}){Text("重试暂缓 "+lookup.deferred.size)}
                        if(next.isNotEmpty())TextButton({find(next,false)}){Text("加载更多 · "+next.size+" 站")}
                    }
                }
                if(choices.isNotEmpty()) OutlinedTextField(filter,{filter=it.take(120)},Modifier.fillMaxWidth(),
                    placeholder={Text("过滤书名、作者或书源")},singleLine=true,shape=RoundedCornerShape(16.dp))
                else if(idle && sites.isNotEmpty()) Small("只搜已启用、允许搜索的同类书源。选择版本时核对目录，确认后再缓存目标章节。",lines=3)
                if(shown.isEmpty() && choices.isNotEmpty())TextButton({exactAuthor=false;filter="";group=""}){Text("取消筛选，显示全部版本")}
            }
            LazyColumn(Modifier.weight(1f),state=listState) {
                items(shown,key={it.site.id+"|"+it.hit.url}){edition->
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable(enabled=loading.isEmpty()){
                            if(choices.none {it===edition})return@clickable
                            work("正在核对章节") {
                                val plan=Editions.preview(c,original,edition)
                                selected=plan.suggested?:-1
                                current=plan
                            }
                        }.padding(vertical=12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                            Strong(edition.hit.title,17)
                            Small(edition.hit.author.ifBlank {"作者未知"}+" · "+edition.site.name,Tide)
                            if(!original.matches(edition))Small("作者信息不全，请手动核对",Copper)
                            if(edition.hit.latest.isNotBlank())Small(edition.hit.latest)
                            if(edition.hit.words.isNotBlank())Small(edition.hit.words)
                        }
                        SourceVoteButtons("候选书源 "+edition.site.name,ratings[edition.site.id] ?: 0,loading.isBlank()) {
                            rate(edition.site.id,it)
                        }
                        IconButton({if(choices.any {it===edition}){lookup.stop("");menu=edition}},enabled=loading.isBlank()){
                            Glyph(Mark.MORE,Tide,20.dp,"版本详情与书源 "+edition.site.name)
                        }
                    }
                    HorizontalDivider(color=Line)
                }
            }
        } else {
            EditionChapterPicker(preview,selected,enabled=loading.isBlank(),saveAs=initial==null,
                choose={selected=it},confirm={confirm=it},read={
                    work("读取样章") {
                        val data=Editions.sample(c,preview,selected)
                        sample=if(v.comic)"本章共 "+data.images.size+" 张图片" else "约 "+data.body.count {!it.isWhitespace()}+" 字\n"+data.body.take(1600)
                    }
                })
        }
    }
    if(sample.isNotBlank() && preview!=null)AlertDialog(onDismissRequest={sample=""},
        title={Text(preview.toc[selected].name,maxLines=2,overflow=TextOverflow.Ellipsis)},
        text={
            val source=preview.edition.site
            Column {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Strong(source.name,15,Print,Modifier.weight(1f))
                    SourceVoteButtons("试读书源 "+source.name,ratings[source.id] ?: 0,true){rate(source.id,it)}
                }
                Text(sample,Modifier.verticalScroll(rememberScrollState()).padding(top=10.dp))
            }
        },
        dismissButton={if(initial==null)TextButton({back()}){Text("返回候选")}},
        confirmButton={TextButton({sample=""}){Text("收起试读")}})
    prompt?.let {(site,host)->
        RulePermissionDialog(site,host,{prompt=null}) {approved->
            prompt=null
            if(approved || (host.isEmpty() && RuleAccess.granted(c,site)))note="权限已更新，请重新执行刚才的操作"
        }
    }
    if(original!=null)menu?.let {edition->
        EditionOptions(edition,original,{menu=null}){fresh,remove->
            menu=null;sites=fresh
            lookup.bind(original)
            note=if(remove)"书源已更新，请重新找版本" else "已保存书源顺序，可重新找版本"
        }
    }
    if(confirm.isNotEmpty() && original!=null)AlertDialog(onDismissRequest={confirm=""},title={Text(confirm+"？")},
        text={Text(when(confirm){
            "只换这一章"->"保留原章文件。下一章继续使用原来的书源。"
            "整本换源"->"保留原书身份、分组和时长。优先匹配原段落，无法匹配时按章内进度估算。可撤销最近一次整本换源。"
            "还原本章"->"取消本章的替换，恢复默认目录。"
            "撤销整本换源"->"恢复换源前的目录和进度，保留新写的笔记。"
            else->"原书不变，新版本单独加入书架。如果已在书架中，将保留已有进度。"
        })},confirmButton={TextButton({
            val action=confirm;confirm=""
            work("正在保存版本",commit=true) {
                when(action) {
                    "撤销整本换源","还原本章"->done(Editions.revert(c,original,action=="还原本章"))
                    "另存为新书"-> if(preview!=null) {
                        Editions.verify(c,preview.edition.site)
                        Serials.add(c,preview.edition.site,preview.edition.hit,preview.toc,selected,startReading=false)
                        note="已保留两版，可在书架查看";current=null
                    }
                    else->if(preview!=null)done(Editions.replace(c,preview,selected,action=="只换这一章"))
                }
            }
        }){Text("确认")}},dismissButton={TextButton({confirm=""}){Text("取消")}})
}

@Composable
internal fun ColumnScope.EditionChapterPicker(preview:EditionPreview,selected:Int,enabled:Boolean,saveAs:Boolean,
    choose:(Int)->Unit,confirm:(String)->Unit,read:()->Unit) {
    val original=preview.old
    var term by remember {mutableStateOf("")}
    // Filtering starts empty. Capture one result for both initial position and lazy item keys.
    val toc=chapterMatches(preview.toc,term).value
    EditionHeader(180.dp) {compact->
        val verified=original.matches(preview.edition)
        val source=preview.edition.site.name+" · "+preview.edition.hit.author.ifBlank {"作者未知"}
        if(compact) {
            if(verified)Small(source+" · 共 "+preview.toc.size+" 章",Tide,lines=1)
            else Small("作者信息不全，请手动选章 · "+source,Copper,lines=1)
        } else {
            Strong(preview.edition.hit.title,18)
            Small(source+" · 共 "+preview.toc.size+" 章")
            if(!verified)Small("作者信息不全，请核对版本并手动选章",Copper)
            else if(preview.suggested!=null)Small("已匹配「"+preview.toc[preview.suggested].name+"」",Tide,lines=2)
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            OutlinedTextField(term,{term=it.take(120)},Modifier.weight(1f),placeholder={Text("搜章名或序号")},
                singleLine=true,shape=RoundedCornerShape(16.dp))
            TextButton(read,enabled=selected>=0 && enabled){Text("试读")}
        }
    }
    if(toc.isEmpty())Spacer(Modifier.weight(1f)) else key(preview,term) {
        val initial=if(term.isNotEmpty())0 else (selected.takeIf {it>=0}?:original.chapter).coerceIn(toc.indices)
        LazyColumn(Modifier.weight(1f),state=rememberLazyListState(initial)) {
            items(toc,key={it}) {i->
                Row(Modifier.fillMaxWidth().background(if(i==selected)SoftSea else Color.Transparent,RoundedCornerShape(12.dp))
                    .clickable(enabled=enabled){choose(i)}.padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(i==selected,null,Modifier.padding(horizontal=10.dp))
                    Text((i+1).toString()+"   "+preview.toc[i].name,Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis)
                    if(i==preview.suggested)Small("匹配",Tide)
                }
            }
        }
    }
    if(selected<0)Small("没有唯一匹配，请点选继续阅读的位置",Copper)
    else Small("将从「"+preview.toc[selected].name+"」继续",Tide,lines=2)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        val actions=if(saveAs)listOf("只换这一章","整本换源","另存为新书") else listOf("只换这一章","整本换源")
        actions.forEach {action->
            FilledTonalButton({confirm(action)},enabled=selected>=0 && enabled){Text(action)}
        }
    }
}

private data class BatchEdition(val volume:Volume,val status:String,val plan:EditionPreview?=null)

@Composable
internal fun BatchEditions(books:List<Volume>,close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val initial=remember {books.filter {it.online}.distinctBy {it.id}}
    var rows by remember {mutableStateOf(initial.map {BatchEdition(it,"等待搜索")})}
    var active by remember {mutableStateOf<Volume?>(null)}
    var selected by remember {mutableStateOf(setOf<String>())}
    var task by remember {mutableStateOf<Job?>(null)}
    var confirm by remember {mutableStateOf(false)}
    var copies by remember {mutableStateOf(false)}
    var filter by remember {mutableStateOf("")}
    var updates by remember {mutableStateOf("")}
    val sources by produceState(emptyList<ReadingSource>()) {
        value=withContext(Dispatchers.IO){Sources.list(c).filter {it.mode=="legado" && it.participation(c)==Participation.READY}}
    }
    val groups=remember(sources){sources.flatMap {it.groups}.distinct().sorted()}
    val sites=remember(sources,filter){sources.filter {filter.isBlank() || filter in it.groups}}
    fun update(row:BatchEdition) {
        rows=rows.map {if(it.volume.id==row.volume.id)row else it}
    }
    fun run(items:List<BatchEdition>,work:suspend (BatchEdition)->BatchEdition) {
        if(task!=null || items.isEmpty())return
        val pendingJob=scope.launch(start=CoroutineStart.LAZY) {
            try {
                val spacing=Editions.spacing(c).toLong()
                for((i,row) in items.withIndex()) {
                    if(i>0 && spacing>0)delay(spacing)
                    ensureActive()
                    updates=(i+1).toString()+" / "+items.size+" · "+row.volume.title
                    val result=try {work(row)} catch(e:CancellationException){throw e}
                        catch(e:Exception){BatchEdition(row.volume,sourceError(e))}
                    update(result)
                    selected=selected-row.volume.id
                }
            } finally {updates="";task=null}
        }
        task=pendingJob
        pendingJob.start()
    }
    LibrarySheet("批量换源",{if(task!=null)task?.cancel() else close()},"只处理连载 · "+initial.size+" 本") {
        Small("每本先查候选，再核对同名同作者的唯一版本。没有唯一匹配时点书名手动选择。",lines=3)
        LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            item {EditionInterval(task==null)}
            items(listOf("")+groups) {g->FilterChip(g==filter,{filter=g},enabled=task==null,label={Text(g.ifEmpty {"全部书源"})})}
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            if(task!=null) {
                Small(updates,Tide,Modifier.weight(1f))
                TextButton({task?.cancel()}){Text("停止")}
            } else {
                TextButton({
                    run(rows.filter {it.status!="已换源" && it.status!="已另存"}) {row->
                        val old=withContext(Dispatchers.IO){Editions.details(c,row.volume)}
                        val options=mutableListOf<SearchEdition>()
                        var failed=0
                        Editions.candidates(c,old,sites.filter {it.comic==row.volume.comic}) {items,result->
                            options.addAll(items.filter {it.name==old.title.searchText()}); if(result.problem.isNotBlank())failed++
                        }
                        val option=options.filter {old.matches(it)}.singleOrNull()
                        if(option==null || failed>0) BatchEdition(row.volume,when{
                            options.isNotEmpty()->"版本需确认"
                            failed>0->"部分请求失败 · 可重试"
                            else->"无同名结果"
                        }) else {
                            val test=Editions.preview(c,old,option)
                            if(test.exact) BatchEdition(row.volume,"精确匹配 · "+option.site.name,test)
                            else BatchEdition(row.volume,"章节需确认")
                        }
                    }
                },enabled=sites.isNotEmpty()){Text("预览换源")}
                TextButton({selected=rows.filter {it.plan!=null}.mapTo(mutableSetOf()){it.volume.id}}){Text("勾选精确项")}
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(rows,key={it.volume.id}) {row->
                Row(Modifier.fillMaxWidth().clickable(enabled=task==null){active=row.volume}.padding(vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    val id=row.volume.id
                    Checkbox(id in selected,{on->selected=if(on)selected+id else selected-id},
                        enabled=row.plan?.exact==true && task==null)
                    Column(Modifier.weight(1f)) {
                        Strong(row.volume.title,16)
                        Small(row.status,if(row.plan!=null)Tide else Quiet)
                    }
                }
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            FilterChip(copies,{copies=!copies},label={Text("保留两版")},enabled=task==null)
            Spacer(Modifier.weight(1f))
            Button({confirm=true},enabled=selected.isNotEmpty() && task==null) {Text("提交 "+selected.size+" 本")}
        }
    }
    active?.let {v->EditionPicker(v,v.page,{active=null}){changed->
        selected=selected-changed.id
        update(BatchEdition(changed,"已换源"));active=null
    }}
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text(if(copies)"保留原书并另存？" else "切换选定的版本？")},
        text={Text("只提交勾选的精确匹配项。任何一本失败都不会覆盖该书。")},
        confirmButton={TextButton({
            confirm=false
            run(rows.filter {it.volume.id in selected && it.plan?.exact==true}){row->
                val plan=requireNotNull(row.plan)
                val i=requireNotNull(plan.suggested)
                if(copies){
                    Editions.verify(c,plan.edition.site)
                    Serials.add(c,plan.edition.site,plan.edition.hit,plan.toc,i,startReading=false)
                    BatchEdition(row.volume,"已另存")
                } else BatchEdition(Editions.replace(c,plan,i,false),"已换源")
            }
        }){Text("确认")}},dismissButton={TextButton({confirm=false}){Text("取消")}})
}
