package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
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

private val InboxFilter.hasScope get() = source != null || folder != null || kind != null

// Only the current ReaderSession owns these locations. Never persist search text or drafts.
private data class ReaderLocation(
    val section: Int, val filter: InboxFilter, val parentScope: InboxFilter?,
    val sourceAfterSearch: Boolean, val searching: Boolean, val brief: Boolean,
    val openedDirectory: ReaderDirectoryState?, val nestedSettings: LazyListState?,
) {
    val backLabel get() = when (section) {
        1 -> "返回我的订阅"
        2 -> "返回发现"
        3 -> "返回阅读设置"
        else -> "返回文章列表"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderInbox(
    session: ReaderSession, accountName: String, back: (() -> Unit)?,
    embedded: Boolean, resume: Boolean, syncFirst: Boolean, consumed: () -> Unit, accounts: () -> Unit,
    initialBrief: BriefDocument? = null, onBriefOpen: () -> Unit = {},
    initialArticle: String? = null, onArticleOpen: () -> Unit = {},
    homeArticle: HomeUpdateTarget.Article? = null, onHomeArticleOpen: () -> Unit = {},
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val jobs = rememberCoroutineScope()
    val actions = remember(session) { ReaderActions(session, jobs) }
    val shelf by session.shelf.collectAsState()
    var filter by remember(session) { mutableStateOf(InboxFilter()) }
    var sortOrders by remember(session) { mutableStateOf<Map<ViewMode, Boolean>>(emptyMap()) }
    fun oldestFirst(mode: ViewMode) = sortOrders[mode] ?: (mode == ViewMode.Unread && shelf.style.oldestUnread)
    var parentScope by remember(session) { mutableStateOf<InboxFilter?>(null) }
    var sourceAfterSearch by remember(session) { mutableStateOf(false) }
    var searching by remember(session) { mutableStateOf(false) }
    var brief by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var section by remember(session) { mutableIntStateOf(0) }
    var trail by remember(session) { mutableStateOf<List<ReaderLocation>>(emptyList()) }
    val primaryDirectory = remember(session) { ReaderDirectoryState() }
    val directories = trail.mapNotNull { it.openedDirectory }
    val directory = directories.lastOrNull() ?: primaryDirectory
    val discovery = remember(session) { ReaderDiscoveryState() }
    val settingsList = remember(session) { LazyListState() }
    var profile by remember { mutableStateOf(false) }
    var transfer by remember { mutableStateOf(false) }
    var syncSettings by remember { mutableStateOf(false) }
    var cards by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<String?>(null) }
    var selected by remember(session) { mutableStateOf<String?>(null) }
    var briefDocument by remember(session) { mutableStateOf<BriefDocument?>(null) }
    var briefOpening by remember { mutableStateOf<String?>(null) }
    var briefJob by remember { mutableStateOf<Job?>(null) }
    var briefSerial by remember { mutableIntStateOf(0) }
    var readingOrder by remember(session) { mutableStateOf<List<String>>(emptyList()) }
    var confirm by remember { mutableStateOf<List<String>>(emptyList()) }
    var advanceAfter by remember { mutableStateOf<Long?>(null) }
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
    // A read-only connection has an extra notice between the filters and the first story.
    val firstStory = if (session.writable) 1 else 2
    val list = rememberTimeline(session, filter, brief, rows, firstStory)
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
    val scopeTitle = shelf.directory.feeds.find { it.id == filter.source }?.readerTitle
        ?: shelf.directory.categories.find { it.id == filter.folder }?.title
        ?: if (filter.source != null || filter.folder != null) "原订阅" else null
    val title = when (section) {
        1 -> "我的订阅"
        2 -> "发现"
        3 -> "阅读设置"
        else -> when {
            brief -> "本机简报"
            filter.kind != null && filter.source == null -> listOfNotNull(scopeTitle, filter.kind?.label).joinToString(" · ")
            else -> scopeTitle ?: "最新文章"
        }
    }
    val unread = remember(rows) { rows.count { it.entry.unread } }
    fun accountStillCurrent(account: String) =
        account == session.account && ReaderSchedule.owner(context) == account
    fun cancelBriefLoad() {
        briefSerial++
        briefJob?.cancel()
        briefJob = null
        briefOpening = null
    }
    fun closeSearch() {
        cancelBriefLoad()
        focus.clearFocus()
        searching = false
        sourceAfterSearch = false
        filter = filter.copy(query = "")
    }
    fun reset() {
        closeSearch()
        brief = false
        parentScope = null
        filter = InboxFilter(oldest = oldestFirst(ViewMode.All))
    }
    fun push(next: Int) {
        cancelBriefLoad()
        focus.clearFocus()
        val openedDirectory = when {
            next != 1 -> null
            directories.isEmpty() -> primaryDirectory
            else -> ReaderDirectoryState()
        }
        val nestedSettings = if (next == 3 && trail.any { it.section == 3 }) LazyListState() else null
        trail = trail + ReaderLocation(section, filter, parentScope, sourceAfterSearch, searching, brief,
            openedDirectory, nestedSettings)
        section = next
    }
    fun restore(index: Int) {
        val previous = trail[index]
        cancelBriefLoad()
        focus.clearFocus()
        // A shortcut can skip a directory. Discard only editors opened by the removed links.
        trail.drop(index).forEach { it.openedDirectory?.editing = null }
        section = previous.section
        filter = previous.filter
        parentScope = previous.parentScope
        sourceAfterSearch = previous.sourceAfterSearch
        searching = previous.searching
        brief = previous.brief
        trail = trail.take(index)
    }
    fun selectTab(next: Int) {
        if (section == next) return
        val index = trail.indexOfLast { it.section == next }
        // Going to settings from an editor's feed must not pop through the hidden draft.
        val crossesEditor = next == 3 && index >= 0 && trail.drop(index).any { it.openedDirectory?.editing != null }
        if (index >= 0 && !crossesEditor) restore(index) else push(next)
    }
    fun openSourceSettings() {
        // Allow one independent settings directory over the original. Repeating this
        // same detour returns to the nearest directory instead of stacking more editors.
        if (directories.size >= 2) selectTab(1) else push(1)
    }
    fun showFeed(feed: Long) {
        push(0)
        reset()
        filter = filter.copy(source = feed)
    }
    fun narrowTo(feed: Long) {
        cancelBriefLoad()
        focus.clearFocus()
        if (feed != filter.source) {
            parentScope = if (filter.source == null && filter.hasScope)
                InboxFilter(folder = filter.folder, kind = filter.kind) else null
            sourceAfterSearch = searching
        }
        filter = filter.copy(source = feed, folder = null, kind = null)
        brief = false
    }
    fun leaveScope() {
        cancelBriefLoad()
        sourceAfterSearch = false
        filter = filter.copy(source = null, folder = parentScope?.folder, kind = parentScope?.kind)
        parentScope = null
    }
    // The system callback outlives the first composition. Read the restored filter on each press.
    val stepBack: () -> Unit = {
        when {
            briefOpening != null -> cancelBriefLoad()
            section != 0 -> restore(trail.lastIndex)
            brief && trail.lastOrNull()?.section == 2 -> restore(trail.lastIndex)
            brief -> brief = false
            filter.hasScope && sourceAfterSearch -> leaveScope()
            searching -> closeSearch()
            trail.isNotEmpty() -> restore(trail.lastIndex)
            filter.hasScope -> leaveScope()
            else -> back?.invoke()
        }
    }
    val backLabel = when {
        section != 0 -> trail.last().backLabel
        brief && trail.lastOrNull()?.section != 2 -> "返回文章列表"
        trail.lastOrNull()?.section == 1 && directory.editing != null -> "返回来源设置"
        trail.isNotEmpty() -> trail.last().backLabel
        filter.hasScope -> if (parentScope != null) "返回分类" else "返回文章列表"
        else -> null
    }
    val localBack = rememberLocalReturn(
        enabled = (trail.isNotEmpty() || brief || searching || filter.hasScope || briefOpening != null) &&
            selected == null && briefDocument == null,
        target = listOf(section, trail, brief, searching, filter.source, filter.folder, filter.kind),
        commit = stepBack,
    )
    val visibleTitle = with(LocalDensity.current) { 96.dp.roundToPx() }
    fun returnToList(id: String) {
        cancelBriefLoad()
        selected = null
        val anchor = readingReturnId(id, readingOrder, rows) ?: return
        val layout = list.layoutInfo
        if (layout.visibleItemsInfo.any { it.key == "story-$anchor" &&
                it.offset >= layout.viewportStartOffset &&
                it.offset + minOf(it.size, visibleTitle) <= layout.viewportEndOffset }) return
        list.requestScrollToItem(rows.indexOfFirst { it.entry.id == anchor } + firstStory)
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
        if (session.shelf.value.rows.none { it.entry.id == id && it.entry.feed == row.entry.feed }) return
        focus.clearFocus()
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
                        BriefSource.loadCached(context, session.account, id, feed)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (serial != briefSerial) return@launch
                briefOpening = null
                briefJob = null
                if (!accountStillCurrent(session.account) ||
                    session.shelf.value.rows.none { it.entry.id == id && it.entry.feed == feed }) return@launch
                val issue = document?.takeIf { it.account == session.account }
                if (issue != null) {
                    selected = null
                    briefDocument = issue
                } else {
                    selected = id
                }
                markOpened(row, id)
                if (issue != null) runCatching { session.visit(id) }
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
            readingOrder = session.shelf.value.rows.map { it.entry.id }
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
        } else if (pref.subscriptionsFirst && homeArticle == null) selectTab(1)
        if (syncFirst) {
            consumed()
            if (actions.ready) actions.fetch(RssQuery(limit = 12), 3)
        } else if (actions.ready) ReaderSchedule.onStart(context, session.account)?.let { sync ->
            actions.fetch(RssQuery(limit = 12), sync.plan.pages, sync)
        }
    }
    val visibleRows by rememberUpdatedState(rows)
    val reading = selected != null || briefDocument != null || briefOpening != null
    LaunchedEffect(list, filter, brief, section, reading, shelf.style.markOnScroll) {
        if (!shelf.style.markOnScroll || !session.writable || brief || section != 0 || reading ||
            filter.mode == ViewMode.Unread) return@LaunchedEffect
        var shown = emptySet<String>()
        var scrolled = false
        snapshotFlow {
            val layout = list.layoutInfo
            val visible = layout.visibleItemsInfo.filter { it.offset >= layout.viewportStartOffset &&
                it.offset + it.size <= layout.viewportEndOffset }
            Triple(list.isScrollInProgress, layout.visibleItemsInfo.firstOrNull()?.index ?: 0,
                visible.mapNotNull { (it.key as? String)?.takeIf { key -> key.startsWith("story-") }?.removePrefix("story-") })
        }.collectLatest { (scrolling, first, visible) ->
            if (scrolling) scrolled = true
            if (!scrolled) {
                shown = visible.toSet()
                return@collectLatest
            }
            shown = shown + visible
            if (!scrolling && first > firstStory) {
                delay(250)
                val read = visibleRows.take(first - firstStory).filter { it.entry.id in shown && it.entry.unread }
                if (read.isNotEmpty()) {
                    shown = shown - read.map { it.entry.id }.toSet()
                    actions.change(read.map { RssMutation(it.entry.id, read = true) },
                        read.map { RssMutation(it.entry.id, read = false) })
                }
            }
            if (!scrolling) scrolled = false
        }
    }
    LaunchedEffect(actions.message, actions.undo) {
        if (actions.message.isNotBlank() && !actions.failed) {
            delay(5500)
            actions.message = ""
            actions.undo = emptyList()
        }
    }
    val scopeUnread = if (!brief && (filter.mode == ViewMode.All || filter.mode == ViewMode.Unread)) unread
        else remember(filter, shelf.rows) { shelf.rows.count(filter.copy(mode = ViewMode.Unread)::includes) }
    val totals = "$unread 未读 · ${rows.size} 篇"
    val cancelUpdate: (() -> Unit)? = actions.updating?.let { job -> { job.cancel() } }
    Column(Modifier.widthIn(max = 780.dp).fillMaxSize().localReturn(localBack)
        .background(if (section == 0) Panel else Paper)) {
        if (section == 0 && searching && !brief) {
            ReaderInboxSearch(filter.query, title.takeIf { filter.hasScope }, {
                cancelBriefLoad()
                filter = filter.copy(query = it)
            }, ::closeSearch, stopSync = cancelUpdate)
        } else if (section == 0) {
            ReaderMasthead(title, actions.ready, embedded, if (back == null && backLabel == null) null else stepBack,
                backLabel = backLabel,
                browse = { cancelBriefLoad(); sources = true },
                search = if (brief) null else ({ cancelBriefLoad(); searching = true }),
                menu = { cancelBriefLoad(); menu = true })
        } else FlowRow(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tool(Mark.BACK, trail.last().backLabel, Navy, Paper, stepBack)
                Row(Modifier.clickable(onClickLabel = "个人资料") { profile = true }
                    .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Strong(title, 23, Navy, lines = 2)
                }
            }
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                if (cancelUpdate != null) StopReaderSync(cancelUpdate)
                else if (actions.ready && section == 1) IconButton({ actions.fetch(RssQuery(limit = 12), 3) }) {
                    Glyph(Mark.REFRESH, Navy, 21.dp, "同步文章")
                }
                if (actions.ready && section == 1) {
                    IconButton({ syncSettings = true }, Modifier.testTag("rss-refresh-alerts")) {
                        Glyph(Mark.CLOCK, Navy, 21.dp, "自动刷新与频道提醒")
                    }
                } else if (section != 1) ReaderAvatar(shelf.profile, accountName, 42.dp) { profile = true }
            }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),
            color = Tide, trackColor = SoftSea)
        if (!actions.ready) {
            if (actions.failed) {
                Notice(actions.message, true)
                TextButton({ actions.start() }) { Text("重新打开文章库") }
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        if (section != 0) {
            if (embedded) ReaderHubBar(section, compact = true, select = ::selectTab)
            if (pendingRows.isNotEmpty() || actions.message.isNotBlank()) {
                ReaderResult(actions, pendingRows.size) { pending = true }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (section) {
                    1 -> ReaderDirectory(shelf, actions, directory, { push(2) }, { transfer = true }, ::showFeed)
                    2 -> ReaderDiscovery(shelf, actions, discovery, { transfer = true }, accounts, {
                        push(0)
                        brief = true
                    }, { selectTab(1) })
                    3 -> ReaderSettingsPage(shelf, accountName, actions, trail.last().nestedSettings ?: settingsList,
                        { profile = true }, accounts, { settings = true }, { history = true },
                        ::openSourceSettings, { transfer = true },
                        { syncSettings = true }, { cards = true }, { pending = true })
                }
            }
            if (!embedded) ReaderHubBar(section, select = ::selectTab)
            return@Column
        }
        val currentMode = if (brief) 4 else filter.mode.ordinal
        ReaderModes(currentMode, scopeUnread) { mode ->
            cancelBriefLoad()
            focus.clearFocus()
            if (mode == currentMode) {
                list.requestScrollToItem(0)
            } else {
                brief = mode == 4
                if (!brief) {
                    val view = ViewMode.entries[mode]
                    filter = filter.copy(mode = view, oldest = oldestFirst(view))
                }
            }
        }
        HorizontalDivider(color = Line)
        val persistentResult = pendingRows.isNotEmpty() || actions.failed
        if (persistentResult) {
            ReaderResult(actions, pendingRows.size) { pending = true }
        }
        if (shelf.style.stickyDate && !brief && rows.isNotEmpty()) {
            val visibleDay by remember(list, rows, firstStory) { derivedStateOf {
                storyDay(rows[(list.firstVisibleItemIndex - firstStory).coerceIn(0, rows.lastIndex)])
            } }
            ReaderDay(visibleDay)
        }
        ReaderListSurface(Modifier.fillMaxWidth().weight(1f), list, working, ::refresh, hint, ::advance) {
            LazyColumn(Modifier.fillMaxSize().testTag("rss-inbox"), state = list,
                contentPadding = PaddingValues(bottom = 26.dp)) {
                item(key = "filters") {
                    if (brief) {
                        Box(Modifier.padding(horizontal = 18.dp)) { Section("过去七天", "偏好记录") { history = true } }
                    } else if (filter.hasScope || searching || filter.oldest) {
                        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            if (filter.hasScope) {
                                TextButton(::leaveScope, contentPadding = PaddingValues(horizontal = 2.dp)) {
                                    Glyph(Mark.CLOSE, Tide, 16.dp, "清除来源筛选")
                                    Spacer(Modifier.width(5.dp))
                                    Text(when {
                                        searching -> title
                                        parentScope != null -> "返回分类"
                                        else -> "全部来源"
                                    }, Modifier.weight(1f, fill = false), color = Tide, maxLines = 2,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(totals, Modifier.weight(1f, fill = false).testTag("rss-list-count"),
                                    color = Quiet, fontSize = 14.sp)
                                if (filter.oldest) TextButton({
                                    cancelBriefLoad()
                                    sortOrders = sortOrders + (filter.mode to false)
                                    filter = filter.copy(oldest = false)
                                }, contentPadding = PaddingValues(2.dp)) { Text("最早优先", color = Tide) }
                            }
                        }
                    }
                }
                if (!session.writable) item { Notice("当前连接只读，仍可使用本机标记、分区和排版。") }
                if (rows.isEmpty()) item {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                        Badge(if (brief) Mark.NOTE else Mark.READ, Tide, SoftSea)
                        Spacer(Modifier.height(14.dp))
                        Strong(when {
                            brief && !shelf.style.recommend -> "已关闭本机推荐"
                            brief -> "还没有匹配的文章"
                            shelf.rows.isEmpty() && session.localOnly -> "从喜欢的来源开始"
                            shelf.rows.isEmpty() -> "从已有订阅接续阅读"
                            filter.query.isNotBlank() -> "没有匹配的文章"
                            else -> "这里还没有文章"
                        }, 20, lines = 2)
                        Spacer(Modifier.height(6.dp))
                        if (brief) TextButton({ if (shelf.style.recommend) reset() else settings = true }) {
                            Text(if (shelf.style.recommend) "查看最新文章" else "阅读偏好")
                        } else if (shelf.rows.isEmpty()) {
                            if (session.localOnly && shelf.directory.feeds.isEmpty()) {
                                Button({ selectTab(2) }) { Text("添加订阅") }
                                TextButton({ transfer = true }) { Text("导入 OPML") }
                            } else Button({ refresh() }, enabled = !working) { Text("同步最近文章") }
                            TextButton(accounts) { Text("切换阅读账号") }
                        } else if (filter.query.isNotBlank()) {
                            TextButton({ filter = filter.copy(query = "") }) { Text("清空关键词") }
                        } else TextButton({ reset() }) { Text("清除筛选") }
                    }
                }
                itemsIndexed(rows, key = { _, row -> "story-" + row.entry.id }) { i, row ->
                    val day = storyDay(row)
                    if (!brief && !shelf.style.stickyDate &&
                        (if (i == 0) day != "今天" else day != storyDay(rows[i - 1]))) ReaderDay(day)
                    val id = row.entry.id
                    val style = if (session.writable) shelf.style
                        else shelf.style.copy(left = SwipeAction.None, right = SwipeAction.None)
                    ArticleSwipe(row, style, actions::toggle) {
                        StoryRow(row, style, session, reasons[id].takeIf { brief },
                            !brief && (filter.kind == Kind.Image || filter.kind == Kind.Video),
                            query = if (brief) "" else filter.query.trim(),
                            source = if (brief || filter.source == row.entry.feed) null else ({ narrowTo(row.entry.feed) }),
                            open = {
                                readingOrder = rows.map { it.entry.id }
                                go(id, fromList = true)
                            }, more = {
                                cancelBriefLoad()
                                target = id
                            })
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = Line)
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
                            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), enabled = !working) {
                            Text((if (next == null) "读取" else "继续加载") + scope + "文章")
                        }
                    } else Small(scope + "已到末页", modifier = Modifier.padding(10.dp))
                }
                if (hint != null) item {
                    TextButton(::advance, Modifier.fillMaxWidth()) { Text(hint) }
                }
            }
        }
        // Successful sync and undo feedback must not push the first visible story down.
        if (!persistentResult && actions.message.isNotBlank()) ReaderResult(actions, 0) { pending = true }
    }
    for (owner in directories) key(owner) {
        ReaderDirectoryOptions(owner, shelf, actions, visible = section == 1 && owner === directory, show = ::showFeed)
    }
    if (profile) ReaderProfileEditor(shelf, accountName, actions) { profile = false }
    if (transfer) ReaderTransfer(shelf.style, session, { settings = true }) { transfer = false }
    if (cards) ReaderCardSettings(actions, shelf) { cards = false }
    if (sources) ReaderSources(shelf, filter, { sources = false }, navigate = {
        sources = false
        selectTab(it)
    }) {
        parentScope = null
        sourceAfterSearch = false
        filter = it
        brief = false
        sources = false
    }
    if (menu) ReaderMenu(
        name = accountName, unread = unread, totals = totals, actions = actions,
        oldest = filter.oldest.takeUnless { brief }, close = { menu = false },
        sync = { menu = false; if (cancelUpdate != null) cancelUpdate() else refresh() },
        reminders = { syncSettings = true },
        sort = {
            menu = false
            cancelBriefLoad()
            val oldest = !filter.oldest
            sortOrders = sortOrders + (filter.mode to oldest)
            filter = filter.copy(oldest = oldest)
        },
        profile = { menu = false; profile = true }, settings = { menu = false; settings = true },
        accounts = { menu = false; accounts() }, history = { menu = false; history = true },
        outbox = { menu = false; pending = true },
        mark = { menu = false; confirm = rows.filter { it.entry.unread }.map { it.entry.id } },
    )
    if (syncSettings) ReaderSyncSettings(actions, close = { syncSettings = false },
        saved = { syncSettings = false; menu = false })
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
        if (current != null) {
            val ordered = remember(readingOrder, byId) { readingOrder.mapNotNull(byId::get) }
            val pos = remember(ordered, id) { ordered.indexOfFirst { it.entry.id == id } }
            key(id, current.entry.link) {
                ReaderArticle(current, shelf.style,
                    shelf.rules[current.entry.feed]?.fullContent == true || shelf.style.preferFull,
                    actions, { returnToList(id) }, { settings = true }, { target = id },
                    if (pos < 0) listOf(current) else ordered, pos.coerceAtLeast(0),
                    navigate = { go(it) })
            }
        } else LaunchedEffect(session, id) {
            if (session.shelf.value.rows.none { it.entry.id == id }) returnToList(id)
        }
    }
    target?.let { id ->
        byId[id]?.let { row ->
            StoryMenu(row, shelf, actions, { target = null }) {
                selected = null
                target = null
                narrowTo(row.entry.feed)
            }
        }
    }
    if (settings) ReaderPreferences(shelf.style, actions) { settings = false }
    briefDocument?.let { document ->
        BriefDesk(
            document,
            close = { briefDocument = null; returnToList(document.entryId) },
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
