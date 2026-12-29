package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import site.litzs.pulse.data.*

@Composable
internal fun GatewayEntry(open: (Destination) -> Unit) {
    Shortcut(Mark.SERVER, "飞牛网关", "业务线路与 Docker 容器  ·  只读", Tide, SoftSea) {
        open(Destination.GATEWAY)
    }
}

@Composable
internal fun GatewayDesk(settings: SettingsState, connect: () -> Unit) {
    val context = LocalContext.current
    val revision by ServiceProfile.bindingRevision.collectAsState()
    val link = remember(context, settings.pairing, settings.servicesReady, settings.localOnly, revision) {
        GatewayLink.from(context, settings)
    }
    val delivery = remember(link) { link?.let { GatewayLink.from(context, settings, delivery = true) } }
    GatewayPanel(link, connect, if (settings.pairing == null) GatewayIssue.UNVERIFIED else GatewayIssue.CONFIGURATION,
        delivery)
}

@Composable
internal fun GatewayPanel(
    source: GatewaySource?,
    connect: () -> Unit,
    missing: GatewayIssue = GatewayIssue.UNVERIFIED,
    delivery: GatewaySource? = null,
    elapsedRealtime: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (Part.DEVICES !in LocalParts.current) return
    val timing = remember(source) { GatewayTiming(elapsedRealtime) }
    if (!phase.isAtLeast(Lifecycle.State.STARTED)) return
    // Dropping the source also drops all names, filters, dialogs and in-flight work.
    key(source, missing, delivery) {
        if (source == null || delivery == null) GatewayPage(source, connect, missing, timing)
        else GatewayTabs(source, delivery, connect, missing, timing)
    }
}

@Composable
internal fun GatewayPage(
    source: GatewaySource?, connect: () -> Unit, missing: GatewayIssue, timing: GatewayTiming,
) {
    var response by remember { mutableStateOf<GatewayResult?>(if (source == null) missing else null) }
    var rejected by remember { mutableStateOf(false) }
    var request by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(source != null) }
    LaunchedEffect(request) {
        if (source != null) {
            val result = source.read()
            ensureActive()
            if (result == GatewayIssue.UNVERIFIED) timing.clear()
            rejected = result is GatewayStatus && !timing.accept(result)
            if (!rejected) response = result
            else if (response !is GatewayStatus) response = null
            loading = false
        }
    }
    val status = response as? GatewayStatus
    Column(Modifier.fillMaxSize().background(Paper)) {
        Box(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            Heading("飞牛网关", status?.let { "读取于 " + minuteTime(it.now) } ?: "按需读取 · 只读") {
                if (loading) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp), color = Tide, strokeWidth = 2.dp)
                } else if (source != null) {
                    Tool(Mark.REFRESH, "刷新网关状态", Color.White, Navy) {
                        loading = true
                        request++
                    }
                }
            }
        }
        val issue = response as? GatewayIssue
        when {
            issue != null -> GatewayError(issue, connect)
            status != null -> {
                if (rejected) Notice("收到较早的快照，保留上次记录。")
                GatewayReport(status, rejected, timing)
            }
            rejected -> Box(Modifier.padding(screenPadding)) {
                Notice("收到较早的快照，已忽略。请重新刷新。", true)
            }
            else -> Box(Modifier.padding(screenPadding)) { Notice("正在读取线路和容器快照…") }
        }
    }
}

@Composable
internal fun GatewayError(issue: GatewayIssue, connect: () -> Unit) {
    val (title, hint) = when (issue) {
        GatewayIssue.UNVERIFIED -> "手机尚未通过验证" to "请在账号设置中核对手机绑定和系统时间。"
        GatewayIssue.CONFIGURATION -> "服务配置待恢复" to "手机绑定已保留。连网后可在账号设置中重新读取原服务配置。"
        GatewayIssue.UNSUPPORTED -> "服务器尚未提供网关状态" to "原有设备监控仍可使用。请先更新服务器或启用网关状态接口。"
        GatewayIssue.DISABLED -> "网关状态暂未启用" to "请确认服务器已配置本机只读接口，服务就绪后点右上角刷新。"
        GatewayIssue.OFFLINE -> "暂时连不上网关" to "请检查网络和网关服务，恢复后点右上角刷新。"
        GatewayIssue.INVALID -> "无法确认这次读数" to "服务器返回的状态不完整或格式不支持。请检查服务版本后重试。"
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(screenPadding)) {
        PanelBox {
            Badge(Mark.SERVER, Lime, SoftBlue)
            Spacer(Modifier.height(14.dp))
            Strong(title, 19, lines = 3)
            Spacer(Modifier.height(6.dp))
            Small(hint, lines = 6)
            if (issue == GatewayIssue.UNVERIFIED || issue == GatewayIssue.CONFIGURATION) {
                Spacer(Modifier.height(12.dp))
                FilledTonalButton(onClick = connect) { Text("打开账号设置") }
            }
        }
    }
}

