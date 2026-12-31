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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.*
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import kotlinx.coroutines.launch

internal enum class Destination(
    val title: String,
    val action: String? = null,
    val part: Part? = null,
) {
    HOME("首页"),
    DEVICES("设备", "site.litzs.pulse.OPEN_DEVICES", Part.DEVICES),
    PROVIDERS("添加订阅", null, Part.AI),
    AI("AI 订阅", "site.litzs.pulse.OPEN_AI", Part.AI),
    CARD("卡片编辑", "site.litzs.pulse.EDIT_CARD", Part.DEVICES),
    WIDGETS("小组件", "site.litzs.pulse.OPEN_WIDGETS"),
    RSS("订阅维护", "site.litzs.pulse.OPEN_RSS", Part.RSS),
    TRAFFIC("节点管理", "site.litzs.pulse.OPEN_TRAFFIC", Part.TRAFFIC),
    HEALTH("服务健康", "site.litzs.pulse.OPEN_HEALTH", Part.RSS),
    VIDEOS("视频订阅", "site.litzs.pulse.OPEN_VIDEOS", Part.RSS),
    TOOLS("电脑工具", "site.litzs.pulse.OPEN_COMPUTER_TOOLS", Part.TOOLS),
    LIBRARY("工具组", "site.litzs.pulse.OPEN_LIBRARY"),
    MUSIC("音乐库", "site.litzs.pulse.OPEN_MUSIC", Part.MUSIC),
    BOOKS("书架", "site.litzs.pulse.OPEN_BOOKS", Part.READER),
    READING("继续阅读", "site.litzs.pulse.OPEN_READING", Part.READER),
    BLOG("博客工作室", "site.litzs.pulse.OPEN_BLOG", Part.BLOG),
    ABOUT("关于 Litz"),
    UPDATES("应用更新", "site.litzs.pulse.OPEN_UPDATES"),
    MODULES("模块与导航", "site.litzs.pulse.OPEN_MODULES"),
    SCHEDULE("刷新与提醒", "site.litzs.pulse.OPEN_SCHEDULE"),
    SETTINGS("设置", "site.litzs.pulse.OPEN_SETTINGS"),
    CONNECTION("账号设置", "site.litzs.pulse.OPEN_CONNECTION"),
    MANAGE("设备管理", "site.litzs.pulse.OPEN_MANAGE", Part.DEVICES),
    DETAIL("设备详情", null, Part.DEVICES),
    GATEWAY("飞牛网关", null, Part.DEVICES),
    NAS("飞牛 NAS", null, Part.DEVICES),
    OPS("巡检与备份", "site.litzs.pulse.OPEN_OPS", Part.DEVICES),
    OPS_BACKUP("备份中心", null, Part.DEVICES),
    OPS_SETTINGS("巡检设置", null, Part.DEVICES),
    INTERESTS("收藏夹", "site.litzs.pulse.OPEN_INTERESTS", Part.INTERESTS),
    READ_YOU("RSS 阅读", "site.litzs.pulse.OPEN_READ_YOU", Part.READ_YOU),
    RSS_RESUME("继续读文章", null, Part.READ_YOU),
    BEECOUNT("蜜蜂记账", site.litzs.pulse.widget.BeeWidget.OPEN, Part.BEECOUNT);

    companion object {
        fun fromAction(action: String?) =
            entries.find { action != null && it.action == action } ?: HOME
    }
}

internal fun Set<Part>.accessible(dest: Destination): Boolean =
    when (dest) {
        Destination.LIBRARY -> true
        else -> dest.part == null || dest.part in this
    }

