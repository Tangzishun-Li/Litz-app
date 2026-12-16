package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.*

internal class ReaderActions(val session: ReaderSession, private val scope: CoroutineScope) {
    var message by mutableStateOf("")
    var updating by mutableStateOf<Job?>(null)
    var failed by mutableStateOf(false)
    var undo by mutableStateOf<List<RssMutation>>(emptyList())
    var ready by mutableStateOf(false)

    fun start() = work {
        open()
        ready = true
    }

    fun work(task: suspend ReaderSession.() -> Unit) = scope.launch {
        try {
            session.task()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
            message = if (e is android.database.sqlite.SQLiteException) "无法写入本机文章库，请检查存储空间"
                else rssMessage(e)
        }
    }

    fun fetch(query: RssQuery, pages: Int) {
        if (updating != null) return
        failed = false
        message = ""
        updating = work {
            try {
                val result = download(query, pages)
                message = if (result.items.isEmpty()) "此范围暂时没有更多文章" else "已同步 " + result.items.size + " 篇"
            } finally {
                updating = null
            }
        }
    }

    fun flush(ids: Set<String>) {
        if (ids.isEmpty() || updating != null) return
        failed = false
        message = ""
        updating = work {
            try {
                val count = retry(ids)
                message = "已同步 " + count + " 项标记"
            } finally {
                updating = null
            }
        }
    }

    fun change(changes: List<RssMutation>, reverse: List<RssMutation> = emptyList()) {
        if (!session.writable || changes.isEmpty()) return
        work {
            val ids = update(account, changes)
            undo = reverse
            failed = false
            message = "已保存到本机"
            retry(ids)
            if (undo == reverse) message = "已同步标记"
        }
    }

    fun toggle(row: Story, action: SwipeAction) {
        val item = row.entry
        fun mutation(value: Boolean) = if (action == SwipeAction.Read) RssMutation(item.id, read = value)
            else RssMutation(item.id, starred = value)
        if (action == SwipeAction.None) return
        val value = if (action == SwipeAction.Read) item.unread else !item.starred
        change(listOf(mutation(value)), listOf(mutation(!value)))
    }
}

private fun InboxFilter.remoteQuery() = RssQuery(feed = source, unreadOnly = mode == ViewMode.Unread,
    starredOnly = mode == ViewMode.Stars, limit = 12)

