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
        assertEquals(1, h.years.getValue(2022).last())
        assertEquals(setOf(2022), h.years.keys)
        val other = old.copy(key = "b:3", saved = today.minusYears(3))
        val both = cabinet.copy(entries = cabinet.entries + other).history(today)
        assertEquals(listOf(2023, 2022), both.years.keys.toList())
        assertEquals(listOf(1, 1), both.years.values.map { it.sum() })
        assertEquals(2, both.memories.size)
        assertEquals(listOf(unknown), Browse(year = 0).apply(cabinet.entries))
        assertEquals(listOf(old), Browse(year = 2022, theme = "摄影").apply(cabinet.entries))
        assertEquals(listOf(old), Browse(year = 2022, month = 12).apply(cabinet.entries))
        assertTrue(Browse(year = 2022, month = 11).apply(cabinet.entries).isEmpty())
        assertEquals(listOf(unknown), Browse(query = "手工").apply(cabinet.entries))
    }

    @Test fun regularAndReturningInterestsOutweighOneDayOfBulkImports() {
        val oneDay = (1..60).map { entry(it, "摄影", 2) }
        val regular = (1..4).map { entry(100+it, "钢琴", it * 365L) } + entry(105, "钢琴", 240)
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
        assertTrue(limited.history(today).portraits.none { it.label == "最近又在关注" })
        assertTrue(cabinet.copy(analyze = false).history(today).portraits.isEmpty())
        assertTrue(stats.any { it.topic == "手作" })
        assertTrue(cabinet.copy(hidden = setOf("手作")).history(today).portraits.none { it.topic == "手作" })
    }

    @Test fun yearsOfPastCollectingStayInspectableWithoutOutrankingThisMonthsNewInterest() {
        val archive = (1..24).map { i ->
            entry(i, "摄影", null).copy(saved = today.minusYears(4).withMonth(1).plusMonths(i - 1L))
        }
        val current = listOf(2L, 6L, 18L).mapIndexed { i, age -> entry(100 + i, "设计", age) }
        val cabinet = Cabinet(entries = archive + current)
        val history = cabinet.history(today)
        val recent = history.portraits.first()
        val past = history.portraits.last()
        assertEquals("近期升温", recent.label)
        assertEquals("设计", recent.topic)
        assertEquals("往年常收", past.label)
        assertEquals("摄影", past.topic)
        assertEquals(0, past.lastYear)
        assertEquals(24, past.items.size)
        assertEquals(2, past.years)
        assertTrue(recent.score > past.score)
        assertEquals(12, history.years.getValue(2022).sum())
        assertEquals(12, history.years.getValue(2023).sum())
        val again = listOf(1L, 5L, 16L).mapIndexed { i, age -> entry(200 + i, "摄影", age) }
        val revived = cabinet.copy(entries = cabinet.entries + again).history(today).portraits.first()
        assertEquals("最近又在关注", revived.label)
        assertEquals("摄影", revived.topic)
        assertEquals(27, revived.items.size)
        assertEquals(3, revived.recent)
        val boundary = Cabinet(entries = listOf(365L, 730L, 1095L).mapIndexed { n, d ->
            entry(300 + n, "钢琴", d)
        })
        assertEquals("往年常收", boundary.history(today).portraits.single().label)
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
        val archive = reused.map { if (it.remoteId == 77L) it.copy(note = "不同的作品") else it }
        val back = unify(archive, listOf(renamed)).entries
        assertEquals(2, back.size)
        assertEquals(row.note, back.single { it.remoteId == 42L }.note)
        assertEquals("不同的作品", back.single { it.remoteId == 77L }.note)
        assertTrue(back.single { it.remoteId == 77L }.unavailable)
        assertEquals(42L, EntryIndex(back).find(renamed)?.remoteId)
        assertNull(EntryIndex(back).find(renamed.copy(remoteId = 90)))
    }

    @Test fun videoAliasesCombineOriginalNotesDatesAndTitlesWhenAnExportLinksThem() {
        val bv = checkNotNull(ShareLinks.fromVideo("BV0000000001", 1))
            .copy(title = "钢琴", note = "课堂", folders = setOf("练习"))
        val av = checkNotNull(ShareLinks.fromVideo("av42", 2)).copy(note = "即兴", saved = today)
        val export = bv.copy(remoteId = 42, saved = today.minusYears(3), note = "", folders = setOf("音乐"))
        val saved = unify(listOf(bv, av), listOf(export, av.copy(note = ""))).entries.single()
        assertEquals(bv.key, saved.key)
        assertEquals("钢琴", saved.title)
        assertEquals(today.minusYears(3), saved.saved)
        assertEquals(setOf("课堂", "即兴"), saved.note.lines().toSet())
        assertEquals(setOf("练习", "音乐"), saved.folders)
        assertEquals(saved, unify(listOf(saved), listOf(export)).entries.single())
    }

    @Test fun neutralShareLabelsAndSubstringsAreNotEvidence() {
        assertEquals("待归类", ShareLinks.parse("https://www.xiaohongshu.com/explore/demo", 1)?.theme)
        assertEquals("游戏", entry(1, "Minecraft", 1).theme)
        assertEquals("待归类", entry(2, "NASA", 1).theme)
        assertEquals("自托管", entry(3, "NAS 入门", 1).theme)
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