@Composable
internal fun PairingBanner(click: () -> Unit) {
    PanelBox(color=Navy,pad=0,click=click) {
        Box(Modifier.fillMaxWidth().height(146.dp)){
            Image(androidx.compose.ui.res.painterResource(site.litzs.pulse.R.drawable.art_coast),
                contentDescription=null,modifier=Modifier.matchParentSize(),
                contentScale=androidx.compose.ui.layout.ContentScale.Crop)
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                listOf(Color(0xFA10383B),Color(0xCC163A3E),Color(0x10183742)))))
            Column(Modifier.padding(19.dp),verticalArrangement=Arrangement.spacedBy(7.dp)){
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)){
                    Dot(Foam)
                    Small("仅本机使用",Foam)
                }
                Strong("连接自己的服务器",21,Color.White)
                Small("主机监控、用量与 RSS",Color.White)
                Row(verticalAlignment=Alignment.CenterVertically){
                    Strong("前往配对",14,Foam)
                    Glyph(Mark.NEXT,Foam,15.dp)
                }
            }
        }
    }
}

@Composable
internal fun Vinyl(modifier: Modifier = Modifier, accent: Color = Apricot) {
    Canvas(modifier) {
        val r = size.minDimension / 2
        drawCircle(
            Brush.linearGradient(listOf(Color(0xff475569), Color(0xff15202e), Color(0xff34435c))),
            r,
        )
        for (i in 1..12) drawCircle(
            Color.White.copy(alpha = .11f),
            r * (.38f + i * .045f),
            style = Stroke(r * .009f),
        )
        drawArc(Color.White.copy(alpha = .12f), -87f, 37f, true)
        drawArc(Color.White.copy(alpha = .1f), 96f, 34f, true)
        drawCircle(accent, r * .39f)
        drawCircle(Color.White.copy(alpha = .45f), r * .31f, style = Stroke(r * .018f))
        drawCircle(Navy, r * .08f)
    }
}

@Composable
internal fun BookArt(g: Glimpse, defaultTitle: String = "书房") {
    val c = androidx.compose.ui.platform.LocalContext.current
    val id = ReaderStore.last(c).takeUnless {site.litzs.pulse.reader.ShelfFolders.hidden(c,it)}.orEmpty()
    val cover by
        produceState<android.graphics.Bitmap?>(null, id, g.at) {
            value = null
            if (id.isBlank()) return@produceState
            value =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                            android.graphics.BitmapFactory.decodeFile(
                                java.io.File(ReaderStore.folder(c, id), "widget-cover").path
                            )
                        }
                        .getOrNull()
                }
        }
    val clipped = RoundedCornerShape(2.dp, 5.dp, 5.dp, 2.dp)
    val title = g.title.ifBlank { defaultTitle }
    Box(Modifier.size(124.dp, 86.dp), contentAlignment = Alignment.Center) {
        for (i in listOf(1, -1, 0)) {
            Box(
                Modifier.offset(x = (i * 24).dp, y = if (i == 0) 0.dp else 3.dp)
                    .graphicsLayer {
                        rotationZ = i * 13f
                        shadowElevation = 3.dp.toPx()
                        shape = clipped
                        clip = true
                    }
                    .size(if (i == 0) 50.dp else 43.dp, if (i == 0) 74.dp else 65.dp)
            ) {
                val image = cover
                if (i == 0 && image != null)
                    androidx.compose.foundation.Image(
                        image.asImageBitmap(),
                        null,
                        Modifier.fillMaxSize(),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    )
                else {
                    BookLandscape(title.hashCode() + i, Modifier.fillMaxSize())
                    if (i == 0 && title.isNotBlank())
                        Text(
                            title,
                            Modifier.padding(start = 5.dp, top = 6.dp, end = 2.dp),
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            color = Color.White,
                            fontFamily = site.litzs.pulse.ui.theme.WenKai,
                            maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                }
                Box(
                    Modifier.width(5.dp)
                        .fillMaxHeight()
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color.Black.copy(.28f),
                                    Color.White.copy(.14f),
                                    Color.Transparent,
                                )
                            )
                        )
                )
            }
        }
    }
}

