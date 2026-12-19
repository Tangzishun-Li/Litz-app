package site.litzs.pulse

import site.litzs.pulse.data.*
import org.junit.Assert.*
import org.junit.Test

class QuotaFormatTest {
    @Test fun percentagesAndBalancesUseDifferentUnits() {
        assertEquals("0%",quotaPercent(0.0))
        assertEquals("74.5%",quotaPercent(74.5))
        assertTrue(validBalance("78.80"))
        assertTrue(validBalance("-25"))
        assertFalse(validBalance("NaN"))
    }
    @Test fun elapsedResetIsNotTreatedAsReplenishment() {
        assertEquals("已到重置时间", resetHint(100,100))
        assertEquals("1分钟后重置",resetHint(101,100))
        assertEquals("2天19小时后重置",resetHint(100+67*3600L,100))
    }

    @Test fun currentWindowsKeepWeeklyQuotaWhenTheShortWindowEnds() {
        val short = QuotaWindow("5h", 0.0, 100)
        val weekly = QuotaWindow("7d", 65.0, 200)
        val codex = Subscription("codex-local", "Codex", "", windows = listOf(short, weekly))

        assertEquals(listOf(short, weekly), codex.currentQuotaWindows(99))
        assertEquals(listOf(weekly), codex.currentQuotaWindows(100))
        assertEquals(200L, listOf(codex).nextQuotaReset(100))
        assertTrue(codex.currentQuotaWindows(200).isEmpty())
        assertNull(listOf(codex).nextQuotaReset(200))
        assertEquals(listOf(short, weekly), codex.windows)
    }

    @Test fun anOmittedResetDoesNotTurnAnExplicitZeroIntoMissingData() {
        val zero = QuotaWindow("7d", 0.0)
        val go = Subscription("opencode-go", "OpenCode Go", "", windows = listOf(zero))
        val balance = Subscription("deepseek", "DeepSeek", "", balance = "2.50", currency = "CNY")

        assertEquals(zero, go.currentQuotaWindows(200).single())
        assertTrue(balance.currentQuotaWindows(200).isEmpty())
        assertEquals("2.50", balance.balance)
        assertNull(listOf(go, balance).nextQuotaReset(200))
    }

    @Test fun strictLocalTimesRoundTrip() {
        assertEquals("2026-01-19 18:30",quotaTime(parseQuotaTime("2026-01-19 18:30")))
        assertTrue(runCatching{parseQuotaTime("2026-02-30 18:30")}.isFailure)
    }
}
