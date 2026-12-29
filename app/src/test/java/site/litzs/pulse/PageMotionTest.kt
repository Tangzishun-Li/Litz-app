package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ui.*

class PageMotionTest {
    @Test fun ringWrapsWithoutLosingDirectionOrSkippingAnEntry() {
        for (size in 2..16) {
            for (i in 0 until size) for (side in listOf(-1, 1)) {
                val next = ringStep(i, side, false, size)
                assertTrue(next in 0 until size)
                assertEquals(i, ringStep(next, side, true, size))
                assertEquals(next, ringStep(i, -side, true, size))
                if (size > 2) assertEquals(-side, ringOffset(i, next, size))
            }
            assertEquals(size - 1, ringStep(0, 1, false, size))
            assertEquals(0, ringStep(size - 1, -1, false, size))
            for (i in 0 until size) for (j in 0 until size) {
                val distance = ringOffset(i, j, size)
                assertTrue(kotlin.math.abs(distance) <= size / 2)
                assertEquals(j, Math.floorMod(i + distance, size))
            }
        }
    }

    @Test fun dockLensLeadsThenSettlesAtTheCentreOnCommitOrCancel() {
        for (step in listOf(1, 2, 7)) {
            val reach = dockFrame(step, .25f)
            assertTrue(reach.lensShift > .1f && reach.stretch > .15f)
            assertTrue(dockFrame(step, .9f).stretch < 0f)
            for (i in 0..100) {
                val f = i / 100f
                val right = dockFrame(step, f)
                val left = dockFrame(-step, f)
                assertEquals(step * f, right.travel, .0001f)
                assertEquals(-right.travel, left.travel, .0001f)
                assertEquals(-right.lensShift, left.lensShift, .0001f)
                assertEquals(right.stretch, left.stretch, .0001f)
                assertTrue(right.lensShift in -0.25f..0.25f)
                assertTrue(right.stretch in -0.1f..0.4f)
            }
            for (f in listOf(-.1f, 0f, 1f, 1.1f)) {
                val settled = dockFrame(step, f)
                assertEquals(0f, settled.lensShift, 0f)
                assertEquals(0f, settled.stretch, 0f)
                assertEquals(1f, settled.focus(if (f <= 0f) 0 else step), 0f)
            }
        }
        assertEquals(dockFrame(0, 0f), dockFrame(0, .5f))
    }

    @Test fun dockTransfersFocusOnlyBetweenTheTwoChosenTabs() {
        for (step in listOf(-2, 2)) {
            val frames = (0..100).map { dockFrame(step, it / 100f) }
            assertTrue(frames.zipWithNext().all { (a, b) -> a.focus(step) <= b.focus(step) })
            assertEquals(.5f, frames[50].focus(step), .0001f)
            for (frame in frames) {
                assertEquals(1f, frame.focus(0) + frame.focus(step), .0001f)
                assertEquals(0f, frame.focus(step / 2), 0f)
                assertEquals(0f, frame.focus(-step), 0f)
            }
        }
    }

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
                for (page in listOf(a,b)) {
                    assertEquals(1f, page.scale, 0f)
                    assertEquals(1f, page.opacity, 0f)
                    assertEquals(0f, page.y, 0f)
                    assertEquals(0f, page.shadow, 0f)
                }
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

    @Test fun dragDirectionTracksThePhysicalEdgeAndAReversalCancels() {
        assertEquals(2, adjacentTab(1, -1, rtl = false))
        assertEquals(0, adjacentTab(1, -1, rtl = true))
        assertEquals(-1, adjacentTab(0, 1, rtl = false))
        assertEquals(5, adjacentTab(4, 1, rtl = true))
        assertTrue(commitTab(.52f, 0f))
        assertTrue(commitTab(.12f, 950f))
        assertFalse(commitTab(.08f, 30f))
        assertFalse(commitTab(.52f, -950f))
        assertFalse(commitTab(.0f, 1000f))
    }
}
