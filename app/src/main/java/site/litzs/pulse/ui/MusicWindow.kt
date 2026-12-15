package site.litzs.pulse.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import site.litzs.pulse.data.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.abs

/** One control surface per activity, independent of the screen navigation back stack. */
@Stable
internal class MusicWindow(initial: Int = -1) {
    var page by mutableIntStateOf(initial)
        private set
    var anchor by mutableStateOf(Rect.Zero)
    fun expand() { page = 0 }
    fun queue() { page = 2 }
    fun close() { page = -1 }
    companion object {
        val saver = Saver<MusicWindow, Int>(save = { it.page }, restore = { MusicWindow(it) })
    }
}
internal val LocalMusicWindow = staticCompositionLocalOf<MusicWindow?> { null }

@Composable
internal fun GlobalPlayback(window: MusicWindow, root: Boolean) {
    val display = remember { LitzPlayer.state.map { it.track != null }.distinctUntilChanged() }
    val visible by display.collectAsStateWithLifecycle(LitzPlayer.state.value.track != null)
    if (visible) Box(Modifier.windowInsetsPadding(WindowInsets.systemBars.only(
        if (root) WindowInsetsSides.Horizontal else WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
        PlayerStrip(queue = window::queue, open = window::expand)
    }
}

@Composable
internal fun PlayerStrip(queue: (() -> Unit)? = null, open: () -> Unit) {
    val c = LocalContext.current
    val window = LocalMusicWindow.current
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val song = deck.track ?: return
    val threshold = with(LocalDensity.current) { 16.dp.toPx() }
    var pull by remember { mutableFloatStateOf(0f) }
    val lift by animateFloatAsState(pull, label = "抬起播放栏")
    val expand by rememberUpdatedState(open)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 5.dp)
        .graphicsLayer { translationY = -lift * 0.36f }
        .testTag("music-strip").shadow(5.dp, RoundedCornerShape(23.dp))
        .clip(RoundedCornerShape(23.dp))
        .background(Brush.horizontalGradient(listOf(Navy, Color(0xff20433f))))
        .pointerInput(threshold) {
            detectVerticalDragGestures(
                onDragStart = { pull = 0f },
                onDragCancel = { pull = 0f },
                onDragEnd = { val launch = pull >= threshold; pull = 0f; if (launch) expand() }
            ) { change, dy -> change.consume(); pull = (pull - dy).coerceIn(0f, threshold * 3) }
        }) {
        val width = maxWidth
        Row(Modifier.fillMaxWidth().padding(start = 9.dp, end = 5.dp, top = 7.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(13.dp)).clickable(onClickLabel = "展开播放器", onClick = open)
                .testTag("open-player").heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (width >= 212.dp) Box(Modifier.onGloballyPositioned { window?.anchor = it.boundsInWindow() }) {
                    key(song.key) { Cover(song, 44.dp) }
                }
                Column(Modifier.weight(1f)) {
                    Strong(song.name, 15, Color.White)
                    Small(when {
                        deck.error.isNotBlank() -> deck.error
                        deck.loading -> "正在缓冲"
                        deck.ended -> "播放结束"
                        else -> song.artist.ifBlank { song.provider } +
                            if (width > 312.dp) "  ·  " + clockText(deck.position) else ""
                    }, if (deck.error.isEmpty()) Cloud else Apricot, lines = 1)
                }
            }
            val active = deck.playing || deck.loading
            IconButton({ LitzPlayer.toggle(c) }) {
                Box(Modifier.size(37.dp).background(Foam, CircleShape), contentAlignment = Alignment.Center) {
                    Glyph(if (active) Mark.PAUSE else Mark.PLAY, Navy, 18.dp, if (active) "暂停" else "继续播放")
                }
            }
            if (width >= 292.dp) IconButton({ LitzPlayer.next(c,1) }) {
                Glyph(Mark.NEXT, Color.White, 21.dp, "下一首")
            }
            if (width >= 224.dp) IconButton(queue ?: open) {
                Canvas(Modifier.size(22.dp).semantics { contentDescription = "打开播放队列" }) {
                    val u = size.width / 24f
                    repeat(3) { i ->
                        val y = (5 + i * 7) * u
                        drawCircle(Color.White, u * 1.4f, Offset(3 * u, y))
                        drawLine(Color.White, Offset(8 * u, y), Offset((if (i == 2) 16 else 21) * u, y),
                            2 * u, StrokeCap.Round)
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().align(Alignment.BottomCenter).height(2.dp).background(Color.White.copy(.14f))) {
            val position = if (deck.duration > 0) deck.position.toFloat() / deck.duration else 0f
            Box(Modifier.fillMaxHeight().fillMaxWidth(position.coerceIn(0f,1f)).background(Foam))
        }
    }
}

internal fun chooseSoundOutput(c: Context): Boolean {
    val opened = Build.VERSION.SDK_INT >= 34 && runCatching {
        android.media.MediaRouter2.getInstance(c).showSystemOutputSwitcher()
    }.getOrDefault(false)
    if (opened) return true
    return runCatching { c.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS)) }.isSuccess
}

internal enum class RecordGesture { PREVIOUS, NEXT, WORDS, COLLAPSE, NONE }
internal fun recordGesture(x: Float, y: Float, threshold: Float): RecordGesture {
    if (abs(x) >= threshold && abs(x) > abs(y) * 1.15f)
        return if (x > 0) RecordGesture.PREVIOUS else RecordGesture.NEXT
    if (abs(y) >= threshold && abs(y) > abs(x) * 1.15f)
        return if (y > 0) RecordGesture.COLLAPSE else RecordGesture.WORDS
    return RecordGesture.NONE
}
