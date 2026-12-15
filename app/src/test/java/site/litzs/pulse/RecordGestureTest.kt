package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ui.RecordGesture
import site.litzs.pulse.ui.recordGesture

class RecordGestureTest {
    @Test fun gesturesIgnoreShortAndDiagonalTravelAndRespectDirection() {
        fun gesture(x: Int, y: Int) = recordGesture(x.toFloat(), y.toFloat(), 88f)
        assertEquals(RecordGesture.NONE, gesture(33, 22))
        assertEquals(RecordGesture.NONE, gesture(-100, 102))
        assertEquals(RecordGesture.PREVIOUS, gesture(144, 25))
        assertEquals(RecordGesture.NEXT, gesture(-170, -8))
        assertEquals(RecordGesture.WORDS, gesture(30, -120))
        assertEquals(RecordGesture.COLLAPSE, gesture(-16, 190))
    }
}
