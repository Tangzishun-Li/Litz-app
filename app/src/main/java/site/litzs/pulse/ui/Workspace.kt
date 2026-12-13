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
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*

internal enum class Destination(
    val title: String,
    val action: String? = null,
    val part: Part? = null,
) {
    HOME("工作台"),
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
    LIBRARY("收藏馆", "site.litzs.pulse.OPEN_LIBRARY"),
    MUSIC("音乐库", "site.litzs.pulse.OPEN_MUSIC", Part.MUSIC),
    BOOKS("书架", "site.litzs.pulse.OPEN_BOOKS", Part.READER),
    READING("继续阅读", "site.litzs.pulse.OPEN_READING", Part.READER),
    BLOG("博客工作室", "site.litzs.pulse.OPEN_BLOG", Part.BLOG),
    ABOUT("关于 Litz"),
    SETTINGS("设置", "site.litzs.pulse.OPEN_SETTINGS"),
    CONNECTION("连接设置", "site.litzs.pulse.OPEN_CONNECTION"),
    MANAGE("设备管理", "site.litzs.pulse.OPEN_MANAGE", Part.DEVICES),
    DETAIL("设备详情", null, Part.DEVICES);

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
internal fun Dock(selected: Destination, open: (Destination) -> Unit) {
    val roots = LocalDock.current
    Surface(color = Panel, shadowElevation = 3.dp) {
        Row(Modifier.fillMaxWidth().height(70.dp).padding(horizontal = 6.dp)) {
            roots
                .forEach { dest ->
                    val on = dest == selected
                    val tint = if (on) Lime else Quiet
                    val mark = dest.dockMark
                    val selection by androidx.compose.animation.core.animateFloatAsState(
                        if (on) 1f else 0f, label = "dock-weight")
                    Column(
                        Modifier.weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable { if (!on) open(dest) },
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.size((34+20*selection).dp, 32.dp)
                                .background(SoftSea.copy(alpha=selection), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Glyph(mark, tint, 22.dp)
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            dest.dockName,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                            color = tint,
                            maxLines = 1,
                        )
                    }
                }
        }
    }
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
private fun NetworkHero(s: SettingsState, status: PulseUi, click: () -> Unit) {
    val nodes = Device.visible(s)
    val f = s.fleet
    val hosts = nodes.filter { it.node != "pc" }
    val today = System.currentTimeMillis() / 1000
    val stale = status.fleetError != null || f == null || today - f.now > 60
    val live =
        hosts.filter { d ->
            !stale && f?.nodes?.get(d.node)?.let { today - it.seen in -15..45 } == true
        }
    val colored = listOf(Foam, Lilac, Apricot, Color(0xffe0b4e4), Color(0xffc9dba9))
    var picked by rememberSaveable { mutableIntStateOf(0) }
    val segment = hosts.chunked(3).getOrNull(picked) ?: hosts.take(3)
    PanelBox(color = Navy, pad = 0, click = click) {
        Column(Modifier.padding(start = 19.dp, end = 19.dp, top = 17.dp, bottom = 13.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Dot(if (live.isEmpty()) Apricot else Foam)
                Caption(if (f == null) "设备监控" else if (stale) "上次记录" else "主机负载", Color.White)
                Spacer(Modifier.weight(1f))
                Small(f?.let { minuteTime(it.now) + " 更新" } ?: "等待采样", Cloud)
                Glyph(Mark.NEXT, Cloud, 14.dp)
            }
            Row(verticalAlignment = Alignment.Bottom) {
                if (stale) {
                    Strong(hosts.size.toString(), 39, Color.White)
                    Small(
                        " 台服务器  ·  " + if (f == null) "等待连接" else "暂无实时数据",
                        Cloud,
                        Modifier.padding(bottom = 8.dp),
                    )
                } else {
                    Strong(live.size.toString(), 39, Color.White)
                    Strong(" / " + hosts.size, 19, Cloud, Modifier.padding(bottom = 5.dp))
                    Small(" 台在线", Cloud, Modifier.padding(bottom = 8.dp))
                }
                Spacer(Modifier.weight(1f))
                val warn =
                    live.count {
                        f!!
                            .nodes[it.node]!!
                            .issues(s.nodeOptions[it.node] ?: NodeOptions())
                            .isNotEmpty()
                    }
                if (warn > 0) Tag(warn.toString() + " 台负载偏高", Apricot, Color(0xff483e42))
                else if (hosts.isNotEmpty())
                    Caption("CPU  %", Cloud, Modifier.padding(bottom = 5.dp))
            }
            val points = segment.map { f?.nodes?.get(it.node)?.history.orEmpty() }
            Box(Modifier.fillMaxWidth().height(81.dp).padding(vertical = 6.dp)) {
                Canvas(Modifier.matchParentSize()) {
                    val lines = Color.White.copy(alpha = .105f)
                    for (i in 0..3) drawLine(
                        lines,
                        Offset(0f, size.height * i / 3),
                        Offset(size.width, size.height * i / 3),
                        1.dp.toPx(),
                    )
                    for (i in 1..7) drawLine(
                        lines.copy(alpha = .045f),
                        Offset(size.width * i / 8, 0f),
                        Offset(size.width * i / 8, size.height),
                        1.dp.toPx(),
                    )
                }
                val max = maxOf(8f, (points.flatten().maxOrNull() ?: 0f) * 1.1f)
                points.forEachIndexed { i, v ->
                    Spark(
                        v.map { it * 100f / max },
                        colored[i],
                        Modifier.matchParentSize(),
                        true,
                        true,
                    )
                }
                if (points.all { it.isEmpty() })
                    Small(
                        if (hosts.isEmpty()) "在设备管理中添加或恢复主机" else "采样后显示各台主机的 CPU 趋势",
                        Cloud,
                        Modifier.align(Alignment.Center),
                    )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                segment.forEachIndexed { i, d ->
                    val m = f?.nodes?.get(d.node)
                    Column(Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Dot(colored[i], 6)
                            Small(d.short, Cloud, Modifier.weight(1f), 1)
                        }
                        Strong(
                            if (d in live) value(m?.cpu)
                            else if (m == null) "待连接" else "上次 " + value(m.cpu),
                            if (d in live) 19 else 14,
                            colored[i],
                        )
                    }
                }
                if (hosts.size > 3)
                    Tool(Mark.NEXT, "下一组主机", Color.White, Color(0xff30415a)) {
                        picked = (picked + 1) % hosts.chunked(3).size
                    }
            }
            if (nodes.any { it.node == "pc" }) {
                Spacer(Modifier.height(11.dp))
                HorizontalDivider(color = Color.White.copy(alpha = .13f))
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(Mark.PC, Cloud, 16.dp)
                    Small(nodes.first { it.node == "pc" }.short, Cloud, Modifier.weight(1f), 1)
                    val m = s.savedPcMetrics
                    Small(
                        if (m != null)
                            minuteTime(m.at) +
                                "   CPU " +
                                value(m.cpu) +
                                "   内存 " +
                                m.memoryPercent +
                                "%"
                        else "按需采样",
                        Color.White,
                    )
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
internal fun BookArt(g: Glimpse) {
    val c = androidx.compose.ui.platform.LocalContext.current
    val id = ReaderStore.last(c)
    val cover by
        produceState<android.graphics.Bitmap?>(null, id, g.at) {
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
    val title = g.title.ifBlank { "书房" }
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
                    if (i == 0)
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
    PanelBox(modifier, if (music) SoftOrange else SoftSea, pad = 14, click = click) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong(if (music) "音乐库" else "阅读", 17, modifier = Modifier.weight(1f))
            Glyph(Mark.NEXT, Print, 15.dp)
        }
        Box(Modifier.height(89.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (music) Vinyl(Modifier.size(78.dp)) else BookArt(g)
        }
        Strong(
            if (music) (if (g.at > 0) g.c.toString() + " 首已入库" else "搜索与下载")
            else g.title.ifBlank { "导入或在线找书" },
            14,
        )
        Small(
            if (music) g.note.ifBlank { "服务器派单 · 飞牛接收" }
            else if (g.at > 0) "已读 " + g.a + "%  ·  " + g.b + " 本书" else "小说、漫画与文档",
            Print.copy(alpha = .74f),
            lines = 1,
        )
    }
}

@Composable
internal fun Shortcut(
    mark: Mark,
    title: String,
    sub: String,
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
        Badge(mark, tint, fill)
        Column(Modifier.weight(1f)) {
            Strong(title, 16)
            Small(sub)
        }
        if (trailing.isNotBlank()) Strong(trailing, 16, tint)
        Glyph(Mark.NEXT, Quiet, 15.dp)
    }
}

@Composable
internal fun Workspace(
    settings: SettingsState,
    status: PulseUi,
    open: (Destination) -> Unit,
    library: Boolean = false,
) {
    val docks = LocalDock.current
    val enabled = LocalParts.current
    val active = if (library) enabled.filterNot { it.landing in docks }.toSet() else enabled
    val rss = rememberHighlight(Part.RSS)
    val music = rememberHighlight(Part.MUSIC)
    val book = rememberHighlight(Part.READER)
    val subs = settings.visibleSubscriptions
    val stamp =
        LocalDate.now()
            .format(DateTimeFormatter.ofPattern("M 月 d 日   EEEE", Locale.SIMPLIFIED_CHINESE))
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Heading(if (library) "收藏馆" else "工作台", if (library) "个人内容与常用服务" else stamp) {
                if (!library && Part.DEVICES in active && settings.pairing!=null)
                    Tool(Mark.ADD, "添加设备") { open(Destination.MANAGE) }
                Tool(Mark.SETTINGS, "模块管理", Color.White, Navy) { open(Destination.SETTINGS) }
            }
        }
        if (!library && Part.DEVICES in active)
            item {
                if(settings.localOnly) PairingBanner{open(Destination.CONNECTION)}
                else NetworkHero(settings, status) { open(Destination.DEVICES) }
            }
        if (!library && Part.AI in active)
            item {
                PanelBox(click = { open(Destination.AI) }, pad = 16) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Badge(Mark.AI, Lime, SoftBlue, 34.dp)
                        Strong("AI 订阅", modifier = Modifier.weight(1f))
                        Small(if (subs.isNotEmpty()) "剩余额度" else "选择服务")
                        Glyph(Mark.NEXT, Quiet, 15.dp)
                    }
                    if (subs.size == 1 && subs[0].windows.isNotEmpty()) {
                        val s = subs[0]
                        val t = System.currentTimeMillis() / 1000
                        s.windows.take(2).forEachIndexed { i, window ->
                            val color = if (i == 0) Lime else Tide
                            val outdated = window.resetsAt?.let { it <= t } == true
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
                                    Strong(value(window.remaining), 14, color)
                                }
                                Column(Modifier.weight(1f)) {
                                    Strong(s.name + "  ·  " + quotaPeriod(window.label), 15)
                                    Small(
                                        if (outdated) "上次读数  ·  等待更新"
                                        else if (window.resetsAt != null)
                                            resetHint(window.resetsAt, t)
                                        else "采样于 " + minuteTime(s.measuredAt),
                                        lines = 1,
                                    )
                                }
                            }
                        }
                    } else if (subs.isNotEmpty()) {
                        Spacer(Modifier.height(15.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            subs.take(3).forEachIndexed { i, sub ->
                                val w = sub.windows.firstOrNull()
                                Column(Modifier.weight(1f)) {
                                    Small(sub.name, lines = 1)
                                    Strong(
                                        if (w != null) value(w.remaining)
                                        else sub.balance.ifBlank { "—" },
                                        19,
                                    )
                                    if (w != null) {
                                        val accent = listOf(Lime, Tide, Plum)[i]
                                        Box(
                                            Modifier.fillMaxWidth()
                                                .height(5.dp)
                                                .clip(CircleShape)
                                                .background(Line)
                                        ) {
                                            Box(
                                                Modifier.fillMaxWidth(
                                                        (w.remaining.toFloat() / 100).coerceIn(
                                                            0f,
                                                            1f,
                                                        )
                                                    )
                                                    .fillMaxHeight()
                                                    .background(accent, CircleShape)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        if (!library && Part.TRAFFIC in active) item { TrafficEntry { open(Destination.TRAFFIC) } }
        if (!library && (active.any { it == Part.READER || it == Part.MUSIC } || Destination.LIBRARY !in docks))
            item { Section("收藏馆", "全部") { open(Destination.LIBRARY) } }
        if (active.any { it == Part.READER || it == Part.MUSIC }) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (Part.MUSIC in active)
                        HubTile(Part.MUSIC, music, Modifier.weight(1f)) { open(Destination.MUSIC) }
                    if (Part.READER in active)
                        HubTile(Part.READER, book, Modifier.weight(1f)) { open(Destination.BOOKS) }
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
        if (Part.RSS in active)
            item {
                Shortcut(
                    Mark.RSS,
                    if (library) "RSS 订阅" else "订阅维护",
                    if (rss.at > 0)
                        (rss.d.toString() + " 个分类  ·  " + rss.c + " 个源  ·  " + rss.b + " 异常")
                    else "FreshRSS 与视频源",
                    Copper,
                    SoftOrange,
                    if (rss.at > 0) rss.a.toString() + " 未读" else "",
                ) {
                    open(Destination.RSS)
                }
            }
        if (library && Part.RSS in active)
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PanelBox(
                        Modifier.weight(1f),
                        SoftSea,
                        pad = 14,
                        click = { open(Destination.HEALTH) },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Glyph(Mark.CHART, Tide, 19.dp)
                            Spacer(Modifier.weight(1f))
                            Glyph(Mark.NEXT, Tide, 14.dp)
                        }
                        Spacer(Modifier.height(15.dp))
                        Strong("服务健康", 17)
                        Small(
                            if (rss.services == 0) "查看服务状态"
                            else rss.ready.toString() + " / " + rss.services + " 项就绪",
                            if (rss.ready < rss.services) Copper else Tide,
                        )
                    }
                    PanelBox(
                        Modifier.weight(1f),
                        SoftBlue,
                        pad = 14,
                        click = { open(Destination.VIDEOS) },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Glyph(Mark.PLAY, Lime, 19.dp)
                            Spacer(Modifier.weight(1f))
                            Glyph(Mark.NEXT, Lime, 14.dp)
                        }
                        Spacer(Modifier.height(15.dp))
                        Strong("视频订阅", 17)
                        Small(
                            if (rss.videoCount == 0) "添加频道" else rss.videoCount.toString() + " 个频道",
                            Lime,
                        )
                    }
                }
            }
        if (!library && Part.TOOLS in active)
            item {
                Shortcut(
                    Mark.PC,
                    "电脑工具",
                    if (settings.legacyEnabled) "中转已启用" else if(settings.rustEnabled) "按需采样与远程桌面" else "按需采样与主电脑状态",
                    Tide,
                    SoftSea,
                ) {
                    open(Destination.TOOLS)
                }
            }
        if (Part.BLOG in active) item {
            Shortcut(Mark.EDIT,"博客工作室","写文章、修订草稿与发布",Tide,SoftSea) { open(Destination.BLOG) }
        }
        if(library){
            val other = active.filter { it !in listOf(Part.MUSIC,Part.READER,Part.RSS,Part.BLOG) }
            if(other.isNotEmpty()) item { Section("更多模块") }
            items(other){p->Shortcut(p.mark,p.title,p.explanation){open(p.landing)}}
            if(Destination.WIDGETS !in docks) item {Shortcut(Mark.WIDGET,"桌面小组件","设计与摆放"){open(Destination.WIDGETS)}}
            if(active.isEmpty()) item {Shortcut(Mark.SETTINGS,"管理模块","调整底部位置或启用其他模块"){open(Destination.SETTINGS)}}
        }
        if (!library && active.isEmpty())
            item {
                Shortcut(Mark.SETTINGS, "启用模块", "选择你想要的设备、订阅和阅读功能") { open(Destination.SETTINGS) }
            }
        if (!library)
            item {
                Shortcut(Mark.WIDGET, "桌面小组件", "设计、添加和管理卡片", Plum, SoftPlum) {
                    open(Destination.WIDGETS)
                }
            }
    }
}
