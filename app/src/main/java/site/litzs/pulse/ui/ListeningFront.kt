package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.*
import site.litzs.pulse.data.*

/** The global mini-player owns playback. Opening the home screen makes no account request. */
@Composable
internal fun ListeningFront(doors: MusicDoors, find: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(21.dp))
            .background(Brush.linearGradient(listOf(Color(0xffffe7df), Color(0xffffc8bf))))
            .testTag("cloud-heart").clickable(onClick = doors.cloudLikes)
            .heightIn(min = 76.dp).padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            CloudHeart(32.dp)
            Strong(NETEASE_FAVORITES, 21, Color(0xff71222b), Modifier.weight(1f), lines = 2)
            Glyph(Mark.NEXT, Color(0xff71222b), 18.dp)
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SourceLink(Modifier.weight(1f), Mark.CLOUD, "网易云歌单", Color(0xff953b36), doors.cloud)
                IconButton(find, Modifier.size(48.dp)) { Glyph(Mark.SEARCH, Print, 22.dp, "搜索音乐") }
            }
            if (doors.online) {
                HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = Quiet.copy(alpha = .16f))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    @Composable fun discover(mod: Modifier) {
                        SourceLink(mod, Mark.SEARCH, "找歌下载", Tide) { doors.choose(0) }
                    }
                    @Composable fun tasks(mod: Modifier) {
                        SourceLink(mod, Mark.SERVER, "飞牛入库任务", Tide) { doors.choose(2) }
                    }
                    if (maxWidth < (260 * LocalDensity.current.fontScale).dp) {
                        Column { discover(Modifier.fillMaxWidth()); tasks(Modifier.fillMaxWidth()) }
                    } else Row(Modifier.fillMaxWidth()) {
                        discover(Modifier.weight(1f))
                        tasks(Modifier.weight(1.25f))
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
internal fun ListeningLink(mark: Mark, title: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = open)
        .heightIn(min = 54.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(mark, Tide, 21.dp)
        Strong(title, 16, modifier = Modifier.weight(1f), lines = 2)
        Glyph(Mark.DOWN, Quiet, 16.dp, modifier = Modifier.rotate(-90f))
    }
}
