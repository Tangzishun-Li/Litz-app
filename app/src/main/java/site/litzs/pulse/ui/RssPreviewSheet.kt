package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.rss.readerTitle

internal val LocalRssPreview = staticCompositionLocalOf<(Context, Pairing, FeedIndex, Long) -> RssEntrySource> {
    ::freshPreview
}

@Composable
internal fun RssPreviewSheet(
    account: String, feed: Feed, source: RssEntrySource, close: () -> Unit,
) {
    key(account, feed.id, source) {
        var mode by remember { mutableIntStateOf(0) }
        var selected by remember { mutableStateOf<RssEntry?>(null) }
        LibrarySheet(feed.readerTitle, close, "文章预览 · 只读，不改变已读或星标") {
            Options(listOf("最近", "未读", "星标"), mode) { mode = it }
            key(mode) {
                var page by remember { mutableStateOf(PreviewList()) }
                var attempt by remember { mutableIntStateOf(0) }
                var loading by remember { mutableStateOf(true) }
                var error by remember { mutableStateOf<String?>(null) }
                var loadedAt by remember { mutableLongStateOf(0) }
                LaunchedEffect(attempt) {
                    loading = true
                    error = null
                    try {
                        val query = RssQuery(feed = feed.id, unreadOnly = mode == 1, starredOnly = mode == 2,
                            cursor = page.next, limit = 12)
                        val batch = source.entries(account, query)
                        page = page.append(batch)
                        loadedAt = Instant.now().epochSecond
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = rssMessage(e)
                    } finally {
                        loading = false
                    }
                }
                val today = java.time.LocalDate.now()
                val zone = ZoneId.systemDefault()
                val time = DateTimeFormatter.ofPattern("HH:mm")
                fun date(item: RssEntry) = item.published.takeIf { it > 0 }?.let { Instant.ofEpochSecond(it).atZone(zone) }
                if (loadedAt > 0) Small("已加载 " + page.items.size + " 篇  ·  " + minuteTime(loadedAt),
                    modifier = Modifier.padding(top = 10.dp))
                LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(page.items, key = { _, row -> row.id }) { i, row ->
                        val timestamp = date(row)
                        val day = timestamp?.toLocalDate()
                        if (i == 0 || day != date(page.items[i - 1])?.toLocalDate()) {
                            Caption(when (day) {
                                null -> "日期未知"
                                today -> "今天"
                                today.minusDays(1) -> "昨天"
                                else -> day.toString()
                            }, Tide, Modifier.padding(top = 5.dp, bottom = 8.dp))
                        }
                        PanelBox(color = Paper, pad = 15, click = { selected = row }) {
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                if (row.unread) Dot(Tide)
                                Small(if (row.unread) "未读" else "已读", if (row.unread) Tide else Quiet)
                                if (row.starred) Small("已加星标", Copper)
                                Spacer(Modifier.weight(1f))
                                if (timestamp != null) Small(time.format(timestamp))
                            }
                            Spacer(Modifier.height(5.dp))
                            Strong(BriefSource.articleLabel(feed.title, row.title), 17, Navy, lines = 2)
                            if (row.summary.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                val excerpt = remember(row.summary) {
                                    row.summary.lineSequence().filter { it.isNotBlank() }.joinToString(" ") { it.trim() }
                                }
                                Small(excerpt, Print, lines = 3)
                            }
                        }
                    }
                    item {
                        when {
                            loading -> {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Small("正在读取订阅内容", modifier = Modifier.padding(top = 8.dp))
                            }
                            error != null -> {
                                Notice("预览读取失败 · " + error, true)
                                TextButton({ attempt++ }) { Text("重试读取这一页") }
                            }
                            page.next != null -> OutlinedButton({ attempt++ }, Modifier.fillMaxWidth()) {
                                Text("加载下一页")
                            }
                            page.items.isEmpty() -> Notice(listOf("这个源还没有文章", "暂无未读文章", "暂无星标文章")[mode])
                            else -> Small("已到最后一页")
                        }
                    }
                }
            }
        }
        selected?.let { row -> ArticleDetail(feed, row) { selected = null } }
    }
}

@Composable
private fun ArticleDetail(feed: Feed, row: RssEntry, back: () -> Unit) {
    ReturnDialog(back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        PanelSystemBars(lightTop = true)
        Column(Modifier.fillMaxSize().background(Panel).safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(end = 18.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(back) { Glyph(Mark.BACK, Tide, desc = "返回文章列表") }
                Strong(feed.readerTitle, 15, Tide, Modifier.weight(1f))
                Tag("只读预览", Tide, SoftSea)
            }
            HorizontalDivider(color = Line)
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState()).padding(horizontal = 23.dp, vertical = 24.dp)) {
                SelectionContainer {
                    Column {
                        Text(BriefSource.articleLabel(feed.title, row.title), color = Navy, style = MaterialTheme.typography.headlineSmall,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, lineHeight = 34.sp)
                        Spacer(Modifier.height(11.dp))
                        Small(minuteTime(row.published) + (if (row.unread) "  ·  未读" else "  ·  已读") +
                            if (row.starred) "  ·  星标" else "")
                        Spacer(Modifier.height(22.dp))
                        Text(row.summary.ifBlank { "这个订阅只提供了标题。" }, color = Print, fontSize = 18.sp,
                            lineHeight = 31.sp)
                    }
                }
                Spacer(Modifier.height(28.dp))
                Small("内容来自 FreshRSS 已收录的订阅，可能仅含节选。可回到常用阅读器查看原文。", lines = 4)
            }
        }
    }
}
