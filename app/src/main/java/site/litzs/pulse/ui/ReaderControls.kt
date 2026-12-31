package site.litzs.pulse.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.AlertKind
import site.litzs.pulse.data.AlertOutcome
import site.litzs.pulse.data.AlertRecordStore
import site.litzs.pulse.data.Feed
import site.litzs.pulse.data.Part
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderSyncSettings(actions: ReaderActions, close: () -> Unit, saved: () -> Unit = close) {
    val c = LocalContext.current
    val session = actions.session
    val who = session.account
    val accountRevision by ReaderSchedule.accountsChanged.collectAsState()
    val partRevision by Part.revision.collectAsState()
    val currentOwner = remember(c, accountRevision, partRevision) { ReaderSchedule.owner(c) }
    val opened = remember(who) { accountRevision }
    if (accountRevision != opened || !Part.READ_YOU.enabled(c)) {
        LaunchedEffect(who) { close() }
        return
    }
    var draft by remember(who) { mutableStateOf(ReaderSchedule.plan(c, who)) }
    val global = remember(c, who) {
        if (session.localOnly) null else site.litzs.pulse.widget.RefreshPlan.globalMinutes(c)
    }
    val inherited by produceState<Boolean?>(null, who, global) {
        if (global != null) value = withContext(Dispatchers.IO) { ReaderSchedule.globalMode(c, who) }
    }
    var follow by remember(who) { mutableStateOf<Boolean?>(null) }
    var personalMinutes by remember(who) { mutableIntStateOf(draft.minutes) }
    fun chooseDefault(minutes: Int) {
        follow = false
        personalMinutes = minutes
        draft = draft.copy(minutes = minutes)
    }
    val report = remember(who) { ReaderSchedule.report(c, who) }
    val shelf by session.shelf.collectAsState()
    var changeDefault by remember(who) { mutableStateOf(false) }
    var bySource by remember(who) { mutableStateOf(false) }
    var channels by remember(who) { mutableStateOf(false) }
    var changes by remember(who) { mutableStateOf(emptyMap<Long, SourceRule>()) }
    val rules = remember(shelf.rules, changes) { shelf.rules + changes }
    val selected = remember(shelf.directory, rules) {
        shelf.directory.feeds.filter { !it.disabled }.mapNotNull { feed ->
            rules[feed.id]?.takeIf { it.notify && it.priority != ReaderPriority.Off }?.let { feed.id to it.priority }
        }
    }
    var message by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val revision = rememberAlertRevision()
    var permissionRevision by remember { mutableIntStateOf(0) }
    val block = remember(revision, permissionRevision) { ReaderDelivery.block(c) }
    val blocked = remember(revision, permissionRevision, selected) {
        selected.map { it.second }.distinct().filter { ReaderDelivery.channelBlocked(c, it) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionRevision++
    }
    fun notifications(enable: Boolean) {
        draft = draft.copy(notify = enable)
        if (enable && block?.outcome == AlertOutcome.SKIPPED_PERMISSION && Build.VERSION.SDK_INT >= 33)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LibrarySheet("同步与提醒", close, initiallyFull = true) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Strong("自动刷新", 17)
            if (global != null && inherited != null) {
                val tracking = (follow ?: inherited) == true
                val label = if (tracking && draft.minutes != global) "随下次全局调整" else "跟随全局刷新"
                PreferenceFlag(label, tracking) { enabled ->
                    follow = enabled
                    draft = draft.copy(minutes = if (enabled) global else personalMinutes)
                }
            }
            ReaderIntervalRow("默认间隔", readerInterval(draft.minutes), Modifier.testTag("rss-default-period")) {
                changeDefault = true
            }
            ReaderIntervalRow("按订阅设置", if (draft.intervals.isEmpty()) "全部跟随默认"
                else draft.intervals.size.toString() + " 项单独设置", Modifier.testTag("rss-source-periods")) {
                bySource = true
            }
            if (!draft.automatic) TextButton({ chooseDefault(ReaderPlan.REMOTE_DEFAULT) }) {
                Text("启用每 30 分钟刷新")
            }
            if (report.isNotBlank()) {
                val time = report.substringBefore('|').toLongOrNull()
                Small("上次后台同步  " + (time?.let { minuteTime(it) } ?: "") + "  " + report.substringAfter('|'), lines = 4)
            }
            if (draft.automatic || draft.onStart) {
                PreferenceFlag("仅使用不计流量的网络", draft.wifi) { draft = draft.copy(wifi = it) }
                PreferenceFlag("仅充电时同步", draft.charging) { draft = draft.copy(charging = it) }
            }
            HorizontalDivider(color = Line)
            ReaderIntervalRow("频道提醒", if (selected.isEmpty()) "选择频道"
                else "已选 " + selected.size + " 个", Modifier.testTag("rss-source-alerts")) { channels = true }
            PreferenceFlag("新文章提醒", draft.notify, ::notifications)
            if (draft.notify) {
                val manual = selected.count { (id, _) -> (draft.intervals[id] ?: draft.minutes) == 0 }
                when {
                    selected.isEmpty() -> Small("尚未选择提醒频道")
                    manual > 0 -> Notice("有 " + manual + " 个频道仅手动刷新，暂不提醒。", true)
                }
                if (block != null) Notice(block.detail, true)
                for (priority in blocked) {
                    TextButton({
                        c.openAlertSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, ReaderDelivery.channel(c, priority)))
                    }) { Text("「阅读 · " + priority.label + "」已关闭 · 系统设置") }
                }
                TextButton({
                    c.openAlertSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName))
                }) { Text("系统通知渠道设置") }
                ScreenOffHelp()
            }
            PreferenceFlag("打开最新文章时同步一次", draft.onStart) { draft = draft.copy(onStart = it) }
            if ((draft.automatic || draft.onStart) && !session.localOnly) {
                Strong("每次最多下载 " + draft.pages * 12 + " 篇", 15)
                Slider(draft.pages.toFloat(), { draft = draft.copy(pages = kotlin.math.round(it).toInt()) },
                    valueRange = 1f..10f, steps = 8)
            }
            AlertRecordsPanel(
                records = remember(who, currentOwner, partRevision) {
                    AlertRecordStore.read(
                        c, AlertKind.RSS, who,
                        Part.READ_YOU.enabled(c) && currentOwner == who,
                    ).map { it.copy(source = BriefSource.displayTitle(it.source)) }
                },
                title = "RSS 提醒记录",
                testTag = "rss-alert-records",
                showExplanations = false,
            )
            if (session.localOnly) Small("手机将直连所选订阅源。")
            HorizontalDivider(color = Line)
            Strong("已读缓存保留时间", 17)
            val days = listOf(0, 1, 2, 3, 7, 14, 30)
            ReaderSegments(days.map { if (it == 0) "不限天数" else it.toString() + " 天" }, days.indexOf(draft.archive)) {
                draft = draft.copy(archive = days[it])
            }
        }
        if (message.isNotBlank()) Notice(message, true)
        Button({
            if (ReaderSchedule.owner(c) != who || ReaderSchedule.accountsChanged.value != opened)
                message = "阅读账号已变化，请重新打开。"
            else if (follow == true && site.litzs.pulse.widget.RefreshPlan.globalMinutes(c) != global)
                message = "全局计划已变化，请重新打开。"
            else {
                val choice = follow
                val settings = draft
                val edits = changes
                saving = true
                actions.work {
                    try {
                        saveReminderSettings(settings.archive, edits)
                        val chosen = withContext(Dispatchers.IO) {
                            val plan = if (choice == null)
                                settings.copy(minutes = ReaderSchedule.plan(c, who).minutes) else settings
                            ReaderSchedule.save(c, who, plan, choice, expectedAccountRevision = opened)
                            plan
                        }
                        if (edits.isNotEmpty() && chosen.notify && chosen.automatic) withContext(Dispatchers.IO) {
                            ReaderReminders.deliver(c.applicationContext, changedFeeds = edits.keys, account = who)
                        }
                        saved()
                    } finally {
                        saving = false
                    }
                }
            }
        }, Modifier.fillMaxWidth().padding(vertical = 12.dp), enabled = !saving) { Text("保存同步设置") }
    }
    if (changeDefault) ReaderIntervalEditor("默认间隔", draft.minutes, close = { changeDefault = false }) {
        chooseDefault(checkNotNull(it))
        changeDefault = false
    }
    if (bySource || channels) ReaderIntervals(
        shelf.directory, draft, { draft = it }, if (channels) rules else null,
        updateRule = { id, rule -> changes = changes + (id to rule) },
        enableAlerts = { notifications(true) },
    ) {
        bySource = false
        channels = false
    }
}

