package site.litzs.pulse.ui

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderArticle(
    row: Story, style: ReadingStyle, actions: ReaderActions, close: () -> Unit,
    settings: () -> Unit, menu: () -> Unit, previous: (() -> Unit)?, next: (() -> Unit)?,
) {
    val item = row.entry
    val c = LocalContext.current
    var blocks by remember { mutableStateOf<List<ReaderBlock>?>(null) }
    var status by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState(row.position ushr 16, row.position and 65535)
    LaunchedEffect(item.id, style.markdown, retry) {
        try {
            status = ""
            val story = actions.session.article(item.id)
            blocks = withContext(Dispatchers.Default) {
                val text = story.entry.content.orEmpty()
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
            val plain = listOf(item.title, link.ifEmpty { item.summary }).filter { it.isNotBlank() }.joinToString("\n")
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
            Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Glyph(Mark.BACK, style.accent, desc = "返回收件箱") }
                Strong(row.source, 15, style.accent, Modifier.weight(1f))
                IconButton(settings) { Glyph(Mark.EDIT, style.foreground, 21.dp, "正文排版") }
                IconButton({ launch(true) }) { Glyph(Mark.SEND, style.foreground, 21.dp, "分享文章") }
                IconButton(menu) { Glyph(Mark.MORE, style.foreground, 21.dp, "更多文章操作") }
            }
            HorizontalDivider(color = style.muted.copy(alpha = .22f))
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
                    LazyColumn(state = list, modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 23.dp, end = 23.dp, top = 24.dp, bottom = 34.dp)) {
                        item {
                            Text(item.title, color = style.foreground, fontSize = (style.size + 7).sp,
                                fontFamily = style.typeface(), fontWeight = FontWeight.Bold,
                                lineHeight = (style.size + 16).sp)
                            Spacer(Modifier.height(11.dp))
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                Small(row.kind.label, style.accent)
                                Small(if (item.published > 0) minuteTime(item.published) else "时间未知", style.muted)
                                row.marker?.let {
                                    Small(it.label, androidx.compose.ui.graphics.Color(if (style.paper == 2) it.dark else it.light))
                                }
                            }
                            Spacer(Modifier.height(26.dp))
                        }
                        items(text) { block -> ArticleParagraph(block, style) }
                        item {
                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(color = style.muted.copy(alpha = .22f))
                            Spacer(Modifier.height(16.dp))
                            Small(when {
                                item.truncated -> "已显示订阅中可缓存的部分内容，完整内容请查看原文。"
                                item.link.isBlank() -> "已读到订阅内容末尾，来源未提供原文链接。"
                                else -> "已读到订阅内容末尾。图片和视频可在原文查看。"
                            }, style.muted, lines = 4)
                            if (item.link.isNotBlank()) TextButton({ launch(false) }) {
                                Text("在浏览器打开原文", color = style.accent)
                                Glyph(Mark.NEXT, style.accent, 16.dp)
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = style.muted.copy(alpha = .22f))
            Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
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
}

@Composable
private fun ArticleParagraph(block: ReaderBlock, style: ReadingStyle) {
    val code = block.role == "pre" || block.role == "table"
    val quote = block.role == "quote"
    val heading = block.role.startsWith("h")
    val decorated = code || quote
    val size = style.size + when {
        code -> -2
        heading -> if (block.role == "h1") 5 else 3
        else -> 0
    }
    val content = remember(block) {
        buildAnnotatedString {
            for (run in block.runs) {
                withStyle(SpanStyle(
                    fontWeight = if (run.bold) FontWeight.Bold else null,
                    fontStyle = if (run.italic) FontStyle.Italic else null,
                    fontFamily = if (run.code) FontFamily.Monospace else null,
                    textDecoration = if (run.strike) TextDecoration.LineThrough else null,
                )) { append(run.text) }
            }
        }
    }
    val extra = if (decorated) Modifier.background(style.accent.copy(alpha = .075f),
        RoundedCornerShape(12.dp)).padding(14.dp) else Modifier
    Text(content, modifier = Modifier.fillMaxWidth()
        .padding(start = (block.depth * style.indent).dp, bottom = style.gap.dp).then(extra),
        color = if (quote) style.accent else style.foreground,
        fontSize = size.sp, lineHeight = (size * style.height).sp, letterSpacing = style.spacing.sp,
        fontFamily = if (code) FontFamily.Monospace else style.typeface(),
        fontWeight = if (heading || style.bold) FontWeight.Bold else FontWeight.Normal)
}