@Composable
internal fun HubTile(p: Part, g: Glimpse, modifier: Modifier = Modifier, click: () -> Unit) {
    val music = p == Part.MUSIC
    PanelBox(modifier, pad = 14, click = click) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Glyph(p.mark, if (music) Copper else Tide, 19.dp)
            Spacer(Modifier.width(7.dp))
            Strong(if (music) "音乐库" else "阅读", 16, modifier = Modifier.weight(1f), lines = 2)
            Glyph(Mark.NEXT, Quiet, 15.dp)
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(96.dp).clip(RoundedCornerShape(15.dp))
            .background(if (music) SoftOrange else SoftSea), contentAlignment = Alignment.Center) {
            if (music) Vinyl(Modifier.size(78.dp)) else BookArt(g)
        }
        Spacer(Modifier.height(9.dp))
        Strong(
            if (music) (if (g.at > 0) g.c.toString() + " 首已入库" else "搜索与下载")
            else g.title.ifBlank { "导入或在线找书" },
            14,
        )
        Small(
            if (music) g.note.ifBlank { "网易云收藏" }
            else if (g.at > 0) "已读 " + g.a + "%  ·  " + g.b + " 本书" else "小说、漫画与文档",
            Print.copy(alpha = .74f),
            lines = 1,
        )
    }
}

@Composable
internal fun Shortcut(
    mark: Mark?,
    title: String,
    sub: String = "",
    tint: Color = Lime,
    fill: Color = SoftBlue,
    trailing: String = "",
    click: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(21.dp))
            .background(Panel)
            .clickable(onClick = click)
            .padding(15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        mark?.let { Badge(it, tint, fill) }
        Column(Modifier.weight(1f)) {
            Strong(title, 16)
            if (sub.isNotBlank()) Small(sub)
        }
        if (trailing.isNotBlank()) Strong(trailing, 16, tint)
        Glyph(Mark.NEXT, Quiet, 15.dp)
    }
}