@Composable
internal fun ReaderCardPreview(sample: ReaderSample) {
    ReaderCardPreview(sample.title, sample.message, sample.lines.firstOrNull())
}

@Composable
private fun ReaderCardPreview(label: String, message: String?, line: ReaderCardLine?) {
    val ink = Color(0xfff6fafc)
    val paper = Color(0xffd3e4ea)
    val mint = Color(0xff97e4d6)
    // The settings, widget library and pin dialog all preview the same standard card.
    val card = readerCardPlan(320, 140, LocalDensity.current.fontScale)
    val plan = if (line == null) card else card.forLine(line)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Strong(line?.title ?: label, plan.titleSizeSp.toInt(), ink, lines = plan.titleMaxLines)
            val body = line?.excerpt ?: message.orEmpty()
            val bodyLines = if (line == null) 2 else plan.excerptLines(line.title)
            if (body.isNotBlank() && bodyLines > 0) Text(body, color = paper,
                fontSize = plan.bodySizeSp.sp, lineHeight = (plan.bodySizeSp * 1.4f).sp,
                maxLines = bodyLines, overflow = TextOverflow.Ellipsis)
            val meta = line?.let(::readerRowMeta).orEmpty()
            if (plan.showMeta && meta.isNotBlank()) Text(meta, color = mint,
                fontSize = plan.metaSizeSp.sp, lineHeight = (plan.metaSizeSp * 1.4f).sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (line != null && plan.showCount) {
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label.substringBeforeLast(' '), color = paper, fontSize = 13.sp)
                Strong(label.substringAfterLast(' '), 15, mint)
            }
        }
    }
}

