package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.theme.FontOption
import site.litzs.pulse.widget.*

internal val Part.menuName get() = if (this == Part.RSS) "RSS 维护" else title

internal val Part.mark: Mark
    get() =
        when (this) {
            Part.DEVICES -> Mark.DEVICE
            Part.AI -> Mark.QUOTA
            Part.MUSIC -> Mark.MUSIC
            Part.READER -> Mark.READ
            Part.RSS -> Mark.RSS
            Part.READ_YOU -> Mark.NOTE
            Part.TOOLS -> Mark.PC
            Part.TRAFFIC -> Mark.TRAFFIC
            Part.BLOG -> Mark.EDIT
            Part.INTERESTS -> Mark.BOOKMARK
            Part.BEECOUNT -> Mark.CHART
        }

@Composable
internal fun PreferencesDesk(settings:SettingsState=SettingsState(), open:(Destination)->Unit) {
    val active=LocalParts.current
    val readingEnabled = Part.READER in active
    var library by remember { mutableStateOf(false) }
    var reader by remember(Part.READ_YOU in active) { mutableStateOf<ReaderStart?>(null) }
    var showReadingSettings by rememberSaveable(readingEnabled) { mutableStateOf(false) }
    reader?.let { destination ->
        RssReaderHost(settings.pairing, null, start = destination) { reader = null }
    }
    if (library && Part.READER in active) CloudLibrary { library=false }
    if (readingEnabled && showReadingSettings) {
        ReaderSettingsSheet { showReadingSettings = false }
    }
    val showLibrary = Destination.LIBRARY !in LocalDock.current
    val updated by AppUpdate.state.collectAsState()
    val version=site.litzs.pulse.BuildConfig.VERSION_NAME
    LazyColumn(Modifier.fillMaxSize().testTag("litz-settings-list"),contentPadding=screenPadding,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item { Heading("设置","Litz  $version") }
        item {
            PanelBox(color=Navy,pad=18,click={open(Destination.CONNECTION)}) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Badge(Mark.CLOUD,Navy,Foam,42.dp)
                    Column(Modifier.weight(1f)) {
                        Strong("连接设置",19,Ink)
                        Small(when {
                            settings.localOnly -> "仅本机使用  ·  连接自己的服务器"
                            settings.servicesReady -> "手机已绑定  ·  测试连接与电脑通道"
                            else -> "手机绑定与配置恢复"
                        },Cloud)
                    }
                    Glyph(Mark.NEXT,Foam,18.dp)
                }
            }
        }
        item {
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                if(Part.DEVICES in active) {
                    PanelBox(Modifier.weight(1f),SoftSea,15,{open(Destination.DEVICES)}) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Glyph(Mark.DEVICE,Tide,22.dp)
                            Spacer(Modifier.weight(1f))
                            Glyph(Mark.NEXT,Tide,15.dp)
                        }
                        Spacer(Modifier.height(13.dp))
                        Strong("设备总览",17)
                        Small("状态、趋势与负载",Tide)
                    }
                }
                PanelBox(Modifier.weight(1f),SoftPlum,15,{open(Destination.WIDGETS)}) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Glyph(Mark.WIDGET,Plum,22.dp)
                        Spacer(Modifier.weight(1f))
                        Glyph(Mark.NEXT,Plum,15.dp)
                    }
                    Spacer(Modifier.height(13.dp))
                    Strong("桌面小组件",17)
                    Small("统一小组件 · 添加、编辑与摆放",Plum)
                }
            }
        }
        if (Part.DEVICES in active) {
            item { Section("设备与巡检") }
            item {
                PanelBox(pad = 7) {
                    SettingRow(Mark.SERVER, "设备管理", "添加主机、修改名称、分组和排序") {
                        open(Destination.MANAGE)
                    }
                    HorizontalDivider(color = Line)
                    SettingRow(Mark.SERVER, "巡检与备份", "设备巡检、网关只读连接与通知，后台间隔、静默和预期离线") {
                        open(Destination.OPS_SETTINGS)
                    }
                }
            }
        }
        item { Section("管理") }
        if (showLibrary) item {
            Shortcut(Mark.LIBRARY, "收藏馆", "浏览未固定到底部的功能", Tide, SoftSea) {
                open(Destination.LIBRARY)
            }
        }
        item {
            PanelBox(pad=7) {
                SettingRow(Mark.GRID,"模块与底部导航","已启用 "+active.size+" 项  ·  排列常用入口"){open(Destination.MODULES)}
                HorizontalDivider(color=Line)
                SettingRow(Mark.CLOCK,"刷新与提醒","小组件更新、采样计划与负载阈值"){open(Destination.SCHEDULE)}
            }
        }
        if (readingEnabled) {
            item { Section("阅读") }
            item {
                PanelBox(pad = 0) {
                    SettingRow(Mark.READ, "阅读器设置", "音量键、方向键和翻页器") {
                        showReadingSettings = true
                    }
                }
            }
        }
        if (Part.READ_YOU in active) {
            item { Section("RSS 阅读") }
            item {
                PanelBox(pad = 7) {
                    SettingRow(Mark.SERVER, "阅读账号", "网关、本地与直连服务") { reader = ReaderStart.Accounts }
                    HorizontalDivider(color = Line)
                    SettingRow(Mark.CLOCK, "同步与提醒", "按订阅设置间隔、网络条件与通知") { reader = ReaderStart.Sync }
                    HorizontalDivider(color = Line)
                    SettingRow(Mark.NOTE, "显示与排版", "正文、图片和文章列表样式") { reader = ReaderStart.Style }
                    HorizontalDivider(color = Line)
                    SettingRow(Mark.SORT, "手势与操作", "滑动、切篇与自动已读") { reader = ReaderStart.Gestures }
                }
            }
        }
        item { Section("数据与版本") }
        if (Part.READER in active) item {
            Shortcut(Mark.LIBRARY,"云端书库","收藏、书源订阅、阅读位置与异地副本",Tide,SoftSea) { library=true }
        }
        item { ArchiveEntry() }
        item {
            Shortcut(Mark.REFRESH,"应用更新",updated.release?.let { "新版本  "+it.name } ?: "当前版本  "+version,
                Tide,SoftSea,"查看") { open(Destination.UPDATES) }
        }
        item { Section("外观与说明") }
        item { FontOption() }
        item { AppIconOption() }
        item { Shortcut(Mark.NOTE,"关于 Litz","开发者、服务与隐私、证书和开源组件",Tide,SoftSea) {open(Destination.ABOUT)} }
    }
}

