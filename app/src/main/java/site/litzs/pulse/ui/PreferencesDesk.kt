package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.ReaderSchedule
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
    val c = LocalContext.current
    var icon by remember(c) { mutableStateOf(LauncherIcons.current(c)) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("litz-settings-list"),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("account") { AccountHeader(settings, icon) { open(Destination.CONNECTION) } }
        item("general") {
            SettingGroup("常用") {
                SettingRow(Mark.GRID, "模块与底部导航") { open(Destination.MODULES) }
                SettingDivider()
                SettingRow(Mark.WIDGET, "桌面小组件") { open(Destination.WIDGETS) }
                SettingDivider()
                SettingRow(Mark.CLOCK, "刷新与提醒") { open(Destination.SCHEDULE) }
                if (showLibrary) {
                    SettingDivider()
                    SettingRow(Mark.LIBRARY, "工具组") { open(Destination.LIBRARY) }
                }
            }
        }
        if (Part.DEVICES in active) item("devices") {
            SettingGroup("设备与巡检") {
                SettingRow(Mark.DEVICE, "设备总览") { open(Destination.DEVICES) }
                SettingDivider()
                SettingRow(Mark.SERVER, "设备管理") { open(Destination.MANAGE) }
                SettingDivider()
                SettingRow(Mark.CHART, "巡检与备份") { open(Destination.OPS) }
            }
        }
        item("appearance") {
            SettingGroup("外观") {
                FontOption()
                SettingDivider()
                AppIconOption(icon) { icon = it }
            }
        }
        if (readingEnabled) item("reading") {
            SettingGroup("阅读") {
                SettingRow(Mark.READ, "阅读器设置") { showReadingSettings = true }
                SettingDivider()
                SettingRow(Mark.LIBRARY, "云端书库") { library = true }
            }
        }
        if (Part.READ_YOU in active) item("rss-reader") {
            SettingGroup("RSS 阅读") {
                SettingRow(Mark.RSS, "阅读账号") { reader = ReaderStart.Accounts }
                SettingDivider()
                SettingRow(Mark.CLOCK, "同步与提醒") { reader = ReaderStart.Sync }
                SettingDivider()
                SettingRow(Mark.NOTE, "显示与排版") { reader = ReaderStart.Style }
                SettingDivider()
                SettingRow(Mark.SORT, "手势与操作") { reader = ReaderStart.Gestures }
            }
        }
        item("data") {
            SettingGroup("数据与版本") {
                ArchiveEntry()
                SettingDivider()
                SettingRow(Mark.REFRESH, "应用更新", updated.release?.let { "新版本 " + it.name } ?: "当前版本  " + version) {
                    open(Destination.UPDATES)
                }
                SettingDivider()
                SettingRow(Mark.NOTE, "关于 Litz") { open(Destination.ABOUT) }
            }
        }
    }
}

@Composable
private fun AccountHeader(settings: SettingsState, icon: AppIcon, open: () -> Unit) {
    val paired = settings.pairing != null && settings.servicesReady
    val status = when {
        settings.localOnly -> "仅本机使用"
        paired -> "手机已绑定"
        settings.pairing != null -> "待恢复连接"
        else -> "未绑定"
    }
    Row(
        Modifier.fillMaxWidth().testTag("settings-account").clip(Corners)
            .background(Brush.linearGradient(listOf(Panel, SoftSea)))
            .clickable(role = Role.Button, onClickLabel = "账号设置", onClick = open)
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        Box(Modifier.size(62.dp).background(Panel, CircleShape).padding(3.dp)) {
            Image(painterResource(icon.art), null, Modifier.fillMaxSize().clip(CircleShape))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Strong("账号设置", 21, Navy, lines = 2)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Dot(if (paired && !settings.localOnly) Tide else Quiet)
                Strong(status, 14, Quiet, lines = 2)
            }
        }
        Glyph(Mark.NEXT, Tide, 18.dp)
    }
}

