package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.LyricTimeline

class WordLyricsTest {
    @Test fun sameTimeCompanionsNeverExtendTheTimedMainRow() {
        val main = LyricTimeline.parse("[00:01]<00:01>甲乙<00:03>\n[00:01]AB\n[00:01]ab")
        val row = main.single()
        assertEquals("甲乙\nAB\nab", row.text)
        assertEquals("甲乙", row.mainText)
        assertEquals("AB", row.translation)
        assertEquals("ab", row.phonetic)
        assertEquals(row.mainText.length, row.cues.single().until)
        assertEquals(mapOf(1000 to "AB"), LyricTimeline.pair(main, main))
        val alternate = LyricTimeline.parse("[00:01.1]甲乙\n[00:01.1]AB")
        assertEquals(mapOf(1000 to "AB"), LyricTimeline.pair(main, alternate))
        assertTrue(LyricTimeline.pair(main, LyricTimeline.parse("[00:01]甲乙")).isEmpty())
    }

    @Test fun explicitLineBreaksStayInsideTheCueWhenTranslationIsPresent() {
        val row = LyricTimeline.parse(
            """<tt><body><p begin="1s" end="5s"><span begin="1s" end="4s">甲<br/>乙</span><span begin="4s" end="5s">丙</span><span role="translation">ABC</span></p></body></tt>"""
        ).single()
        assertEquals("甲\n乙丙", row.mainText)
        assertEquals("ABC", row.translation)
        assertEquals(listOf("甲\n乙", "丙"), row.cues.map { row.mainText.substring(it.from, it.until) })
        assertEquals(0, row.wordAt(3999))
        assertEquals(1, row.wordAt(4000))
    }

    @Test fun embeddedId3SkipsTheDescriptorAndHonorsEncoding() {
        val raw=byteArrayOf(3)+"engalt".toByteArray()+byteArrayOf(0)+"甲乙".toByteArray()
        assertEquals("甲乙",site.litzs.pulse.data.MusicProbe.unsynced(raw))
        assertNull(site.litzs.pulse.data.MusicProbe.unsynced(byteArrayOf(1,2,3)))
        assertEquals("Opus",site.litzs.pulse.data.MusicProbe.encoding("audio/opus"))
    }

    @Test fun enhancedRepeatsKeepRealWordTimesAndOffsets() {
        val lines = LyricTimeline.parse("[offset:+100]\n[00:03][00:11]<00:03>甲<00:03.25>乙<00:04>")
        assertEquals(listOf(2900,10900),lines.map { it.at })
        assertEquals("甲乙",lines.last().text)
        assertEquals(-1,lines.first().wordAt(2899))
        assertEquals(0,lines.last().wordAt(11149))
        assertEquals(1,lines.last().wordAt(11150))
        assertEquals(-1,lines.last().wordAt(11900))
        assertTrue(LyricTimeline.parse("[00:01]hello").single().cues.isEmpty())
        assertEquals(2,LyricTimeline.parse("[00:01]One [00:02]two[00:03]").single().cues.size)
    }
    @Test fun yrcAbsoluteAndRelativeTimings() {
        val row = LyricTimeline.parse("[1200,900](0,200,0)one(450,400,0)two").single()
        assertEquals("one two",row.text)
        assertEquals(1,row.wordAt(1650))
        assertEquals(-1,row.wordAt(1420))
        assertEquals(4,row.cues.last().from)
        val absolute=LyricTimeline.parse("[1200,900](1200,200,0)天(1450,400,0)光").single()
        assertEquals("天光",absolute.text)
        assertEquals(1450,absolute.cues.last().start)
    }
    @Test fun ttmlPreservesTranslationAndGaps() {
        val raw="""<tt><body><div><p begin="00:01.20" end="2.6s"><span begin="1200ms" end="1.50s">日</span><span begin="00:00:01.8" dur="0.5s">光</span><span ttm:role="x-translation">光线</span><span ttm:role="x-roman">ri guang</span></p><p begin="3s">下一行</p></div></body></tt>"""
        val rows=LyricTimeline.parse(raw)
        assertEquals(2,rows.size)
        assertEquals("日光",rows.first().text)
        assertEquals("光线",rows.first().translation)
        assertEquals("ri guang",rows.first().phonetic)
        assertEquals(-1,rows.first().wordAt(1670))
        assertEquals(1,rows.first().wordAt(1830))
        assertTrue(rows.last().cues.isEmpty())
    }
    @Test fun missingTranslationCannotShiftTheRest() {
        val original=LyricTimeline.parse("[00:01]a\n[00:02]b\n[00:03]c")
        val other=LyricTimeline.parse("[00:01.1]甲\n[00:03]丙")
        assertEquals(mapOf(1000 to "甲",3000 to "丙"),LyricTimeline.pair(original,other))
        assertTrue(LyricTimeline.parse("<!DOCTYPE tt><tt><body><p begin='1s'>x</p></body></tt>").isEmpty())
        assertTrue(LyricTimeline.parse("[00:01]"+"x".repeat(780000)).isEmpty())
    }
}
