package site.litzs.pulse.ui

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.ops.NasDeviceRow
import site.litzs.pulse.ops.OpsDeviceInline
import site.litzs.pulse.ops.OpsDeviceSection
import site.litzs.pulse.ops.OpsShortcut
import site.litzs.pulse.widget.*

internal data class HostView(
    val d: Device,
    val settings: SettingsState,
    // Server-referenced second: fleet.now plus local elapsed, never device wall time.
    val now: Long,
    val stale: Boolean = false,
) {
    val pc = d.node == "pc"
    val entry = settings.fleet?.linked?.get(d.node)
    val options = settings.nodeOptions[d.node] ?: NodeOptions()
    val host = settings.fleet?.nodes?.get(d.node)
    val reading = settings.savedPcMetrics.takeIf { pc && (host == null || host.seen == it?.at) }
    val at = host?.seen?.takeIf { it > 0L } ?: reading?.at
    val cpu = host?.takeIf { it.cpuKnown }?.cpu ?: reading?.cpu
    val ram = host?.takeIf { it.memoryKnown }?.memory ?: reading?.memoryPercent?.toDouble()
    val disk = host?.takeIf { it.diskKnown }?.disk
    val clockKnown = settings.fleet?.let { it.now > 0L } ?: false
    val declaredOffline =
        host?.freshness(0L) == Freshness.Offline
    val hostStatus =
        if (pc) {
            when (settings.desktopRoute?.freshness(now)) {
                RouteFreshness.Online -> Freshness.Valid
                RouteFreshness.Offline -> Freshness.Offline
                RouteFreshness.Stale -> Freshness.Stale
                RouteFreshness.Missing, null -> Freshness.Missing
            }
        } else if (!clockKnown) {
            if (declaredOffline) Freshness.Offline else Freshness.Missing
        } else {
            host?.freshness(now) ?: Freshness.Missing
        }
    val sourceMissing =
        hostStatus != Freshness.Offline && settings.fleet?.sourceMissing(d.node) == true
    val live = !stale && hostStatus == Freshness.Valid && !sourceMissing
    val warnings = if (live) host?.issues(options).orEmpty() else emptyList()
    val state =
        when {
            entry?.pending == true -> if (now < entry.expires) "待配对" else "已过期"
            hostStatus == Freshness.Offline -> "已离线"
            sourceMissing -> "服务暂不可用"
            pc ->
                when {
                    stale && hostStatus == Freshness.Valid -> "上次记录"
                    hostStatus == Freshness.Valid -> "在线 · 按需"
                    hostStatus == Freshness.Stale -> "采样已过期"
                    host == null && reading == null -> "按需采样"
                    stale -> "上次记录"
                    else -> "按需采样"
                }
            host == null -> "待上报"
            stale -> "上次记录"
            hostStatus == Freshness.Valid -> if (warnings.isNotEmpty()) "负载偏高" else "在线"
            hostStatus == Freshness.Stale -> "采样已过期"
            hostStatus == Freshness.Missing ->
                if (at == null || at <= 0L) "缺少采样时间" else "缺少有效读数"
            else -> "待确认"
        }
    val sampleLabel =
        when {
            at == null || at <= 0L -> "采样时间未知"
            hostStatus == Freshness.Missing -> "采样于 " + minuteTime(at)
            hostStatus == Freshness.Stale || stale -> "上次 " + minuteTime(at)
            else -> minuteTime(at)
        }
    val tint =
        when {
            warnings.isNotEmpty() -> Copper
            hostStatus == Freshness.Offline -> Copper
            live -> Tide
            else -> Quiet
        }
    val system =
        when (d.node) {
            "pc" -> "Windows"
            "windows" -> "Windows VPS"
            "linux",
            "seoul" -> "Ubuntu"
            else -> d.group
    }
}

/**
 * Ages a fleet snapshot with the local monotonic clock while keeping all
 * server sample comparisons on the fleet's own server time. Prefer the
 * snapshot receipt shared with the widget, including after navigation.
 */
