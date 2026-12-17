package site.litzs.pulse.beecount

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class BeeDomainTest {
    private val ledger = Ledger("book-1", "合成账本", "CNY", 10, false, "owner-a")
    private val category = Category("c1", "日常", "expense", "生活")
    private val account = Account("a1", "合成账户", "CNY")
    private val books = Books(listOf(ledger), ledger.id, "owner", setOf("mcp:read", "mcp:write"),
        ZoneId.of("Asia/Shanghai"), listOf(category), listOf(account), emptyList(), ledger.ownerId)
    private val draft = Draft(EntryType.EXPENSE, "20.10", category.id, account.id,
        LocalDateTime.parse("2026-09-01T00:01:31"), "  合成备注  ")

    @Test fun periodStartsOnLedgerDayEvenAcrossYears() {
        assertEquals(YearMonth.of(2025, 12), MonthWindow.current(LocalDate.of(2026, 1, 9), 10))
        assertEquals(YearMonth.of(2026, 1), MonthWindow.current(LocalDate.of(2026, 1, 10), 10))
        val window = MonthWindow.of(YearMonth.of(2024, 2), 28, books.zone)
        assertEquals(LocalDate.of(2024, 3, 27), window.end)
        assertEquals(ZoneOffset.ofHours(8), window.report.start.offset)
        assertEquals("2024-02-28T00:00+08:00", window.flows.from)
        assertEquals("2024-03-28T00:00+08:00", window.flows.until)
    }

    @Test fun rejectAmbiguousOrSkippedLocalTimeAndMatchCloudFixedOffset() {
        val local = books.copy(zone = ZoneId.of("America/New_York"))
        for (time in listOf("2026-03-08T02:30", "2026-11-01T01:30"))
            assertNull(Preview.make(local, draft.copy(at = LocalDateTime.parse(time))))
        val month = MonthWindow.of(YearMonth.of(2026, 3), 1, local.zone)
        assertTrue(month.report.from.endsWith("-05:00") && month.report.until.endsWith("-05:00"))
        assertEquals("2026-04-01T00:00-04:00", month.flows.until)
    }

    @Test fun parseOnlyPositiveAmountsAtCurrencyPrecision() {
        for (bad in listOf("", "0", "0.00", "1e4", "1,000", "1.091", "NaN", "-2", ".5", "1.", "0x3", "+2", "12345678901"))
            assertNull(bad, parseAmount(bad, "CNY"))
        assertEquals(BigDecimal("0.10"), parseAmount("0.10", "CNY"))
        assertNull(parseAmount("1.5", "JPY"))
        assertEquals(BigDecimal("1.001"), parseAmount("1.001", "KWD"))
        assertEquals("¥12.30", money(BigDecimal("12.3"), "CNY"))
    }

    @Test fun readScopeAndMembershipAreBothRequired() {
        assertTrue(books.canWrite)
        assertTrue(books.copy(role = "owner").canWrite)
        for (invalid in listOf(books.copy(selected = null), books.copy(selected = "other"),
                books.copy(role = "viewer"), books.copy(role = "editor"), books.copy(role = "admin"), books.copy(scopes = setOf("mcp:read")),
                books.copy(scopes = setOf("mcp:write")), books.copy(scopes = emptySet()))) {
            assertFalse(invalid.canWrite)
            assertNull(Preview.make(invalid, draft))
        }
    }

    @Test fun dictionaryAndAccountMustBelongToSelectedBook() {
        assertNull(Preview.make(books, draft.copy(type = EntryType.INCOME)))
        assertNull(Preview.make(books, draft.copy(type = EntryType.TRANSFER)))
        assertNull(Preview.make(books, draft.copy(categoryId = "different")))
        assertNull(Preview.make(books, draft.copy(accountId = "different")))
        assertNull(Preview.make(books.copy(accounts = listOf(account.copy(currency = "USD"))), draft))
        assertNull(Preview.make(books, draft.copy(note = "x".repeat(301))))
        assertNotNull(Preview.make(books, draft.copy(accountId = null)))
        val income = category.copy(kind = "income")
        assertNotNull(Preview.make(books.copy(categories = listOf(income)), draft.copy(type = EntryType.INCOME)))
    }

    @Test fun frozenPreviewHasOneKeyAndExpiresOnScopeOrDictionaryChanges() {
        val preview = requireNotNull(Preview.make(books, draft))
        assertEquals(Instant.parse("2026-08-31T16:01:00Z"), preview.instant)
        assertEquals("合成备注", preview.draft.note)
        assertTrue(preview.stillValid(books))
        assertNotEquals(preview.key, requireNotNull(Preview.make(books, draft)).key)
        assertFalse(preview.stillValid(books.copy(role = "viewer")))
        assertFalse(preview.stillValid(books.copy(categories = listOf(category.copy(name = "已更名")))))
        assertFalse(preview.stillValid(books.copy(accounts = emptyList())))
        assertFalse(preview.stillValid(books.copy(ledgers = listOf(ledger.copy(currency = "EUR")))))
        assertFalse(preview.stillValid(books.copy(zone = ZoneOffset.UTC)))
    }

    private fun entry(id: String = "tx-1") = Entry(id, EntryType.EXPENSE, BigDecimal.TEN, "CNY", null,
        Instant.EPOCH, "", "房租账户", "", "", noStats = false, noBudget = false)

    @Test fun rentExplainsItsFieldDoesNotMatchAccountAndExcludesTransfers() {
        assertNull(entry().rentReason())
        assertEquals("备注 · 租金", entry().copy(note = "一月租金").rentReason())
        assertEquals("分类 · 房租", entry().copy(category = "房租", note = "租金").rentReason())
        assertEquals("标签 · 租房", entry().copy(kind = EntryType.INCOME, tags = "租房").rentReason())
        assertNull(entry().copy(kind = EntryType.TRANSFER, note = "房租").rentReason())
    }

    @Test fun changingRevisionOrOverlappingCursorCannotMixRows() {
        val first = Page(5, 2, listOf(entry()), "next")
        val second = Page(5, 2, listOf(entry("tx-2")), null)
        assertEquals(2, first.append(second).entries.size)
        for (invalid in listOf(second.copy(revision = 6), second.copy(total = 3), second.copy(cursor = "next"),
                second.copy(entries = emptyList()), second.copy(entries = listOf(entry())))) {
            val failure = runCatching { first.append(invalid) }.exceptionOrNull()
            assertEquals(BeeProblem.CHANGED, (failure as? BeeFailure)?.problem)
        }
    }

    @Test fun invalidOrReversedAmountRangeNeverBecomesAnUnfilteredSearch() {
        assertTrue(Filter(minimum = "0", maximum = "1.09").validRange)
        assertTrue(Filter(minimum = "22.10", maximum = "22.100").validRange)
        assertTrue(Filter(maximum = "30").validRange)
        for (bad in listOf("-1", "0.00001", "0x3", "NaN", "1e2", "2.0.1", "+02"))
            assertFalse(bad, Filter(minimum = bad).validRange)
        assertFalse(Filter(minimum = "2.1", maximum = "2").validRange)
    }

    @Test fun tagMustBeUniqueAndRetainItsIdAndNameUpToConfirmation() {
        val named = books.copy(tags = listOf(BeeTag("first", "租房")))
        val tagged = draft.copy(tagId = "first")
        val preview = requireNotNull(Preview.make(named, tagged))
        assertTrue(preview.stillValid(named))
        assertFalse(preview.stillValid(books))
        assertFalse(preview.stillValid(named.copy(tags = listOf(BeeTag("first", "日常")))))
        assertFalse(preview.stillValid(named.copy(tags = listOf(BeeTag("new", "租房")))))
        val duplicates = named.copy(tags = named.tags + BeeTag("other", "租房"))
        assertNull(Preview.make(duplicates, tagged))
        assertNull(Preview.make(named.copy(tags = listOf(BeeTag("first", "租房,日常"))), tagged))
    }

    @Test fun newYorkFallBackTransactionBelongsToNovemberExactlyOnce() {
        val zone = ZoneId.of("America/New_York")
        val november = MonthWindow.of(YearMonth.of(2026, 11), 1, zone)
        val december = MonthWindow.of(YearMonth.of(2026, 12), 1, zone)
        val lastEvening = Instant.parse("2026-12-01T04:30:00Z")
        assertEquals(1, listOf(november, december).count { lastEvening in it.flows })
        assertEquals(Instant.parse("2026-12-01T05:00:00Z"), november.flows.endExclusive)
        assertEquals(november.flows.endExclusive, december.flows.startInstant)
    }

    @Test fun springForwardCannotDoubleCountAprilOrNonCalendarPeriods() {
        val zone = ZoneId.of("America/New_York")
        for (day in listOf(1, 5)) {
            val march = MonthWindow.of(YearMonth.of(2026, 3), day, zone)
            val april = MonthWindow.of(YearMonth.of(2026, 4), day, zone)
            val nextMorning = Instant.parse("2026-04-0${day}T04:30:00Z")
            assertEquals(1, listOf(march, april).count { nextMorning in it.flows })
            assertEquals(march.flows.endExclusive, april.flows.startInstant)
            assertEquals("2026-04-0${day}T00:00-04:00", march.flows.until)
        }
    }

    @Test fun livePreviewCannotFollowMatchingIdsAcrossOwnersOrUseAnUnverifiedDictionary() {
        val withoutAccount = draft.copy(accountId = null)
        val frozen = requireNotNull(Preview.make(books, withoutAccount))
        val other = books.copy(ledgers = listOf(ledger.copy(ownerId = "owner-b")), dictionaryOwnerId = "owner-b")
        assertTrue(other.canWrite)
        assertFalse(frozen.stillValid(other))
        for (invalid in listOf(
            books.copy(dictionaryOwnerId = null), books.copy(dictionaryOwnerId = "owner-b"),
            books.copy(ledgers = listOf(ledger.copy(ownerId = null))),
            books.copy(ledgers = listOf(ledger.copy(named = false))),
            books.copy(ledgers = listOf(ledger.copy(shared = true)), role = "editor"),
            books.copy(ledgers = listOf(ledger.copy(shared = true)), role = "owner"),
            books.copy(ledgers = listOf(ledger, ledger.copy(id = "second"))),
            books.chooser(),
        )) {
            assertFalse(invalid.canWrite)
            assertNull(Preview.make(invalid, withoutAccount))
            assertFalse(frozen.stillValid(invalid))
        }
    }

    @Test fun nonCalendarFallAndSkippedMidnightUseLocalDaysForFlowsAndFixedOffsetForReports() {
        val ny = ZoneId.of("America/New_York")
        val period = MonthWindow.of(YearMonth.of(2026, 10), 10, ny)
        assertEquals("2026-11-10T00:00-05:00", period.flows.until)
        assertEquals("2026-11-10T00:00-04:00", period.report.until)
        val late = Instant.parse("2026-11-10T04:59:59Z")
        assertTrue(late in period.flows)
        assertFalse(late in period.report)
        val sao = ZoneId.of("America/Sao_Paulo")
        val october = MonthWindow.of(YearMonth.of(2018, 10), 4, sao)
        val november = MonthWindow.of(YearMonth.of(2018, 11), 4, sao)
        assertEquals(october.flows.endExclusive, november.flows.startInstant)
        assertEquals("2018-11-04T01:00-02:00", november.flows.from)
        assertEquals("2018-11-04T00:00-02:00", november.report.from)
    }

    @Test fun pendingMinuteIsHalfOpenAndIndependentOfTheSelectedMonthOrTimeZone() {
        val at = Instant.parse("2026-12-01T04:30:21Z")
        val filter = Filter(reviewInstant = at)
        val wrongMonth = MonthWindow.of(YearMonth.of(2026, 4), 10, books.zone)
        val minute = filter.rangeFor(wrongMonth)
        assertTrue(at in minute)
        assertEquals(Instant.parse("2026-12-01T04:30:00Z"), minute.startInstant)
        assertEquals(Instant.parse("2026-12-01T04:31:00Z"), minute.endExclusive)
        assertFalse(minute.startInstant.minusNanos(1) in minute)
        assertFalse(minute.endExclusive in minute)
        assertEquals(wrongMonth.flows, Filter().rangeFor(wrongMonth))
    }

    @Test fun adjacentPeriodsMeetForEverySupportedStartDayIncludingHalfHourTransitions() {
        for (zone in listOf("Asia/Shanghai", "America/New_York", "Australia/Lord_Howe").map(ZoneId::of)) {
            for (month in 1..12) for (day in 1..28) {
                val start = YearMonth.of(2026, month)
                val current = MonthWindow.of(start, day, zone)
                val next = MonthWindow.of(start.plusMonths(1), day, zone)
                val end = current.flows.endExclusive
                assertEquals(next.flows.startInstant, end)
                assertTrue(end.minusNanos(1) in current.flows)
                assertFalse(end in current.flows)
                assertTrue(end in next.flows)
                val lastLocalDay = end.minusNanos(1).atZone(zone).toLocalDate()
                assertEquals(start, MonthWindow.current(lastLocalDay, day))
                if (zone.id == "Asia/Shanghai") assertEquals(current.report, current.flows)
            }
        }
    }
}
