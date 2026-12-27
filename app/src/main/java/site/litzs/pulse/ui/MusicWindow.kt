package site.litzs.pulse.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.abs
import kotlin.math.roundToInt

/** One control surface per activity, independent of the screen navigation back stack. */
@Stable
internal class MusicWindow(initial: Int = -1) {
    var page by mutableIntStateOf(initial.coerceAtLeast(-1))
        private set
    var hidden by mutableStateOf(initial == -2)
        private set
    var anchor by mutableStateOf(Rect.Zero)
    var lifted: Rect? = null
    var coverAlpha by mutableFloatStateOf(1f)
    fun hide() { if (page < 0) { hidden = true; anchor = Rect.Zero; lifted = null } }
    fun reveal() { hidden = false }
    fun expand() { reveal(); page = 0 }
    fun queue() { reveal(); page = 2 }
    fun close() { page = -1; lifted = null; coverAlpha = 1f }
    companion object {
        val saver = Saver<MusicWindow, Int>(save = { if (it.hidden) -2 else it.page }, restore = { MusicWindow(it) })
    }
}
internal val LocalMusicWindow = staticCompositionLocalOf<MusicWindow?> { null }

private enum class BarMode { NONE, STRIP, HANDLE, RESUME }
private fun barMode(deck: Deck) = when {
    deck.track == null -> BarMode.NONE
    deck.dismissed -> BarMode.RESUME
    else -> BarMode.STRIP
}

@Composable
private fun playbackMode(window: MusicWindow, musicPage: Boolean): BarMode {
    val c = LocalContext.current
    // Progress updates must not run the transition or recompose the whole host.
    val playback = LitzPlayer.state.collectAsStateWithLifecycle()
    val state by remember(playback) {
        derivedStateOf(structuralEqualityPolicy()) { barMode(playback.value) }
    }
    LaunchedEffect(window.page, state) {
        if (state == BarMode.NONE) window.reveal()
        if (window.page >= 0 && state == BarMode.RESUME) LitzPlayer.showPlayer(c)
    }
    return when {
        state == BarMode.RESUME && !musicPage -> BarMode.NONE
        state == BarMode.STRIP && window.hidden -> BarMode.HANDLE
        else -> state
    }
}

/** The expanded player reserves space. The handle alone floats over the page, outside its pager. */
@Composable
internal fun GlobalPlayback(
    window: MusicWindow, root: Boolean, modifier: Modifier = Modifier,
    musicPage: Boolean = false, enabled: Boolean = true, content: @Composable () -> Unit,
) {
    val c = LocalContext.current
    val mode = if (enabled) playbackMode(window, musicPage) else BarMode.NONE
    val sides = if (root) WindowInsetsSides.Horizontal else WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(1f)) { content() }
            if (enabled) AnimatedVisibility(
                visible = mode == BarMode.STRIP,
                enter = expandVertically(tween(175)) + fadeIn(tween(145, 30)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(90)),
            ) {
                Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.systemBars.only(sides))) {
                    PlayerStrip(queue = window::queue, open = window::expand)
                }
            }
        }
        if (mode == BarMode.HANDLE || mode == BarMode.RESUME) {
            Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.systemBars.only(sides)).imePadding()) {
                PlaybackHandle(mode == BarMode.RESUME) {
                    window.reveal()
                    if (mode == BarMode.RESUME) LitzPlayer.showPlayer(c)
                }
            }
        }
    }
}

