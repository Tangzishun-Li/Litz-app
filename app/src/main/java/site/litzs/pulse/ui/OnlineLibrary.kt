package site.litzs.pulse.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import java.io.File
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.reader.BookFiles.readLimited

private enum class PageKind {
    HUB,
    SOURCES,
    TEST,
    EDIT,
    IMPORT,
    RESULTS,
    BOOK,
}

private data class CatalogView(
    val site: ReadingSource,
    val list: Listing,
    val location: String,
    val page: Int,
    val term: String,
)

internal suspend fun sample(c: Context): Volume =
    withContext(Dispatchers.IO) {
        // The original sample's metadata changed with the app name. Retain its existing
        // file identifier, position and annotations when a 4.x library already contains it.
        val oldId = "924673b8aab0084181e69e055be95efa"
        if (ReaderStore.file(c, oldId).isFile) {
            runCatching { ReaderStore.load(c, oldId) }.getOrNull()?.let { return@withContext it }
        }
        val tmp = File.createTempFile("north-", ".epub", c.cacheDir)
        try {
            c.assets.open("library/north.epub").use { src ->
                tmp.outputStream().use { src.copyTo(it) }
            }
            ReaderStore.importBook(c, Uri.fromFile(tmp), "北岬来信.epub")
            val hash =
                tmp.inputStream().use { s ->
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    val b = ByteArray(65536)
                    while (true) {
                        val n = s.read(b)
                        if (n < 0) break
                        md.update(b, 0, n)
                    }
                    md.digest().take(16).joinToString("") { "%02x".format(it) }
                }
            ReaderStore.load(c, hash)
        } finally {
            tmp.delete()
        }
    }

