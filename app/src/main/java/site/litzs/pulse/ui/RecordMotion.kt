package site.litzs.pulse.ui

import androidx.activity.BackEventCompat
import androidx.core.graphics.get
import androidx.core.graphics.scale
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChange
import site.litzs.pulse.data.LitzPlayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

/** Measure the source in the room's local coordinates, so its own animation never moves the target. */
@Stable
internal class SleeveBounds {
    var room: LayoutCoordinates? = null
    var record by mutableStateOf(Rect.Zero)
    fun placed(value: LayoutCoordinates) {
        val root = room ?: return
        if (root.isAttached && value.isAttached) record = root.localBoundingBoxOf(value, clipBounds = false)
    }
}

@Composable
internal fun PlayerStage(
    motion: ReturnMotion, page: Int, enabled: Boolean, exit: () -> Unit,
    tone: Color, bounds: SleeveBounds, content: @Composable BoxWithConstraintsScope.() -> Unit
) {
    val dock = LocalMusicWindow.current
    val origin = remember { dock?.lifted }
    val entrance = remember { Animatable(1f) }
    val onExit by rememberUpdatedState(exit)
    val hostScale = LocalDensity.current.fontScale
    Dialog(onDismissRequest = { if (enabled) motion.complete(onExit) },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            dismissOnClickOutside = false)) {
        PanelSystemBars(lightTop = true)
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            window?.setDimAmount(0f)
            window?.setWindowAnimations(0)
            onDispose { bounds.room = null; dock?.coverAlpha = 1f; dock?.lifted = null }
        }
        LaunchedEffect(Unit) {
            entrance.animateTo(0f, tween(if (origin == null) 285 else 210, easing = FastOutSlowInEasing))
        }
        LaunchedEffect(dock, page) {
            snapshotFlow { if (page != 0) 1f else ((motion.fraction - .72f) / .28f).coerceIn(0f, 1f) }
                .collect { dock?.coverAlpha = it }
        }
        PredictiveBackHandler(enabled = enabled) { events ->
            try {
                events.collect { e -> motion.drag(e.swipeEdge == BackEventCompat.EDGE_RIGHT, e.progress) }
                motion.complete(onExit)
            } catch (e: CancellationException) {
                motion.cancel()
                throw e
            }
        }
        val color by animateColorAsState(tone, tween(510), label = "唱片色调")
        BoxWithConstraints(Modifier.fillMaxSize().testTag("player-stage").onGloballyPositioned { bounds.room = it }
            .graphicsLayer {
                val leave = if (page == 0) motion.fraction else 0f
                val progress = maxOf(entrance.value, leave).coerceIn(0f, 1f)
                val launching = entrance.value > 0f && origin != null && leave == 0f
                val target = if (launching) origin else dock?.anchor?.takeUnless { it.isEmpty }
                val source = bounds.record.takeUnless { it.isEmpty }
                val center = Offset(size.width * .5f, size.height * .5f)
                val cover = source?.center ?: Offset(center.x, size.height * .36f)
                val end = target?.center ?: Offset(42.dp.toPx(), size.height - 110.dp.toPx())
                val small = ((target?.width ?: 44.dp.toPx()) / (source?.width ?: size.width * .79f))
                    .coerceIn(.08f, if (launching) .85f else .36f)
                val fraction = progress * (.55f + .45f * progress)
                val scale = 1f - (1f - small) * fraction
                scaleX = scale
                scaleY = scale
                val bend = if (entrance.value > 0f) 0f else motion.edge * size.width * .29f * progress * (1 - progress)
                translationX = (end.x - center.x - (cover.x - center.x) * small) * fraction + bend
                translationY = (end.y - center.y - (cover.y - center.y) * small) * fraction
                alpha = if (launching) 1f - .18f * progress else (1f - (progress - .72f) / .28f).coerceIn(0f,1f)
                clip = progress > 0f
                shape = RoundedCornerShape((progress * 55).dp)
                shadowElevation = if (progress > 0f) 9.dp.toPx() else 0f
            }.background(Brush.verticalGradient(listOf(lerp(Color.White, color, .15f),
                lerp(Color.White, color, .32f), Color(0xfffbf9f5), lerp(Color.White, color, .10f))))
            .windowInsetsPadding(WindowInsets.safeDrawing)) {
            // A Dialog installs its own density. Keep its pixels per dp and the
            // host's text scale so expanding the player never resets typography.
            val windowDensity = LocalDensity.current
            val density = remember(windowDensity, hostScale) {
                if (windowDensity.fontScale == hostScale) windowDensity
                else Density(windowDensity.density, hostScale)
            }
            CompositionLocalProvider(LocalDensity provides density) { content(this@BoxWithConstraints) }
        }
    }
}

