package site.litzs.pulse.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import site.litzs.pulse.rss.*
import site.litzs.pulse.widget.SourceSchedule

@Composable
internal fun ReaderSyncSettings(actions: ReaderActions, close: () -> Unit) {
    val c = LocalContext.current
    val session = actions.session
    val who = session.account
    var draft by remember(who) { mutableStateOf(ReaderSchedule.plan(c, who)) }
    val report = remember(who) { ReaderSchedule.report(c, who) }
    val shelf by session.shelf.collectAsState()
    var changeDefault by remember(who) { mutableStateOf(false) }
    var bySource by remember(who) { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        draft = draft.copy(notify = granted)
        if (!granted) message = "未授予系统通知权限，仍可同步阅读内容。"
    }
    LibrarySheet("同步与提醒", close, "只应用到当前阅读账号") {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Strong("后台间隔", 17)
            ReaderIntervalRow("默认间隔", readerInterval(draft.minutes), Modifier.testTag("rss-default-period")) {
                changeDefault = true
            }
            ReaderIntervalRow("按订阅设置", if (draft.intervals.isEmpty()) "全部跟随默认"
                else draft.intervals.size.toString() + " 项单独设置", Modifier.testTag("rss-source-periods")) {
                bySource = true
            }
            Small("可输入分钟、小时或天数。后台最短 15 分钟，休眠或省电时可能延后。保存后按本次设置重新计时。", lines = 5)
            if (report.isNotBlank()) {
                val time = report.substringBefore('|').toLongOrNull()
                Small("上次后台同步  " + (time?.let { minuteTime(it) } ?: "") + "  " + report.substringAfter('|'), lines = 4)
            }
            PreferenceFlag("打开最新文章时同步一次", draft.onStart) { draft = draft.copy(onStart = it) }
            if (draft.automatic || draft.onStart) {
                if (!session.localOnly) {
                    Strong("每次最多下载 " + draft.pages * 12 + " 篇", 15)
                    Slider(draft.pages.toFloat(), { draft = draft.copy(pages = kotlin.math.round(it).toInt()) },
                        valueRange = 1f..10f, steps = 8)
                }
                PreferenceFlag("仅使用不计流量的网络", draft.wifi) { draft = draft.copy(wifi = it) }
                PreferenceFlag("仅充电时同步", draft.charging) { draft = draft.copy(charging = it) }
            }
            if (draft.automatic) {
                PreferenceFlag("新文章提醒", draft.notify) {
                    if (it && !SourceSchedule.canNotify(c) && Build.VERSION.SDK_INT >= 33)
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else draft = draft.copy(notify = it)
                }
                if (draft.notify && !SourceSchedule.canNotify(c)) Notice("请在系统设置中允许 Litz 的订阅通知。", true)
                Small("仅提醒在「订阅」中单独开启通知的来源。首次同步建立基准，不通知已有未读。通知只显示数量。", lines = 4)
                TextButton({
                    try {
                        c.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, c.packageName))
                    } catch (_: android.content.ActivityNotFoundException) {
                        message = "请在系统的应用设置中打开 Litz 通知。"
                    }
                }) { Text("系统通知渠道设置") }
            }
            Notice(when {
                session.localOnly -> "手机直连 HTTPS 来源，后台每次轮换最多 18 个到期订阅。单独设置的间隔优先于原采集等级。"
                session.fever -> "Fever 只提供合并文章流，手机只保存和提醒本次到期的订阅。"
                else -> "只读服务已收录的文章。分开同步时每次轮换最多 18 个来源，不触发服务端抓取、标记写回或 AI 简报。"
            })
            HorizontalDivider(color = Line)
            Strong("已读缓存保留时间", 17)
            val days = listOf(0, 1, 2, 3, 7, 14, 30)
            ReaderSegments(days.map { if (it == 0) "不限天数" else it.toString() + " 天" }, days.indexOf(draft.archive)) {
                draft = draft.copy(archive = days[it])
            }
            Small("同步时清理超过期限未更新的已读文章。普通缓存上限 1,200 篇。星标、位置、下载的全文、单篇标记和待同步内容会保留。", lines = 6)
        }
        if (message.isNotBlank()) Notice(message, true)
        Button({
            if (ReaderSchedule.owner(c) != who) message = "阅读账号已变化，请重新打开。"
            else {
                val chosen = draft
                actions.work {
                    retention(chosen.archive)
                    ReaderSchedule.save(c, who, chosen)
                    close()
                }
            }
        }, Modifier.fillMaxWidth().padding(vertical = 12.dp)) { Text("保存同步设置") }
    }
    if (changeDefault) ReaderIntervalEditor("默认间隔", draft.minutes, close = { changeDefault = false }) {
        draft = draft.copy(minutes = checkNotNull(it))
        changeDefault = false
    }
    if (bySource) ReaderIntervals(shelf.directory, draft, { draft = it }) { bySource = false }
}

@Composable
internal fun ReaderCardSettings(actions: ReaderActions, shelf: ReaderShelf, close: () -> Unit) {
    val c = LocalContext.current
    val who = actions.session.account
    var face by remember(who) { mutableStateOf(ReaderCards.face(c, who)) }
    val items = remember(face, shelf.rows) { face.visible(shelf) }
    var message by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    fun save(pin: Boolean) {
        if (ReaderSchedule.owner(c) != who) {
            message = "阅读账号已变化，请重新打开。"
            return
        }
        ReaderCards.save(c, actions.session, face)
        if (pin && !ReaderCards.pin(c)) message = "已保存。请长按桌面，在小组件中添加最新文章。"
        else close()
    }
    LibrarySheet("文章桌面卡", close, "只影响最新文章，原订阅维护卡保持不变") {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PanelBox(color = Navy) {
                Strong(if (face.enabled) face.mode.label + "   " + items.size else "最新文章", 19, Foam)
                Spacer(Modifier.height(8.dp))
                when {
                    !face.enabled -> Small("开启后选择哪些文章出现在桌面", Cloud)
                    items.isEmpty() -> Small("暂时没有匹配的文章", Cloud)
                    !face.titles -> Small("打开最新文章", Cloud)
                    else -> for (story in items.take(3)) {
                        Small(story.entry.title, Panel, lines = 1)
                        Spacer(Modifier.height(5.dp))
                    }
                }
            }
            PreferenceFlag("允许桌面显示当前账号的统计", face.enabled) { face = face.copy(enabled = it) }
            if (face.enabled) {
                ReaderSegments(ViewMode.entries.map { it.label }, face.mode.ordinal) { face = face.copy(mode = ViewMode.entries[it]) }
                if (face.source == null) ReaderSegments(listOf("全分区") + Kind.entries.map { it.label },
                    (face.kind?.ordinal ?: -1) + 1) { face = face.copy(kind = Kind.entries.getOrNull(it - 1)) }
                val label = when {
                    face.source != null -> shelf.directory.feeds.find { it.id == face.source }?.title ?: "原订阅"
                    face.folder != null -> shelf.directory.categories.find { it.id == face.folder }?.title ?: "原分类"
                    else -> "所有订阅"
                }
                Shortcut(Mark.FOLDER, "选择来源", label) { choosing = true }
                PreferenceFlag("允许桌面显示文章标题", face.titles) { face = face.copy(titles = it) }
                if (face.titles) Notice("最多五个标题会出现在系统桌面及小组件预览中，请留意隐私。")
            }
            Small("所有文章卡共用此设置。同步或标记文章后会更新。账号切换时隐藏旧内容，停用 RSS 阅读时显示停用状态。", lines = 5)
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