@Composable
internal fun rememberFleetClock(fleet: Fleet?, ui: PulseUi): FleetClock {
    if (fleet == null || Part.DEVICES !in LocalParts.current)
        return FleetClock(0L, 0L, hasReceipt = false)
    val sample = fleet
    val owner = LocalLifecycleOwner.current
    val failed by FleetWrites.failedReceipt.collectAsState()
    val fallback = remember(sample.now) { android.os.SystemClock.elapsedRealtime() }
    val receipt = ui.fleetReceivedElapsed.takeIf { it > 0L } ?: fallback
    var elapsed by remember(sample.now, sample.receivedElapsed, receipt) {
        mutableLongStateOf(android.os.SystemClock.elapsedRealtime())
    }
    LaunchedEffect(owner, sample, receipt, ui.fresh, ui.fleetError, failed) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                elapsed = android.os.SystemClock.elapsedRealtime()
                val clock = sample.receiptClock(elapsed, receipt, failed)
                val untilDay = clock.secondsToBeijingMidnight() ?: break
                val ticking = ui.fresh && ui.fleetError == null && !clock.expired
                val base = sample.receivedElapsed.takeIf { it > 0L } ?: receipt
                val fraction = (elapsed - base).coerceAtLeast(0L) % 1000L
                // The stale/offline page still has a separate natural-day boundary.
                kotlinx.coroutines.delay((if (ticking) 1L else untilDay) * 1000L - fraction)
            }
        }
    }
    return sample.receiptClock(elapsed, receipt, failed)
}

internal fun monitorPercent(value: Double): String =
    String.format(java.util.Locale.ROOT, "%.1f", value).removeSuffix(".0") + "%"

@Composable
private fun MiniMetric(title: String, v: Double?, tint: Color, modifier: Modifier) {
    Column(modifier) {
        Small(title)
        Strong(v?.let(::monitorPercent) ?: "—", 17, lines = 2)
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(Line)) {
            if (v != null) {
                Box(
                    Modifier.fillMaxWidth((v / 100).toFloat().coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(tint, CircleShape)
                )
            }
        }
    }
}

@Composable
private fun ServerCard(row: HostView, click: () -> Unit) {
    val n = row.host
    PanelBox(pad = 16, click = click) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Badge(
                if (row.pc) Mark.PC else Mark.SERVER,
                if (row.pc) Plum else Lime,
                if (row.pc) SoftPlum else SoftBlue,
                42.dp,
            )
            Column(Modifier.weight(1f)) {
                Strong(row.d.title, 17)
                Small(row.system + "   ·   " + row.sampleLabel, lines = 1)
            }
            Dot(row.tint)
            Small(row.state, row.tint)
            Glyph(Mark.NEXT, Quiet, 14.dp)
        }
        Spacer(Modifier.height(13.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MiniMetric(
                "CPU",
                row.cpu,
                if ((row.cpu ?: 0.0) >= row.options.cpuLimit) Copper else Lime,
                Modifier.weight(1f),
            )
            MiniMetric(
                "内存",
                row.ram,
                if ((row.ram ?: 0.0) >= row.options.memoryLimit) Copper else Tide,
                Modifier.weight(1f),
            )
            if (!row.pc)
                MiniMetric(
                    "磁盘",
                    row.disk,
                    if ((row.disk ?: 0.0) >= row.options.diskLimit) Copper else Plum,
                    Modifier.weight(1f),
                )
            if (!n?.history.isNullOrEmpty())
                Column(Modifier.weight(1.5f)) {
                    Small("CPU 趋势")
                    Spark(n!!.history, Lime, Modifier.fillMaxWidth().height(35.dp))
                }
        }
        if (n != null) {
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = Line)
            Spacer(Modifier.height(10.dp))
            val resources =
                buildList {
                    if (n.coresKnown) add(n.cores.toString() + " 核")
                    if (n.memoryGbKnown) add("%.1f".format(n.memoryGb) + " GiB")
                }.joinToString("  ·  ")
            val traffic =
                buildList {
                    if (n.rxKnown) add("下行 " + formatTraffic(n.rx))
                    if (n.txKnown) add("上行 " + formatTraffic(n.tx))
                }.joinToString("    ")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Small(
                    resources.ifBlank { "资源信息未提供" },
                    modifier = Modifier.weight(1f),
                )
                Small(traffic.ifBlank { "速率未提供" }, modifier = Modifier.weight(1.5f), lines = 4)
            }
        }
        OpsDeviceInline(row.d.node)
    }
}

