package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.ReaderCards
import site.litzs.pulse.rss.ReaderCardProvider
import site.litzs.pulse.ops.OpsWidget
import site.litzs.pulse.ops.OpsWidgetSample
import site.litzs.pulse.ops.OpsPrefsStore
import site.litzs.pulse.ui.*

internal object WidgetListChanges {
    val revision = MutableStateFlow(0L)

    fun invalidate() = revision.update { it + 1 }
}

private data class DesktopCard(
    val id: Int,
    val face: Face,
    val devices: List<Device>,
    val style: PlateStyle,
)

private fun deviceCardSummary(card: DesktopCard): String =
    listOfNotNull(
        "样式 ${card.face.title}",
        "${card.devices.size} 台设备" + if (card.devices.isEmpty()) "（待重选）" else "",
        if (card.style.caption.isNotBlank()) "自定义名称" else null,
        if (card.style.showTitle) "标题开启" else "标题关闭",
        if (card.style.showArt) "装饰开启" else "装饰关闭",
    ).joinToString(" · ")

private fun trafficSummary(c: Context, id: Int): String {
    val fixed = ShelfCards.selection(c, id)
    val base = if (ShelfCards.isGroup(c, id)) "多订阅套餐" else "单节点"
    return base + if (fixed.isNullOrBlank()) " · 跟随自动首选"
    else " · 固定 ${fixed.split(',').count { it.isNotBlank() }} 项"
}

private fun readingSummary(face: ReadingFace): String =
    "样式 ${BookWidgets.names[face.kind]}" +
        (if (face.id.isNotBlank()) " · 已选书目" else "") +
        (if (face.annotation.isNotBlank()) " · 摘录批注" else "") +
        (if (face.detail) " · 增量样式" else "")

private fun opsSummary(c: Context): String {
    val prefs = OpsPrefsStore.read(c)
    return "巡检${if (prefs.enabled) "开启" else "关闭"} · 间隔 ${prefs.intervalMin} 分钟 · 通知${if (prefs.notify) "开启" else "关闭"}"
}

internal data class WidgetPreviewBox(val widthDp: Float, val heightDp: Float) {
    val aspectRatio: Float
        get() = if (widthDp > 0f && heightDp > 0f) (widthDp / heightDp).coerceIn(1.15f, 4.2f)
        else 250f / 110f
}

/** Read the launcher-provided size when present; fall back to the provider XML default. */
@Suppress("DEPRECATION")
internal fun widgetPreviewBox(options: Bundle, fallbackWidth: Float = 250f, fallbackHeight: Float = 110f): WidgetPreviewBox {
    val sizes =
        if (Build.VERSION.SDK_INT >= 31)
            options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                ?.firstOrNull { it.width > 0f && it.height > 0f }
        else null
    if (sizes != null) return WidgetPreviewBox(sizes.width, sizes.height)
    val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
    val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
    if (minW > 0 && maxH > 0) return WidgetPreviewBox(minW.toFloat(), maxH.toFloat())
    val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
    val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
    if (maxW > 0 && minH > 0) return WidgetPreviewBox(maxW.toFloat(), minH.toFloat())
    if (minW > 0 && minH > 0) return WidgetPreviewBox(minW.toFloat(), minH.toFloat())
    return WidgetPreviewBox(fallbackWidth, fallbackHeight)
}

internal data class WidgetModuleHealth(val part: Part, val installed: Int, val enabled: Boolean)

/** Management still lists disabled module cards; it never hides or deletes the fixed desktop instance. */
internal fun widgetModuleHealth(active: Set<Part>, counts: Map<Part, Int>): List<WidgetModuleHealth> =
    listOf(Part.DEVICES, Part.AI, Part.TRAFFIC, Part.RSS, Part.MUSIC, Part.READER, Part.READ_YOU, Part.BEECOUNT)
        .mapNotNull { part ->
            val installed = counts[part] ?: 0
            if (installed <= 0) null else WidgetModuleHealth(part, installed, part in active)
        }

private fun openWidgetSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .setAction(Destination.SETTINGS.action)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }
}

internal fun setRecordHidden(c: Context, id: Int, hidden: Boolean) {
    MusicRoutes.prefs(c).edit().putBoolean("hide-record-$id", hidden).apply()
    RecordCards.redrawCached(c)
}

@Composable
private fun DormantCardPreview(part: Part, id: Int) {
    val c = LocalContext.current
    val box = remember(id) {
        widgetPreviewBox(AppWidgetManager.getInstance(c).getAppWidgetOptions(id), 250f, 110f)
    }
    val bitmap = remember(part, box) {
        val width = 250f
        val height = (width / box.aspectRatio).coerceIn(60f, 220f)
        Board.render(c, width, height, 480_000) { dormant(part, "已停用 · 配置保留") }
    }
    Image(
        bitmap.asImageBitmap(),
        part.title + "已停用",
        Modifier.fillMaxWidth().aspectRatio(box.aspectRatio).clip(RoundedCornerShape(16.dp)),
        contentScale = ContentScale.FillBounds,
    )
}