@Composable
private fun expiredAt(deadline: Long, elapsedRealtime: () -> Long): Boolean {
    // Check before the first frame after re-entry. Only schedule a local label change.
    var expired by remember(deadline) { mutableStateOf(false) }
    if (expired || elapsedRealtime() >= deadline) return true
    LaunchedEffect(deadline) {
        delay((deadline - elapsedRealtime()).coerceAtLeast(0L))
        expired = elapsedRealtime() >= deadline
    }
    return false
}

@Composable
private fun GatewayReport(status: GatewayStatus, rejected: Boolean, timing: GatewayTiming) {
    val snap = status.snapshot
    val stale = rejected || status.remainingSeconds == 0L || expiredAt(timing.snapshotUntil, timing.elapsedRealtime)
    val oldRoutes = rejected || expiredAt(timing.routesUntil, timing.elapsedRealtime)
    var allRoutes by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableIntStateOf(0) }
    var detail by remember(status) { mutableStateOf<GatewayContainer?>(null) }
    val matches = remember(snap, query, filter) {
        val needle = query.trim()
        snap?.containers.orEmpty().filter { row ->
            row.name.contains(needle, ignoreCase = true) && when (filter) {
                1 -> row.running
                2 -> row.warning
                3 -> !row.running
                else -> true
            }
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag("gateway-report"),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        item { GatewaySummary(status, stale, oldRoutes) }
        if (snap != null && (stale || snap.partial)) item {
            val notes = buildList {
                if (stale) add("快照已过期，以下为上次记录。")
                if (snap.partial) add("上报不完整，已收到 " + snap.containers.size + " / " + snap.total + " 个容器，统计仅含已上报项。")
            }
            Notice(notes.joinToString(""), true)
        }
        item { RouteList(status, oldRoutes, allRoutes) { allRoutes = !allRoutes } }
        if (snap == null) {
            item { Notice("尚无容器快照。请确认飞牛采集器已启动并完成首次上报。") }
        } else if (snap.containers.isEmpty()) {
            item { Notice(if (snap.partial) "本次没有可显示的容器记录。" else "本次采集未发现容器。") }
        } else {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Strong("容器", 19)
                    Small(matches.size.toString() + " / " + snap.containers.size, modifier = Modifier.weight(1f))
                    Tool(if (search) Mark.CLOSE else Mark.SEARCH, if (search) "关闭容器搜索" else "搜索容器") {
                        search = !search
                        query = ""
                    }
                }
                if (search) {
                    OutlinedTextField(query, { query = it.take(128) }, singleLine = true,
                        label = { Text("容器名称") }, shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().testTag("gateway-query"))
                }
                Spacer(Modifier.height(8.dp))
                Options(listOf("全部", "运行中", "需关注", "未运行"), filter) { filter = it }
            }
            if (matches.isEmpty()) item { Notice("没有匹配的容器，请调整名称或筛选条件。") }
            items(matches) { row -> ContainerRow(row) { detail = row } }
        }
    }
    detail?.let { ContainerDetails(it, stale) { detail = null } }
}

@Composable
private fun GatewaySummary(status: GatewayStatus, stale: Boolean, oldRoutes: Boolean) {
    val snapshot = status.snapshot
    val paths = status.routes
    val online = paths.count { it.online }
    val connected = !oldRoutes && status.current != null && (!stale || snapshot == null)
    val color = if (connected) Foam else Apricot
    val state = when {
        oldRoutes -> "上次记录"
        online == 0 -> "线路离线"
        status.current == null -> "未选中线路"
        stale && snapshot != null -> "快照过期"
        else -> "已连接"
    }
    PanelBox(color = Navy, pad = 17) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Strong(status.name, 21, Color.White, Modifier.weight(1f), lines = 2)
            Dot(color)
            Small(state, color)
        }
        Spacer(Modifier.height(4.dp))
        val at = snapshot?.let { "采集于 " + minuteTime(it.capturedAt) } ?: "等待首次采集"
        Small(at + "   ·   " + online + " / " + paths.size + (if (oldRoutes) " 条上次在线" else " 条线路在线"), Cloud, lines = 3)
        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = Color.White.copy(alpha = .15f))
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth()) {
            @Composable fun Metric(title: String, count: Int?, color: Color, modifier: Modifier) {
                Column(modifier) {
                    Small(title, Cloud)
                    Strong(count?.toString() ?: "—", 25, color)
                }
            }
            Metric("已上报", snapshot?.containers?.size, Color.White, Modifier.weight(1f))
            Metric("运行中", snapshot?.containers?.count { it.running }, Foam, Modifier.weight(1f))
            Metric("需关注", snapshot?.containers?.count { it.warning }, Apricot, Modifier.weight(1f))
        }
    }
}

