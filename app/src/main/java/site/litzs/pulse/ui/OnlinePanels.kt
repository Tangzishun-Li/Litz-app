package site.litzs.pulse.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*

/** Scope the open panel to this tools page and binding, not to a recycled LazyColumn item. */
@Composable
internal fun rememberOnlinePanel(
    settings: SettingsState, visible: Boolean, connect: () -> Unit,
): (OnlinePanel) -> Unit {
    val context = LocalContext.current
    val binding by ServiceProfile.bindingRevision.collectAsState()
    val device by Part.deviceRevision.collectAsState()
    val selection = remember(visible, binding, device, settings.pairing, settings.localOnly,
        settings.servicesReady, settings.fleetAuthEpoch) { mutableStateOf<OnlinePanel?>(null) }
    selection.value?.let { panel ->
        val close = { selection.value = null }
        val source = remember(selection, panel) { OnlinePanelLink.from(context, settings, panel) }
        val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
        if (visible && phase.isAtLeast(Lifecycle.State.STARTED)) {
            ReturnDialog(close, DialogProperties(usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn)) {
                PanelSystemBars(lightTop = true)
                OnlinePanelPage(panel, source, close) { close(); connect() }
            }
        }
    }
    return { selected -> if (visible) selection.value = selected }
}

@Composable
internal fun OnlinePanelPage(
    panel: OnlinePanel, source: OnlinePanelSource?, back: () -> Unit, connect: () -> Unit,
) {
    if (Part.DEVICES !in LocalParts.current) return
    key(panel, source) {
        var request by remember { mutableIntStateOf(0) }
        var result by remember(request) {
            mutableStateOf<OnlinePanelResult?>(if (source == null) PanelIssue.PAIRING else null)
        }
        LaunchedEffect(request) {
            if (source != null) {
                val value = source.read()
                ensureActive()
                result = value
            }
        }
        val report = result
        Column(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()
            .testTag("online-" + panel.route), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(back) { Glyph(Mark.BACK, Navy, 22.dp, "返回工具组") }
                Strong(panel.title, 22, Navy, Modifier.weight(1f), lines = 2)
                if (source != null && report != null) {
                    IconButton({ request++ }) { Glyph(Mark.REFRESH, Tide, 22.dp, "刷新面板") }
                }
            }
            if (report == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Tide, strokeWidth = 3.dp)
                }
            } else LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize(),
                contentPadding = screenPadding, verticalArrangement = Arrangement.spacedBy(13.dp)) {
                when (report) {
                    is PanelIssue -> item { PanelError(report, { request++ }, connect) }
                    is FleetReport -> {
                        item {
                            val count = report.servers.count { it.online }
                            ReportTitle("服务器监控", "$count / ${report.servers.size} 在线", report.at)
                        }
                        if (report.servers.isEmpty()) item { PanelBox { Text("暂无已接入的服务器", color = Quiet) } }
                        items(report.servers, key = { it.id }) { server -> ServerCard(server) }
                    }
                    is LoganReport -> {
                        item {
                            val recent = report.at?.let { report.now - it in 0..30 } == true
                            ReportTitle("飞牛概览", if (recent) "已采样" else "等待读数", report.at)
                        }
                        item { NasResources(report) }
                        if (report.disks.isNotEmpty()) item { Storage(report.disks) }
                        item { Containers(report.docker, report.now) }
                        if (source != null) item { OriginalSite(source) { result = it } }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportTitle(title: String, status: String, at: Long?) {
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Strong(title, 26, Navy, lines = Int.MAX_VALUE)
        Text(listOfNotNull(status, at?.let { minuteTime(it) }).joinToString("   ·   "),
            color = Quiet, fontSize = 15.sp)
    }
}

@Composable
private fun PanelError(issue: PanelIssue, retry: () -> Unit, connect: () -> Unit) {
    val text = when (issue) {
        PanelIssue.PAIRING -> "先连接已授权的 Litz 设备"
        PanelIssue.ACCESS -> "当前设备未获得面板授权"
        PanelIssue.UNCONFIGURED -> "服务端尚未启用此面板"
        PanelIssue.UNREACHABLE -> "监控服务暂时不可用"
        PanelIssue.INVALID -> "未能读取面板数据"
        PanelIssue.TUNNEL -> "请先连接 Tailscale"
        PanelIssue.DEVICE_DENIED -> "这台手机不在 LoganOS 授权列表中"
        PanelIssue.NAS_UNREACHABLE -> "暂时无法连接飞牛，请检查 Tailscale"
    }
    PanelBox {
        Badge(Mark.ALERT, Copper, SoftOrange)
        Spacer(Modifier.height(14.dp))
        Strong(text, 18, lines = Int.MAX_VALUE)
        Spacer(Modifier.height(8.dp))
        if (issue == PanelIssue.PAIRING || issue == PanelIssue.ACCESS)
            TextButton(connect) { Text("查看设备连接", color = Tide) }
        if (issue != PanelIssue.PAIRING) TextButton(retry) { Text("重试", color = Tide) }
    }
}

@Composable
private fun ServerCard(server: FleetServer) {
    val online = server.online
    PanelBox(Modifier.testTag("online-server-card")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Strong(server.name, 19, Navy, Modifier.weight(1f), lines = Int.MAX_VALUE)
            val tint = if (online) Tide else Quiet
            Dot(tint)
            Strong(if (online) "在线" else if (server.lastSeen == null) "待接入" else "离线", 14, tint)
        }
        server.os?.let { Text(it, color = Quiet, fontSize = 14.sp) }
        if (server.lastSeen != null) {
            val prefix = if (online) "采样" else "上次在线"
            Text(prefix + " " + minuteTime(server.lastSeen), color = Quiet, fontSize = 14.sp)
        }
        if (online) {
            val memory = ratio(server.memoryUsed, server.memoryTotal)
            val storage = ratio(server.diskUsed, server.diskTotal)
            Meters(listOf(Meter("CPU", server.cpu, Tide), Meter("内存", memory, Lime),
                Meter("磁盘", storage, Plum)))
            if (server.memoryUsed != null || server.memoryTotal != null)
                Detail("内存", capacity(server.memoryUsed, server.memoryTotal))
            if (server.diskUsed != null || server.diskTotal != null)
                Detail("磁盘", capacity(server.diskUsed, server.diskTotal))
            NetworkAndUptime(server.received, server.sent, server.uptime)
        }
    }
}

@Composable
private fun NasResources(report: LoganReport) {
    PanelBox {
        Strong("主机负载", 18)
        Meters(listOf(Meter("CPU", report.cpu, Tide), Meter("内存", report.memory, Lime),
            Meter("温度", report.temperature, Copper, temperature = true)))
        Detail("内存", capacity(report.ramUsed, report.ramTotal))
        NetworkAndUptime(report.received, report.sent, report.uptime)
    }
}

@Composable
private fun Storage(disks: List<LoganDisk>) {
    PanelBox {
        Strong("存储", 18)
        disks.forEach { disk ->
            Spacer(Modifier.height(10.dp))
            Detail(disk.label + if (disk.readOnly) " · 只读" else "",
                if (disk.mounted) capacity(disk.used, disk.total) else "未挂载")
            if (disk.mounted) ratio(disk.used, disk.total)?.let { UsageBar(it, Lime) }
        }
    }
}

@Composable
private fun Containers(docker: LoganContainers?, now: Long) {
    PanelBox {
        Strong("容器", 18)
        Spacer(Modifier.height(8.dp))
        if (docker == null) Text("暂无快照", color = Quiet)
        else {
            val flags = listOfNotNull(minuteTime(docker.at), "部分数据".takeIf { docker.partial },
                "快照已过期".takeIf { now - docker.at !in 0..90 })
            Text(flags.joinToString(" · "), color = Quiet, fontSize = 14.sp)
            Detail("运行中", "${docker.running} / ${docker.total}")
            Detail("异常", docker.alerts.toString(), if (docker.alerts > 0) Copper else Tide)
        }
    }
}

private class Meter(val label: String, val reading: Double?, val color: Color, val temperature: Boolean = false)

@Composable
private fun Meters(metrics: List<Meter>) {
    Spacer(Modifier.height(16.dp))
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth / LocalDensity.current.fontScale < 258.dp
        @Composable fun Tile(metric: Meter, modifier: Modifier) {
            val text = metric.reading?.let { decimal(it) + if (metric.temperature) " °C" else "%" } ?: "—"
            Column(modifier) {
                if (narrow) Detail(metric.label, text)
                else {
                    Text(metric.label, color = Quiet, fontSize = 14.sp)
                    Strong(text, 19, Navy, lines = Int.MAX_VALUE)
                }
                if (!metric.temperature && metric.reading != null) UsageBar(metric.reading, metric.color)
            }
        }
        if (narrow) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            metrics.forEach { Tile(it, Modifier.fillMaxWidth()) }
        } else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            metrics.forEach { Tile(it, Modifier.weight(1f)) }
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 15.dp), color = Line)
}

