package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ops.*
import site.litzs.pulse.widget.*

class WidgetDataCardsTest {
    @Test
    fun sizingRejectsInvalidSizesCapsVariantsAndKeepsPixelBudgetBounded() {
        assertNull(WidgetSizing.normalize(Float.NaN, 80f))
        assertNull(WidgetSizing.normalize(120f, Float.POSITIVE_INFINITY))
        assertNull(WidgetSizing.normalize(0f, 80f))
        assertNull(WidgetSizing.normalize(120f, -1f))
        assertEquals(WidgetVariant(920f, 730f), WidgetSizing.normalize(5000f, 5000f))

        val fallback = WidgetSizing.fallback(0, 0, 0, 0)
        assertEquals(listOf(WidgetVariant(285f, 136f)), fallback)
        val landscape = WidgetSizing.fallback(120, 72, 250, 110)
        assertEquals(listOf(WidgetVariant(250f, 72f), WidgetVariant(120f, 110f)), landscape)

        val raw = listOf(
            WidgetVariant(Float.NaN, 100f),
            WidgetVariant(140f, 70f), WidgetVariant(140f, 70f),
            WidgetVariant(180f, 90f), WidgetVariant(250f, 110f),
            WidgetVariant(320f, 140f), WidgetVariant(360f, 160f),
        )
        val variants = WidgetSizing.variants(raw, landscape)
        assertEquals(4, variants.size)
        assertEquals(WidgetVariant(140f, 70f), variants.first())
        assertEquals(2, WidgetSizing.variants(emptyList(), landscape, 6).size)
        assertEquals(
            listOf(WidgetVariant(120f, 72f), WidgetVariant(120f, 110f)),
            WidgetSizing.fallback(120, 72, 120, 110),
        )

        val area = 1080L * 2400L
        for (count in 1..4) {
            val budget = WidgetSizing.pixels(1080, 2400, count)
            assertTrue(budget > 0)
            assertTrue(budget.toLong() * count <= area)
            assertTrue(budget <= 2_000_000)
        }
        assertEquals(WidgetSizing.pixels(1080, 2400, 2), WidgetSizing.pixels(1080, 2400, 2))
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(1f) - 1f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(1.3f) - 1.3f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(1.7f) - 1.7f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(4f) - 2f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(Float.NaN) - 1f) < 0.0001f)
    }

    @Test
    fun refreshFeedbackSeparatesPendingFailureOldValueAndSuccess() {
        val now = 10_000L
        assertEquals(RefreshPhase.MISSING, WidgetRefresh.classify(now, 0L).phase)
        assertEquals(RefreshPhase.IDLE, WidgetRefresh.classify(now, now - 60L, staleAfter = 3600L).phase)
        val stale = WidgetRefresh.classify(now, now - 4000L, staleAfter = 3600L)
        assertEquals(RefreshPhase.STALE, stale.phase)
        assertTrue(stale.visible)
        assertEquals("待更新", stale.short)

        val failed = WidgetRefresh.classify(now, now - 60L, failed = true)
        assertEquals(RefreshPhase.FAILED, failed.phase)
        assertEquals("上次记录", failed.label)

        val pending = WidgetRefresh.classify(now, now - 60L, pendingAt = now - 5L)
        assertEquals(RefreshPhase.REFRESHING, pending.phase)
        assertEquals("更新中", pending.short)
        assertEquals(RefreshPhase.FAILED, WidgetRefresh.classify(now, now - 60L, pendingAt = now - 21L).phase)
        assertEquals(
            RefreshPhase.REFRESHING,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 100L, pendingSeconds = 120L,
            ).phase,
        )

        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(now, now, pendingAt = now - 5L, doneAt = now - 2L, doneOk = true).phase,
        )
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L, doneOk = false).phase,
        )
        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(now, now - 60L, pendingAt = now - 5L, changeAt = 4L, changeNow = 5L).phase,
        )
        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(
                now, now - 5L, pendingAt = now - 5L, dataCanComplete = true,
            ).phase,
        )
    }

    @Test
    fun eightDataCardsUseFontAndSizeBreakpointsWithoutMixingZeroWithUnavailable() {
        assertEquals("—", WidgetCards.countText(false, 0))
        assertEquals("0", WidgetCards.countText(true, 0))
        assertEquals("3", WidgetCards.countText(true, 3))

        val faces = Face.entries
        val counts = listOf(0, 1, 3, 4, 5, 6)
        for (face in faces) {
            for (count in counts) {
                val cells = WidgetCards.deviceCells(count, 350f, 150f, face, 1.3f)
                assertTrue(cells in 1..4)
            }
        }
        assertTrue(
            WidgetCards.deviceCells(4, 350f, 150f, Face.ORBIT, 1.3f) >=
                WidgetCards.deviceCells(4, 350f, 150f, Face.ORBIT, 1.7f),
        )

        assertEquals(1, WidgetCards.quotaColumns(1, 160f, 120f, 1f))
        assertTrue(WidgetCards.quotaColumns(4, 170f, 300f, 1f) >= 2)
        assertTrue(WidgetCards.quotaSingleDetails(140f, 1f))
        assertFalse(WidgetCards.quotaSingleDetails(140f, 1.3f))
        assertTrue(WidgetCards.quotaCompact(60f, 80f, 1f))
        assertTrue(WidgetCards.quotaCompact(70f, 80f, 1.3f))

        assertEquals(0, WidgetCards.trafficOthers(180f, 120f, 1f))
        assertTrue(WidgetCards.trafficOthers(320f, 220f, 1f) > 0)
        assertEquals(0, WidgetCards.trafficOthers(320f, 220f, 1.3f))
        assertTrue(
            WidgetCards.trafficGroupMaxRows(240f, 29f, 1.3f) <=
                WidgetCards.trafficGroupMaxRows(240f, 29f, 1f),
        )
        assertEquals(1, WidgetCards.trafficGroupColumns(300f, 3, 2, 120f, 1.3f))

        assertTrue(WidgetCards.shelfRssDetail(320f, 220f, 1f))
        assertFalse(WidgetCards.shelfRssDetail(320f, 220f, 1.3f))
        assertTrue(WidgetCards.ownedCompact(176f, 88f, 1f))
        assertTrue(WidgetCards.ownedCompact(300f, 140f, 1.3f))
        assertFalse(WidgetCards.ownedCompact(300f, 140f, 1f))

        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(140f, 70f, 1f))
        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(Float.NaN, 70f, 1f))
        assertEquals(OPS_WIDGET_STANDARD, opsWidgetLayoutKind(180f, 90f, 1f))
        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(180f, 90f, 1.7f))
        assertEquals(OPS_WIDGET_LARGE, opsWidgetLayoutKind(320f, 140f, 1f))
    }
}
