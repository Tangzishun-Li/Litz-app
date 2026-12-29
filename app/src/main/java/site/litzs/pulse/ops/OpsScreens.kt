package site.litzs.pulse.ops

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import site.litzs.pulse.data.AlertRecord
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.ui.*

private const val OPS_TAB_OVERVIEW = 0
private const val OPS_TAB_TREND = 1
private const val OPS_TAB_BACKUP = 2
private const val OPS_TAB_EVENTS = 3
private const val OPS_TAB_SETTINGS = 4

@Composable
internal fun rememberOpsView(): OpsView {
    val app = LocalContext.current.applicationContext
    // StateFlow already has an initial value. Loading the widget snapshot here
    // would synchronously read the device store during each recomposition.
    return remember(app) { OpsCenter.observe(app) }.collectAsStateWithLifecycle().value
}

/** Recompute elapsed time while an ops surface is composed and visible. */
@Composable
internal fun rememberOpsElapsed(view: OpsView): Long {
    val anchor = view.summary?.now
    val revision = view.summary?.cursor
    var elapsed by remember(anchor, revision) { mutableLongStateOf(0L) }
    LaunchedEffect(anchor, revision) {
        if (anchor == null || anchor <= 0L) return@LaunchedEffect
        val start = SystemClock.elapsedRealtime()
        elapsed = 0L
        while (true) {
            delay(15_000L)
            elapsed = ((SystemClock.elapsedRealtime() - start) / 1000L).coerceAtLeast(0L)
        }
    }
    return elapsed
}

