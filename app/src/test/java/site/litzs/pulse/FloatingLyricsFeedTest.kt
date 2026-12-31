package site.litzs.pulse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import site.litzs.pulse.data.FloatingLine
import site.litzs.pulse.data.FloatingTrackLyrics
import site.litzs.pulse.data.LyricLine
import site.litzs.pulse.data.LyricTimeline
import site.litzs.pulse.data.WordsPage
import site.litzs.pulse.data.WordsVersion

class FloatingLyricsFeedTest {
    private fun version(label: String, raw: String) = WordsVersion(label, raw, LyricTimeline.parse(raw))

    @Test fun offsetSeekAndTimedGapsUseTheSameClockAsThePlayer() {
        val version = version("本机", "[1000,700]甲\n[2500,400]乙")
        val timed = requireNotNull(FloatingTrackLyrics.select(WordsPage(listOf(version)), 0, -1))
        assertNull(timed.at(999, true))
        assertEquals(FloatingLine("甲"), timed.at(1000, true))
        assertNull(timed.at(1700, true))
        assertEquals(FloatingLine("乙"), timed.at(2500, true))
        assertNull(timed.at(2900, true))
        assertEquals(FloatingLine("甲"), timed.at(1699, true))
        assertEquals(FloatingLine("乙"), timed.withOffset(300).at(2200, true))
        assertNull(timed.withOffset(-300).at(2799, true))
        assertEquals(FloatingLine("乙"), timed.withOffset(-300).at(2800, true))
        assertNull(timed.at(Long.MAX_VALUE, false))
    }

    @Test fun nextWakeUsesTheEarlierBoundaryAndNeverLoopsOnAnEnd() {
        val lines = listOf(
            LyricLine(100, "甲", end = 220),
            LyricLine(350, "乙", end = 610),
            LyricLine(510, "丙", end = 700),
        )
        val page = WordsPage(listOf(WordsVersion("内嵌", "", lines)))
        val timed = requireNotNull(FloatingTrackLyrics.select(page, 0, -1))
        assertEquals(400L, timed.withOffset(-300).nextDelayMs(0))
        assertEquals(120L, timed.withOffset(100).nextDelayMs(0))
        assertEquals(1L, timed.nextDelayMs(219))
        assertEquals(130L, timed.nextDelayMs(220))
        assertEquals(160L, timed.nextDelayMs(350))
        assertEquals(190L, timed.nextDelayMs(510))
        assertNull(timed.nextDelayMs(700))
        assertNull(timed.nextDelayMs(Long.MAX_VALUE))
    }

    @Test fun sameTimestampRowsDoNotDuplicateOrLeakIntoThePrimaryText() {
        val original = version("原词", "[00:01]甲\n[00:01]A\n[00:01]a")
        val page = WordsPage(listOf(original, version("译词", "[00:01]B")))
        fun line(sub: Int, show: Boolean = true) =
            FloatingTrackLyrics.select(page, 0, sub)?.at(1000, show)
        assertEquals(FloatingLine("甲"), line(-1, false))
        assertEquals(FloatingLine("甲", "A"), line(-1))
        assertEquals(FloatingLine("甲", "A"), line(-2))
        assertEquals(FloatingLine("甲", "a"), line(-3))
        assertEquals(FloatingLine("甲"), line(-4))
        assertEquals(FloatingLine("甲", "B"), line(1))
        assertEquals(FloatingLine("B"), FloatingTrackLyrics.select(page, 1, -1)?.at(1000, true))
    }

    @Test fun autoTranslationOnlyPairsTheMatchingTimeAndKeepsExplicitBreaks() {
        val original = WordsVersion("内嵌", "", listOf(
            LyricLine(1000, "甲\n乙", phonetic = "a"),
            LyricLine(2000, "丙", phonetic = "b"),
            LyricLine(3000, "丁", translation = "  丁 "),
        ))
        val page = WordsPage(listOf(original, version("译词 2", "[00:01.10]A")))
        val timed = requireNotNull(FloatingTrackLyrics.select(page, 0, -1))
        assertEquals(FloatingLine("甲\n乙", "A"), timed.at(1000, true))
        assertEquals(FloatingLine("丙", "b"), timed.at(2000, true))
        assertEquals(FloatingLine("丁"), timed.at(3000, true))
    }

    @Test fun disabledStaleAndUntimedContentStayHidden() {
        val page = WordsPage(listOf(
            WordsVersion("本机", "", listOf(LyricLine(0, "甲"), LyricLine(1200, "  ", translation = "A"))),
            version("无时间", "乙"),
        ))
        assertNull(FloatingTrackLyrics.select(page.copy(instrumental = true), 0, -1))
        assertNull(FloatingTrackLyrics.select(page, 1, -1))
        assertNull(FloatingTrackLyrics.select(WordsPage(), 0, -1))
        var valid = true
        val timed = requireNotNull(FloatingTrackLyrics.select(page, 0, -1) { valid })
        assertNull(timed.at(1200, true))
        assertEquals(FloatingLine("甲"), timed.at(100, true))
        valid = false
        assertNull(timed.at(100, true))
        assertNull(timed.withOffset(10).at(100, false))
        assertNull(timed.nextDelayMs(100))
    }
}