@Composable
internal fun ReaderCardSettings(actions: ReaderActions, shelf: ReaderShelf, close: () -> Unit) {
    val c = LocalContext.current
    val who = actions.session.account
    val draft = remember(who) { mutableStateOf(ReaderCards.face(c, who)) }
    val accountRevision by ReaderSchedule.accountsChanged.collectAsState()
    val partRevision by Part.revision.collectAsState()
    val opened = remember(who) { accountRevision }
    val valid = remember(c, who, accountRevision, partRevision) {
        val owner = ReaderSchedule.owner(c)
        Part.READ_YOU.enabled(c) && opened == accountRevision && (owner == null || owner == who)
    }
    if (!valid) {
        LaunchedEffect(who) { close() }
        return
    }
    var showSync by remember(who) { mutableStateOf(false) }
    if (showSync) {
        ReaderSyncSettings(actions, close = { showSync = false })
    } else {
        ReaderCardSettingsBody(actions, shelf, draft, close) { showSync = true }
    }
}

@Composable
private fun ReaderCardSettingsBody(
    actions: ReaderActions, shelf: ReaderShelf, draft: MutableState<ReaderFace>, close: () -> Unit, onSync: () -> Unit,
) {
    val c = LocalContext.current
    val who = actions.session.account
    var face by draft
    val items = remember(face, shelf.rows) { face.visible(shelf) }
    val candidate = if (face.enabled && face.titles) items.firstOrNull() else null
    val first = remember(candidate, face.excerpts) { candidate?.readerCardLine(face.excerpts) }
    var preview by remember(who, candidate, first, face.excerpts) { mutableStateOf(first) }
    LaunchedEffect(who, candidate, first, face.excerpts) {
        if (candidate == null || first == null || !face.excerpts || first.excerpt.isNotBlank()) return@LaunchedEffect
        val cached = cachedReaderCardExcerpts(c, who, listOf(candidate))
        if (face.enabled && face.titles && face.excerpts && ReaderSchedule.owner(c) == who) {
            preview = first.copy(excerpt = cached[first.id].orEmpty())
        }
    }
    var message by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    val plan = ReaderSchedule.plan(c, who)
    val schedule = readerCardScheduleSummary(face, shelf, plan)
    fun save(pin: Boolean) {
        if (ReaderSchedule.owner(c) != who) {
            message = "阅读账号已变化，请重新打开。"
            return
        }
        ReaderCards.save(c, actions.session, face)
        if (pin && !ReaderCards.pin(c)) message = "已保存。请长按桌面，在小组件中添加最新文章。"
        else close()
    }
    LibrarySheet("文章桌面卡", close) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PreferenceFlag("允许桌面显示当前账号的文章", face.enabled) { face = face.copy(enabled = it) }
            if (face.enabled) {
                val shown = when {
                    !face.titles -> 0
                    face.excerpts -> 2
                    else -> 1
                }
                ReaderSegments(listOf("仅统计", "标题", "标题和摘要"), shown) {
                    face = face.copy(titles = it > 0, excerpts = it == 2)
                }
                PanelBox(color = Color(0xff102d3e), pad = 15) {
                    ReaderCardPreview(
                        face.mode.label + " " + items.size,
                        if (items.isEmpty()) "暂时没有匹配的文章" else "打开最新文章",
                        preview,
                    )
                }
                ReaderSegments(ViewMode.entries.map { it.label }, face.mode.ordinal) { face = face.copy(mode = ViewMode.entries[it]) }
                if (face.source == null) ReaderSegments(listOf("全分区") + Kind.entries.map { it.label },
                    (face.kind?.ordinal ?: -1) + 1) { face = face.copy(kind = Kind.entries.getOrNull(it - 1)) }
                val label = when {
                    face.source != null -> shelf.directory.feeds.find { it.id == face.source }?.readerTitle ?: "原订阅"
                    face.folder != null -> shelf.directory.categories.find { it.id == face.folder }?.title ?: "原分类"
                    else -> "所有订阅"
                }
                Shortcut(Mark.FOLDER, "选择来源", label) { choosing = true }
                if (face.titles) {
                    ReaderSegments(listOf("最多 5 条", "最多 15 条"), if (face.limit == 15) 1 else 0) {
                        face = face.copy(limit = if (it == 1) 15 else 5)
                    }
                }
                TextButton(onSync) { Text("同步与提醒 · " + schedule.substringBefore('；')) }
            }
            if (message.isNotBlank()) Notice(message)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton({ save(false) }, Modifier.weight(1f)) { Text("保存设置") }
            Button({ save(true) }, Modifier.weight(1f), enabled = face.enabled) { Text("保存并添加") }
        }
    }
    if (choosing) ReaderSources(shelf, InboxFilter(source = face.source, folder = face.folder), { choosing = false }) {
        face = face.copy(source = it.source, folder = it.folder, kind = null)
        choosing = false
    }
}

