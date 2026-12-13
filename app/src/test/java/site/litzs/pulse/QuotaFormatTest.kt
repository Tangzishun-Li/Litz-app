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
    @Test fun strictLocalTimesRoundTrip() {
        assertEquals("2026-01-19 18:30",quotaTime(parseQuotaTime("2026-01-19 18:30")))
        assertTrue(runCatching{parseQuotaTime("2026-02-30 18:30")}.isFailure)
    }
}
