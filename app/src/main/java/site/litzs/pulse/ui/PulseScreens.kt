package site.litzs.pulse.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*

private val clockFormat =
    DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

internal fun pulseTime(sec: Long?) =
    sec?.takeIf { it > 0 }?.let { clockFormat.format(Instant.ofEpochSecond(it)) } ?: "—"

@Composable internal fun PageTitle(title: String) = Heading(title, "主电脑")

@Composable
private fun desktopTitle(
    paired: Boolean,
    ui: PulseUi,
    fleet: Fleet?,
    route: DesktopRoute?,
): String {
    val clock = rememberFleetClock(fleet, ui)
    return when {
        !paired -> "连接你的设备"
        ui.fleetError != null -> "暂时无法确认"
        !ui.fresh -> "最近一次记录"
        fleet == null || fleet.now <= 0L -> "电脑通道状态待确认"
        clock.expired -> "最近一次记录"
        else ->
            when (route?.freshness(clock.reference)) {
                RouteFreshness.Online -> "主电脑 RustDesk 在线"
                RouteFreshness.Offline -> "主电脑 RustDesk 已离线"
                RouteFreshness.Stale -> "主电脑 RustDesk 状态已过期"
                RouteFreshness.Missing, null -> "电脑通道状态待确认"
            }
    }
}

@Composable
internal fun DesktopButton(route: DesktopRoute?, files: Boolean = false, relay: Boolean = true) {
    val context = LocalContext.current
    Button(
        enabled = route != null,
        onClick = {
            if (route != null) {
                val uri =
                    Uri.Builder()
                        .scheme("rustdesk")
                        .authority(if (files) "file-transfer" else "connect")
                        .encodedPath("/"+route.id+if(route.server.isNotBlank())"@"+route.server else "")
                        .apply { if(route.key.isNotBlank()) appendQueryParameter("key", route.key) }
                        .apply { if (relay) appendQueryParameter("relay", "true") }
                        .build()
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, uri).setPackage("com.carriez.flutter_hbb")
                    )
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(context, "请先安装 RustDesk 安卓客户端", Toast.LENGTH_LONG).show()
                }
            }
        },
        colors =
            ButtonDefaults.buttonColors(
                containerColor = if (files) Iris else Lime,
                contentColor = Ink,
            ),
    ) {
        Text(if (files) "传文件" else "远程桌面")
    }
}

@Composable
fun DesktopTools(settings: SettingsState, ui: PulseUi, onPair: () -> Unit) {
    val route = settings.desktopRoute
    val device = Part.DEVICES in LocalParts.current
    val reading = settings.savedPcMetrics
    val context = LocalContext.current
    val sampleScope = rememberCoroutineScope()
    Heading("电脑工具", if(settings.rustEnabled) "主电脑  ·  RustDesk" else "主电脑")
    ComputerActionsEntry(settings.rustEnabled)
    val monitor = settings.pairing!=null && (ServiceProfile.migrated || settings.fleet?.desktop!=null)
    if(!settings.rustEnabled) Shortcut(Mark.PC, "远程桌面已关闭", "在连接设置中启用 RustDesk",click=onPair)
    else PanelBox(color = Navy) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Glyph(Mark.PC, Foam, 24.dp)
            Strong(
                if(!monitor) "RustDesk 远程桌面" else if (device) desktopTitle(true, ui, settings.fleet, route) else "主电脑监控已关闭",
                18,
                Color.White,
                lines = 2,
            )
        }
        Spacer(Modifier.height(13.dp))
        if (route==null) TextButton(onClick=onPair){Text("填写 RustDesk ID",color=Foam)}
        else if(route.checked>0) {
            Small("最近查询  " + pulseTime(route.checked), Cloud)
            Small("最近在线  " + pulseTime(route.lastOnline), Cloud)
        } else Small("将使用已安装的 RustDesk 客户端  ·  ID 末四位 " + route.id.takeLast(4),Cloud,lines=3)
        if (monitor && device && ui.fleetError != null) Small(ui.fleetError, Apricot)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DesktopButton(route, relay = settings.forceRelay)
            if(settings.allowFiles) DesktopButton(route, files = true, relay = settings.forceRelay)
        }
    }
    if(device && !monitor) PanelBox {
        Strong("监控个人主机",18)
        Small("在设备管理中配对主机采集器，即可在桌面查看 CPU 和内存。采集器按需启动，退出后保留最近读数。",lines=5)
        if(settings.pairing==null) TextButton(onClick=onPair){Text("连接自己的服务器")}
        ProjectGuideLink()
    }
    if (device && monitor)
        PanelBox {
            Strong("按需采样", 18)
            Spacer(Modifier.height(13.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(
                        "CPU" to value(reading?.cpu),
                        "内存" to value(reading?.memoryPercent?.toDouble()),
                    )
                    .forEachIndexed { i, pair ->
                        PanelBox(Modifier.weight(1f), if (i == 0) SoftBlue else SoftSea, 13) {
                            Small(pair.first)
                            Strong(pair.second, 24, if (i == 0) Lime else Tide)
                        }
                    }
            }
            Spacer(Modifier.height(13.dp))
            Small(reading?.let { "上次采样  " + pulseTime(it.at) } ?: "还没有采样记录")
            val sampleNote = site.litzs.pulse.widget.pcSampleNote(context, settings)
            if (sampleNote.isNotBlank()) Small(sampleNote, Lime, lines = 4)
            FilledTonalButton(
                onClick = {
                    settings.pairing?.let { profile ->
                        sampleScope.launch {
                            val result =
                                site.litzs.pulse.widget.PcSampleWorker.enqueueOrAttach(
                                    context,
                                    profile,
                                )
                            if (
                                result.outcome ==
                                    site.litzs.pulse.widget.PcSampleEnqueueOutcome.FAILED ||
                                    result.outcome ==
                                        site.litzs.pulse.widget.PcSampleEnqueueOutcome.REJECTED
                            ) {
                                Toast.makeText(context, "未能开始电脑采样", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            ) {
                Text("刷新主电脑")
            }
            Small("主电脑默认关闭采样。需要刷新时，在电脑的下载目录打开「主电脑采样工具」。", lines = 4)
        }
}
