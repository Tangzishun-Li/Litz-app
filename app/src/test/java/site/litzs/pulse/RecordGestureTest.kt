package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ui.RecordGesture
import site.litzs.pulse.ui.recordGesture
import site.litzs.pulse.ui.seekMillis
import site.litzs.pulse.ui.parseSeekTime

class RecordGestureTest {
    @Test fun startSnapIsBoundedByBothDistanceAndTime() {
        assertEquals(0L, seekMillis(2f, 300f, 10f, 12000))
        assertEquals(5000L, seekMillis(5f, 300f, 10f, 300000))
        assertEquals(18000L, seekMillis(1f, 300f, 10f, 5400000))
        assertEquals(12000L, seekMillis(320f, 300f, 10f, 12000))
        assertEquals(0L, seekMillis(-1f, 300f, 10f, 12000))
    }

    @Test fun exactInputUnderstandsSecondsMinutesAndHoursWithoutWrapping() {
        assertEquals(83000L, parseSeekTime("83", 83000))
        assertEquals(83000L, parseSeekTime("1：23", 83000))
        assertEquals(5403000L, parseSeekTime("1:30:03", 6000000))
        for (bad in listOf("", "-1", "1:60", "1:02:60", "0:01:", "84", "9999999999999999999")) {
            assertNull(bad, parseSeekTime(bad, 83000))
        }
    }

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
