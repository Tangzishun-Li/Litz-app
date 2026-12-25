package site.litzs.pulse.widget

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Dial(start: Int, dismiss: () -> Unit, choose: (Int) -> Unit) {
    val state = rememberTimePickerState(start / 60, start % 60, is24Hour = true)
    var dial by rememberSaveable { mutableStateOf(true) }
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(6.dp).widthIn(max = 392.dp)
            .imePadding(), shape = RoundedCornerShape(28.dp), color = Panel) {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Strong("选择时刻", 19, modifier = Modifier.weight(1f))
                    TextButton({ dial = !dial }) { Text(if (dial) "键盘输入" else "拖动表盘") }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp)) {
                    if (dial) TimePicker(state, modifier = Modifier.testTag("clock-dial").semantics {
                        stateDescription = clockText(state.hour * 60 + state.minute)
                    }, layoutType = TimePickerLayoutType.Vertical)
                    else TimeInput(state)
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(dismiss, Modifier.testTag("dial-cancel")) { Text("取消") }
                    Button({ choose(state.hour * 60 + state.minute) }) { Text("使用此时刻") }
                }
            }
        }
    }
}

@Composable
private fun TimeTile(label: String, minute: Int, change: (Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SoftSea)
        .clickable { open = true }.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Small(label, Tide)
            Strong(clockText(minute), 32, Navy)
        }
        Strong("点按调时", 14, Tide)
        Glyph(Mark.CLOCK, Tide, 24.dp)
    }
    if (open) Dial(minute, { open = false }) { change(it); open = false }
}

@Composable
private fun Days(days: Int, update: (Int) -> Unit) {
    val presets = listOf(Schedule.EVERY_DAY, Schedule.WEEKDAYS, Schedule.WEEKEND, Schedule.SUNDAY)
    ChoiceRow(listOf("每天", "工作日", "周末", "每周日"), presets.indexOf(days)) { update(presets[it]) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        DAY_NAMES.forEachIndexed { i, char ->
            val bit = 1 shl i
            val on = days and bit != 0
            Box(Modifier.weight(1f).height(44.dp).clip(CircleShape)
                .background(if (on) Navy else Paper).clickable {
                    if (days != bit) update(days xor bit)
                }.semantics { contentDescription = "星期" + char; selected = on },
                contentAlignment = Alignment.Center) {
                Strong(char.toString(), 15, if (on) Color.White else Print)
            }
        }
    }
    Small("按手机本地时间执行。可同时选择多个星期。", lines = 2)
}

@Composable
private fun CustomMinutes(entry: String, update: (String) -> Unit) {
    val value = entry.toIntOrNull() ?: -1
    fun scaleFor(n: Int) = if (n > 1440) 2 else if (n > 180) 1 else 0
    var scale by rememberSaveable { mutableIntStateOf(scaleFor(value)) }
    val limits = listOf(15..180, 180..1440, 1440..10080)
    val range = limits[scale]
    Section("推荐")
    for (items in listOf(15, 30, 60, 120, 360, 720, 1440, 0).chunked(4)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (n in items) {
                val active = value == n
                Box(Modifier.weight(1f).height(43.dp).clip(RoundedCornerShape(15.dp))
                    .background(if (active) Navy else Paper).clickable {
                        update(n.toString())
                        scale = scaleFor(n)
                    }.semantics { selected = active }, contentAlignment = Alignment.Center) {
                    Strong(if (n == 0) "手动" else interval(n).removePrefix("每 ").trim(), 13,
                        if (active) Color.White else Print)
                }
            }
        }
    }
    Section("自定间隔")
    ChoiceRow(listOf("分钟", "小时", "天"), scale) {
        scale = it
        update(value.coerceIn(limits[it]).toString())
    }
    Slider(value.coerceIn(range).toFloat(), {
        val step = listOf(1,5,15)[scale]
        update(((it / step).roundToInt() * step).coerceIn(range).toString())
    }, valueRange = range.first.toFloat()..range.last.toFloat(), steps = listOf(32,20,11)[scale])
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (v in listOf(range.first, (range.first + range.last) / 2, range.last))
            Small(interval(v).removePrefix("每 "))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ update((value - 1).coerceIn(15,10080).toString()) }, enabled = value > 15) { Text("−") }
        OutlinedTextField(if (value == 0) "" else entry, {
            val n = it.filter { ch -> ch in '0'..'9' }.take(5)
            update(n)
            n.toIntOrNull()?.let { v -> scale = scaleFor(v) }
        }, Modifier.weight(1f), singleLine = true, placeholder = { Text("填分钟数") },
            label = { Text("间隔") }, suffix = { Text("分钟") }, isError = value != 0 && value !in 15..10080,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = RoundedCornerShape(16.dp))
        FilledTonalButton({ update((value + 1).coerceIn(15,10080).toString()) }, enabled = value < 10080) { Text("+") }
    }
    if (value != 0 && value !in 15..10080) Small("请填写 15 至 10080 分钟，或点上方手动。", Copper)
}

