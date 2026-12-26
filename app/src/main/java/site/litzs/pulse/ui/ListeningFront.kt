package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.*
import site.litzs.pulse.data.*

/** The global mini-player owns playback. Opening the home screen makes no account request. */
@Composable
internal fun ListeningFront(route: NasRoute?, doors: MusicDoors, find: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < (312 * LocalDensity.current.fontScale).dp
            @Composable fun favorite(modifier: Modifier) {
                SourceTile(modifier.testTag("cloud-heart"), stacked, true, "我喜欢的音乐", "网易云",
                    Color(0xffffe7df), Color(0xffffc8bf), doors.cloudLikes)
            }
            @Composable fun library(modifier: Modifier) {
                SourceTile(modifier, stacked, false, "飞牛音乐", route?.label ?: "连接曲库",
                    Color(0xff104444), Color(0xff38796c), doors.nas)
            }
            if (stacked) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                favorite(Modifier.fillMaxWidth())
                library(Modifier.fillMaxWidth())
            } else Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                favorite(Modifier.weight(1f).fillMaxHeight())
                library(Modifier.weight(1f).fillMaxHeight())
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel)) {
            val scale = LocalDensity.current.fontScale
            val split = doors.online && maxWidth < (126 + 156 * scale).dp
            val stackTasks = split || maxWidth < (252 * scale).dp
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SourceLink(Modifier.weight(1.15f), Mark.CLOUD, "网易云歌单", Color(0xff953b36), doors.cloud)
                    if (doors.online && !split) {
                        SourceLink(Modifier.weight(1f), Mark.BOOKMARK, "在线收藏", Tide) { doors.choose(1) }
                    }
                    IconButton(find, Modifier.size(48.dp)) { Glyph(Mark.SEARCH, Print, 22.dp, "搜索音乐") }
                }
                if (split) SourceLink(Modifier.fillMaxWidth(), Mark.BOOKMARK, "在线收藏", Tide) { doors.choose(1) }
                if (doors.online) {
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = Quiet.copy(alpha = .16f))
                    if (stackTasks) {
                        SourceLink(Modifier.fillMaxWidth(), Mark.SEARCH, "找歌下载", Tide) { doors.choose(0) }
                        SourceLink(Modifier.fillMaxWidth(), Mark.SERVER, "飞牛入库任务", Tide) { doors.choose(2) }
                    } else Row(Modifier.fillMaxWidth()) {
                        SourceLink(Modifier.weight(1f), Mark.SEARCH, "找歌下载", Tide) { doors.choose(0) }
                        SourceLink(Modifier.weight(1.25f), Mark.SERVER, "飞牛入库任务", Tide) { doors.choose(2) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ListeningStart(route: NasRoute?, doors: MusicDoors) {
    val hasSource = doors.online || route != null
    val title = when {
        doors.online -> "在线发现与榜单"
        route != null -> "搜索飞牛曲库"
        else -> "我的歌单"
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 17.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(Color(0xffffefd8), Color(0xfff7d5ac))))
            .clickable {
                when {
                    doors.online -> doors.choose(0)
                    route != null -> doors.search(MusicOrigin.NAS)
                    else -> doors.mixes()
                }
            }) {
            val illustrated = maxWidth >= (296 * LocalDensity.current.fontScale).dp
            val side = (maxWidth * .31f).coerceIn(90.dp, 132.dp)
            if (illustrated) {
                Vinyl(Modifier.align(Alignment.CenterEnd).offset(x = side * .29f, y = (-4).dp).size(side))
                AlbumPrint(9, Modifier.align(Alignment.CenterEnd)
                    .offset(x = -side * .28f, y = side * .14f).rotate(-9f)
                    .size(side * .82f).shadow(7.dp, RoundedCornerShape(9.dp)))
            }
            Column(Modifier.fillMaxWidth().heightIn(min = if (illustrated) side + 20.dp else 98.dp)
                .padding(start = 18.dp, end = if (illustrated) side * 1.22f else 18.dp, top = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterVertically)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Strong(title, 20, Navy, Modifier.weight(1f, fill = false), lines = 2)
                    Glyph(Mark.NEXT, Navy, 17.dp)
                }
                Text(if (hasSource) "按歌名、歌手或专辑查找" else "创建歌单，按自己的顺序听",
                    color = Navy, fontSize = 14.sp, lineHeight = 21.sp)
            }
        }
        Spacer(Modifier.height(16.dp))
        Section("我的音乐")
        if (hasSource) ListeningLink(Mark.LIBRARY, "我的歌单", doors.mixes)
        ListeningLink(Mark.COPY, "离线副本") { doors.library(MusicView.COPIED) }
    }
}

@Composable
private fun SourceLink(modifier: Modifier, mark: Mark, title: String, ink: Color, open: () -> Unit) {
    Row(modifier.clickable(onClick = open).heightIn(min = 54.dp).padding(start = 12.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Glyph(mark, ink, 21.dp)
        Strong(title, 16, ink, Modifier.weight(1f), lines = 2)
    }
}

@Composable
internal fun CloudHeart(edge: Dp) {
    Canvas(Modifier.size(edge)) {
        val u = size.minDimension / 24f
        val heart = Path().apply {
            moveTo(12*u, 21*u)
            cubicTo(10*u, 19.6f*u, 1.4f*u, 14*u, 1.4f*u, 8.2f*u)
            cubicTo(1.4f*u, 2.4f*u, 8.5f*u, .6f*u, 12*u, 5.8f*u)
            cubicTo(15.5f*u, .6f*u, 22.6f*u, 2.4f*u, 22.6f*u, 8.2f*u)
            cubicTo(22.6f*u, 14*u, 14*u, 19.6f*u, 12*u, 21*u)
            close()
        }
        drawPath(heart, Brush.verticalGradient(listOf(Color(0xffef3c47), Color(0xffc51c35))))
    }
}

@Composable
private fun SourceTile(modifier: Modifier, compact: Boolean, heart: Boolean, title: String, label: String,
                       start: Color, end: Color, open: () -> Unit) {
    val ink = if (heart) Color(0xff71222b) else Color.White
    @Composable fun Art() {
        if (heart) CloudHeart(32.dp) else Glyph(Mark.SERVER, ink, 29.dp)
    }
    Box(modifier.clip(RoundedCornerShape(21.dp)).background(Brush.linearGradient(listOf(start, end)))
        .clickable(onClick = open)) {
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width - 2.dp.toPx(), 3.dp.toPx())
            val line = if (heart) Color.White.copy(.46f) else Color.White.copy(.15f)
            repeat(6) { ring ->
                drawCircle(line, (22 + ring * 7).dp.toPx(), center, style = Stroke(1.2.dp.toPx()))
            }
        }
        if (compact) {
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 15.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Art()
                Column(Modifier.weight(1f)) {
                    Small(label, ink)
                    Strong(title, 18, ink, Modifier.fillMaxWidth(), lines = 2)
                }
                Glyph(Mark.NEXT, ink, 17.dp)
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Art()
                    Strong(label, 13, ink, lines = 2)
                }
                Strong(title, 18, ink, Modifier.fillMaxWidth(), lines = 2)
            }
        }
    }
}

@Composable
internal fun ListeningLink(mark: Mark, title: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = open)
        .heightIn(min = 54.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(mark, Tide, 21.dp)
        Strong(title, 16, modifier = Modifier.weight(1f), lines = 2)
        Glyph(Mark.DOWN, Quiet, 16.dp, modifier = Modifier.rotate(-90f))
    }
}