@Composable
internal fun OnlineLibrary(startManage: Boolean, close: () -> Unit, open: (Volume) -> Unit,
                           newSource: Boolean = false, initial:SearchScope?=null, term:String="",
                           directBook:SearchEdition?=null,fromList:BookCard?=null,initialDiagnostic:ReadingSource?=null) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(when { initialDiagnostic!=null -> PageKind.TEST
        newSource -> PageKind.EDIT
        startManage -> PageKind.SOURCES
        else -> PageKind.HUB }) }
    var showSubscriptions by remember { mutableStateOf(false) }
    val warm=remember(c) {if(startManage)Sources.warm(c)?.let {SourceIndex(it,c,false)} else null}
    var index by remember { mutableStateOf(warm?:SourceIndex(includeBatches=false)) }
    var loaded by remember { mutableStateOf(warm!=null) }
    var reload by remember {mutableIntStateOf(0)}
    var selection by remember { mutableStateOf<Set<String>?>(null) }
    var exportList by remember {mutableStateOf<List<ReadingSource>?>(null)}
    var view by remember { mutableStateOf<CatalogView?>(null) }
    val stack = remember { mutableStateListOf<CatalogView>() }
    var editing by remember { mutableStateOf<ReadingSource?>(null) }
    var incoming by remember { mutableStateOf<RuleDocument?>(null) }
    var hit by remember { mutableStateOf<ShelfHit?>(null) }
    var sampleChapter by remember { mutableStateOf<Pair<Int,Segment>?>(null) }
    val detailScroll=rememberLazyListState()
    var chapters by remember { mutableStateOf(emptyList<WebChapter>()) }
    val managerScroll=rememberLazyListState()
    val sourceView=remember { SourceView() }
    var diagnostic by remember {mutableStateOf(initialDiagnostic)}
    var fromDiagnostic by remember {mutableStateOf(false)}
    var query by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var account by remember { mutableStateOf<ReadingSource?>(null) }
    var permission by remember { mutableStateOf<Pair<ReadingSource,String>?>(null) }
    var retry by remember { mutableStateOf<Pair<String, suspend () -> Unit>?>(null) }

    var editorKey by remember { mutableIntStateOf(0) }
    var originManage by remember { mutableStateOf(startManage) }
    val across = remember { AcrossLibraries(initial,term) }
    var fromSearch by remember { mutableStateOf(false) }
    var searchFromManager by remember { mutableStateOf(false) }
    val resultScroll=rememberLazyListState()
    DisposableEffect(across) { onDispose { across.stop() } }
    var multiList by remember { mutableStateOf(false) }
    var multiBook by remember { mutableStateOf(false) }
    val rulesRevision by RuleStore.revision.collectAsState()
    // The local source manager never needs to open the encrypted subscription vault.
    val needsBatches=page==PageKind.HUB
    LaunchedEffect(c,showSubscriptions,rulesRevision,needsBatches,reload) {
        if (!showSubscriptions) {
            withFrameNanos { }
            try {
                val next=withContext(Dispatchers.IO) { SourceIndex(Sources.list(c),c,needsBatches) }
                if(next.sites!==index.sites || needsBatches!=index.includeBatches || !loaded || reload>0 || !startManage)index=next
                loaded=true
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) { message="无法读取本机书源，已保留文件。请检查存储后重试。" }
        }
    }
    if (showSubscriptions) {
        RuleSubscriptions(openBook=open) { showSubscriptions=false }
        return
    }
    fun go(title: String, task: suspend () -> Unit) {
        if (job?.isActive == true) return
        busy = title
        message = ""
        job =
            scope.launch {
                try {
                    task()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: StepApproval) {
                    permission=e.site to ""
                    retry=title to task
                } catch (e: ExtraOrigin) {
                    permission = e.site to e.origin
                    retry = title to task
                } catch (e: Exception) {
                    message = sourceError(e)
                } finally {
                    busy = ""
                }
            }
    }
    fun back() {
        message = ""
        if (job?.isActive == true) {
            job?.cancel()
            return
        }
        if (sampleChapter!=null) {sampleChapter=null;return}
        if(directBook!=null && page==PageKind.BOOK && hit?.url==directBook.hit.url){close();return}
        when (page) {
            PageKind.EDIT, PageKind.IMPORT -> {
                page=if(fromSearch) PageKind.HUB else PageKind.SOURCES
                fromSearch=false
            }
            PageKind.BOOK -> {
                page = if (fromDiagnostic) PageKind.TEST else if (multiBook) PageKind.HUB else PageKind.RESULTS
                fromDiagnostic=false
                multiBook = false
            }
            PageKind.HUB -> if (!across.back()) {
                if (searchFromManager) {
                    page=PageKind.SOURCES
                    searchFromManager=false
                    across.range=initial
                } else close()
            }
            PageKind.RESULTS -> {
                if (stack.isNotEmpty()) view = stack.removeAt(stack.lastIndex)
                else {
                    page =
                        if (multiList) PageKind.HUB
                        else if (originManage) PageKind.SOURCES else PageKind.HUB
                    multiList = false
                }
            }
            PageKind.TEST -> if(initialDiagnostic!=null)close() else {page=PageKind.SOURCES;reload++}
            PageKind.SOURCES -> if (selection!=null) selection=null else if (startManage) close() else page = PageKind.HUB
            else -> close()
        }
    }
    fun load(
        site: ReadingSource,
        term: String,
        link: String = "",
        num: Int = 1,
        extend: Boolean = false,
        sub: Boolean = false,
    ) {
        go("正在读取 " + site.name) {
            val found = Catalog.find(c, site, term, link, num)
            if (sub) view?.let { stack.add(it) }
            if (!extend && !sub) stack.clear()
            val hits =
                if (extend) (view?.list?.items.orEmpty() + found.items).distinctBy { it.url }
                else found.items
            view = CatalogView(site, found.copy(items = hits), link, num, term)
            page = PageKind.RESULTS
        }
    }
    fun add(incoming: List<ReadingSource>) {
        go("保存书源") {
            val previous=editing?.takeIf {page==PageKind.EDIT}
            index = withContext(Dispatchers.IO) {
                val next=synchronized(Sources) {
                    val current=Sources.list(c)
                    if(previous==null)Sources.change(c,incoming)
                    else {
                        val old=current.firstOrNull {it.id==previous.id}
                        require(old===previous || old?.raw?.toString()==previous.raw.toString()){"书源已变更，返回管理页重试"}
                        Sources.change(c,current.map { if(it.id==previous.id)incoming.single() else it })
                    }
                }
                SourceIndex(next,c)
            }
            page = if (fromSearch) PageKind.HUB else PageKind.SOURCES
            fromSearch=false
            message = "已保存 " + incoming.size + " 个书源"
        }
    }
    suspend fun preview(raw: String) {
        incoming = withContext(Dispatchers.IO) {
            RuleLinks.read(c,raw).also { doc ->
                require(doc.items.any { it.site != null }) { "请在书源订阅中导入其他规则" }
                doc.items.forEach { it.problem }
            }
        }
        page = PageKind.IMPORT
    }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                go("读取书源文件") {
                    preview(
                        withContext(Dispatchers.IO) {
                            requireNotNull(c.contentResolver.openInputStream(uri)).use {
                                ReaderStore.decodeText(it.readLimited(16 shl 20))
                            }
                        }
                    )
                }
        }
    exportList?.let {sites->SourceFilePreview(sites,{exportList=null}) { message=it;exportList=null } }
    LaunchedEffect(directBook) {
        if(directBook!=null){
            val entry=directBook.hit
            val source=directBook.site
            view=CatalogView(source,Listing(listOf(entry)),"",1,"")
            hit=entry;chapters=emptyList();page=PageKind.BOOK
            if(entry.file.isBlank())go("正在获取目录"){chapters=WebRules.chapters(c,source,entry.url)}
        }
    }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(loaded,fromList) {
        if(fromList!=null && loaded && !started) {
            started=true
            val range=SearchMemory(c).pinned?:SearchScope.default(index)
            across.range=range
            across.terms=fromList.name
            across.exact=true
            val sites=range.select(index).mapNotNull {index.byId[it]}.filter {it.participation(c)==Participation.READY}
            if(!range.stale(index) && sites.isNotEmpty())across.start(c,scope,sites) else across.explain=true
        }
    }
    val caption =
        when (page) {
            PageKind.HUB -> when {
                across.picking -> "搜索范围"
                across.explain -> "参与明细"
                across.sent.isNotEmpty() -> "搜索结果"
                else -> "找书"
            }
            PageKind.TEST -> "书源检查"
            PageKind.SOURCES -> "书源管理"
            PageKind.EDIT -> if (editing == null) "添加书源" else "编辑书源"
            PageKind.IMPORT -> "选择要导入的书源"
            PageKind.RESULTS ->
                view?.list?.caption?.takeIf { it.isNotBlank() } ?: view?.site?.name.orEmpty()
            PageKind.BOOK -> if(sampleChapter==null)"书籍与章节" else "试读"
        }
    LibrarySheet(caption, ::back) {
        if(fromList!=null)Small("原书单  ·  "+fromList.name+"   "+fromList.author.ifBlank {"未标注作者，请自行核对"},Tide,lines=2)
        if (busy.isNotBlank())
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Small(busy, modifier = Modifier.weight(1f).padding(8.dp))
                TextButton(onClick = { job?.cancel() }) { Text("停止") }
            }
        if (message.isNotBlank())
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(Paper),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Small(message, modifier = Modifier.weight(1f).padding(12.dp), lines = 5)
                IconButton(onClick = { message = "" }) { Glyph(Mark.CLOSE, Quiet, 17.dp, "清除提示") }
            }
        when (page) {
            PageKind.TEST -> diagnostic?.let { site ->
                SourceDiagnostic(site,
                    edit={editing=site;editorKey++;page=PageKind.EDIT},
                    permissions={permission=site to it;retry=null},login={account=site},
                    open={entry->
                        fromDiagnostic=true
                        view=CatalogView(site,Listing(listOf(entry)),"",1,"")
                        hit=entry;chapters=emptyList();detailScroll.requestScrollToItem(0);page=PageKind.BOOK
                        go("正在获取目录") {chapters=WebRules.chapters(c,site,entry.url)}
                    })
            }
            PageKind.SOURCES -> if (!loaded) {
                if (message.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({message="";reload++}){Text("重新读取书源")}
            } else SourceManagement(index,query,{query=it},selection,{selection=it},busy.isEmpty(),
                subscriptions={showSubscriptions=true},
                edit={ editing=it; editorKey++; page=PageKind.EDIT },
                pick={ pick.launch(arrayOf("*/*")) },
            scan={value -> go("读取书源"){preview(value)}},
            listState=managerScroll,screen=sourceView,
                export={ ids ->
                    exportList=if(ids==null) index.sites else index.sites.filter { it.id in ids }
                },
                account={account=it},
                permission={ permission=it to ""; retry=null },
                search={site ->
                    across.home()
                    across.range=SearchScope.single(site)
                    searchFromManager=true
                    page=PageKind.HUB
                },
                test={site ->
                    originManage=true
                    if (site.mode=="legado") {diagnostic=site;page=PageKind.TEST}
                    else load(site,"")
                },
                change={ changes,ids ->
                    val previous=index
                    go("保存书源") {
                        index=changes.apply(c,previous,ids)
                        if(changes.orderKeys!=null || changes.position!=null){sourceView.sort.value=SiteOrder.SAVED;sourceView.reverse.value=false}
                        selection=null
                        message=(if (changes.remove) "已移除 " else "已更新 ")+ids.size+" 个书源"
                    }
                },
            )
            PageKind.EDIT ->
                key(editorKey) {
                    SourceEditor(
                        editing,
                        save = { add(listOf(it)) },
                        parse = { raw ->
                        go("读取书源") { preview(raw) }
                        },
                    )
                }
            PageKind.HUB -> if (!loaded || !index.includeBatches) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({message="";reload++}){Text("重新读取搜索范围")}
            } else SearchLibraries(
                    across,index,
                    onLocal=open,
                    onSources={page=PageKind.SOURCES},
                    onRules={showSubscriptions=true},
                    onEdit={fromSearch=true;editing=it;editorKey++;page=PageKind.EDIT},
                    onAccess={site,address->permission=site to address; retry=null},
                    onLogin={account=it},
                    discover={site,url-> originManage=false;load(site,"",url)},
                    onList = { row ->
                        stack.clear()
                        view =
                            CatalogView(row.site, requireNotNull(row.listing), "", row.number, across.sent)
                        multiList = true
                        page = PageKind.RESULTS
                    },
                    onBook = { row, entry ->
                        view =
                            CatalogView(row.site, requireNotNull(row.listing), "", row.number, across.sent)
                        hit = entry
                        chapters = emptyList()
                        multiBook = true
                        detailScroll.requestScrollToItem(0);page=PageKind.BOOK
                        if (entry.file.isEmpty())
                            go("正在获取目录") { chapters = WebRules.chapters(c, row.site, entry.url) }
                    },
                )
            PageKind.IMPORT -> incoming?.let { ImportSources(it, ::add) }
            PageKind.RESULTS ->
                view?.let { screen ->
                    val listing = screen.list
                    val site = screen.site
                    val content = resultScroll
                    LazyColumn(
                        Modifier.weight(1f),
                        state = content,
                        contentPadding = PaddingValues(bottom = 25.dp),
                    ) {
                        item { Section(listing.items.size.toString() + " 条结果", "返回") { back() } }
                        if (listing.items.isEmpty()) item { Notice("没有可显示的结果。请确认关键词、目录格式和书源解析规则。") }
                        items(listing.items) { entry ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        if (entry.sub) load(site, "", entry.url, sub = true)
                                        else {
                                            hit = entry
                                            chapters = emptyList()
                                            detailScroll.requestScrollToItem(0);page=PageKind.BOOK
                                            if (entry.file.isEmpty())
                                                go("正在获取目录") {
                                                    chapters = WebRules.chapters(c, site, entry.url)
                                                }
                                        }
                                    }
                                    .padding(vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (entry.sub) Badge(Mark.LIBRARY, Tide, SoftSea, 43.dp)
                                else
                                    BookLandscape(
                                        entry.title.hashCode(),
                                        Modifier.size(44.dp, 64.dp).clip(RoundedCornerShape(6.dp)),
                                    )
                                Column(
                                    Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Strong(entry.title, 17, lines = 2)
                                    if (entry.author.isNotEmpty()) Small(entry.author, lines = 1)
                                    if (entry.latest.isNotEmpty())
                                        Small("最新 · " + entry.latest, Tide, lines = 1)
                                }
                                Tag(
                                    if (entry.sub) "目录"
                                    else entry.file.uppercase().ifBlank { site.kind }
                                )
                            }
                            HorizontalDivider(color = Line)
                        }
                        if (listing.next.isNotEmpty())
                            item {
                                TextButton(
                                    onClick = {
                                        load(
                                            site,
                                            screen.term,
                                            if (site.mode == "legado") screen.location
                                            else listing.next,
                                            screen.page + 1,
                                            extend = true,
                                        )
                                    },
                                    Modifier.fillMaxWidth(),
                                ) {
                                    Text("加载下一页")
                                }
                            }
                    }
                }
            PageKind.BOOK -> {
                val entry = hit ?: return@LibrarySheet
                val site = view?.site ?: return@LibrarySheet
                var reverse by remember { mutableStateOf(false) }
                val shelfRevision by ReaderStore.rev.collectAsState()
                val local by produceState<Volume?>(null,shelfRevision,site.id,entry.url) {
                    value=withContext(Dispatchers.IO) {runCatching {ReaderStore.load(c,EditionJournal.resolve(c,Serials.id(site,entry)))}.getOrNull()?.takeUnless {it.secret || it.archived}}
                }
                var grouping by remember {mutableStateOf(false)}
                var findChapter by remember {mutableStateOf("")}
                var group by remember {mutableStateOf("")}
                fun trial(at:Int) {
                    go("读取试读章节") {
                        val data=WebRules.read(c,site,chapters[at],chapters.mapTo(hashSetOf()){it.url})
                        sampleChapter=at to data
                    }
                }
                fun join(destination:String) {
                    go("加入书架") {
                        val volume=Serials.add(c,site,entry,chapters,0,startReading=false)
                        if (destination.isNotBlank()) ShelfFolders.move(c,listOf(volume),destination)
                        message="已加入书架"+destination.takeIf { it.isNotBlank() }?.let {" · "+it}.orEmpty()
                    }
                }
                fun run(i: Int) {
                    go(if (entry.file.isBlank()) "添加书籍并缓存章节" else "正在下载并导入") {
                        if (entry.file.isBlank()) {
                            val volume = Serials.add(c, site, entry, chapters, i)
                            if (i > 0 && i in volume.pages.indices)
                                ReaderStore.rememberAt(
                                    c,
                                    volume,
                                    page = i,
                                    location = "",
                                    offset = 0,
                                    percent = -1,
                                )
                            open(volume)
                        } else {
                            val status = Catalog.download(c, site, entry)
                            message = status
                            if (status.startsWith("已导入")) ReaderStore.current(c)?.let(open)
                        }
                    }
                }
                if(grouping) {
                    val groups=remember(shelfRevision) {ShelfFolders.names(c).sorted()}
                    AlertDialog(onDismissRequest={grouping=false},title={Text("加入分组")},text={
                        Column {
                            OutlinedTextField(group,{group=it.take(40)},singleLine=true,label={Text("分组名，可新建")})
                            LazyColumn(Modifier.heightIn(max=230.dp)) {
                                items(groups) { label -> TextButton({group=label}) {Text(label)} }
                            }
                        }
                    },confirmButton={TextButton({grouping=false;join(group.trim())},enabled=group.isNotBlank()){Text("加入")}},
                        dismissButton={TextButton({grouping=false}){Text("取消")}})
                }
                val previewData=sampleChapter
                if(previewData!=null) {
                    key(previewData.first) {
                        FirstLook(site,chapters[previewData.first],previewData.second,previewData.first,chapters.size,
                            {sampleChapter=null},{at -> trial(at)},{run(previewData.first)},busy.isEmpty())
                    }
                    return@LibrarySheet
                }
                val choices=remember(chapters,findChapter,reverse) {
                    chapters.indices.filter {chapters[it].name.contains(findChapter.trim(),true)}
                        .let {if(reverse)it.reversed() else it}
                }
                LazyColumn(Modifier.weight(1f), state=detailScroll,contentPadding = PaddingValues(bottom = 25.dp)) {
                    item {
                        PanelBox(color = Paper) {
                            Strong(entry.title, 22, lines = 3)
                            Small(
                                listOf(entry.author, site.name, entry.file.uppercase())
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · "),
                                lines = 3,
                            )
                            if (entry.info.isNotBlank()) {
                                Spacer(Modifier.height(10.dp))
                                Small(entry.info, lines = 7)
                            }
                            if (entry.file.isNotBlank()) Small(Uri.parse(entry.url).host.orEmpty())
                            Spacer(Modifier.height(12.dp))
                            val owned=local
                            if(owned!=null) Small("书架中  ·  已读 "+owned.progress+"%",Tide)
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                if(owned!=null) Button({open(owned)}) {Text("继续阅读")}
                                else if(entry.file.isNotEmpty()) Button({run(0)},enabled=busy.isEmpty()){Text("下载并阅读")}
                                else {
                                    Button({trial(0)},enabled=busy.isEmpty() && chapters.isNotEmpty()){Text("试读")}
                                    OutlinedButton({join("")},enabled=busy.isEmpty() && chapters.isNotEmpty()){Text("加入书架")}
                                    TextButton({grouping=true},enabled=busy.isEmpty() && chapters.isNotEmpty()){Text("加入分组")}
                                }
                            }
                            if(entry.file.isBlank()) {
                                Row(Modifier.horizontalScroll(rememberScrollState())) {
                                    TextButton({
                                        across.home();across.terms=entry.title
                                        across.range=SearchScope(all=true);across.exact=true
                                        multiBook=false;fromDiagnostic=false;page=PageKind.HUB
                                    },enabled=busy.isEmpty()){Text("查找其他版本")}
                                    TextButton({go("正在获取目录"){chapters=WebRules.chapters(c,site,entry.url)}},enabled=busy.isEmpty()){
                                        Text("重新获取目录")
                                    }
                                    TextButton({account=site}){Text("站点登录")}
                                }
                                if(owned==null) Small("试读不会保存在书架，点章节可从该章试读。",lines=2)
                            }
                        }
                    }
                    if (chapters.isNotEmpty()) {
                        item {
                            Section("目录 · " + chapters.size + " 章", if (reverse) "正序" else "倒序") {
                                reverse = !reverse
                            }
                        }
                        if (chapters.size>12) item {
                            OutlinedTextField(findChapter,{findChapter=it.take(100)},Modifier.fillMaxWidth(),singleLine=true,
                                label={Text("筛选 "+choices.size+" 章")})
                        }
                        items(choices,key={it}) { i ->
                            Text(
                                chapters[i].name,
                                Modifier.fillMaxWidth()
                                    .clickable { if(local!=null)run(i) else trial(i) }
                                    .padding(vertical = 15.dp),
                                fontSize = 16.sp,
                            )
                            HorizontalDivider(color = Line)
                        }
                    }
                }
            }
        }
    }
    account?.let { site -> CatalogLogin(site) {
        account=null
        go("更新账号状态") { index=withContext(Dispatchers.IO){SourceIndex(Sources.list(c),c)} }
    } }
    permission?.let { (site, origin) ->
        RulePermissionDialog(site,origin,close={permission=null; retry=null}) { approved ->
            permission=null
            val repeat = retry
            retry=null
            go("更新访问权限") {
                index = withContext(Dispatchers.IO) { SourceIndex(Sources.list(c),c) }
                if ((approved || (origin.isBlank() && RuleAccess.granted(c,site))) && repeat!=null) repeat.second()
                else message = "已保存这条书源的权限"
            }
        }
    }

}

