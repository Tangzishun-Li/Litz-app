package site.litzs.pulse.ui

import android.net.Uri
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
import site.litzs.pulse.widget.BookWidgets
import site.litzs.pulse.widget.FOLLOW_TAB
import site.litzs.pulse.widget.READING_FOLLOW
import site.litzs.pulse.widget.ShelfCards

internal enum class ShelfPanel {
    SERIES, BATCH, CHECK, EDITIONS, DIAGNOSE, JOURNAL, FILTER,
    ADD, DETAILS, LISTS, CACHE, DAV, EXPORT, AUDIO,
    SYNC, WEB_LIBRARY,
    ADD_RULE, ADD_SOURCE, FOLDERS, CREATE_FOLDER,
    ORDER,
    HISTORY,
    ENTRY,
    INFO,
    GROUP,
    REMOVE,
    SCAN,
    SEARCH,
    BACKUP,
    REMOTE,
    SOURCES,
    RULES,
}

// Decode folder settings and build the index once per shelf revision, off the UI thread.
private class ShelfInventory(c:android.content.Context,val books:List<Volume>) {
    val public=books.filterNot {it.archived || it.secret}
    val names=ShelfFolders.list(c,books,true)
    val publicNames=names-ShelfFolders.confidential(c)
    val styles=publicNames.associateWith {ShelfFolders.style(c,it)}
    val visible=publicNames.filter {styles.getValue(it).visible}
    val nonempty=ShelfLogic.builtin.filter {g->g=="全部" || public.any {ShelfLogic.matches(it,g)}}
    val series=public.any {it.series.isNotBlank()}
}

