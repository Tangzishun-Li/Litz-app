package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*


/** A single owner survives sheet transitions. Network workers never mutate a newer search. */
internal class AcrossLibraries(initial: SearchScope? = null, initialTerm:String="") {
    var range by mutableStateOf(initial)
    var terms by mutableStateOf(initialTerm)
    var sent by mutableStateOf("")
    var localOnly by mutableStateOf(false)
    var localTerm by mutableStateOf(initialTerm)
    val localScroll=LazyListState()
    var previousLocal by mutableStateOf(emptyList<Volume>())
    var localRevision by mutableIntStateOf(-1)
    var lastRows by mutableStateOf(emptyList<SearchPage>())
    var lastResults by mutableStateOf(emptyList<WorkHit>())
    fun shelf() {
        stop()
        if(localTerm!=terms){localTerm=terms;localScroll.requestScrollToItem(0)}
        localOnly=true
    }
    fun sources(copy:Boolean) {
        if(copy && terms!=localTerm){home();terms=localTerm}
        localOnly=false
    }
    /** Edits and permission revocation must invalidate cached network actions. */
    fun invalid(index:SourceIndex)=targets.any {site->
        val now=index.byId[site.id]
        now==null || index.participation[site.id]!=Participation.READY ||
            (now!==site && now.ruleVersion!=site.ruleVersion)
    }
    var picking by mutableStateOf(false)
    var explain by mutableStateOf(false)
    var scopeTab by mutableIntStateOf(0)
    var exact by mutableStateOf(false)
    var filter by mutableStateOf("")
    var selectedSite by mutableStateOf("")
    var expanded by mutableStateOf("")
    var total by mutableIntStateOf(0)
    var completed by mutableIntStateOf(0)
    var planned by mutableIntStateOf(0)
    var running by mutableStateOf<Job?>(null)
    val pages = mutableStateMapOf<String,SearchPage>()
    var works by mutableStateOf(WorkIndex())
    var revision by mutableIntStateOf(0)
    var scroll by mutableStateOf(LazyListState())
    val scopeScroll=LazyListState()
    val homeScroll=LazyListState()
    var expandedErrors by mutableStateOf(false)
    var generation=0L
    private var targets=listOf<ReadingSource>()
    val remaining get()=targets.filterNot { pages.containsKey(it.id) }.map { SearchPage(it) }

    fun stop() {
        generation++
        running?.cancel()
        running=null
    }

    fun home() {
        stop()
        sent=""
        localOnly=false
        lastRows=emptyList()
        lastResults=emptyList()
        expanded=""
        selectedSite=""
        pages.clear()
        works=WorkIndex()
        targets=emptyList()
    }

    fun back():Boolean = when {
        localOnly -> { localOnly=false; true }
        picking -> { picking=false; filter=""; scopeTab=0; true }
        explain -> { explain=false; filter=""; true }
        sent.isNotEmpty() -> { home(); true }
        else -> false
    }

    fun start(c:Context,scope:CoroutineScope,sites:List<ReadingSource>) {
        val term=terms.trim()
        if (sites.isEmpty() || term.isEmpty()) return
        home()
        sent=term
        SearchMemory(c).record(term)
        targets=sites.distinctBy { it.id }
        total=targets.size
        scroll=LazyListState()
        expandedErrors=false
        fetch(c,scope,targets.map { SearchPage(it) })
    }