@Composable
internal fun ReaderInbox(session: ReaderSession, accountName: String, back: () -> Unit, accounts: () -> Unit) {
    val jobs = rememberCoroutineScope()
    val actions = remember(session) { ReaderActions(session, jobs) }
    val shelf by session.shelf.collectAsState()
    var filter by remember { mutableStateOf(InboxFilter()) }
    var searching by remember { mutableStateOf(false) }
    var brief by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var readingOrder by remember { mutableStateOf<List<String>>(emptyList()) }
    var confirm by remember { mutableStateOf<List<String>>(emptyList()) }
    val list = rememberLazyListState()
    val pendingRows = remember(shelf.rows) { shelf.rows.filter { it.pending } }
    val byId = remember(shelf.rows) { shelf.rows.associateBy { it.entry.id } }
    val picks by produceState<List<Related>>(emptyList(), brief, shelf.rows, shelf.votes, shelf.style.recommend) {
        value = if (!brief || !shelf.style.recommend) emptyList() else withContext(Dispatchers.Default) {
            InterestEngine.brief(session.account, shelf.rows.map { it.entry }, shelf.votes, System.currentTimeMillis())
        }
    }
    val reasons = remember(picks) { picks.associateBy { it.item.id } }
    val rows = remember(filter, shelf.rows, brief, picks) {
        if (brief) picks.mapNotNull { byId[it.item.id] } else filter.select(shelf.rows)
    }
    val query = filter.remoteQuery()
    val next = shelf.pages[query.pageKey]
    val working = actions.updating != null
    val title = if (brief) "本机简报" else "收件箱"
    val filterTitle = shelf.directory.feeds.find { it.id == filter.source }?.title
        ?: shelf.directory.categories.find { it.id == filter.folder }?.title
        ?: if (filter.source != null || filter.folder != null) "原订阅" else "所有订阅"
    fun reset() {
        brief = false
        filter = InboxFilter(oldest = filter.oldest)
        searching = false
    }
    fun go(id: String) {
        selected = id
        if (shelf.style.markOnOpen && byId[id]?.entry?.unread == true && session.writable)
            actions.toggle(byId.getValue(id), SwipeAction.Read)
    }
    fun refresh() = actions.fetch(if (brief) RssQuery(limit = 12) else query, 3)
    LaunchedEffect(session) { actions.start() }
    LaunchedEffect(filter, brief) { list.scrollToItem(0) }
    LaunchedEffect(actions.message, actions.undo) {
        if (actions.message.isNotBlank() && !actions.failed) {
            delay(5500)
            actions.message = ""
            actions.undo = emptyList()
        }
    }
    Column(Modifier.widthIn(max = 780.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tool(Mark.BACK, "返回订阅维护", Navy, Paper, back)
            Column(Modifier.weight(1f)) {
                Strong(title, 24, Navy)
                Small(accountName + " · " + if (shelf.directory.fetchedAt == 0L) "尚未同步"
                    else minuteTime(shelf.directory.fetchedAt), lines = 1)
            }
            if (!brief) Tool(Mark.SEARCH, "搜索文章", if (searching) Tide else Navy) {
                if (searching) filter = filter.copy(query = "")
                searching = !searching
            }
            if (working) Tool(Mark.CLOSE, "取消同步", Copper, SoftOrange) { actions.updating?.cancel() }
            else if (actions.ready) Tool(Mark.REFRESH, "同步文章", Tide, SoftSea) { refresh() }
            Tool(Mark.MORE, "阅读选项", Navy) { menu = true }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!actions.ready) {
            if (actions.failed) {
                Notice(actions.message, true)
                TextButton({ actions.start() }) { Text("重新打开文章库") }
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        if (searching && !brief) {
            OutlinedTextField(filter.query, { filter = filter.copy(query = it.take(160)) },
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
                singleLine = true, placeholder = { Text("搜索标题、来源和摘要") }, shape = RoundedCornerShape(20.dp),
                trailingIcon = {
                    IconButton({ searching = false; filter = filter.copy(query = "") }) {
                        Glyph(Mark.CLOSE, Quiet, 17.dp, "关闭搜索")
                    }
                })
        }
        ReaderModes(if (brief) 4 else filter.mode.ordinal) { mode ->
            brief = mode == 4
            if (!brief) filter = filter.copy(mode = ViewMode.entries[mode])
        }
        if (pendingRows.isNotEmpty() || actions.message.isNotBlank()) {
            ReaderResult(actions, pendingRows.size) { pending = true }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("rss-inbox"), state = list,
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 26.dp)) {
            item(key = "filters") {
                if (brief) {
                    Section("过去七天", "偏好记录") { history = true }
                    Small("只从本机文章选取，每个来源最多两篇。不会把文章或偏好上传到 AI 服务。", lines = 3)
                    Spacer(Modifier.height(10.dp))
                } else {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clip(CircleShape).clickable { sources = true }
                            .heightIn(min = 44.dp).padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Glyph(Mark.FOLDER, Tide, 18.dp)
                            Strong(filterTitle, 14, Tide, Modifier.weight(1f, fill = false))
                            Glyph(Mark.DOWN, Tide, 14.dp, "按分类或来源筛选")
                        }
                        Small(rows.size.toString() + " 篇", Quiet)
                        TextButton({ filter = filter.copy(oldest = !filter.oldest) }) {
                            Glyph(Mark.SORT, Lime, 17.dp)
                            Spacer(Modifier.width(4.dp))
                            Text(if (filter.oldest) "最早优先" else "最新优先", fontSize = 12.sp)
                        }
                    }
                    if (filter.source == null) ReaderKinds(filter.kind) { filter = filter.copy(kind = it) }
                    else Small("单源视图包含所有分区", modifier = Modifier.padding(bottom = 8.dp))
                }
            }
            if (!session.writable) item { Notice("当前连接只读，仍可使用本机标记、分区和排版。") }
            if (rows.isEmpty()) item {
                Spacer(Modifier.height(14.dp))
                PanelBox {
                    Badge(if (brief) Mark.NOTE else Mark.READ, Tide, SoftSea)
                    Spacer(Modifier.height(14.dp))
                    Strong(when {
                        brief && !shelf.style.recommend -> "已关闭本机推荐"
                        brief -> "还没有匹配的文章"
                        shelf.rows.isEmpty() -> "从 FreshRSS 接续阅读"
                        else -> "这里还没有文章"
                    }, 20, lines = 2)
                    Spacer(Modifier.height(6.dp))
                    Small(when {
                        brief && !shelf.style.recommend -> "可在阅读偏好中重新开启，保留的记录仍按期限失效。"
                        brief -> "长按一篇文章，选「感兴趣」并写下喜欢的话题。简报会从七天内的其他文章中挑选。"
                        shelf.rows.isEmpty() -> "下载已收录的文章后可以离线阅读。默认打开正文不标已读，手动修改已读和星标会同步到当前账号。"
                        else -> "筛选只作用于已下载的文章。可继续加载或切换订阅范围。"
                    }, lines = 5)
                    if (brief) TextButton({ if (shelf.style.recommend) reset() else settings = true }) {
                        Text(if (shelf.style.recommend) "去收件箱" else "阅读偏好")
                    } else if (shelf.rows.isEmpty()) {
                        Spacer(Modifier.height(18.dp))
                        Button({ refresh() }, enabled = !working) { Text("同步最近文章") }
                        TextButton(accounts) { Text("切换阅读账号") }
                    } else TextButton({ reset() }) { Text("清除筛选") }
                }
            }
            itemsIndexed(rows, key = { _, row -> "story-" + row.entry.id }) { i, row ->
                val day = storyDay(row)
                if (!brief && (i == 0 || day != storyDay(rows[i - 1]))) {
                    Caption(day, Tide, Modifier.padding(top = 12.dp, bottom = 8.dp, start = 3.dp))
                }
                val id = row.entry.id
                val style = if (session.writable) shelf.style
                    else shelf.style.copy(left = SwipeAction.None, right = SwipeAction.None)
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))) {
                    ArticleSwipe(row, style, actions::toggle) {
                        StoryRow(row, style.compact, reasons[id].takeIf { brief }, {
                            readingOrder = rows.map { it.entry.id }
                            go(id)
                        }, { target = id })
                    }
                }
                Spacer(Modifier.height(9.dp))
            }
            if (!brief && shelf.rows.isNotEmpty()) item {
                val scope = when {
                    query.feed != null -> "当前源"
                    query.starredOnly -> "星标"
                    query.unreadOnly -> "未读"
                    else -> "全部订阅"
                }
                if (next != "") {
                    OutlinedButton({ actions.fetch(query.copy(cursor = next), 3) },
                        Modifier.fillMaxWidth(), enabled = !working) {
                        Text((if (next == null) "读取" else "继续加载") + scope + "文章")
                    }
                } else Small(scope + "已到末页", modifier = Modifier.padding(10.dp))
            }
        }
    }
    if (sources) ReaderSources(shelf, filter, { sources = false }) {
        filter = it
        sources = false
    }
    if (menu) ReaderMenu(accountName, rows.count { it.entry.unread }, actions,
        { menu = false }, { menu = false; settings = true }, { menu = false; accounts() },
        { menu = false; history = true }, { menu = false; pending = true },
        { menu = false; confirm = rows.filter { it.entry.unread }.map { it.entry.id } })
    if (confirm.isNotEmpty()) AlertDialog({ confirm = emptyList() },
        title = { Text("将这 " + confirm.size + " 篇标为已读？") },
        text = { Text("只处理当前列表中已下载的未读文章，完成后同步到 FreshRSS。未加载的文章不受影响。") },
        confirmButton = {
            TextButton({
                actions.change(confirm.map { RssMutation(it, read = true) }, confirm.map { RssMutation(it, read = false) })
                confirm = emptyList()
            }) { Text("确认标为已读") }
        }, dismissButton = { TextButton({ confirm = emptyList() }) { Text("取消") } })
    if (pending) ReaderOutbox(pendingRows, actions) { pending = false }
    if (history) ReaderVotes(shelf.votes, actions) { history = false }
    selected?.let { id ->
        val current = byId[id]
        if (current != null) key(id) {
            val pos = readingOrder.indexOf(id)
            ReaderArticle(current, shelf.style, actions, { selected = null }, { settings = true }, { target = id },
                readingOrder.getOrNull(pos - 1)?.takeIf { it in byId }?.let { previous -> { go(previous) } },
                readingOrder.getOrNull(pos + 1)?.takeIf { it in byId }?.let { nextId -> { go(nextId) } })
        }
    }
    target?.let { id ->
        byId[id]?.let { row ->
            StoryMenu(row, shelf, actions, { target = null }) {
                selected = null
                target = null
                reset()
                filter = filter.copy(source = row.entry.feed)
            }
        }
    }
    if (settings) ReaderPreferences(shelf.style, actions) { settings = false }
}

