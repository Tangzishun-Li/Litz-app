package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import site.litzs.pulse.data.Feed
import site.litzs.pulse.data.RssQuery
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ReaderDirectory(
    shelf: ReaderShelf, actions: ReaderActions, add: () -> Unit, transfer: () -> Unit, show: (Long) -> Unit,
) {
    var term by remember { mutableStateOf("") }
    var sort by remember { mutableIntStateOf(0) }
    var kind by remember { mutableStateOf<Kind?>(null) }
    var edit by remember { mutableStateOf<Feed?>(null) }
    val rows = remember(shelf.rows) { shelf.rows.groupBy { it.entry.feed } }
    val unread = remember(rows) { rows.mapValues { (_, items) -> items.count { it.entry.unread } } }
    val choices = remember(shelf.directory, shelf.assigned, rows, term, sort, kind) {
        val groups = shelf.directory.categories.associate { it.id to it.title }
        val feeds = shelf.directory.feeds.filter { feed ->
            (kind == null || (shelf.assigned[feed.id] ?: feed.defaultKind()) == kind) &&
                (feed.matchesReaderTitle(term.trim()) || groups[feed.categoryId].orEmpty().contains(term.trim(), true))
        }
        when (sort) {
            1 -> feeds.sortedByDescending { unread[it.id] ?: 0 }
            2 -> feeds.sortedByDescending { rows[it.id]?.firstOrNull()?.entry?.published ?: 0 }
            else -> feeds.sortedBy { it.readerTitle }
        }
    }
    val groups = shelf.directory.categories.associate { it.id to it.title }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = screenPadding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(term, { term = it.take(128) }, Modifier.weight(1f), singleLine = true,
                    placeholder = { Text("搜索订阅源或分组") }, shape = RoundedCornerShape(18.dp),
                    leadingIcon = { Glyph(Mark.SEARCH, Quiet, 19.dp) })
                Tool(Mark.ADD, "查找新来源", Panel, Navy, add)
            }
        }
        item { Options(listOf("全部") + Kind.entries.map { it.label }, (kind?.ordinal ?: -1) + 1) {
            kind = Kind.entries.getOrNull(it - 1)
        } }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Strong(choices.size.toString() + " 个来源", 17, modifier = Modifier.weight(1f))
                TextButton({ sort = (sort + 1) % 3 }) {
                    Glyph(Mark.SORT, Lime, 18.dp)
                    Text(listOf("按名称", "未读最多", "最近更新")[sort])
                }
                if (actions.session.canListSources) TextButton(transfer) { Text("OPML") }
            }
        }
        if (choices.isEmpty()) item {
            PanelBox {
                Strong(if (shelf.directory.feeds.isEmpty()) "从订阅开始" else "没有匹配的来源", 19)
                Small(if (shelf.directory.feeds.isEmpty()) "点右上角同步已有订阅，或到发现添加来源。" else "试试其他名称或分区。")
                TextButton(add) { Text("找订阅") }
            }
        }
        items(choices, key = { it.id }) { feed ->
            val articles = rows[feed.id].orEmpty()
            val rule = shelf.rules[feed.id] ?: SourceRule()
            val type = shelf.assigned[feed.id] ?: feed.defaultKind()
            Row(Modifier.fillMaxWidth().clip(Corners).background(Panel).combinedClickable(
                onClick = { show(feed.id) }, onLongClick = { edit = feed }, onLongClickLabel = "编辑来源")
                .padding(start = 15.dp, end = 8.dp, top = 14.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (shelf.style.showIcon) ReaderSourceIcon(feed.readerTitle, articles.firstOrNull(), actions.session,
                    shelf.style, 40.dp)
                Column(Modifier.weight(1f)) {
                    Strong(feed.readerTitle, 16, lines = 2)
                    Small(groups[feed.categoryId].orEmpty() + " · " + type.label +
                        if (rule.notify) " · " + rule.priority.label + "提醒" else "")
                    Small(if (articles.isEmpty()) "暂无离线文章" else articles.size.toString() + " 篇 · " +
                        articles.count { it.entry.starred } + " 星标", lines = 1)
                }
                val count = unread[feed.id] ?: 0
                if (count > 0) Tag(count.toString(), Tide, SoftSea)
                IconButton({ edit = feed }) { Glyph(Mark.MORE, Quiet, 20.dp, "管理" + feed.readerTitle) }
            }
        }
    }
    edit?.let { selected -> key(selected.id) {
        SourceOptions(selected, shelf, actions, { edit = null }) { edit = null; show(selected.id) }
    } }
}