    fun fetch(c:Context,scope:CoroutineScope,requests:List<SearchPage>,
              lookup:suspend (ReadingSource,String,String,Int)->Listing =
                  { site,key,url,page -> Catalog.find(c,site,key,url,page) }) {
        if (requests.isEmpty() || running!=null) return
        val work=works
        val token=++generation
        val queue=requests.distinctBy { it.site.id }
        val term=sent
        val cursor=java.util.concurrent.atomic.AtomicInteger()
        val deliver=Mutex()
        completed=0
        planned=queue.size
        val task=scope.launch(start=CoroutineStart.LAZY) {
            try {
                coroutineScope {
                    repeat(min(3,queue.size)) {
                        launch {
                            while(isActive && token==generation) {
                                val previous=queue.getOrNull(cursor.getAndIncrement()) ?: break
                                val site=previous.site
                                val start=android.os.SystemClock.elapsedRealtime()
                                fun elapsed()=android.os.SystemClock.elapsedRealtime()-start
                                val out=try {
                                    val url=if (site.mode=="legado") "" else previous.listing?.next.orEmpty()
                                    val result=withContext(Dispatchers.IO) {
                                        ReadingStep.SEARCH.requireReady(c,site)
                                        lookup(site,term,url,previous.number+1).also {SourceTiming.record(c,site,elapsed())}
                                    }
                                    withContext(Dispatchers.Default) {
                                        val page=previous.append(result,elapsed())
                                        ensureActive()
                                        work.add(site,result.items)
                                        page
                                    }
                                } catch (e:CancellationException) { throw e }
                                catch (e:Exception) {
                                    previous.copy(problem=sourceError(e),millis=elapsed(),
                                        origin=(e as? ExtraOrigin)?.origin.orEmpty())
                                }
                                ensureActive()
                                deliver.withLock {
                                    if (token==generation) {
                                        pages[site.id]=out
                                        completed++
                                        revision++
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                if (generation==token) running=null
            }
        }
        running=task
        task.start()
    }
}

@Composable
internal fun ColumnScope.SearchLibraries(
    state: AcrossLibraries,
    index: SourceIndex,
    localShelf:ShelfWorkIndex?,
    onList: (SearchPage) -> Unit,
    onBook: (SearchPage, ShelfHit) -> Unit,
    onLocal:(Volume)->Unit,
    onSources:()->Unit,
    onRules:()->Unit,
    onEdit:(ReadingSource)->Unit,
    onAccess:(ReadingSource,String)->Unit,
    onLogin:(ReadingSource)->Unit,
    discover:(ReadingSource,String)->Unit,
) {
    val c=LocalContext.current
    val memory=remember(c) { SearchMemory(c) }
    val scope=rememberCoroutineScope()
    val focus=LocalFocusManager.current
    val current=state.range ?: memory.pinned ?: SearchScope.default(index)
    val selected=remember(index,current) { current.select(index) }
    val stale=remember(index,current) { current.stale(index) }
    val groups=remember(index,selected) {
        selected.mapNotNull { index.byId[it] }.groupBy { index.participation.getValue(it.id) }
    }
    val ready=groups[Participation.READY].orEmpty()
    val caption=remember(current,index,ready.size) {
        current.title(index)+"  ·  "+ready.size+" / "+selected.size+" 可搜"
    }
    val rev by ReaderStore.rev.collectAsState()
    val shelf=localShelf?.visible.orEmpty()
    fun start() {
        if (stale || ready.isEmpty()) { state.explain=true; return }
        focus.clearFocus()
        state.range=current
        state.start(c,scope,ready)
    }
    if (state.picking || state.explain) {
        ScopePicker(state,index,current,selected,memory,onEdit,onAccess,discover)
        return
    }
    if(state.localOnly) {
        val q=state.localTerm
        val matches by produceState(if(state.localRevision==rev)state.previousLocal else emptyList(),shelf,q) {
            if(shelf.size>250)delay(75)
            val filtered=withContext(Dispatchers.Default){ShelfLogic.search(shelf,q.trim())}
            value=filtered
            state.previousLocal=filtered
            state.localRevision=rev
        }
        OutlinedTextField(q,{state.localTerm=it.take(120);state.localScroll.requestScrollToItem(0)},
            Modifier.fillMaxWidth(),singleLine=true,label={Text("只查书架")},shape=RoundedCornerShape(18.dp),
            trailingIcon={if(q.isNotEmpty())IconButton({state.localTerm=""}){Glyph(Mark.CLOSE,Tide,18.dp,"清空书架搜索")}})
        Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)){
            FilterChip(true,{},label={Text("书架  "+matches.size)})
            FilterChip(false,{state.sources(false)},label={Text("已选书源")})
            if(q!=state.terms)TextButton({state.sources(true)}){Text("带回关键词")}
        }
        Small("本机筛选。返回已选书源时保留原来的搜索结果。",lines=2)
        LazyColumn(Modifier.weight(1f),state=state.localScroll,verticalArrangement=Arrangement.spacedBy(6.dp)) {
            if(matches.isEmpty())item { Notice("书架中暂时没有匹配项") }
            items(matches,key={it.id}){v->
                Shortcut(Mark.BOOKMARK,v.title,listOf(v.author,v.kind,"已读 "+v.progress+"%").filter {it.isNotEmpty()}.joinToString("  ·  "),Tide,SoftSea){onLocal(v)}
            }
        }
        return
    }
    if (state.sent.isNotEmpty()) {
        val obsolete=remember(index,state.sent,state.works,stale){stale || state.invalid(index)}
        if(obsolete){
            LaunchedEffect(index){state.stop()}
            Notice("本次搜索的部分来源或权限已经改变，关键词和范围已保留。请核对后重新搜索。",true)
            TextButton({state.home()}){Text("核对搜索范围")}
            return
        }
        SearchResults(state,caption,localShelf,onList,onBook,onAccess,onLogin,onEdit,onLocal)
        return
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        OutlinedTextField(state.terms,{state.terms=it.take(120)},Modifier.weight(1f),singleLine=true,
            label={Text("书名或作者")},shape=RoundedCornerShape(18.dp),
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
            keyboardActions=KeyboardActions(onSearch={start()}),
            trailingIcon={ if (state.terms.isNotBlank()) IconButton({state.terms=""}) {
                Glyph(Mark.CLOSE,Quiet,17.dp,"清除关键词")
            } })
        Spacer(Modifier.width(8.dp))
        Button(::start,enabled=state.terms.isNotBlank() && !stale) { Text("搜索") }
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable {state.picking=true}.padding(vertical=12.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Small(caption,Tide,Modifier.weight(1f),lines=2)
            Glyph(Mark.DOWN,Tide,15.dp,"更换搜索范围")
        }
        TextButton({state.shelf()}) { Text("只查书架") }
        TextButton({state.explain=true}) { Text("明细") }
        FilterChip(state.exact,{state.exact=!state.exact},label={Text("精确")})
    }
    val term=state.terms.trim()
    val local by key(term) { produceState(emptyList<Volume>(),shelf) {
        if(term.isNotBlank()) {
            if(shelf.size>250)delay(75)
            value=withContext(Dispatchers.Default) {
                shelf.filter { it.title.contains(term,true) || it.author.contains(term,true) }
            }
        }
    } }
    val duplicates=remember(current,index) {current.repeatedLinks(index)}
    var recent by remember { mutableStateOf(memory.recent) }
    var record by remember { mutableStateOf(memory.rememberTerms) }
    var pinned by remember { mutableStateOf(memory.categories) }
    val explorer=remember(index,selected) {
        index.pool.filter { it.id in selected && it.enabled && (it.mode!="legado" ||
            (it.discover.isNotBlank() && ReadingStep.DISCOVER.problem(it).isBlank())) }
    }
    var siteId by remember { mutableStateOf("") }
    val chosen=explorer.find { it.id==siteId } ?: explorer.firstOrNull()
    val categories=remember(chosen,pinned) {
        chosen?.let { site -> WebRules.explore(site).distinct().sortedByDescending {
            digest(site.id+it.second) in pinned
        } }.orEmpty()
    }
    LazyColumn(Modifier.weight(1f),state=state.homeScroll,contentPadding=PaddingValues(bottom=26.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp)) {
        if(stale) item {
            Notice(if(current.empty)"还没有选择书源，请先选择搜索范围。"
                else "范围中的来源或订阅已移除，请重新选择。",true)
            TextButton({
                if(memory.pinned==current)memory.pinned=null
                state.range=memory.pinned ?: SearchScope.default(index)
            }) {Text("切回默认范围")}
        }
        if(!stale && current.batches.size>1)item {
            Small("合并 "+current.batches.size+" 份订阅  ·  已去重 "+duplicates+" 条关联",Tide,lines=2)
        }
        if (local.isNotEmpty()) {
            item { Section("书架里有 "+local.size+" 本") }
            items(local,key={"local"+it.id}) { v ->
                Shortcut(Mark.BOOKMARK,v.title,v.author+"  ·  已读 "+v.progress+"%",Tide,SoftSea) { onLocal(v) }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                TextButton({state.picking=true}) {Text("搜索范围")}
                Spacer(Modifier.weight(1f))
                TextButton(onRules) {Text("书源订阅")}
                TextButton(onSources) {Text("管理书源")}
            }
        }
        if(ready.isEmpty() && !stale) item {
            Notice(if (selected.isEmpty()) "没有选中书源。请先选择范围。" else "本范围暂无可搜索书源。点明细查看授权、停用或规则情况。")
        }
        if (index.sites.isEmpty()) item { Small("还没导入书源。可以先浏览公共书目，或从书源订阅导入。",lines=3) }
        item {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Strong("近期搜索",17,modifier=Modifier.weight(1f))
                TextButton({memory.recent=emptyList();recent=emptyList()},enabled=recent.isNotEmpty()) {Text("清空")}
                TextButton({record=!record;memory.rememberTerms=record}) {Text(if(record)"关闭记录" else "开启记录")}
            }
            if(record && recent.isNotEmpty()) LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                items(recent,key={it}) { word ->
                    Row(Modifier.clip(RoundedCornerShape(12.dp)).background(Paper)
                        .clickable { state.terms=word }.padding(start=12.dp),verticalAlignment=Alignment.CenterVertically) {
                        Small(word.take(28),Print)
                        IconButton({recent=recent-word;memory.recent=recent}) { Glyph(Mark.CLOSE,Quiet,13.dp,"删除 "+word) }
                    }
                }
            } else Small(if(record)"搜索记录只留在本机" else "记录已关闭")
        }
        if(chosen!=null) {
            item {
                Section("分类发现")
                LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    items(explorer,key={it.id}) { site ->
                        FilterChip(chosen.id==site.id,{siteId=site.id},label={Text(site.name,maxLines=1)})
                    }
                }
            }
            if (chosen.mode!="legado") item {
                Shortcut(Mark.LIBRARY,"浏览"+chosen.name,chosen.kind+"  ·  "+chosen.host,Tide,SoftSea) {discover(chosen,"")}
            }
            itemsIndexed(categories) { _,(name,url) ->
                val id=digest(chosen.id+url)
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Paper)
                    .clickable { discover(chosen,url) }.padding(start=14.dp),verticalAlignment=Alignment.CenterVertically) {
                    Strong(name,16,modifier=Modifier.weight(1f),lines=2)
                    TextButton({ pinned=if (id in pinned) pinned-id else pinned+id;memory.categories=pinned }) {
                        Text(if(id in pinned)"取消固定" else "固定")
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.ScopePicker(
    state:AcrossLibraries,index:SourceIndex,current:SearchScope,selected:Set<String>,
    memory:SearchMemory,onEdit:(ReadingSource)->Unit,onAccess:(ReadingSource,String)->Unit,
    discover:(ReadingSource,String)->Unit,
) {
    val readOnly=state.explain
    var filter by remember { mutableStateOf<Participation?>(null) }
    var pinned by remember { mutableStateOf(memory.pinned) }
    val count=remember(index,selected) { selected.groupingBy { index.participation[it] }.eachCount() }
    fun set(range:SearchScope) { state.range=range; state.homeScroll.requestScrollToItem(0) }
    fun use(ids:Set<String>)=set(SearchScope(sites=ids))
    Row(verticalAlignment=Alignment.CenterVertically) {
        Strong((if (readOnly)"本次范围" else "已选")+"  "+selected.size,17,modifier=Modifier.weight(1f))
        if (!readOnly) TextButton({
            pinned=if(pinned==current)null else current
            memory.pinned=pinned
        },enabled=selected.isNotEmpty() && !current.stale(index)) { Text(if (pinned==current)"取消固定" else "固定为默认") }
        TextButton({state.back()}) {Text(if (readOnly)"返回" else "完成")}
    }
    val page=if(readOnly)0 else state.scopeTab
    if(!readOnly)ChoiceRow(listOf("书源 "+index.pool.size,"订阅 "+index.batches.size,"分组 "+index.groups.size),page) {
        if(it!=page) {
            state.scopeTab=it
            state.filter=""
            filter=null
        }
    }
    val query=state.filter.trim()
    OutlinedTextField(state.filter,{state.filter=it.take(100);state.scopeScroll.requestScrollToItem(0)},
        Modifier.fillMaxWidth().testTag("search-scope-filter"),singleLine=true,
        placeholder={Text(when(page){
            1 -> "筛选订阅名称"
            2 -> "筛选书源分组"
            else -> "筛选名称、类型、域名或分组"
        },maxLines=1)},shape=RoundedCornerShape(15.dp),
        trailingIcon={ if(state.filter.isNotEmpty()) IconButton({state.filter=""}){Glyph(Mark.CLOSE,desc="清除筛选")} })
    if(page!=0) {
        val subscriptions=page==1
        val sections=remember(index,subscriptions,query) {
            if(subscriptions)index.batches.values.filter {it.title.contains(query,true)}
            else index.groupIds.entries.filter {it.key.contains(query,true)}.map {SourceBatch(0L,it.key,it.value)}
        }
        val scroll=rememberLazyListState()
        LaunchedEffect(page,query){scroll.requestScrollToItem(0)}
        Row(verticalAlignment=Alignment.CenterVertically) {
            Small("可搜 "+(count[Participation.READY]?:0)+" / "+selected.size+"  ·  多选自动去重",
                Tide,Modifier.weight(1f))
            TextButton({use(emptySet())}){Text("清空")}
        }
        LazyColumn(Modifier.weight(1f).testTag("search-scope-groups"),state=scroll,
            contentPadding=PaddingValues(bottom=24.dp)) {
            if(sections.isEmpty())item {
                Notice(if(subscriptions && index.batches.isEmpty())"请在书源订阅里先预览并导入书源。"
                    else "没有匹配项，请尝试其他关键词。")
            }
            items(sections,key={if(subscriptions)"sub"+it.id else "group"+it.title}) { section->
                val id=section.id
                val title=section.title
                val checked=if(subscriptions)id in current.batches else title in current.groups
                val searchable=remember(index,section) {section.ids.count {index.participation[it]==Participation.READY}}
                val overlap=remember(selected,section){section.ids.count {it in selected}}
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(if(checked)SoftSea else Color.Transparent)
                    .clickable {
                        if(subscriptions)set(current.copy(all=false,batches=if(checked)current.batches-id else current.batches+id))
                        else set(current.copy(all=false,groups=if(checked)current.groups-title else current.groups+title))
                    }.padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked,null,Modifier.padding(horizontal=10.dp))
                    Column(Modifier.weight(1f)) {
                        Strong(title,16,lines=2)
                        Small("可搜 "+searchable+" / "+section.ids.size+when {
                            checked -> "  ·  已选"
                            current.all || overlap==0 -> ""
                            else -> "  ·  重合 "+overlap
                        },Tide)
                    }
                    TextButton({
                        set(if(subscriptions)SearchScope(batches=setOf(id)) else SearchScope(groups=setOf(title)))
                        state.back()
                    }) {Text(if(subscriptions)"只搜这份" else "只搜这组")}
                }
            }
        }
        return
    }
    var onlySelected by remember { mutableStateOf(false) }
    val restrict=readOnly || onlySelected
    val candidates=remember(index,restrict,if(restrict)selected else null,filter) {
        index.pool.filter { (!restrict || it.id in selected) && (filter==null || index.participation[it.id]==filter) }
    }
    val filtered by key(candidates,query) {produceState<List<ReadingSource>?>(if(query.isEmpty())candidates else null) {
        if(query.isNotEmpty()){
            if(candidates.size>120)delay(100)
            value=withContext(Dispatchers.Default){candidates.filter {it.matchesQuery(query)}}
        }
    }}
    val rows=filtered.orEmpty()
    val subscriptions=remember(index,current.batches){current.batches.mapNotNull {index.batches[it]}}
    LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        if (!readOnly) {
            item { FilterChip(current.all,{set(SearchScope(all=true))},label={Text("全部书源")}) }
            item { FilterChip(onlySelected,{onlySelected=!onlySelected},label={Text("只看已选")}) }
            item { TextButton({use(selected+rows.map { it.id })},enabled=rows.isNotEmpty()) {Text("全选当前")} }
            item { TextButton({use(emptySet())}) {Text("清空")} }
        }
        items(Participation.entries) { p ->
            FilterChip(filter==p,{ filter=if (filter==p)null else p;state.scopeScroll.requestScrollToItem(0) },
                label={Text(p.label+" "+(count[p] ?: 0))})
        }
    }
    if(filtered==null)LinearProgressIndicator(Modifier.fillMaxWidth())
    LazyColumn(Modifier.weight(1f),state=state.scopeScroll,contentPadding=PaddingValues(bottom=24.dp)) {
        if (filtered!=null && rows.isEmpty()) item { Small("此范围没有符合条件的书源") }
        items(rows,key={it.id}) { site ->
            val chosen=site.id in selected
            val status=index.participation.getValue(site.id)
            val problem=when(status) {
                Participation.ASK -> "搜索需要脚本"
                Participation.MISSING -> ReadingStep.SEARCH.problem(site)
                else -> status.label
            }
            Row(Modifier.fillMaxWidth().clickable(enabled=!readOnly) {
                use(if (chosen) selected-site.id else selected+site.id)
            }.padding(vertical=9.dp),verticalAlignment=Alignment.CenterVertically) {
                if(!readOnly) Checkbox(chosen,null,Modifier.padding(end=10.dp))
                Column(Modifier.weight(1f)) {
                    Strong(site.name)
                    Small(problem+"  ·  "+site.host,if(status==Participation.READY)Tide else Copper)
                    if(site.group.isNotBlank()) Small(site.group,lines=1)
                    if(subscriptions.isNotEmpty()) {
                        val labels=remember(subscriptions,site.id) {
                            subscriptions.filter {site.id in it.ids}.joinToString("、",limit=3) {it.title}
                        }
                        if(labels.isNotBlank()) Small("订阅 · "+labels,Tide,lines=2)
                    }
                }
                when(status) {
                    Participation.ASK -> TextButton({onAccess(site,"")}) {Text("授权")}
                    Participation.DISCOVER -> WebRules.explore(site).firstOrNull()?.let { (name,url) ->
                        TextButton({discover(site,url)}) {Text(name.take(6))}
                    }
                    Participation.MISSING, Participation.OFF -> TextButton({onEdit(site)}) {Text("编辑")}
                    else -> if (site.mode!="guten") TextButton({ set(SearchScope.single(site)); state.back() }) {Text("只搜它")}
                }
            }
            HorizontalDivider(color=Line)
        }
    }
}

@Composable
private fun ColumnScope.SearchResults(
    state:AcrossLibraries,caption:String,shelf:ShelfWorkIndex?,onList:(SearchPage)->Unit,
    onBook:(SearchPage,ShelfHit)->Unit,onAccess:(ReadingSource,String)->Unit,
    onLogin:(ReadingSource)->Unit,onEdit:(ReadingSource)->Unit,onLocal:(Volume)->Unit,
) {
    val scope=rememberCoroutineScope()
    val c=LocalContext.current
    val term=state.sent
    val active=state.running!=null
    val selected=state.selectedSite
    val exact=state.exact
    val index=state.works
    // Batch emissions to avoid doing a full sort or Compose snapshot for every short response.
    val rows=state.lastRows
    val results=state.lastResults
    LaunchedEffect(index,selected,exact) {
        snapshotFlow { state.revision }.collect {
            // Workers can index another edition before the main thread receives its page.
            // Only show editions that can be opened from this same snapshot.
            val pages=state.pages.toMap()
            val works=withContext(Dispatchers.Default) { index.results(term,exact,selected,pages) }
            if(state.works===index){
                state.lastResults=works
                state.lastRows=pages.values.toList()
            }
            if(state.running!=null) delay(145)
        }
    }
    val bySite=remember(rows) { rows.associateBy { it.site.id } }
    val errors=remember(rows,selected) { rows.filter { it.problem.isNotEmpty() && (selected.isEmpty() || selected==it.site.id) } }
    val next=remember(rows,selected) { rows.filter { it.problem.isEmpty() && it.hasNext && (selected.isEmpty() || selected==it.site.id) } }
    val untried=if (active) emptyList() else state.remaining
    var journal by remember {mutableStateOf(false)}
    if(journal)ReadingJournalDesk({journal=false},initial=ReadingStep.SEARCH.label)
    fun fetch(pages:List<SearchPage>) { state.fetch(c,scope,pages) }
    fun enter(one:SearchEdition) {
        val row=bySite[one.site.id] ?: return
        state.stop()
        if (one.hit.sub) onList(row) else onBook(row,one.hit)
    }
    val expanded=remember(results,state.expanded) {
        if(state.expanded.isEmpty())-1 else results.indexOfFirst {it.key==state.expanded && it.editions.size>1}
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable { state.home() }) {
            Strong(term,19)
            Small(caption,Tide)
        }
        if(active) TextButton({state.stop()}) {Text("停止")}
        TextButton({state.shelf()}){Text("只查书架")}
        TextButton({state.home()}) {Text("修改搜索")}
    }
    if(active) LinearProgressIndicator(progress={state.completed.toFloat()/state.planned.coerceAtLeast(1)},modifier=Modifier.fillMaxWidth())
    Row(verticalAlignment=Alignment.CenterVertically) {
        Small("书源 "+rows.size+" / "+state.total+"  ·  "+results.size+" 本",modifier=Modifier.weight(1f))
        if (errors.isNotEmpty()) TextButton({state.expandedErrors=!state.expandedErrors;state.scroll.requestScrollToItem(0)}) {
            Text("异常 "+errors.size,color=Copper)
        }
        IconButton({journal=true}){Glyph(Mark.NOTE,Tide,18.dp,"搜索日志")}
        FilterChip(exact,{state.exact=!exact;state.scroll.requestScrollToItem(0)},label={Text("精确")})
    }
    LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        item { FilterChip(selected.isEmpty(),{state.selectedSite="";state.scroll.requestScrollToItem(0)},label={Text("全部")}) }
        items(rows,key={it.site.id}) { row ->
            FilterChip(selected==row.site.id,{state.selectedSite=row.site.id;state.scroll.requestScrollToItem(0)
                if (row.problem.isNotEmpty()) state.expandedErrors=true},
                label={Text(row.site.name.take(15)+"  "+(row.listing?.items?.size ?: "异常"))})
        }
    }
    LazyColumn(Modifier.weight(1f).testTag("search-results"),state=state.scroll,contentPadding=PaddingValues(bottom=23.dp)) {
        if(!active && untried.isNotEmpty()) item { TextButton({fetch(untried)}) {Text("继续搜索剩余 "+untried.size+" 个书源")} }
        if(errors.isNotEmpty() && (state.expandedErrors || (!active && results.isEmpty()))) {
            item { TextButton({fetch(errors)},enabled=!active) { Text("仅重试失败书源") } }
            items(errors,key={"error"+it.site.id}) { row ->
                Small(row.site.name+"  ·  "+row.problem,Copper,lines=3)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton({fetch(listOf(row))},enabled=!active) { Text("重试") }
                    if (row.site.mode!="guten") {
                        TextButton({onAccess(row.site,row.origin)}) { Text("权限") }
                        TextButton({onLogin(row.site)}) { Text("登录") }
                        TextButton({state.home();onEdit(row.site)}) { Text("修复规则") }
                    }
                }
            }
        }
        if(!active && results.isEmpty() && errors.isEmpty()) item {
            Notice(if(exact)"没有完全相同的书名或作者，试试关闭精确搜索。" else "没有找到匹配书籍，可修改关键词或调整范围。")
        }
        // Split around the one expanded work so even hundreds of editions are individual lazy rows.
        fun works(from:Int,end:Int) {
            items(end-from,key={results[from+it].key},contentType={"work"}) { offset->
                val work=results[from+offset]
                val edition=work.editions.first()
                val hit=edition.hit
                val matches=shelf?.sameWork(edition).orEmpty()
                val local=remember(shelf,edition) {shelf?.original(edition) ?: matches.singleOrNull()}
                val many=work.editions.size>1
                val open=work.key==state.expanded
                // These are sibling targets. Opening the shelf must never consume a tap on a work.
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    val action=if(!many)"查看详情" else if(open)"收起版本" else "展开版本"
                    Row(Modifier.weight(1f).testTag("result-work").clickable(onClickLabel=action) {
                        if(many) {
                            state.expanded=if(open)"" else work.key
                        } else enter(edition)
                    }.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        BookLandscape(hit.title.hashCode(),Modifier.size(46.dp,64.dp).clip(RoundedCornerShape(7.dp)))
                        Column(Modifier.weight(1f)) {
                            Strong(hit.title,17,lines=2)
                            Small(listOf(hit.author,if(many) ""+work.editions.size+" 个版本" else edition.site.name)
                                .filter {it.isNotBlank()}.joinToString("  ·  "),Tide,lines=1)
                            if(hit.latest.isNotBlank())Small("最新  "+hit.latest,lines=1)
                            if(!many && hit.file.isEmpty()) {
                                val missing=ReadingStep.TOC.problem(edition.site).ifBlank {ReadingStep.BODY.problem(edition.site)}
                                if(missing.isNotEmpty()) Small(missing,Copper)
                            }
                        }
                        Glyph(if(many)Mark.DOWN else Mark.NEXT,Quiet,17.dp,
                            modifier=if(many && open)Modifier.rotate(180f) else Modifier)
                    }
                    if(local!=null) TextButton({onLocal(local)},Modifier.testTag("result-on-shelf")) {Text("在架")}
                    else if(matches.size>1)TextButton({
                        state.shelf();state.localTerm=hit.title;state.localScroll.requestScrollToItem(0)
                    },Modifier.testTag("result-on-shelf")){Text("在架 "+matches.size)}
                }
                HorizontalDivider(color=Line)
            }
        }
        if(expanded<0)works(0,results.size) else {
            works(0,expanded+1)
            items(results[expanded].editions,key={"edition-"+it.site.id+"|"+it.hit.url},contentType={"edition"}) { one ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Paper)
                    .testTag("result-edition-"+one.site.id).clickable {enter(one)}.padding(12.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Strong(one.site.name,15)
                        Small(one.hit.latest.ifBlank {one.site.host})
                        val issue=ReadingStep.TOC.problem(one.site).ifBlank {ReadingStep.BODY.problem(one.site)}
                        if(issue.isNotEmpty())Small(issue,Copper)
                    }
                    Small(one.hit.file.ifEmpty {one.site.kind}+" · "+(bySite[one.site.id]?.millis ?: 0)+" ms",Tide)
                }
            }
            works(expanded+1,results.size)
        }
        if (!active && next.isNotEmpty()) item {
            Button({fetch(next)},Modifier.fillMaxWidth().padding(vertical=8.dp)) { Text("加载更多  ·  "+next.size+" 个书源") }
        }
        if (selected.isNotEmpty()) bySite[selected]?.takeIf { it.listing!=null }?.let { row ->
            item { TextButton({ state.stop();onList(row) }) {Text("单独浏览 "+row.site.name)} }
        }
    }
}