@Composable
private fun ReaderResult(actions: ReaderActions, count: Int, pending: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp)
        .background(if (actions.failed) SoftOrange else SoftSea, RoundedCornerShape(16.dp))
        .padding(horizontal = 12.dp).heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Small(actions.message.ifBlank { "离线操作已保存" }, if (actions.failed) Copper else Tide,
            Modifier.weight(1f).padding(vertical = 6.dp), lines = 3)
        if (actions.undo.isNotEmpty()) TextButton({ actions.change(actions.undo) }) { Text("撤销") }
        if (count > 0) TextButton(pending) { Text("待同步 " + count) }
        if (actions.failed && count == 0) IconButton({ actions.failed = false; actions.message = "" }) {
            Glyph(Mark.CLOSE, Copper, 17.dp, "关闭消息")
        }
    }
}

@Composable
private fun ReaderModes(current: Int, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)
        .background(Panel, CircleShape).padding(3.dp)) {
        (ViewMode.entries.map { it.label } + "简报").forEachIndexed { index, name ->
            Box(Modifier.weight(1f).clip(CircleShape).background(if (index == current) Navy else Panel)
                .clickable { select(index) }.heightIn(min = 41.dp), contentAlignment = Alignment.Center) {
                Strong(name, 14, if (current == index) Panel else Quiet)
            }
        }
    }
}