@Composable
private fun SourceOptions(feed: Feed, shelf: ReaderShelf, actions: ReaderActions, close: () -> Unit, show: () -> Unit) {
    val context = LocalContext.current
    val session = actions.session
    val original = remember(session.account, feed.id) { ReaderSchedule.plan(context, session.account) }
    var editingInterval by remember { mutableStateOf(false) }
    var interval by remember { mutableStateOf(original.intervals[feed.id]) }
    var kind by remember { mutableStateOf(shelf.assigned[feed.id]) }
    var rule by remember { mutableStateOf(shelf.rules[feed.id] ?: SourceRule()) }
    var pushing by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun work(job: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { status = ""; job() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = rssMessage(e) }
            finally { busy = false }
        }
    }
    LibrarySheet(feed.readerTitle, close, "整个来源 · 已单独分区的文章保留原选择") {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Strong("分区", 16)
            ReaderSegments(listOf("自动") + Kind.entries.map { it.label }, (kind?.ordinal ?: -1) + 1) {
                kind = Kind.entries.getOrNull(it - 1)
            }
            Strong("采集与提醒", 16)
            ReaderIntervalRow("后台间隔", interval?.let(::readerInterval)
                ?: "跟随默认 · " + readerInterval(original.minutes)) { editingInterval = true }
            if (session.localOnly && interval == null)
                Small("跟随默认时沿用来源的采集等级。按订阅单独设置后，等级只控制提醒方式。", lines = 4)
            ReaderSegments(ReaderPriority.entries.map { it.label }, rule.priority.ordinal) {
                val priority = ReaderPriority.entries[it]
                rule = rule.copy(priority = priority, notify = priority != ReaderPriority.Off && rule.notify)
            }
            if (rule.priority != ReaderPriority.Off) PreferenceFlag("这台手机接收通知", rule.notify) {
                rule = rule.copy(notify = it)
            }
            if (rule.notify && rule.priority != ReaderPriority.Off) {
                ReaderAlertTimes(rule, original.notify && (interval ?: original.minutes) > 0) { rule = it }
            }
            if (session.hasCompanion) PreferenceFlag("同步分区与频率到阅读助手", pushing) { pushing = it }
            Small("紧急提醒可弹出横幅，普通提醒进入通知栏，轻量提醒静默显示。最终取决于系统通知渠道。", lines = 4)
            Small(when {
                pushing -> "将此源的分区和 " + rule.priority.minutes + " 分钟采集偏好发送至已配置的阅读助手。"
                session.gateway -> "原网关的定时抓取仍由订阅维护管理。阅读提醒需在阅读设置中开启同步。"
                else -> "通知取决于系统权限和当前阅读账号的同步设置，手机最快约 15 分钟更新一次。"
            }, lines = 4)
            HorizontalDivider(color = Line)
            PreferenceFlag("优先显示已缓存的全文", rule.fullContent) {
                rule = rule.copy(fullContent = it, browser = if (it) false else rule.browser)
            }
            PreferenceFlag("点击文章时在浏览器打开", rule.browser) {
                rule = rule.copy(browser = it, fullContent = if (it) false else rule.fullContent)
            }
            Small("浏览器会访问原站。阅读器可自动补全短文，离线时保留订阅内容和已保存的全文。", lines = 3)
            HorizontalDivider(color = Line)
            Shortcut(Mark.READ, "查看此来源的文章", "包括移到其他分区的内容", click = show)
            Shortcut(Mark.REFRESH, "只同步这个源", "仅加载这个来源的文章", Tide, SoftSea) {
                actions.fetch(RssQuery(feed = feed.id, limit = 12), 3)
                close()
            }
            if (shelf.rows.any { it.entry.feed == feed.id }) {
                Shortcut(Mark.CLOUD, "更新已有正文", "最近 100 篇，保留已读、星标、颜色和位置") {
                    work {
                        val count = session.refreshBodies(feed.id)
                        status = if (count == 0) "最近的正文暂无变化" else "已更新 " + count + " 篇正文"
                    }
                }
            }
            if (session.editable) Shortcut(Mark.EDIT, "管理订阅", "改名、分组或取消订阅") { manage = true }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotBlank()) Notice(status)
        Button({
            work {
                val selectedKind = kind
                val option = rule
                val selectedInterval = interval
                if (pushing) {
                    val changed = session.assistant { setRule(feed.id, selectedKind ?: feed.defaultKind(), option.priority) }
                    actions.message = if (changed.applied) "分区和频率已同步" else "服务器已收到更改，采集器尚未应用"
                }
                session.saveRule(feed.id, selectedKind, option)
                if (selectedInterval != original.intervals[feed.id]) {
                    val latest = ReaderSchedule.plan(context, session.account)
                    ReaderSchedule.save(context, session.account, latest.withInterval(feed.id, selectedInterval))
                }
                val previous = shelf.rules[feed.id]
                if (previous?.reminders != option.reminders || previous?.notify != option.notify ||
                    selectedInterval != original.intervals[feed.id]) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ReaderReminders.deliver(context.applicationContext, feed.id, account = session.account)
                    }
                }
                close()
            }
        }, Modifier.fillMaxWidth().padding(vertical = 10.dp), enabled = !busy) { Text("保存来源设置") }
    }
    if (editingInterval) ReaderIntervalEditor(feed.readerTitle, interval, original.minutes, { editingInterval = false }) {
        interval = it
        editingInterval = false
    }
    if (manage) EditSubscription(feed, shelf, session, { manage = false }, close)
}

