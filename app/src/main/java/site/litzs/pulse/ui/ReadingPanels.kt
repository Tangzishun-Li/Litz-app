package site.litzs.pulse.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

/** Edge-to-edge dialogs own their status bar. Leave the activity and reading theme alone. */
@Composable
internal fun PanelSystemBars(lightTop: Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window ?: return
    DisposableEffect(window, lightTop) {
        val control = androidx.core.view.WindowCompat.getInsetsController(window,window.decorView)
        val top = control.isAppearanceLightStatusBars
        val bottom = control.isAppearanceLightNavigationBars
        control.isAppearanceLightStatusBars = lightTop
        control.isAppearanceLightNavigationBars = true
        onDispose {
            control.isAppearanceLightStatusBars = top
            control.isAppearanceLightNavigationBars = bottom
        }
    }
}

// Only a deliberate upward drag expands the panel. A full-screen list owns every
// subsequent vertical gesture, including an over-scroll from its first row.
@Composable
internal fun LibrarySheet(
    title: String,
    close: () -> Unit,
    sub: String = "",
    initiallyFull: Boolean = false,
    headerActions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyFull) }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val full = expanded || windowHeight in 1 until with(LocalDensity.current) { 560.dp.roundToPx() }
    val threshold = with(LocalDensity.current) { 30.dp.toPx() }
    var travel by remember { mutableFloatStateOf(0f) }
    val extent by animateFloatAsState(if (full) 1f else .84f, tween(230), label = "阅读面板")
    val gesture = remember(full, threshold) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!full && source == NestedScrollSource.UserInput) {
                    travel = if (available.y < 0) travel - available.y else 0f
                    if (travel >= threshold) expanded = true
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                travel = 0f
                return Velocity.Zero
            }
        }
    }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false, dismissOnClickOutside = false),
    ) {
        PanelSystemBars(lightTop = full)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            if (!full) Box(Modifier.fillMaxSize().clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null, onClick = close).clearAndSetSemantics {})
            val radius = if (full) 0.dp else 26.dp
            Surface(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(extent)
                    .nestedScroll(gesture).semantics { paneTitle = title },
                shape = RoundedCornerShape(topStart = radius, topEnd = radius),
                color = Panel,
            ) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().draggable(
                        state = rememberDraggableState { dy ->
                            travel = (travel - dy).coerceAtLeast(0f)
                            if (travel >= threshold) expanded = true
                        },
                        enabled = !full, orientation = Orientation.Vertical,
                        onDragStarted = { travel = 0f },
                        onDragStopped = { travel = 0f },
                    )) {
                        if (!full) Box(Modifier.align(Alignment.CenterHorizontally)
                            .padding(top = 9.dp).size(38.dp, 4.dp).background(Line, CircleShape))
                        Row(Modifier.heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (full) IconButton(onClick = close) {
                                Glyph(Mark.BACK, Tide, 23.dp, "返回上一级")
                            }
                            Column(Modifier.weight(1f)) {
                                Strong(title, if (full) 21 else 22, lines = 1)
                                if (sub.isNotBlank()) Small(sub, lines = 1)
                            }
                            headerActions()
                            if (!full) {
                                TextButton({ expanded = true }) {
                                    Glyph(Mark.DOWN, Tide, 16.dp, modifier = Modifier.rotate(180f))
                                    Text("全屏")
                                }
                                IconButton(onClick = close) { Glyph(Mark.CLOSE, Quiet, 21.dp, "关闭面板") }
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    content()
                }
            }
        }
    }
}

