package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import kotlinx.coroutines.runBlocking
import site.litzs.pulse.data.*
import site.litzs.pulse.desktop.PcRelay
import site.litzs.pulse.widget.*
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
            assertTrue((failed.quotaProviderFailureReasons[id] ?: "").isNotBlank())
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
            assertFalse(id in recovered.quotaProviderFailureReasons)
            val combined = quotaWidgetDescription(listOf(fresh, balance), 105, recovered.quotaFailures)
            assertTrue(combined.contains("剩余 65%"))
            assertTrue(combined.contains("余额 2.50 CNY"))
            assertFalse(combined.contains("同步失败"))
            assertEquals(balance, recovered.subscriptions.single { it.id == balance.id })
        } finally {
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, repo.quotaScope())
            repo.removeSubscription(balance.id)
        }
    }

    @Test fun snapshotImportClearsReplacedFailuresOnly() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        check(before.servicesReady && before.quotaDocument.isBlank() &&
            before.hiddenSubscriptions.isEmpty() && !before.quotaDocumentFailed)
        val id = AiProvider.CODEX.id
        val original = before.subscriptions.single { it.id == id }
        val unrelated = Subscription("fixture-glm", "GLM", "")
        val doc = "content://fixture/quota-snapshot"
        val fresh = Subscription(
            id,
            "Codex",
            "",
            windows = listOf(QuotaWindow("7d", 72.0, (original.measuredAt ?: 0L) + 7200L)),
            measuredAt = (original.measuredAt ?: 0L) + 60L,
            source = QUOTA_DOCUMENT_SOURCE,
        )
        try {
            val scope = repo.quotaScope()
            repo.saveSubscriptions(listOf(unrelated))
            repo.markQuotaProviderFailed(id, scope)
            repo.markQuotaProviderFailed("fixture-glm", scope)
            repo.importSubscriptions(listOf(fresh), doc, true)
            val imported = SettingsRepository(context).current()
            assertFalse(id in imported.quotaProviderFailures)
            assertFalse(id in imported.quotaFailures)
            assertTrue("fixture-glm" in imported.quotaProviderFailures)
            assertEquals(fresh, imported.visibleSubscriptions.single { it.id == id })

            repo.markQuotaDocumentFailed(doc)
            val failedDoc = SettingsRepository(context).current()
            assertTrue(failedDoc.quotaDocumentFailed)
            assertTrue(id in failedDoc.quotaFailures)

            val newer = fresh.copy(
                windows = listOf(QuotaWindow("7d", 74.0, fresh.windows.single().resetsAt)),
                measuredAt = fresh.measuredAt!! + 60L,
            )
            repo.importSubscriptions(listOf(newer), doc, false)
            val refreshed = SettingsRepository(context).current()
            assertFalse(refreshed.quotaDocumentFailed)
            assertFalse(id in refreshed.quotaFailures)
            assertTrue("fixture-glm" in refreshed.quotaProviderFailures)
            assertEquals(newer, refreshed.visibleSubscriptions.single { it.id == id })
        } finally {
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            repo.unlinkQuotaDocument()
            repo.removeSubscription("fixture-glm")
            for (other in before.quotaProviderFailures - id) {
                repo.markQuotaProviderFailed(other, repo.quotaScope())
            }
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, repo.quotaScope())
        }
    }

    @Test fun authorizationChangeClearsFailuresAndRejectsLateWrites() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        check(before.servicesReady && before.quotaDocument.isBlank() && !before.quotaDocumentFailed)
        val id = AiProvider.CODEX.id
        val original = before.subscriptions.single { it.id == id }
        val unrelated = Subscription("fixture-glm", "GLM", "")
        val fingerprint = PhoneIdentity.fingerprint()
        val staleScope = repo.quotaScope()
        val reset = System.currentTimeMillis() / 1000 + 3600
        val cached = original.copy(
            windows = listOf(QuotaWindow("7d", 42.0, reset)),
            measuredAt = (original.measuredAt ?: 0L) + 600L,
            source = "官方用量 · 服务器",
        )
        try {
            repo.saveSubscriptions(listOf(unrelated))
            repo.saveProviderReading(cached)
            repo.markQuotaProviderFailed(id, staleScope)
            repo.markQuotaProviderFailed("fixture-glm", staleScope)
            val seeded = repo.current()
            assertEquals(cached, seeded.subscriptions.single { it.id == id })
            assertTrue(seeded.quotaProviderFailures.containsAll(setOf(id, "fixture-glm")))

            val priorRelay = requireNotNull(PcRelay.scope(repo))
            repo.lockPhone()
            assertNull(PcRelay.scope(repo))
            val locked = SettingsRepository(context).current()
            assertNull(locked.pairing)
            assertTrue(locked.quotaProviderFailures.isEmpty())
            assertFalse(locked.quotaDocumentFailed)

            repo.useLocally()
            assertTrue(repo.canEnter())
            assertNull(PcRelay.scope(repo))
            repo.authorizePhone(fingerprint)
            assertNotEquals(priorRelay, requireNotNull(PcRelay.scope(repo)))
            val reauthorized = SettingsRepository(context).current()
            assertTrue(reauthorized.servicesReady)
            assertTrue(reauthorized.quotaProviderFailures.isEmpty())
            val currentScope = repo.quotaScope()
            assertFalse(staleScope.sameAccount(currentScope.pairing, currentScope.binding, currentScope.authEpoch))

            val late = cached.copy(measuredAt = cached.measuredAt!! + 10)
            assertFalse(repo.saveProviderReading(late, staleScope))
            repo.markQuotaProviderFailed(id, staleScope)
            val afterLate = SettingsRepository(context).current()
            assertEquals(cached, afterLate.subscriptions.single { it.id == id })
            assertTrue(afterLate.quotaProviderFailures.isEmpty())

            repo.markQuotaProviderFailed(id, currentScope)
            assertTrue(SettingsRepository(context).current().quotaProviderFailures.single() == id)
            val older = cached.copy(
                windows = listOf(QuotaWindow("7d", 50.0, reset)),
                measuredAt = cached.measuredAt!! - 30,
            )
            assertTrue(repo.saveProviderReading(older, currentScope))
            val afterOlder = SettingsRepository(context).current()
            assertFalse(id in afterOlder.quotaProviderFailures)
            assertEquals(cached, afterOlder.subscriptions.single { it.id == id })

            val lateService = QuotaService(context) { _, path, _ ->
                assertEquals("/codex", path)
                runBlocking { repo.authorizePhone(fingerprint) }
                """{"id":"codex-local","name":"Codex","measuredAt":${cached.measuredAt!! + 999},"windows":[
                    {"label":"7d","remaining":88,"resetsAt":${System.currentTimeMillis() / 1000 + 7200}}]}"""
            }
            assertTrue(runCatching { lateService.codex() }.isFailure)
            val afterService = SettingsRepository(context).current()
            assertEquals(cached, afterService.subscriptions.single { it.id == id })
            assertTrue(afterService.quotaProviderFailures.isEmpty())
        } finally {
            if (repo.quotaScope().binding.isEmpty()) repo.authorizePhone(fingerprint)
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            repo.unlinkQuotaDocument()
            repo.removeSubscription("fixture-glm")
            for (other in before.quotaProviderFailures - id) {
                repo.markQuotaProviderFailed(other, repo.quotaScope())
            }
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, repo.quotaScope())
        }
    }

    @Test fun widgetPlateRendersCurrentAndFailedQuotaWindows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis() / 1000
        val codex = Subscription(
            "codex-local",
            "Codex",
            "",
            windows = listOf(QuotaWindow("5h", 0.0, now + 3600), QuotaWindow("7d", 65.0, now + 86_400)),
            measuredAt = now,
        )
        val balance = Subscription("deepseek", "DeepSeek", "", balance = "2.50", currency = "CNY", measuredAt = now)
        for ((w, h) in listOf(154f to 88f, 250f to 110f, 324f to 151f, 290f to 270f)) {
            for ((at, failures) in listOf((now + 3600) to emptySet<String>(), (now + 1) to setOf("codex-local"))) {
                val single = Board.render(context, w, h, 620_000) { quota(listOf(codex), true, at, failures) }
                assertTrue(single.width > 0 && single.height > 0)
                single.recycle()
                val multi = Board.render(context, w, h, 620_000) { quota(listOf(codex, balance), true, at, failures) }
                assertTrue(multi.width > 0 && multi.height > 0)
                multi.recycle()
            }
        }
    }
}
