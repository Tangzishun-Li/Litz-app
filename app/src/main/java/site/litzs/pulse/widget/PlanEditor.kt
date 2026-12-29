package site.litzs.pulse.widget

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.rss.ReaderSchedule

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
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SoftSea)
        .clickable { open = true }.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong(label, 15, Tide, modifier = Modifier.weight(1f), lines = 2)
            Strong("点按调时", 14, Tide)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong(clockText(minute), 30, Navy, modifier = Modifier.weight(1f), lines = 2)
            Glyph(Mark.CLOCK, Tide, 24.dp)
        }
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
}

@Composable
private fun CustomMinutes(entry: String, update: (String) -> Unit) {
    val value = entry.toIntOrNull() ?: -1
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth / LocalDensity.current.fontScale >= 287.dp) 4 else 2
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val presets = listOf(15, 30, 60, 120, 360, 720, 1440, 0)
            for (items in presets.chunked(columns)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (n in items) {
                        val active = value == n
                        Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 45.dp).clip(RoundedCornerShape(15.dp))
                            .background(if (active) Navy else Paper).clickable { update(n.toString()) }
                            .semantics { selected = active }.padding(horizontal = 3.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center) {
                            Strong(if (n == 0) "手动" else interval(n).removePrefix("每 ").trim(), 14,
                                if (active) Color.White else Print, lines = 2)
                        }
                    }
                }
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ update((value - 1).coerceIn(15, 10080).toString()) },
            enabled = value > 15, contentPadding = PaddingValues(10.dp),
            modifier = Modifier.size(48.dp).semantics { contentDescription = "减少一分钟" }) { Text("−") }
        OutlinedTextField(if (value == 0) "" else entry, {
            update(it.filter { ch -> ch in '0'..'9' }.take(5))
        }, Modifier.weight(1f), singleLine = true, placeholder = { Text("15–10080") },
            label = { Text("自定间隔") }, suffix = { Text("分钟") }, isError = value != 0 && value !in 15..10080,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = RoundedCornerShape(16.dp))
        FilledTonalButton({ update((value + 1).coerceIn(15, 10080).toString()) },
            enabled = value < 10080, contentPadding = PaddingValues(10.dp),
            modifier = Modifier.size(48.dp).semantics { contentDescription = "增加一分钟" }) { Text("+") }
    }
    if (value != 0 && value !in 15..10080) Notice("请输入 15 至 10080 分钟", true)
}

@Composable
internal fun GlobalPlanEditor(close: () -> Unit) {
    val c = LocalContext.current
    val active = LocalParts.current
    val revision by ReaderSchedule.accountsChanged.collectAsState()
    val opened = rememberSaveable { revision }
    val owner = rememberSaveable {
        if (Part.READ_YOU in active) ReaderSchedule.owner(c).orEmpty() else ""
    }.takeIf { it.isNotEmpty() }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val initial = remember { RefreshPlan.globalMinutes(c) }
    var entry by rememberSaveable { mutableStateOf((initial ?: 30).toString()) }
    var background by rememberSaveable { mutableStateOf(initial == null || RefreshPlan.globalBackground(c)) }
    val value = entry.toIntOrNull() ?: -1
    val valid = value == 0 || value in 15..10080
    val readerOwn by produceState(false, c, owner, revision) {
        this.value = revision == opened && owner != null && withContext(Dispatchers.IO) {
            !ReaderSchedule.followsGlobal(c, owner)
        }
    }
    val independent = RefreshPlan.entries.filter { it.part in active && it.independent(c) }.map { it.title } +
        if (readerOwn)
            listOf("RSS 阅读") else emptyList()
    LibrarySheet("全局计划", close) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Section("自动刷新间隔")
            CustomMinutes(entry) { entry = it }
            if (valid && value > 0)
                BookSwitch("没有桌面卡也刷新", background, showFullText = true) { background = it }
            if (independent.isNotEmpty()) {
                HorizontalDivider(color = Line)
                Strong("保留独立计划", 16)
                Strong(independent.joinToString(" · "), 15, Quiet, lines = Int.MAX_VALUE)
            }
        }
        if (failed) Notice("部分计划未能更新，请重试", true)
        Button({
            if (!saving) {
                saving = true
                failed = false
                val detached = background
                scope.launch {
                    try {
                        withContext(Dispatchers.IO + NonCancellable) {
                            RefreshPlan.saveGlobal(c.applicationContext, value, detached, owner, opened)
                        }
                        close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            }
        }, Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 48.dp)
            .testTag("global-plan-save"), enabled = valid && !saving) {
            Text(if (saving) "应用中…" else if (valid) "应用 · " + interval(value) else "应用")
        }
    }
}