/** A small pull tab, always above system gestures. Restoring never starts audio. */
@Composable
private fun PlaybackHandle(stopped: Boolean, restore: () -> Unit) {
    val playback = LitzPlayer.state.collectAsStateWithLifecycle()
    val id by remember(playback) {
        derivedStateOf(structuralEqualityPolicy()) { playback.value.currentId }
    }
    var pull by remember(id) { mutableFloatStateOf(0f) }
    val label = if (stopped) "恢复播放条" else "显示播放条"
    // Keep the sides completely passive. Even on a non-scrolling page a centre action
    // can be reached by sliding the tab aside. The fraction stays valid after rotation.
    var position by rememberSaveable { mutableFloatStateOf(0f) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        val short = with(LocalDensity.current) { 78.dp + 13.sp.toDp() * label.length > maxWidth * .47f }
        var width by remember { mutableIntStateOf(0) }
        val travel = ((constraints.maxWidth - width) / 2f).coerceAtLeast(0f)
        val drag = rememberDraggableState { dx ->
            if (travel > 0f) position = (position + dx / travel).coerceIn(-1f, 1f)
        }
        Box(Modifier.absoluteOffset { IntOffset((position * travel).roundToInt(), 0) }
            .onSizeChanged { width = it.width }
            .heightIn(min = 48.dp).testTag(if (stopped) "music-restore" else "music-reveal")
            .semantics {
                if (short) contentDescription = label
                customActions = listOf(
                    CustomAccessibilityAction("移到左边") { position = -1f; true },
                    CustomAccessibilityAction("移到右边") { position = 1f; true },
                    CustomAccessibilityAction("移回中间") { position = 0f; true },
                )
            }
            .draggable(drag, Orientation.Horizontal)
            .pullMusicPanel(id, thresholdDp = 19.dp, preview = { pull = (it ?: 0f).coerceAtMost(2f) }) { restore() }
            .clip(CircleShape).clickable(role = Role.Button, onClickLabel = label, onClick = restore),
            contentAlignment = Alignment.Center) {
            Row(Modifier.graphicsLayer { translationY = -5.dp.toPx() * pull }
                .shadow(3.dp, CircleShape)
                .background(if (stopped) Panel else Navy, CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Glyph(Mark.MUSIC, if (stopped) Tide else Foam, 16.dp)
                if (!short) Text(label, color = if (stopped) Print else Color.White, fontSize = 13.sp,
                    maxLines = 1, lineHeight = 18.sp)
                Glyph(Mark.DOWN, if (stopped) Quiet else Foam, 15.dp, modifier = Modifier.rotate(180f))
            }
        }
    }
}

private val panelThreshold = 32.dp

/** Distances are in multiples of the commit threshold. A null update releases the preview. */
@Composable
internal fun Modifier.pullMusicPanel(
    entry: Long?, layout: Any? = null, thresholdDp: Dp = panelThreshold,
    hide: (() -> Unit)? = null, preview: (Float?) -> Unit, open: (Float) -> Unit
): Modifier {
    val threshold = with(LocalDensity.current) { thresholdDp.toPx() }
    val progress by rememberUpdatedState(preview)
    val expand by rememberUpdatedState(open)
    val collapse by rememberUpdatedState(hide)
    return pointerInput(entry, layout, threshold, hide != null) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var delta = Offset.Zero
            var direction = 0
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed || entry != LitzPlayer.state.value.currentId) break
                    delta += change.positionChange()
                    if (direction == 0) {
                        if (!change.pressed) break
                        if (delta.getDistance() < viewConfiguration.touchSlop) continue
                        if (abs(delta.y) <= abs(delta.x) * 1.15f || delta.y > 0f && collapse == null) break
                        direction = if (delta.y > 0f) 1 else -1
                    }
                    change.consume()
                    val amount = (direction * delta.y / threshold).coerceAtLeast(0f)
                    progress(-direction * amount)
                    if (!change.pressed) {
                        if (direction == 1 && amount >= .78f) collapse?.invoke()
                        else if (direction == -1 && amount >= 1f) expand(amount)
                        break
                    }
                }
            } finally {
                if (direction != 0) progress(null)
            }
        }
    }
}

