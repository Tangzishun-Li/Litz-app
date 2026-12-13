package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.theme.FontOption
import site.litzs.pulse.widget.*

internal val Part.mark
    get() =
        when (this) {
            Part.DEVICES -> Mark.DEVICE
            Part.AI -> Mark.AI
            Part.MUSIC -> Mark.MUSIC
            Part.READER -> Mark.READ
            Part.RSS -> Mark.RSS
            Part.TOOLS -> Mark.PC
            Part.TRAFFIC -> Mark.TRAFFIC
            Part.BLOG -> Mark.EDIT
        }

@Composable
internal fun PreferencesDesk(open: (Destination) -> Unit) {
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val active = LocalParts.current
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Heading("设置", "Litz  " + site.litzs.pulse.BuildConfig.VERSION_NAME) }
        item { Shortcut(Mark.SETTINGS, "连接设置", "手机绑定、监控服务和电脑通道") { open(Destination.CONNECTION) } }
        item { DockSettings() }
        item { Section("功能模块") }
        item {
            PanelBox(pad = 15) {
                Part.entries.forEachIndexed { i, p ->
                    val on = p in active
                    if (i > 0) HorizontalDivider(color = Line)
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                    ) {
                        Badge(p.mark, if (on) Lime else Quiet, if (on) SoftBlue else Paper, 37.dp)
                        Column(Modifier.weight(1f)) {
                            Strong(p.title)
                            Small(p.explanation, lines = 3)
                        }
                        Switch(
                            checked = on,
                            onCheckedChange = { enable ->
                                owner.lifecycleScope.launch { p.change(c, enable) }
                            },
                        )
                    }
                }
            }
        }
        item { Small("关闭后隐藏入口，停止手机上的轮询和对应卡片刷新。保留已有配置与本地书籍。服务器定时抓取和已提交的飞牛任务独立运行。", lines = 5) }
        if (Part.DEVICES in active) {
            item { Section("监控") }
            item { MonitoringOptions() }
            item { Shortcut(Mark.SERVER, "管理设备", "添加、分组与提醒阈值") { open(Destination.MANAGE) } }
        }
        if (active.any { it in listOf(Part.AI, Part.RSS, Part.MUSIC, Part.DEVICES, Part.TRAFFIC) })
            item { RefreshSettings() }
        item {
            Shortcut(Mark.WIDGET, "管理桌面卡片", "新增卡片或调整已添加的卡片", Plum, SoftPlum) {
                open(Destination.WIDGETS)
            }
        }
        item { ArchiveEntry() }
        item { Section("外观与应用") }
        item { FontOption() }
        item { Shortcut(Mark.NOTE,"关于 Litz 与更新","版本、开发者、证书与开源组件",Tide,SoftSea){open(Destination.ABOUT)} }
    }
}

@Composable
internal fun Sleeping(dest: Destination, open: (Destination) -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(25.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Badge(dest.part?.mark ?: Mark.SETTINGS, size = 65.dp)
        Spacer(Modifier.height(18.dp))
        Strong((dest.part?.title ?: dest.title) + "已关闭", 21)
        Spacer(Modifier.height(14.dp))
        Button(onClick = { open(Destination.SETTINGS) }) { Text("管理功能模块") }
    }
}
