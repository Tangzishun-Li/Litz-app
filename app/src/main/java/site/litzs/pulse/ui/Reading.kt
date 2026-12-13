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

private enum class ShelfPanel {
    ADD,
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

@Composable
internal fun Bookshelf(read: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = remember { c.getSharedPreferences("library_edition", 0) }
    val rev by ReaderStore.rev.collectAsState()
    val books by produceState<List<Volume>?>(null, rev) { value = ReaderStore.books(c) }
    val all = books.orEmpty()
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableIntStateOf(p.getInt("order", 0)) }
    var rows by rememberSaveable { mutableStateOf(p.getBoolean("rows", false)) }
    var filter by rememberSaveable { mutableStateOf("全部") }
    var keywords by rememberSaveable { mutableStateOf(false) }
    var panel by remember { mutableStateOf<ShelfPanel?>(null) }
    var focused by remember { mutableStateOf<Volume?>(null) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var scan by remember { mutableStateOf(listOf<Pair<String, Uri>>()) }
    var busy by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val groups = remember(all) { all.map { it.shelf }.filter { it.isNotBlank() }.distinct().sorted() }
    val tabs = remember(groups) { listOf("全部", "在读", "收藏", "未读", "读完", "连载", "漫画", "文档") + groups.map { "架 · " + it } }
    val term=query.trim()
    val category=filter.takeIf { it in tabs } ?: "全部"
    val order=sort
    // Sort only when the order or the library changes. A keystroke only filters that order.
    val sorted by produceState(all,all,order) {
        value=withContext(Dispatchers.Default) {
            when (order) {
                1 -> all.map { ReaderStore.natural(it.title) to it }.sortedBy { it.first }.map { it.second }
                2 -> all.sortedBy { it.author.ifEmpty { "\uffff" } }
                3 -> all.sortedByDescending { it.progress }
                4 -> all.sortedByDescending { it.seconds }
                5 -> all.sortedByDescending { it.newChapters }
                else -> all.sortedByDescending { it.opened }
            }
        }
    }
    val ordered=sorted
    val show by produceState(ordered,ordered,term,category) {
        if (term.isBlank() && category=="全部") value=ordered
        else {
            if (term.isNotBlank() && ordered.size>100) delay(95)
            value=withContext(Dispatchers.Default) {
                ordered.filter { v ->
                    (term.isEmpty() || v.title.contains(term,true) || v.author.contains(term,true) ||
                        v.shelf.contains(term,true) || v.kind.contains(term,true)) &&
                    when (category) {
                        "在读" -> !v.finished && (v.opened>0 || v.progress>0)
                        "收藏" -> v.favorite
                        "未读" -> v.opened==0L && v.progress==0 && !v.finished
                        "读完" -> v.finished
                        "连载" -> v.online
                        "漫画" -> v.comic
                        "文档" -> v.kind=="PDF" || v.kind=="MD" || v.kind=="HTML"
                        else -> category=="全部" || category=="架 · "+v.shelf
                    }
                }
            }
        }
    }
    val last = ReaderStore.last(c)
    val recent = remember(all,last) { all.firstOrNull { it.id==last } ?: all.firstOrNull() }
    val selectedBooks = remember(all,selected) {
        val keys=selected.toSet()
        if (keys.isEmpty()) emptyList() else all.filter { it.id in keys }
    }
    val chosen = all.firstOrNull { it.id == focused?.id } ?: focused
    val targets = if (selectedBooks.isNotEmpty()) selectedBooks else listOfNotNull(chosen)
    fun close() {
        panel = null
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
        if (selected.isNotEmpty()) {
            toggle(v)
            return
        }
        close()
        ReaderStore.rememberAt(c, ReaderStore.progress(c, v), opened = true)
        read()
    }
    fun add(items: List<Pair<String?, Uri>>) {
        if (items.isEmpty()) return
        work("准备导入") {
            var count = 0
            var dup = 0
            val errors = mutableListOf<String>()
            for ((i, pair) in items.distinctBy { it.second }.withIndex()) {
                busy = "导入 " + (i + 1) + " / " + items.size
                try {
                    val state = ReaderStore.importBook(c, pair.second, pair.first)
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
                    scan = BookFiles.scan(c, uri)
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
            if (uri != null) work("正在备份本地书库") { BookTransfer.pack(c, all, uri) }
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
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri ->
            val v = chosen
            if (uri != null && v != null)
                work("正在导出") {
                    withContext(Dispatchers.IO) {
                        requireNotNull(c.contentResolver.openOutputStream(uri, "wt")).use {
                            BookTransfer.original(c, v, it)
                        }
                    }
                    "已导出 " + v.title
                }
        }
    BackHandler(panel == null && (selected.isNotEmpty() || keywords)) {
        if (selected.isNotEmpty()) selected = emptyList()
        else {
            keywords = false
            query = ""
        }
    }

    val columns = if (rows) GridCells.Fixed(1) else GridCells.Adaptive(99.dp)
    val grid = rememberLazyGridState()
    LaunchedEffect(filter, sort, query) { if (grid.firstVisibleItemIndex > 0) grid.scrollToItem(0) }
    Column(Modifier.fillMaxSize()) {
        if (selected.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().background(SoftSea).padding(horizontal = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { selected = emptyList() }) {
                    Glyph(Mark.CLOSE, Print, 19.dp, "退出多选")
                }
                Strong("已选 " + selected.size, 16, modifier = Modifier.weight(1f))
                TextButton(onClick = { selected = show.map { it.id } }) { Text("全选") }
                TextButton(onClick = { panel = ShelfPanel.GROUP }) { Text("分组") }
                TextButton(onClick = { panel = ShelfPanel.REMOVE }) { Text("移除", color = Copper) }
            }
        }
        if (busy.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Small(busy, modifier = Modifier.weight(1f).padding(10.dp))
                TextButton(onClick = { job?.cancel() }) { Text("停止") }
            }
        }
        LazyVerticalGrid(
            columns,
            Modifier.weight(1f).fillMaxWidth(),
            state = grid,
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 38.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Heading("书房", all.size.toString() + " 本  ·  " + groups.size + " 个分组") {
                        IconButton(
                            onClick = {
                                keywords = !keywords
                                if (!keywords) query = ""
                            }
                        ) {
                            Glyph(if (keywords) Mark.CLOSE else Mark.SEARCH, desc = "搜索书架")
                        }
                        IconButton(onClick = { panel = ShelfPanel.ADD }) {
                            Glyph(Mark.ADD, desc = "添加书籍")
                        }
                    }
                    if (keywords) {
                        OutlinedTextField(
                            query,
                            { query = it },
                            Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("书名、作者、分组或格式") },
                            shape = RoundedCornerShape(18.dp),
                        )
                        TextButton(onClick = { panel = ShelfPanel.SEARCH }) { Text("在本地书籍正文中查找") }
                    } else if (selected.isEmpty()) {
                        if (recent != null) ContinueReading(recent) { start(recent) }
                        else if (books != null) EmptyLibrary { panel = ShelfPanel.ADD }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            listOf(
                                    Triple(Mark.ADD, "导入", ShelfPanel.ADD),
                                    Triple(Mark.SEARCH, "找书", ShelfPanel.REMOTE),
                                    Triple(Mark.CLOUD, "书源", ShelfPanel.SOURCES),
                                    Triple(Mark.BOOKMARK, "订阅", ShelfPanel.RULES),
                                    Triple(Mark.CLOCK, "足迹", ShelfPanel.HISTORY),
                                )
                                .forEachIndexed { i, (icon, title, dest) ->
                                    Column(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(Panel)
                                            .clickable { panel = dest }
                                            .padding(vertical = 12.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Glyph(icon, listOf(Tide, Copper, Lime, Plum, Tide)[i], 23.dp)
                                        Strong(title, 14)
                                    }
                                }
                        }
                    }
                    if (msg.isNotBlank())
                        Row(
                            Modifier.fillMaxWidth().background(SoftSea, RoundedCornerShape(14.dp)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Small(msg, Tide, Modifier.weight(1f).padding(10.dp), lines = 6)
                            IconButton(onClick = { msg = "" }) {
                                Glyph(Mark.CLOSE, Tide, 17.dp, "关闭消息")
                            }
                        }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Strong("藏书", 21, modifier = Modifier.weight(1f))
                        TextButton(onClick = { panel = ShelfPanel.ORDER }) {
                            Glyph(Mark.SORT, Quiet, 17.dp)
                            Spacer(Modifier.width(4.dp))
                            Small(bookSort[sort.coerceIn(bookSort.indices)])
                        }
                        IconButton(
                            onClick = {
                                rows = !rows
                                p.edit().putBoolean("rows", rows).apply()
                            }
                        ) {
                            Glyph(
                                if (rows) Mark.GRID else Mark.LIBRARY,
                                Quiet,
                                21.dp,
                                if (rows) "切换封面墙" else "切换列表",
                            )
                        }
                    }
                    ChoiceRow(tabs, tabs.indexOf(filter).coerceAtLeast(0)) { filter = tabs[it] }
                }
            }
            items(show, key = { it.id }) { v ->
                BookTile(
                    v,
                    rows,
                    v.id in selected,
                    { start(v) },
                    { toggle(v) },
                    {
                        focused = v
                        panel = ShelfPanel.ENTRY
                    },
                )
            }
            if (show.isEmpty() && all.isNotEmpty())
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "没有符合条件的书",
                        Modifier.fillMaxWidth().padding(vertical = 36.dp),
                        color = Quiet,
                        textAlign = TextAlign.Center,
                    )
                }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Small(
                        if (all.isEmpty()) "可以先导入书籍或配置书源" else "长按多选，轻触书名旁的菜单管理单本",
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { panel = ShelfPanel.BACKUP }) { Text("书库备份") }
                }
            }
        }
    }
    when (panel) {
        ShelfPanel.ADD ->
            LibrarySheet("添加书籍", ::close) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Shortcut(Mark.ADD, "选择文件", "一次导入多本书，自动跳过重复项") { pick.launch(arrayOf("*/*")) }
                    Shortcut(Mark.LIBRARY, "扫描文件夹", "包含子文件夹，扫描后勾选导入", Tide, SoftSea) {
                        tree.launch(null)
                    }
                    Shortcut(Mark.GRID, "漫画文件夹成册", "按子目录和图片文件名排序，保留原图", Copper, SoftOrange) {
                        comicTree.launch(null)
                    }
                    Shortcut(Mark.CLOUD, "在线找书", "通过已启用的书源搜索和缓存", Plum, SoftPlum) {
                        panel = ShelfPanel.REMOTE
                    }
                    Shortcut(Mark.COPY, "导入或导出备份", "保存本地书、阅读位置和批注", Copper, SoftOrange) {
                        panel = ShelfPanel.BACKUP
                    }
                    Notice(BookFiles.supported + "。请选择无 DRM 保护的文件。导入后书籍保存在本机，原文件可自行保留。")
                }
            }
        ShelfPanel.SCAN ->
            ScanList(scan, ::close) { items ->
                add(items)
                scan = emptyList()
            }
        ShelfPanel.BACKUP ->
            LibrarySheet("书库备份", ::close) {
                Shortcut(Mark.SEND, "导出本地书库", "原书、封面、分组、进度、阅读时长和笔记") {
                    backup.launch("Litz-书库-" + LocalDate.now() + ".zip")
                }
                Shortcut(Mark.COPY, "合并备份", "保留手机上已有的书籍和阅读记录", Tide, SoftSea) {
                    restore.launch(arrayOf("*/*"))
                }
                Notice("备份为未加密的 ZIP，请妥善保管。可选择系统文件选择器里的网盘或 NAS 目录。在线连载、书源和连接凭据不在备份中。")
            }
        ShelfPanel.ORDER ->
            LibrarySheet("排列方式", ::close) {
                bookSort.forEachIndexed { i, t ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                sort = i
                                p.edit().putInt("order", i).apply()
                                close()
                            }
                            .padding(vertical = 16.dp)
                    ) {
                        Strong(t, 17, modifier = Modifier.weight(1f))
                        if (i == sort) Glyph(Mark.DONE, Tide)
                    }
                }
            }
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
                                selected = emptyList()
                                "已移除 " + targets.size + " 本书"
                            }
                        }
                    ) {
                        Text("移除", color = Copper)
                    }
                },
            )
        ShelfPanel.GROUP ->
            GroupChooser(groups, targets.firstOrNull()?.shelf.orEmpty(), ::close) { new ->
                targets.forEach { Notebook.update(c, it, group = new) }
                selected = emptyList()
                filter = if (new.isEmpty()) "全部" else "架 · " + new
                close()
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
                    export = { export.launch(v.title + "." + v.kind.lowercase()) },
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
        ShelfPanel.HISTORY -> ReadingHistory(all, ::close, ::start)
        ShelfPanel.SEARCH ->
            LibrarySearch(all, query, ::close) { v, i, keyword ->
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
        ShelfPanel.RULES -> RuleSubscriptions { close() }
        ShelfPanel.SOURCES,
        ShelfPanel.REMOTE -> OnlineLibrary(panel == ShelfPanel.SOURCES, ::close, ::start)
        else -> Unit
    }
}