@Composable
internal fun ReadingPanels(r: ReadingSession) {
    val page = r.page
    if (page != null) {
        val close = {
            if(page==ReaderSheet.SETTINGS)r.cancelPreview()
            r.page = null
            Unit
        }
        val label =
            when (page) {
                ReaderSheet.CONTENTS -> "目录"
                ReaderSheet.NOTES -> "书签与笔记"
                ReaderSheet.LOOKUP -> "书内搜索"
                ReaderSheet.SETTINGS -> if (r.book.fixed) "画面与翻页" else "阅读排版"
                ReaderSheet.TOOLS -> "阅读工具"
                ReaderSheet.INFO -> "阅读记录"
                ReaderSheet.PACE -> "模拟阅读"
                ReaderSheet.COMMENTS -> "我的段评"
            }
        key(page) {
            val holder=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            // The full-page trial removes the Dialog and its own saveable-state registry.
            val settingsTab=rememberSaveable {mutableIntStateOf(0)}
            val settingsScroll=key(settingsTab.intValue){rememberScrollState()}
            if(!r.inspecting)holder.SaveableStateProvider("reader-sheet") {
                LibrarySheet(label, close, r.book.title) {
                    when (page) {
                        ReaderSheet.CONTENTS -> Contents(r)
                        ReaderSheet.NOTES -> Notes(r)
                        ReaderSheet.LOOKUP -> Finder(r)
                        ReaderSheet.SETTINGS -> ReadingSettings(r,settingsTab,settingsScroll)
                        ReaderSheet.TOOLS -> ReadingTools(r)
                        ReaderSheet.INFO -> BookReport(r.book)
                        ReaderSheet.PACE -> ChapterPaceDesk(r)
                        ReaderSheet.COMMENTS -> ChapterComments(r)
                    }
                }
            }
        }
    }
    r.draft?.let { draft -> key(draft.id) { EditNote(r, draft) } }
    r.footnote?.let { (txt, href) ->
        AlertDialog(
            onDismissRequest = { r.footnote = null },
            title = { Text("注释") },
            text = {
                SelectionContainer {
                    Text(txt, Modifier.verticalScroll(rememberScrollState()), lineHeight = 28.sp)
                }
            },
            confirmButton = { TextButton(onClick = { r.footnote = null }) { Text("继续阅读") } },
            dismissButton = {
                TextButton(
                    onClick = {
                        r.footnote = null
                        r.jump(r.position, href)
                    }
                ) {
                    Text("查看原注")
                }
            },
        )
    }
    if (r.external.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { r.external = "" },
            title = { Text("用浏览器打开书内链接？") },
            text = { Text(r.external, maxLines = 6, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val url = Uri.parse(r.external)
                        r.external = ""
                        if (url.scheme in setOf("http", "https"))
                            runCatching {
                                    r.context.startActivity(
                                        Intent(Intent.ACTION_VIEW, url)
                                            .addCategory(Intent.CATEGORY_BROWSABLE)
                                    )
                                }
                                .onFailure { r.message("找不到可用的浏览器") }
                    }
                ) {
                    Text("打开")
                }
            },
            dismissButton = { TextButton(onClick = { r.external = "" }) { Text("取消") } },
        )
    }
}

