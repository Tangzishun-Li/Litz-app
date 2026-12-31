package site.litzs.pulse.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import site.litzs.pulse.data.LyricCue

/** One timed cue can wrap across several rows. Spend its duration on the measured advances
 * in logical reading order, never on the empty tail of a wrapped row or on the translation. */
internal class LyricSweep(text: TextLayoutResult, cue: LyricCue) {
    val whole = text.getPathForRange(cue.from, cue.until)
    private class Run(val box: Rect, val rtl: Boolean)
    private val runs = ArrayList<Run>()
    private var advance = 0f
    private val mask = Path()

    init {
        val first = text.getLineForOffset(cue.from)
        val last = text.getLineForOffset(cue.until - 1)
        for (row in first..last) {
            var pos = maxOf(cue.from, text.getLineStart(row))
            val stop = minOf(cue.until, text.getLineEnd(row, visibleEnd = true))
            while (pos < stop) {
                val direction = text.getBidiRunDirection(pos)
                var left = Float.POSITIVE_INFINITY
                var right = Float.NEGATIVE_INFINITY
                do {
                    val glyph = text.getBoundingBox(pos)
                    if (glyph.left != glyph.right) {
                        left = minOf(left, glyph.left, glyph.right)
                        right = maxOf(right, glyph.left, glyph.right)
                    }
                    pos++
                } while (pos < stop && text.getBidiRunDirection(pos) == direction)
                if (right > left) {
                    val bounds = Rect(left, text.getLineTop(row), right, text.getLineBottom(row))
                    runs += Run(bounds, direction == ResolvedTextDirection.Rtl)
                    advance += bounds.width
                }
            }
        }
    }

    /** Reuse the mask on each frame. A backward seek must also clear previously filled rows. */
    fun revealed(fraction: Float): Path {
        mask.reset()
        var remaining = advance * fraction.coerceIn(0f, 1f)
        for (run in runs) {
            if (remaining <= 0f) break
            val box = run.box
            if (remaining >= box.width) mask.addRect(box)
            else if (run.rtl) mask.addRect(box.copy(left = box.right - remaining))
            else mask.addRect(box.copy(right = box.left + remaining))
            remaining -= box.width
        }
        return mask
    }
}
