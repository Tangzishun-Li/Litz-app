package site.litzs.pulse.data

import kotlin.math.roundToInt

/** One axis of the usable area. The saved fraction refers to the available travel, not the display. */
internal class FloatingLyricsAxis(space: Int, extent: Int, margin: Int) {
    private val free = (space - extent).coerceAtLeast(0)
    private val near = margin.coerceIn(0, free / 2)
    private val far = free - near

    fun offset(fraction: Float): Int = near + ((far - near) * normalized(fraction)).roundToInt()

    fun drag(origin: Int, delta: Float): Int {
        val distance = if (delta.isFinite()) delta else 0f
        return (origin + distance).coerceIn(near.toFloat(), far.toFloat()).roundToInt()
    }

    fun fraction(offset: Int, previous: Float): Float =
        if (far == near) normalized(previous)
        else (offset.coerceIn(near, far) - near).toFloat() / (far - near)

    private fun normalized(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else .5f
}

/** A single non-touchable overlay must also satisfy the system's obscuring-opacity limit. */
internal fun floatingLyricsAlpha(opacity: Int, touchLimit: Float?): Float {
    val selected = opacity.coerceIn(45, 100) / 100f
    if (touchLimit == null) return selected
    return selected.coerceAtMost(if (touchLimit in 0f..1f) touchLimit else .8f)
}
