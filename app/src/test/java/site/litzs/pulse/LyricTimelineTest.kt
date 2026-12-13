package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class LyricTimelineTest {
    @Test
    fun orderedAndMerged() {
        val lines =
            LyricTimeline.parse(
                "[ar:Test]\n[01:08.37][00:02.1]<00:02.20>second\n[00:02.100]乙\n[00:02.100]乙\n[00:13]middle\n[offset:+100]"
            )
        assertEquals(listOf(2000, 12900, 68270), lines.map { it.at })
        assertEquals("second\n乙", lines.first().text)
        assertEquals(-1, LyricTimeline.index(lines, 1999))
        assertEquals(0, LyricTimeline.index(lines, 2000))
        assertEquals(1, LyricTimeline.index(lines, 15555))
        assertEquals(2, LyricTimeline.index(lines, 90000))
    }

    @Test
    fun plainAndInvalid() {
        val raw = "plain\n[ar:plain]\n[00:60.50]bad\n[999999:00]bad"
        assertTrue(LyricTimeline.parse(raw).isEmpty())
        assertEquals(-1, LyricTimeline.index(emptyList(), 0))
        assertEquals(200, LyricTimeline.parse("[offset:-200]\n[00:00]A").first().at)
    }
}
