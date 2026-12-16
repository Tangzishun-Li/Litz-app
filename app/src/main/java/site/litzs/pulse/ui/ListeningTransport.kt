package site.litzs.pulse.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import site.litzs.pulse.data.*

/** A sheet action may outlive the occurrence, including when the next song has the same media key. */
internal fun Deck.toggleHere(c: Context) {
    val live = LitzPlayer.state.value
    if (currentId == null || currentId != live.currentId || failure != live.failure ||
        error.isBlank() != live.error.isBlank()) return
    if (failure == PlaybackIssue.POSITION && LitzPlayer.service == null) LitzPlayer.seek(c, 0L)
    LitzPlayer.toggle(c)
}

internal val Deck.transportLabel: String get() = when {
    failure == PlaybackIssue.POSITION -> "从头播放"
    error.isNotBlank() -> "重试播放"
    playing || loading -> "暂停播放"
    else -> "播放"
}

@Composable
internal fun PlaybackRecovery(deck: Deck, versions: () -> Unit, settings: () -> Unit) {
    val c = LocalContext.current
    val startOver = deck.failure == PlaybackIssue.POSITION
    val time = clockText(deck.position)
    val message = when (deck.failure) {
        PlaybackIssue.NETWORK -> "网络连接中断"
        PlaybackIssue.POSITION -> "此音源无法恢复到 " + time
        PlaybackIssue.LIMITED -> "仅在 Wi-Fi 或有线网络下播放"
        PlaybackIssue.ACCOUNT -> "授权已失效，请重新连接"
        else -> deck.error
    }
    val retry = when {
        startOver -> "从头播放"
        deck.position > 0 -> "从 " + time + " 重试"
        else -> "重试播放"
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SoftOrange)
        .padding(start = 13.dp, end = 9.dp, bottom = 7.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong(message, 15, Copper, Modifier.weight(1f), lines = 3)
            IconButton(settings) { Glyph(Mark.SETTINGS, Copper, 21.dp, "播放与网络设置") }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button({ deck.toggleHere(c) }, Modifier.weight(1.12f),
                colors = ButtonDefaults.buttonColors(containerColor = Navy),
                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 8.dp)) { Text(retry) }
            TextButton(versions, Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 3.dp)) {
                Strong("找其他版本", 15, Copper, lines = 2)
            }
        }
    }
}

@Composable
internal fun ModeButton(deck: Deck, enabled: Boolean = true) {
    val c = LocalContext.current
    val mode = deck.mode
    IconButton({
        LitzPlayer.changeMode(c)
        Toast.makeText(c, LitzPlayer.state.value.mode.label, Toast.LENGTH_SHORT).show()
    }, enabled = enabled, modifier = Modifier.semantics {
        contentDescription = "切换播放模式"
        stateDescription = mode.label
    }) {
        val ink = if (enabled) Navy else Quiet
        Canvas(Modifier.size(25.dp)) {
            val u = size.minDimension / 24f
            fun line(x: Int, y: Int, x2: Int, y2: Int) {
                drawLine(ink, Offset(x * u, y * u), Offset(x2 * u, y2 * u), 2f * u, StrokeCap.Round)
            }
            fun end(y: Int) {
                line(18, y - 3, 21, y)
                line(18, y + 3, 21, y)
            }
            when (mode) {
                QueueMode.ORDERED -> {
                    line(3, 5, 17, 5)
                    line(3, 11, 14, 11)
                    line(3, 17, 21, 17)
                    end(17)
                }
                QueueMode.RANDOM -> {
                    line(3, 6, 6, 6); line(6, 6, 9, 9)
                    line(14, 15, 17, 18); line(17, 18, 21, 18); end(18)
                    line(3, 18, 6, 18); line(6, 18, 17, 6); line(17, 6, 21, 6); end(6)
                }
                else -> {
                    line(3, 12, 3, 8); line(3, 8, 5, 6); line(5, 6, 21, 6); end(6)
                    line(21, 12, 21, 16); line(21, 16, 19, 18); line(19, 18, 3, 18)
                    line(6, 15, 3, 18); line(6, 21, 3, 18)
                    if (mode == QueueMode.ONE) { line(10, 11, 12, 9); line(12, 9, 12, 15) }
                }
            }
        }
    }
}