@Composable
private fun ReaderKinds(kind: Kind?, set: (Kind?) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        (listOf(null) + Kind.entries).forEach { value ->
            val on = kind == value
            Row(Modifier.clip(CircleShape).background(if (on) SoftSea else Panel)
                .clickable { set(value) }.heightIn(min = 38.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Small(value?.label ?: "全分区", if (on) Tide else Quiet)
            }
        }
    }
}

private fun storyDay(row: Story): String {
    if (row.entry.published == 0L) return "日期未知"
    val day = Instant.ofEpochSecond(row.entry.published).atZone(ZoneId.systemDefault()).toLocalDate()
    val today = LocalDate.now()
    return when (day) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> day.format(DateTimeFormatter.ofPattern(if (day.year == today.year) "M 月 d 日" else "yyyy 年 M 月 d 日"))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StoryRow(row: Story, compact: Boolean, pick: Related?, open: () -> Unit, more: () -> Unit) {
    val article = row.entry
    Column(Modifier.fillMaxWidth().background(Panel)
        .combinedClickable(onClick = open, onLongClick = more, onLongClickLabel = "文章操作")
        .padding(start = 16.dp, end = 12.dp, bottom = if (compact) 10.dp else 15.dp, top = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (article.unread) Dot(Tide)
            Small(row.source, if (article.unread) Tide else Quiet, Modifier.weight(1f), lines = 1)
            if (article.starred) Glyph(Mark.BOOKMARK, Copper, 16.dp, "已加星标")
            if (row.pending) Glyph(Mark.CLOCK, Copper, 16.dp, "尚未同步")
            if (article.published > 0L) Small(Instant.ofEpochSecond(article.published)
                .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm")))
            IconButton(more, Modifier.size(40.dp)) { Glyph(Mark.MORE, Quiet, 19.dp, "文章操作") }
        }
        Text(article.title, color = if (article.unread) Navy else Quiet, fontSize = if (compact) 16.sp else 18.sp,
            lineHeight = if (compact) 22.sp else 25.sp, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            fontWeight = if (article.unread) FontWeight.Bold else FontWeight.Medium)
        if (!compact && article.summary.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(remember(article.summary) { article.summary.replace(Regex("\\s+"), " ") },
                color = Quiet, fontSize = 14.sp, lineHeight = 21.sp, maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        Row(Modifier.padding(top = 9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            row.marker?.let { Small(it.label, Color(it.light)) }
            Small(row.kind.label + if (article.unread) " · 未读" else " · 已读", Quiet)
            if (pick != null) Small(if (pick.explore) "换个话题" else pick.reason, Tide, lines = 1)
        }
    }
}