@Composable
internal fun OpsDesk(initialSection: Int = OPS_TAB_OVERVIEW, open: (Destination) -> Unit = {}) {
    val context = LocalContext.current
    val view = rememberOpsView()
    LaunchedEffect(view.prefs.enabled, initialSection) {
        if (view.prefs.enabled && !view.loading && initialSection != OPS_TAB_SETTINGS) {
            OpsCenter.refresh(context)
        }
    }
    OpsDeskContent(
        view = view,
        initialSection = initialSection,
        open = open,
        onRefresh = { runCatching { OpsCenter.refresh(context) }.exceptionOrNull()?.message },
        onHistory = { id -> runCatching { OpsCenter.history(context, id) }.getOrDefault(emptyList()) },
        onConfigure = { prefs -> runCatching { OpsCenter.configure(context, prefs) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OpsDeskContent(
    view: OpsView,
    initialSection: Int = OPS_TAB_OVERVIEW,
    open: (Destination) -> Unit = {},
    onRefresh: suspend () -> String? = { null },
    onHistory: suspend (String) -> List<OpsPoint> = { emptyList() },
    onConfigure: suspend (OpsPrefs) -> Result<Unit> = { Result.success(Unit) },
) {
    val scope = rememberCoroutineScope()
    val elapsed = rememberOpsElapsed(view)
    var section by rememberSaveable(initialSection) { mutableIntStateOf(initialSection.coerceIn(0, 4)) }
    val list = rememberLazyListState()
    fun showSection(next: Int) {
        if (section == next) return
        section = next
        list.requestScrollToItem(0)
    }
    var selectedHost by rememberSaveable { mutableStateOf("") }
    var history by remember { mutableStateOf<List<OpsPoint>>(emptyList()) }
    var historyLoading by remember { mutableStateOf(false) }
    var metric by rememberSaveable { mutableIntStateOf(0) }
    var byBusiness by rememberSaveable { mutableStateOf(false) }
    var refreshNotice by remember { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    val enabled = view.prefs.enabled
    val latest = opsEnabledLatest(view)
    val message = view.message?.takeIf { it.isNotBlank() }
    val healthContext = opsHealthContext(view, elapsed)
    val globalHealth = opsGlobalHealth(view, healthContext)
    val trendHosts = latest?.hosts.orEmpty().sortedBy { opsHostOrder(it.id) }
    val currentHost = trendHosts.firstOrNull { it.id == selectedHost } ?: trendHosts.firstOrNull()
    LaunchedEffect(currentHost?.id, view.summary?.cursor, enabled, section) {
        history = emptyList()
        if (section != OPS_TAB_TREND || currentHost == null || !enabled) return@LaunchedEffect
        historyLoading = true
        history = runCatching { onHistory(currentHost.id) }.getOrDefault(emptyList())
        historyLoading = false
    }
    fun refresh() {
        if (refreshing) return
        refreshing = true
        refreshNotice = ""
        scope.launch {
            val result = runCatching { onRefresh() }
            refreshNotice = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                ?: result.getOrNull()?.takeIf { it.isNotBlank() } ?: ""
            refreshing = false
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag("ops-desk"),
        state = list,
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        item {
            Heading(
                "巡检与备份",
                if (enabled && section != OPS_TAB_OVERVIEW && view.summary != null)
                    healthContext.sampleLabel() else "",
            ) {
                if (enabled) {
                    if (refreshing || view.loading) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = Foam, strokeWidth = 2.dp)
                        }
                    } else {
                        Tool(Mark.REFRESH, "刷新巡检", Color.White, Navy) { refresh() }
                    }
                }
            }
        }
        if (enabled && message != null) item { Notice(message, true) }
        if (enabled && refreshNotice.isNotBlank() && refreshNotice != message) item { Notice(refreshNotice, true) }
        if (enabled && section != OPS_TAB_OVERVIEW && healthContext.stale) {
            item { Notice(globalHealth.label, true) }
        }
        item {
            Options(listOf("概览", "30 天趋势", "备份中心", "事件", "设置"), section, ::showSection)
        }
        when (section) {
            OPS_TAB_OVERVIEW -> {
                if (!enabled) {
                    item {
                        PanelBox(color = SoftSea, pad = 16) {
                            Strong("巡检尚未开启", 18, Tide)
                            Text("开启后读取当前账号的巡检摘要。", color = Print)
                            Button(
                                { showSection(OPS_TAB_SETTINGS) },
                                Modifier.heightIn(min = 48.dp).testTag("ops-open-settings"),
                            ) { Text("巡检设置") }
                        }
                    }
                } else {
                    if (latest == null) {
                        item {
                            PanelBox(pad = 14) {
                                Strong(globalHealth.label, 18, if (globalHealth.level == "issue") Copper else Print, lines = 2)
                                if (view.cached) Text("本机缓存", color = Quiet)
                                TextButton({ refresh() }, Modifier.heightIn(min = 48.dp)) { Text("立即刷新") }
                            }
                        }
                    } else {
                        item { OpsSummaryCard(globalHealth, healthContext) }
                    }
                    val active = healthContext.openEvents
                    if (active.isNotEmpty()) {
                        item { OpsEventLink(active) { showSection(OPS_TAB_EVENTS) } }
                    }
                    if (latest != null) {
                        if (trendHosts.isNotEmpty()) {
                            item { Section("主机健康") }
                            item {
                                OpsHostGrid(trendHosts, globalHealth) { id ->
                                    selectedHost = id
                                    metric = 0
                                    showSection(OPS_TAB_TREND)
                                }
                            }
                        }
                        if (latest.hosts.none { it.id == "nas" }) {
                            item {
                                TextButton(
                                    { open(Destination.NAS) },
                                    Modifier.heightIn(min = 48.dp).testTag("ops-open-nas"),
                                ) { Text("飞牛 NAS 与线路") }
                            }
                        }
                        item { OpsBackupSummary(latest, healthContext) { showSection(OPS_TAB_BACKUP) } }
                        if (active.isEmpty()) {
                            item { OpsEventLink(active) { showSection(OPS_TAB_EVENTS) } }
                        }
                    }
                }
            }
            OPS_TAB_TREND -> {
                if (!enabled) {
                    item { Notice("巡检已关闭") }
                } else if (latest == null || currentHost == null) {
                    item { Notice("尚未收到巡检主机数据。") }
                } else {
                    item {
                        Options(
                            trendHosts.map { opsHostLabel(it.id) },
                            trendHosts.indexOfFirst { it.id == currentHost.id },
                        ) { index ->
                            selectedHost = trendHosts[index].id
                            metric = 0
                        }
                    }
                    item {
                        OpsHostCard(currentHost, opsHostHealth(currentHost, healthContext))
                    }
                    item {
                        PanelBox(pad = 14, modifier = Modifier.testTag("ops-history-card")) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Strong(opsHostLabel(currentHost.id) + " · 30 天趋势", 17, Tide, Modifier.weight(1f), lines = 2)
                                if (historyLoading) CircularProgressIndicator(Modifier.size(18.dp), color = Tide, strokeWidth = 2.dp)
                            }
                            Spacer(Modifier.height(6.dp))
                            Options(listOf(if (currentHost.id == "ca") "CPU" else "5 分钟每核负载", "内存", "磁盘"), metric) { metric = it }
                            if (!historyLoading && history.isEmpty()) {
                                Small("暂无 30 天历史，或本次读取失败。", Copper, lines = 3)
                            } else if (history.isNotEmpty()) {
                                val values = history.mapNotNull { point ->
                                    val value = when (metric) {
                                        0 -> point.load
                                        1 -> point.memoryPct
                                        else -> point.diskPct
                                    }
                                    value?.takeIf { it >= 0.0 && it.isFinite() }?.let { point.checked to it }
                                }
                                if (values.isEmpty()) {
                                    Small("该时段此指标未记录。", lines = 3)
                                } else {
                                    OpsHistoryChart(currentHost.id, metric, values, Modifier.fillMaxWidth().height(132.dp))
                                    val low = values.minOf { it.second }
                                    val high = values.maxOf { it.second }
                                    FlowRow(Modifier.fillMaxWidth().padding(top = 7.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                        Strong("最低 " + opsMetricText(currentHost.id, metric, low), 14, lines = 2)
                                        Strong("最高 " + opsMetricText(currentHost.id, metric, high), 14, lines = 2)
                                        Text(opsTime(values.last().first) + " 更新", color = Quiet)
                                    }
                                }
                            }
                        }
                    }
                    item { OpsHostDetails(currentHost, opsHostHealth(currentHost, healthContext)) }
                }
            }
            OPS_TAB_BACKUP -> {
                if (!enabled || latest == null) {
                    item { Notice(if (!enabled) "巡检已关闭" else "尚未收到备份记录") }
                } else {
                    item { OpsBackupSummary(latest, healthContext) }
                    if (latest.backups.isNotEmpty()) {
                        item {
                            Options(listOf("按服务器", "按业务"), if (byBusiness) 1 else 0) { byBusiness = it == 1 }
                        }
                        val groups = if (byBusiness) {
                            latest.backups.groupBy { it.group }.toList().sortedBy { opsBackupGroupLabel(it.first) }
                        } else {
                            latest.backups.groupBy { it.host }.toList().sortedBy { opsHostOrder(it.first) }
                        }
                        groups.forEach { (group, rows) ->
                            val title = if (byBusiness) opsBackupGroupLabel(group) else opsHostLabel(group)
                            item(key = "backup-group-$byBusiness-$group") { Section(title + " · " + rows.size + " 项") }
                            // Different jobs can intentionally share all three public identifiers.
                            itemsIndexed(
                                rows.sortedWith(compareBy({ opsHostOrder(it.host) }, { it.group }, { it.mode })),
                                key = { index, row -> "ops-backup-$byBusiness-${row.host}-${row.group}-${row.mode}-$index" },
                            ) { _, backup ->
                                val source = latest.hosts.firstOrNull { it.id == backup.host }
                                OpsBackupCard(backup, byBusiness, healthContext, source)
                            }
                        }
                    }
                }
            }
            OPS_TAB_EVENTS -> {
                val eventsNow = view.summary
                if (!enabled || eventsNow == null) {
                    item { Notice(if (!enabled) "巡检已关闭" else "尚未收到事件记录") }
                } else {
                    val active = healthContext.openEvents
                    val recovered = opsRecoveredEvents(eventsNow.events)
                    if (active.isEmpty()) {
                        item { PanelBox(pad = 14) { Strong("无活动事件", 15, Quiet, lines = 2) } }
                    } else {
                        item { Section("持续中") }
                        val now = if (healthContext.realtime) healthContext.now else eventsNow.now
                        items(active, key = { "event-open-" + it.seq }) { event -> OpsEventCard(event, now) }
                    }
                    if (recovered.isNotEmpty()) {
                        item { Section("最近恢复") }
                        items(recovered, key = { "event-recovered-" + it.seq }) { event -> OpsEventCard(event, eventsNow.now) }
                    }
                }
            }
            OPS_TAB_SETTINGS -> {
                item { OpsSettings(view.prefs, onConfigure) {} }
            }
        }
    }
}

private fun opsHostOrder(id: String): Int = when (id) {
    "ca" -> 0
    "gz" -> 1
    "seoul" -> 2
    "tw" -> 3
    "west" -> 4
    "nas" -> 5
    else -> 6
}

@Composable
private fun OpsHostDetails(host: OpsHost, health: OpsHostHealth) {
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-host-details")) {
        Strong(opsHostLabel(host.id) + " · 巡检详情", 17, Tide, lines = 2)
        OpsLine(if (health.realtime) "实时采样" else "上次采样", opsTime(health.sampledAt))
        if (health.reasons.isNotEmpty()) OpsLine("巡检原因", health.reasons.joinToString(" · "))
        OpsLine("可达", if (host.reachable) "是" else "否")
        HorizontalDivider(Modifier.padding(top = 10.dp), color = Line)
        OpsLine("总容量", opsBytes(host.total))
        OpsLine("可用容量", opsBytes(host.free))
        OpsLine("内存", opsMiB(host.mem))
        OpsLine("可用内存", opsMiB(host.avail))
        OpsLine(if (host.id == "ca") "CPU" else "5 分钟每核负载", opsLoadLabel(host).substringAfter(' '))
        HorizontalDivider(Modifier.padding(top = 10.dp), color = Line)
        OpsLine("日志", opsMiB(host.logs))
        OpsLine("journal", opsMiB(host.journal))
        OpsLine("日志上限", opsMiB(host.cap))
        OpsLine("检查项", opsCount(host.checks))
        OpsLine("容器", opsCount(host.containers))
        OpsLine("待传", opsCount(host.pending))
        OpsLine("轮转", opsCount(host.rotated))
        HorizontalDivider(Modifier.padding(top = 10.dp), color = Line)
        OpsLine("完整校验", opsCount(host.verified))
        OpsLine("空书库", opsCount(host.emptyBooks))
        OpsLine("维护时间", opsTime(host.maintainedAt))
        OpsLine("释放空间", opsBytes(host.freedBytes))
        OpsLine("保留", opsCount(host.retained))
        HorizontalDivider(Modifier.padding(top = 10.dp), color = Line)
        OpsLine("服务", opsServicesLabel(host).removePrefix("服务 "))
        OpsLine("可用业务", opsAvailable(host))
        if (host.services.isNotEmpty()) {
            host.services.entries.sortedBy { it.key }.forEach { (id, state) ->
                OpsLine("  " + opsServiceLabel(id), opsServiceStateLabel(state))
            }
        }
        if (host.id == "ca") {
            val defender = host.defender
            OpsLine(
                "系统防护",
                if (defender == null) "未记录" else buildString {
                    append(if (defender.running) "运行中" else "未运行")
                    defender.realtime?.let { append(" · 实时 " + if (it) "开" else "关") }
                    defender.working?.let { append(" · 工作集 " + opsMiB(it)) }
                    defender.cpu?.let { append(" · CPU " + opsPercent(it)) }
                },
            )
        }
    }
}

private fun opsMetricText(hostId: String, metric: Int, value: Double): String = when (metric) {
    0 -> if (hostId == "ca") opsPercent(value) else String.format(Locale.ROOT, "%.2f×/核", value)
    1 -> opsPercent(value)
    else -> opsPercent(value)
}

@Composable
private fun OpsHistoryChart(
    hostId: String, metric: Int, values: List<Pair<Long, Double>>, modifier: Modifier,
) {
    val maxValue = when {
        metric > 0 || hostId == "ca" -> 100.0
        else -> maxOf(1.0, values.maxOf { it.second } * 1.2)
    }
    Canvas(modifier.testTag("ops-history-chart")) {
        val grid = Color(0xffe1e6ef)
        for (i in 0..3) drawLine(
            grid, Offset(0f, size.height * i / 3f), Offset(size.width, size.height * i / 3f), 1.dp.toPx(),
        )
        if (values.isEmpty()) return@Canvas
        val slot = size.width / values.size
        val bar = slot.coerceAtMost(10.dp.toPx()).coerceAtLeast(1.5f)
        values.forEachIndexed { index, (_, raw) ->
            val ratio = (raw / maxValue).coerceIn(0.0, 1.0).toFloat()
            val height = (size.height - 8.dp.toPx()) * ratio
            drawRoundRect(
                color = if (metric == 0) Color(0xff087865) else Color(0xff3959a5),
                topLeft = Offset(index * slot + (slot - bar) / 2f, size.height - height),
                size = Size(bar, height.coerceAtLeast(1.dp.toPx())),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
            )
        }
    }
}

@Composable
private fun OpsSettings(
    saved: OpsPrefs,
    onConfigure: suspend (OpsPrefs) -> Result<Unit>,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember(saved) { mutableStateOf(saved.enabled) }
    var card by remember(saved) { mutableStateOf(saved.card) }
    var notify by remember(saved) { mutableStateOf(saved.notify) }
    var faultHigh by remember(saved) { mutableStateOf(saved.faultHigh) }
    var interval by remember(saved) { mutableStateOf(saved.intervalMin.toString()) }
    var repeat by remember(saved) { mutableStateOf(saved.repeatMin.toString()) }
    var quietStart by remember(saved) { mutableStateOf(if (saved.quietStart in 0..1439) opsMinuteText(saved.quietStart) else "") }
    var quietEnd by remember(saved) { mutableStateOf(if (saved.quietEnd in 0..1439) opsMinuteText(saved.quietEnd) else "") }
    var offlineStart by remember(saved) { mutableStateOf(if (saved.offlineStart in 0..1439) opsMinuteText(saved.offlineStart) else "") }
    var offlineEnd by remember(saved) { mutableStateOf(if (saved.offlineEnd in 0..1439) opsMinuteText(saved.offlineEnd) else "") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var alertRecords by remember { mutableStateOf<List<AlertRecord>>(emptyList()) }
    val partRevision by Part.revision.collectAsState()
    LaunchedEffect(saved, context, partRevision) { alertRecords = OpsCenter.records(context) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            notify = true
            notice = ""
        } else {
            notify = false
            notice = "未授予通知权限，巡检通知保持关闭。"
        }
    }
    fun changeNotify(on: Boolean) {
        if (!on) {
            notify = false
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else notify = true
    }
    fun minuteOrError(text: String, name: String): Result<Int> {
        val value = text.trim()
        if (value.isEmpty()) return Result.success(-1)
        return opsValidMinute(value)?.let { Result.success(it) }
            ?: Result.failure(IllegalArgumentException("$name 请填写 HH:mm，留空表示关闭。"))
    }
    fun save() {
        if (busy) return
        val intervalValue = interval.toIntOrNull()
        val repeatValue = repeat.toIntOrNull()
        val qs = minuteOrError(quietStart, "静默开始")
        val qe = minuteOrError(quietEnd, "静默结束")
        val os = minuteOrError(offlineStart, "预期离线开始")
        val oe = minuteOrError(offlineEnd, "预期离线结束")
        val problem = when {
            intervalValue == null || intervalValue !in 15..1440 -> "后台间隔需为 15–1440 分钟。"
            repeatValue == null || repeatValue !in 0..10080 ||
                repeatValue in 1 until 30 -> "重复提醒需为 30–10080 分钟，或 0 表示只提醒一次。"
            qs.isFailure -> qs.exceptionOrNull()?.message
            qe.isFailure -> qe.exceptionOrNull()?.message
            os.isFailure -> os.exceptionOrNull()?.message
            oe.isFailure -> oe.exceptionOrNull()?.message
            else -> null
        }
        if (problem != null) {
            notice = problem
            onNotice(problem)
            return
        }
        val next = OpsPrefs(
            enabled = enabled,
            card = card,
            notify = notify,
            intervalMin = intervalValue!!,
            repeatMin = repeatValue!!,
            quietStart = qs.getOrThrow(),
            quietEnd = qe.getOrThrow(),
            offlineStart = os.getOrThrow(),
            offlineEnd = oe.getOrThrow(),
            faultHigh = faultHigh,
        )
        busy = true
        scope.launch {
            val result = runCatching { onConfigure(next) }
                .getOrElse { Result.failure(it) }
            notice = result.exceptionOrNull()?.let {
                "保存失败：" + (it.message ?: "请稍后重试")
            } ?: "设置已保存"
            onNotice(notice)
            busy = false
        }
    }
    PanelBox(pad = 15, modifier = Modifier.testTag("ops-settings")) {
        Strong("巡检设置", 18, Tide)
        Small("仅读取当前账号的摘要。开启通知时申请系统权限。", lines = 3)
        Spacer(Modifier.height(8.dp))
        OpsToggle("启用巡检", enabled) { enabled = it }
        OpsToggle("首页巡检卡片", card) { card = it }
        OpsToggle("故障与恢复通知", notify) { changeNotify(it) }
        OpsToggle("重要故障横幅提醒", faultHigh) { faultHigh = it }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            interval, { interval = it.filter(Char::isDigit).take(4) },
            Modifier.fillMaxWidth().testTag("ops-interval"),
            label = { Text("后台间隔（分钟）") }, singleLine = true,
            placeholder = { Text("15–1440") },
            shape = RoundedCornerShape(16.dp),
        )
        Small("通知受系统渠道和静默时段限制，省电或断网可能延迟。", lines = 4)
        OutlinedTextField(
            repeat, { repeat = it.filter(Char::isDigit).take(5) },
            Modifier.fillMaxWidth().testTag("ops-repeat"),
            label = { Text("重复提醒（分钟）") }, singleLine = true,
            placeholder = { Text("30–10080") },
            shape = RoundedCornerShape(16.dp),
        )
        Small("填 0 只提醒一次。")
        OpsMinuteField("静默开始", quietStart, "ops-quiet-start") { quietStart = it }
        OpsMinuteField("静默结束", quietEnd, "ops-quiet-end") { quietEnd = it }
        OpsMinuteField("预期离线开始", offlineStart, "ops-offline-start") { offlineStart = it }
        OpsMinuteField("预期离线结束", offlineEnd, "ops-offline-end") { offlineEnd = it }
        Small("按手机时间，可跨午夜。静默暂停全部提醒，预期离线只暂停中断提醒。", lines = 5)
        if (notice.isNotBlank()) {
            Spacer(Modifier.height(7.dp))
            Notice(notice, notice.contains("失败") || notice.contains("请"))
        }
        Spacer(Modifier.height(8.dp))
        Button(
            ::save,
            Modifier.heightIn(min = 48.dp).testTag("ops-save-settings"),
            enabled = !busy,
        ) { Text(if (busy) "正在保存…" else "保存") }
        Spacer(Modifier.height(8.dp))
        AlertRecordsPanel(
            records = alertRecords,
            title = "巡检提醒记录",
            testTag = "ops-alert-records",
        )
    }
}

@Composable
private fun OpsToggle(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Strong(title, 15, modifier = Modifier.weight(1f), lines = 2)
        Switch(checked, change)
    }
}