@Composable
internal fun Monitors(
    s: SettingsState,
    ui: PulseUi,
    open: (Destination) -> Unit,
    refresh: suspend () -> Unit,
    detail: (String) -> Unit,
) {
    if(s.localOnly){
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(screenPadding),
            verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Heading("设备总览","添加第一台主机"){}
            PairingBanner{open(Destination.CONNECTION)}
            NasDeviceRow(open)
            GatewayEntry(open)
            Shortcut(Mark.SERVER,"自托管服务","在自己的 VPS 上部署 Litz，生成手机配对码"){open(Destination.CONNECTION)}
            Notice("绑定后，在设备管理中添加 Windows 或 Linux 采集器。离线时仍可查看最后一次读数。")
            ProjectGuideLink()
        }
        return
    }
    val context = LocalContext.current
    val jobs = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val revision by RefreshPlan.changed.collectAsState()
    val rule = remember(context,revision) { RefreshPlan.DEVICES.clock(context) }
    val sample = s.fleet?.now
    val clock = rememberFleetClock(s.fleet, ui)
    val stale = ui.fleetError != null || !ui.fresh || s.fleet == null || clock.expired
    val hosts = Device.visible(s).map { HostView(it, s, clock.reference, stale) }
    var position by rememberSaveable { mutableIntStateOf(0) }
    var order by rememberSaveable { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var group by rememberSaveable { mutableStateOf("") }
    var sorting by remember { mutableStateOf(false) }
    val sorts = listOf("置顶优先", "CPU 从高到低", "内存从高到低", "磁盘从高到低", "最近上报")
    val groups = hosts.map { it.d.group }.distinct()
    val results =
        hosts
            .filter {
                (!search ||
                    (it.d.title + " " + it.system + " " + it.d.group).contains(
                        query.trim(),
                        true,
                    )) &&
                    when (position) {
                        1 -> it.live
                        2 -> it.hostStatus != Freshness.Offline && !it.live
                        3 -> it.hostStatus == Freshness.Offline
                        4 -> it.warnings.isNotEmpty()
                        else -> true
                    } &&
                    (group.isBlank() || group !in groups || it.d.group == group)
            }
            .let { rows ->
                when (order) {
                    1 -> rows.sortedByDescending { it.cpu }
                    2 -> rows.sortedByDescending { it.ram }
                    3 -> rows.sortedByDescending { it.host?.disk }
                    4 -> rows.sortedByDescending { it.at }
                    else -> rows
                }
            }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Heading("设备总览", rule.caption() + "  ·  " + minuteTime(sample)) {
                Tool(Mark.SEARCH, "查找设备") { search = !search }
                Tool(Mark.SETTINGS, "管理设备", Color.White, Navy) { open(Destination.MANAGE) }
            }
        }
        if (search)
            item {
                OutlinedTextField(
                    query,
                    { query = it },
                    label = { Text("名称、系统、分组") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(17.dp),
                )
            }
        if (s.pairing != null && !s.servicesReady) item {
            Notice("已保留手机绑定。连网后会自动恢复服务配置，也可以在连接设置中重试。")
        } else if (ui.fleetError != null) {
            item {
                Notice(
                    ui.fleetError +
                        if (s.fleet == null) "，暂无缓存读数。" else "，显示已缓存的数据。缓存已过期。",
                    true,
                )
            }
        } else if (s.fleet != null && s.fleet.now <= 0L) {
            item { Notice("服务未提供采样时间，设备状态未知；保留已有记录。", true) }
        } else if (s.fleet?.partial == true) {
            item { Notice("部分服务暂无法连接，保留可用主机的读数；未确认主机不标为离线。", true) }
        }
        item {
            PanelBox(color = Navy, pad = 17) {
                Row {
                    val pending =
                        hosts.count {
                            it.hostStatus != Freshness.Offline && !it.live
                        }
                    listOf(
                            "已显示" to hosts.size,
                            "在线" to hosts.count { it.live },
                            "待确认" to pending,
                            "已离线" to hosts.count { it.hostStatus == Freshness.Offline },
                            "负载偏高" to hosts.count { it.warnings.isNotEmpty() },
                        )
                        .forEachIndexed { i, v ->
                            Column(
                                Modifier.weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (position == i) Color.White.copy(alpha = .10f)
                                        else Color.Transparent
                                    )
                                    .clickable { position = i }
                                    .padding(horizontal = 7.dp, vertical = 8.dp)
                            ) {
                                Small(v.first, Cloud, lines = 1)
                                Strong(
                                    if (stale && i in 1..2) "—" else v.second.toString(),
                                    29,
                                    listOf(Color.White, Foam, Apricot, Lilac, SoftOrange)[i],
                                )
                            }
                        }
                }
                val online = hosts.filter { it.live && !it.pc }
                fun total(read: (NodeSample) -> Double?): String {
                    val rates = online.mapNotNull { it.host?.let(read) }
                    return if (rates.isEmpty() || rates.size != online.size) "未知"
                    else formatTraffic(rates.sum())
                }
                val up = total { sample -> sample.tx.takeIf { sample.txKnown } }
                val down = total { sample -> sample.rx.takeIf { sample.rxKnown } }
                Spacer(Modifier.height(13.dp))
                HorizontalDivider(color = Color.White.copy(alpha = .15f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Small(if (stale) "网络速率待更新" else "总下行  " + down, Foam,
                        modifier = Modifier.weight(1f), lines = 2)
                    Small(if (stale) minuteTime(sample) else "总上行  " + up, Lilac,
                        modifier = Modifier.weight(1f), lines = 2)
                    IconButton({
                        if (!refreshing) {
                            refreshing = true
                            jobs.launch {
                                try { refresh() } finally { refreshing = false }
                            }
                        }
                    }, enabled = !refreshing) {
                        if (refreshing) CircularProgressIndicator(Modifier.size(19.dp),color=Foam,strokeWidth=2.dp)
                        else Glyph(Mark.REFRESH,Ink,20.dp,"刷新设备读数")
                    }
                }
            }
        }
        if (!search) {
            item { NasDeviceRow(open) }
            item { GatewayEntry(open) }
        }
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.weight(1f)) {
                    Options(listOf("全部") + groups, (groups.indexOf(group) + 1).coerceAtLeast(0)) {
                        group = groups.getOrNull(it - 1) ?: ""
                    }
                }
                Box {
                    Tool(Mark.SORT, "设备排序") { sorting = true }
                    DropdownMenu(expanded = sorting, onDismissRequest = { sorting = false }) {
                        sorts.forEachIndexed { i, label ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    order = i
                                    sorting = false
                                },
                                trailingIcon = { if (order == i) Glyph(Mark.DONE, Lime, 18.dp) },
                            )
                        }
                    }
                }
            }
        }
        items(results, key = { it.d.node }) { row -> ServerCard(row) { detail(row.d.node) } }
        if (results.isEmpty())
            item { Notice(if (hosts.isEmpty()) "还没有显示设备，可以在管理中添加或恢复。" else "没有匹配的设备，试试点选全部。") }
        item { Shortcut(Mark.ADD, "添加或管理设备", "新设备配对、分组、置顶与隐藏") { open(Destination.MANAGE) } }
        if (!search) item { OpsShortcut(open) }
    }
}

