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
internal fun ListeningFront(
    count: Int, route: NasRoute?, doors: MusicDoors, find: () -> Unit, likes: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < (312 * LocalDensity.current.fontScale).dp
            @Composable fun favorite(modifier: Modifier) {
                SourceTile(modifier, stacked, Mark.HEART, "我喜欢的音乐", "网易云",
                    Color(0xff8e343b), Color(0xffbf6550), doors.cloudLikes)
            }
            @Composable fun library(modifier: Modifier) {
                SourceTile(modifier, stacked, Mark.SERVER, "飞牛音乐", route?.label ?: "连接曲库",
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
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color(0xfffae5df))
            .clickable(onClick = doors.cloud).heightIn(min = 61.dp).padding(horizontal = 15.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            val ink = Color(0xff893934)
            Glyph(Mark.CLOUD, ink, 24.dp)
            BoxWithConstraints(Modifier.weight(1f)) {
                val subtitle = if (doors.online) "自建与收藏" else "连接服务"
                if (maxWidth < (165 * LocalDensity.current.fontScale).dp) {
                    Column {
                        Strong("网易云歌单", 17, ink, Modifier.fillMaxWidth(), lines = 2)
                        Small(subtitle, ink)
                    }
                } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Strong("网易云歌单", 17, ink, Modifier.weight(1f), lines = 2)
                    Small(subtitle, ink)
                }
            }
            Glyph(Mark.NEXT, ink, 17.dp)
        }
        FavoriteLinks(count, doors, find, likes)
    }
}

@Composable
private fun SourceTile(modifier: Modifier, compact: Boolean, icon: Mark, title: String, label: String,
                       start: Color, end: Color, open: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(21.dp)).background(Brush.linearGradient(listOf(start, end)))
        .clickable(onClick = open)) {
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width - 8.dp.toPx(), 4.dp.toPx())
            repeat(6) { ring ->
                drawCircle(Color.White.copy(alpha = .13f), (22 + ring * 7).dp.toPx(),
                    center, style = Stroke(1.dp.toPx()))
            }
        }
        if (compact) {
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 15.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                Glyph(icon, Color.White, 26.dp)
                Column(Modifier.weight(1f)) {
                    Small(label, Color.White)
                    Strong(title, 18, Color.White, Modifier.fillMaxWidth(), lines = 2)
                }
                Glyph(Mark.NEXT, Color.White, 17.dp)
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Glyph(icon, Color.White, 25.dp)
                    Small(label, Color.White, lines = 2)
                }
                Strong(title, 18, Color.White, Modifier.fillMaxWidth(), lines = 2)
            }
        }
    }
}

@Composable
private fun FavoriteLinks(count: Int, doors: MusicDoors, find: () -> Unit, play: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp)).background(Panel)) {
        val scale = LocalDensity.current.fontScale
        val stacked = doors.online && maxWidth < (155 + 155 * scale + count.toString().length * 8 * scale).dp
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable { doors.library(MusicView.FAVORITES) }
                    .heightIn(min = 60.dp).padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Glyph(Mark.HEART, Copper, 22.dp)
                    Column(Modifier.weight(1f)) {
                        Strong("我喜欢", 16, modifier = Modifier.fillMaxWidth(), lines = 2)
                        Small(if (count > 0) "本机 · " + count + " 首" else "本机收藏", lines = 2)
                    }
                }
                if (count > 0) IconButton(play) {
                    Glyph(Mark.PLAY, Tide, 16.dp, "播放我喜欢",
                        Modifier.background(SoftSea, CircleShape).padding(8.dp))
                }
                if (doors.online && !stacked) TextButton({ doors.choose(1) }) {
                    Strong("在线收藏", 15, Tide)
                }
                IconButton(find) { Glyph(Mark.SEARCH, Print, 21.dp, "查找收藏") }
            }
            if (stacked) Box(Modifier.padding(horizontal = 6.dp)) {
                ListeningLink(Mark.BOOKMARK, "在线收藏") { doors.choose(1) }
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