@Composable
private fun OpsMinuteField(label: String, value: String, tag: String, change: (String) -> Unit) {
    OutlinedTextField(
        value, change,
        Modifier.fillMaxWidth().testTag(tag),
        label = { Text(label) }, singleLine = true,
        placeholder = { Text("HH:mm，留空关闭") },
        shape = RoundedCornerShape(16.dp),
    )
}

@Composable
internal fun OpsWorkspaceCard(open: () -> Unit) {
    val context = LocalContext.current
    OpsWorkspaceCardContent(rememberOpsView(), open) { prefs ->
        runCatching { OpsCenter.configure(context, prefs) }
    }
}

@Composable
internal fun OpsWorkspaceCardContent(
    view: OpsView,
    open: () -> Unit,
    onConfigure: suspend (OpsPrefs) -> Result<Unit> = { Result.success(Unit) },
) {
    val scope = rememberCoroutineScope()
    if (!view.prefs.card) return
    val enabled = view.prefs.enabled
    val summary = if (enabled) view.summary else null
    val latest = summary?.latest
    val elapsed = rememberOpsElapsed(view)
    val healthContext = opsHealthContext(view, elapsed)
    val globalHealth = opsGlobalHealth(view, healthContext)
    PanelBox(pad = 15, modifier = Modifier.testTag("ops-workspace-card")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(
                Mark.SERVER,
                when {
                    !enabled -> Quiet
                    globalHealth.level == "ok" && globalHealth.realtime -> Tide
                    globalHealth.level == "ok" -> Quiet
                    else -> Copper
                },
                21.dp,
            )
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = open)
                    .heightIn(min = 48.dp).padding(vertical = 4.dp),
            ) {
                Strong("巡检与备份", 17)
                Small(
                    if (!enabled) "尚未开启 · 点按配置"
                    else if (latest == null) "等待首次巡检报告  ·  " + healthContext.sampleText
                    else globalHealth.statusText +
                        "  ·  " + globalHealth.serverSummary() +
                        "  ·  活动事件 " + healthContext.openEvents.size +
                        (if (view.cached) "  ·  本机缓存" else ""),
                    lines = 4,
                )
            }
            IconButton(
                {
                    scope.launch {
                        runCatching { onConfigure(view.prefs.copy(card = false)) }
                    }
                },
                Modifier.size(48.dp).testTag("ops-card-close"),
            ) { Glyph(Mark.CLOSE, Quiet, 17.dp, "关闭巡检卡片") }
        }
        if (enabled && latest != null) {
            val (failed, pending, emptyBooks) = opsBackupCounts(latest.backups)
            val warnings = opsBackupWarnings(latest, healthContext.openEvents)
            Spacer(Modifier.height(5.dp))
            if (warnings.isNotEmpty()) Small(warnings.joinToString(" · "), Copper, lines = 2)
            Small(
                (latest.hosts.firstOrNull { it.id == "nas" }?.let { "NAS " + opsCapacityLabel(it) } ?: "NAS 容量 未记录") +
                    "  ·  归档失败 $failed  ·  待传 $pending" +
                    (if (emptyBooks > 0) "  ·  尚无归档 $emptyBooks" else ""),
                Quiet, lines = 3,
            )
            if (globalHealth.reasons.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Small(globalHealth.reasons.first() + if (globalHealth.reasons.size > 1) " 等 ${globalHealth.reasons.size} 项" else "", Copper, lines = 3)
            }
        } else if (enabled && view.message?.isNotBlank() == true) {
            Spacer(Modifier.height(5.dp))
            Small(view.message.orEmpty(), Copper, lines = 3)
        }
    }
}