@Composable
internal fun Modifier.recordDrag(
    motion: ReturnMotion, previous: () -> Unit, next: () -> Unit, words: () -> Unit, exit: () -> Unit,
    lyricsPreview: (Float) -> Unit
): Modifier {
    val threshold = with(LocalDensity.current) { 44.dp.toPx() }
    val onPrevious by rememberUpdatedState(previous)
    val onNext by rememberUpdatedState(next)
    val onLyrics by rememberUpdatedState(words)
    val onPreview by rememberUpdatedState(lyricsPreview)
    val onExit by rememberUpdatedState(exit)
    var side by remember { mutableFloatStateOf(0f) }
    val shift by animateFloatAsState(side, spring(stiffness = Spring.StiffnessMedium), label = "横向切歌")
    return graphicsLayer { translationX = shift * .24f; rotationZ = shift / threshold * 1.4f }
        .pointerInput(motion, threshold) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val entry = LitzPlayer.state.value.currentId
                var drag = Offset.Zero
                var axis: Boolean? = null
                var claimed = false
                var closing = false
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.singleOrNull()
                        if (change == null || change.id != down.id || change.isConsumed ||
                            entry != LitzPlayer.state.value.currentId) {
                            event.changes.forEach { it.consume() }
                            break
                        }
                        drag += change.positionChange()
                        if (!claimed && drag.getDistance() < viewConfiguration.touchSlop) {
                            if (!change.pressed) break
                            continue
                        }
                        claimed = true
                        change.consume()
                        if (axis == null) {
                            if (abs(drag.x) > abs(drag.y) * 1.15f) axis = true
                            else if (abs(drag.y) > abs(drag.x) * 1.15f) axis = false
                        }
                        if (!change.pressed) {
                            val action = recordGesture(drag.x, drag.y, threshold)
                            when (action) {
                                RecordGesture.PREVIOUS -> if (axis == true) onPrevious()
                                RecordGesture.NEXT -> if (axis == true) onNext()
                                RecordGesture.WORDS -> if (axis == false) onLyrics()
                                RecordGesture.COLLAPSE -> if (axis == false) {
                                    closing = true
                                    motion.complete(onExit)
                                }
                                RecordGesture.NONE -> Unit
                            }
                            break
                        }
                        if (axis == true) side = drag.x.coerceIn(-threshold * 3, threshold * 3)
                        if (axis == false) onPreview((-drag.y / threshold).coerceIn(0f, 1.5f))
                        if (axis == false && (drag.y > 0f || motion.active))
                            motion.drag(false, (drag.y / (threshold * 6f)).coerceIn(0f, .86f))
                    }
                } finally {
                    side = 0f
                    onPreview(0f)
                    if (!closing && claimed && axis == false) motion.cancel()
                }
            }
        }
}

/** Bounded sampling, off the UI thread. The result only tints the light background. */
internal fun artworkTone(bitmap: android.graphics.Bitmap): Color? {
    if (bitmap.isRecycled || bitmap.config == android.graphics.Bitmap.Config.HARDWARE) return null
    val pixels = bitmap.scale(18, 18, true)
    return try {
        var weight = 0f
        var red = 0f
        var green = 0f
        var blue = 0f
        for (x in 0..17) for (y in 0..17) {
            val pixel = Color(pixels[x, y])
            if (pixel.alpha < .65f) continue
            val low = minOf(pixel.red, pixel.green, pixel.blue)
            val high = maxOf(pixel.red, pixel.green, pixel.blue)
            val w = (.04f + high - low) * (1f - abs(.55f - high))
            red += pixel.red * w
            green += pixel.green * w
            blue += pixel.blue * w
            weight += w
        }
        if (weight <= 0f) null else Color((red / weight).coerceIn(0f,1f),
            (green / weight).coerceIn(0f,1f),(blue / weight).coerceIn(0f,1f))
    } finally { if (pixels !== bitmap) pixels.recycle() }
}