@Composable
internal fun PairCodeView(code: LinkCode, title: String, instructions: String, close: () -> Unit) {
    val clipboardContext = LocalContext.current
    val act = clipboardContext as? android.app.Activity
    DisposableEffect(Unit) {
        val mask = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val was = ((act?.window?.attributes?.flags ?: 0) and mask) != 0
        act?.window?.addFlags(mask)
        onDispose { if (!was) act?.window?.clearFlags(mask) }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Strong(title, 20) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    code.code.chunked(4).joinToString(" "),
                    fontFamily = FontFamily.Monospace,
                    color = Lime,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                )
                FilledTonalButton(
                    onClick = {
                        copySensitive(clipboardContext, "一次性配对码", code.code)
                        if (Build.VERSION.SDK_INT < 33)
                            Toast.makeText(clipboardContext, "已复制", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("复制配对码")
                }
                Small("仅可使用一次，" + minuteTime(code.expires) + " 前有效。请勿分享。")
                Text(instructions, color = Print)
                val server = ServiceProfile.routes.edge.removeSuffix("/pulse-edge")
                if (server.isNotBlank()) {
                    Small("采集器的服务器地址")
                    androidx.compose.foundation.text.selection.SelectionContainer { Text(server, color = Print) }
                    TextButton(onClick = { copySensitive(clipboardContext, "服务器地址", server) }) {
                        Text("复制地址")
                    }
                }
                ProjectGuideLink()
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("完成") } },
        properties =
            androidx.compose.ui.window.DialogProperties(
                securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn
            ),
    )
}