@Composable
private fun DisabledCardRow(part: Part, label: String, summary: String, id: Int, onSettings: () -> Unit) {
    PanelBox(pad = 12) {
        DormantCardPreview(part, id)
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Strong(label + " · 已停用", 15, Quiet)
                Small(summary, lines = 2)
                Small(if (part == Part.BEECOUNT) "重新启用后需再次选择显示金额。长按桌面卡片可移除。"
                    else "原配置保留，重新启用后恢复显示；移除请在系统桌面长按该卡片。", lines = 2)
            }
            TextButton(
                onClick = onSettings,
                modifier = Modifier.heightIn(min = 48.dp).testTag("widget-disabled-settings"),
            ) {
                Text("打开设置")
            }
        }
    }
}

private suspend fun readCard(context: Context, id: Int): DesktopCard? {
    val sys = AppWidgetManager.getInstance(context)
    if (
        sys.getAppWidgetInfo(id)?.provider !=
            ComponentName(context, RemoteWidgetReceiver::class.java)
    )
        return null
    val prefs = widgetPreferences(context, GlanceAppWidgetManager(context).getGlanceIdBy(id), id)
    return DesktopCard(
        id,
        faceOf(prefs),
        devicesOf(prefs, site.litzs.pulse.data.SettingsRepository(context).current()),
        PlateStyle.read(prefs),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WidgetLibrary(
    settings: SettingsState,
    onSubscriptions: () -> Unit,
    edit: (Int, Boolean, Face) -> Unit,
    incomingWidget: Int,
    consumed: () -> Unit,
) {
    val context = LocalContext.current
    val system = remember(context) { AppWidgetManager.getInstance(context) }
    val owner = LocalLifecycleOwner.current
    var cards by remember { mutableStateOf<List<DesktopCard>?>(null) }
    var counts by remember { mutableStateOf(emptyMap<Part, Int>()) }
    var choice by rememberSaveable { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf(false) }
    var help by rememberSaveable { mutableStateOf("") }
    var showMenu by rememberSaveable { mutableStateOf(false) }
    var adjusting by rememberSaveable { mutableIntStateOf(0) }
    var readingId by rememberSaveable { mutableIntStateOf(-1) }
    var readingIds by remember { mutableStateOf(emptyList<Int>()) }
    var trafficIds by remember { mutableStateOf(emptyList<Int>()) }
    var ownedIds by remember { mutableStateOf(emptyList<Int>()) }
    val traffic = rememberHighlight(Part.TRAFFIC)
    var adding by rememberSaveable { mutableStateOf("") }
    var quotaIds by remember { mutableStateOf(emptyList<Int>()) }
    var rssIds by remember { mutableStateOf(emptyList<Int>()) }
    var musicIds by remember { mutableStateOf(emptyList<Int>()) }
    var articleIds by remember { mutableStateOf(emptyList<Int>()) }
    var playbackIds by remember { mutableStateOf(emptyList<Int>()) }
    var recordIds by remember {mutableStateOf<Map<RecordStyle,List<Int>>>(emptyMap())}
    var opsIds by remember { mutableStateOf(emptyList<Int>()) }
    var beeIds by remember { mutableStateOf(emptyList<Int>()) }
    fun addBee() {
        help = if (runCatching { BeeWidget.pin(context) }.getOrDefault(false)) "请在桌面确认添加蜜蜂记账"
        else "长按桌面空白处，在「小组件 → Litz」选择「蜜蜂记账」。"
    }
    fun addRecord(style:RecordStyle) {
        help=if(runCatching {style.pin(context)}.getOrDefault(false))"请在桌面确认添加"+style.label
            else "长按桌面空白处，在「小组件 → Litz」中选择"+style.label+"。"
    }
    fun addPlayer() {
        help=if(runCatching {PlaybackCard.pin(context)}.getOrDefault(false))"请在桌面确认添加随身听"
            else "长按桌面空白处，在「小组件 → Litz」中选择随身听。"
    }
    var previousCount by rememberSaveable { mutableIntStateOf(0) }
    fun addOps() {
        previousCount = opsIds.size
        val sent = runCatching { OpsWidget.pin(context) }.getOrDefault(false)
        adding = if (sent) "OPS" else ""
        help = if (sent) "请在桌面确认添加巡检与备份"
            else "长按桌面空白处，在「小组件 → Litz」中选择巡检与备份。"
    }
    val active = LocalParts.current
    val hosts = Device.visible(settings)
    val routes = listOf("样式库", "已在桌面", "刷新计划")
    val parts = (listOf(Part.AI, Part.READ_YOU) + ShelfCards.parts).filter { it in active }
    val moduleHealth =
        widgetModuleHealth(
            active,
            mapOf(
                Part.DEVICES to ((cards?.size ?: 0) + opsIds.size),
                Part.AI to quotaIds.size,
                Part.TRAFFIC to (trafficIds.size + ownedIds.size),
                Part.RSS to rssIds.size,
                Part.MUSIC to (musicIds.size + playbackIds.size + recordIds.values.sumOf { it.size }),
                Part.READER to readingIds.size,
                Part.READ_YOU to articleIds.size,
                Part.BEECOUNT to beeIds.size,
            ),
        )
    val installedCount = moduleHealth.sumOf { it.installed }
    var articleSettings by rememberSaveable(Part.READ_YOU in active) { mutableStateOf(false) }
    if (articleSettings && Part.READ_YOU in active)
        RssReaderHost(settings.pairing, null, start = ReaderStart.Cards) { articleSettings = false }
    LaunchedEffect(incomingWidget) {
        if (incomingWidget > 0) {
            if (Part.TRAFFIC in active && ShelfCards.hasTrafficCard(context, incomingWidget)) {
                choice = 1
                adjusting = incomingWidget
            }
            consumed()
        }
    }
    LaunchedEffect(owner, context, active, settings.nodeOptions, settings.fleet?.linked) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            WidgetListChanges.revision.collectLatest {
                try {
                    val ids =
                        system.getAppWidgetIds(
                            ComponentName(context, RemoteWidgetReceiver::class.java)
                        )
                    cards = ids.sorted().mapNotNull { readCard(context, it) }
                    readingIds =
                        system.getAppWidgetIds(ShelfCards.provider(context, Part.READER)).sorted()
                    trafficIds =
                        ShelfCards.ids(context, Part.TRAFFIC).sorted()
                    ownedIds = OwnedCards.ids(context).sorted()
                    quotaIds = system.getAppWidgetIds(QuotaWidgetProvider.component(context)).sorted()
                    rssIds = system.getAppWidgetIds(ShelfCards.provider(context, Part.RSS)).sorted()
                    musicIds = system.getAppWidgetIds(ShelfCards.provider(context, Part.MUSIC)).sorted()
                    articleIds = system.getAppWidgetIds(ComponentName(context, ReaderCardProvider::class.java)).sorted()
                    playbackIds = system.getAppWidgetIds(ComponentName(context, PlaybackCard::class.java)).sorted()
                    recordIds=RecordStyle.entries.associateWith { it.ids(context).sorted() }
                    opsIds = OpsWidget.ids(context).sorted()
                    beeIds = BeeWidget.ids(context)
                    if (adding == "OPS" && opsIds.size > previousCount) {
                        help = "巡检与备份已添加到桌面"
                        adding = ""
                    }
                    counts =
                        parts.associateWith {
                            when (it) {
                                Part.AI -> system.getAppWidgetIds(QuotaWidgetProvider.component(context)).size
                                Part.READ_YOU -> ReaderCards.count(context)
                                else -> ShelfCards.count(context, it)
                            }
                        }
                    counts.entries
                        .firstOrNull { it.key.name == adding && it.value > previousCount }
                        ?.let {
                            help = it.key.title + "已添加到桌面"
                            adding = ""
                        }
                    loadError = false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    loadError = true
                }
            }
        }
    }
    val pinScope = rememberCoroutineScope()
    fun pin(p: Part, reading: ReadingFace? = null, group:Boolean=false) {
        if (p == Part.READ_YOU) {
            articleSettings = true
            return
        }
        if (p == Part.READER && reading == null) {
            readingId = 0
            return
        }
        previousCount = counts[p] ?: 0
        adding = p.name
        fun request(updates: ReadingUpdates = ReadingUpdates()) {
            val sent = runCatching {
                if (p == Part.AI) QuotaWidgetProvider.pin(context, settings)
                else ShelfCards.pin(context, p, reading ?: ReadingFace(), group, updates)
            }.getOrDefault(false)
            help = if (sent) "请在桌面确认添加" else "长按桌面空白处，在「小组件 → Litz」里找到这张卡。"
        }
        if (p == Part.READER && reading?.kind == READING_FOLLOW) pinScope.launch {
            val updates = withContext(Dispatchers.IO) { ReadingUpdates.load(context) }
            if (adding == p.name && p.enabled(context)) request(updates)
        } else request()
    }
    if (readingId >= 0)
        EditReadingWidget(readingId, { readingId = -1 }) { face ->
            if (readingId == 0) pin(Part.READER, face)
            else BookWidgets.save(context, readingId, face)
            readingId = -1
        }
    LazyColumn(
        Modifier.fillMaxSize().testTag("widget-library-list"),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Heading(
                "小组件",
                ((if (Part.DEVICES in active) Face.entries.size else 0) +
                        (if (Part.DEVICES in active) 1 else 0) +
                        parts.size + (if (Part.TRAFFIC in active) 1 else 0) +
                        (if (Part.READER in active) 2 else 0))
                    .toString() +
                    " 款样式  ·  " +
                    installedCount +
                    " 张已添加",
            ) {
                if (parts.isNotEmpty() || Part.DEVICES in active)
                    Tool(Mark.ADD, "新增小组件", Color.White, Navy) {
                        showMenu = true
                        help = ""
                    }
            }
        }
        item {
            Options(routes, choice) {
                choice = it
                help = ""
            }
        }
        if (help.isNotEmpty()) item { Notice(help) }
        if (loadError) item { Notice("读取桌面列表失败，请返回重试。", true) }
        if (choice == 0) {
            if (Part.BEECOUNT in active) item { BeeWidgetSample(beeIds, false, ::addBee) }
            item { Small("点卡片打开对应功能，点右上角时间更新数据。设备卡和流量卡的左上角可以编辑。", lines = 3) }
            if (parts.isNotEmpty()) {
                item { Section("日常速览") }
                items(parts, key = { it.name }) { p ->
                    if (p == Part.READ_YOU) ArticleSample(counts[p] ?: 0) { pin(p) }
                    else FeatureCard(p, settings, counts[p] ?: 0, { pin(p) }, onSubscriptions)
                    if(p==Part.MUSIC){
                        Spacer(Modifier.height(12.dp))
                        PlaybackSample(playbackIds.size,::addPlayer)
                        RecordStyle.entries.forEach { style ->
                            RecordSample(style,recordIds[style].orEmpty(),false){addRecord(style)}
                        }
                    }
                    if(p==Part.TRAFFIC){
                        Spacer(Modifier.height(12.dp))
                        FeatureCard(p,settings,trafficIds.count{ShelfCards.isGroup(context,it)}, {pin(p,group=true)},onSubscriptions,true)
                        Spacer(Modifier.height(12.dp))
                        OwnedWidgetEntry()
                    }
                }
            }
            if (Part.DEVICES in active) {
                item { Section("设备监控") }
                item { OpsWidgetSample(opsIds.size, ::addOps) }
                if (hosts.isEmpty()) item { Notice("在设备管理中恢复或添加主机后即可制作设备卡。") }
                else
                    items(
                        listOf(
                            Face.GRAPH,
                            Face.BLOCKS,
                            Face.ORBIT,
                            Face.TERMINAL,
                            Face.PAPER,
                            Face.TABLE,
                        ),
                        key = { it.name },
                    ) { face ->
                        val max =
                            when (face) {
                                Face.GRAPH -> 3
                                Face.ORBIT -> 1
                                Face.PAPER,
                                Face.TERMINAL -> 2
                                else -> 4
                            }
                        val selection = hosts.sortedBy { it.node == "pc" }.take(max)
                        PanelBox(pad = 12, click = { edit(0, false, face) }) {
                            PlatePreview(
                                face,
                                widgetReadings(settings, selection),
                                Modifier.fillMaxWidth()
                                    .height(
                                        if (face == Face.GRAPH || face == Face.TABLE) 165.dp
                                        else 143.dp
                                    )
                                    .clip(RoundedCornerShape(20.dp)),
                                PlateStyle(),
                            )
                            Row(
                                Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Strong(face.title, 16)
                                    Small(face.subtitle)
                                }
                                FilledTonalButton(onClick = { edit(0, false, face) }) {
                                    Text("自定义")
                                }
                            }
                        }
                    }
            }
            if (parts.isEmpty() && Part.DEVICES !in active && Part.BEECOUNT !in active) item { Notice("请先在设置中启用想放到桌面的模块。") }
        } else if (choice == 1) {
            if (Part.BEECOUNT in active && beeIds.isNotEmpty()) item { BeeWidgetSample(beeIds, true, ::addBee) }
            if (Part.BEECOUNT !in active) items(beeIds, key = { "disabled-bee-$it" }) {
                DisabledCardRow(Part.BEECOUNT, "蜜蜂记账", "已隐藏账务数据", it) { openWidgetSettings(context) }
            }
            item { Section("管理桌面卡片", "刷新列表") { WidgetListChanges.invalidate() } }
            item {
                Small(
                    "移除卡片请在系统桌面长按对应卡片；这里保留原配置和重新启用路径，不会把未删除的桌面实例说成已移除。",
                    lines = 3,
                )
            }
            if(Part.MUSIC in active && playbackIds.isNotEmpty())
                item { PlaybackSample(playbackIds.size, ::addPlayer, playbackIds, true) }
            if(Part.MUSIC in active)RecordStyle.entries.forEach { style->
                val existing=recordIds[style].orEmpty()
                if(existing.isNotEmpty()) item { RecordSample(style,existing,true){addRecord(style)} }
            }
            if (moduleHealth.isEmpty())
                item { Shortcut(Mark.ADD, "还没有卡片", "浏览样式库，添加第一张") { choice = 0 } }
            if (Part.DEVICES in active)
                items(cards.orEmpty(), key = { it.id }) { card ->
                    val previewBox =
                        remember(card.id) {
                            widgetPreviewBox(
                                AppWidgetManager.getInstance(context).getAppWidgetOptions(card.id),
                                250f,
                                110f,
                            )
                        }
                    PanelBox(pad = 12) {
                        if (card.devices.isNotEmpty())
                            PlatePreview(
                                card.face,
                                widgetReadings(settings, card.devices),
                                Modifier.fillMaxWidth().aspectRatio(previewBox.aspectRatio),
                                card.style,
                            )
                        else Notice("这张卡的设备已隐藏，可重新选择。")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Strong(
                                card.style.title(card.face).ifEmpty { card.face.title },
                                15,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { edit(card.id, false, card.face) }) {
                                Text("编辑这张")
                            }
                            FilledTonalButton(onClick = { edit(card.id, true, card.face) }) {
                                Text("再加一张")
                            }
                        }
                    }
                }
            else items(cards.orEmpty(), key = { "disabled-device-" + it.id }) { card ->
                DisabledCardRow(Part.DEVICES, "设备监控", deviceCardSummary(card), card.id) {
                    openWidgetSettings(context)
                }
            }
            if (Part.TRAFFIC in active) items(ownedIds, key = { "owned-" + it }) { OwnedWidgetEntry(it) }
            else items(ownedIds, key = { "disabled-owned-" + it }) {
                DisabledCardRow(
                    Part.TRAFFIC,
                    "自有节点 · 双行流量",
                    "已保存节点选择或跟随前两台",
                    it,
                ) { openWidgetSettings(context) }
            }
            if (Part.DEVICES in active && opsIds.isNotEmpty())
                item { OpsWidgetSample(opsIds.size, ::addOps) }
            else if (Part.DEVICES !in active)
                items(opsIds, key = { "disabled-ops-" + it }) {
                    DisabledCardRow(Part.DEVICES, "巡检与备份", opsSummary(context), it) {
                        openWidgetSettings(context)
                    }
                }
            if (Part.TRAFFIC in active)
                items(trafficIds, key = { "traffic" + it }) { id ->
                    val rev by WidgetListChanges.revision.collectAsState()
                    val snapshot =
                        remember(rev, traffic, id) { ShelfCards.current(context, id, traffic) }
                    val fixed = ShelfCards.selection(context, id) != null
                    val art =
                        remember(snapshot) {
                            Board.render(context, 320f, 136f, 620000) {
                                shelf(Part.TRAFFIC, snapshot)
                            }
                        }
                    PanelBox(pad = 12) {
                        Image(
                            art.asImageBitmap(),
                            "节点流量",
                            Modifier.fillMaxWidth().aspectRatio(320f/136f),
                            contentScale = ContentScale.Fit,
                        )
                        Row(
                            Modifier.padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Small(if(snapshot.d==1)"多订阅 · "+snapshot.a+" 项" else if (fixed) "固定套餐" else "跟随首选", modifier = Modifier.weight(1f))
                            TextButton(onClick = { adjusting = id }) { Text("选择套餐") }
                            FilledTonalButton(onClick = { pin(Part.TRAFFIC,group=snapshot.d==1) }) { Text("再加一张") }
                        }
                    }
                }
            else items(trafficIds, key = { "disabled-traffic-" + it }) { id ->
                DisabledCardRow(
                    Part.TRAFFIC,
                    if (ShelfCards.isGroup(context, id)) "套餐余量 · 多订阅" else "节点流量",
                    trafficSummary(context, id),
                    id,
                ) {
                    openWidgetSettings(context)
                }
            }
            if (Part.READER in active)
                items(readingIds, key = { "read" + it }) { id ->
                    val rev by WidgetListChanges.revision.collectAsState()
                    val face = remember(id, rev) { BookWidgets.face(context, id) }
                    PanelBox(pad = 12) {
                        ReadingPreview(face)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Strong(face.label, 16, modifier = Modifier.weight(1f))
                            TextButton(onClick = { readingId = id }) { Text("编辑这张") }
                            FilledTonalButton(onClick = { readingId = 0 }) { Text("再加一张") }
                        }
                    }
                }
            else items(readingIds, key = { "disabled-read-" + it }) { id ->
                DisabledCardRow(Part.READER, "继续阅读", readingSummary(BookWidgets.face(context, id)), id) {
                    openWidgetSettings(context)
                }
            }
            if (Part.READ_YOU !in active)
                items(articleIds, key = { "disabled-article-" + it }) {
                    DisabledCardRow(Part.READ_YOU, "最新文章", "账号筛选、标题隐私与模式配置保留", it) {
                        openWidgetSettings(context)
                    }
                }
            if (Part.RSS !in active)
                items(rssIds, key = { "disabled-rss-" + it }) {
                    DisabledCardRow(Part.RSS, "订阅动态", "未读与服务摘要旧配置保留", it) {
                        openWidgetSettings(context)
                    }
                }
            if (Part.AI !in active)
                items(quotaIds, key = { "disabled-ai-" + it }) {
                    DisabledCardRow(Part.AI, "AI 订阅", "额度面板跟随当前账号订阅", it) {
                        openWidgetSettings(context)
                    }
                }
            if (Part.MUSIC !in active) {
                items(playbackIds, key = { "disabled-playback-" + it }) {
                    DisabledCardRow(Part.MUSIC, "随身听", "播放隐私与单卡配置保留", it) {
                        openWidgetSettings(context)
                    }
                }
                RecordStyle.entries.forEach { style ->
                    items(recordIds[style].orEmpty(), key = { "disabled-record-${style.name}-$it" }) { id ->
                        DisabledCardRow(
                            Part.MUSIC,
                            style.label,
                            "${style.label} · 隐私隐藏${if (RecordCards.hidden(context, id)) "开启" else "关闭"}" +
                                " · 增量样式${if (recordDetail(context, id)) "开启" else "关闭"}",
                            id,
                        ) { openWidgetSettings(context) }
                    }
                }
                items(musicIds, key = { "disabled-music-" + it }) {
                    DisabledCardRow(Part.MUSIC, "音乐入库", "队列摘要旧配置保留", it) {
                        openWidgetSettings(context)
                    }
                }
            }
            items(
                parts.filter { it != Part.TRAFFIC && it != Part.READER && (counts[it] ?: 0) > 0 },
                key = { it.name },
            ) { p ->
                if (p == Part.READ_YOU) ArticleSample(counts[p] ?: 0) { pin(p) }
                else FeatureCard(p, settings, counts[p] ?: 0, { pin(p) }, onSubscriptions)
            }
            item {
                OutlinedButton(onClick = { choice = 0 }, modifier = Modifier.fillMaxWidth()) {
                    Text("添加其他样式")
                }
            }
        } else item { RefreshSettings() }
    }
    if (showMenu)
        ModalBottomSheet(
            onDismissRequest = { showMenu = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Paper,
        ) {
            LazyColumn(
                Modifier.fillMaxWidth(),
                contentPadding = screenPadding,
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                item { Strong("新增小组件", 22) }
                items(parts, key = { it.name }) { p ->
                    val articles = p == Part.READ_YOU
                    Shortcut(p.mark, if (articles) "文章小组件" else p.title,
                        if (articles) "RSS 阅读 · 选择来源、状态与展示内容" else p.explanation, trailing = "添加") {
                        showMenu = false
                        pin(p)
                    }
                }
                if (Part.TRAFFIC in active) item { OwnedWidgetEntry(shortcut = true) }
                if (Part.DEVICES in active && hosts.isNotEmpty()) {
                    item { Section("自定义设备卡") }
                    items(Face.entries.toList(), key = { it.name }) { f ->
                        Shortcut(Mark.WIDGET, f.title, f.subtitle, f.accent, f.bg) {
                            showMenu = false
                            edit(0, false, f)
                        }
                    }
                }
                if (parts.isEmpty() && hosts.isEmpty()) item { Notice("请先在设备管理中恢复要显示的设备。") }
            }
        }
    if (adjusting>0) key(adjusting) {
        val group=remember {ShelfCards.isGroup(context,adjusting)}
        val all=traffic.traffic
        var selected by remember {mutableStateOf(ShelfCards.selection(context,adjusting)?.split(',').orEmpty().filter { id->all.any { it.id==id } })}
        AlertDialog(
            onDismissRequest={adjusting=0},
            title={Strong(if(group)"选择显示的套餐" else "这张卡优先显示",19)},
            text={
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(7.dp)){
                    if(group)Small("按勾选顺序显示，最多 6 项。未勾选时跟随列表，尺寸不足时会标出其余数量。",lines=4)
                    Row(Modifier.fillMaxWidth().clickable{selected=emptyList()}.padding(vertical=12.dp),verticalAlignment=Alignment.CenterVertically){
                        Strong(if(group)"自动跟随全部订阅" else "跟随桌面首选",16,Lime,Modifier.weight(1f))
                        if(selected.isEmpty())Glyph(Mark.DONE,Lime,18.dp)
                    }
                    all.forEach{pkg->
                        val rank=selected.indexOf(pkg.id)
                        val enabled=!group||selected.size<6||rank>=0
                        Row(Modifier.fillMaxWidth().clickable(enabled=enabled){
                            selected=if(!group) listOf(pkg.id) else if(rank>=0)selected-pkg.id else selected+pkg.id
                        }.padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
                            Column(Modifier.weight(1f)){
                                Strong(pkg.label,16,if(enabled)Print else Quiet)
                                Small(pkg.left+"  ·  "+expiryLabel(pkg.expires,System.currentTimeMillis()/1000))
                            }
                            if(rank>=0)Tag(if(group)(rank+1).toString() else "首选",Iris,SoftSea)
                            else if(group)Checkbox(false,null,enabled=enabled)
                        }
                    }
                }
            },
            dismissButton={TextButton({adjusting=0}){Text("取消")}},
            confirmButton={Button({
                if(ShelfCards.hasTrafficCard(context,adjusting))ShelfCards.choose(context,adjusting,selected.joinToString(",").ifEmpty{null})
                adjusting=0
            }){Text("应用到这张卡")}},
        )
    }
}