internal object LibraryRequest {
    var query: Pair<String, String>? = null
}

private val bookSort = listOf("最近阅读", "书名", "作者", "阅读进度", "阅读时长", "更新优先")

@Composable
private fun ContinueReading(v: Volume, read: () -> Unit) {
    val bg = Color(0xff193a3b)
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(25.dp))
            .background(bg)
            .clickable(onClick = read)
            .padding(17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CoverBook(v, Modifier.width(89.dp).height(126.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(
                if (v.opened > 0 || v.progress > 0) "继续阅读" else "开始阅读",
                color = Color(0xffbed8c4),
                fontSize = 13.sp,
                letterSpacing = 2.sp,
            )
            Text(
                v.title,
                color = Color(0xfffff7e7),
                fontSize = 23.sp,
                lineHeight = 29.sp,
                fontFamily = WenKai,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Small(v.pages[v.page].title, Color(0xffd1deda), lines = 1)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    Modifier.weight(1f).height(4.dp).background(Color.White.copy(.19f), CircleShape)
                ) {
                    Box(
                        Modifier.fillMaxWidth(v.progress / 100f)
                            .fillMaxHeight()
                            .background(Color(0xffebc894), CircleShape)
                    )
                }
                Text(
                    v.progress.toString() + "%",
                    fontFamily = FontFamily.SansSerif,
                    color = Color(0xffebc894),
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun EmptyLibrary(add: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(168.dp).clip(Corners).clickable(onClick = add)) {
        BookLandscape(15, Modifier.matchParentSize())
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("打开第一本书", fontSize = 25.sp, fontFamily = WenKai, color = Color.White)
            Small("从文件、文件夹或在线书库开始", Color.White)
        }
    }
}

@Composable
private fun BookTile(
    v: Volume,
    row: Boolean,
    on: Boolean,
    open: () -> Unit,
    select: () -> Unit,
    menu: () -> Unit,
) {
    val modifier =
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (on) SoftSea else if (row) Panel else Color.Transparent)
            .combinedClickable(onClick = open, onLongClick = select)
    @Composable
    fun menuButton() {
        IconButton(onClick = menu, modifier = Modifier.size(31.dp)) {
            Glyph(Mark.MORE, Quiet, 18.dp, "管理" + v.title)
        }
    }
    @Composable
    fun info() {
        val text =
            when {
                v.newChapters > 0 -> "更新 " + v.newChapters + " 节"
                v.finished -> "读完"
                v.progress > 0 -> v.kind + " · " + v.progress + "%"
                else -> v.kind
            }
        Text(text, fontSize = 12.sp, color = if (v.newChapters > 0) Copper else Quiet, maxLines = 1)
    }
    if (row) {
        Row(
            modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CoverBook(v, Modifier.size(68.dp, 94.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Strong(v.title, 18, lines = 2)
                Small(v.author.ifBlank { v.pages[v.page].title }, lines = 1)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    info()
                    if (v.shelf.isNotBlank()) Caption(v.shelf, Tide)
                    if (v.favorite) Glyph(Mark.HEART, Copper, 15.dp)
                }
            }
            if (on) Glyph(Mark.DONE, Tide, 17.dp)
            menuButton()
        }
    } else {
        Column(modifier.padding(horizontal = 2.dp, vertical = 4.dp)) {
            Box {
                CoverBook(v, Modifier.fillMaxWidth().aspectRatio(.72f))
                if (v.favorite || on)
                    Box(
                        Modifier.align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(26.dp)
                            .background(Panel, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(if (on) Mark.DONE else Mark.HEART, if (on) Tide else Copper, 16.dp)
                    }
            }
            Spacer(Modifier.height(8.dp))
            Strong(v.title, 15, lines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { info() }
                menuButton()
            }
        }
    }
}
