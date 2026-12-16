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
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import site.litzs.pulse.data.*

/** A saved queue owns the transport. Browsing the home page never creates or starts a queue. */
@Composable
internal fun ListeningFront(
    snap: MusicHomeSnapshot, plan: ShelfPlan, route: NasRoute?, doors: MusicDoors, play: PlaySelection,
    find: () -> Unit, likes: () -> Unit
) {
    val c = LocalContext.current
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val current = deck.track
    val last = snap.recent.firstOrNull()?.takeUnless { ShelfSection.RECENT in plan.hidden }
    val added = snap.added.firstOrNull()?.takeUnless { ShelfSection.ADDED in plan.hidden }
    val song = current ?: last ?: snap.likesCover ?: added
    val failed = current != null && deck.error.isNotBlank()
    val active = current != null && (deck.playing || deck.loading) && !failed
    val retryable = failed && deck.failure in setOf(PlaybackIssue.NETWORK, PlaybackIssue.OTHER, PlaybackIssue.NONE)
    val source = when {
        song == null -> if (route == null) "直连或中转" else route.label
        song.onNas -> "飞牛音乐"
        else -> song.provider
    }
    val label = when {
        failed -> "播放中断"
        deck.loading -> "正在缓冲"
        active -> "正在播放"
        current != null -> if (deck.ended) "再听一遍" else "继续收听"
        last != null -> "最近听过"
        snap.likesCover != null -> "喜欢的歌"
        song != null -> "最近入库"
        else -> "家庭曲库"
    }
    fun listen() {
        if (current != null || LitzPlayer.state.value.track != null) {
            val live = LitzPlayer.state.value
            if ((!failed || retryable) && active == (live.playing || live.loading)) deck.toggleHere(c)
            if (!active || live.currentId != deck.currentId) doors.player()
        } else when {
            last != null -> play(snap.recent, last)
            snap.likesCover != null -> likes()
            song != null -> play(snap.added, song)
            else -> doors.nas()
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)) {
        ListeningJacket(
            label = label, title = song?.name ?: "飞牛音乐",
            artist = song?.artist?.ifBlank { source } ?: source,
            art = song, action = when {
                retryable -> "重试播放"
                failed -> "恢复选项"
                active -> "暂停"
                current != null && !deck.ended && deck.position > 0 -> clockText(deck.position)
                song != null -> "播放"
                route != null -> "打开飞牛"
                else -> "连接飞牛"
            },
            fraction = if (current != null && deck.duration > 0) deck.position.toFloat() / deck.duration else 0f,
            icon = when { failed -> Mark.REFRESH; active -> Mark.PAUSE; song == null -> Mark.SERVER; else -> Mark.PLAY },
            open = if (current != null) doors.player else ::listen, listen = ::listen)
        SourcePair(showNas = song != null, route = route, doors = doors)
        FavoriteLinks(snap.liked, doors, doors.online && song != null, find, likes)
    }
}

