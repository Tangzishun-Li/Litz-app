package site.litzs.pulse

import org.junit.Assert.assertEquals
import org.junit.Test
import site.litzs.pulse.data.FloatingLyricsAxis
import site.litzs.pulse.data.floatingLyricsAlpha

class FloatingLyricsBoundsTest {
    @Test
    fun dragAndRestoreUseThePartOfTheScreenWhereTheWholeWindowFits() {
        val portrait = FloatingLyricsAxis(space = 1000, extent = 300, margin = 10)
        assertEquals(10, portrait.offset(0f))
        assertEquals(690, portrait.offset(1f))
        val origin = portrait.offset(.5f)
        assertEquals(350, origin)
        val saved = portrait.fraction(portrait.drag(origin, -170f), .5f)
        assertEquals(.25f, saved, 0f)
        assertEquals(180, portrait.offset(saved))
        assertEquals(460, FloatingLyricsAxis(2400, 600, 20).offset(saved))
    }

    @Test
    fun expandingToTwoRowsDuringADragClampsTheCurrentOffsetRatherThanResettingIt() {
        val oneRow = FloatingLyricsAxis(600, 40, 4)
        val twoRows = FloatingLyricsAxis(600, 72, 4)
        val moved = oneRow.drag(oneRow.offset(.5f), 83f)
        assertEquals(363, moved)
        assertEquals(moved, twoRows.drag(moved, 0f))
        assertEquals(524, twoRows.drag(oneRow.offset(1f), 0f))
        assertEquals(4, twoRows.drag(moved, -9000f))
        assertEquals(524, twoRows.drag(moved, 9000f))
    }

    @Test
    fun aScreenWithNoTravelKeepsThePreviousAnchorForLater() {
        val full = FloatingLyricsAxis(160, 180, 5)
        assertEquals(0, full.offset(.18f))
        assertEquals(.18f, full.fraction(0, .18f), 0f)
        val tiny = FloatingLyricsAxis(162, 160, 5)
        assertEquals(1, tiny.drag(0, 200f))
        assertEquals(.86f, tiny.fraction(1, .86f), 0f)
        val normal = FloatingLyricsAxis(300, 80, 10)
        assertEquals(110, normal.offset(Float.NaN))
        assertEquals(110, normal.drag(110, Float.NaN))
        assertEquals(0f, normal.fraction(-500, .4f), 0f)
        assertEquals(1f, normal.fraction(500, .4f), 0f)
    }

    @Test
    fun lockUsesTheSystemLimitWithoutMakingAnAlreadyFaintLineBrighter() {
        assertEquals(.9f, floatingLyricsAlpha(90, null), 0f)
        assertEquals(.8f, floatingLyricsAlpha(90, .8f), 0f)
        assertEquals(.56f, floatingLyricsAlpha(100, .56f), 0f)
        assertEquals(.45f, floatingLyricsAlpha(45, .8f), 0f)
        assertEquals(.35f, floatingLyricsAlpha(45, .35f), 0f)
        assertEquals(.8f, floatingLyricsAlpha(100, Float.NaN), 0f)
    }
}