@Composable
internal fun Bookshelf(
    active: Boolean = true,
    followWidget: Int = 0,
    consumeFollow: () -> Unit = {},
    read: () -> Unit,
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = remember { c.getSharedPreferences("library_edition", 0) }
    val rev by ReaderStore.rev.collectAsState()
    val unlocked by PrivateShelf.unlocked.collectAsState()
    var migrationMessage by remember {mutableStateOf("")}
    val snapshot by produceState<ShelfInventory?>(null,rev) {
        value=withContext(Dispatchers.IO) {
            runCatching {ShelfFolders.snapshotLegacy(c)}.onFailure {migrationMessage="整理分组前未能保存快照，仍沿用原书架"}
            ShelfInventory(c,ReaderStore.inventory(c))
        }
    }
    val books=snapshot?.books
    val inventory=books.orEmpty()
    val visibleBooks=snapshot?.public.orEmpty()
    var controls by remember {mutableStateOf(ShelfOptions.read(p))}
    fun prefs(value:ShelfOptions) {
        controls=value
        value.save(p)
    }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(if(controls.folders)"文件夹" else "全部") }
    var managing by rememberSaveable {mutableStateOf(false)}
    var sorting by rememberSaveable {mutableStateOf(false)}
    var refreshing by remember {mutableStateOf(false)}
    val all=remember(inventory,filter,unlocked) {
        when(filter) {
            "私密" -> if(unlocked) inventory.filter {it.secret && !it.archived} else emptyList()
            "已下架" -> inventory.filter {it.archived && (!it.secret || unlocked)}
            else -> visibleBooks
        }
    }
    var keywords by rememberSaveable { mutableStateOf(false) }
    var panel by remember { mutableStateOf<ShelfPanel?>(null) }
    var focused by remember { mutableStateOf<Volume?>(null) }
    var testing by remember {mutableStateOf<ReadingSource?>(null)}
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var scanDetails by remember {mutableStateOf(emptyMap<Uri,ScanInfo>())}
    var scan by remember { mutableStateOf(listOf<Pair<String, Uri>>()) }
    var busy by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val groups=if(unlocked)snapshot?.names.orEmpty() else snapshot?.publicNames.orEmpty()
    val visible=snapshot?.visible.orEmpty()
    val audioRevision by AudioBooks.revision.collectAsState()
    val parts by Part.revision.collectAsState()
    val audioOn=remember(parts){AudioBooks.enabled(c)}
    val hasBooks=remember(audioRevision,audioOn){audioOn && AudioBooks.ids(c).isNotEmpty()}
    val tabs=remember(snapshot,controls.folders,controls.hideEmpty,hasBooks,filter == FOLLOW_TAB) {
        buildList {
            if (controls.folders) add("文件夹")
            val defaults=if(controls.hideEmpty)snapshot?.nonempty ?: listOf("全部") else ShelfLogic.builtin
            addAll(defaults.filter { it=="全部" || it=="在读" })
            if(!controls.folders)addAll(visible.map {FOLDER+it})
            if(snapshot?.series==true)add("系列")
            if(hasBooks)add("有声书")
            addAll(defaults.filterNot { it=="全部" || it=="在读" })
            if (filter == FOLLOW_TAB && FOLLOW_TAB !in defaults) add(FOLLOW_TAB)
        }
    }
    val category=filter.takeIf {it in tabs || it.startsWith(FOLDER) || it.startsWith(SERIES) ||
        it=="系列" || it=="已下架" || (it=="私密" && unlocked)} ?: "全部"
    var refinement by rememberSaveable(filter,unlocked,stateSaver=shelfFilterSaver) { mutableStateOf(ShelfFilter()) }
    var review by rememberSaveable {mutableStateOf(false)}
    val reviewing=review && managing && !sorting
    val style=remember(category,snapshot) {
        val key=ShelfLogic.key(category)
        snapshot?.styles?.get(key) ?: ShelfFolders.style(c,key)
    }
    val term=query.trim()
    val retainedSearch=remember(keywords,term,unlocked) {
        if(keywords && !unlocked)AcrossLibraries(initialTerm=term) else null
    }
    // Do not display an empty one-cell placeholder while a group is being
    // projected. That resets LazyGridState before it can restore a deep position.
    val ordered by key(category,unlocked) { produceState<List<Volume>?>(null,all,controls.sort,controls.reversed,style,books==null) {
        if(books==null)return@produceState
        val selection=if(category=="文件夹" || category=="系列")"全部" else category
        value=withContext(Dispatchers.Default){ShelfLogic.order(all,selection,controls.sort,controls.reversed,style)}
    } }
    val matches by key(category,unlocked,term,refinement) { produceState<List<Volume>?>(null,ordered) {
        val list=ordered ?: return@produceState
        if(term.isNotBlank() && list.size>200)delay(80)
        value=if(term.isBlank() && !refinement.active)list else
            withContext(Dispatchers.Default){ShelfLogic.search(list,term,refinement)}
    } }
    val last = ReaderStore.last(c)
    val recent=remember(visibleBooks,last) { visibleBooks.find {it.id==last && !it.quiet} ?: visibleBooks.firstOrNull {it.opened>0 && !it.quiet} }
    val byId=remember(all) {all.associateBy {it.id}}
    val selectedBooks=remember(byId,selected) { selected.mapNotNull {byId[it]} }
    val show=if(reviewing)selectedBooks else matches.orEmpty()
    val chosen=focused?.let {byId[it.id]}
    val targets=if(managing && focused==null)selectedBooks else listOfNotNull(chosen)
    var pendingUnlock by remember { mutableStateOf<(() -> Unit)?>(null) }
    val unlock=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){ result->
        val action=pendingUnlock
        pendingUnlock=null
        if (result.resultCode==android.app.Activity.RESULT_OK && action!=null) {PrivateShelf.open();action()}
        else msg="未解锁私密书架"
    }
    @Suppress("DEPRECATION")
    fun authenticate(action:()->Unit) {
        if(PrivateShelf.unlocked.value){action();return}
        val keyguard=c.getSystemService(android.app.KeyguardManager::class.java)
        val intent=keyguard?.createConfirmDeviceCredentialIntent("私密书架","使用本机锁屏凭据确认")
        if(intent==null) { msg="请先在手机里设置锁屏密码，再使用私密书架";return }
        pendingUnlock=action
        runCatching {unlock.launch(intent)}.onFailure {pendingUnlock=null;msg="无法启动系统验证"}
    }
    fun exitManagement() {managing=false;selected=emptyList();sorting=false;review=false}
    LaunchedEffect(unlocked) {
        if (!unlocked && filter=="私密") {
            filter="全部";panel=null;focused=null;exitManagement();query="";keywords=false
        }
    }
    LaunchedEffect(books,selected,reviewing,category) {
        if(books!=null && selectedBooks.size!=selected.size)selected=selectedBooks.map {it.id}
        if(reviewing && selected.isEmpty())review=false
    }
    fun changeCategory(next:String) {
        if(next=="有声书"){panel=ShelfPanel.AUDIO;return}
        if(next!=filter && filter in setOf("私密","已下架")) {query="";keywords=false}
        if (next!=filter && managing) {selected=emptyList();sorting=false;review=false}
        filter=next
        if(next in setOf("文件夹","系列"))exitManagement()
    }
    fun close() {
        focused = null
        panel = null
    }
    LaunchedEffect(active, followWidget) {
        if (!active || followWidget <= 0) return@LaunchedEffect
        if (Part.READER.enabled(c) && BookWidgets.owns(c, followWidget) &&
            BookWidgets.face(c, followWidget).kind == READING_FOLLOW) {
            close()
            exitManagement()
            pendingUnlock = null
            keywords = false
            query = ""
            refinement = ShelfFilter()
            changeCategory(FOLLOW_TAB)
        }
        consumeFollow()
    }
    fun work(label: String, task: suspend () -> String) {
        if (job?.isActive == true) return
        close()
        busy = label
        msg = ""
        job =
            scope.launch {
                try {
                    msg = task()
                } catch (e: CancellationException) {
                    msg = "已停止"
                    throw e
                } catch (e: Exception) {
                    msg =
                        if (e is IllegalArgumentException || e is IllegalStateException)
                            e.message.orEmpty().take(140)
                        else "未能完成，请检查文件和可用空间"
                } finally {
                    busy = ""
                }
            }
    }
    fun toggle(v: Volume) {
        selected = if (v.id in selected) selected - v.id else selected + v.id
    }
    fun start(v: Volume) {
        if (managing && panel==null) {
            toggle(v)
            return
        }
        val current=ReaderStore.progress(c,v)
        if(current.archived || (current.secret && !PrivateShelf.unlocked.value)) {
            msg="这本书已下架或锁定，请重新选择"
            return
        }
        close()
        ReaderStore.rememberAt(c, current, opened = true)
        read()
    }
    fun add(items: List<Pair<String?, Uri>>,byName:Boolean=false) {
        if (items.isEmpty()) return
        work("准备导入") {
            var count = 0
            var dup = 0
            val errors = mutableListOf<String>()
            for ((i, pair) in items.distinctBy { it.second }.withIndex()) {
                busy = "导入 " + (i + 1) + " / " + items.size
                try {
                    val state = ReaderStore.importBook(c, pair.second, pair.first,preferFileName=byName)
                    if (state.startsWith("已在书架")) dup++ else count++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors +=
                        if (e is IllegalArgumentException || e is IllegalStateException)
                            e.message.orEmpty().take(70)
                        else "文件无效、受保护或损坏"
                }
            }
            filter = "全部"
            query = ""
            keywords = false
            listOfNotNull(
                    "已导入 " + count + " 本",
                    if (dup > 0) "重复 " + dup + " 本" else null,
                    if (errors.isNotEmpty())
                        "失败 " + errors.size + " 本。" + errors.distinct().take(3).joinToString("。")
                    else null,
                )
                .joinToString("  ·  ")
        }
    }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
            add(it.map { uri -> null to uri })
        }
    val tree =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null)
                work("扫描所选文件夹") {
                    val metadata=hashMapOf<Uri,ScanInfo>()
                    scan=BookFiles.scan(c,uri,records=metadata)
                    scanDetails=metadata
                    if (scan.isNotEmpty()) {
                        panel = ShelfPanel.SCAN
                        ""
                    } else "这个文件夹中没有支持的图书"
                }
        }
    val comicTree =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null)
                work("正在整理漫画文件夹") {
                    val state = BookFiles.comicFolder(c, uri) { busy = it }
                    filter = "漫画"
                    query = ""
                    keywords = false
                    state
                }
        }
    val backup =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            if (uri != null) work("正在备份本地书库") { BookTransfer.pack(c, visibleBooks, uri) }
        }
    val restore =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) work("合并备份，不覆盖已有书籍") { BookTransfer.restore(c, uri) }
        }
    val cover =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val v = chosen
            if (uri != null && v != null)
                work("保存封面") {
                    BookFiles.setCover(c, v, uri)
                    "封面已更新"
                }
        }
    fun check(list:List<Volume>) {
        work("正在查更") {
            refreshing=true
            try {ShelfLogic.check(c,list,onProgress={busy=it})}
            finally { refreshing=false }
        }
    }
    fun refresh()=check(if(!keywords && (category=="文件夹" || category=="系列")) visibleBooks else show)
    val shelfReturn = rememberLocalReturn(
        enabled = active && panel == null && (managing || keywords || category !in setOf("全部","文件夹") ||
            controls.folders && category != "文件夹"),
        target = when {
            reviewing -> "review"
            managing -> "manage"
            keywords -> "search"
            else -> "category:$category"
        },
    ) {
        when {
            reviewing -> review=false
            managing -> exitManagement()
            keywords -> {keywords=false;query="";refinement=ShelfFilter()}
            category.startsWith(SERIES) -> filter="系列"
            else -> filter=if(controls.folders)"文件夹" else "全部"
        }
    }
    Column(Modifier.fillMaxSize().localReturn(shelfReturn)) {
        ShelfHeader(visibleBooks,show,category,tabs,controls,style,managing,sorting,selected,keywords,query,unlocked,
            select={selected=it},manage={if(managing)exitManagement() else {
                if(category=="文件夹" || category=="系列")filter="全部"
                managing=true
            }},sortMode={sorting=!sorting;selected=emptyList()},
            categoryChange=::changeCategory,show={panel=it},
            keyword={keywords=it;if(!it){query="";refinement=ShelfFilter()}},search={query=it.take(120)},
            update=::prefs,unlock={authenticate {changeCategory("私密")}},
            recent=recent,read=::start,folders=visible,refinement=refinement,
            reviewing=reviewing,review={review=!review})
        if (busy.isNotBlank()) Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
            Small(busy,modifier=Modifier.weight(1f).padding(8.dp))
            TextButton({job?.cancel()}){Text("停止")}
        }
        val message=msg.ifBlank {migrationMessage}
        if(message.isNotBlank()) Row(Modifier.fillMaxWidth().padding(horizontal=16.dp).background(SoftSea,RoundedCornerShape(12.dp)),
            verticalAlignment=Alignment.CenterVertically) {
            Small(message,Tide,Modifier.weight(1f).padding(10.dp),lines=4)
            IconButton({msg="";migrationMessage=""}) { Glyph(Mark.CLOSE,Tide,17.dp,"关闭消息") }
        }
        if (books==null)LinearProgressIndicator(Modifier.fillMaxWidth())
        else ShelfGrid(show,visibleBooks,visible,category,controls,category=="文件夹" && !keywords,category=="系列" && !keywords,
            managing,sorting,selected,refreshing,select={selected=it},details={focused=it;panel=ShelfPanel.ENTRY},read={v->
                if(category=="已下架" && !managing){managing=true;toggle(v)}
                else if(!sorting)start(v)
            },hold={v->
                if(controls.longSelect || category=="已下架"){managing=true;toggle(v)}
                else {focused=v;panel=ShelfPanel.ENTRY}
            },categoryChange=::changeCategory,show={panel=it},refresh=::refresh,preparing=matches==null && !reviewing,
            searching=term.isNotBlank() || refinement.active,reviewing=reviewing,styles=snapshot?.styles.orEmpty(),
            query=term,refinement=refinement,retry={check(listOf(it))})
    }
    when (panel) {
        ShelfPanel.FILTER -> ShelfFilters(ordered.orEmpty(),query,refinement,::close) {
            refinement=it
            close()
        }
        ShelfPanel.JOURNAL -> ReadingJournalDesk(::close,public=remember(visibleBooks){visibleBooks.mapTo(hashSetOf()){it.id}})
        ShelfPanel.SYNC -> CloudLibrary(::close)
        ShelfPanel.WEB_LIBRARY -> WebLibrarySheet(::close)
        ShelfPanel.AUDIO -> AudioShelf(::close)
        ShelfPanel.CREATE_FOLDER, ShelfPanel.FOLDERS ->
            FolderManager(inventory.filter { !it.archived && (!it.secret || unlocked) }, groups, panel == ShelfPanel.CREATE_FOLDER, category.takeIf {it.startsWith(FOLDER)}?.removePrefix(FOLDER).orEmpty(), ::close,::authenticate) { name ->
                filter = when {
                    name.isBlank()->"全部"
                    name in ShelfFolders.confidential(c)->"私密"
                    else->FOLDER+name
                }
                exitManagement()
                keywords = false
                query = ""
                close()
            }
        ShelfPanel.EXPORT -> ExportCenter(targets,::close)
        ShelfPanel.DAV -> RemoteLibraryDesk(::close,goShelf=::close)
        ShelfPanel.CACHE -> CacheCenter(visibleBooks,if(managing)targets else show,::close)
        ShelfPanel.DETAILS -> DetailLinksDesk(::close,::start)
        ShelfPanel.LISTS -> BookListDesk(visibleBooks,if(managing)targets else show,::close,::start)
        ShelfPanel.ADD ->
            LibrarySheet("添加到书房", ::close) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Strong("添加书",17,Tide)
                    Shortcut(Mark.ADD,"选择文件","支持多选，自动跳过重复书籍"){pick.launch(arrayOf("*/*"))}
                    Shortcut(Mark.SEARCH,"在线找书","从已启用的书源或 OPDS 书库挑选",Plum,SoftPlum){panel=ShelfPanel.REMOTE}
                    Shortcut(Mark.SERVER,"远程书库","浏览 WebDAV 文件夹，批量导入图书",Tide,SoftSea){panel=ShelfPanel.DAV}
                    Shortcut(Mark.READ,"详情地址加书","一行一个链接，逐条匹配书源",Tide,SoftSea){panel=ShelfPanel.DETAILS}
                    Shortcut(Mark.LIBRARY,"扫描文件夹","包含子文件夹，预览后勾选导入"){tree.launch(null)}
                    Shortcut(Mark.GRID,"漫画文件夹成册","按子目录和图片文件名排序，保留原图",Copper,SoftOrange){comicTree.launch(null)}
                    if(audioOn)Shortcut(Mark.MUSIC,"添加有声书","从手机歌单选择，按集保存续听位置",Tide,SoftSea){panel=ShelfPanel.AUDIO}
                    Strong("添加来源",17,Tide)
                    Shortcut(Mark.CLOUD,"添加书源","粘贴链接、JSON 或填写自建书库",Tide,SoftSea){panel=ShelfPanel.ADD_SOURCE}
                    Shortcut(Mark.BOOKMARK,"添加订阅","保存规则订阅，按需更新",Plum,SoftPlum){panel=ShelfPanel.ADD_RULE}
                    Strong("整理与备份",17,Tide)
                    Shortcut(Mark.FOLDER,"新建文件夹","分类整理本地藏书和连载",Copper,SoftOrange){panel=ShelfPanel.CREATE_FOLDER}
                    Shortcut(Mark.SEND,"书单互通","导入或分享「阅读」书单，只含书名、作者和简介"){panel=ShelfPanel.LISTS}
                    Shortcut(Mark.COPY,"导入或导出备份","保存本地书、阅读位置和批注",Copper,SoftOrange){panel=ShelfPanel.BACKUP}
                    TextButton(onClick = {
                        work("准备试读") {
                            val v = sample(c)
                            start(v)
                            ""
                        }
                    }) { Text("离线试读  ·  北岬来信") }
                    Notice(BookFiles.supported + "。请选择无 DRM 保护的文件。导入后书籍保存在本机，原文件可自行保留。")
                }
            }
        ShelfPanel.SCAN ->
            ScanList(scan,scanDetails,::close) {items,byName->
                add(items,byName)
                scanDetails=emptyMap()
                scan=emptyList()
            }
        ShelfPanel.BACKUP ->
            LibrarySheet("书库备份", ::close) {
                Shortcut(Mark.CLOUD, "云端书库", "加密同步收藏、书源与阅读进度", Tide, SoftSea) {
                    panel = ShelfPanel.SYNC
                }
                Shortcut(Mark.LIBRARY,"书单互通","导入书目、查找版本、导出阅读书单"){panel=ShelfPanel.LISTS}
                Shortcut(Mark.SEND, "导出本地书库", "原书、封面、分组、进度、阅读时长和笔记") {
                    backup.launch("Litz-书库-" + LocalDate.now() + ".zip")
                }
                Shortcut(Mark.COPY, "合并备份", "保留手机上已有的书籍和阅读记录", Tide, SoftSea) {
                    restore.launch(arrayOf("*/*"))
                }
                Notice("备份为未加密的 ZIP，请妥善保管。可选择系统文件选择器里的网盘或 NAS 目录。在线连载、书源和连接凭据不在备份中。")
            }
        ShelfPanel.ORDER -> ShelfOptionsSheet(controls,category,style,::close){ options,local ->
            if(options.folders!=controls.folders)filter=if(options.folders)"文件夹" else "全部"
            prefs(options)
            ShelfFolders.customize(c,ShelfLogic.key(category),local)
            close()
        }
        ShelfPanel.SERIES -> SeriesDialog(targets,::close) { list,name->
            ShelfFolders.series(c,list,name)
            exitManagement()
            if(name.isNotBlank())filter=SERIES+name
            close()
        }
        ShelfPanel.CHECK -> LibrarySheet("连载查更",::close) {
            val failed=visibleBooks.filter {it.failed}
            Shortcut(Mark.REFRESH,"检查当前组",category+"  ·  "+show.count { it.online }+" 本连载"){refresh()}
            Shortcut(Mark.LIBRARY,"检查全部连载","合并重复分组，每本只请求一次"){check(visibleBooks)}
            Shortcut(Mark.ALERT,"重试失败项","共 "+failed.size+" 本"){check(failed)}
            TextButton({
                ReaderStore.prefs(c).edit().apply { show.forEach {putInt(it.id+"new",0)} }.apply()
                ReaderStore.rev.value++
                ShelfCards.redrawReadingUpdates(c)
                close()
            }){Text("清除当前组新增标记")}
            var monitor by remember { mutableStateOf(Serials.monitoring(c)) }
            BookSwitch("自动检查",monitor,"约每 8 小时，跳过私密、已读完、暂停查更和停用分组的书"){monitor=it;Serials.schedule(c,it)}
        }
        ShelfPanel.EDITIONS -> BatchEditions(targets,::close)
        ShelfPanel.BATCH -> BatchActions(targets,category,::close,show={panel=it},
            check={check(targets)},authenticate=::authenticate,done={msg=it;exitManagement();close()})
        ShelfPanel.REMOVE ->
            AlertDialog(
                onDismissRequest = ::close,
                title = { Text("从书架移除？") },
                text = { Text("移除这 " + targets.size + " 本书的应用内副本、书签和笔记。你原来的文件会保留。") },
                dismissButton = { TextButton(onClick = ::close) { Text("取消") } },
                confirmButton = {
                    TextButton(
                        onClick = {
                            work("正在移除") {
                                targets.forEach { ReaderStore.remove(c, it) }
                                exitManagement()
                                "已移除 " + targets.size + " 本书"
                            }
                        }
                    ) {
                        Text("移除", color = Copper)
                    }
                },
            )
        ShelfPanel.GROUP -> MembershipDialog(groups,targets,::close) { destinations,how ->
            work("正在整理分组") {
                withContext(Dispatchers.IO) {ShelfFolders.assign(c,targets,destinations,how)}
                exitManagement()
                if(how!=Membership.REMOVE && destinations.isNotEmpty()) {
                    filter=if(destinations.any {it in ShelfFolders.confidential(c)})"私密" else FOLDER+destinations.first()
                    keywords=false
                    query=""
                    refinement=ShelfFilter()
                }
                "已整理 "+targets.size+" 本书"
            }
        }
        ShelfPanel.INFO ->
            chosen?.let { v -> LibrarySheet("阅读记录", ::close, v.title) { BookReport(v) } }
        ShelfPanel.ENTRY ->
            chosen?.let { v ->
                ManageBook(
                    v,
                    ::close,
                    onRead = { start(v) },
                    group = { panel = ShelfPanel.GROUP },
                    report = { panel = ShelfPanel.INFO },
                    cover = { cover.launch(arrayOf("image/*")) },
                    delete = { panel = ShelfPanel.REMOVE },
                    export = { panel=ShelfPanel.EXPORT },
                    series={panel=ShelfPanel.SERIES},
                    archive={ShelfFolders.flags(c,listOf(v),"archived",true);close();msg="已下架，在书架菜单中可恢复"},
                    search={value->keywords=true;query=value;panel=ShelfPanel.REMOTE},
                            diagnostic={testing=it;panel=ShelfPanel.DIAGNOSE},
                    edit = { title, author ->
                        work("保存书籍信息") {
                            withContext(Dispatchers.IO) {
                                ReaderStore.write(c, v.copy(title = title, author = author))
                            }
                            ReaderStore.updated(c)
                            "书籍信息已更新"
                        }
                    },
                )
            }
        ShelfPanel.HISTORY -> ReadingHistory(visibleBooks.filterNot { it.quiet }, ::close, ::start)
        ShelfPanel.SEARCH ->
            LibrarySearch(visibleBooks.filterNot { it.quiet }, query, ::close) { v, i, keyword ->
                ReaderStore.rememberAt(
                    c,
                    v,
                    page = i,
                    offset = 0,
                    location = "",
                    percent = -1,
                    opened = true,
                )
                LibraryRequest.query = v.id to keyword
                close()
                read()
            }
        ShelfPanel.RULES, ShelfPanel.ADD_RULE ->
            RuleSubscriptions(addImmediately = panel == ShelfPanel.ADD_RULE, openBook=::start) { close() }
        ShelfPanel.DIAGNOSE -> testing?.let { site->
            OnlineLibrary(true,{panel=ShelfPanel.ENTRY},::start,initialDiagnostic=site)
        }
        ShelfPanel.SOURCES, ShelfPanel.ADD_SOURCE,
        ShelfPanel.REMOTE -> OnlineLibrary(panel != ShelfPanel.REMOTE, ::close, ::start,
            newSource = panel == ShelfPanel.ADD_SOURCE,term=if(keywords && category!="私密")query else "",
                retained=if(panel==ShelfPanel.REMOTE)retainedSearch else null)
        else -> Unit
    }
}

internal object LibraryRequest {
    var query: Pair<String, String>? = null
}

@Composable
internal fun EmptyLibrary(add: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(96.dp).clip(Corners).clickable(onClick = add)) {
        BookLandscape(15, Modifier.matchParentSize())
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("打开第一本书", fontSize = 25.sp, fontFamily = WenKai, color = Color.White)
            Small("从文件、文件夹或在线书库开始", Color.White)
        }
    }
}