@Composable
private fun FavoriteLinks(count: Int, doors: MusicDoors, showOnline: Boolean, find: () -> Unit, play: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp)).background(Panel)) {
        val scale = LocalDensity.current.fontScale
        val stacked = showOnline && maxWidth < (155 + 155 * scale + count.toString().length * 8 * scale).dp
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable { doors.library(MusicView.FAVORITES) }
                    .heightIn(min = 60.dp).padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Glyph(Mark.HEART, Copper, 22.dp)
                    Strong("我喜欢", 16, modifier = Modifier.widthIn(min = (51 * scale).dp), lines = 2)
                    if (count > 0) Small(count.toString(), lines = 1)
                }
                if (count > 0) IconButton(play) {
                    Glyph(Mark.PLAY, Tide, 16.dp, "播放我喜欢",
                        Modifier.background(SoftSea, CircleShape).padding(8.dp))
                }
                if (showOnline && !stacked) TextButton({ doors.choose(1) }) {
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
private fun ListeningJacket(
    label: String, title: String, artist: String, art: Track?, action: String, fraction: Float,
    icon: Mark, open: () -> Unit, listen: () -> Unit
) {
    val colors = when {
        art == null || art.onNas -> listOf(Color(0xff123539), Color(0xff366c65), Color(0xffb6c8a7))
        art.phoneAudio -> listOf(Color(0xff1c3046), Color(0xff394965), Color(0xffb29c99))
        else -> listOf(Color(0xff362d48), Color(0xff6c5368), Color(0xffdfaf8c))
    }
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp))
        .background(Brush.linearGradient(colors)).testTag("listening-jacket")
        .clickable(onClick = open)) {
        val edge = (maxWidth * .345f).coerceAtMost(168.dp)
        val inset = (maxWidth * .09f).coerceAtMost(65.dp)
        val narrow = maxWidth < 305.dp || LocalDensity.current.fontScale > 1.3f
        val coverSize = if (narrow) edge * .78f else edge
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width - inset.toPx() * .86f, size.height * .5f)
            val radius = coverSize.toPx() * .62f
            drawCircle(Color.White.copy(.11f), radius * 1.48f, center)
            drawCircle(Color(0xff172229), radius, center)
            repeat(14) { i ->
                drawCircle(Color.White.copy(if (i % 4 == 0) .19f else .08f),
                    radius * (.40f + i * .041f), center, style = Stroke(.8.dp.toPx()))
            }
            drawCircle(Apricot, radius * .34f, center)
            drawCircle(Navy, radius * .064f, center)
        }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = inset).rotate(-8f)
            .shadow(10.dp, RoundedCornerShape(15.dp))) {
            if (art == null) AlbumPrint(9, Modifier.size(coverSize).clip(RoundedCornerShape(15.dp)))
            else key(art.key) { Cover(art, coverSize) }
        }
        Column(Modifier.padding(start = 19.dp, top = 17.dp, bottom = 16.dp,
            end = coverSize + inset + 10.dp)) {
            Strong(label, 14, Color(0xffd5efe6))
            Spacer(Modifier.height(7.dp))
            Strong(title, if (narrow) 20 else 24, Color.White, lines = 2)
            if (artist.isNotBlank()) Text(artist, color = Color.White.copy(.84f), fontSize = 15.sp,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.clip(CircleShape).background(Color.White).clickable(onClick = listen)
                .heightIn(min = 48.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Glyph(icon, Navy, 18.dp, if (icon == Mark.PLAY && action != "播放") "从上次位置继续" else null)
                Strong(action, 15, Navy, lines = 2)
            }
        }
        if (fraction > 0f) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .height(4.dp).background(Color.White.copy(.12f))) {
            Spacer(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(Foam))
        }
    }
}

@Composable
private fun SourcePair(showNas: Boolean, route: NasRoute?, doors: MusicDoors) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < (299 * LocalDensity.current.fontScale).dp
        @Composable fun source(modifier: Modifier, mark: Mark, title: String, hint: String,
                               ink: Color, paper: Color, open: () -> Unit) {
            Row(modifier.clip(RoundedCornerShape(20.dp)).background(paper).clickable(onClick = open)
                .heightIn(min = if (stacked) 64.dp else 82.dp).padding(horizontal = 11.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.size(36.dp).background(ink, CircleShape), contentAlignment = Alignment.Center) {
                    Glyph(mark, Color.White, 21.dp)
                }
                Column(Modifier.weight(1f)) {
                    Strong(title, 16, ink, Modifier.fillMaxWidth(), lines = 2)
                    Small(hint, ink, lines = 2)
                }
                if (stacked) Glyph(Mark.DOWN, ink, 17.dp, modifier = Modifier.rotate(-90f))
            }
        }
        @Composable fun library(modifier: Modifier) {
            when {
                showNas -> source(modifier, Mark.SERVER, "飞牛音乐", route?.label ?: "连接曲库",
                    Color(0xff145f56), Color(0xffd9eee8), doors.nas)
                doors.online -> source(modifier, Mark.BOOKMARK, "在线收藏", "服务器收藏",
                    Color(0xff145f56), Color(0xffd9eee8)) { doors.choose(1) }
                else -> source(modifier, Mark.LIBRARY, "我的歌单", "浏览与创建",
                    Color(0xff145f56), Color(0xffd9eee8), doors.mixes)
            }
        }
        @Composable fun cloud(modifier: Modifier) {
            source(modifier, Mark.CLOUD, "网易云歌单", if (doors.online) "在线音乐" else "连接服务",
                Color(0xff9e3c38), Color(0xfffae5df), doors.cloud)
        }
        if (stacked) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            library(Modifier.fillMaxWidth())
            cloud(Modifier.fillMaxWidth())
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            library(Modifier.weight(1f))
            cloud(Modifier.weight(1f))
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