@Composable
internal fun Transport(deck: Deck, compact: Boolean, allowModeChange: Boolean = true) {
    val c = LocalContext.current
    val active = (deck.playing || deck.loading) && deck.error.isBlank()
    Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 3.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        ModeButton(deck, enabled = allowModeChange)
        SkipButton(-1) { LitzPlayer.next(c, -1) }
        Box(Modifier.size(if (compact) 58.dp else 76.dp).shadow(if (compact) 2.dp else 6.dp, CircleShape)
            .background(Navy, CircleShape).clip(CircleShape)
            .clickable(role = Role.Button) { deck.toggleHere(c) }, contentAlignment = Alignment.Center) {
            Glyph(if (active) Mark.PAUSE else Mark.PLAY, Foam, if (compact) 26.dp else 32.dp, deck.transportLabel)
        }
        SkipButton(1) { LitzPlayer.next(c, 1) }
        IconButton({
            if (!chooseSoundOutput(c)) Toast.makeText(c, "请在系统声音设置中选择输出设备", Toast.LENGTH_SHORT).show()
        }) { Glyph(Mark.HEADSET, Navy, 25.dp, "选择音频输出") }
    }
}

/** Follow actual playback order, not the storage index or a second random permutation. */
internal fun Deck.upcomingIndex(): Int? {
    val id = currentId ?: return null
    if (stopAfter) return null
    if (mode == QueueMode.ONE) return index
    if (mode == QueueMode.ORDERED) return (index + 1).takeIf { it in songs.indices }
    if (shuffled.isEmpty()) return (index + 1) % songs.size
    val slot = shuffled.indexOf(id)
    return ids.indexOf(shuffled[(slot + 1) % shuffled.size]).takeIf { it in songs.indices }
}

@Composable
internal fun QueuePeek(deck: Deck, compact: Boolean, open: () -> Unit) {
    val next = remember(deck.ids, deck.shuffled, deck.index, deck.mode, deck.stopAfter) { deck.upcomingIndex() }
    val song = next?.let { deck.songs.getOrNull(it) }
    var pull by remember(deck.currentId) { mutableFloatStateOf(0f) }
    val lift by animateFloatAsState(pull, animationSpec = if (pull > 0f) snap() else tween(170), label = "展开待播")
    val caption = when {
        pull >= 1f -> "松开展开队列"
        pull > 0f -> "上拉查看队列"
        deck.stopAfter -> "播完这首暂停"
        next == null -> if (deck.ended) "队列已播完" else "已是最后一首"
        deck.mode == QueueMode.ONE -> "单曲循环"
        else -> "接下来"
    }
    Row(Modifier.fillMaxWidth().padding(top = if (compact) 3.dp else 8.dp, bottom = if (compact) 4.dp else 14.dp)
        .testTag("queue-peek")
        .pullMusicPanel(deck.currentId, preview = { pull = (it ?: 0f).coerceAtMost(1.5f) }) { open() }
        .graphicsLayer { translationY = -lift * 14.dp.toPx() }
        .clip(RoundedCornerShape(22.dp)).background(Color.White.copy(.86f))
        .clickable(role = Role.Button, onClickLabel = "展开待播队列", onClick = open)
        .heightIn(min = if (compact) 50.dp else 72.dp)
        .padding(horizontal = 13.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!compact && song != null) key(next, song.key) { Cover(song, 46.dp) }
        else Glyph(Mark.LIBRARY, Tide, 21.dp)
        Column(Modifier.weight(1f)) {
            if (!compact || song == null || pull > 0f) Strong(caption, if (song == null) 16 else 14, Tide)
            if (song != null && (!compact || pull == 0f)) Strong(song.name, 16)
        }
        Strong("队列 " + deck.songs.size, 15, Navy, lines = 2)
        Glyph(Mark.DOWN, Navy, 16.dp, modifier = Modifier.rotate(-90f - 90f * lift.coerceAtMost(1f)))
    }
}