@Composable
internal fun ChoiceRow(labels: List<String>, selected: Int, change: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        labels.forEachIndexed { i, label ->
            val on = selected == i
            Box(
                Modifier.clip(CircleShape)
                    .background(if (on) Navy else Paper)
                    .clickable { change(i) }
                    .padding(horizontal = 15.dp, vertical = 10.dp)
            ) {
                Text(
                    label,
                    color = if (on) Color.White else Print,
                    fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                    fontSize = 15.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.Contents(r: ReadingSession) {
    var term by rememberSaveable { mutableStateOf("") }
    var backwards by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val epub = r.book.kind == "EPUB"
    val current = r.chapterIndex()
    val stamp by ChapterCache.revision.collectAsState()
    val v=r.book
    val flags by produceState<Map<String,ChapterFlag>>(emptyMap(),v,stamp) {
        if(v.online) {
            if(value.isNotEmpty())delay(250)
            value=try {ChapterProjection.snapshot(r.context,v)}
                catch(e:CancellationException){throw e}
                catch(_:Exception){emptyMap()}
        }
    }
    val bookmarks=remember(r.notes){r.notes.filter {it.bookmark}.groupBy { it.point.section }}
    var actions by remember {mutableStateOf<Chapter?>(null)}
    var dividing by remember {mutableStateOf(false)}
    actions?.let {ch->
        ChapterDetails(r,ch,flags[v.pages.getOrNull(ch.index)?.src.orEmpty()]){actions=null}
    }
    if(dividing)TextOptions(v,close={dividing=false},applied={new->
        dividing=false
        r.applyEdition(new)
        r.page=null
        r.message("分章已更新")
    })
    val list = remember(r.chapters, term, backwards, r.available) {
        val needle=term.trim()
        val filtered = r.chapters.withIndex().filter { row ->
            if(r.restricted && row.value.index>=r.available)return@filter false
            val number = (if (epub) row.index else row.value.index) + 1
            row.value.title.contains(needle, true) || number == needle.toIntOrNull()
        }
        if (backwards) filtered.reversed() else filtered
    }
    val idx = list.indexOfFirst { it.index == current }
    LaunchedEffect(term, backwards, r.chapters) {
        if (list.isNotEmpty()) scroll.scrollToItem(max(0, idx - 2))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            term,
            { term = it },
            Modifier.weight(1f),
            placeholder = { Text(if (epub) "查标题或目录序号" else "查标题或页码") },
            singleLine = true,
            leadingIcon = { Glyph(Mark.SEARCH, Quiet, 19.dp) },
            shape = RoundedCornerShape(17.dp),
        )
        if(r.book.online)TextButton({r.swap()}) {Text("换源")}
        if(v.kind=="TXT")TextButton({r.persist(false);dividing=true}) {Text("分章")}
        TextButton(onClick = { backwards = !backwards }) { Text(if (backwards) "正序" else "倒序") }
    }
    if(v.online)SerialTools(r,true)
    if(r.paced) TextButton({r.page=ReaderSheet.PACE}){Text("模拟阅读 · "+r.paceLabel+"  ·  调整")}
    Section("共 " + list.size + (if (r.book.fixed) " 页" else " 项"), "定位当前") {
        term = ""
        if (idx >= 0) scope.launch { scroll.scrollToItem(max(0, idx - 2)) }
    }
    LazyColumn(Modifier.weight(1f), state = scroll) {
        itemsIndexed(list) { _, row ->
            val item = row.value
            val here = row.index == current
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (here) SoftSea else Panel)
                    .clickable { r.jump(Pointer(item.index), item.href) }
                    .padding(horizontal = 10.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    ((if (epub) row.index else item.index) + 1).toString().padStart(2, '0'),
                    Modifier.widthIn(min = 38.dp),
                    fontSize = 12.sp,
                    color = if (here) Tide else Quiet,
                    fontFamily = FontFamily.Monospace,
                )
                val state=flags[v.pages.getOrNull(item.index)?.src.orEmpty()]
                Column(Modifier.weight(1f).padding(start=(item.depth.coerceAtMost(4)*10).dp)){
                    Text(item.title,color=if(here)Tide else Print,fontSize=17.sp,lineHeight=24.sp,
                        maxLines=3,overflow=TextOverflow.Ellipsis)
                    if(here || state!=null) Small(listOfNotNull(if(here)"当前" else null,
                        state?.caption()).joinToString("   "),if(here || state?.cached==true)Tide else Quiet,lines=2)
                }
                if (bookmarks[item.index]?.any { !epub || it.point.title.isBlank() || it.point.title==item.title }==true)
                    Glyph(Mark.BOOKMARK,Copper,18.dp)
                IconButton({actions=item},Modifier.size(42.dp)){Glyph(Mark.MORE,Quiet,16.dp,item.title+"的章节操作")}
            }
        }
    }
}

@Composable
private fun ColumnScope.Finder(r: ReadingSession) {
    if (r.book.kind == "PDF" && android.os.Build.VERSION.SDK_INT < 35) {
        Notice("PDF 文字检索需要 Android 15 或更高版本。仍可按页跳转和做笔记。")
        return
    }
    val focus = LocalFocusManager.current
    fun run() {
        focus.clearFocus()
        r.search()
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        OutlinedTextField(
            r.query,
            { r.query = it.take(120) },
            Modifier.weight(1f),
            placeholder = { Text("输入原文片段") },
            singleLine = true,
            shape = RoundedCornerShape(18.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { run() }),
        )
        Button(onClick = { if (r.matching) r.stopSearch() else run() }) {
            Text(if (r.matching) "停止" else "查找")
        }
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            r.searchHere,
            { r.searchHere = !r.searchHere },
            label = { Text(if (r.book.fixed) "仅本页" else "仅本节") },
        )
        FilterChip(r.matchCase, { r.matchCase = !r.matchCase }, label = { Text("区分大小写") })
        if (r.native) FilterChip(r.regexSearch, { r.regexSearch = !r.regexSearch }, label = { Text("正则") })
    }
    if (r.searchStatus.isNotBlank()) Small(r.searchStatus)
    if (r.book.kind == "PDF") Small("仅检索有文字层的页面，扫描图片没有可检索文字。", lines = 2)
    val hits = r.results.toList()
    val state=rememberLazyListState(initialFirstVisibleItemIndex=max(0,r.resultIndex-1))
    LaunchedEffect(r.matching) {if(r.matching)state.scrollToItem(0)}
    if(r.browsingResults)TextButton({r.finishResults(true)}) {Text("回到查找前的段落")}
    LazyColumn(Modifier.weight(1f),state=state) {
        itemsIndexed(hits) { idx,row ->
            Column(
                Modifier.fillMaxWidth()
                    .background(if(idx==r.resultIndex)SoftSea else Color.Transparent)
                    .clickable {
                        r.openResult(row,idx)
                    }
                    .padding(vertical = 13.dp)
            ) {
                Small(row.dest.title, Tide)
                Spacer(Modifier.height(4.dp))
                Text(
                    row.content,
                    fontSize = 16.sp,
                    lineHeight = 24.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(color = Line)
        }
    }
}

@Composable
private fun ColumnScope.Notes(r: ReadingSession) {
    var tab by remember { mutableIntStateOf(0) }
    var term by remember { mutableStateOf("") }
    val ctx = r.context
    val out =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/markdown")
        ) { uri ->
            if (uri != null)
                r.scope.launch {
                    val text = Notebook.export(r.book, r.notes)
                    val ok =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                    requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt"))
                                        .bufferedWriter()
                                        .use { it.write(text) }
                                }
                                .isSuccess
                        }
                    android.widget.Toast.makeText(
                            ctx,
                            if (ok) "已导出 Markdown" else "写入失败",
                            android.widget.Toast.LENGTH_SHORT,
                        )
                        .show()
                }
        }
    val list =
        r.notes
            .filter {
                (tab == 0 || (tab == 1 && it.bookmark) || (tab == 2 && !it.bookmark)) &&
                    listOf(it.text, it.note, it.point.title).any { v -> v.contains(term, true) }
            }
            .sortedWith(compareBy({ it.point.section }, { it.point.percent }, { it.created }))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { ChoiceRow(listOf("全部", "书签", "摘记"), tab) { tab = it } }
        TextButton(
            onClick = { out.launch(r.book.title + "-笔记.md") },
            enabled = r.notes.isNotEmpty(),
        ) {
            Text("导出")
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        OutlinedTextField(
            term,
            { term = it },
            Modifier.weight(1f),
            shape = RoundedCornerShape(15.dp),
            placeholder = { Text("查笔记与摘录") },
            singleLine = true,
        )
        FilledTonalButton(onClick = { r.draft = Jot(r.position, r.position.excerpt) }) {
            Text("记一笔")
        }
    }
    if (list.isEmpty())
        Column(
            Modifier.fillMaxWidth().padding(vertical = 35.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Badge(Mark.NOTE, Plum, SoftPlum)
            Spacer(Modifier.height(13.dp))
            Small(
                if (term.isNotEmpty()) "没有匹配的内容"
                else if (r.book.fixed) "长按画面可为当前页写笔记" else "长按正文选字后，可以划线或写笔记。"
            )
        }
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 10.dp)) {
        items(list, key = { it.id }) { n ->
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .clickable {
                            if(n.point.section<0)r.message("这条笔记暂未匹配新目录，原文和笔记仍已保留")
                            else r.jump(n.point)
                        }
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (n.bookmark) Glyph(Mark.BOOKMARK, Copper, 18.dp)
                else
                    Box(
                        Modifier.padding(top = 4.dp)
                            .size(12.dp)
                            .background(
                                Color(android.graphics.Color.parseColor(Notebook.paint[n.color])),
                                CircleShape,
                            )
                    )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Small(n.point.title + "  ·  " + if(n.point.section<0)"原版未定位" else n.point.percent.toString()+"%", Tide, lines = 1)
                    if (n.text.isNotEmpty())
                        Text(
                            n.text,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 16.sp,
                            lineHeight = 24.sp,
                        )
                    if (n.note.isNotEmpty()) Small(n.note, Print, lines = 5)
                }
                IconButton(onClick = { r.draft = n }) { Glyph(Mark.EDIT, Quiet, 19.dp, "编辑笔记") }
            }
            HorizontalDivider(color = Line)
        }
    }
}