@Composable
private fun ColumnScope.FirstLook(site:ReadingSource,chapter:WebChapter,data:Segment,
    at:Int,count:Int,close:()->Unit,go:(Int)->Unit,add:()->Unit,idle:Boolean) {
    val c=LocalContext.current
    Section(chapter.name,"返回目录",close)
    LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(vertical=12.dp)) {
        if(site.comic) items(data.images) { href ->
            val image by produceState<android.graphics.Bitmap?>(null,href) {
                value=withContext(Dispatchers.IO) {
                    val file=File.createTempFile("trial-", ".img",c.cacheDir)
                    try {
                        BookNet.download(c,site,href,file,true)
                        BookFiles.bitmap(file,1080)
                    } catch(e: CancellationException) { throw e }
                    catch(_:Exception){null}
                    finally {file.delete()}
                }
            }
            val bitmap=image
            if(bitmap!=null) Image(bitmap.asImageBitmap(),null,Modifier.fillMaxWidth(),
                contentScale=androidx.compose.ui.layout.ContentScale.FillWidth)
            else Small("试读图片 · 等待载入或检查书源图片权限")
        } else {
            val paragraphs=data.body.lineSequence().flatMap { it.chunked(1600).asSequence() }.toList()
            items(paragraphs) { value ->
                Text("　　"+value,Modifier.padding(vertical=5.dp),fontSize=19.sp,lineHeight=33.sp,color=Print)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical=9.dp),horizontalArrangement=Arrangement.SpaceBetween) {
        TextButton({go(at-1)},enabled=at>0 && idle){Text("上一章")}
        Button(add,enabled=idle){Text("加入并继续阅读")}
        TextButton({go(at+1)},enabled=at+1<count && idle){Text("下一章")}
    }
}