@Composable
private fun PriorityPicker(live: Boolean, rss: Boolean, choice: Priority, seconds: Int,
    change: (Priority) -> Unit, adjust: (Int) -> Unit) {
    Section("刷新方式")
    ChoiceRow(if (live) listOf("常规", "省流省电", "前台加速") else listOf("常规", "省流省电"),
        choice.ordinal) { change(Priority.entries[it]) }
    when (choice) {
        Priority.SAVER -> Strong("非计费网络 · 电量充足时", 15, Tide, lines = 2)
        Priority.NORMAL -> Unit
        Priority.LIVE -> {
            Strong(if (rss) "订阅维护页 · 查询未读数" else "查看设备时 · 读取主机状态", 16, lines = 2)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ adjust(seconds - 1) }, enabled = seconds > 5,
                    contentPadding = PaddingValues(10.dp),
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "减少一秒" }) { Text("−") }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Strong("每 $seconds 秒", 19, Tide, lines = 2)
                }
                OutlinedButton({ adjust(seconds + 1) }, enabled = seconds < 300,
                    contentPadding = PaddingValues(10.dp),
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "增加一秒" }) { Text("+") }
            }
            Slider(seconds.toFloat(), { adjust(it.roundToInt().coerceIn(5, 300)) }, valueRange = 5f..300f,
                modifier = Modifier.semantics { contentDescription = "页面刷新间隔，单位秒" })
        }
    }
}

@Composable
private fun UnreadOption(on: Boolean, set: (Boolean) -> Unit) {
    val c = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        set(it && SourceSchedule.canNotify(c))
    }
    BookSwitch("未读增加时发系统通知", on, showFullText = true) {
        if (it && Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        else set(it)
    }
    SystemNotificationRow(SourceSchedule.CHANNEL, "订阅未读变化")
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
    val hasExceptions = remember(session) { rss && feed == null && SourceSchedule.all(c).isNotEmpty() }
    val canGrab = rss && if (feed == null) service?.supports("refresh") != false &&
        (!hasExceptions || service?.supports("single") == true)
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
    val custom = feed == null && plan.independent(c)
    val separate = if (feed != null) source != null else custom
    LibrarySheet(title, close, feed?.title.orEmpty()) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (feed != null && valid && value > 0) {
                UnreadOption(notify) { notify = it }
                HorizontalDivider(color = Line)
            }
            ChoiceRow(listOf("按间隔", "定时"), if (fixed) 1 else 0) { fixed = it == 1 }
            if (fixed) {
                TimeTile("手机本地时间", at) { at = it }
                Days(days) { days = it }
                val next = remember(rule) {
                    rule.next(Instant.now().epochSecond)?.let { Instant.ofEpochSecond(it)
                        .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM 月 dd 日 HH:mm")) }
                }
                if (next != null) Strong("下次 · " + next, 15, Tide, lines = 2)
            } else {
                Strong(if (rule.live) "后台检查间隔" else "刷新间隔", 16)
                CustomMinutes(entry) { entry = it }
            }
            if (valid && value > 0) {
                PriorityPicker(allowLive, rss, level, seconds, { priority = it.ordinal }) { seconds = it }
                if (feed == null && plan != RefreshPlan.TRAFFIC) {
                    BookSwitch("没有桌面卡也刷新", background || grab, showFullText = true) {
                        backgroundChoice = it
                        if (!it) grab = false
                    }
                }
                if (canGrab) BookSwitch(if (feed == null) "请求抓取未单独设置的订阅" else "请求服务器抓取此源",
                    grab, showFullText = true) { grab = it }
                else if (hasExceptions) Strong("当前服务仅支持检查状态", 15, Copper, lines = 2)
            }
            if (plan == RefreshPlan.TRAFFIC) {
                Section("提前提醒时刻")
                BookSwitch("指定当天时间", reminder >= 0) { reminder = if (it) 540 else -1 }
                if (reminder >= 0) TimeTile("提前提醒", reminder) { reminder = it }
            }
            if (separate) {
                TextButton({
                    if (session != null) SourceSchedule.edit(c, session) {
                        if (feed != null) SourceSchedule.save(c, feed, null, false, false)
                        else plan.followGlobal(c)
                    } else plan.followGlobal(c)
                    close()
                }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (feed != null) "移除单源计划，跟随订阅维护" else "恢复跟随全局")
                }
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
private fun SourcePlanList(session: String) {
    val c = LocalContext.current
    val revision by RefreshPlan.changed.collectAsState()
    val rules = remember(revision) { SourceSchedule.all(c).associateBy { it.id } }
    var opened by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableLongStateOf(-1) }
    var remove by remember { mutableStateOf<Feed?>(null) }
    PanelBox(pad = 4) {
        SettingRow(Mark.RSS, "单源刷新与提醒", if (rules.isEmpty()) "添加" else "${rules.size} 个") {
            opened = true
        }
    }
    if (!opened) return
    val defaultPlan = remember(revision) { RefreshPlan.RSS.clock(c).caption() }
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
    LibrarySheet("单源刷新与提醒", { opened = false }) {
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
                            if (plan == null) "跟随订阅维护 · $defaultPlan" else plan.clock.caption() +
                                (if (plan.grab) " · 抓取" else "") + (if (plan.notify) " · 系统通知" else "")) { selected = feed.id }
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
            text = { Text("「" + feed.title + "」将跟随订阅维护（$defaultPlan），订阅仍会保留。") },
            confirmButton = { TextButton({
                SourceSchedule.edit(c, session) { SourceSchedule.save(c, feed, null, false, false) }
                remove = null
            }) { Text("移除") } },
            dismissButton = { TextButton({ remove = null }) { Text("取消") } })
    }
}