@Composable
private fun EditNote(r: ReadingSession, n: Jot) {
    var note by rememberSaveable { mutableStateOf(n.note) }
    var color by rememberSaveable { mutableIntStateOf(n.color) }
    var delete by remember { mutableStateOf(false) }
    fun cancel() {
        r.draft = null
    }
    val edit = r.notes.any { it.id == n.id }
    AlertDialog(
        onDismissRequest = ::cancel,
        title = { Text(if (n.bookmark) "编辑书签" else "读书笔记") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Small(n.point.title + "  ·  " + n.point.percent + "%")
                if (n.text.isNotBlank())
                    SelectionContainer {
                        Text(
                            n.text,
                            Modifier.heightIn(max = 136.dp).verticalScroll(rememberScrollState()),
                            lineHeight = 24.sp,
                        )
                    }
                if (!n.bookmark)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Notebook.paint.forEachIndexed { i, code ->
                            Box(
                                Modifier.size(40.dp)
                                    .clip(CircleShape)
                                    .clickable { color = i }
                                    .padding(4.dp)
                                    .background(
                                        Color(android.graphics.Color.parseColor(code)),
                                        CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (i == color) Glyph(Mark.DONE, Color.White, 21.dp, "已选颜色")
                            }
                        }
                    }
                OutlinedTextField(
                    note,
                    { note = it.take(20000) },
                    Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 9,
                    placeholder = { Text("写下这一刻的想法") },
                    shape = RoundedCornerShape(15.dp),
                )
                if (edit)
                    TextButton(
                        onClick = {
                            if (delete) {
                                r.save(r.notes.filterNot { it.id == n.id })
                                cancel()
                            } else delete = true
                        }
                    ) {
                        Text(if (delete) "确认删除" else "删除", color = Copper)
                    }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val entry = n.copy(note = note.trim(), color = color)
                    r.save(
                        r.notes.filterNot {
                            it.id == n.id ||
                                (!it.bookmark &&
                                    !n.bookmark &&
                                    n.point.cfi.isNotEmpty() &&
                                    n.point.cfi == it.point.cfi)
                        } + entry
                    )
                    cancel()
                },
                enabled = n.bookmark || note.isNotBlank() || n.text.isNotBlank(),
            ) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = ::cancel) { Text("取消") } },
    )
}

