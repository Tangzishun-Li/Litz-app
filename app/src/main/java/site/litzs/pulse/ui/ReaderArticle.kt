package site.litzs.pulse.ui

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderArticle(
    row: Story, style: ReadingStyle, preferFull: Boolean, actions: ReaderActions, close: () -> Unit,
    settings: () -> Unit, menu: () -> Unit, previous: (() -> Unit)?, next: (() -> Unit)?,
) {
    val item = row.entry
    val c = LocalContext.current
    var blocks by remember { mutableStateOf<List<ReaderBlock>?>(null) }
    var status by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    val jobs = rememberCoroutineScope()
    var request by remember { mutableStateOf<Job?>(null) }
    var full by remember { mutableStateOf<ReaderContent?>(null) }
    var author by remember { mutableStateOf("") }
    var showFull by remember { mutableStateOf(preferFull) }
    var confirm by remember { mutableStateOf(false) }
    var speaking by remember { mutableStateOf<Int?>(null) }
    var hidden by remember(style.hideBars) { mutableStateOf(false) }
    val useFull = showFull && full != null
    var guideProgress by remember { mutableStateOf<Int?>(null) }
    val album = remember(blocks, useFull, item.thumbnail, style.showImage) {
        val inline = blocks.orEmpty().mapNotNull { it.figure?.takeIf { ref -> ref.type == "image" }?.url }
        val legacy = if (useFull) full?.images.orEmpty() else listOfNotNull(item.thumbnail)
        ReaderAlbum(if (!style.showImage) emptyList() else (inline + legacy).distinct()
            .filter { readerFigure("image", it, "") != null }.take(16))
    }
    val list = rememberLazyListState(row.position ushr 16, row.position and 65535)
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
    LaunchedEffect(item.id, style.markdown, retry, showFull) {
        try {
            status = ""
            val story = actions.session.openArticle(item.id)
            author = story.entry.author
            full = actions.session.fullText(item.id)
            val saved = full?.takeIf { showFull }
            blocks = withContext(Dispatchers.Default) {
                val text = saved?.html ?: story.entry.content.orEmpty()
                readerText(text, style.markdown).ifEmpty {
                    listOf(ReaderBlock("body", 0, listOf(ReaderRun(story.entry.summary
                        .ifBlank { "源中没有提供正文，可查看原文。" }, false, false, false, false))))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "正文读取失败 · " + rssMessage(e)
        }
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
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        PanelSystemBars(lightTop = style.paper != 2)
        Column(Modifier.fillMaxSize().background(style.page).safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (!hidden || speaking != null) Row(Modifier.widthIn(max = 740.dp).fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Glyph(Mark.BACK, style.accent, desc = "返回收件箱") }
                Column(Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = "目录与查找" }
                    .clickable(enabled = blocks != null) { guideProgress = (progress * 100).toInt() },
                    verticalArrangement = Arrangement.Center) {
                    Strong(row.source, 15, style.accent)
                    Small("目录 · 查找", style.muted, lines = 1)
                }
                ReaderVoice(blocks, style, { list.firstVisibleItemIndex - 1 }, { status = it }) { index ->
                    speaking = index
                    if (index != null) jobs.launch { list.animateScrollToItem(index + 1) }
                }
                IconButton(settings) { Glyph(Mark.EDIT, style.foreground, 21.dp, "正文排版") }
                IconButton({ launch(true) }) { Icon(Icons.Filled.Share, "分享文章", Modifier.size(21.dp), style.foreground) }
                IconButton(menu) { Glyph(Mark.MORE, style.foreground, 21.dp, "更多文章操作") }
            }
            LinearProgressIndicator(progress = { progress }, color = style.accent,
                trackColor = style.muted.copy(alpha = .14f), modifier = Modifier.fillMaxWidth().height(2.dp))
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
                if (status.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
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
                            top = 24.dp, bottom = 34.dp)) {
                        item {
                            Text(if (style.titleUppercase) item.title.uppercase() else item.title,
                                Modifier.fillMaxWidth(), color = style.foreground, fontSize = (style.size + 7).sp,
                                fontFamily = style.typeface(), textAlign = articleAlignment(style.titleAlign),
                                fontWeight = if (style.titleBold) FontWeight.Bold else FontWeight.Normal,
                                lineHeight = (style.size + 16).sp)
                            Spacer(Modifier.height(11.dp))
                            if (author.isNotBlank()) Small(author, style.muted, lines = 2)
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                Small(row.kind.label, style.accent)
                                Small(if (item.published > 0) minuteTime(item.published) else "时间未知", style.muted)
                                row.marker?.let {
                                    Small(it.label, androidx.compose.ui.graphics.Color(if (style.paper == 2) it.dark else it.light))
                                }
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                                if (full != null) TextButton({
                                    showFull = !showFull
                                    jobs.launch { list.scrollToItem(0) }
                                }) { Text(if (useFull) "切回订阅内容" else "已下载全文", color = style.accent) }
                                if (request != null) {
                                    TextButton({ request?.cancel() }) { Text("取消加载", color = style.accent) }
                                } else if (httpsSource(item.link).isNotBlank()) TextButton({ confirm = true }) {
                                    Text(if (full != null) "更新全文" else "加载全文", color = style.accent)
                                }
                                if (album.urls.isNotEmpty()) TextButton({ album.index = 0 }) {
                                    Text("图片 · " + album.urls.size, color = style.accent)
                                }
                                if (item.link.isNotBlank()) TextButton({ launch(false) }) {
                                    Text("查看原文", color = style.accent)
                                }
                                TextButton(menu) { Text("喜好与标记", color = style.accent) }
                            }
                            Spacer(Modifier.height(12.dp))
                        }
                        itemsIndexed(text) { index, block ->
                            val figure = block.figure
                            if (figure == null) ArticleParagraph(block, style, speaking == index)
                            else if (figure.type != "image" || figure.url in album.urls) DisableSelection {
                                ReaderInlineFigure(figure, album, actions.session, style)
                            }
                        }
                        item {
                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(color = style.muted.copy(alpha = .22f))
                            Spacer(Modifier.height(16.dp))
                            Small(when {
                                (if (useFull) full?.truncated == true else item.truncated) ->
                                    "已显示可缓存的部分内容，完整内容请查看原文。"
                                useFull -> "已读到提取正文的末尾，原文排版可能有所不同。"
                                item.link.isBlank() -> "已读到订阅内容末尾，来源未提供原文链接。"
                                else -> "已读到订阅内容末尾。"
                            }, style.muted, lines = 4)
                            if (item.link.isNotBlank()) TextButton({ launch(false) }) {
                                Text("在浏览器打开原文", color = style.accent)
                                Glyph(Mark.NEXT, style.accent, 16.dp)
                            }
                            if (full != null) TextButton({
                                jobs.launch {
                                    try {
                                        actions.session.clearText(item.id)
                                        full = null
                                        showFull = false
                                        retry++
                                        list.scrollToItem(0)
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { status = rssMessage(e) }
                                }
                            }) { Text("清除本篇下载的全文", color = style.accent) }
                            if (style.swipeNext && next != null)
                                Small(if (pull <= -threshold) "松开进入下一篇" else "上拉进入下一篇", style.muted)
                        }
                    }
                }
            }
            HorizontalDivider(color = style.muted.copy(alpha = .22f))
            if (hidden) TextButton({ hidden = false }, Modifier.heightIn(min = 40.dp)) {
                Text("显示阅读工具", color = style.accent)
            } else Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton({ previous?.invoke() }, enabled = previous != null) {
                    Glyph(Mark.BACK, style.muted.copy(alpha = if (previous == null) .35f else 1f), 19.dp, "上一篇")
                }
                if (actions.session.writable) {
                    TextButton({ actions.toggle(row, SwipeAction.Read) }) {
                        Text(if (item.unread) "标为已读" else "标为未读", color = style.accent)
                    }
                    TextButton({ actions.toggle(row, SwipeAction.Star) }) {
                        Text(if (item.starred) "取消星标" else "加星标", color = when {
                            !item.starred -> style.accent
                            style.paper == 2 -> Apricot
                            else -> Copper
                        })
                    }
                } else Small("只读", style.muted)
                IconButton({ next?.invoke() }, enabled = next != null) {
                    Glyph(Mark.NEXT, style.muted.copy(alpha = if (next == null) .35f else 1f), 19.dp, "下一篇")
                }
            }
        }
    }
    ReaderGallery(album, actions.session, style)
    guideProgress?.let { percent ->
        ReaderGuide(blocks.orEmpty(), percent, style, { index ->
            guideProgress = null
            jobs.launch { list.scrollToItem(index); hidden = false }
        }, { actions.work { this.style(style.copy(focusWords = !style.focusWords)) } }) { guideProgress = null }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("从原站提取全文？") },
        text = { Text("将直接访问 " + item.link.toHttpUrlOrNull()?.host +
            " 并在本机保存提取的正文，图片仍按需载入。原订阅内容会保留。") },
        confirmButton = {
            TextButton({
                confirm = false
                request = jobs.launch {
                    try {
                        status = ""
                        actions.session.fetchText(item.id)
                        showFull = true
                        retry++
                        list.scrollToItem(0)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { status = "全文加载失败 · " + rssMessage(e) }
                    finally { request = null }
                }
            }) { Text("提取本篇") }
        }, dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

@Composable
private fun ReaderGuide(
    blocks: List<ReaderBlock>, percent: Int, style: ReadingStyle, jump: (Int) -> Unit,
    toggleFocus: () -> Unit, close: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val matches by produceState<List<Pair<Int, String>>>(emptyList(), blocks, query) {
        value = withContext(Dispatchers.Default) { readerMatches(blocks, query) }
    }
    LibrarySheet("目录与查找", close, "当前进度 " + percent + "% · 仅在本篇查找") {
        OutlinedTextField(query, { query = it.take(120) }, Modifier.fillMaxWidth().testTag("rss-article-find"), singleLine = true,
            placeholder = { Text("查找正文") }, leadingIcon = { Glyph(Mark.SEARCH, Tide, 20.dp) },
            shape = RoundedCornerShape(19.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ jump(0) }) { Text("回到开头") }
            TextButton(toggleFocus) { Text(if (style.focusWords) "关闭单词加粗" else "加粗单词前半段") }
        }
        if (matches.isEmpty()) Notice(if (query.isBlank()) "本篇没有小标题，可以输入文字定位段落。" else "本篇没有匹配的段落。")
        else LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("rss-guide-list")) {
            items(matches) { (index, line) ->
                Row(Modifier.fillMaxWidth().clickable { jump(index + 1) }.padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Small((index + 1).toString(), Tide)
                    Strong(line, 16, Print, Modifier.weight(1f), lines = 3)
                    Glyph(Mark.NEXT, Quiet, 16.dp)
                }
                HorizontalDivider(color = Line)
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
private fun ArticleParagraph(block: ReaderBlock, style: ReadingStyle, speaking: Boolean) {
    val code = block.role == "pre" || block.role == "table"
    val quote = block.role == "quote"
    val caption = block.role == "caption"
    val heading = block.role.startsWith("h")
    val decorated = code || quote
    val size = style.size + when {
        code || caption -> -2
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
        .padding(start = (block.depth * style.indent).dp, bottom = style.gap.dp).then(extra),
        color = if (caption) style.muted else if (quote) style.accent else style.foreground,
        textAlign = if (caption) TextAlign.Center else if (code) TextAlign.Start else
            articleAlignment(if (heading) style.subheadAlign else style.align),
        fontSize = size.sp, lineHeight = (size * style.height).sp, letterSpacing = style.spacing.sp,
        fontFamily = if (code) FontFamily.Monospace else style.typeface(),
        fontWeight = if ((heading && style.subheadBold) || (!heading && style.bold)) FontWeight.Bold else FontWeight.Normal)
}
