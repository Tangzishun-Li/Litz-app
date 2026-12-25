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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import kotlinx.coroutines.launch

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
    UPDATES("应用更新", "site.litzs.pulse.OPEN_UPDATES"),
    MODULES("模块与导航", "site.litzs.pulse.OPEN_MODULES"),
    SCHEDULE("刷新与提醒", "site.litzs.pulse.OPEN_SCHEDULE"),
    SETTINGS("设置", "site.litzs.pulse.OPEN_SETTINGS"),
    CONNECTION("连接设置", "site.litzs.pulse.OPEN_CONNECTION"),
    MANAGE("设备管理", "site.litzs.pulse.OPEN_MANAGE", Part.DEVICES),
    DETAIL("设备详情", null, Part.DEVICES),
    GATEWAY("飞牛网关", null, Part.DEVICES),
    NAS("飞牛 NAS", null, Part.DEVICES),
    OPS("巡检与备份", "site.litzs.pulse.OPEN_OPS", Part.DEVICES),
    OPS_BACKUP("备份中心", null, Part.DEVICES),
    OPS_SETTINGS("巡检设置", null, Part.DEVICES),
    INTERESTS("兴趣馆", "site.litzs.pulse.OPEN_INTERESTS", Part.INTERESTS),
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
internal fun Dock(selected: Destination, open: (Destination) -> Unit) = Dock(selected, null, null, open)