@Composable
private fun UsageBar(percent: Double, color: Color) {
    Box(Modifier.fillMaxWidth().padding(top = 5.dp).height(5.dp).background(Paper, CircleShape)) {
        Box(Modifier.fillMaxWidth((percent / 100).coerceIn(0.0, 1.0).toFloat())
            .fillMaxHeight().background(if (percent >= 90.0) Copper else color, CircleShape))
    }
}

@Composable
private fun NetworkAndUptime(received: Double?, sent: Double?, seconds: Long?) {
    Detail("下载 / 上传", speed(received) + "  /  " + speed(sent))
    if (seconds != null) Detail("运行时间", when {
        seconds >= 86400 -> "${seconds / 86400} 天 ${seconds / 3600 % 24} 小时"
        seconds >= 3600 -> "${seconds / 3600} 小时 ${seconds / 60 % 60} 分钟"
        seconds >= 60 -> "${seconds / 60} 分钟"
        else -> "$seconds 秒"
    })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Detail(label: String, text: String, color: Color = Navy) {
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.padding(end = 10.dp), color = Quiet, fontSize = 14.sp)
        Text(text, color = color, fontSize = 14.sp)
    }
}

private fun ratio(used: Long?, total: Long?) =
    if (used != null && total != null && total > 0 && used <= total) used.toDouble() / total * 100 else null