@Composable
internal fun NasDeviceRow(open: (Destination) -> Unit) {
    NasDeviceRowContent(rememberOpsView(), open)
}

@Composable
internal fun NasDeviceRowContent(view: OpsView, open: (Destination) -> Unit) {
    val enabled = view.prefs.enabled
    val nas = opsNasHost(view)
    val elapsed = rememberOpsElapsed(view)
    val healthContext = opsHealthContext(view, elapsed)
    val nasHealth = nas?.let { opsHostHealth(it, healthContext) }
    PanelBox(pad = 0, modifier = Modifier.testTag("nas-device-row")) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
                    .clickable(role = Role.Button) { open(Destination.NAS) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Badge(Mark.SERVER, Tide, SoftSea, 40.dp)
                Column(Modifier.weight(1f)) {
                    Strong("飞牛 NAS", 16)
                    Small("线路与容器", Quiet, lines = 2)
                }
                Glyph(Mark.NEXT, Quiet, 15.dp)
            }
            if (enabled) {
                Spacer(Modifier.height(7.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Column(Modifier.weight(1f)) {
                        Small(opsNasLabel(nas), Quiet, lines = 2)
                        if (nasHealth == null) {
                            Small("NAS 巡检 未记录  ·  " + healthContext.sampleText, Quiet, lines = 3)
                        } else {
                            Small(
                                "NAS 巡检 " + nasHealth.statusText +
                                    (if (nasHealth.reasons.isNotEmpty()) "  ·  原因 " + nasHealth.reasons.joinToString(" · ") else ""),
                                when (nasHealth.level) {
                                    "ok" -> Tide
                                    "issue", "unreachable", "stale" -> Copper
                                    else -> Quiet
                                },
                                lines = 5,
                            )
                        }
                    }
                    TextButton(
                        { open(Destination.OPS_BACKUP) },
                        Modifier.heightIn(min = 48.dp).testTag("nas-open-backup"),
                    ) { Text("备份中心") }
                }
            }
        }
    }
}