@Composable
internal fun Dock(current: Destination, slide: TabMotion?, back: ReturnMotion?, open: (Destination) -> Unit) {
    val roots = LocalDock.current
    val from = roots.indexOf(current).coerceAtLeast(0)
    val returning = back?.active == true
    val target = if (returning) 0 else slide?.preview?.let { roots.indexOf(it) }?.takeIf { it >= 0 } ?: from
    // No progress reads here. The marker and the two affected labels update independently.
    val progress = remember(back, slide, returning) {
        { (if (returning) back?.fraction else slide?.distance) ?: 0f }
    }
    val labelHeight = with(LocalDensity.current) { 17.sp.toDp().coerceAtLeast(17.dp) }
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().testTag("litz-dock"),
            shape = RoundedCornerShape(26.dp), color = Panel, shadowElevation = 4.dp,
        ) {
            Row(Modifier.fillMaxWidth().padding(5.dp).height(41.dp + labelHeight).drawBehind {
                val t = progress()
                val logical = from + (target - from) * t
                val position = if (layoutDirection == LayoutDirection.Rtl) roots.lastIndex - logical else logical
                val cell = size.width / roots.size
                val center = (position + .5f) * cell
                val width = minOf(cell - 3.dp.toPx(), 124.dp.toPx()) * (1f + .36f * t * (1f - t))
                val left = center - width / 2
                val corner = CornerRadius(21.dp.toPx())
                drawRoundRect(
                    Brush.linearGradient(listOf(SoftSea, Color(0xffcceee5)), Offset(left, 0f), Offset(left + width, size.height)),
                    Offset(left, 0f), Size(width, size.height), corner,
                )
                drawRoundRect(Tide.copy(alpha = .09f), Offset(left, 0f), Size(width, size.height), corner,
                    style = Stroke(width = 1.dp.toPx()))
            }) {
                roots.forEachIndexed { index, dest ->
                    val on = index == from
                    val focus by remember(index, from, target, progress) {
                        derivedStateOf {
                            when {
                                on && from == target -> 1f
                                on -> 1f - progress()
                                index == target -> progress()
                                else -> 0f
                            }
                        }
                    }
                    val tint = lerp(Quiet, Tide, focus)
                    Column(
                        Modifier.weight(1f).fillMaxHeight().testTag("dock-" + dest.name).clip(RoundedCornerShape(20.dp))
                            .semantics { selected = on }
                            .clickable(role = Role.Tab) { if (!on) open(dest) },
                        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.size(42.dp, 26.dp).graphicsLayer {
                            scaleX = .96f + .11f * focus
                            scaleY = scaleX
                            translationY = -1.dp.toPx() * focus
                        }, contentAlignment = Alignment.Center) {
                            Glyph(dest.dockMark, tint, 23.dp)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(if (dest == Destination.AI) "AI 订阅" else dest.dockName, fontSize = 12.sp, lineHeight = 17.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, color = tint, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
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
    val clock = rememberFleetClock(f, status)
    val clockKnown = f?.now?.let { it > 0L } ?: false
    val stale =
        status.fleetError != null || !status.fresh || f == null || !clockKnown || clock.expired
    val partial = f?.partial == true
    val nodeFreshness =
        hosts.associate { d ->
            val sample = f?.nodes?.get(d.node)
            val base =
                when {
                    sample?.online == false || sample?.status?.trim()?.lowercase() == "offline" ->
                        Freshness.Offline
                    !clockKnown -> Freshness.Missing
                    else -> f?.sampleFreshness(sample, clock.elapsedSeconds) ?: Freshness.Missing
                }
            d.node to
                if (f?.localMissing == true && d.node == "seoul" && base != Freshness.Offline)
                    Freshness.Missing
                else base
        }
    val live =
        hosts.filter { d -> !stale && nodeFreshness[d.node] == Freshness.Valid }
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
                Caption(
                    when {
                        f == null -> "设备监控"
                        stale -> "上次记录"
                        partial -> "部分服务不可用 · 主机负载"
                        else -> "主机负载"
                    },
                    Color.White,
                )
                Spacer(Modifier.weight(1f))
                Small(
                    f?.let {
                        if (it.now > 0L) minuteTime(it.now) + " 更新" else "采样时间未知"
                    } ?: "等待采样",
                    Cloud,
                )
                Glyph(Mark.NEXT, Cloud, 14.dp)
            }
            Row(verticalAlignment = Alignment.Bottom) {
                if (stale) {
                    Strong(if (f == null) "—" else hosts.size.toString(), 39, Color.White)
                    Small(
                        " 台服务器  ·  " +
                            when {
                                f == null -> "等待连接"
                                f.now <= 0L -> "采样时间未知"
                                status.fleetError != null -> "无法确认 · 显示缓存"
                                !status.fresh -> "显示缓存 · 尚未刷新"
                                else -> "暂无实时数据"
                            },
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
                        f?.nodes?.get(it.node)
                            ?.issues(s.nodeOptions[it.node] ?: NodeOptions())
                            .orEmpty()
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
                    val sampleState = nodeFreshness[d.node] ?: Freshness.Missing
                    Column(Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Dot(colored[i], 6)
                            Small(d.short, Cloud, Modifier.weight(1f), 1)
                        }
                        Strong(
                            when {
                                d in live -> value(m?.takeIf { it.cpuKnown }?.cpu)
                                m == null -> "待连接"
                                sampleState == Freshness.Offline -> "已离线"
                                f?.localMissing == true && d.node == "seoul" -> "服务暂不可用"
                                sampleState == Freshness.Missing -> "缺少采样"
                                else -> "上次 " + value(m?.let { n -> n.cpu.takeIf { n.cpuKnown } })
                            },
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
    val id = ReaderStore.last(c).takeUnless {site.litzs.pulse.reader.ShelfFolders.hidden(c,it)}.orEmpty()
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
    mark: Mark?,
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
        mark?.let { Badge(it, tint, fill) }
        Column(Modifier.weight(1f)) {
            Strong(title, 16)
            Small(sub)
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
private fun ReaderAccess(library: Boolean, open: (Destination) -> Unit) {
    val prefix = if (library) "library-" else "home-"
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(SoftSea)
        .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.weight(1f).testTag(prefix + "open-READ_YOU").clip(Corners)
            .clickable(role = Role.Button, onClickLabel = "打开最新文章") { open(Destination.READ_YOU) }
            .heightIn(min = 58.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Badge(Mark.NOTE, Foam, Navy, 40.dp)
            Column(Modifier.weight(1f)) {
                Strong("RSS 阅读", 17, Navy)
                Small("最新文章 · 未读与星标", Tide, lines = 2)
            }
        }
        Row(Modifier.testTag(prefix + "resume-READ_YOU").clip(CircleShape).background(Panel)
            .clickable(role = Role.Button, onClickLabel = "继续上篇或打开最新文章") { open(Destination.RSS_RESUME) }
            .heightIn(min = 48.dp).padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Strong("接着读", 15, Tide)
            Glyph(Mark.NEXT, Tide, 15.dp)
        }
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
    val active = if (library) enabled.filterNot { it.landing in docks || it == Part.DEVICES }.toSet() else enabled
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
            Heading(if (library) "收藏馆" else "工作台", if (library) "内容与工具  ·  未固定到底部的模块" else stamp) {
                if(library) Tool(Mark.SETTINGS, "模块管理", Color.White, Navy) { open(Destination.MODULES) }
                else {
                    if (Destination.LIBRARY !in docks) {
                        Row(Modifier.testTag("home-library").clip(CircleShape).background(Panel)
                            .clickable(role = Role.Button) { open(Destination.LIBRARY) }
                            .heightIn(min = 48.dp).padding(horizontal = 13.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Glyph(Mark.LIBRARY, Tide, 20.dp)
                            Strong("收藏馆", 15, Tide)
                        }
                    }
                    Tool(Mark.SETTINGS, "打开设置", Color.White, Navy) { open(Destination.SETTINGS) }
                }
            }
        }
        if (Part.READ_YOU in enabled) item(key = "article-entry") { ReaderAccess(library, open) }
        if (!library && Destination.LIBRARY !in docks) {
            val omitted = listOf(Part.RSS, Part.INTERESTS).filter { it in active && it.landing !in docks }
            if (omitted.isNotEmpty()) item(key = "content-entry") { ContentAccess(omitted, open) }
        }
        if (!library && Part.DEVICES in active)
            item {
                if(settings.localOnly) PairingBanner{open(Destination.CONNECTION)}
                else NetworkHero(settings, status) { open(Destination.DEVICES) }
            }
        if (!library && Part.DEVICES in active)
            item {
                site.litzs.pulse.ops.OpsWorkspaceCard { open(Destination.OPS) }
            }
        if (!library && active.any { it==Part.MUSIC || it==Part.READER })
            item { ActivityTimeCard(open) }
        if (!library && Part.AI in active)
            item {
                val now = quotaDisplayTime(subs)
                val failures = settings.quotaFailures
                PanelBox(click = { open(Destination.AI) }, pad = 16) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Glyph(Mark.QUOTA, Tide, 22.dp)
                        Strong("AI 订阅", modifier = Modifier.weight(1f))
                        Small(when {
                            subs.isEmpty() -> "选择服务"
                            subs.size == 1 -> "剩余额度"
                            else -> "共 " + subs.size + " 项"
                        })
                        Glyph(Mark.NEXT, Quiet, 15.dp)
                    }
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
        if (!library && Part.TRAFFIC in active) item { TrafficEntry { open(Destination.TRAFFIC) } }
        if (library && active.any { it == Part.READER || it == Part.MUSIC }) {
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
        if (library && Part.RSS in active)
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
        if (library && Part.INTERESTS in active) item {
            Shortcut(Mark.BOOKMARK, "兴趣馆", "跨平台收藏、开源项目与时光回顾", Plum, SoftPlum) {
                open(Destination.INTERESTS)
            }
        }
        if (library && Part.BLOG in active) item {
            Shortcut(Mark.EDIT,"博客工作室","写文章、修订草稿与发布",Tide,SoftSea) { open(Destination.BLOG) }
        }
        if(library){
            val other = active.filter { it !in listOf(Part.MUSIC,Part.READER,Part.RSS,Part.BLOG,Part.INTERESTS,Part.READ_YOU) }
            if(other.isNotEmpty()) item { Section("更多模块") }
            items(other){p->Shortcut(p.mark,p.title,p.explanation){open(p.landing)}}
            if(active.isEmpty()) item {Shortcut(Mark.SETTINGS,"管理模块","调整底部位置或启用其他模块"){open(Destination.MODULES)}}
        }
        if (!library && active.isEmpty())
            item {
                Shortcut(Mark.SETTINGS, "启用模块", "选择你想要的设备、订阅和阅读功能") { open(Destination.MODULES) }
            }
        if (!library && active.none { it in listOf(Part.DEVICES,Part.AI,Part.TRAFFIC,Part.READER,Part.MUSIC) } &&
            active.isNotEmpty() && Destination.LIBRARY in docks)
            item { Shortcut(Mark.LIBRARY, "前往收藏馆", "打开已启用的内容和工具") { open(Destination.LIBRARY) } }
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
