package site.litzs.pulse.ui

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

@Composable
private fun ArticleSurface(style: ReadingStyle, content: @Composable ColumnScope.(Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(style.page).safeDrawingPadding()) {
        val available = maxWidth
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) { content(available) }
    }
}

@Composable
internal fun ReaderArticle(
    row: Story, style: ReadingStyle, preferFull: Boolean, actions: ReaderActions, close: () -> Unit,
    settings: () -> Unit, menu: () -> Unit, queue: List<Story>, queueIndex: Int, navigate: (String) -> Unit,
) {
    val item = row.entry
    val previous: (() -> Unit)? = queue.getOrNull(queueIndex - 1)?.let { story -> { navigate(story.entry.id) } }
    val following = queue.getOrNull(queueIndex + 1)
    val next: (() -> Unit)? = following?.let { story -> { navigate(story.entry.id) } }
    var showQueue by remember { mutableStateOf(false) }
    val c = LocalContext.current
    var blocks by remember { mutableStateOf<List<ReaderBlock>?>(null) }
    var status by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    val jobs = rememberCoroutineScope()
    val visible = readerVisible()
    var page by remember { mutableStateOf<ArticlePage?>(null) }
    var full by remember { mutableStateOf<ReaderContent?>(null) }
    var showFull by remember { mutableStateOf(false) }
    var short by remember { mutableStateOf(false) }
    var menus by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    var automaticFill by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<Job?>(null) }
    var speaking by remember { mutableStateOf<Int?>(null) }
    var hidden by remember(style.hideBars) { mutableStateOf(false) }
    val useFull = showFull && full != null
    val author = page?.entry?.author.orEmpty()
    val eligible = remember(item.link) { ReaderWeb.address(item.link, image = false) != null }
    var guideProgress by remember { mutableStateOf<Int?>(null) }
    val album = remember(blocks, style.showImage, style.autoImages) {
        val urls = blocks.orEmpty().mapNotNull { it.figure?.takeIf { ref -> ref.type == "image" }?.url }
        ReaderAlbum(if (style.showImage) urls.distinct().take(16) else emptyList(), item.link)
    }
    val gallery by rememberUpdatedState(album)
    val list = rememberLazyListState(row.position ushr 16, row.position and 65535)
    val pastHeading by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    val progress by remember(list) {
        derivedStateOf {
            val info = list.layoutInfo
            when {
                info.totalItemsCount == 0 -> 0f
                !list.canScrollForward -> 1f
                else -> {
                    val height = info.visibleItemsInfo.firstOrNull()?.size?.coerceAtLeast(1) ?: 1
                    ((list.firstVisibleItemIndex + list.firstVisibleItemScrollOffset.toFloat() / height)
                        / info.totalItemsCount).coerceIn(0f, 1f)
                }
            }
        }
    }
    val threshold = with(LocalDensity.current) { 88.dp.toPx() }
    val advance by rememberUpdatedState(next)
    val retreat by rememberUpdatedState(previous)
    var pull by remember { mutableFloatStateOf(0f) }
    val gesture = remember(list, threshold, style.swipeNext, style.hideBars) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (style.hideBars && source == NestedScrollSource.UserInput && consumed.y != 0f)
                    hidden = consumed.y < 0f && list.canScrollForward
                if (source == NestedScrollSource.UserInput && style.swipeNext) {
                    pull = articlePull(pull, available.y,
                        retreat != null && !list.canScrollBackward, advance != null && !list.canScrollForward)
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (style.swipeNext && pull <= -threshold && !list.canScrollForward) advance?.invoke()
                if (style.swipeNext && pull >= threshold && !list.canScrollBackward) retreat?.invoke()
                pull = 0f
                return Velocity.Zero
            }
        }
    }
    LaunchedEffect(item.id, retry) {
        try {
            status = ""
            val loaded = actions.session.page(item.id)
            short = withContext(Dispatchers.Default) { needsArticleText(loaded.entry) }
            full = loaded.saved
            showFull = loaded.saved != null && (preferFull || loaded.automatic || style.autoFull && short)
            page = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "正文读取失败 · " + rssMessage(e)
        }
    }
    val displayed = full?.takeIf { useFull }
    val summary = remember(blocks) { blocks?.let(::readerSummarySection) }
    var expanded by remember(blocks) { mutableStateOf(true) }
    fun revealBlock(index: Int) {
        if (summary != null && index in summary.body) expanded = true
    }
    LaunchedEffect(page, style.markdown, displayed, retry) {
        val entry = page?.entry ?: return@LaunchedEffect
        try {
            blocks = withContext(Dispatchers.Default) {
                articleBlocks(entry, displayed, style.markdown, actions.session.gateway)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "正文读取失败 · " + rssMessage(e)
        }
    }

    fun switchText(value: Boolean) {
        showFull = value
        jobs.launch { list.scrollToItem(0) }
    }
    fun extract(automatic: Boolean) {
        if (request != null) return
        attempted = true
        automaticFill = automatic
        unavailable = false
        status = ""
        val task = jobs.launch(start = CoroutineStart.LAZY) {
            try {
                val result = actions.session.fetchText(item.id, item.link, automatic) ?: return@launch
                full = result
                // A late response must not move the reader, interrupt speech or replace an open picture.
                if (!automatic) switchText(true)
                else if (!list.canScrollBackward && !list.isScrollInProgress && guideProgress == null &&
                    speaking == null && gallery.index < 0 && !menus && !showQueue) showFull = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (automatic) unavailable = true else status = "全文提取失败 · " + rssMessage(e)
            } finally {
                request = null
            }
        }
        request = task
        task.start()
    }
    LaunchedEffect(page, visible, style.autoFull, blocks != null) {
        if (!visible || !style.autoFull && automaticFill) {
            request?.cancel()
            return@LaunchedEffect
        }
        val loaded = page ?: return@LaunchedEffect
        if (style.autoFull && blocks != null && short && !attempted && !loaded.dismissed && full == null)
            extract(true)
    }

    fun launch(share: Boolean) {
        val link = articleUrl(item.link)
        val intent = if (share) {
            val plain = if (style.shareLinkOnly && link.isNotEmpty()) link else
                listOf(item.title, link.ifEmpty { item.summary }).filter { it.isNotBlank() }.joinToString("\n")
            Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, plain), "分享文章")
        } else {
            if (link.isEmpty()) return
            Intent(Intent.ACTION_VIEW, link.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            c.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            status = "没有找到能处理此操作的应用"
        } catch (_: SecurityException) {
            status = "系统未允许此操作"
        }
    }
    ReturnDialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        PanelSystemBars(lightTop = style.paper != 2)
        ArticleSurface(style) { width ->
            val shareInMenu = width < 312.dp
            val scrollTools = width < 252.dp
            if (!hidden || speaking != null) Row(Modifier.widthIn(max = 740.dp).fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .then(if (scrollTools) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Glyph(Mark.BACK, style.foreground, 22.dp, "返回最新文章") }
                if (!scrollTools) {
                    if (pastHeading && width - 252.dp >= with(LocalDensity.current) { 75.sp.toDp() }) {
                        Text(row.sourceLabel, Modifier.weight(1f), color = style.muted, fontSize = 15.sp,
                            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else Spacer(Modifier.weight(1f))
                }
                IconButton({ guideProgress = (progress * 100).toInt() }, enabled = blocks != null) {
                    Glyph(Mark.SEARCH, if (blocks != null) style.foreground else style.muted, 20.dp, "目录与查找")
                }
                ReaderVoice(blocks, style, { list.firstVisibleItemIndex - 1 }, { status = it }) { index ->
                    speaking = index
                    if (index != null) {
                        revealBlock(index)
                        jobs.launch { list.animateScrollToItem(index + 1) }
                    }
                }
                IconButton(settings, Modifier.semantics { contentDescription = "正文排版" }) {
                    Text("Aa", color = style.foreground, fontSize = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
                Box {
                    IconButton({ menus = true }) { Glyph(Mark.MORE, style.foreground, 21.dp, "更多文章操作") }
                    DropdownMenu(expanded = menus, onDismissRequest = { menus = false }) {
                        if (shareInMenu) DropdownMenuItem({ Text("分享文章") }, {
                            menus = false
                            launch(true)
                        }, leadingIcon = { Icon(Icons.Filled.Share, null, Modifier.size(19.dp), Tide) })
                        if (item.link.isNotBlank()) DropdownMenuItem({ Text("查看原文") }, {
                            menus = false
                            launch(false)
                        }, leadingIcon = { Glyph(Mark.EYE, Tide, 19.dp) })
                        DropdownMenuItem({ Text("喜好与标记") }, {
                            menus = false
                            menu()
                        }, leadingIcon = { Glyph(Mark.HEART, Tide, 19.dp) })
                        if (album.urls.isNotEmpty()) DropdownMenuItem({ Text("图片 · " + album.urls.size) }, {
                            menus = false
                            album.index = 0
                        }, leadingIcon = { Glyph(Mark.GRID, Tide, 19.dp) })
                        if (full != null || eligible) HorizontalDivider()
                        if (full != null) DropdownMenuItem({ Text(if (useFull) "切回订阅内容" else "已下载全文") }, {
                            menus = false
                            switchText(!useFull)
                        }, leadingIcon = { Glyph(Mark.READ, Tide, 19.dp) })
                        if (request != null) DropdownMenuItem({ Text("取消提取") }, {
                            menus = false
                            request?.cancel()
                        }, leadingIcon = { Glyph(Mark.CLOSE, Tide, 19.dp) })
                        else if (eligible) DropdownMenuItem({ Text(if (full == null) "提取全文" else "更新全文") }, {
                            menus = false
                            confirm = true
                        }, leadingIcon = { Glyph(Mark.REFRESH, Tide, 19.dp) })
                        if (full != null && request == null) DropdownMenuItem({ Text("清除本篇下载的全文") }, {
                            menus = false
                            clear = true
                        }, leadingIcon = { Glyph(Mark.CLOSE, Copper, 19.dp) })
                    }
                }
            }
            val track = Modifier.fillMaxWidth().height(2.dp)
            val trackColor = style.muted.copy(alpha = .12f)
            if (blocks == null && status.isBlank()) {
                LinearProgressIndicator(modifier = track, color = style.accent, trackColor = trackColor)
            } else {
                LinearProgressIndicator(progress = { progress }, color = style.accent, modifier = track,
                    trackColor = trackColor, strokeCap = StrokeCap.Butt, gapSize = 0.dp, drawStopIndicator = {})
            }
            if (pull > 0f && previous != null)
                Small(if (pull >= threshold) "松开进入上一篇" else "下拉进入上一篇", style.accent)
            if (status.isNotBlank()) {
                Notice(status, true)
                if (blocks == null) TextButton({ retry++ }) { Text("重新读取正文") }
            }
            if (row.pending) Small(if (actions.failed) "待同步 · " + actions.message else "标记已存本机，等待同步",
                style.accent, Modifier.padding(vertical = 4.dp), lines = 2)
            val text = blocks
            if (text == null) {
                Spacer(Modifier.weight(1f))
            } else {
                fun position() = (list.firstVisibleItemIndex.coerceAtMost(32767) shl 16) +
                    list.firstVisibleItemScrollOffset.coerceAtMost(65535)
                LaunchedEffect(item.id) {
                    snapshotFlow { position() }.collectLatest { value ->
                        delay(400)
                        actions.session.position(item.id, value)
                    }
                }
                DisposableEffect(item.id) {
                    onDispose {
                        val value = position()
                        actions.work { this.position(item.id, value) }
                    }
                }
                SelectionContainer(Modifier.weight(1f).widthIn(max = 740.dp).fillMaxWidth()) {
                    LazyColumn(state = list, modifier = Modifier.fillMaxSize().nestedScroll(gesture),
                        contentPadding = PaddingValues(start = style.margin.dp, end = style.margin.dp,
                            top = 20.dp, bottom = 28.dp)) {
                        item {
                            ArticleHeading(row, style, actions.session, author, useFull)
                        }
                        itemsIndexed(text) { index, block ->
                            val figure = block.figure
                            when {
                                summary != null && index == summary.heading -> DisableSelection {
                                    SummaryHeader(summary.ai, style, expanded) { expanded = !expanded }
                                }
                                summary != null && index in summary.body -> if (expanded) {
                                    val last = index == summary.body.last
                                    Box(Modifier.fillMaxWidth().padding(bottom = if (last) 18.dp else 0.dp)
                                        .summaryPanel(style, first = false, last = last)
                                        .padding(horizontal = 14.dp)) {
                                        ArticleParagraph(block, style, speaking == index, inSummary = true)
                                    }
                                }
                                figure == null -> ArticleParagraph(block, style, speaking == index)
                                figure.type != "image" || figure.url in album.urls -> DisableSelection {
                                    ReaderInlineFigure(figure, album, actions.session, style, item.link)
                                }
                            }
                        }
                        item {
                            Spacer(Modifier.height(10.dp))
                            HorizontalDivider(color = style.muted.copy(alpha = .18f))
                            when {
                                !useFull && full != null -> TextButton({ switchText(true) }) {
                                    Text("阅读全文", color = style.accent)
                                }
                                request != null -> ArticleEndStatus("正在补全正文…", style)
                                unavailable -> ArticleEndStatus("原站暂时不可用，已保留订阅内容。", style)
                                (if (useFull) full?.truncated == true else item.truncated) ->
                                    ArticleEndStatus("本篇内容较长，可在更多操作中查看原文。", style)
                                following == null -> ArticleEndStatus("读完了", style)
                            }
                            if (following != null && next != null) DisableSelection {
                                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "阅读下一篇", onClick = next)
                                    .padding(vertical = 17.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(if (style.swipeNext && pull <= -threshold) "松开进入下一篇"
                                            else "接下来 · " + following.sourceLabel,
                                            color = style.accent, fontSize = 15.sp, lineHeight = 21.sp,
                                            fontWeight = FontWeight.Medium)
                                        Text(following.articleLabel, color = style.foreground, fontSize = style.size.sp,
                                            fontFamily = style.typeface(), fontWeight = FontWeight.SemiBold,
                                            lineHeight = (style.size * 1.4f).sp)
                                    }
                                    Glyph(Mark.NEXT, style.muted, 20.dp, modifier = Modifier.padding(start = 12.dp))
                                }
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = style.muted.copy(alpha = .16f))
            if (hidden) TextButton({ hidden = false }, Modifier.heightIn(min = 48.dp)) {
                Text("显示阅读工具", color = style.accent)
            } else Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
                .then(if (width < 256.dp) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                val sizeToFit = if (width < 256.dp) Modifier else Modifier.weight(1f, fill = false)
                Row(sizeToFit.background(style.accent.copy(alpha = .065f), RoundedCornerShape(24.dp)),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ previous?.invoke() }, enabled = previous != null) {
                        Glyph(Mark.BACK, if (previous == null) style.muted.copy(alpha = .4f) else style.foreground,
                            20.dp, "上一篇")
                    }
                    ReadingQueueButton(queueIndex, queue.size, style, sizeToFit) { showQueue = true }
                    IconButton({ next?.invoke() }, enabled = next != null) {
                        Glyph(Mark.NEXT, if (next == null) style.muted.copy(alpha = .4f) else style.foreground,
                            20.dp, "下一篇")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (actions.session.writable) {
                        IconButton({ actions.toggle(row, SwipeAction.Read) }) {
                            Glyph(if (item.unread) Mark.DONE else Mark.EYE, style.foreground, 21.dp,
                                if (item.unread) "标为已读" else "标为未读")
                        }
                        IconButton({ actions.toggle(row, SwipeAction.Star) }) {
                            Icon(if (item.starred) Icons.Filled.Star else Icons.Outlined.Star,
                                if (item.starred) "取消星标" else "加星标", Modifier.size(23.dp),
                                if (!item.starred) style.foreground else if (style.paper == 2) Apricot else Copper)
                        }
                    } else Text("只读", color = style.muted, fontSize = 14.sp)
                    if (!shareInMenu) IconButton({ launch(true) }) {
                        Icon(Icons.Filled.Share, "分享文章", Modifier.size(20.dp), style.foreground)
                    }
                }
            }
        }
    }
    ReaderGallery(album, actions.session, style)
    if (showQueue) ReadingQueueSheet(queue, queueIndex, { showQueue = false }) { id ->
        showQueue = false
        if (id != item.id) navigate(id)
    }
    guideProgress?.let { percent ->
        ReaderGuide(blocks.orEmpty(), percent, style, { index ->
            guideProgress = null
            revealBlock(index - 1)
            jobs.launch { list.scrollToItem(index); hidden = false }
        }, { actions.work { this.style(style.copy(focusWords = !style.focusWords)) } }) { guideProgress = null }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("从原站提取全文？") },
        text = { Text("将直接访问 " + item.link.toHttpUrlOrNull()?.host +
            " 并在本机保存正文。图片按你的阅读设置载入，原订阅内容会保留。") },
        confirmButton = { TextButton({ confirm = false; extract(false) }) { Text("提取本篇") } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
    if (clear) AlertDialog({ clear = false }, title = { Text("清除本篇全文？") },
        text = { Text("保留原订阅内容。以后打开本篇时不会再自动提取，可从更多操作手动恢复。") },
        confirmButton = {
            TextButton({
                clear = false
                jobs.launch {
                    try {
                        actions.session.clearText(item.id)
                        attempted = true
                        full = null
                        switchText(false)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { status = rssMessage(e) }
                }
            }) { Text("清除全文") }
        }, dismissButton = { TextButton({ clear = false }) { Text("取消") } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArticleHeading(row: Story, style: ReadingStyle, session: ReaderSession, author: String, full: Boolean) {
    val titleSize = style.size + 8
    Text(if (style.titleUppercase) row.articleLabel.uppercase() else row.articleLabel,
        Modifier.fillMaxWidth().testTag("rss-reading-title").semantics { heading() },
        color = style.foreground, fontSize = titleSize.sp, lineHeight = (titleSize * 1.32f).sp,
        fontFamily = style.typeface(), textAlign = articleAlignment(style.titleAlign),
        fontWeight = if (style.titleBold) FontWeight.Bold else FontWeight.Normal)
    val alignment = when (style.titleAlign) {
        1 -> Alignment.End
        2 -> Alignment.CenterHorizontally
        else -> Alignment.Start
    }
    val source = row.sourceLabel
    FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, alignment),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (style.showIcon) ReaderSourceIcon(source, row, session, style, 21.dp)
            Text(source, color = style.accent, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
        }
        if (author.isNotBlank() && author.trim() != source.trim()) {
            Text(author, color = style.muted, fontSize = 15.sp, lineHeight = 21.sp)
        }
        if (row.entry.published > 0) Text(minuteTime(row.entry.published),
            color = style.muted, fontSize = 15.sp, lineHeight = 21.sp)
        if (full) Text("全文", color = style.accent, fontSize = 15.sp, lineHeight = 21.sp)
        row.marker?.let { mark ->
            Text(mark.label, fontSize = 15.sp, lineHeight = 21.sp,
                color = Color(if (style.paper == 2) mark.dark else mark.light))
        }
    }
}

@Composable
private fun ArticleEndStatus(message: String, style: ReadingStyle) {
    Text(message, Modifier.padding(top = 14.dp), color = style.muted, fontSize = 14.sp, lineHeight = 21.sp)
}

// Keep each summary paragraph in its original lazy item for search, speech and saved positions.
private fun Modifier.summaryPanel(style: ReadingStyle, first: Boolean, last: Boolean): Modifier {
    val shape = RoundedCornerShape(topEnd = if (first) 12.dp else 0.dp, bottomEnd = if (last) 12.dp else 0.dp)
    return clip(shape).background(style.accent.copy(alpha = .06f)).drawBehind {
        val rail = 2.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - rail
        drawRect(style.accent.copy(alpha = .6f), Offset(x, 0f), Size(rail, size.height))
    }
}

@Composable
private fun SummaryHeader(ai: Boolean, style: ReadingStyle, expanded: Boolean, toggle: () -> Unit) {
    val title = if (ai) "AI 摘要" else "来源摘要"
    Row(Modifier.fillMaxWidth().padding(bottom = if (expanded) 0.dp else 18.dp)
        .summaryPanel(style, first = true, last = !expanded)
        .testTag("rss-article-summary").semantics { stateDescription = if (expanded) "已展开" else "已收起" }
        .clickable(onClickLabel = if (expanded) "收起摘要" else "展开摘要", onClick = toggle)
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(title, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 22.sp, color = style.accent,
            fontWeight = FontWeight.SemiBold)
        Glyph(if (expanded) Mark.DOWN else Mark.NEXT, style.accent, 16.dp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderGuide(
    blocks: List<ReaderBlock>, percent: Int, style: ReadingStyle, jump: (Int) -> Unit,
    toggleFocus: () -> Unit, close: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val matches by produceState<List<Pair<Int, String>>>(emptyList(), blocks, query) {
        value = withContext(Dispatchers.Default) { readerMatches(blocks, query) }
    }
    LibrarySheet("目录与查找", close, "当前进度 " + percent + "%") {
        val keyboard = LocalSoftwareKeyboardController.current
        val focus = LocalFocusManager.current
        fun dismissKeyboard() {
            keyboard?.hide()
            focus.clearFocus()
        }
        fun navigate(index: Int) {
            dismissKeyboard()
            jump(index)
        }
        TextField(query, { query = it.take(120) }, Modifier.fillMaxWidth().testTag("rss-article-find"), singleLine = true,
            placeholder = { Text("查找正文") }, leadingIcon = { Glyph(Mark.SEARCH, Tide, 19.dp) },
            trailingIcon = if (query.isEmpty()) null else ({
                IconButton({ query = "" }) { Glyph(Mark.CLOSE, Quiet, 17.dp, "清空查找") }
            }),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { dismissKeyboard() }),
            shape = RoundedCornerShape(20.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Paper, unfocusedContainerColor = Paper,
                focusedTextColor = Navy, unfocusedTextColor = Navy, cursorColor = Tide,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ navigate(0) }) { Text("回到开头") }
            TextButton(toggleFocus) { Text(if (style.focusWords) "关闭单词加粗" else "加粗单词前半段") }
        }
        if (matches.isEmpty()) {
            Text(if (query.isBlank()) "暂无小标题" else "没有匹配的段落",
                Modifier.fillMaxWidth().padding(vertical = 24.dp), color = Quiet,
                textAlign = TextAlign.Center, fontSize = 16.sp)
        } else {
            val results = rememberLazyListState()
            LaunchedEffect(query) { results.requestScrollToItem(0) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("rss-guide-list"), state = results) {
                items(matches) { (index, line) ->
                    Row(Modifier.fillMaxWidth().clickable { navigate(index + 1) }.padding(vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text((index + 1).toString(), color = Tide, fontSize = 14.sp, lineHeight = 20.sp)
                        Text(line, Modifier.weight(1f), color = Navy, fontSize = 16.sp, lineHeight = 24.sp,
                            fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Glyph(Mark.NEXT, Quiet, 16.dp)
                    }
                    HorizontalDivider(color = Line)
                }
            }
        }
    }
}

private fun articleAlignment(value: Int) = when (value) {
    1 -> TextAlign.End
    2 -> TextAlign.Center
    3 -> TextAlign.Justify
    else -> TextAlign.Start
}

@Composable
private fun ArticleParagraph(block: ReaderBlock, style: ReadingStyle, speaking: Boolean, inSummary: Boolean = false) {
    val code = block.role == "pre" || block.role == "table"
    val quote = block.role == "quote"
    val caption = block.role == "caption"
    val heading = block.role.startsWith("h")
    val decorated = code || quote
    val size = style.size + when {
        code || caption -> -2
        inSummary -> -1
        heading -> if (block.role == "h1") 5 else 3
        else -> 0
    }
    val context = LocalContext.current
    val content = remember(block, style, context) {
        buildAnnotatedString {
            for (run in block.runs) {
                val start = length
                withStyle(SpanStyle(
                    fontWeight = if (run.bold) FontWeight.Bold else null,
                    fontStyle = if (run.italic) FontStyle.Italic else null,
                    fontFamily = if (run.code) FontFamily.Monospace else null,
                    textDecoration = if (run.strike) TextDecoration.LineThrough else null,
                )) {
                    val line = if (heading && style.subheadUppercase) run.text.uppercase() else run.text
                    append(line)
                    if (style.focusWords && !heading && !code && !run.code) {
                        for (word in Regex("[a-zA-Z]{3,}").findAll(line)) {
                            val offset = start + word.range.first
                            addStyle(SpanStyle(fontWeight = FontWeight.Bold), offset, offset + (word.value.length + 1) / 2)
                        }
                    }
                }
                if (run.link.isNotEmpty() && length > start) {
                    val link = LinkAnnotation.Url(run.link, TextLinkStyles(
                        SpanStyle(color = style.accent, textDecoration = TextDecoration.Underline))) {
                        visit(context, run.link)
                    }
                    addLink(link, start, length)
                }
            }
        }
    }
    val extra = if (speaking) Modifier.background(style.accent.copy(alpha = .16f), RoundedCornerShape(8.dp))
        else if (decorated) Modifier.background(style.accent.copy(alpha = .075f),
        RoundedCornerShape(12.dp)).padding(14.dp) else Modifier
    Text(content, modifier = Modifier.fillMaxWidth()
        .padding(start = (block.depth * style.indent).dp,
            bottom = if (inSummary) style.gap.coerceAtLeast(10).dp else style.gap.dp).then(extra),
        color = if (caption) style.muted else if (quote) style.accent else style.foreground,
        textAlign = if (caption) TextAlign.Center else if (code) TextAlign.Start else
            articleAlignment(if (heading) style.subheadAlign else style.align),
        fontSize = size.sp, lineHeight = (size * style.height).sp, letterSpacing = style.spacing.sp,
        fontFamily = if (code) FontFamily.Monospace else style.typeface(),
        fontWeight = if ((heading && style.subheadBold) || (!heading && style.bold)) FontWeight.Bold else FontWeight.Normal)
}