@Composable
private fun SettingGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Section(title)
        PanelBox(pad = 4, content = content)
    }
}

@Composable
private fun SettingDivider() {
    HorizontalDivider(Modifier.padding(start = 58.dp, end = 12.dp), color = Line)
}

@Composable
internal fun SettingRow(icon: Mark, title: String, value: String = "", action: () -> Unit) {
    val (tint, surface) = when (icon) {
        Mark.READ, Mark.LIBRARY, Mark.EDIT, Mark.WIDGET -> Plum to SoftPlum
        Mark.CLOCK, Mark.RSS -> Copper to SoftOrange
        Mark.DEVICE, Mark.CHART, Mark.SERVER, Mark.GRID -> Lime to SoftBlue
        else -> Tide to SoftSea
    }
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp))
        .clickable(role = Role.Button, onClick = action).heightIn(min = 56.dp)
        .padding(horizontal = 10.dp, vertical = 9.dp)) {
        val valueWidth = maxWidth * .42f
        val stacked = maxWidth / androidx.compose.ui.platform.LocalDensity.current.fontScale < 259.dp
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(11.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Badge(icon, tint, surface, 34.dp)
            Column(Modifier.weight(1f)) {
                Strong(title, 16, modifier = Modifier.fillMaxWidth(), lines = Int.MAX_VALUE)
                if (stacked && value.isNotBlank()) Strong(value, 14, Quiet, lines = 2)
            }
            if (!stacked && value.isNotBlank())
                Strong(value, 14, Quiet, Modifier.widthIn(max = valueWidth), lines = 2)
            Glyph(Mark.NEXT, Quiet, 16.dp)
        }
    }
}

@Composable
internal fun ModulePreferences(open:(Destination)->Unit) {
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val active = LocalParts.current
    LazyColumn(Modifier.fillMaxSize().testTag("litz-modules-list"),contentPadding=screenPadding,verticalArrangement=Arrangement.spacedBy(12.dp)) {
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
internal fun SchedulePreferences(profile: Pairing? = null) {
    val active = LocalParts.current
    val c = LocalContext.current
    var quotaPlan by rememberSaveable { mutableStateOf(false) }
    var readerPlan by rememberSaveable { mutableStateOf(false) }
    val hasReader = Part.READ_YOU in active
    val hasPlans = RefreshPlan.entries.any { it.part in active }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Heading("刷新与提醒") }
        if (hasPlans || hasReader) item { RefreshSettings() }
        else item { Notice("暂无可刷新的模块") }
        if (Part.AI in active || Part.RSS in active || hasReader) item { Section("提醒") }
        if (Part.AI in active) item { QuotaAlertEntry(onPlan = { quotaPlan = true }) }
        if (Part.RSS in active) item { SourcePlanList() }
        if (hasReader) item {
            val accounts by ReaderSchedule.accountsChanged.collectAsState()
            val revision by RefreshPlan.changed.collectAsState()
            val status by produceState("", accounts, revision, readerPlan) {
                value = withContext(Dispatchers.IO) {
                    val owner = ReaderSchedule.owner(c) ?: return@withContext "未连接"
                    val current = ReaderSchedule.plan(c, owner).minutes
                    if (RefreshPlan.globalMinutes(c) == current && ReaderSchedule.followsGlobal(c, owner))
                        "跟随全局" else readerInterval(current)
                }
            }
            PanelBox(pad = 4) {
                SettingRow(Mark.NOTE, "RSS 阅读同步与提醒", status) { readerPlan = true }
            }
        }
        if (Part.DEVICES in active) {
            item { Section("设备监控") }
            item { MonitoringOptions() }
        }
    }
    if (quotaPlan && Part.AI in active) PlanEditor(RefreshPlan.QUOTA) { quotaPlan = false }
    if (readerPlan && hasReader) RssReaderHost(profile, null, start = ReaderStart.Sync) { readerPlan = false }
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