@Composable
private fun RouteList(status: GatewayStatus, old: Boolean, expanded: Boolean, toggle: () -> Unit) {
    val mode = when (status.mode) {
        "latency" -> "延迟优先"
        "speed" -> "速度优先"
        "stable" -> "稳定优先"
        "manual" -> "手动指定"
        else -> "自动选路"
    }
    val routes = remember(status) { status.routes.sortedByDescending { it == status.current } }
    PanelBox(pad = 15) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Strong("设备快照线路", 17, modifier = Modifier.weight(1f))
            Tag(mode)
        }
        for ((index, route) in routes.withIndex()) {
            if (index >= 3 && !expanded) break
            if (index != 0) HorizontalDivider(Modifier.padding(top = 10.dp), color = Line)
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                val chosen = route == status.current
                val tint = if (old) Quiet else if (route.online) Tide else Copper
                Dot(tint)
                Column(Modifier.weight(1f)) {
                    Strong(route.name + if (route.local) " · 局域网" else "", 15, lines = 2)
                    val info = if (route.online) {
                        val rtt = if (route.rttMs == 0L) "延迟未知" else route.rttMs.toString() + " ms"
                        rtt + "  ·  丢包 " + percentText(route.lossPercent)
                    } else if (route.lastSeen == 0L) "尚未连通" else "上次连通 " + minuteTime(route.lastSeen)
                    Small(info, lines = 3)
                }
                when {
                    chosen -> Tag(if (old) "上次选用" else "当前", Tide, SoftSea)
                    route.online -> Small(if (old) "上次在线" else "在线", tint)
                    else -> Small(if (old) "上次离线" else "离线", tint)
                }
            }
        }
        if (routes.size > 3) TextButton(onClick = toggle, modifier = Modifier.fillMaxWidth()) {
            Text(if (expanded) "收起线路" else "查看全部 " + routes.size + " 条线路")
        }
    }
}

private fun percentText(value: Double?): String = when {
    value == null -> "—"
    value > 0.0 && value < 0.1 -> "<0.1%"
    else -> String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0") + "%"
}

private fun byteText(bytes: ULong?): String {
    if (bytes == null) return "—"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0") + " " + units[unit]
}

private fun GatewayContainer.description(): String {
    val stateText = when (state) {
        "running" -> "运行中"
        "created" -> "已创建"
        "restarting" -> "重启中"
        "removing" -> "移除中"
        "paused" -> "已暂停"
        "exited" -> "已退出"
        "dead" -> "异常停止"
        else -> "状态未知"
    }
    return stateText + when (health) {
        "unhealthy" -> " · 不健康"
        "healthy" -> " · 健康"
        "starting" -> " · 检查中"
        "unknown" -> " · 健康未知"
        else -> ""
    }
}

@Composable
private fun ContainerRow(row: GatewayContainer, click: () -> Unit) {
    val color = if (row.warning) Copper else if (row.running) Tide else Quiet
    PanelBox(pad = 14, click = click) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Badge(if (row.warning) Mark.ALERT else Mark.GRID, color,
                if (row.warning) SoftOrange else if (row.running) SoftSea else Paper, 36.dp)
            Column(Modifier.weight(1f)) {
                Strong(row.name, 16, lines = 2)
                Small(row.description(), color, lines = 2)
            }
            Glyph(Mark.NEXT, Quiet, 15.dp)
        }
        Spacer(Modifier.height(9.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Small("CPU  " + percentText(row.cpu), Print, Modifier.weight(1f))
            Small("内存  " + byteText(row.memory), Print, Modifier.weight(1.2f))
        }
    }
}

@Composable
private fun ContainerDetails(row: GatewayContainer, stale: Boolean, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Strong(row.name, 19, lines = 6) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (stale) Notice("快照已过期，以下为上次记录。", true)
                Strong(row.description(), 16, if (row.warning) Copper else Print, lines = 2)
                HorizontalDivider(color = Line)
                val rows = listOf(
                    "启动时间" to minuteTime(row.startedAt),
                    "重启次数" to (row.restarts?.toString() ?: "—"),
                    "CPU" to percentText(row.cpu),
                    "内存占用" to byteText(row.memory),
                    "内存上限" to byteText(row.memoryLimit),
                    "累计接收" to byteText(row.rx),
                    "累计发送" to byteText(row.tx),
                )
                for ((label, value) in rows) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Small(label, modifier = Modifier.weight(1f))
                        Strong(value, 14, modifier = Modifier.weight(1.4f), lines = 3)
                    }
                }
                Small("流量从容器启动时累计。多核 CPU 可超过 100%。横线表示未上报。", lines = 5)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("关闭详情") } },
    )
}