@Composable
private fun PriorityPicker(live: Boolean, choice: Priority, seconds: Int,
    change: (Priority) -> Unit, adjust: (Int) -> Unit) {
    Section("刷新等级")
    ChoiceRow(if (live) listOf("常规","节省流量","高优先级") else listOf("常规","节省流量"),
        choice.ordinal) { change(Priority.entries[it]) }
    when (choice) {
        Priority.SAVER -> Small("后台只在非计费网络、电量充足时执行。", lines = 3)
        Priority.NORMAL -> Small("按所选频率检查，断网时等待联网。")
        Priority.LIVE -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Strong("前台每 " + seconds + " 秒", 19, Tide, modifier = Modifier.weight(1f))
                OutlinedButton({ adjust(seconds - 1) }, enabled = seconds > 5) { Text("−") }
                Spacer(Modifier.width(6.dp))
                OutlinedButton({ adjust(seconds + 1) }, enabled = seconds < 300) { Text("+") }
            }
            Slider(seconds.toFloat(), { adjust(it.roundToInt().coerceIn(5,300)) }, valueRange = 5f..300f)
            Small("只在查看对应页面时加快状态查询。离开页面立即停止，不会每几秒派发抓取任务。", lines = 4)
        }
    }
}

@Composable
private fun UnreadOption(on: Boolean, set: (Boolean) -> Unit) {
    val c = LocalContext.current
    var allowed by remember { mutableStateOf(SourceSchedule.canNotify(c)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = SourceSchedule.canNotify(c)
        set(allowed)
    }
    BookSwitch("未读增加时提醒", on, "首次保存当前数量作为基准。高优先级每分钟至多提醒一次，其他等级为 15 分钟。") {
        if (it && !SourceSchedule.canNotify(c) && Build.VERSION.SDK_INT >= 33)
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        else { allowed = SourceSchedule.canNotify(c); set(it) }
    }
    if (!allowed && (on || Build.VERSION.SDK_INT < 33)) TextButton({
        c.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName))
    }) { Text("打开系统通知设置") }
}

@Composable
private fun rssEditorSession(): String {
    val c = LocalContext.current
    val binding by SourceSchedule.bindingRevision.collectAsState()
    val generation by RssRequests.generation.collectAsState()
    val routes by ServiceProfile.revision.collectAsState()
    return remember(c, binding, generation, routes) { SourceSchedule.sessionKey(c) }
}