/** Pinning devices in place of the library must not strand the two content feeds. */
@Composable
private fun ContentAccess(parts: List<Part>, open: (Destination) -> Unit) {
    @Composable fun Link(part: Part, modifier: Modifier) {
        val rss = part == Part.RSS
        val accent = if (rss) Copper else Plum
        Row(modifier.heightIn(min = 58.dp).testTag("home-open-" + part.name)
            .clip(RoundedCornerShape(19.dp)).background(if (rss) SoftOrange else SoftPlum)
            .clickable(role = Role.Button) { open(part.landing) }
            .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(part.mark, accent, 22.dp)
            Strong(part.menuName, 16, Print, Modifier.weight(1f), lines = 2)
            Glyph(Mark.NEXT, accent, 15.dp)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < 315.dp || LocalDensity.current.fontScale > 1.28f
        if (narrow) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            parts.forEach { Link(it, Modifier.fillMaxWidth()) }
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            parts.forEach { Link(it, Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun LibraryReaderAccess(open: (Destination) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(Corners).background(Panel)) {
        val stacked = maxWidth / LocalDensity.current.fontScale < 265.dp
        @Composable fun Entry(modifier: Modifier) {
            Row(modifier.testTag("library-open-READ_YOU")
                .clickable(role = Role.Button, onClickLabel = "打开最新文章") { open(Destination.READ_YOU) }
                .heightIn(min = 74.dp).padding(start = 15.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Badge(Mark.NOTE, Tide, SoftSea)
                Strong("RSS 阅读", 16, lines = Int.MAX_VALUE)
            }
        }
        @Composable fun Resume(modifier: Modifier) {
            Row(modifier.testTag("library-resume-READ_YOU").clip(CircleShape).background(SoftSea)
                .clickable(role = Role.Button, onClickLabel = "继续上篇或打开最新文章") { open(Destination.RSS_RESUME) }
                .heightIn(min = 48.dp).padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Strong("接着读", 15, Tide)
                Glyph(Mark.NEXT, Tide, 14.dp)
            }
        }
        if (stacked) Column {
            Entry(Modifier.fillMaxWidth())
            Resume(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp))
        } else Row(Modifier.fillMaxWidth().padding(end = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Entry(Modifier.weight(1f))
            Resume(Modifier)
        }
    }
}

@Composable
private fun ToolPair(
    left: @Composable (Modifier) -> Unit,
    right: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth / LocalDensity.current.fontScale < 282.dp) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                left(Modifier.fillMaxWidth())
                right(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                left(Modifier.weight(1f).fillMaxHeight())
                right(Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun ServiceTool(
    modifier: Modifier, title: String, mark: Mark, tint: Color, background: Color,
    value: String?, tag: String, open: () -> Unit,
) {
    PanelBox(modifier.testTag(tag), pad = 15, click = open) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Badge(mark, tint, background, 40.dp)
            Spacer(Modifier.weight(1f))
            Glyph(Mark.NEXT, Quiet, 16.dp)
        }
        Spacer(Modifier.height(12.dp))
        Strong(title, 16, lines = Int.MAX_VALUE)
        if (!value.isNullOrBlank()) {
            Spacer(Modifier.height(3.dp))
            Strong(value, 14, tint, lines = Int.MAX_VALUE)
        }
    }
}

@Composable
private fun SubscriptionTools(rss: Glimpse, open: (Destination) -> Unit) {
    val serviceState = if (rss.services > 0) "${rss.ready} / ${rss.services} 就绪" else null
    val channels = if (rss.videoCount > 0) "${rss.videoCount} 个频道" else null
    val warning = rss.ready < rss.services
    ToolPair(
        left = {
            ServiceTool(it, "服务健康", Mark.CHART, if (warning) Copper else Tide,
                if (warning) SoftOrange else SoftSea, serviceState, "library-service-health") {
                open(Destination.HEALTH)
            }
        },
        right = {
            ServiceTool(it, "视频订阅", Mark.PLAY, Lime, SoftBlue, channels, "library-video-subscriptions") {
                open(Destination.VIDEOS)
            }
        },
    )
}

@Composable
internal fun Workspace(
    settings: SettingsState,
    status: PulseUi,
    open: (Destination) -> Unit,
    library: Boolean = false,
    visible: Boolean = true,
    onUpdate: (HomeUpdateTarget) -> Unit = {},
) {
    val docks = LocalDock.current
    val enabled = LocalParts.current
    val active = if (library) enabled.filterNot { it.landing in docks }.toSet() else enabled
    val rss = if (library) rememberHighlight(Part.RSS) else Glimpse()
    val music = if (library) rememberHighlight(Part.MUSIC) else Glimpse()
    val book = rememberHighlight(Part.READER)
    val news = rememberHomeUpdates(!library && visible)
    val visit = rememberHomeVisit(news, onUpdate)
    val alerts = if (!library && Part.DEVICES in active && !settings.localOnly)
        homeDeviceAlerts(settings) else emptyList()
    val panel = if (library && Part.DEVICES in enabled)
        rememberOnlinePanel(settings, visible) { open(Destination.CONNECTION) } else null
    val media = Part.MUSIC in active || Part.READER in active
    val reminders = Part.TOOLS in active && settings.reminders.isNotEmpty()
    val utilities = Part.AI in active || reminders
    val omitted = if (Destination.LIBRARY in docks) emptyList() else
        listOf(Part.RSS, Part.INTERESTS).filter { it in active && it.landing !in docks }
    WorkspaceList(library) { height ->
        // Budget the space left by the actual dock, system bars and split-screen window.
        // A large font, extra notices or an expanded group may still scroll.
        val reserved = 12 + (if (Destination.LIBRARY !in docks) 48 else 34) +
            (if (media) 148 + 62 + 14 else 0) +
            (if (omitted.isNotEmpty()) 63 else 0) +
            (if (Part.READ_YOU !in active) 0 else if (news.any { it.daily }) 145 else 55) +
            (if (utilities) 67 else 0) + alerts.size * 59 + 61
        val room = height - reserved
        if (library) {
            if (Part.READ_YOU in enabled) item(key = "article-entry") { LibraryReaderAccess(open) }
        } else {
            item(key = "date") { HomeDate(Destination.LIBRARY !in docks, open) }
            if (Part.MUSIC in active || Part.READER in active) {
                item(key = "listen-read") { ListenAndRead(active, book, visible, open) }
            }
            if (omitted.isNotEmpty()) item(key = "content-entry") { ContentAccess(omitted, open) }
            if (Part.READ_YOU in active) item(key = "article-entry") { DailyReading(news, open, visit) }
            if (news.any { !it.daily }) item(key = "following") { Following(news, visit, room) }
            if (utilities) item(key = "utilities") {
                HomeUtilities(settings, Part.AI in active, reminders, open)
            }
        }
        if (!library && alerts.isNotEmpty())
            item(key = "device-alerts") { DeviceAlerts(alerts, open) }
        if (!library && media)
            item(key = "activity") { ActivityTimeCard(open) }
        if (library && Part.TRAFFIC in active) item { TrafficEntry { open(Destination.TRAFFIC) } }
        if (library && active.any { it == Part.READER || it == Part.MUSIC }) {
            item {
                when {
                    Part.MUSIC !in active -> HubTile(Part.READER, book) { open(Destination.BOOKS) }
                    Part.READER !in active -> HubTile(Part.MUSIC, music) { open(Destination.MUSIC) }
                    else -> ToolPair(
                        left = { HubTile(Part.MUSIC, music, it) { open(Destination.MUSIC) } },
                        right = { HubTile(Part.READER, book, it) { open(Destination.BOOKS) } },
                    )
                }
            }
        }
        if (library && book.title.isNotBlank() && Part.READER in active)
            item {
                Shortcut(
                    Mark.BOOKMARK,
                    "继续阅读",
                    book.title,
                    Plum,
                    SoftPlum,
                    book.a.toString() + "%",
                ) {
                    open(Destination.READING)
                }
            }
        if (library && Part.RSS in active)
            item {
                Shortcut(
                    Mark.RSS,
                    "RSS 订阅",
                    tint = Copper,
                    fill = SoftOrange,
                    trailing = if (rss.at > 0 && rss.b > 0) "${rss.b} 异常" else "",
                ) {
                    open(Destination.RSS)
                }
            }
        if (library && Part.RSS in active)
            item { SubscriptionTools(rss, open) }
        if (panel != null) item(key = "online-panels") {
            ToolPair(
                left = {
                    ServiceTool(it, OnlinePanel.FLEET.title, Mark.SERVER, Lime, SoftBlue,
                        "服务器监控", "library-fleet") { panel(OnlinePanel.FLEET) }
                },
                right = {
                    ServiceTool(it, OnlinePanel.LOGAN.title, Mark.DEVICE, Tide, SoftSea,
                        "飞牛概览", "library-logan") { panel(OnlinePanel.LOGAN) }
                },
            )
        }
        if (library && Part.INTERESTS in active) item {
            Shortcut(Mark.BOOKMARK, "收藏夹", tint = Plum, fill = SoftPlum) {
                open(Destination.INTERESTS)
            }
        }
        if (library && Part.BLOG in active) item {
            Shortcut(Mark.EDIT,"博客工作室", tint = Tide, fill = SoftSea) { open(Destination.BLOG) }
        }
        if(library){
            val other = active.filter { it !in listOf(Part.MUSIC,Part.READER,Part.RSS,Part.BLOG,Part.INTERESTS,Part.READ_YOU,Part.TRAFFIC) }
            if(other.isNotEmpty()) item { Section("更多模块") }
            items(other){p->Shortcut(p.mark,p.title){open(p.landing)}}
            if(active.isEmpty()) item {Shortcut(Mark.SETTINGS,"管理模块"){open(Destination.MODULES)}}
        }
        if (!library && active.isEmpty())
            item { HomeLink(Mark.SETTINGS, "启用模块") { open(Destination.MODULES) } }
        if (!library && active.isNotEmpty() && active.none {
                it in listOf(Part.MUSIC, Part.READER, Part.READ_YOU, Part.AI)
            } && news.isEmpty() && alerts.isEmpty() && Destination.LIBRARY in docks)
            item { HomeLink(Mark.LIBRARY, "工具组") { open(Destination.LIBRARY) } }
    }
}

@Composable
private fun WorkspaceList(library: Boolean, content: LazyListScope.(Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight.value.toInt()
        LazyColumn(
            Modifier.fillMaxSize().testTag(if (library) "library-list" else "home-list"),
            contentPadding = if (library) screenPadding else PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(if (library) 12.dp else 7.dp),
        ) { content(height) }
    }
}

@Composable
internal fun QuotaDetail(settings: SettingsState, now: Long, open: () -> Unit) {
    val subs = settings.visibleSubscriptions
    val failures = settings.quotaFailures
    PanelBox(click = open, pad = 12) {
        val single = subs.singleOrNull()
        val reading =
            single?.let { it.quotaReading(now, failed = it.id in failures) }
        val windows = reading?.windows.orEmpty()
        if (
            single != null && reading != null &&
                (windows.isNotEmpty() || reading.failed ||
                    (reading.freshness != Freshness.Valid &&
                        single.id != AiProvider.QWEN.id && single.balance.isBlank()))
        ) {
            val failed = reading.failed
            val failureReason =
                settings.quotaProviderFailureReasons[single.id].orEmpty()
            val lastSample =
                single.measuredAt?.let { " · 上次采样 " + minuteTime(it) }.orEmpty()
            val note =
                when {
                    failed ->
                        "最近同步失败" +
                            (if (failureReason.isNotBlank()) " · $failureReason" else "") +
                            lastSample +
                            (if (reading.freshness != Freshness.Valid)
                                " · " + reading.reason()
                            else "")
                    reading.freshness != Freshness.Valid ->
                        (if (reading.freshness == Freshness.Stale) "额度采样已过期"
                        else "暂无有效读数") +
                            lastSample + " · " + reading.reason()
                    else -> null
                }
            if (note != null) {
                Small(
                    note,
                    if (failed || reading.freshness == Freshness.Stale) Copper else Quiet,
                    Modifier.padding(top = 6.dp),
                )
            }
            windows.take(2).forEachIndexed { i, window ->
                val color = if (failed) Quiet else if (i == 0) Lime else Tide
                Row(
                    Modifier.padding(top = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(59.dp), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.matchParentSize()) {
                            val d =
                                androidx.compose.ui.graphics.drawscope.Stroke(
                                    5.dp.toPx(),
                                    cap = StrokeCap.Round,
                                )
                            val sz =
                                Size(
                                    size.width - 6.dp.toPx(),
                                    size.height - 6.dp.toPx(),
                                )
                            drawArc(
                                Line,
                                -90f,
                                360f,
                                false,
                                Offset(3.dp.toPx(), 3.dp.toPx()),
                                sz,
                                style = d,
                            )
                            drawArc(
                                color,
                                -90f,
                                3.6f * window.remaining.toFloat(),
                                false,
                                Offset(3.dp.toPx(), 3.dp.toPx()),
                                sz,
                                style = d,
                            )
                        }
                        Strong(quotaPercent(window.remaining), 14, color)
                    }
                    Column(Modifier.weight(1f)) {
                        Strong(single.name + "  ·  " + quotaPeriod(window.label), 15)
                        Small(
                            listOfNotNull(
                                window.resetsAt?.let { resetHint(it, now) },
                                (if (failed) "上次采样 " else "采样于 ") +
                                    minuteTime(single.measuredAt),
                            ).joinToString(" · "),
                            lines = 2,
                        )
                    }
                }
            }
        } else if (subs.isNotEmpty()) {
            SubscriptionPages(subs, now, failures, settings.quotaProviderFailureReasons)
        }
    }
}

/** A bounded-height overview. Buttons also work for people who do not use horizontal gestures. */
@Composable
internal fun SubscriptionPages(
    subscriptions: List<Subscription>,
    now: Long = System.currentTimeMillis() / 1000,
    failures: Set<String> = emptySet(),
    failureReasons: Map<String, String> = emptyMap(),
) {
    if (subscriptions.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
        val count = when {
            maxWidth.value / scale >= 452f -> 4
            maxWidth.value / scale >= 318f -> 3
            else -> 2
        }.coerceAtMost(subscriptions.size)
        val groups = subscriptions.chunked(count)
        val state = rememberPagerState(pageCount = { groups.size })
        val scope = rememberCoroutineScope()
        val accents = listOf(Tide, Lime, Plum, Iris)
        val fills = listOf(SoftSea, SoftBlue, SoftPlum, Paper)
        Column(Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(12.dp))
            HorizontalPager(state, Modifier.fillMaxWidth(), pageSpacing=10.dp) { page ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    for (i in 0 until count) {
                        val item = groups.getOrNull(page)?.getOrNull(i)
                        if (item == null) {
                            Spacer(Modifier.weight(1f))
                            continue
                        }
                        val reading = item.quotaReading(now, failed = item.id in failures)
                        val slot = reading.windows.firstOrNull()
                        val failed = reading.failed
                        val failureReason = failureReasons[item.id].orEmpty()
                        val fresh = reading.freshness == Freshness.Valid
                        val color = when {
                            failed -> Quiet
                            !fresh -> Quiet
                            slot != null && slot.remaining < 15 -> Copper
                            else -> accents[i]
                        }
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                            .background(fills[i]).padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Strong(item.name, 13, Print)
                            val amount =
                                when {
                                    slot != null -> quotaPercent(slot.remaining)
                                    fresh && item.balance.isNotBlank() -> item.balance
                                    else -> "—"
                                }
                            Strong(amount, if (amount.length > 6) 15 else 20, color)
                            if (slot != null) {
                                Box(Modifier.fillMaxWidth().height(5.dp).background(Navy.copy(.10f), CircleShape)) {
                                    Box(Modifier.fillMaxWidth((slot.remaining.toFloat()/100f).coerceIn(0f,1f))
                                        .fillMaxHeight().background(color, CircleShape))
                                }
                            } else Spacer(Modifier.height(5.dp))
                            Small(when {
                                slot != null -> slot.label + "剩余"
                                item.id == AiProvider.QWEN.id -> "官方控制台"
                                reading.freshness == Freshness.Stale -> "采样已过期"
                                reading.freshness == Freshness.Missing -> "缺少采样时间"
                                fresh && item.balance.isNotBlank() -> "余额 " + item.currency
                                else -> "暂无有效读数"
                            }, color)
                            if (failed) {
                                Small(
                                    if (failureReason.isNotBlank()) "同步失败 · $failureReason"
                                    else "同步失败",
                                    Copper,
                                    lines = 1,
                                )
                            } else if (!fresh) {
                                Small(reading.reason(), Copper, lines = 1)
                            }
                            Small("采样于 " + minuteTime(item.measuredAt), Quiet, lines = 1)
                        }
                    }
                }
            }
            if (groups.size > 1) {
                val current = state.currentPage.coerceIn(groups.indices)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Small("左右滑动  ·  第 " + (current+1) + " / " + groups.size + " 页", modifier = Modifier.weight(1f))
                    IconButton({ scope.launch { state.animateScrollToPage(current-1) } }, enabled = current > 0) {
                        Glyph(Mark.BACK, if (current == 0) Line else Tide, 19.dp, "上一组订阅")
                    }
                    IconButton({ scope.launch { state.animateScrollToPage(current+1) } }, enabled = current < groups.lastIndex) {
                        Glyph(Mark.NEXT, if (current == groups.lastIndex) Line else Tide, 19.dp, "下一组订阅")
                    }
                }
            }
        }
    }
}