@Composable
internal fun PlayerStrip(queue: (() -> Unit)? = null, open: () -> Unit) {
    val c = LocalContext.current
    val owner = LocalMusicWindow.current
    val window = owner ?: rememberSaveable(saver = MusicWindow.saver) { MusicWindow() }
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val song = deck.track ?: return
    val hidden = rememberSongHidden()
    if (owner == null && (window.hidden || deck.dismissed)) {
        PlaybackHandle(deck.dismissed) { window.reveal(); LitzPlayer.showPlayer(c) }
        return
    }
    val directionality = androidx.compose.ui.platform.LocalLayoutDirection.current
    val interactive = window.page < 0 && !window.hidden && !deck.dismissed
    val density = LocalDensity.current
    val threshold = with(density) { panelThreshold.toPx() }
    val travel = threshold * 5
    var widthPx by remember { mutableIntStateOf(0) }
    var pull by remember(deck.currentId) { mutableFloatStateOf(0f) }
    var held by remember(deck.currentId) { mutableStateOf(false) }
    val settle by animateFloatAsState(pull, animationSpec = if (held) androidx.compose.animation.core.snap()
        else androidx.compose.animation.core.tween(165), label = "放回播放栏")
    val shift = if (held) pull else settle
    val lift = shift.coerceAtLeast(0f)
    val tucked = (-shift / threshold).coerceIn(0f, 1f)
    val fraction = lift / travel
    // The pointer surface never moves. Only its children follow the finger, including on reversal.
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        .onSizeChanged { widthPx = it.width }.testTag("music-strip")
        .pullMusicPanel(deck.currentId, widthPx to directionality, hide = window::hide, preview = { amount ->
            held = amount != null
            pull = ((amount ?: 0f) * threshold).coerceIn(-threshold, travel)
        }) { amount ->
            val start = window.anchor
            if (!start.isEmpty && widthPx >= with(density) { 256.dp.toPx() }) {
                val k = (amount / 5f).coerceAtMost(1f)
                val dx = (widthPx / 2f - with(density) { 31.dp.toPx() }) * k
                val radius = start.width * (.5f + k)
                val sign = if (directionality == LayoutDirection.Ltr) 1 else -1
                window.lifted = Rect(start.center + Offset(sign * dx, -travel * k), radius)
            }
            if (interactive) open()
        }.graphicsLayer {
            translationY = 11.dp.toPx() * tucked
            scaleX = 1f - .10f * tucked
            scaleY = 1f - .09f * tucked
        }) {
        val width = maxWidth
        val shape = RoundedCornerShape(23.dp)
        Box(Modifier.matchParentSize().graphicsLayer {
            transformOrigin = TransformOrigin(.5f, 1f)
            scaleY = 1f + lift / size.height.coerceAtLeast(1f) * 1.4f
        }.shadow(5.dp, shape).background(Brush.horizontalGradient(listOf(Navy, Color(0xff20433f))), shape))
        Row(Modifier.fillMaxWidth().padding(start = 9.dp, end = 3.dp, top = 7.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).zIndex(1f)
                .semantics { customActions = listOf(CustomAccessibilityAction("隐藏播放条，音乐继续") {
                    window.hide(); true
                }) }
                .combinedClickable(enabled = interactive, role = Role.Button, onClickLabel = "展开播放器", onClick = open,
                    onLongClickLabel = "隐藏播放条", onLongClick = window::hide)
                .testTag("open-player").heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (width >= 256.dp) Box(Modifier.zIndex(1f).onGloballyPositioned { window.anchor = it.boundsInWindow() }) {
                    Box(Modifier.graphicsLayer {
                        val sign = if (directionality == LayoutDirection.Ltr) 1 else -1
                        translationX = sign * (widthPx / 2f - 31.dp.toPx()) * fraction
                        translationY = -lift
                        scaleX = 1f + 2f * fraction
                        scaleY = scaleX
                        alpha = window.coverAlpha
                    }) {
                        if (hidden) Vinyl(Modifier.size(44.dp))
                        else key(song.key) { Cover(song, 44.dp) }
                    }
                }
                Column(Modifier.weight(1f).testTag("player-strip-meta")) {
                    Strong(if (hidden) "音乐" else song.name, 15, Color.White)
                    val hint = when {
                        held && tucked >= .78f -> "松开隐藏"
                        held && tucked > 0f -> "下拉隐藏"
                        held && pull >= threshold -> "松开展开"
                        held -> "继续上拉"
                        deck.failure == PlaybackIssue.POSITION -> "无法恢复位置，点此换源"
                        deck.error.isNotBlank() -> "播放中断，点此重试或换源"
                        deck.loading -> "正在缓冲"
                        deck.ended -> "播放结束"
                        else -> null
                    }
                    val tone = if (deck.error.isEmpty()) Cloud else Apricot
                    val artist = song.artist.ifBlank { song.provider }
                    if (hint != null) {
                        Small(hint, tone, lines = 1)
                    } else if (hidden) {
                        Small(clockText(deck.position) + " / " + clockText(deck.duration), tone,
                            Modifier.testTag("player-strip-time"), lines = 1)
                    } else if (width > 354.dp && density.fontScale < 1.2f) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Small(artist, tone, Modifier.weight(1f, fill = false), lines = 1)
                            Small(
                                clockText(deck.position) + " / " + clockText(deck.duration),
                                tone,
                                Modifier.padding(start = 5.dp).testTag("player-strip-time"),
                                lines = 1,
                            )
                        }
                    } else {
                        Small(artist, tone, lines = 1)
                    }
                }
            }
            val active = (deck.playing || deck.loading) && deck.error.isBlank()
            IconButton({ if (deck.error.isNotBlank()) open() else deck.toggleHere(c) }, enabled = interactive) {
                Box(Modifier.size(37.dp).background(Foam, CircleShape), contentAlignment = Alignment.Center) {
                    if (deck.error.isNotBlank()) Glyph(Mark.ALERT, Navy, 20.dp, "查看播放中断原因")
                    else Glyph(if (active) Mark.PAUSE else Mark.PLAY, Navy, 18.dp, if (active) "暂停" else "继续播放")
                }
            }
            if (width >= (262 + 62 * density.fontScale).dp) SkipButton(1, Color.White, 48.dp) {
                if (interactive) LitzPlayer.next(c, 1)
            }
            if (width >= 224.dp) IconButton(queue ?: open, enabled = interactive) {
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
            IconButton(onClick = {
                LitzPlayer.closePlayer(c, deck.currentId)
            }, modifier = Modifier.testTag("music-close"), enabled = interactive) {
                Box(Modifier.size(29.dp).background(Color.White.copy(.13f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Glyph(Mark.CLOSE, Color.White, 17.dp, "关闭播放器并停止播放")
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 15.dp).align(Alignment.BottomCenter).height(2.dp)
            .background(Color.White.copy(.14f)).testTag("player-strip-progress")) {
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
