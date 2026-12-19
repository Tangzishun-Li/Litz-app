package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import kotlinx.coroutines.runBlocking
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.quotaWidgetDescription
import org.junit.Assert.*
import org.junit.Test

class QuotaStorageTest {
    @Test fun oldAndNewRecordsRoundTrip(){
        val old=decodeSubscriptions("""[{"id":"old","name":"订阅","expireDate":"2027-01-10","note":"原备注"}]""").single()
        assertEquals("原备注",old.note)
        assertTrue(old.windows.isEmpty())
        val record=old.copy(windows=listOf(QuotaWindow("5h",0.0,123L),QuotaWindow("7d",74.0)),balance="78.80",currency="CNY",measuredAt=100L)
        assertEquals(record,decodeSubscriptions(encodeSubscriptions(listOf(record))).single())
    }
    @Test fun rejectsPartialOrFutureFormatWithoutCommitting(){
        for(raw in listOf(
            """{"version":2,"subscriptions":[]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"test","windows":[{"label":"7d","remaining":101}],"measuredAt":10}]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"test","balance":"5","currency":"CNY"}]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"one"},{"id":"a","name":"two"}]}"""
        )) assertTrue(runCatching{importQuotaSnapshot(raw)}.isFailure)
    }

    @Test fun codexRefreshFailureAndRecoveryKeepTheRightSample() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        check(before.servicesReady && before.quotaDocument.isBlank())
        val id = AiProvider.CODEX.id
        val original = before.subscriptions.single { it.id == id }
        val balance = Subscription("fixture-quota-balance", "合成余额", "", balance = "2.50", currency = "CNY")
        var response: String? = null
        val service = QuotaService(context) { _, path, body ->
            assertEquals("/codex", path)
            assertNull(body)
            response ?: throw IOException("离线测试")
        }

        try {
            repo.saveSubscriptions(listOf(Subscription(id, "Codex", ""), balance))
            assertTrue(runCatching { service.codex() }.exceptionOrNull() is IOException)
            val first = SettingsRepository(context).current()
            val empty = first.subscriptions.single { it.id == id }
            assertNull(empty.measuredAt)
            assertTrue(empty.windows.isEmpty())
            val missing = quotaWidgetDescription(listOf(empty), 100, first.quotaFailures)
            assertTrue(missing.contains("最近同步失败"))
            assertTrue(missing.contains("暂无有效读数"))
            assertFalse(missing.contains("%"))

            response = """{"id":"codex-local","name":"Codex","measuredAt":90,"windows":[
                {"label":"5h","remaining":0,"resetsAt":100},
                {"label":"7d","remaining":65,"resetsAt":200}]}
            """.trimIndent()
            service.codex()
            val cached = repo.current().subscriptions.single { it.id == id }
            assertEquals(90L, cached.measuredAt)

            response = null
            assertEquals(listOf("Codex"), service.refreshVisible())
            val failed = SettingsRepository(context).current()
            assertEquals(cached, failed.subscriptions.single { it.id == id })
            assertTrue(quotaWidgetDescription(listOf(cached), 99, failed.quotaFailures).contains("上次剩余 0%"))
            val weekly = quotaWidgetDescription(listOf(cached), 100, failed.quotaFailures)
            assertTrue(weekly.contains("每周额度（7 天） 上次剩余 65%"))
            assertTrue(weekly.contains(quotaTime(90)))
            assertFalse(weekly.contains("5 小时额度"))
            assertFalse(quotaWidgetDescription(listOf(cached), 200, failed.quotaFailures).contains("%"))

            response = """{"id":"codex-local","name":"Codex","measuredAt":101,"windows":[
                {"label":"7d","remaining":65,"resetsAt":200}]}
            """.trimIndent()
            assertTrue(service.refreshVisible().isEmpty())
            val recovered = SettingsRepository(context).current()
            val fresh = recovered.subscriptions.single { it.id == id }
            assertEquals(101L, fresh.measuredAt)
            assertFalse(id in recovered.quotaFailures)
            val combined = quotaWidgetDescription(listOf(fresh, balance), 105, recovered.quotaFailures)
            assertTrue(combined.contains("剩余 65%"))
            assertTrue(combined.contains("余额 2.50 CNY"))
            assertFalse(combined.contains("同步失败"))
            assertEquals(balance, recovered.subscriptions.single { it.id == balance.id })
        } finally {
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, before.pairing)
            repo.removeSubscription(balance.id)
        }
    }
}