@Composable
internal fun NasDesk(settings: SettingsState, open: (Destination) -> Unit) {
    NasDeskContent(settings, rememberOpsView(), open)
}

@Composable
internal fun NasDeskContent(settings: SettingsState, view: OpsView, open: (Destination) -> Unit) {
    val enabled = view.prefs.enabled
    val nas = opsNasHost(view)
    val elapsed = rememberOpsElapsed(view)
    val healthContext = opsHealthContext(view, elapsed)
    val nasHealth = nas?.let { opsHostHealth(it, healthContext) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(screenPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Heading("飞牛 NAS", "设备与巡检  ·  只读") {
            Tool(Mark.SETTINGS, "巡检设置", Color.White, Navy) { open(Destination.OPS) }
        }
        Shortcut(
            Mark.SERVER,
            "线路与容器",
            "查看飞牛网关线路与 Docker 容器快照（进入后才读取）",
            Tide,
            SoftSea,
        ) { open(Destination.GATEWAY) }
        if (enabled) {
            PanelBox(pad = 15, modifier = Modifier.testTag("nas-ops-card")) {
                Strong("NAS 容量与归档", 17, Tide)
                if (nas == null) {
                    Small("已开启巡检，等待 NAS 上报容量与归档状态。  ·  " + healthContext.sampleText, Quiet, lines = 3)
                } else {
                    val health = checkNotNull(nasHealth)
                    OpsLine("巡检状态", health.statusText)
                    OpsLine("巡检原因", if (health.reasons.isEmpty()) "无记录原因" else health.reasons.joinToString(" · "))
                    OpsLine("可达", if (nas.reachable) "是" else "否")
                    OpsLine("容量", opsCapacityLabel(nas))
                    OpsLine("总容量", opsBytes(nas.total))
                    OpsLine("可用", opsBytes(nas.free))
                    OpsLine("归档校验", opsCount(nas.verified))
                    OpsLine("空书库", opsCount(nas.emptyBooks))
                    if (health.reasons.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Notice("NAS 原因：" + health.reasons.joinToString(" · "), true)
                    }
                }
                Spacer(Modifier.height(7.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        { open(Destination.OPS_BACKUP) },
                        Modifier.heightIn(min = 48.dp).testTag("nas-detail-backup"),
                    ) { Text("备份中心") }
                    TextButton(
                        { open(Destination.OPS) },
                        Modifier.heightIn(min = 48.dp).testTag("nas-detail-ops"),
                    ) { Text("巡检详情") }
                }
            }
        } else {
            PanelBox(pad = 15) {
                Strong("巡检尚未开启", 17, Tide)
                Small("开启后才能在这里显示飞牛 NAS 容量与备份中心入口；线路与容器仍可正常使用。", lines = 3)
                TextButton(
                    { open(Destination.OPS) },
                    Modifier.heightIn(min = 48.dp).testTag("nas-open-settings"),
                ) { Text("打开巡检与备份") }
            }
        }
        if (enabled) {
            Shortcut(Mark.CLOCK, "备份中心", "查看按主机与业务分组的留存、上传、核对与演练记录", Plum, SoftPlum) {
                open(Destination.OPS_BACKUP)
            }
        }
        if (settings.pairing == null) {
            Small("飞牛网关沿用当前手机的绑定；“线路与容器”进入后才会读取网关状态。", Quiet, lines = 3)
        }
    }
}

@Composable
internal fun OpsDeviceInline(node: String) {
    val view = rememberOpsView()
    val host = opsHostForDevice(node, view) ?: return
    val elapsed = rememberOpsElapsed(view)
    val healthContext = opsHealthContext(view, elapsed)
    val health = opsHostHealth(host, healthContext)
    val tint = when (health.level) {
        "ok" -> Tide
        "issue", "unreachable", "stale" -> Copper
        else -> Quiet
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Glyph(Mark.CHART, tint, 15.dp)
        Small(
            "巡检  ·  " + health.statusText +
                (if (health.reasons.isNotEmpty()) "  ·  原因 " + health.reasons.joinToString(" · ") else ""),
            tint, Modifier.weight(1f), lines = 4,
        )
    }
}

@Composable
internal fun OpsDeviceSection(node: String, open: (Destination) -> Unit) {
    val view = rememberOpsView()
    val host = opsHostForDevice(node, view)
    val elapsed = rememberOpsElapsed(view)
    val healthContext = opsHealthContext(view, elapsed)
    val globalHealth = opsGlobalHealth(view, healthContext)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (host != null) {
            OpsHostCard(host, opsHostHealth(host, healthContext)) { open(Destination.OPS) }
        }
        Shortcut(
            Mark.CHART,
            "巡检与备份",
            if (view.prefs.enabled) globalHealth.statusText + "  ·  30 天趋势、备份与事件"
            else "尚未开启，可在设备内配置巡检",
            Tide,
            SoftSea,
        ) { open(Destination.OPS) }
    }
}