@Composable
private fun SettingRow(icon:Mark,title:String,sub:String,action:()->Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = action).padding(11.dp),
        horizontalArrangement=Arrangement.spacedBy(13.dp),verticalAlignment=Alignment.CenterVertically) {
        Glyph(icon,Tide,22.dp)
        Column(Modifier.weight(1f)) {
            Strong(title, 16, modifier = Modifier.fillMaxWidth(), lines = 2)
            Small(sub, modifier = Modifier.fillMaxWidth())
        }
        Glyph(Mark.NEXT,Quiet,17.dp)
    }
}

@Composable
internal fun ModulePreferences(open:(Destination)->Unit) {
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val active = LocalParts.current
    LazyColumn(Modifier.fillMaxSize().testTag("litz-modules-list"),contentPadding=screenPadding,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item { Heading("模块与底部导航","点名称进入，右侧开关控制模块是否运行") }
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
                        Row(Modifier.weight(1f).testTag("module-open-" + p.name)
                            .clickable(enabled = on, onClickLabel = "进入" + p.menuName) { open(p.landing) }
                            .heightIn(min = 56.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            Badge(p.mark, if (on) Lime else Quiet, if (on) SoftBlue else Paper, 37.dp)
                            Column(Modifier.weight(1f)) {
                                Strong(p.menuName, color = if (on) Print else Quiet)
                                Small(p.explanation, lines = 3)
                            }
                            if (on) Glyph(Mark.NEXT, Quiet, 16.dp)
                        }
                        Switch(
                            modifier = Modifier.testTag("module-switch-" + p.name),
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
    }
}

@Composable
internal fun SchedulePreferences() {
    val active=LocalParts.current
    LazyColumn(Modifier.fillMaxSize(),contentPadding=screenPadding,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item { Heading("刷新与提醒","手机上的自动更新与监控通知") }
        if (active.any { it in listOf(Part.AI, Part.RSS, Part.MUSIC, Part.DEVICES, Part.TRAFFIC) })
            item { RefreshSettings() }
        else item { Notice("没有启用需要定时刷新的模块。可以在模块与底部导航中打开。") }
        if (Part.AI in active) item { QuotaAlertEntry() }
        if (Part.RSS in active) item { SourcePlanList() }
        if (Part.DEVICES in active) {
            item { Section("设备监控") }
            item { MonitoringOptions() }
        }
        if (Part.READER in active)
            item { Small("连载和书源的更新可在书房的「书源」和「订阅」中分别设置。",lines=3) }
    }
}

@Composable
internal fun Sleeping(dest: Destination, open: (Destination) -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(25.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Badge(dest.dockMark, size = 65.dp)
        Spacer(Modifier.height(18.dp))
        Strong((dest.part?.title ?: dest.title) + "已关闭", 21)
        Spacer(Modifier.height(14.dp))
        Button(onClick = { open(Destination.MODULES) }) { Text("管理功能模块") }
    }
}