@Composable
private fun EditSubscription(
    feed: Feed, shelf: ReaderShelf, session: ReaderSession, back: () -> Unit, close: () -> Unit,
) {
    var original by remember { mutableStateOf<ReaderSource?>(null) }
    var title by remember { mutableStateOf(feed.title) }
    var folder by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(feed) {
        try {
            val item = session.sources().single { it.id == feed.id }
            original = item
            title = item.title
            folder = item.folder
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { status = rssMessage(e) }
        finally { busy = false }
    }
    fun submit(remove: Boolean) {
        val before = original ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                session.edit(before, if (remove) null else before.copy(title = title.trim(), folder = folder.trim()))
                close()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = rssMessage(e) }
            finally { busy = false }
        }
    }
    LibrarySheet("管理订阅", back, if (session.localOnly) "只影响当前设备" else "同步到当前阅读服务") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotBlank()) Notice(status, true)
            OutlinedTextField(title, { title = it.take(256) }, Modifier.fillMaxWidth(), label = { Text("来源名称") },
                singleLine = true, enabled = !busy)
            OutlinedTextField(folder, { folder = it.take(256) }, Modifier.fillMaxWidth(), label = { Text("分组名称，留空取消分组") },
                singleLine = true, enabled = !busy)
            val groups = shelf.directory.categories.map { it.title }.filterNot { it == "未分类" }
            Options(groups, groups.indexOf(folder)) { folder = groups[it] }
            Button({ submit(false) }, Modifier.fillMaxWidth(), enabled = !busy && title.isNotBlank() && original != null) {
                Text("保存订阅")
            }
            TextButton({ confirm = true }, enabled = original != null && !busy) { Text("取消订阅", color = Copper) }
        }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("取消订阅「" + feed.title + "」？") },
        text = { Text(if (session.localOnly) "本机将停止读取这个来源。已下载文章和星标保留。"
            else "这会删除服务器上的订阅及其关联记录，可能无法恢复。本机已缓存的文章暂时保留。") },
        confirmButton = { TextButton({ confirm = false; submit(true) }) { Text("确认取消订阅") } },
        dismissButton = { TextButton({ confirm = false }) { Text("保留") } })
}