@Composable
internal fun OpsShortcut(open: (Destination) -> Unit) {
    val view = rememberOpsView()
    val elapsed = rememberOpsElapsed(view)
    val healthContext = opsHealthContext(view, elapsed)
    val globalHealth = opsGlobalHealth(view, healthContext)
    Shortcut(
        Mark.CHART,
        "巡检与备份",
        if (view.prefs.enabled) globalHealth.statusText + "  ·  30 天趋势、备份与事件"
        else "尚未开启，可在设备内配置巡检",
        Tide,
        SoftSea,
    ) { open(Destination.OPS) }
}

@Composable
internal fun OpsWidgetSample(count: Int, onPin: () -> Unit) {
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-widget-sample")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Badge(Mark.SERVER, Tide, SoftSea, 40.dp)
            Column(Modifier.weight(1f)) {
                Strong("巡检与备份", 16)
                Small(
                    if (count > 0) "已添加 $count 张  ·  只显示当前账号缓存摘要"
                    else "五台主机、活动事件与备份摘要  ·  点按进入巡检",
                    lines = 2,
                )
            }
            FilledTonalButton(
                onClick = onPin,
                modifier = Modifier.heightIn(min = 48.dp).testTag("ops-widget-pin"),
            ) { Text(if (count > 0) "再加一张" else "添加到桌面") }
        }
    }
}