@Composable
internal fun PlanEditor(plan: RefreshPlan, feed: Feed? = null, features: FeedIndex? = null, close: () -> Unit) {
    val c = LocalContext.current
    val rss = plan == RefreshPlan.RSS
    val session = if (rss) {
        val current = rssEditorSession()
        val opened = rememberSaveable { current }
        if (opened != current || !Part.RSS.enabled(c) || features?.belongsTo(c) == false) {
            LaunchedEffect(Unit) { close() }
            return
        }
        opened
    } else null
    val source = remember(feed?.id) { feed?.let { SourceSchedule.find(c, it.id) } }
    val original = remember { source?.clock ?: plan.clock(c) }
    val service = remember { if (rss) features ?: PulseService.cachedFeeds(c) else null }
    val canGrab = rss && if (feed == null) service?.supports("refresh") != false
        else service?.supports("single") == true && !service.feedUnavailable && !feed.disabled
    var fixed by rememberSaveable { mutableStateOf(original.fixed) }
    var at by rememberSaveable { mutableIntStateOf(original.at.takeIf { it >= 0 } ?: 540) }
    var days by rememberSaveable { mutableIntStateOf(original.days) }
    var entry by rememberSaveable { mutableStateOf(original.minutes.toString()) }
    var priority by rememberSaveable { mutableIntStateOf(original.priority.ordinal) }
    var seconds by rememberSaveable { mutableIntStateOf(original.seconds) }
    // An explicitly chosen time should fire even without a widget. Preserve a previous
    // widget-only choice on edit, including when toggling modes or rotating the device.
    var backgroundChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val background = backgroundChoice ?: (feed != null || plan.detached(c) || (fixed && !original.fixed))
    var grab by rememberSaveable { mutableStateOf(canGrab && if (feed != null) source?.grab == true else plan.rssOption(c,"grab")) }
    var notify by rememberSaveable { mutableStateOf(source?.notify == true) }
    var reminder by rememberSaveable { mutableIntStateOf(TrafficAlerts.minute(c)) }
    val value = if (fixed) 1440 else entry.toIntOrNull() ?: -1
    val valid = value == 0 || value in 15..10080
    val allowLive = !fixed && (rss || plan == RefreshPlan.DEVICES)
    val level = Priority.entries[priority].takeIf { it != Priority.LIVE || allowLive } ?: Priority.NORMAL
    val rule = if (valid && value > 0) Schedule(value, if (fixed) at else -1, days, level, seconds) else Schedule(0)
    val title = if (feed != null) "单源计划" else if (rss) "RSS 刷新计划" else plan.title + "刷新计划"
    val summary = if (!valid) "请检查时间" else if (rule.live) rule.caption() + " · 后台" + interval(value) else rule.caption()
    LibrarySheet(title, close, feed?.title ?: summary) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ChoiceRow(listOf("按间隔", "定时"), if (fixed) 1 else 0) { fixed = it == 1 }
            if (fixed) {
                TimeTile("执行时刻", at) { at = it }
                Days(days) { days = it }
                val next = remember(rule) {
                    rule.next(Instant.now().epochSecond)?.let { Instant.ofEpochSecond(it)
                        .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM 月 dd 日 HH:mm")) }
                }
                Notice("下一次计划时间  ·  " + next)
            } else CustomMinutes(entry) { entry = it }
            if (valid && value > 0) {
                PriorityPicker(allowLive, level, seconds, { priority = it.ordinal }) { seconds = it }
                if (feed == null && plan != RefreshPlan.TRAFFIC) {
                    BookSwitch("没有桌面卡也刷新", background || grab,
                        if (rss) "读取分类、未读和服务健康" else "未添加小组件时也按此计划执行") {
                            backgroundChoice = it
                        if (!it) grab = false
                    }
                }
                if (fixed && !background && !grab && feed == null && plan != RefreshPlan.TRAFFIC)
                    Small("仅在已添加对应桌面卡或另有后台任务时执行。", Copper, lines = 3)
                if (canGrab) BookSwitch(if (feed == null) "同时请求抓取全部订阅" else "同时请求抓取此源", grab,
                    if (feed == null) "全量抓取包含设有单源计划的订阅。只想定时抓取个别源时请关闭。"
                    else "只向服务器派发此源的任务。默认只读状态。") { grab = it }
                if (feed != null) {
                    if (!canGrab) Small("此源当前只支持检查状态，抓取由服务器安排。", lines = 2)
                    UnreadOption(notify) { notify = it }
                }
                Small("Android 后台任务最短间隔为 15 分钟，省电策略、网络和系统调度可能让实际执行稍晚。", lines = 4)
            } else if (valid) Small(if (feed == null) "停止本模块自动刷新。保留手动操作、独立单源计划和到期提醒。"
                else "停用本源的独立轮询、抓取和提醒。", lines = 3)
            if (feed != null) {
                Notice("单源计划独立执行。FreshRSS 本身的任务和全量抓取不受影响。")
                if (source != null && session != null) TextButton({
                    SourceSchedule.edit(c, session) { SourceSchedule.save(c, feed, null, false, false) }
                    close()
                }) {
                    Text("移除单源计划，跟随全局")
                }
            }
            if (plan == RefreshPlan.TRAFFIC) {
                Section("提前提醒时刻")
                BookSwitch("指定当天时间", reminder >= 0, "提前天数在每条套餐里选择。到期当天仍按实际到期时间提醒。") {
                    reminder = if (it) 540 else -1
                }
                if (reminder >= 0) TimeTile("提前提醒", reminder) { reminder = it }
            }
            Spacer(Modifier.height(8.dp))
        }
        Button({
            if (session != null) SourceSchedule.edit(c, session) {
                if (feed != null) SourceSchedule.save(c, feed, rule, grab && canGrab, notify)
                else plan.save(c, rule, background, grab && canGrab)
            } else {
                plan.save(c, rule, background, grab && canGrab)
                if (plan == RefreshPlan.TRAFFIC) TrafficAlerts.setMinute(c, reminder)
            }
            close()
        }, Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 46.dp), enabled = valid) {
            Text(if (valid) "保存 · " + rule.caption() else "保存")
        }
    }
}