@Composable
internal fun BookReport(v: Volume) {
    val c = LocalContext.current
    val p = ReaderStore.prefs(c)
    val values = remember(v.id) { p.all }
    var byDuration by rememberSaveable(v.id) { mutableStateOf(true) }
    var shown by rememberSaveable(v.id) {mutableIntStateOf(24)}
    var logging by remember(v.id) {mutableStateOf(!p.getBoolean(v.id+"noRecord",false))}
    val duration = values[v.id + "seconds"] as? Long ?: 0L
    val pages =
        remember(v.id) { v.pages.indices.filter { values.containsKey(v.id + "chapter-" + it) } }
    Column(
        Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PanelBox(color = SoftSea) {
            Small("累计阅读", Tide)
            Strong(Notebook.duration(duration), 27, Tide)
            Small("读过 " + pages.size + " 个章节或页面  ·  " + Notebook.all(c, v).size + " 条标记")
        }
        if(!v.secret)BookSwitch("累计阅读时长",logging,"关闭后保留之前的记录和阅读进度。"){
            logging=it;ShelfFolders.flags(c,listOf(v),"noRecord",!it)
        }
        WeekChart(v.id)
        if (pages.isNotEmpty()) {
            Section("阅读用时 · "+pages.size,if(byDuration)"切到目录顺序" else "按累计时长"){byDuration=!byDuration;shown=24}
            remember(pages,byDuration){
                if(byDuration)pages.sortedByDescending { values[v.id+"chapter-"+it] as? Long?:0L } else pages
            }.take(shown)
                .forEach { i ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Strong(v.pages[i].title, 16, modifier = Modifier.weight(1f))
                        Small(Notebook.duration(values[v.id + "chapter-" + i] as? Long ?: 0L))
                    }
                }
            if(shown<pages.size)TextButton({shown+=48}) {Text("查看更多章节 · 还剩 "+(pages.size-shown))}
        } else Small(if(v.secret)"私密书仅记录本机进度。" else "阅读内容时累计用时，锁屏和切到后台会暂停。",lines=3)
        Spacer(Modifier.height(25.dp))
    }
}

@Composable
internal fun WeekChart(prefix: String = "") {
    val c = LocalContext.current
    val p = ReaderStore.prefs(c)
    val days = (6 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }
    val seconds = days.map { p.getLong(prefix + "day-" + it.toString(), 0L) }
    val max = seconds.maxOrNull()?.coerceAtLeast(60) ?: 60
    Column(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(21.dp)).padding(16.dp)) {
        Strong("近七天", 17)
        Small(
            "合计 " + Notebook.duration(seconds.sum()) + "  ·  阅读 " + seconds.count { it > 0 } + " 天"
        )
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            days.forEachIndexed { i, d ->
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Caption(
                        if (seconds[i] <= 0) "–"
                        else if (seconds[i] < 60) seconds[i].toString() + "秒"
                        else (seconds[i] / 60).toString() + "分"
                    )
                    Box(
                        Modifier.height((4 + seconds[i] * 62f / max).dp)
                            .width(15.dp)
                            .background(
                                if (seconds[i] == 0L) Line
                                else if (i == 6) Tide else Color(0xff83b7aa),
                                CircleShape,
                            )
                    )
                    Caption(if (i == 6) "今天" else d.format(DateTimeFormatter.ofPattern("M/d")))
                }
            }
        }
    }
}
