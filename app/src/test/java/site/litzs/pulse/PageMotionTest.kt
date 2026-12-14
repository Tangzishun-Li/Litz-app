package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ui.*

class PageMotionTest {
    @Test fun backRevealsTheDestinationAndMovesAwayFromEitherEdge() {
        val rest = returnFrame(0f,1,false)
        assertEquals(0f,rest.x,0f)
        assertEquals(0f,rest.y,0f)
        assertEquals(1f,rest.scale,0f)
        val frames = (0..100).map { returnFrame(it/100f,1,false) }
        assertTrue(frames.zipWithNext().all { (a,b) -> b.x >= a.x && b.y >= a.y && b.scale <= a.scale })
        assertTrue(frames[50].x > .34f && frames[50].scale in 0.84f..0.94f && frames[50].y > .03f)
        assertTrue(frames.last().x > 1f)
        for (i in listOf(1,25,50,75,100)) {
            val mirror = returnFrame(i/100f,-1,false)
            assertEquals(-frames[i].x,mirror.x,.0001f)
            assertEquals(frames[i].y,mirror.y,.0001f)
        }
        val revealed = returnFrame(1f,1,true)
        assertEquals(0f,revealed.x,0f)
        assertEquals(1f,revealed.scale,.0001f)
        assertEquals(1f,revealed.opacity,.0001f)
    }

    @Test fun tabSwipeAndCancelAlwaysReturnToAnUnscaledPage() {
        for (sign in listOf(1,-1)) {
            for (f in listOf(0f,.18f,.42f,.95f,1f)) {
                val a=slideFrame(f,sign,false)
                val b=slideFrame(f,sign,true)
                assertEquals(sign.toFloat(),a.x-b.x,.0001f)
                assertTrue(a.scale in .95f..1f && b.opacity in .80f..1f)
            }
            val landed = slideFrame(1f,sign,true)
            val cancelled = slideFrame(0f,sign,false)
            for (frame in listOf(landed,cancelled)) {
                assertEquals(1f,frame.scale,0f)
                assertEquals(0f,frame.corners,0f)
                assertEquals(0f,frame.shadow,0f)
            }
        }
    }
}
