package site.litzs.pulse.ui

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.interests.Cabinet
import site.litzs.pulse.interests.Edition
import site.litzs.pulse.interests.Keepsake
import site.litzs.pulse.interests.Origin
import site.litzs.pulse.interests.homeRepository

class HomeSelectionTest {
    @Test fun eachPlatformGetsATurnBeforeARepeat() {
        fun entry(kind: HomeUpdateKind, date: Long) = HomeUpdate(kind, "$date", "sample", date, null, null,
            HomeUpdateTarget.Article("selected", date, "entry-$date"))
        val rows = listOf(
            entry(HomeUpdateKind.Radar, 180),
            entry(HomeUpdateKind.Digest, 130),
            entry(HomeUpdateKind.Bilibili, 120),
            entry(HomeUpdateKind.Bilibili, 118),
            entry(HomeUpdateKind.Bilibili, 100),
            entry(HomeUpdateKind.YouTube, 90),
            entry(HomeUpdateKind.YouTube, 65),
            entry(HomeUpdateKind.Repository, 30),
        )
        assertEquals(listOf(120L, 90L, 30L, 118L, 65L, 100L), followOrder(rows).map { it.published })
        assertTrue(followOrder(rows.take(2)).isEmpty())
    }

    @Test fun releasesMustMatchSpaceAndCurrentTrackingStateEvenWhenKeysAreShared() {
        val item = Keepsake("g:sample/demo", Origin.GITHUB, "sample/demo", "https://github.com/sample/demo",
            0, tracking = true, edition = Edition("v2", "", null))
        val cabinet = Cabinet(github = "sample", entries = listOf(item))
        val exact = HomeUpdateTarget.Repository("sample", item.key, "v2")
        assertEquals(item, cabinet.homeRepository(exact))
        assertNull(cabinet.homeRepository(exact.copy(space = "")))
        assertNull(cabinet.homeRepository(exact.copy(tag = "v3")))
        assertNull(cabinet.copy(entries = listOf(item, item)).homeRepository(exact))
        for (changed in listOf(item.copy(tracking = false), item.copy(unavailable = true),
            item.copy(origin = Origin.BILI), item.copy(edition = null))) {
            assertNull(cabinet.copy(entries = listOf(changed)).homeRepository(exact))
        }
    }
}