@Composable
internal fun PlayerTabs(page: Int, select: (Int) -> Unit) {
    Row(Modifier.clip(CircleShape).background(Color.White.copy(.68f)).padding(3.dp)) {
        listOf("封面", "歌词").forEachIndexed { i, label ->
            val chosen = page == i
            val background by androidx.compose.animation.animateColorAsState(
                if (chosen) Navy else Color.Transparent, label = "播放页签")
            Box(Modifier.clip(CircleShape).background(background)
                .semantics { selected = chosen }.clickable(role = Role.Tab) { select(i) }
                .widthIn(min = 74.dp).heightIn(min = 42.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center) {
                Strong(label, 16, if (chosen) Color.White else Print)
            }
        }
    }
}

@Composable
internal fun SourceButton(label: String, open: () -> Unit) {
    Row(Modifier.clip(CircleShape).background(Color.White.copy(.8f))
        .clickable(role = Role.Button, onClickLabel = "查找其他版本", onClick = open)
        .heightIn(min = 41.dp).padding(horizontal = 13.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Strong(label, 14, Print, Modifier.widthIn(max = 144.dp))
        Canvas(Modifier.size(17.dp)) {
            val u = size.width / 20
            drawLine(Tide, Offset(2*u, 6*u), Offset(18*u, 6*u), 2*u, StrokeCap.Round)
            drawLine(Tide, Offset(14*u, 2*u), Offset(18*u, 6*u), 2*u, StrokeCap.Round)
            drawLine(Tide, Offset(2*u, 14*u), Offset(18*u, 14*u), 2*u, StrokeCap.Round)
            drawLine(Tide, Offset(2*u, 14*u), Offset(6*u, 18*u), 2*u, StrokeCap.Round)
        }
        Strong("换源", 14, Tide)
    }
}

@Composable
internal fun PlaybackTimer(deck: Deck, close: () -> Unit) {
    var input by rememberSaveable { mutableStateOf("30") }
    val active = deck.stopAt > 0 || deck.stopAfter
    fun schedule(minutes: Int) {
        if (LitzPlayer.service != null) LitzPlayer.sleep(minutes)
        close()
    }
    AlertDialog(onDismissRequest = close, title = { Text("定时停止") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (active) Strong(if (deck.stopAfter) "播完这首暂停" else
                clockText(deck.stopAt - android.os.SystemClock.elapsedRealtime()) + " 后暂停", 15, Tide)
            OutlinedTextField(input, { input = it.filter(Char::isDigit).take(3) },
                Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(16.dp),
                label = { Text("1 至 720 分钟") },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(15, 30, 45, 60, 90).forEach { minutes ->
                    val selected = input == minutes.toString()
                    Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (selected) Navy else SoftSea).clickable { input = minutes.toString() }
                        .heightIn(min = 45.dp), contentAlignment = Alignment.Center) {
                        Strong(minutes.toString(), 15, if (selected) Color.White else Navy)
                    }
                }
            }
            if (!deck.stopAfter) FilledTonalButton({ schedule(-1) }, Modifier.fillMaxWidth()) { Text("播完这首暂停") }
            if (active) TextButton({ schedule(0) }, Modifier.fillMaxWidth()) { Text("取消定时") }
        }
    }, confirmButton = {
        TextButton({ schedule(input.toInt()) }, enabled = (input.toIntOrNull() ?: 0) in 1..720) { Text("开始倒计时") }
    }, dismissButton = { TextButton(close) { Text("返回") } })
}
