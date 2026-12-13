package site.litzs.pulse.ui

import android.content.Context
import android.graphics.BitmapFactory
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
import androidx.compose.ui.layout.ContentScale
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
    EDIT,
    IMPORT,
    MULTI,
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
internal fun OnlineLibrary(startManage: Boolean, close: () -> Unit, open: (Volume) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(if (startManage) PageKind.SOURCES else PageKind.HUB) }
    var showSubscriptions by remember { mutableStateOf(false) }
    var index by remember { mutableStateOf(SourceIndex()) }
    var loaded by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<Set<String>?>(null) }
    var exportList by remember { mutableStateOf<List<ReadingSource>?>(null) }
    var view by remember { mutableStateOf<CatalogView?>(null) }
    val stack = remember { mutableStateListOf<CatalogView>() }
    var editing by remember { mutableStateOf<ReadingSource?>(null) }
    var incoming by remember { mutableStateOf(emptyList<ReadingSource>()) }
    var selected by remember { mutableStateOf<ReadingSource?>(null) }
    var hit by remember { mutableStateOf<ShelfHit?>(null) }
    var chapters by remember { mutableStateOf(emptyList<WebChapter>()) }
    var words by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var account by remember { mutableStateOf<ReadingSource?>(null) }

    var editorKey by remember { mutableIntStateOf(0) }
    var originManage by remember { mutableStateOf(startManage) }
    val enabled = index.enabled
    val across = remember { AcrossLibraries() }
    var multiList by remember { mutableStateOf(false) }
    var multiBook by remember { mutableStateOf(false) }
    val rulesRevision by RuleStore.revision.collectAsState()
    LaunchedEffect(c,showSubscriptions,rulesRevision) {
        if (!showSubscriptions) {
            try {
                index=withContext(Dispatchers.IO) { SourceIndex(Sources.list(c)) }
                loaded=true
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) { message="无法读取本机书源，已保留文件。请检查存储后重试。" }
        }
    }
    if (showSubscriptions) {
        RuleSubscriptions { showSubscriptions=false }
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
        when (page) {
            PageKind.EDIT,
            PageKind.IMPORT -> page = PageKind.SOURCES
            PageKind.BOOK -> {
                page = if (multiBook) PageKind.MULTI else PageKind.RESULTS
                multiBook = false
            }
            PageKind.MULTI -> {
                across.stop()
                if (across.choosing) {
                    page = PageKind.HUB
                    words = across.terms
                } else across.choosing = true
            }
            PageKind.RESULTS -> {
                if (stack.isNotEmpty()) view = stack.removeAt(stack.lastIndex)
                else {
                    page =
                        if (multiList) PageKind.MULTI
                        else if (originManage) PageKind.SOURCES else PageKind.HUB
                    multiList = false
                }
            }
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
            selected = site
            page = PageKind.RESULTS
        }
    }
    fun add(incoming: List<ReadingSource>) {
        go("保存书源") {
            index = withContext(Dispatchers.IO) { SourceIndex(Sources.change(c, incoming)) }
            selected = index.enabled.firstOrNull()
            page = PageKind.SOURCES
            message = "已保存 " + incoming.size + " 个书源"
        }
    }
    suspend fun preview(list: List<ReadingSource>) {
        withContext(Dispatchers.Default) { list.forEach { it.problem } }
        incoming = list
        page = PageKind.IMPORT
    }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                go("读取书源文件") {
                    preview(
                        withContext(Dispatchers.IO) {
                            val text=requireNotNull(c.contentResolver.openInputStream(uri)).use {
                                ReaderStore.decodeText(it.readLimited(16 shl 20))
                            }
                            if (text.contains("\"sourceUrls\"")) RuleLinks.read(c,text).items.mapNotNull { it.site }
                            else Sources.fromText(text)
                        }
                    )
                }
        }
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            val selectedSites=exportList
            exportList=null
            if (uri != null && selectedSites==null) message="请重新选择要导出的书源"
            if (uri != null && selectedSites!=null)
                go("导出书源") {
                    withContext(Dispatchers.IO) {
                        requireNotNull(c.contentResolver.openOutputStream(uri, "wt"))
                            .bufferedWriter()
                            .use { out ->
                                out.write(
                                    JSONArray().apply { selectedSites.forEach { put(it.raw) } }.toString()
                                )
                            }
                    }
                    message = "书源已导出，可能含私人地址，请妥善保管。"
                }
        }
    val caption =
        when (page) {
            PageKind.HUB -> "找书"
            PageKind.MULTI -> "多书源搜索"
            PageKind.SOURCES -> "书源管理"
            PageKind.EDIT -> if (editing == null) "添加书源" else "编辑书源"
            PageKind.IMPORT -> "选择要导入的书源"
            PageKind.RESULTS ->
                view?.list?.caption?.takeIf { it.isNotBlank() } ?: view?.site?.name.orEmpty()
            PageKind.BOOK -> "书籍与章节"
        }
    val root = page == PageKind.HUB || page == PageKind.SOURCES && startManage
    LibrarySheet(caption, ::back, if (root) "" else "关闭此页可回到上一级") {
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
            PageKind.HUB -> {
                val sources = index.libraries
                val choice = sources.find { it.id == selected?.id } ?: sources.first()
                val discoveries = remember(choice) { WebRules.explore(choice) }
                LazyColumn(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 28.dp),
                ) {
                    item {
                        Section("搜索书库", "管理书源") { page = PageKind.SOURCES }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            items(sources, key = { it.id }) { source ->
                                FilterChip(
                                    choice.id == source.id,
                                    { selected = source },
                                    label = { Text(source.name, maxLines = 1) },
                                )
                            }
                        }
                    }
                    item {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                words,
                                { words = it.take(120) },
                                Modifier.weight(1f),
                                singleLine = true,
                                placeholder = { Text("书名或作者") },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions =
                                    KeyboardActions(
                                        onSearch = {
                                            originManage = false
                                            load(choice, words.trim())
                                        }
                                    ),
                                shape = RoundedCornerShape(16.dp),
                            )
                            Button(
                                onClick = {
                                    originManage = false
                                    load(choice, words.trim())
                                }
                            ) {
                                Text(if (words.isBlank() && choice.mode != "legado") "浏览" else "搜索")
                            }
                        }
                    }
                    if (enabled.isNotEmpty())
                        item {
                            Shortcut(Mark.SEARCH, "多书源搜索", "按分组挑选书源，比较最新章节和版本", Tide, SoftSea) {
                                across.terms = words
                                across.selected =
                                    across.selected
                                        .intersect(sources.map { it.id }.toSet())
                                        .ifEmpty {
                                            if (
                                                choice.mode != "legado" ||
                                                    choice.search.isNotBlank()
                                            )
                                                setOf(choice.id)
                                            else emptySet()
                                        }
                                across.choosing = true
                                originManage = false
                                page = PageKind.MULTI
                            }
                        }
                    if (choice.mode == "guten")
                        item { Small("通过 Gutendex 按需查询中文公共书目。点选单本后，可从出版站获取可用格式。", lines = 3) }
                    if (discoveries.isNotEmpty()) {
                        item { Section("分类发现") }
                        items(discoveries) { (name, url) ->
                            Shortcut(Mark.GRID, name, choice.name) {
                                originManage = false
                                load(choice, "", url)
                            }
                        }
                    }
                    item { Shortcut(Mark.BOOKMARK, "书源订阅", "保存阅读订阅链接，预览并选择要更新的书源",Tide,SoftSea) { showSubscriptions=true } }
                    item { Section("离线试读") }
                    item { SampleCard { go("加入书架") { open(sample(c)) } } }
                    item {
                        Shortcut(Mark.CLOUD, "接入自己的书库", "OPDS、阅读 JSON 或自建小说与漫画规则", Tide, SoftSea) {
                            editing = null
                            editorKey++
                            page = PageKind.EDIT
                        }
                    }
                }
            }
            PageKind.SOURCES -> if (!loaded) {
                if (message.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
            } else SourceManagement(index,query,{query=it},selection,{selection=it},busy.isEmpty(),
                subscriptions={showSubscriptions=true},
                edit={ editing=it; editorKey++; page=PageKind.EDIT },
                pick={ pick.launch(arrayOf("*/*")) },
                export={ ids ->
                    exportList=if(ids==null) index.sites else index.sites.filter { it.id in ids }
                    export.launch(if(ids==null) "书源.json" else "所选书源.json")
                },
                account={account=it},
                test={site ->
                    originManage=true
                    load(site, if (site.mode=="legado") "春" else "")
                },
                change={ changes,ids ->
                    val previous=index
                    go("保存书源") {
                        index=changes.apply(c,previous,ids)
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
                            go("检查书源") {
                                if (raw.trim().startsWith("https://",true) || raw.trim().startsWith("http://",true) ||
                                    raw.trim().startsWith("legado://",true) || raw.contains("\"sourceUrls\"")) {
                                    val doc=RuleLinks.read(c,raw)
                                    preview(doc.items.mapNotNull { it.site }.also { require(it.isNotEmpty()) { "请在书源订阅中导入其他规则" } })
                                } else preview(withContext(Dispatchers.IO) { Sources.fromText(raw) })
                            }
                        },
                    )
                }
            PageKind.MULTI ->
                SearchLibraries(
                    across,
                    index.libraries,
                    onList = { row ->
                        stack.clear()
                        view =
                            CatalogView(row.site, requireNotNull(row.listing), "", 1, across.sent)
                        multiList = true
                        page = PageKind.RESULTS
                    },
                    onBook = { row, entry ->
                        view =
                            CatalogView(row.site, requireNotNull(row.listing), "", 1, across.sent)
                        hit = entry
                        chapters = emptyList()
                        multiBook = true
                        page = PageKind.BOOK
                        if (entry.file.isEmpty())
                            go("正在获取目录") { chapters = WebRules.chapters(c, row.site, entry.url) }
                    },
                )
            PageKind.IMPORT -> ImportSources(incoming, ::add)
            PageKind.RESULTS ->
                view?.let { screen ->
                    val listing = screen.list
                    val site = screen.site
                    val content = rememberLazyListState()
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
                                            page = PageKind.BOOK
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
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 25.dp)) {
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
                            Button(
                                onClick = { run(0) },
                                enabled =
                                    busy.isEmpty() &&
                                        (entry.file.isNotEmpty() || chapters.isNotEmpty()),
                            ) {
                                Text(if (entry.file.isNotEmpty()) "下载并阅读" else "加入书架并阅读")
                            }
                            if (entry.file.isBlank()) Small("首次只缓存当前章。后续可在书籍详情里批量缓存。", lines = 2)
                        }
                    }
                    if (chapters.isNotEmpty()) {
                        item {
                            Section("目录 · " + chapters.size + " 章", if (reverse) "正序" else "倒序") {
                                reverse = !reverse
                            }
                        }
                        items(chapters.size) { n ->
                            val i = if (reverse) chapters.lastIndex - n else n
                            Text(
                                chapters[i].name,
                                Modifier.fillMaxWidth()
                                    .clickable { run(i) }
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
    account?.let { site -> CatalogLogin(site) { account = null } }

}

@Composable
private fun SampleCard(click: () -> Unit) {
    val c = LocalContext.current
    val cover by
        produceState<android.graphics.Bitmap?>(null) {
            value =
                withContext(Dispatchers.IO) {
                    java.util.zip
                        .ZipInputStream(c.assets.open("library/north.epub").buffered())
                        .use { zip ->
                            var bitmap: android.graphics.Bitmap? = null
                            while (bitmap == null) {
                                val entry = zip.nextEntry ?: break
                                if (entry.name == "OPS/cover.png")
                                    bitmap =
                                        BitmapFactory.decodeStream(
                                            zip,
                                            null,
                                            BitmapFactory.Options().apply { inSampleSize = 4 },
                                        )
                            }
                            bitmap
                        }
                }
        }
    Row(
        Modifier.fillMaxWidth()
            .clip(Corners)
            .background(Color(0xff183c3c))
            .clickable(onClick = click)
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        cover?.let {
            Image(
                it.asImageBitmap(),
                "北岬来信封面",
                Modifier.size(92.dp, 138.dp).clip(RoundedCornerShape(5.dp)),
                contentScale = ContentScale.Crop,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Strong("北岬来信", 23, Color(0xfffff3d8))
            Small("接手邮局的第一天，林江收到一封写给自己的旧信。", Color(0xffd4e5dd), lines = 3)
            Small("图文 EPUB  ·  四章", Color(0xfff3c18d))
            Strong("加入书架并阅读", 15, Color.White)
        }
    }
}
