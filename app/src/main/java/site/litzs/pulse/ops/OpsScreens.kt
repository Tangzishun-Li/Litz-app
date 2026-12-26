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
    val state = healthContext.observedState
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
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        item {
            Heading(
                "巡检与备份",
                if (enabled) {
                    healthContext.sampleText + (if (view.cached) "  ·  本机缓存" else "") +
                        (if (section == OPS_TAB_OVERVIEW || latest == null) "" else "  ·  " + globalHealth.label)
                } else "默认关闭  ·  可在此开启",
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
        if (message != null) item { Notice(message, true) }
        if (refreshNotice.isNotBlank()) item { Notice(refreshNotice, true) }
        if (enabled && refreshNotice.isBlank() && message == null && healthContext.stale) {
            item { Notice("采样时间已过期或缺失，下面保留的是上次记录，不作为实时状态或正常依据。", true) }
        }
        item {
            Options(
                listOf("概览", "30 天趋势", "备份中心", "事件", "设置"),
                section,
            ) { section = it }
        }
        when (section) {
            OPS_TAB_OVERVIEW -> {
                if (!enabled) {
                    item {
                        PanelBox(color = SoftSea, pad = 16) {
                            Strong("巡检尚未开启", 18, Tide)
                            Small("在「设置」中开启后才会请求绑定网关并保留摘要，默认关闭且可单独关闭卡片和通知。", lines = 4)
                            Button(
                                { section = OPS_TAB_SETTINGS },
                                Modifier.heightIn(min = 48.dp).testTag("ops-open-settings"),
                            ) { Text("巡检设置") }
                        }
                    }
                } else if (latest == null) {
                    item {
                        PanelBox(color = SoftSea, pad = 16) {
                            Strong(globalHealth.statusText, 18, Tide, lines = 2)
                            Small(
                                (if (view.cached) "当前离线，已保留本机缓存。" else "尚未收到巡检摘要。") +
                                    "  ·  " + healthContext.sampleText,
                                lines = 4,
                            )
                            TextButton({ refresh() }, Modifier.heightIn(min = 48.dp)) { Text("立即刷新") }
                        }
                    }
                } else {
                    item {
                        PanelBox(color = Navy, pad = 16, modifier = Modifier.testTag("ops-summary-card")) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Dot(if (globalHealth.level == "ok" && globalHealth.realtime) Foam else Apricot)
                                val prefix = if (globalHealth.realtime || globalHealth.stale) "" else "上次巡检 · "
                                Strong(prefix + globalHealth.label, 18, Color.White, Modifier.weight(1f), lines = 2)
                                Small(
                                    if (healthContext.now > 0L) opsAge(latest.checked, healthContext.now) else "时间未记录",
                                    Cloud,
                                )
                            }
                            Spacer(Modifier.height(7.dp))
                            Small(
                                globalHealth.serverSummary() + "  ·  NAS " +
                                    (globalHealth.hostHealth["nas"]?.label ?: "未记录") +
                                    "  ·  " + latest.backups.size + " 项备份",
                                Cloud, lines = 3,
                            )
                            if (globalHealth.reasons.isNotEmpty()) {
                                Spacer(Modifier.height(7.dp))
                                Small(globalHealth.reasons.take(3).joinToString("\n"), Apricot, lines = 6)
                                if (globalHealth.reasons.size > 3) {
                                    Small("另有 ${globalHealth.reasons.size - 3} 项，见下方主机与事件", Cloud)
                                }
                            }
                            if (view.cached) {
                                Spacer(Modifier.height(7.dp))
                                Small("当前显示本机缓存摘要，刷新可查看最新状态。", Cloud, lines = 3)
                            }
                            val (failed, pending, emptyBooks) = opsBackupCounts(latest.backups)
                            Spacer(Modifier.height(7.dp))
                            Small(
                                "备份失败 $failed  ·  待传 $pending" +
                                    (if (emptyBooks > 0) "  ·  尚无归档 $emptyBooks" else "") +
                                    "  ·  活动事件 " + healthContext.openEvents.size,
                                Cloud, lines = 3,
                            )
                        }
                    }
                    item { Section("主机健康") }
                    item { Small("实时监控与巡检状态分别显示", Quiet) }
                    items(latest.hosts.sortedBy { opsHostOrder(it.id) }, key = { "ops-host-" + it.id }) { host ->
                        OpsHostCard(host, opsHostHealth(host, healthContext)) {
                            selectedHost = host.id
                            section = OPS_TAB_TREND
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
                    item { Section("备份与留存") }
                    item { Small("备份记录 " + latest.backups.size + " 项", Quiet) }
                    item {
                        val (failed, pending, emptyBooks) = opsBackupCounts(latest.backups)
                        PanelBox(pad = 14) {
                            OpsLine("备份失败", opsCount(failed))
                            OpsLine("待传", opsCount(pending))
                            OpsLine("空书库", if (emptyBooks > 0) "$emptyBooks 项尚无归档" else "未记录空归档")
                            OpsLine("最近备份检查", opsTime(latest.backupAt))
                            OpsLine("最近恢复演练", opsTime(latest.drillAt))
                            OpsLine("数据库演练", opsTime(latest.pgDrillAt))
                            TextButton(
                                { section = OPS_TAB_BACKUP },
                                Modifier.heightIn(min = 48.dp).testTag("ops-open-backups"),
                            ) { Text("打开备份中心") }
                        }
                    }
                    item { Section("事件") }
                    item { Small("持续故障与最近恢复", Quiet) }
                    item {
                        val active = opsActiveEvents(view.summary?.events.orEmpty())
                        val recovered = opsRecoveredEvents(view.summary?.events.orEmpty())
                        PanelBox(pad = 14) {
                            OpsLine("持续中", active.size.toString())
                            OpsLine("最近恢复", recovered.size.toString())
                            if (active.isNotEmpty()) {
                                Small("最新：" + opsEventTitle(active.first()) + " · " + opsTime(active.first().since), Tide, lines = 3)
                            }
                            TextButton(
                                { section = OPS_TAB_EVENTS },
                                Modifier.heightIn(min = 48.dp).testTag("ops-open-events"),
                            ) { Text("查看事件") }
                        }
                    }
                }
            }
            OPS_TAB_TREND -> {
                if (!enabled) {
                    item { Notice("巡检已关闭，开启后才能查看主机趋势与巡检详情。") }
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
                                Strong(opsHostLabel(currentHost.id) + " · 30 天趋势", 17, Tide, Modifier.weight(1f))
                                if (historyLoading) CircularProgressIndicator(Modifier.size(18.dp), color = Tide, strokeWidth = 2.dp)
                            }
                            Small("最近 30 天按小时聚合，缺失指标保持未记录，不用 0 填充。", lines = 3)
                            Spacer(Modifier.height(6.dp))
                            Options(listOf(if (currentHost.id == "ca") "CPU" else "每核负载", "内存", "磁盘"), metric) { metric = it }
                            if (metric == 0 && currentHost.id != "ca") Small("5 分钟平均负载 ÷ 核数，单位 ×/核")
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
                                    Row(Modifier.fillMaxWidth().padding(top = 7.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Small("最低 " + opsMetricText(currentHost.id, metric, low))
                                        Small("最高 " + opsMetricText(currentHost.id, metric, high))
                                        Small(opsTime(values.last().first) + " 更新")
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
                    item { Notice(if (!enabled) "巡检已关闭，开启后才显示备份记录。" else "尚未收到巡检备份记录。") }
                } else {
                    item {
                        PanelBox(pad = 14) {
                            Strong("备份中心", 18, Tide)
                            Small(latest.hosts.firstOrNull { it.id == "nas" }?.let { "飞牛 NAS · " + opsCapacityLabel(it) }
                                ?: "飞牛 NAS 容量未记录", lines = 3)
                            OpsLine("最近备份检查", opsTime(latest.backupAt))
                            OpsLine("最近恢复演练", opsTime(latest.drillAt))
                            OpsLine("数据库演练", opsTime(latest.pgDrillAt))
                        }
                    }
                    if (latest.backups.isEmpty()) {
                        item { Notice("暂无备份记录。") }
                    } else {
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
                            ) { _, backup -> OpsBackupCard(backup, byBusiness) }
                        }
                    }
                }
            }
            OPS_TAB_EVENTS -> {
                val eventsNow = view.summary
                if (!enabled || eventsNow == null) {
                    item { Notice(if (!enabled) "巡检已关闭，开启后才显示事件。" else "尚未收到巡检事件。") }
                } else {
                    val active = opsActiveEvents(eventsNow.events)
                    val recovered = opsRecoveredEvents(eventsNow.events)
                    item { Section("持续中") }
                    item { Small(active.size.toString() + " 项持续事件", Quiet) }
                    if (active.isEmpty()) item { Notice("暂无持续中的巡检事件。") }
                    else items(active, key = { "event-open-" + it.seq }) { event -> OpsEventCard(event, healthContext.now) }
                    item { Section("最近恢复") }
                    item { Small(recovered.size.toString() + " 项恢复记录", Quiet) }
                    if (recovered.isEmpty()) item { Notice("暂无已恢复事件。") }
                    else items(recovered, key = { "event-recovered-" + it.seq }) { event -> OpsEventCard(event, eventsNow.now) }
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
internal fun OpsHostCard(
    host: OpsHost,
    health: OpsHostHealth,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val tint = when (health.level) {
        "ok" -> Tide
        "issue", "unreachable", "stale" -> Copper
        else -> Quiet
    }
    val base = modifier.testTag("ops-host-" + host.id)
    PanelBox(
        base,
        pad = 14,
        click = onClick,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Badge(Mark.SERVER, tint, if (health.level == "ok") SoftSea else SoftOrange, 38.dp)
            Column(Modifier.weight(1f)) {
                Strong(opsHostLabel(host.id), 17)
                Small(health.statusText, tint, lines = 3)
            }
            if (onClick != null) Glyph(Mark.NEXT, Quiet, 15.dp)
        }
        if (health.reasons.isNotEmpty()) {
            Spacer(Modifier.height(7.dp))
            Small("原因：" + health.reasons.joinToString(" · "), Copper, lines = 5)
        }
        Spacer(Modifier.height(7.dp))
        OpsLine("可用容量", opsCapacityLabel(host))
        OpsLine(if (host.id == "ca") "CPU" else "5 分钟每核负载", opsLoadLabel(host))
        host.mem?.let { OpsLine("内存", opsMiB(it)) }
        host.avail?.let { OpsLine("可用内存", opsMiB(it)) }
        if (host.logs != null || host.journal != null) {
            OpsLine("日志", listOfNotNull(
                host.logs?.let { "日志 " + opsMiB(it) },
                host.journal?.let { "journal " + opsMiB(it) },
                host.cap?.let { "上限 " + opsMiB(it) },
            ).joinToString(" · "))
        }
        if (host.id == "nas") {
            OpsLine("归档校验", opsCount(host.verified))
            OpsLine("空书库", opsCount(host.emptyBooks))
        } else {
            OpsLine("检查 / 容器", opsCount(host.checks) + " / " + opsCount(host.containers))
            if (host.pending != null || host.rotated != null) {
                OpsLine("待处理 / 轮转", opsCount(host.pending) + " / " + opsCount(host.rotated))
            }
            OpsLine("服务", opsServicesLabel(host))
            OpsLine("本次巡检可用业务", opsAvailable(host))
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

@Composable
private fun OpsHostDetails(host: OpsHost, health: OpsHostHealth) {
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-host-details")) {
        Strong(opsHostLabel(host.id) + " · 巡检详情", 17, Tide)
        Spacer(Modifier.height(6.dp))
        Small(health.statusText, when (health.level) {
            "ok" -> Tide
            "issue", "unreachable", "stale" -> Copper
            else -> Quiet
        }, lines = 3)
        OpsLine("巡检原因", if (health.reasons.isEmpty()) "无记录原因" else health.reasons.joinToString(" · "))
        OpsLine("采样时间", health.sampledAt?.let { opsTime(it) } ?: "未记录")
        OpsLine("实时 / 上次", if (health.realtime) "实时" else "上次")
        Spacer(Modifier.height(4.dp))
        OpsLine("可达", if (host.reachable) "是" else "否")
        OpsLine("总容量", opsBytes(host.total))
        OpsLine("可用容量", opsBytes(host.free))
        OpsLine("内存", opsMiB(host.mem))
        OpsLine("可用内存", opsMiB(host.avail))
        OpsLine(if (host.id == "ca") "CPU" else "5 分钟每核负载", opsLoadLabel(host))
        OpsLine("日志", opsMiB(host.logs))
        OpsLine("journal", opsMiB(host.journal))
        OpsLine("日志上限", opsMiB(host.cap))
        OpsLine("检查项", opsCount(host.checks))
        OpsLine("容器", opsCount(host.containers))
        OpsLine("待传", opsCount(host.pending))
        OpsLine("轮转", opsCount(host.rotated))
        OpsLine("完整校验", opsCount(host.verified))
        OpsLine("空书库", opsCount(host.emptyBooks))
        OpsLine("维护时间", opsTime(host.maintainedAt))
        OpsLine("释放空间", opsBytes(host.freedBytes))
        OpsLine("保留", opsCount(host.retained))
        OpsLine("服务", opsServicesLabel(host))
        OpsLine("本次巡检可用业务", opsAvailable(host))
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

@Composable
private fun OpsLine(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Small(label, Quiet, Modifier.weight(0.9f), lines = 2)
        Strong(value, 14, Print, Modifier.weight(1.7f), lines = 3)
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
private fun OpsBackupCard(backup: OpsBackup, byBusiness: Boolean) {
    val danger = backup.failed
    val label = opsBackupUpperLabel(backup)
    val tint = when {
        danger -> Copper
        backup.pending > 0 -> Copper
        backup.empty && backup.mode == "book" -> Quiet
        else -> Tide
    }
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-backup-${backup.host}-${backup.group}-${backup.mode}")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val title = if (byBusiness) opsHostLabel(backup.host) else opsBackupGroupLabel(backup.group)
            val mode = opsBackupModeLabel(backup.mode)
            Strong(if (title == mode) title else "$title · $mode", 16, Print, Modifier.weight(1f), lines = 2)
            Tag(label, tint, if (danger) SoftOrange else SoftSea)
        }
        Spacer(Modifier.height(5.dp))
        OpsLine("版本", opsCount(backup.versions))
        OpsLine("待传", opsCount(backup.pending))
        if (backup.empty && (backup.failed || backup.pending > 0)) {
            OpsLine("归档", if (backup.mode == "book") "尚无归档" else "暂无新增")
        }
        OpsLine("留存规则", opsRetentionLabel(backup).removePrefix("留存 "))
        opsBackupTimeline(backup).forEach { (name, value) -> OpsLine(name, value) }
    }
}

@Composable
private fun OpsEventCard(event: OpsEvent, now: Long) {
    val open = event.phase == "open"
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-event-${event.seq}")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Strong(opsEventTitle(event), 16, if (open) Copper else Tide, Modifier.weight(1f), lines = 3)
            Tag(opsEventPhaseLabel(event.phase), if (open) Copper else Tide, if (open) SoftOrange else SoftSea)
        }
        Spacer(Modifier.height(4.dp))
        OpsLine(if (open) "已持续" else "故障时长", opsEventDuration(event, now))
        OpsLine("开始", opsTime(event.since))
        OpsLine(if (open) "记录" else "恢复", opsTime(event.at))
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
        Small("默认关闭。开启后按当前账号读取摘要；通知权限只在开启通知时请求。", lines = 3)
        Spacer(Modifier.height(8.dp))
        OpsToggle("启用巡检", "允许读取巡检摘要并按间隔检查", enabled) { enabled = it }
        OpsToggle("显示巡检摘要卡", "在工作台的设备分区显示可关闭摘要卡", card) { card = it }
        OpsToggle("巡检通知", "持续故障和恢复提醒使用通知渠道", notify) { changeNotify(it) }
        OpsToggle(
            "重要故障提醒",
            "故障可弹出横幅，恢复用普通通知。遵循系统渠道和静默时段。",
            faultHigh,
        ) { faultHigh = it }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            interval, { interval = it.filter(Char::isDigit).take(4) },
            Modifier.fillMaxWidth().testTag("ops-interval"),
            label = { Text("后台间隔") }, singleLine = true,
            shape = RoundedCornerShape(16.dp),
        )
        Small("可设 15–1440 分钟。手机同步到新事件后提醒，省电模式或断网可能延迟。", lines = 5)
        OutlinedTextField(
            repeat, { repeat = it.filter(Char::isDigit).take(5) },
            Modifier.fillMaxWidth().testTag("ops-repeat"),
            label = { Text("重复提醒") }, singleLine = true,
            shape = RoundedCornerShape(16.dp),
        )
        Small("重复提醒 30–10080 分钟；填 0 表示只提醒一次。", lines = 2)
        OpsMinuteField("静默开始", quietStart, "ops-quiet-start") { quietStart = it }
        OpsMinuteField("静默结束", quietEnd, "ops-quiet-end") { quietEnd = it }
        OpsMinuteField("预期离线开始", offlineStart, "ops-offline-start") { offlineStart = it }
        OpsMinuteField("预期离线结束", offlineEnd, "ops-offline-end") { offlineEnd = it }
        Small("按手机时间填写 HH:mm，可跨午夜，留空关闭。预期离线只暂停巡检中断提醒，静默暂停全部提醒。时段结束后仍中断会提醒。", lines = 7)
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
private fun OpsToggle(title: String, subtitle: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Strong(title, 15)
            Small(subtitle, lines = 2)
        }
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
            Spacer(Modifier.height(5.dp))
            Small(
                (latest.hosts.firstOrNull { it.id == "nas" }?.let { "NAS " + opsCapacityLabel(it) } ?: "NAS 容量 未记录") +
                    "  ·  备份失败 $failed  ·  待传 $pending" +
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