internal fun readerCardScheduleSummary(
    face: ReaderFace, shelf: ReaderShelf, plan: ReaderPlan,
): String {
    val feeds = shelf.directory.feeds.filter { !it.disabled }
    val selected = when {
        face.source != null -> feeds.filter { it.id == face.source }
        face.folder != null -> feeds.filter { it.categoryId == face.folder }
        face.kind != null -> feeds.filter { it.defaultKind() == face.kind }
        else -> feeds
    }
    fun one(feed: Feed): String {
        val custom = plan.intervals[feed.id]
        val minutes = custom ?: plan.minutes
        val text = if (custom == null && minutes == 0 && !plan.automatic && plan.onStart) "打开时同步"
        else readerInterval(minutes)
        return feed.readerTitle.take(16) + " " + text + if (custom != null && custom != plan.minutes) "（单独）" else ""
    }
    val defaultText = if (plan.minutes == 0 && !plan.automatic && plan.onStart) "打开时同步"
    else readerInterval(plan.minutes)
    val schedule = when {
        selected.isEmpty() -> defaultText + "（未选中来源）"
        selected.size == 1 -> one(selected[0])
        else -> "默认 " + defaultText + "；" +
            selected.take(5).joinToString("；") { one(it) } +
            (if (selected.size > 5) "；另有 " + (selected.size - 5) + " 源" else "")
    }
    if (!plan.automatic) {
        return schedule + if (plan.onStart) {
            "；打开最新文章时同步，不安排后台任务"
        } else {
            "；仅手动，不安排后台任务"
        }
    }
    val restrictions = buildList {
        if (plan.wifi) add("仅 Wi-Fi")
        if (plan.charging) add("仅充电")
        if (plan.onStart) add("打开时同步")
    }
    return schedule + "；后台最短 15 分钟，系统可能延后" +
        if (restrictions.isEmpty()) "" else "；" + restrictions.joinToString("/")
}
