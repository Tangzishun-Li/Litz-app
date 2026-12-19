package site.litzs.pulse

import site.litzs.pulse.data.*
import site.litzs.pulse.ui.SubscriptionTask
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

    @Test fun quotaScopeTracksBindingAndAuthorizationNotDesktopFields() {
        val pairing = Pairing("https://test.invalid/pulse", "fixture-token", "123456")
        val scope = QuotaScope(pairing, "fixture-phone", 4L)

        assertTrue(scope.sameAccount(pairing.copy(rustdeskServer = "relay.invalid", rustdeskKey = "fixture-key"), "fixture-phone", 4L))
        assertFalse(scope.sameAccount(pairing.copy(token = "other-token"), "fixture-phone", 4L))
        assertFalse(scope.sameAccount(pairing.copy(url = "https://other.invalid/pulse"), "fixture-phone", 4L))
        assertFalse(scope.sameAccount(pairing, "other-phone", 4L))
        assertFalse(scope.sameAccount(pairing, "fixture-phone", 5L))
        assertFalse(scope.sameAccount(null, "fixture-phone", 4L))
        assertTrue(QuotaScope(null, "", 0L).sameAccount(null, null, 0L))
    }

    @Test fun taskShowsScopeFailureAndHidesRecoveredProviderFailure() {
        val previous = SubscriptionTask(message = "old", revision = 3)
        val marked = previous.withFailure("需要重试", "codex-local", true)
        assertEquals("同步失败 · 需要重试", marked.message)
        assertEquals("codex-local", marked.failedProvider)
        assertEquals("同步失败 · 需要重试", marked.messageFor(SettingsState(quotaProviderFailures = setOf("codex-local"))))
        assertEquals("", marked.messageFor(SettingsState()))

        val scopeFailure = previous.withFailure("配对或授权已更改，请重新查询", "codex-local", false)
        assertEquals("同步失败 · 配对或授权已更改，请重新查询", scopeFailure.message)
        assertNull(scopeFailure.failedProvider)
        assertEquals(scopeFailure.message, scopeFailure.messageFor(SettingsState()))

        val fileFailure = previous.withFailure("无法读取文件", null, false)
        assertEquals("无法读取文件", fileFailure.message)
        assertEquals("无法读取文件", fileFailure.messageFor(SettingsState()))
    }
}
