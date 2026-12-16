package site.litzs.pulse.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import site.litzs.pulse.data.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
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
    var lifted: Rect? = null
    var coverAlpha by mutableFloatStateOf(1f)
    fun expand() { page = 0 }
    fun queue() { page = 2 }
    fun close() { page = -1; lifted = null; coverAlpha = 1f }
    companion object {
        val saver = Saver<MusicWindow, Int>(save = { it.page }, restore = { MusicWindow(it) })
    }
}
internal val LocalMusicWindow = staticCompositionLocalOf<MusicWindow?> { null }

@Composable
internal fun GlobalPlayback(window: MusicWindow, root: Boolean) {
    val display = remember { LitzPlayer.state.map { it.track != null }.distinctUntilChanged() }
    val visible by display.collectAsStateWithLifecycle(false)
    if (visible) Box(Modifier.windowInsetsPadding(WindowInsets.systemBars.only(
        if (root) WindowInsetsSides.Horizontal else WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
        PlayerStrip(queue = window::queue, open = window::expand)
    }
}

private val panelThreshold = 32.dp

/** Distances are in multiples of the commit threshold. A null update releases the preview. */
@Composable
internal fun Modifier.pullMusicPanel(
    entry: Long?, layout: Any? = null, preview: (Float?) -> Unit, open: (Float) -> Unit
): Modifier {
    val threshold = with(LocalDensity.current) { panelThreshold.toPx() }
    val progress by rememberUpdatedState(preview)
    val expand by rememberUpdatedState(open)
    return pointerInput(entry, layout, threshold) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var delta = Offset.Zero
            var held = false
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed || entry != LitzPlayer.state.value.currentId) break
                    delta += change.positionChange()
                    if (!held) {
                        if (!change.pressed) break
                        if (delta.getDistance() < viewConfiguration.touchSlop) continue
                        if (-delta.y <= abs(delta.x) * 1.15f) break
                        held = true
                    }
                    change.consume()
                    val amount = (-delta.y / threshold).coerceAtLeast(0f)
                    progress(amount)
                    if (!change.pressed) {
                        if (amount >= 1f) expand(amount)
                        break
                    }
                }
            } finally {
                if (held) progress(null)
            }
        }
    }
}

@Composable
internal fun PlayerStrip(queue: (() -> Unit)? = null, open: () -> Unit) {
    val c = LocalContext.current
    val window = LocalMusicWindow.current
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val song = deck.track ?: return
    val directionality = androidx.compose.ui.platform.LocalLayoutDirection.current
    val density = LocalDensity.current
    val threshold = with(density) { panelThreshold.toPx() }
    val travel = threshold * 5
    var widthPx by remember { mutableIntStateOf(0) }
    var pull by remember(deck.currentId) { mutableFloatStateOf(0f) }
    var held by remember(deck.currentId) { mutableStateOf(false) }
    val settle by animateFloatAsState(pull, animationSpec = if (held) androidx.compose.animation.core.snap()
        else androidx.compose.animation.core.tween(165), label = "放回播放栏")
    val lift = if (held) pull else settle
    val fraction = lift / travel
    // The pointer surface never moves. Only its children follow the finger, including on reversal.
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 5.dp)
        .onSizeChanged { widthPx = it.width }.testTag("music-strip")
        .pullMusicPanel(deck.currentId, widthPx to directionality, preview = { amount ->
            held = amount != null
            pull = ((amount ?: 0f) * threshold).coerceAtMost(travel)
        }) { amount ->
            val start = window?.anchor
            if (start != null && !start.isEmpty && widthPx >= with(density) { 212.dp.toPx() }) {
                val k = (amount / 5f).coerceAtMost(1f)
                val dx = (widthPx / 2f - with(density) { 31.dp.toPx() }) * k
                val radius = start.width * (.5f + k)
                val sign = if (directionality == LayoutDirection.Ltr) 1 else -1
                window?.lifted = Rect(start.center + Offset(sign * dx, -travel * k), radius)
            }
            open()
        }) {
        val width = maxWidth
        val shape = RoundedCornerShape(23.dp)
        Box(Modifier.matchParentSize().graphicsLayer {
            transformOrigin = TransformOrigin(.5f, 1f)
            scaleY = 1f + lift / size.height.coerceAtLeast(1f) * 1.4f
        }.shadow(5.dp, shape).background(Brush.horizontalGradient(listOf(Navy, Color(0xff20433f))), shape))
        Row(Modifier.fillMaxWidth().padding(start = 9.dp, end = 5.dp, top = 7.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).zIndex(1f).clickable(onClickLabel = "展开播放器", onClick = open)
                .testTag("open-player").heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (width >= 212.dp) Box(Modifier.zIndex(1f).onGloballyPositioned { window?.anchor = it.boundsInWindow() }) {
                    Box(Modifier.graphicsLayer {
                        val sign = if (directionality == LayoutDirection.Ltr) 1 else -1
                        translationX = sign * (widthPx / 2f - 31.dp.toPx()) * fraction
                        translationY = -lift
                        scaleX = 1f + 2f * fraction
                        scaleY = scaleX
                        alpha = window?.coverAlpha ?: 1f
                    }) { key(song.key) { Cover(song, 44.dp) } }
                }
                Column(Modifier.weight(1f)) {
                    Strong(song.name, 15, Color.White)
                    Small(when {
                        held && pull >= threshold -> "松开展开"
                        held -> "继续上拉"
                        deck.failure == PlaybackIssue.POSITION -> "无法恢复位置，点此换源"
                        deck.error.isNotBlank() -> "播放中断，点此重试或换源"
                        deck.loading -> "正在缓冲"
                        deck.ended -> "播放结束"
                        else -> song.artist.ifBlank { song.provider } +
                            if (width > 312.dp) "  ·  " + clockText(deck.position) else ""
                    }, if (deck.error.isEmpty()) Cloud else Apricot, lines = 1)
                }
            }
            val active = (deck.playing || deck.loading) && deck.error.isBlank()
            IconButton({ if (deck.error.isNotBlank()) open() else deck.toggleHere(c) }) {
                Box(Modifier.size(37.dp).background(Foam, CircleShape), contentAlignment = Alignment.Center) {
                    if (deck.error.isNotBlank()) Glyph(Mark.ALERT, Navy, 20.dp, "查看播放中断原因")
                    else Glyph(if (active) Mark.PAUSE else Mark.PLAY, Navy, 18.dp, if (active) "暂停" else "继续播放")
                }
            }
            if (width >= (230 + 62 * density.fontScale).dp) SkipButton(1, Color.White, 48.dp) { LitzPlayer.next(c,1) }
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
        Box(Modifier.fillMaxWidth().padding(horizontal = 15.dp).align(Alignment.BottomCenter).height(2.dp).background(Color.White.copy(.14f))) {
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
