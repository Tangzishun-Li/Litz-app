package site.litzs.pulse.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import site.litzs.pulse.data.*
import kotlin.math.roundToLong

internal fun seekMillis(x: Float, width: Float, snap: Float, duration: Long): Long {
    val ms = (x.toDouble().coerceIn(0.0, width.toDouble()) / width.coerceAtLeast(1f) * duration).roundToLong()
    return if (x <= snap && ms <= 1300) 0 else ms
}

internal fun parseSeekTime(text: String, duration: Long): Long? {
    val parts = text.trim().replace('：', ':').split(':')
    if (parts.size !in 1..3) return null
    var seconds = 0L
    for ((i, part) in parts.withIndex()) {
        if (part.isEmpty() || !part.all(Char::isDigit)) return null
        val value = part.toIntOrNull() ?: return null
        if (i > 0 && value >= 60) return null
        seconds = seconds * 60 + value
    }
    return (seconds * 1000).takeIf { it <= duration }
}

internal data class SeekPreview(val target: Long, val cancel: Boolean)

@Composable
internal fun MusicSeek(
    deck: Deck, route: NasRoute?, peaks: FloatArray?, preview: SeekPreview?,
    inlineTime: Boolean = false, onPreview: (SeekPreview?) -> Unit,
) {
    val c = LocalContext.current
    val duration = deck.duration
    val id = deck.currentId
    val canSeek = duration > 0 && deck.seekable && deck.failure == PlaybackIssue.NONE && deck.error.isBlank()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    var exact by remember(id, route, canSeek) { mutableStateOf(false) }
    val position = (preview?.target ?: deck.position).coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    fun commit(target: Long): Boolean {
        val live = LitzPlayer.state.value
        if (live.currentId != id || live.duration != duration || !live.seekable ||
            live.failure != PlaybackIssue.NONE || live.error.isNotBlank() || LitzPlayer.route.value != route ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        LitzPlayer.seek(c, target.coerceIn(0, duration))
        return true
    }
    @Composable fun Timeline(modifier: Modifier) {
        val fraction = position.toFloat() / duration
        val wave by animateFloatAsState(if (peaks == null) 0f else 1f, tween(220), label = "本机振幅")
        val color = if (preview?.cancel == true) Copper else Tide
        Box(modifier, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxWidth().height(48.dp).testTag("music-seek").semantics {
                contentDescription = "播放进度"
                stateDescription = clockText(position) + " / " + clockText(duration)
                progressBarRangeInfo = ProgressBarRangeInfo(position.toFloat(), 0f..duration.toFloat())
                setProgress { commit(it.roundToLong()) }
                customActions = listOf(
                    CustomAccessibilityAction("后退五秒") { commit(position - 5000) },
                    CustomAccessibilityAction("前进五秒") { commit(position + 5000) },
                    CustomAccessibilityAction("输入时间") { exact = true; true }
                )
            }.pointerInput(id, duration, route, phase) {
                val cancelDistance = 48.dp.toPx()
                val snap = 9.dp.toPx()
                val inset = 9.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val width = (size.width - 2 * inset).coerceAtLeast(1f)
                    fun at(p: Offset) = SeekPreview(seekMillis(p.x - inset, width, snap, duration),
                        down.position.y - p.y >= cancelDistance)
                    try {
                        onPreview(at(down.position))
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed) break
                            val point = at(change.position)
                            change.consume()
                            if (!change.pressed) {
                                if (!point.cancel) commit(point.target)
                                break
                            }
                            onPreview(point)
                        }
                    } finally {
                        onPreview(null)
                    }
                }
            }) {
                val start = 9.dp.toPx()
                val width = (size.width - 2 * start).coerceAtLeast(1f)
                val tip = Offset(start + width * fraction, center.y)
                val left = Offset(start, center.y)
                val bar = (if (preview == null) 5.dp.toPx() else 8.dp.toPx()) * (1f - .72f * wave)
                drawLine(Line, left, Offset(start + width, center.y), bar, StrokeCap.Round)
                if (deck.buffered > position) drawLine(Tide.copy(.22f), left,
                    Offset(start + width * (deck.buffered.toFloat() / duration).coerceAtMost(1f), center.y), bar, StrokeCap.Round)
                drawLine(color, left, tip, bar, StrokeCap.Round)
                if (peaks != null && wave > 0f) {
                    val count = (width / 4.dp.toPx()).toInt().coerceIn(1, peaks.size)
                    val spacing = width / count
                    for (i in 0 until count) {
                        var peak = 0f
                        for (j in i * peaks.size / count until (i + 1) * peaks.size / count)
                            peak = maxOf(peak, peaks[j])
                        val x = start + (i + .5f) * spacing
                        val h = (1.5f + 14f * peak) * density * wave
                        drawLine(if (x <= tip.x) color else Quiet.copy(.39f),
                            Offset(x, center.y - h), Offset(x, center.y + h), spacing * .58f, StrokeCap.Round)
                    }
                }
                if (preview != null) drawCircle(color.copy(.15f), 17.dp.toPx(), tip)
                drawCircle(color, 8.dp.toPx(), tip)
                drawCircle(Color.White, 3.dp.toPx(), tip)
            }
            if (preview != null) Surface(Modifier.offset(y = (-34).dp).testTag("seek-hint"),
                shape = RoundedCornerShape(16.dp), color = if (preview.cancel) Copper else Navy) {
                Small(if (preview.cancel) "松开取消" else clockText(position) + "  ·  上划取消",
                    Color.White, Modifier.padding(horizontal = 13.dp, vertical = 5.dp), lines = 1)
            }
        }
    }
    @Composable fun Elapsed() {
        if (canSeek) Row(Modifier.testTag("seek-exact").clip(RoundedCornerShape(10.dp))
            .clickable(onClickLabel = "精确定位") { exact = true }
            .sizeIn(minHeight = 48.dp, minWidth = 48.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Strong(clockText(position), 14, Tide)
            Glyph(Mark.EDIT, Tide, 14.dp, "精确定位")
        } else Strong(clockText(position), 14, Quiet)
    }
    val end = if (duration > 0) clockText(duration) else "--:--"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep the slider's coordinate system stable as the elapsed digits change during a drag.
        val clockWidth = (if (duration >= 3_600_000L) 70.dp else 46.dp) * androidx.compose.ui.platform.LocalDensity.current.fontScale
        val sides = clockWidth * 2f + 24.dp
        val showState = maxWidth >= sides + 116.dp
        if (inlineTime && canSeek && maxWidth >= sides + 148.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(clockWidth + 24.dp)) { Elapsed() }
                Timeline(Modifier.weight(1f))
                Box(Modifier.width(clockWidth), contentAlignment = Alignment.CenterEnd) { Strong(end, 14, Quiet) }
            }
        } else Column(Modifier.fillMaxWidth()) {
            if (canSeek) Timeline(Modifier.fillMaxWidth())
            else {
                Spacer(Modifier.height(12.dp))
                if (deck.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Tide)
                else if (duration > 0) LinearProgressIndicator(progress = { position.toFloat() / duration },
                    modifier = Modifier.fillMaxWidth(), color = Quiet)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Elapsed() }
                if (showState) {
                    val state = when {
                        deck.loading -> "正在缓冲"
                        deck.ended -> "已播完"
                        deck.playing -> "正在播放"
                        position > 0 -> "已暂停"
                        else -> "准备播放"
                    }
                    Strong(state, 14, if (deck.playing) Tide else Quiet)
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { Strong(end, 14, Quiet) }
            }
        }
    }
    if (exact && canSeek) {
        var input by remember { mutableStateOf(clockText(position)) }
        val parsed = parseSeekTime(input, duration)
        AlertDialog(onDismissRequest = { exact = false }, title = { Text("精确定位") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(input, { input = it.take(14) }, singleLine = true, isError = parsed == null,
                    modifier = Modifier.testTag("seek-time"), label = { Text("秒数或时:分:秒") })
                Small("可输入 83 或 1:23，最晚 " + clockText(duration), if (parsed == null) Copper else Quiet)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (step in listOf(-5, -1, 1, 5)) TextButton({
                        input = clockText(((parsed ?: position) + step * 1000L).coerceIn(0, duration))
                    }, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                        Text(if (step > 0) "+$step 秒" else "$step 秒")
                    }
                }
            }
        }, confirmButton = {
            TextButton({ parsed?.let { commit(it) }; exact = false }, enabled = parsed != null) { Text("跳转") }
        }, dismissButton = { TextButton({ exact = false }) { Text("取消") } })
    }
}