@Composable
private fun NodeEdit(d: Device, s: SettingsState, close: () -> Unit, save: (NodeOptions) -> Unit) {
    val opt = s.nodeOptions[d.node] ?: NodeOptions()
    var label by remember { mutableStateOf(d.title) }
    var group by remember { mutableStateOf(d.group) }
    var cpu by remember { mutableFloatStateOf(opt.cpuLimit.toFloat()) }
    var ram by remember { mutableFloatStateOf(opt.memoryLimit.toFloat()) }
    var disk by remember { mutableFloatStateOf(opt.diskLimit.toFloat()) }
    AlertDialog(
        onDismissRequest = close,
        title = { Strong("编辑设备", 20) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    label,
                    { label = it.take(24) },
                    label = { Text("名称") },
                    singleLine = true,
                )
                OutlinedTextField(
                    group,
                    { group = it.take(16) },
                    label = { Text("分组") },
                    singleLine = true,
                )
                if (d.node != "pc") {
                    Small("负载提醒阈值")
                    listOf("CPU" to cpu, "内存" to ram, "磁盘" to disk).forEachIndexed { i, v ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Small(v.first, Print, Modifier.width(36.dp))
                            Slider(
                                v.second,
                                {
                                    when (i) {
                                        0 -> cpu = it
                                        1 -> ram = it
                                        else -> disk = it
                                    }
                                },
                                Modifier.weight(1f),
                                valueRange = 40f..100f,
                                steps = 11,
                            )
                            Small(
                                v.second.roundToInt().toString() + "%",
                                Print,
                                Modifier.width(38.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = label.isNotBlank(),
                onClick = {
                    save(
                        opt.copy(
                            label = label.trim(),
                            group = group.trim(),
                            cpuLimit = cpu.roundToInt(),
                            memoryLimit = ram.roundToInt(),
                            diskLimit = disk.roundToInt(),
                        )
                    )
                },
            ) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
internal fun ManageDevices(s: SettingsState, connect: () -> Unit = {}, reload: () -> Unit) =
    ManageDevices(s, connect, PulseUi(fresh = true), reload)

@Composable
internal fun ManageDevices(s: SettingsState, connect: () -> Unit, ui: PulseUi, reload: () -> Unit) {
    val clock = rememberFleetClock(s.fleet, ui)
    if(s.localOnly){
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(screenPadding),
            verticalArrangement=Arrangement.spacedBy(14.dp)){
            Heading("设备管理", "尚未绑定服务器"){}
            PairingBanner(connect)
            ProjectGuideLink()
        }
        return
    }
    val c = LocalContext.current
    val repo = remember { SettingsRepository(c) }
    val scope = rememberCoroutineScope()
    val list = Device.all(s)
    var edit by remember { mutableStateOf<Device?>(null) }
    var remove by remember { mutableStateOf<Device?>(null) }
    var newDevice by remember { mutableStateOf(false) }
    var proposal by rememberSaveable { mutableStateOf("") }
    var code by remember { mutableStateOf<LinkCode?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun execute(action: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            error = ""
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = connectionMessage(e)
            } finally {
                busy = false
            }
        }
    }
    fun save(d: Device, o: NodeOptions) = execute {
        repo.setNode(d.node, o)
        RemoteWidget().updateAll(c)
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        item {
            Heading("设备管理", Device.visible(s).size.toString() + " 台显示  ·  " + list.size + " 台已登记") {
                Tool(Mark.ADD, "添加新设备", Color.White, Navy) { newDevice = true }
            }
        }
        item {
            Shortcut(Mark.ADD, "添加监控设备", "用一次性配对码连接 Linux 或 Windows 主机", Tide, SoftSea) {
                newDevice = true
            }
        }
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (error.isNotBlank()) item { Notice(error, true) }
        items(list, key = { it.node }) { d ->
            val o = s.nodeOptions[d.node] ?: NodeOptions()
            val extra = s.fleet?.linked?.get(d.node)
            PanelBox(pad = 15) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Badge(
                        if (d.node == "pc") Mark.PC else Mark.SERVER,
                        if (o.hidden) Quiet else Lime,
                        if (o.hidden) Paper else SoftBlue,
                        40.dp,
                    )
                    Column(Modifier.weight(1f)) {
                        Strong(d.title)
                        Small(
                            d.group +
                                "  ·  " +
                                when {
                                    extra == null -> "内置"
                                    extra.pending ->
                                        if (clock.reference > 0L && extra.expires < clock.reference)
                                            "配对过期"
                                        else "等待配对"
                                    else -> "已配对"
                                }
                        )
                    }
                    Switch(
                        !o.hidden,
                        onCheckedChange = { save(d, o.copy(hidden = !it)) },
                        enabled = !busy,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    TextButton(onClick = { edit = d }) { Text("编辑") }
                    TextButton(onClick = { save(d, o.copy(pinned = !o.pinned)) }) {
                        Text(if (o.pinned) "取消置顶" else "置顶")
                    }
                    Spacer(Modifier.weight(1f))
                    if (extra != null)
                        TextButton(onClick = { remove = d }) {
                            Text(if (extra.pending) "撤销配对码" else "解除绑定", color = Copper)
                        }
                }
            }
        }
        item { Small("隐藏后，设备会从总览与桌面卡片移除。内置主机可随时恢复。新主机解除绑定后会停止向服务器上报。", lines = 5) }
        item { MonitoringOptions() }
    }
    edit?.let { d ->
        NodeEdit(d, s, { edit = null }) {
            edit = null
            save(d, it)
        }
    }
    remove?.let { d ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Strong("解除 " + d.title + " 的绑定？", 19) },
            text = { Text("旧密钥会立即失效，本机保存的该设备历史会清除。恢复需要重新配对。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        remove = null
                        execute {
                            Station.remove(s.pairing, d.node)
                            repo.setNode(d.node, null)
                            Trends.get(c).clear(d.node)
                            reload()
                        }
                    }
                ) {
                    Text("解除", color = Copper)
                }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } },
        )
    }
    if (newDevice)
        AlertDialog(
            onDismissRequest = { newDevice = false },
            title = { Strong("添加监控设备", 20) },
            text = {
                var system by rememberSaveable { mutableIntStateOf(0) }
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        proposal,
                        { proposal = it.take(24) },
                        label = { Text("设备名称") },
                        singleLine = true,
                    )
                    Options(listOf("Windows", "Linux", "Docker"), system) { system = it }
                    Strong("在需要监控的设备上操作", 15)
                    Small("1. 从项目主页下载并解压源码，打开 selfhost 文件夹。", lines = 3)
                    Small(when (system) {
                        0 -> "2. 双击 start-node.cmd。首次会检查 Python 环境，并在单独的目录安装采集依赖。"
                        1 -> "2. 在终端运行 sh start-node.sh。启动器会检查 Python 并准备采集环境。"
                        else -> "2. 在终端运行 docker compose run --rm node --once 配对，成功后运行 docker compose up -d node。容器中的磁盘和网络统计可能只反映容器本身。"
                    }, lines = 7)
                    Small("3. 生成配对码，在采集器中依次填写服务器地址和 20 位配对码。15 分钟内有效。", lines = 4)
                    Small("仅上报资源占用、网络速率和运行时间。普通启动不会设置开机自启，关闭窗口即可停止。", lines = 4)
                    ProjectGuideLink()
                }
            },
            confirmButton = {
                TextButton(
                    enabled = proposal.isNotBlank() && !busy,
                    onClick = {
                        newDevice = false
                        execute {
                            code = Station.pair(s.pairing, "node", proposal.trim())
                            proposal = ""
                            reload()
                        }
                    },
                ) {
                    Text("生成配对码")
                }
            },
            dismissButton = { TextButton(onClick = { newDevice = false }) { Text("取消") } },
        )
    code?.let {
        PairCodeView(it, "主机一次性配对码", "在目标主机的采集器中输入此码。配对后会自动出现在设备总览。") {
            code = null
            reload()
        }
    }
}