private fun decimal(number: Double) = if (kotlin.math.abs(number) >= 1_000_000.0)
    String.format(Locale.ROOT, "%.1e", number)
else String.format(Locale.ROOT, "%.1f", number).removeSuffix(".0")
private fun capacity(used: Long?, total: Long?) = size(used?.toDouble()) + " / " + size(total?.toDouble())
private fun speed(rate: Double?) = if (rate == null) "—" else size(rate) + "/s"
private fun size(bytes: Double?): String {
    var amount = bytes ?: return "—"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    var unit = 0
    while (amount >= 1024.0 && unit < units.lastIndex) {
        amount /= 1024.0
        unit++
    }
    return decimal(amount) + " " + units[unit]
}

@Composable
private fun OriginalSite(source: OnlinePanelSource, onIssue: (PanelIssue) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    OutlinedButton({
        busy = true
        error = null
        scope.launch {
            try {
                val origin = source.website()
                currentCoroutineContext().ensureActive()
                if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
                if (origin is PanelIssue) {
                    onIssue(origin)
                    return@launch
                }
                if (origin !is LoganOrigin || !source.canLaunch(origin)) {
                    onIssue(PanelIssue.TUNNEL)
                    return@launch
                }
                // Standard Custom Tabs intent. Browser receives only the validated root URL.
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(origin.root))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
                    .addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                error = "没有可用的浏览器"
            } catch (_: SecurityException) {
                error = "系统未允许打开浏览器"
            } finally {
                busy = false
            }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) {
        Text(if (busy) "正在连接…" else "打开 LoganOS 原站", color = Tide)
    }
    error?.let { Text(it, color = Copper) }
}