@Composable
internal fun SourcePlanList() {
    val session = rssEditorSession()
    // Retire the selection, pending removal and saved input together on an identity change.
    key(session) { SourcePlanList(session) }
}

@Composable
internal fun QuotaAlertEntry() {
    val c = LocalContext.current
    var saved by remember { mutableStateOf(QuotaAlerts.prefs(c)) }
    var open by rememberSaveable { mutableStateOf(false) }
    val summary =
        if (saved.enabled) "剩余不高于 " + saved.threshold + "% 时提醒 · 跟随 AI 订阅后台刷新"
        else "关闭"
    Shortcut(Mark.QUOTA, "AI 额度低余量提醒", summary, Tide, SoftSea) { open = true }
    if (!open) return
    var enabled by remember(saved) { mutableStateOf(saved.enabled) }
    var threshold by remember(saved) { mutableStateOf(saved.threshold.toString()) }
    var notice by remember { mutableStateOf("") }
    var alertRecords by remember { mutableStateOf<List<AlertRecord>>(emptyList()) }
    val partRevision by Part.revision.collectAsState()
    LaunchedEffect(open, saved, partRevision) {
        if (open) alertRecords = QuotaAlerts.records(c)
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                enabled = true
                notice = ""
            } else {
                enabled = false
                notice = "未授予通知权限，额度提醒保持关闭。"
            }
        }
    fun changeEnabled(on: Boolean) {
        if (!on) {
            enabled = false
            return
        }
        if (
            Build.VERSION.SDK_INT >= 33 &&
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            enabled = true
        }
    }
    fun save() {
        val value = threshold.toIntOrNull()
        if (value == null || value !in 1..100) {
            notice = "低余量阈值需在 1% 到 100% 之间。"
            return
        }
        if (
            enabled &&
                Build.VERSION.SDK_INT >= 33 &&
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            changeEnabled(true)
            notice = "请先允许通知权限再保存。"
            return
        }
        runCatching {
            QuotaAlerts.save(c, QuotaAlertPrefs(enabled, value))
            RefreshPlan.QUOTA.schedule(c, true)
            if (enabled && !RefreshPlan.QUOTA.clock(c).manual) QuotaRefreshWorker.enqueue(c)
        }.onSuccess {
            saved = QuotaAlerts.prefs(c)
            open = false
        }.onFailure {
            notice = it.message ?: "保存失败，请重试。"
        }
    }
    LibrarySheet(
        "AI 额度低余量提醒",
        { open = false },
        "复用 AI 订阅后台刷新；低于阈值且读数新鲜时提醒一次，恢复后更新",
    ) {
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp)
        ) {
            BookSwitch(
                "低余量提醒",
                enabled,
                "仅在已绑定账号且有新鲜百分比额度时判断；过期、同步失败、未知或未授权不会按零提醒。",
                showFullText = true,
            ) { changeEnabled(it) }
            OutlinedTextField(
                threshold,
                { threshold = it.filter(Char::isDigit).take(3) },
                Modifier.fillMaxWidth().testTag("quota-alert-threshold"),
                label = { Text("剩余阈值 (%)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = RoundedCornerShape(16.dp),
                enabled = enabled,
            )
            Small("可设 1–100%，剩余百分比小于等于阈值时提醒。未开启提醒时不会通知。", lines = 3)
            Small("沿用「AI 订阅」的刷新计划；设为仅手动时不会自动检查或提醒。", lines = 3)
            AlertRecordsPanel(
                records = alertRecords,
                title = "额度提醒记录",
                testTag = "quota-alert-records",
            )
            if (notice.isNotBlank()) {
                Spacer(Modifier.height(7.dp))
                Notice(notice, true)
            }
            Spacer(Modifier.height(8.dp))
            Button(
                ::save,
                Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 48.dp)
                    .testTag("quota-alert-save"),
            ) {
                Text("保存")
            }
        }
    }
}