@Composable
internal fun MonitoringOptions() {
    val c = LocalContext.current
    val prefs = remember { c.getSharedPreferences("refresh", 0) }
    var active by remember { mutableStateOf(prefs.getBoolean("history", false)) }
    var alerts by remember { mutableStateOf(prefs.getBoolean("alerts", false)) }
    fun setAlerts(on: Boolean) {
        alerts = on
        prefs.edit().putBoolean("alerts", on).apply()
        if (!on) dismissChannel(c, "load")
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            setAlerts(granted)
            if (!granted) Toast.makeText(c, "未取得通知权限，可到系统设置中开启", Toast.LENGTH_LONG).show()
        }
    PanelBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Strong("后台监控")
                Small("没有桌面卡片也按计划采样，保留 7 天。", lines = 3)
            }
            Switch(
                active,
                onCheckedChange = {
                    active = it
                    prefs.edit().putBoolean("history", it).apply()
                    if (it && RefreshPlan.DEVICES.minutes(c) == 0) RefreshPlan.DEVICES.set(c, 30)
                    RefreshPlan.DEVICES.schedule(c, true)
                },
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Strong("负载和离线提醒")
                Small("采样时检查，持续异常每小时最多提醒一次。主电脑除外。", lines = 4)
            }
            Switch(
                alerts,
                onCheckedChange = { on ->
                    if (on && android.os.Build.VERSION.SDK_INT >= 33)
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else setAlerts(on)
                },
            )
        }
        if (!active && alerts) Small("关闭后台监控时，只在查看设备或刷新小组件时检查。", Copper, lines = 3)
    }
}

