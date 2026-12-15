package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.interests.*
import java.time.LocalDate

class InterestHistoryTest {
    private val today = LocalDate.of(2026, 12, 12)
    private fun entry(id: Int, topic: String, age: Long?) = Keepsake(
        "b:$id", Origin.BILI, topic, "https://example.invalid/item/$id", 1_797_000_000L,
        age?.let(today::minusDays),
    )

    @Test fun importTimeNeverInventsAnInterestOrAnAnniversary() {
        val old = entry(1, "摄影", null).copy(saved = today.minusYears(4))
        val unknown = entry(2, "手工", null)
        val cabinet = Cabinet(entries = listOf(old, unknown))
        val h = cabinet.history(today)
        assertEquals(listOf(old), h.memories)
        assertTrue(h.anniversary)
        assertEquals(1, h.missing)
        assertEquals("那年收藏", h.portraits.single().label)
        assertEquals(0, h.monthly.sum())
        assertEquals(listOf(unknown), Browse(year = 0).apply(cabinet.entries))
        assertEquals(listOf(old), Browse(year = 2022, theme = "摄影").apply(cabinet.entries))
        assertEquals(listOf(old), Browse(year = 2022, month = 12).apply(cabinet.entries))
        assertTrue(Browse(year = 2022, month = 11).apply(cabinet.entries).isEmpty())
        assertEquals(listOf(unknown), Browse(query = "手工").apply(cabinet.entries))
    }

    @Test fun regularAndReturningInterestsOutweighOneDayOfBulkImports() {
        val oneDay = (1..60).map { entry(it, "摄影", 2) }
        val regular = (1..4).map { entry(100+it, "钢琴", it * 365L) }
        val returning = listOf(980L, 18L, 8L, 1L).mapIndexed { n, age -> entry(200+n, "手工", age) }
        val cabinet = Cabinet(entries = oneDay + regular + returning)
        val stats = cabinet.history(today).portraits
        assertEquals("最近又在关注", stats.first().label)
        assertEquals("持续多年", stats.first { it.topic == "钢琴" }.label)
        assertEquals(1, stats.first { it.topic == "摄影" }.days)
        assertEquals(3, stats.first().recent)
        assertTrue(stats.first().confidence > stats.first { it.topic == "摄影" }.confidence)
        val limited = cabinet.report(Capture("来源一", 1, 1, 12, gap = "部分"))
        assertTrue(limited.history(today).portraits.first().confidence < stats.first().confidence)
        assertTrue(cabinet.copy(analyze = false).history(today).portraits.isEmpty())
        assertTrue(cabinet.copy(hidden = setOf("手工")).history(today).portraits.none { it.topic == "手工" })
    }

    @Test fun foldersAreUnionedAndRenamesRetainNotesButNotAcrossDifferentOwners() {
        val row = entry(1, "摄影", 300).copy(note = "校对", folders = setOf("甲"))
        val repeat = row.copy(folders = setOf("乙"), saved = today, note = "")
        val union = unify(listOf(row), listOf(repeat, repeat))
        assertEquals(0, union.added)
        assertEquals(2, union.merged)
        assertEquals(row.copy(folders = setOf("甲","乙")), union.entries.single())
        val edited = row.copy(localTitle = "远山")
        val refreshed = unify(listOf(edited),listOf(row.copy(title = "摄影新题"))).entries.single()
        assertEquals("远山", refreshed.displayTitle)
        assertTrue(refreshed.searchable.contains("摄影新题"))
        val github = row.copy(origin = Origin.GITHUB, remoteId = 42)
        val renamed = github.copy(key = "g:studio/lens", title = "studio/lens", note = "")
        val result = unify(listOf(github), listOf(renamed)).entries.single()
        assertEquals(renamed.key, result.key)
        assertEquals(row.note, result.note)
        val reused = unify(listOf(result), listOf(renamed.copy(remoteId = 77))).entries
        assertEquals("", reused.first { it.remoteId == 77L }.note)
        assertTrue(reused.single { it.remoteId == 42L }.unavailable)
        assertEquals(2, unify(listOf(row),listOf(renamed)).entries.size)
    }

    @Test fun eachConnectedUsernameOwnsItsSnapshot() {
        val a = Atlas().githubSpace("example-a")
        val written = a.change(a.active.copy(entries = listOf(entry(1, "摄影", 20))))
        val b = written.githubSpace("example-b")
        assertTrue(b.active.entries.isEmpty())
        assertEquals(written.active, b.githubSpace("EXAMPLE-A").active)
        assertFalse(validUser("example.invalid/foo"))
        assertFalse(validUser("a--x"))
        val prior = written.active.report(Capture("GitHub", 100, 2, 110))
        val failed = prior.report(Capture("GitHub", 200, 1, 100, gap = "请求中断"))
        assertTrue(failed.limited)
        assertEquals(100L, failed.imports.single().lastFull)
        assertEquals(prior.entries, failed.entries)
    }
}
