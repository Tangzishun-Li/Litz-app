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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.BriefDesk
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
            reportFailure(e)
        }
    }

    private fun reportFailure(e: Exception) {
        failed = true
        message = if (e is android.database.sqlite.SQLiteException) "无法写入本机文章库，请检查存储空间"
            else rssMessage(e)
    }

    fun fetch(query: RssQuery, pages: Int, automatic: ReaderSyncScope? = null) {
        if (updating != null) return
        failed = false
        message = ""
        updating = work {
            try {
                val result = downloadResult(query, pages, automatic)
                val warning = result.warning
                val batch = result.batch
                message = warning ?: if (batch.items.isEmpty()) "此范围暂时没有更多文章" else "已同步 " + batch.items.size + " 篇"
                failed = warning != null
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
        val ids = changes.mapTo(linkedSetOf()) { it.entryId }
        val epoch = ReaderSchedule.epoch
        val ticket = session.intentTicket
        val local = session.localOnly
        ReaderIntents.submit(session.account) {
            val committed = try {
                session.commitIntent(epoch, ticket) { applyReaderChanges(changes, local) }
            } catch (e: Exception) {
                scope.launch { if (session.liveValid(epoch, ticket)) reportFailure(e) }
                null
            }
            if (committed == null) return@submit
            scope.launch {
                if (!session.liveValid(epoch, ticket)) return@launch
                undo = reverse
                failed = false
                message = "已保存到本机"
                if (local) return@launch
                work {
                    val count = retry(ids)
                    if (undo == reverse) message = if (count > 0) "已同步标记" else "已保存到本机"
                }
            }
        }
    }

    fun markRead(row: Story) {
        if (!session.writable) return
        val id = row.entry.id
        val epoch = ReaderSchedule.epoch
        val ticket = session.intentTicket
        val local = session.localOnly
        ReaderIntents.submit(session.account) {
            var reverse: RssMutation? = null
            val committed = try {
                session.commitIntent(epoch, ticket) { reverse = markReadChange(id, local) }
            } catch (e: Exception) {
                scope.launch { if (session.liveValid(epoch, ticket)) reportFailure(e) }
                null
            }
            if (committed == null) return@submit
            val mutation = reverse ?: return@submit
            scope.launch {
                if (!session.liveValid(epoch, ticket)) return@launch
                undo = listOf(mutation)
                failed = false
                message = "已保存到本机"
                if (local) return@launch
                work {
                    val count = retry(setOf(id))
                    if (undo == listOf(mutation)) message = if (count > 0) "已同步标记" else "已保存到本机"
                }
            }
        }
    }

    fun toggle(row: Story, action: SwipeAction) {
        if (action == SwipeAction.None || !session.writable) return
        val id = row.entry.id
        val field = if (action == SwipeAction.Read) Flag.Read else Flag.Star
        val epoch = ReaderSchedule.epoch
        val ticket = session.intentTicket
        val local = session.localOnly
        ReaderIntents.submit(session.account) {
            var reverse: RssMutation? = null
            val committed = try {
                session.commitIntent(epoch, ticket) { reverse = flipChange(id, field, local) }
            } catch (e: Exception) {
                scope.launch { if (session.liveValid(epoch, ticket)) reportFailure(e) }
                null
            }
            if (committed == null) return@submit
            val mutation = reverse ?: return@submit
            scope.launch {
                if (!session.liveValid(epoch, ticket)) return@launch
                undo = listOf(mutation)
                failed = false
                message = "已保存到本机"
                if (local) return@launch
                work {
                    val count = retry(setOf(id))
                    if (undo == listOf(mutation)) message = if (count > 0) "已同步标记" else "已保存到本机"
                }
            }
        }
    }
}

private fun InboxFilter.remoteQuery() = RssQuery(feed = source, unreadOnly = mode == ViewMode.Unread,
    starredOnly = mode == ViewMode.Stars, limit = 12)

@Composable
internal fun ReaderInbox(
    session: ReaderSession, accountName: String, back: () -> Unit,
    embedded: Boolean, resume: Boolean, syncFirst: Boolean, consumed: () -> Unit, accounts: () -> Unit,
    initialBrief: BriefDocument? = null, onBriefOpen: () -> Unit = {},
    initialArticle: String? = null, onArticleOpen: () -> Unit = {},
    homeArticle: HomeUpdateTarget.Article? = null, onHomeArticleOpen: () -> Unit = {},
) {
    val context = LocalContext.current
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
    var section by remember { mutableIntStateOf(0) }
    var profile by remember { mutableStateOf(false) }
    var transfer by remember { mutableStateOf(false) }
    var syncSettings by remember { mutableStateOf(false) }
    var cards by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var briefDocument by remember { mutableStateOf<BriefDocument?>(null) }
    var briefOpening by remember { mutableStateOf<String?>(null) }
    var briefJob by remember { mutableStateOf<Job?>(null) }
    var briefSerial by remember { mutableIntStateOf(0) }
    var readingOrder by remember { mutableStateOf<List<String>>(emptyList()) }
    var confirm by remember { mutableStateOf<List<String>>(emptyList()) }
    var advanceAfter by remember { mutableStateOf<Long?>(null) }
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
    val nextFeed = remember(shelf, filter) { nextReaderFeed(shelf, filter) }
    val allowEnd = !working && !brief && rows.isNotEmpty() && (next == "" || session.localOnly) &&
        shelf.style.nextSource != 0 && filter.query.isBlank() && filter.mode in listOf(ViewMode.All, ViewMode.Unread)
    val markAtEnd = session.writable && shelf.style.nextSource == 2 && rows.any { it.entry.unread } &&
        (filter.source != null || filter.mode == ViewMode.Unread)
    val hint = when {
        !allowEnd -> null
        markAtEnd && nextFeed != null -> "确认已读并前往「" + nextFeed.readerTitle + "」"
        markAtEnd -> "确认已读"
        nextFeed != null -> "切换到「" + nextFeed.readerTitle + "」"
        else -> null
    }
    fun advance() {
        if (hint == null) return
        if (markAtEnd) {
            advanceAfter = nextFeed?.id
            confirm = rows.filter { it.entry.unread }.map { it.entry.id }
        } else if (nextFeed != null) filter = filter.copy(source = nextFeed.id)
    }
    val title = when (section) {
        1 -> "我的订阅"
        2 -> "发现"
        3 -> "阅读设置"
        else -> if (brief) "本机简报" else "最新文章"
    }
    val filterTitle = shelf.directory.feeds.find { it.id == filter.source }?.readerTitle
        ?: shelf.directory.categories.find { it.id == filter.folder }?.title
        ?: if (filter.source != null || filter.folder != null) "原订阅" else "所有订阅"
    fun reset() {
        brief = false
        filter = InboxFilter(oldest = filter.oldest)
        searching = false
    }
    fun accountStillCurrent(account: String) =
        account == session.account && ReaderSchedule.owner(context) == account
    fun cancelBriefLoad() {
        briefSerial++
        briefJob?.cancel()
        briefJob = null
        briefOpening = null
    }
    fun markOpened(row: Story, id: String) {
        val currentShelf = session.shelf.value
        if (!currentShelf.style.markOnOpen || !session.writable) return
        val latest = currentShelf.rows.firstOrNull { it.entry.id == id } ?: row
        if (latest.entry.unread) actions.markRead(latest)
    }
    val accountRevision by ReaderSchedule.accountsChanged.collectAsState()
    LaunchedEffect(accountRevision) {
        if (!accountStillCurrent(session.account)) {
            cancelBriefLoad()
            briefDocument = null
            selected = null
        }
    }
    fun go(id: String, fromList: Boolean = false) {
        val row = byId[id] ?: return
        val link = httpsSource(row.entry.link)
        if (fromList && shelf.rules[row.entry.feed]?.browser == true && link.isNotEmpty()) {
            cancelBriefLoad()
            visit(context, link)
            markOpened(row, row.entry.id)
            return
        }
        if (BriefSource.isBriefFeed(row.source) && Part.INTERESTS.enabled(context) &&
            accountStillCurrent(session.account)) {
            if (briefOpening == id) return
            cancelBriefLoad()
            briefOpening = id
            val serial = briefSerial
            val feed = row.entry.feed
            briefJob = jobs.launch {
                val document = try {
                    withContext(Dispatchers.IO) {
                        val loaded = runCatching {
                            BriefSource.loadCached(context, session.account, id, feed)
                        }.getOrNull()
                        if (loaded != null) runCatching { session.visit(id) }
                        loaded
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (serial != briefSerial) return@launch
                briefOpening = null
                briefJob = null
                if (document != null && document.account == session.account && accountStillCurrent(session.account)) {
                    selected = null
                    briefDocument = document
                } else {
                    selected = id
                }
                markOpened(row, id)
            }
            return
        }
        cancelBriefLoad()
        selected = id
        markOpened(row, id)
    }
    LaunchedEffect(session, initialBrief, actions.ready, accountRevision) {
        val target = initialBrief ?: return@LaunchedEffect
        if (!actions.ready) return@LaunchedEffect
        if (!Part.INTERESTS.enabled(context) || !accountStillCurrent(target.account) ||
            target.account != session.account) {
            onBriefOpen()
            return@LaunchedEffect
        }
        val row = session.shelf.value.rows.firstOrNull {
            it.entry.id == target.entryId && it.entry.feed == target.feedId
        }
        if (row == null) {
            onBriefOpen()
            return@LaunchedEffect
        }
        cancelBriefLoad()
        val serial = briefSerial
        briefOpening = row.entry.id
        val document = try {
            withContext(Dispatchers.IO) {
                val loaded = runCatching {
                    BriefSource.loadCached(context, target.account, target.entryId, target.feedId)
                }.getOrNull()
                if (loaded != null) runCatching { session.visit(target.entryId) }
                loaded
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (serial != briefSerial) {
            onBriefOpen()
            return@LaunchedEffect
        }
        briefOpening = null
        if (document != null && document.account == session.account && accountStillCurrent(target.account)) {
            selected = null
            briefDocument = document
            markOpened(row, row.entry.id)
        } else {
            selected = null
        }
        onBriefOpen()
    }
    // A feed or account may change while the inbox is opening. Never resolve a
    // home tap by entry ID alone, and use the same native reader as a list tap.
    LaunchedEffect(session, homeArticle, actions.ready, accountRevision, shelf.rows) {
        val request = homeArticle ?: return@LaunchedEffect
        if (!actions.ready) return@LaunchedEffect
        val latest = session.shelf.value
        if (accountStillCurrent(request.account) &&
            latest.directory.feeds.any { it.id == request.feedId && !it.disabled } &&
            latest.rows.any { it.entry.id == request.entryId && it.entry.feed == request.feedId }) {
            // The StateFlow may have finished opening just before Compose receives the rows.
            if (byId[request.entryId]?.entry?.feed != request.feedId) return@LaunchedEffect
            readingOrder = shelf.rows.map { it.entry.id }
            go(request.entryId)
        }
        onHomeArticleOpen()
    }
    LaunchedEffect(session, initialArticle, actions.ready, accountRevision) {
        val id = initialArticle ?: return@LaunchedEffect
        if (!actions.ready) return@LaunchedEffect
        val row = session.shelf.value.rows.firstOrNull { it.entry.id == id }
        if (row != null && accountStillCurrent(session.account)) {
            cancelBriefLoad()
            brief = false
            selected = id
            markOpened(row, id)
        }
        onArticleOpen()
    }
    fun refresh() = actions.fetch(if (brief) RssQuery(limit = 12) else query, 3)
    LaunchedEffect(session) {
        actions.start().join()
        val loaded = session.shelf.value
        val pref = loaded.style
        filter = filter.copy(mode = pref.initial, oldest = pref.initial == ViewMode.Unread && pref.oldestUnread)
        if (resume && actions.ready) {
            readingOrder = loaded.rows.map { it.entry.id }
            val targetId = loaded.lastOpened ?: readingOrder.firstOrNull()
            if (targetId == null) actions.message = "还没有离线文章。请先同步文章。"
            else {
                val row = loaded.rows.firstOrNull { it.entry.id == targetId }
                val resumeSerial = briefSerial
                val document = if (row != null && BriefSource.isBriefFeed(row.source) &&
                    Part.INTERESTS.enabled(context) && accountStillCurrent(session.account)) {
                    withContext(Dispatchers.IO) {
                        val loaded = runCatching {
                            BriefSource.loadCached(context, session.account, targetId, row.entry.feed)
                        }.getOrNull()
                        if (loaded != null) runCatching { session.visit(targetId) }
                        loaded
                    }
                } else null
                if (resumeSerial == briefSerial) {
                    if (document != null) briefDocument = document else selected = targetId
                    if (row != null && loaded.style.markOnOpen && session.writable && row.entry.unread)
                        actions.markRead(row)
                }
            }
        } else if (pref.subscriptionsFirst && homeArticle == null) section = 1
        if (syncFirst) {
            consumed()
            if (actions.ready) actions.fetch(RssQuery(limit = 12), 3)
        } else if (actions.ready) ReaderSchedule.onStart(context, session.account)?.let { sync ->
            actions.fetch(RssQuery(limit = 12), sync.plan.pages, sync)
        }
    }
    LaunchedEffect(filter, brief) { list.scrollToItem(0) }
    val visibleRows by rememberUpdatedState(rows)
    LaunchedEffect(list, filter, brief, section, shelf.style.markOnScroll) {
        if (!shelf.style.markOnScroll || !session.writable || brief || section != 0 ||
            filter.mode == ViewMode.Unread) return@LaunchedEffect
        var shown = emptySet<String>()
        snapshotFlow {
            val layout = list.layoutInfo
            val visible = layout.visibleItemsInfo.filter { it.offset >= layout.viewportStartOffset &&
                it.offset + it.size <= layout.viewportEndOffset }
            Triple(list.isScrollInProgress, layout.visibleItemsInfo.firstOrNull()?.index ?: 0,
                visible.mapNotNull { (it.key as? String)?.takeIf { key -> key.startsWith("story-") }?.removePrefix("story-") })
        }.collectLatest { (scrolling, first, visible) ->
            shown = shown + visible
            if (!scrolling && first > 1) {
                delay(250)
                val read = visibleRows.take(first - 1).filter { it.entry.id in shown && it.entry.unread }
                if (read.isNotEmpty()) {
                    shown = shown - read.map { it.entry.id }.toSet()
                    actions.change(read.map { RssMutation(it.entry.id, read = true) },
                        read.map { RssMutation(it.entry.id, read = false) })
                }
            }
        }
    }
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
            Tool(Mark.BACK, if (embedded) "返回上页" else "返回订阅维护", Navy, Paper, back)
            Column(Modifier.weight(1f).clickable(onClickLabel = "个人资料") { profile = true }) {
                Strong(title, 24, Navy)
                Small(shelf.profile.nickname.ifBlank { accountName } + " · " + if (shelf.directory.fetchedAt == 0L) "尚未同步"
                    else minuteTime(shelf.directory.fetchedAt), lines = 1)
            }
            if (section == 0 && !brief) Tool(Mark.SEARCH, "搜索文章", if (searching) Tide else Navy) {
                if (searching) filter = filter.copy(query = "")
                searching = !searching
            }
            if (working) Tool(Mark.CLOSE, "取消同步", Copper, SoftOrange) { actions.updating?.cancel() }
            else if (actions.ready && section <= 1) Tool(Mark.REFRESH, "同步文章", Tide, SoftSea) {
                if (section == 0) refresh() else actions.fetch(RssQuery(limit = 12), 3)
            }
            if (actions.ready && section <= 1) {
                IconButton({ syncSettings = true }, Modifier.testTag("rss-refresh-alerts")) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Glyph(Mark.CLOCK, Tide, 18.dp, "自动刷新与频道提醒")
                        Text("提醒", color = Tide, fontSize = 11.sp)
                    }
                }
            }
            if (section == 0) Tool(Mark.MORE, "阅读选项", Navy) { menu = true }
            else if (section != 1) ReaderAvatar(shelf.profile, accountName, 42.dp) { profile = true }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!actions.ready) {
            if (actions.failed) {
                Notice(actions.message, true)
                TextButton({ actions.start() }) { Text("重新打开文章库") }
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        if (embedded) ReaderHubBar(section, compact = true) { section = it }
        if (section != 0) {
            if (pendingRows.isNotEmpty() || actions.message.isNotBlank()) {
                ReaderResult(actions, pendingRows.size) { pending = true }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (section) {
                    1 -> ReaderDirectory(shelf, actions, { section = 2 }, { transfer = true }) { feed ->
                        reset()
                        filter = filter.copy(source = feed)
                        section = 0
                    }
                    2 -> ReaderDiscovery(shelf, actions, { transfer = true }, accounts, {
                        brief = true
                        section = 0
                    }, { section = 1 })
                    3 -> ReaderSettingsPage(shelf, accountName, actions, { profile = true }, accounts,
                        { settings = true }, { history = true }, { section = 1 }, { transfer = true },
                        { syncSettings = true }, { cards = true }, { pending = true })
                }
            }
            if (!embedded) ReaderHubBar(section) { section = it }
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
            if (!brief) filter = filter.copy(mode = ViewMode.entries[mode],
                oldest = if (mode == 1) shelf.style.oldestUnread else filter.oldest)
        }
        if (pendingRows.isNotEmpty() || actions.message.isNotBlank()) {
            ReaderResult(actions, pendingRows.size) { pending = true }
        }
        if (shelf.style.stickyDate && !brief) {
            val visibleDay by remember(rows) { derivedStateOf {
                rows.getOrNull(list.firstVisibleItemIndex - 1)?.let(::storyDay)
            } }
            visibleDay?.let { Caption(it, Tide, Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) }
        }
        ReaderListSurface(Modifier.fillMaxWidth().weight(1f), list, working, ::refresh, hint, ::advance) {
            LazyColumn(Modifier.fillMaxSize().testTag("rss-inbox"), state = list,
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
                            Small(
                                rows.count { it.entry.unread }.toString() + " 未读 · " + rows.size + " 篇",
                                Quiet,
                                modifier = Modifier.testTag("rss-list-count"),
                            )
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
                            shelf.rows.isEmpty() && session.localOnly -> "从喜欢的来源开始"
                            shelf.rows.isEmpty() -> "从已有订阅接续阅读"
                            else -> "这里还没有文章"
                        }, 20, lines = 2)
                        Spacer(Modifier.height(6.dp))
                        Small(when {
                            brief && !shelf.style.recommend -> "可在阅读偏好中重新开启，保留的记录仍按期限失效。"
                            brief -> "长按一篇文章，选「感兴趣」并写下喜欢的话题。简报会从七天内的其他文章中挑选。"
                            shelf.rows.isEmpty() && session.localOnly -> "在发现中添加来源或导入 OPML。同步时手机会直接访问所选来源，标记只保存在本机。"
                            shelf.rows.isEmpty() -> "下载已收录的文章后可以离线阅读。打开正文默认标为已读，可在阅读偏好中关闭；手动修改已读和星标会同步到当前账号。"
                            else -> "筛选只作用于已下载的文章。可继续加载或切换订阅范围。"
                        }, lines = 5)
                        if (brief) TextButton({ if (shelf.style.recommend) reset() else settings = true }) {
                            Text(if (shelf.style.recommend) "查看最新文章" else "阅读偏好")
                        } else if (shelf.rows.isEmpty()) {
                            Spacer(Modifier.height(18.dp))
                            if (session.localOnly && shelf.directory.feeds.isEmpty()) {
                                Button({ section = 2 }) { Text("添加订阅") }
                                TextButton({ transfer = true }) { Text("导入 OPML") }
                            } else Button({ refresh() }, enabled = !working) { Text("同步最近文章") }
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
                            StoryRow(row, style, session, reasons[id].takeIf { brief }, {
                                readingOrder = rows.map { it.entry.id }
                                go(id, fromList = true)
                            }, { target = id })
                        }
                    }
                    Spacer(Modifier.height(9.dp))
                }
                if (!brief && shelf.rows.isNotEmpty() && !session.localOnly) item {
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
                if (hint != null) item {
                    TextButton(::advance, Modifier.fillMaxWidth()) { Text(hint) }
                }
            }
        }
        if (!embedded) ReaderHubBar(section) { section = it }
    }
    if (profile) ReaderProfileEditor(shelf, accountName, actions) { profile = false }
    if (transfer) ReaderTransfer(shelf.style, session, { transfer = false; settings = true }) { transfer = false }
    if (syncSettings) ReaderSyncSettings(actions) { syncSettings = false }
    if (cards) ReaderCardSettings(actions, shelf) { cards = false }
    if (sources) ReaderSources(shelf, filter, { sources = false }) {
        filter = it
        sources = false
    }
    if (menu) ReaderMenu(accountName, rows.count { it.entry.unread }, actions,
        { menu = false }, { menu = false; settings = true }, { menu = false; accounts() },
        { menu = false; history = true }, { menu = false; pending = true },
        { menu = false; confirm = rows.filter { it.entry.unread }.map { it.entry.id } })
    if (confirm.isNotEmpty()) AlertDialog({ confirm = emptyList(); advanceAfter = null },
        title = { Text("将这 " + confirm.size + " 篇标为已读？") },
        text = { Text("只处理当前列表中已下载的未读文章，未加载的文章不受影响。" +
            if (session.localOnly) "状态仅在本机保存。" else "完成后同步到当前账号。") },
        confirmButton = {
            TextButton({
                actions.change(confirm.map { RssMutation(it, read = true) }, confirm.map { RssMutation(it, read = false) })
                advanceAfter?.let { filter = filter.copy(source = it) }
                advanceAfter = null
                confirm = emptyList()
            }) { Text("确认标为已读") }
        }, dismissButton = { TextButton({ confirm = emptyList(); advanceAfter = null }) { Text("取消") } })
    if (pending) ReaderOutbox(pendingRows, actions) { pending = false }
    if (history) ReaderVotes(shelf.votes, actions) { history = false }
    selected?.let { id ->
        val current = byId[id]
        if (current != null) key(id, current.entry.link) {
            val pos = readingOrder.indexOf(id)
            ReaderArticle(current, shelf.style, shelf.rules[current.entry.feed]?.fullContent == true || shelf.style.preferFull,
                actions, { selected = null }, { settings = true }, { target = id },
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
    briefDocument?.let { document ->
        BriefDesk(
            document,
            close = { briefDocument = null },
            accountCurrent = { accountStillCurrent(document.account) },
            session = session,
            style = shelf.style,
        )
    }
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
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp)) {
        (ViewMode.entries.map { it.label } + "简报").forEachIndexed { index, name ->
            val on = index == current
            Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).semantics { selected = on }
                .clickable { select(index) }.heightIn(min = 44.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Strong(name, 15, if (on) Tide else Quiet)
                Spacer(Modifier.height(4.dp))
                Box(Modifier.size(22.dp, 3.dp).background(if (on) Tide else Paper, CircleShape))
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