@Composable
private fun ArticleSample(installed: Int, edit: () -> Unit) {
    val context = LocalContext.current
    val revision by WidgetListChanges.revision.collectAsState()
    val sample = remember(context, revision) { ReaderCards.sample(context) }
    PanelBox(pad = 12, click = edit) {
        Column(Modifier.fillMaxWidth().heightIn(min = 124.dp).testTag("article-widget-preview")
            .background(Color(0xff102d3e), Corners).padding(horizontal = 17.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.Center) {
            Strong(sample.title, 15, Color(0xff8fe5d6))
            Spacer(Modifier.height(3.dp))
            if (sample.message != null) {
                Text(sample.message, color = Color(0xfff2fafd), fontSize = 13.sp, lineHeight = 19.sp, maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            } else {
                for (line in sample.lines.take(2)) {
                    Text(line.title, color = Color(0xfff2fafd), fontSize = 13.sp, lineHeight = 18.sp,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(site.litzs.pulse.rss.readerRowMeta(line), color = Color(0xffabded3), fontSize = 10.sp,
                        lineHeight = 14.sp, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 7.dp, start = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Strong("文章小组件", 16, lines = 2)
                Small(if (installed > 0) "已添加 " + installed + " 张 · 共用当前账号设置" else "最新文章 · 按源频率更新 · 可设 5/15 条")
            }
            FilledTonalButton(edit, Modifier.testTag("rss-widget-settings")) {
                Text(if (installed > 0) "管理" else "配置并添加")
            }
        }
    }
}

@Composable
private fun FeatureCard(
    p: Part,
    s: SettingsState,
    installed: Int,
    add: () -> Unit,
    ai: () -> Unit,
    group:Boolean=false,
) {
    val c = LocalContext.current
    val source=rememberHighlight(p)
    val g=if(!group)source else if(source.traffic.isNotEmpty())source.copy(d=1)
        else Glimpse(d=1,traffic=listOf(
            TrafficSummary("套餐 A","42 GiB",.42f,null,"100 GiB",0,false,"a"),
            TrafficSummary("套餐 B","78 GiB",.78f,null,"100 GiB",0,false,"b")
        ))
    val list = s.visibleSubscriptions
    val now = if (p == Part.AI) quotaDisplayTime(list) else 0L
    val failures = if (p == Part.AI) s.quotaFailures else emptySet()
    val ratio = 320f / (if (p == Part.AI) 137f else 132f)
    PanelBox(pad = 12) {
        BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(ratio)
            .clip(RoundedCornerShape(19.dp)).background(if (p==Part.AI) Color(0xff29324b) else Paper)) {
            val w=maxWidth.value
            val h=maxHeight.value
            val bmp=remember(g,p,list,w,h,now,failures) {
                Board.render(c,w,h,950000) {
                    when(p){
                        Part.AI -> quota(list, list.any { it.id != "qwen" }, now, failures)
                        Part.READER -> reading(c,ReadingFace(),g)
                        else -> shelf(p,g)
                    }
                }
            }
            Image(bmp.asImageBitmap(),p.title,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 7.dp, start = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Strong(if(group)"套餐余量 · 多订阅" else p.title, 16)
                Small(
                    if(group && source.traffic.isEmpty())"示例数据 · 可同时选择多项"
                    else if(group)"单卡最多显示六项"
                    else if (installed > 0) "已添加 " + installed + " 张"
                    else
                        when (p) {
                            Part.AI -> "额度与重置时间"
                            Part.READER -> "续读、摘录与七日足迹"
                            Part.RSS -> "分类未读与服务健康"
                            Part.TRAFFIC -> "剩余流量与到期日期"
                            else -> "飞牛入库状态"
                        }
                )
            }
            if (p == Part.AI) TextButton(onClick = ai) { Text("选服务") }
            FilledTonalButton(onClick = add) { Text(if (installed > 0) "再加一张" else "添加") }
        }
    }
}

@Composable
internal fun CardEditor(
    settings: SettingsState,
    source: Int,
    duplicate: Boolean,
    template: Face,
    done: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editing = source > 0 && !duplicate
    var original by remember(source) { mutableStateOf<DesktopCard?>(null) }
    var missing by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source) {
        if (source > 0) {
            original =
                try {
                    readCard(context, source)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            missing = original == null
        }
    }
    if (source > 0 && original == null) {
        if (missing) Text("桌面上找不到这张卡片，请返回刷新列表。", Modifier.padding(20.dp))
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    var faceName by rememberSaveable { mutableStateOf((original?.face ?: template).name) }
    val face = Face.valueOf(faceName)
    var devices by rememberSaveable {
        mutableStateOf<List<String>>(
            ArrayList(
                (original?.devices?.takeIf { it.isNotEmpty() }
                        ?: Device.visible(settings)
                            .sortedBy { it.node == "pc" }
                            .take(
                                when (template) {
                                    Face.ORBIT -> 1
                                    Face.PAPER,
                                    Face.TERMINAL -> 2
                                    Face.GRAPH -> 3
                                    else -> 4
                                }
                            ))
                    .map { it.name }
            )
        )
    }
    var style by
        rememberSaveable(stateSaver = PlateStyle.saver) {
            mutableStateOf(original?.style ?: PlateStyle())
        }
    var saving by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf("") }
    var idsBefore by rememberSaveable { mutableStateOf<IntArray?>(null) }
    fun installedIds() =
        AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, RemoteWidgetReceiver::class.java))
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(idsBefore, owner) {
        val before = idsBefore ?: return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            WidgetListChanges.revision.collect {
                if (installedIds().any { it !in before }) {
                    message = "已添加到桌面。点卡片左上角可以继续编辑。"
                    idsBefore = null
                }
            }
        }
    }
    val rows = widgetReadings(settings, Device.visible(settings).filter { it.name in devices })
    val previewBox =
        remember(source) {
            val options =
                if (source > 0) AppWidgetManager.getInstance(context).getAppWidgetOptions(source) else Bundle()
            widgetPreviewBox(options, 250f, 110f)
        }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 6.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (editing) "编辑这张卡片" else if (duplicate) "再加一张" else "新增设备卡片",
                fontWeight = FontWeight.Bold,
                fontSize = 26.sp,
                color = Print,
            )
            if (duplicate) Text("已复制原卡片的样式和设备，修改只影响新卡片。", color = Quiet)
            PlatePreview(
                face,
                rows,
                Modifier.fillMaxWidth().aspectRatio(previewBox.aspectRatio).clip(RoundedCornerShape(18.dp))
                    .testTag("card-editor-preview"),
                style,
            )
            Text("显示设备  ·  ${devices.size} / 6", fontWeight = FontWeight.Bold)
            Column {
                Device.visible(settings).chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { d ->
                            val checked = d.name in devices
                            FilterChip(
                                checked,
                                {
                                    devices =
                                        ArrayList(
                                            if (checked) devices - d.name else devices + d.name
                                        )
                                },
                                label = { Text((if (checked) "✓  " else "") + d.short) },
                                enabled = if (checked) devices.size > 1 else devices.size < 6,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            Text("卡片样式", fontWeight = FontWeight.Bold)
            Column {
                Face.entries.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { f ->
                            FilterChip(
                                face == f,
                                { faceName = f.name },
                                label = { Text((if (face == f) "✓  " else "") + f.title) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            StyleControls(style, face in listOf(Face.PAPER, Face.ORBIT, Face.TERMINAL)) {
                style = it
            }
            Spacer(Modifier.height(10.dp))
        }
        if (message.isNotBlank())
            Text(message, Modifier.padding(vertical = 7.dp), fontSize = 14.sp, color = Quiet)
        Button(
            enabled = !saving && rows.isNotEmpty(),
            onClick = {
                if (editing) {
                    saving = true
                    scope.launch {
                        try {
                            val id = GlanceAppWidgetManager(context).getGlanceIdBy(source)
                            require(
                                AppWidgetManager.getInstance(context)
                                    .getAppWidgetInfo(source)
                                    ?.provider ==
                                    ComponentName(context, RemoteWidgetReceiver::class.java)
                            )
                            updateAppWidgetState(context, id) { p ->
                                style.save(p)
                                p[faceKey] = faceName
                                p[devicesKey] = devices.toSet()
                                p[manuallyConfigured] = true
                            }
                            RemoteWidget().update(context, id)
                            WidgetListChanges.invalidate()
                            done()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            message = "无法更新，请返回刷新桌面列表。"
                        } finally {
                            saving = false
                        }
                    }
                } else {
                    idsBefore = installedIds()
                    val sent =
                        runCatching { addToDesktop(context, face, rows, style) }.getOrDefault(false)
                    message =
                        if (sent) "请在系统窗口确认。若未弹窗，可点下方「手动添加」。"
                        else manualCard(context, face, rows, style)
                }
            },
            modifier = Modifier.fillMaxWidth().height(50.dp),
        ) {
            Text(if (editing) "保存到这张卡片" else "添加到桌面")
        }
        if (!editing)
            TextButton(
                onClick = {
                    idsBefore = installedIds()
                    message = manualCard(context, face, rows, style)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("手动添加")
            }
    }
}

@Composable
private fun PlaybackSample(count:Int,add:()->Unit,ids:List<Int> = emptyList(),manage:Boolean=false) {
    val c=LocalContext.current
    PanelBox(color=Panel,pad=14) {
        Row(Modifier.fillMaxWidth().testTag("playback-widget-preview").clip(Corners).background(Navy).padding(13.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(site.litzs.pulse.R.drawable.player_disk),
                null,Modifier.size(46.dp))
            Column(Modifier.weight(1f)) {Strong("随身听",17,Foam);Small("从上次的位置继续",Cloud)}
            Glyph(Mark.PLAY,Foam,22.dp)
            Glyph(Mark.NEXT,Foam,18.dp)
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Small(
                "播放控制 · " + (if(count>0) "桌面已有 $count 张" else "4 × 1") +
                    (if(!manage) " · 可选增量样式" else ""),
                Tide,
                Modifier.weight(1f),
            )
            TextButton(add){Text(if(count==0)"添加到桌面" else "再加一张")}
        }
        if(manage) ids.forEachIndexed { i,id ->
            var detail by remember(id) { mutableStateOf(PlaybackCard.playbackDetail(c,id)) }
            BookSwitch("第 ${i+1} 张 · 增量样式", detail, "空间足够时追加专辑、队列序号等真实信息") {
                detail=it
                PlaybackCard.setPlaybackDetail(c,id,it)
            }
        }
    }
}

@Composable
private fun RecordSample(style:RecordStyle,ids:List<Int>,manage:Boolean,add:()->Unit) {
    val c=LocalContext.current
    val album=style==RecordStyle.ALBUM
    PanelBox(color=Panel,pad=14) {
        Column(Modifier.fillMaxWidth().testTag("record-widget-preview-${style.name}").clip(RoundedCornerShape(23.dp))
            .background(androidx.compose.ui.graphics.Brush.linearGradient(if(album)
                listOf(Color(0xff392f44),Color(0xff95543c)) else listOf(Color(0xff142f39),Color(0xff1a504a))))
            .padding(16.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                if(album) {
                    androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(site.litzs.pulse.R.drawable.player_disk),
                        null,Modifier.size(94.dp))
                    Spacer(Modifier.width(16.dp))
                }
                Column(Modifier.weight(1f)) {
                    if(album)Small("LP    01   /   06",Apricot)
                    Strong(if(album)"潮汐信笺" else "有一只小小的白船",19,Color.White,lines=2)
                    Small(if(album)"十二月的回声" else "绕过长满青草的岛屿",if(album)Apricot else Foam)
                    Row(Modifier.fillMaxWidth().padding(top=11.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(17.dp)) {
                        if(!album)Small("潮汐信笺",Apricot,Modifier.weight(1f),lines=1)
                        Box(Modifier.graphicsLayer {scaleX=-1f}) {Glyph(Mark.NEXT,Color.White,17.dp)}
                        Glyph(Mark.PLAY,Foam,22.dp)
                        Glyph(Mark.NEXT,Color.White,17.dp)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Small(style.label+"  ·  4 × 2" + (if(manage) "" else "  ·  可选增量样式"),Tide,Modifier.weight(1f))
            TextButton(add){Text(if(ids.isEmpty())"添加到桌面" else "再加一张")}
        }
        if(manage) {
            val prefs=MusicRoutes.prefs(c)
            if(prefs.getBoolean("hide-song",false))Small("音乐设置已统一隐藏播放资料。",Copper)
            ids.forEachIndexed { i,id ->
                var on by remember(id) { mutableStateOf(prefs.getBoolean("hide-record-$id",false)) }
                var detail by remember(id) { mutableStateOf(recordDetail(c,id)) }
                BookSwitch("第 ${i+1} 张 · 隐私模式",on,"隐藏歌曲、歌词与专辑图片") {
                    on=it
                    setRecordHidden(c,id,it)
                }
                BookSwitch("第 ${i+1} 张 · 增量样式",detail,"空间足够时追加下一首或歌手/专辑信息") {
                    detail=it
                    RecordCards.setRecordDetail(c,id,it)
                }
            }
        }
    }
}