@Composable
private fun SourcePlanList(session: String) {
    val c = LocalContext.current
    val revision by RefreshPlan.changed.collectAsState()
    val rules = remember(revision) { SourceSchedule.all(c).associateBy { it.id } }
    var opened by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableLongStateOf(-1) }
    var remove by remember { mutableStateOf<Feed?>(null) }
    Shortcut(Mark.RSS, "单源刷新与提醒", "单独安排重要的订阅源和视频", Tide, SoftSea,
        if (rules.isEmpty()) "添加" else rules.size.toString() + " 个") { opened = true }
    if (!opened) return
    val index = remember(revision) { PulseService.cachedFeeds(c) }
    val rows = remember(index, rules) {
        val known = index?.feeds.orEmpty()
        val keys = known.map { it.id }.toHashSet()
        known.sortedByDescending { it.id in rules } + rules.keys.filter { it !in keys }
            .map { Feed(it, "已移除的订阅 · " + it, "", 0, true) }
    }
    val current = rows.find { it.id == selected }
    if (current != null) {
        PlanEditor(RefreshPlan.RSS, current, index) { selected = -1 }
        return
    }
    LibrarySheet("单源刷新与提醒", { opened = false }, "点按订阅设置，滑动列表可查看更多") {
        var filter by rememberSaveable { mutableStateOf("") }
        OutlinedTextField(filter, { filter = it.take(100) }, Modifier.fillMaxWidth(),
            label = { Text("查找订阅源") }, singleLine = true, shape = RoundedCornerShape(18.dp))
        val visible = remember(rows, filter) { rows.filter { it.title.contains(filter.trim(), true) } }
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (rows.isEmpty()) item { Notice("先到订阅维护读取一次源列表，再来设置独立计划。") }
            else if (visible.isEmpty()) item { Notice("没有匹配的订阅源") }
            items(visible.size, key = { visible[it].id }) { i ->
                val feed = visible[i]
                val plan = rules[feed.id]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Shortcut(if (feed.kind == "rss") Mark.RSS else Mark.PLAY, feed.title,
                            if (plan == null) "跟随全局" else plan.clock.caption() +
                                (if (plan.grab) " · 抓取" else "") + (if (plan.notify) " · 提醒" else "")) { selected = feed.id }
                    }
                    if (plan != null) IconButton({ remove = feed }) {
                        Glyph(Mark.CLOSE, Quiet, 20.dp, "移除计划 " + feed.title)
                    }
                }
            }
        }
    }
    remove?.let { feed ->
        AlertDialog({ remove = null }, title = { Text("移除单源计划") },
            text = { Text("「" + feed.title + "」将跟随全局计划，订阅仍会保留。") },
            confirmButton = { TextButton({
                SourceSchedule.edit(c, session) { SourceSchedule.save(c, feed, null, false, false) }
                remove = null
            }) { Text("移除") } },
            dismissButton = { TextButton({ remove = null }) { Text("取消") } })
    }
}