@Composable
internal fun DeviceDetail(
    s: SettingsState,
    id: String,
    open: (Destination) -> Unit,
    ui: PulseUi = PulseUi(fresh = true),
) {
    val c = LocalContext.current
    val activeParts = LocalParts.current
    val sampleScope = rememberCoroutineScope()
    val target = Device.visible(s).find { it.node == id }
    if (target == null) {
        Box(Modifier.padding(20.dp)) { Notice("设备已隐藏或已解除配对") }
        return
    }
    val clock = rememberFleetClock(s.fleet, ui)
    val stale = ui.fleetError != null || !ui.fresh || s.fleet == null || clock.expired
    val now = clock.reference
    val row = HostView(target, s, now, stale)
    val n = row.host
    var details by remember(id) { mutableStateOf(false) }
    val allowCosts = !row.pc && row.entry?.pending != true && s.fleet != null && Part.DEVICES in activeParts
    if (details && allowCosts) ProcessDesk(target.title, {
        ProcessCosts.read(s.pairing,id) { Part.DEVICES.enabled(c) }
    }) { details=false }
    var range by rememberSaveable(id) { mutableIntStateOf(0) }
    var graph by rememberSaveable(id) { mutableIntStateOf(0) }
    val intervals = listOf(900, 3600, 86400, 604800)
    val metrics = if (row.pc) listOf("CPU", "内存") else listOf("CPU", "内存", "磁盘", "下行", "上行")
    val points by
        produceState(emptyList<Reading>(), id, row.at, range, s.fleet != null) {
            value = if (s.fleet == null || row.at == null) emptyList()
            else Trends.get(c).history(id, intervals[range], now)
        }
    val raw =
        points.map { p ->
            when (graph) {
                0 -> p.cpu
                1 -> p.ram
                2 -> p.disk
                3 -> p.rx
                else -> p.tx
            }
        }
    val fallback =
        graph == 0 &&
            range == 0 &&
            points.size < 2 &&
            n != null &&
            n.history.size > 1 &&
            now - n.seen <= 900
    val data = if (fallback) n!!.history else raw
    var selected by remember(graph, range, points.size) { mutableIntStateOf(-1) }
    fun number(x: Float?): String =
        if (x == null) "—" else if (graph < 3) "%.1f%%".format(x) else formatTraffic(x.toDouble())
    LazyColumn(
        Modifier.fillMaxSize().testTag("device-detail"),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        item {
            Heading(target.title, row.system + "  ·  " + row.state + "  ·  " + minuteTime(row.at)) {
                Tool(Mark.SETTINGS, "管理设备") { open(Destination.MANAGE) }
            }
        }
        item {
            Box(Modifier.fillMaxWidth().testTag("device-detail-summary")) {
                ServerCard(row) { open(Destination.MANAGE) }
            }
        }
        if (ui.fleetError != null && n != null) item {
            Notice("刷新失败，缓存已过期。以下为上次采样。", true)
        }
        if (row.warnings.isNotEmpty())
            item { Notice(row.warnings.joinToString("   ") + "，已达到提醒阈值。", true) }
        item { Options(metrics, graph) { graph = it } }
        item {
            PanelBox(color = Navy) {
                Caption(
                    if (fallback) "服务器近期采样"
                    else if (selected in points.indices) "采样于 " + minuteTime(points[selected].at)
                    else "本机采样  ·  " + points.size + " 个时间点",
                    Cloud,
                )
                Strong(
                    number(if (selected in data.indices) data[selected] else data.lastOrNull()),
                    33,
                    Color.White,
                )
                Box(
                    Modifier.fillMaxWidth().height(145.dp).padding(vertical = 8.dp).pointerInput(
                        data
                    ) {
                        detectTapGestures { p ->
                            selected =
                                ((p.x / size.width).coerceIn(0f, 1f) * (data.size - 1)).roundToInt()
                        }
                    }
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        for (i in 0..4) drawLine(
                            Color.White.copy(alpha = .12f),
                            Offset(0f, size.height * i / 4),
                            Offset(size.width, size.height * i / 4),
                            1.dp.toPx(),
                        )
                        if (selected in data.indices) {
                            val x =
                                3.dp.toPx() +
                                    (size.width - 6.dp.toPx()) * selected /
                                        (data.size - 1).coerceAtLeast(1)
                            drawLine(Apricot, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                        }
                    }
                    if (data.isEmpty()) Small("此时段尚无采样", Cloud, Modifier.align(Alignment.Center))
                    else
                        Spark(data, if (graph % 2 == 0) Foam else Lilac, Modifier.matchParentSize())
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Small("最低 " + number(data.minOrNull()), Cloud)
                    Small(
                        "平均 " + number(data.takeIf { it.isNotEmpty() }?.average()?.toFloat()),
                        Cloud,
                    )
                    Small("最高 " + number(data.maxOrNull()), Cloud)
                }
            }
        }
        item { Options(listOf("15 分钟", "1 小时", "24 小时", "7 天"), range) { range = it } }
        item { Small("点击曲线查看单次读数。点按采样顺序排列，长时段按时间分组取均值，离线期间不补数据。", lines = 4) }
        if (allowCosts) item { ProcessCard { details=true } }
        if (n != null)
            item {
                PanelBox {
                    Strong("资源明细", 18)
                    n.resourceDetails()
                        .plus("上次采样" to pulseTime(row.at))
                        .forEach { (k, v) ->
                            Row(
                                Modifier.fillMaxWidth().padding(top = 13.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Small(k)
                                Strong(v, 14, modifier = Modifier.weight(1f, fill = false), lines = 3)
                            }
                        }
                }
            }
        if (!row.pc && n != null) item {
            PanelBox {
                Strong("主机流量", 18)
                val today = clock.trafficReference
                val start = n.traffic?.takeIf { it.current(n.seen, today) }?.since
                if (start != null) Small("北京时间自 ${flowStart(start)} 起统计", lines = 3)
                n.trafficDetails(today).forEach { (label, amount) ->
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Small(label)
                        Strong(amount, 14, modifier = Modifier.weight(1f, fill = false), lines = 2)
                    }
                }
                Small(
                    if (n.traffic == null) "流量未知，采集器尚未提供累计读数。"
                    else "累计值来自系统网络计数器，重启或网卡变化可能重置。",
                    lines = 4,
                )
            }
        }
        if (row.pc && Part.TOOLS in activeParts)
            item {
                PanelBox {
                    Strong("主电脑按需采样")
                    Small("电脑上的采样开关需要手动开启。未运行时会保留历史读数。", lines = 3)
                    val sampleNote = pcSampleNote(c, s)
                    if (sampleNote.isNotEmpty()) Small(sampleNote, Lime)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = s.pairing != null && s.deviceToMeasure.isNotEmpty(),
                            onClick = {
                                s.pairing?.let { profile ->
                                    sampleScope.launch {
                                        val result = PcSampleWorker.enqueueOrAttach(c, profile)
                                        if (
                                            result.outcome == PcSampleEnqueueOutcome.FAILED ||
                                                result.outcome == PcSampleEnqueueOutcome.REJECTED
                                        ) {
                                            Toast.makeText(c, "未能开始电脑采样", Toast.LENGTH_SHORT)
                                                .show()
                                        }
                                    }
                                }
                            },
                        ) {
                            Text("采样一次")
                        }
                        if (s.rustEnabled) DesktopButton(s.desktopRoute, relay = s.forceRelay)
                    }
                }
            }
        if (target.node == "seoul" && Part.RSS in activeParts)
            item {
                Shortcut(Mark.RSS, "订阅维护", "检查服务状态与翻译进度", Copper, SoftOrange) {
                    open(Destination.RSS)
                }
            }
        item { OpsDeviceSection(target.node, open) }
    }
}
