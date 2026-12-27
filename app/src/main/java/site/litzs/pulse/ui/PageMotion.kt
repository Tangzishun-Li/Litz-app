package site.litzs.pulse.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import kotlinx.coroutines.*

internal data class PageFrame(
    val x: Float = 0f, val y: Float = 0f, val scale: Float = 1f,
    val opacity: Float = 1f, val corners: Float = 0f, val shadow: Float = 0f,
)

/** Geometry is relative to page size, mirrored for the right edge. At rest the text
 * layer is unscaled and has no clip or shadow, so glyphs remain pixel-aligned. */
internal fun returnFrame(fraction: Float, edge: Int, behind: Boolean): PageFrame {
    val f = fraction.coerceIn(0f, 1f)
    val t = f * (2f - f)
    if (behind) return PageFrame(-edge * .075f * (1f-t), 0f, .975f+.025f*t, .79f+.21f*t)
    return PageFrame(
        x = edge * (.54f*t + .49f*f*f*f*f), y = .062f*t,
        scale = 1f - .142f*t, corners = 27f*t, shadow = 14f*t)
}

internal fun slideFrame(fraction: Float, side: Int, behind: Boolean): PageFrame {
    val f = fraction.coerceIn(0f,1f)
    // Keep the two page edges touching and text at its natural scale throughout the swipe.
    return PageFrame(x = side * (if (behind) f - 1f else f))
}

/** Travel and lens shift are measured in logical slots, mirrored together at draw time. */
internal data class DockFrame(
    val travel: Float, val lensShift: Float, val stretch: Float,
    private val target: Int, private val transfer: Float,
) {
    // A tap two slots away should never light up the tab passing through the centre.
    fun focus(offset: Int): Float = when (offset) {
        0 -> 1f - transfer
        target -> transfer
        else -> 0f
    }
}

internal fun dockFrame(delta: Int, fraction: Float): DockFrame {
    val f = if (delta == 0) 0f else fraction.coerceIn(0f, 1f)
    // Reach towards the incoming tab, compress slightly on arrival, then settle.
    // Both endpoints are neutral so a reversal retraces the gesture with no spring left running.
    val pulse = 4f * f * (1f - f)
    return DockFrame(
        travel = delta * f,
        lensShift = delta.coerceIn(-1, 1) * pulse * (.44f - .60f * f),
        stretch = pulse * (.48f - .8f * f * f),
        target = delta, transfer = f * f * (3f - 2f * f),
    )
}

/** Side is physical motion. Tab order follows the layout direction. */
internal fun adjacentTab(current: Int, side: Int, rtl: Boolean): Int = current + if (rtl) side else -side

internal fun ringStep(current: Int, side: Int, rtl: Boolean, size: Int): Int =
    Math.floorMod(adjacentTab(current, side, rtl), size)

/** Shortest signed distance, including a tap across the join. */
internal fun ringOffset(from: Int, to: Int, size: Int): Int {
    val forward = Math.floorMod(to - from, size)
    return if (forward > size / 2) forward - size else forward
}

internal fun commitTab(distance: Float, velocityDp: Float): Boolean =
    distance > .025f && (velocityDp > 780f || distance > .24f && velocityDp > -650f)

/** One per navigation path. A new drag can interrupt a cancelled gesture's spring back.
 * The system commits synchronously. Only explicit UI exits and drags settle to the end. */
@Stable internal class ReturnMotion(private val scope: CoroutineScope) {
    var fraction by mutableFloatStateOf(0f)
        private set
    var edge by mutableIntStateOf(1)
        private set
    var active by mutableStateOf(false)
        private set
    var finishing by mutableStateOf(false)
        private set
    private var settle: Job? = null

    fun drag(right: Boolean, value: Float) {
        if (finishing) return
        settle?.cancel()
        settle = null
        active = true
        edge = if (right) -1 else 1
        fraction = value.coerceIn(0f, 1f)
    }
    fun reset() {
        settle?.cancel()
        settle = null
        active = false
        finishing = false
        fraction = 0f
        edge = 1
    }
    fun cancel() {
        if (!active || finishing) return
        settle?.cancel()
        settle = scope.launch {
            animate(fraction, 0f, animationSpec = tween(175)) { value, _ -> fraction = value }
            active = false
            edge = 1
        }
    }
    fun complete(pop: () -> Unit) {
        if (finishing) return
        if (!active) edge = 1
        finishing = true
        active = true
        settle?.cancel()
        settle = scope.launch {
            val start = fraction
            val ms = if (start == 0f) 240 else ((1f-start)*200).toInt().coerceAtLeast(55)
            animate(start, 1f, animationSpec = tween(ms)) { value,_ -> fraction = value }
            pop()
            active = false
            finishing = false
            fraction = 0f
        }
    }
}
