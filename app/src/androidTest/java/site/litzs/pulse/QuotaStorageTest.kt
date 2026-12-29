package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.graphics.toArgb
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import site.litzs.pulse.data.*
import site.litzs.pulse.desktop.PcRelay
import site.litzs.pulse.ops.*
import site.litzs.pulse.ui.ModuleLayout
import site.litzs.pulse.ui.monitorHost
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
            val direct = original.copy(source = "合成服务读数", note = "合成服务备注", expireDate = "2031-01-01")
            repo.saveSubscriptions(listOf(unrelated, direct))
            repo.markQuotaProviderFailed(id, scope)
            repo.markQuotaProviderFailed("fixture-glm", scope)
            repo.importSubscriptions(listOf(fresh), doc, true)
            val imported = SettingsRepository(context).current()
            assertFalse(id in imported.quotaProviderFailures)
            assertFalse(id in imported.quotaFailures)
            assertTrue("fixture-glm" in imported.quotaProviderFailures)
            assertEquals(fresh, imported.visibleSubscriptions.single { it.id == id })

            // A request started before the import may finish after the file owns this ID.
            assertFalse(id in repo.visibleQuotaProviders(scope))
            val guarded = QuotaService(context) { _, _, _ -> throw AssertionError("文件行不能请求服务商") }
            assertFalse(guarded.refreshVisibleCodex())
            val late = fresh.copy(measuredAt = fresh.measuredAt!! + 120L, source = "合成服务读数")
            assertFalse(repo.saveProviderReading(late, scope, requireVisible = true))
            assertFalse(repo.saveProviderReading(late, scope))
            repo.markQuotaProviderFailed(id, scope, requireVisible = true)
            val retained = repo.current()
            assertFalse(id in retained.quotaFailures)
            assertEquals(fresh, retained.visibleSubscriptions.single { it.id == id })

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

            val activeLink = refreshed.quotaWatchSource(newer)
            repo.importSubscriptions(listOf(unrelated.copy(source = QUOTA_DOCUMENT_SOURCE)), doc, false)
            val partial = repo.current()
            assertEquals(activeLink, partial.quotaWatchSource(newer))
            assertTrue(id in partial.quotaFailures)
            repo.importSubscriptions(listOf(newer), doc, false)
            assertFalse(id in repo.current().quotaFailures)
            val annotated = newer.copy(note = "合成文件备注", expireDate = "2031-02-01")
            repo.saveSubscriptions(listOf(annotated))
            repo.importSubscriptions(listOf(newer), doc, false)
            assertEquals(annotated, repo.current().visibleSubscriptions.single { it.id == id })
            val previousEpoch = checkNotNull(repo.quotaFileEpochForReplacement(id))
            // Re-selecting the same location can point to a different user's snapshot.
            repo.importSubscriptions(listOf(fresh), doc, true)
            val fileEpoch = checkNotNull(repo.quotaFileEpochForReplacement(id))
            assertTrue(fileEpoch > previousEpoch)
            assertEquals(fresh, repo.current().visibleSubscriptions.single { it.id == id })
            repo.setQuotaVisibility(id, "Codex", false, fromFile = false)
            repo.setQuotaVisibility(id, "Codex", false, fromFile = true, fileEpoch = previousEpoch)
            assertTrue(repo.current().visibleSubscriptions.any { it.id == id })
            assertTrue(runCatching {
                repo.importQuotaRows(listOf(annotated), doc, false, scope, previousEpoch)
            }.isFailure)
            repo.markQuotaDocumentFailed(doc, scope, previousEpoch)
            assertFalse(repo.current().quotaDocumentFailed)
            assertTrue(repo.saveProviderReading(late, scope, replaceFileEpoch = fileEpoch))
            assertEquals(late, repo.current().visibleSubscriptions.single { it.id == id })
            repo.markQuotaProviderFailed(id, scope)
            repo.importSubscriptions(listOf(annotated.copy(measuredAt = late.measuredAt!! + 60L)), doc, false)
            val retainedProvider = repo.current()
            assertEquals(late, retainedProvider.visibleSubscriptions.single { it.id == id })
            assertTrue(id in retainedProvider.quotaProviderFailures)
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
            val sampleTime = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
            assertEquals(FleetSaveResult.Advanced,
                repo.saveFleet(requireNotNull(before.pairing), fleetRaw(sampleTime), staleScope))
            assertEquals(sampleTime, repo.fleetStateRawForTest().highWater)
            repo.lockPhone()
            assertNull(repo.fleetStateRawForTest().highWater)
            assertNull(repo.fleetStateRawForTest().fleet)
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
            assertTrue(currentScope.authEpoch > staleScope.authEpoch)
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

            val liveScope = repo.quotaScope()
            assertTrue(
                currentScope.sameAccount(liveScope.pairing, liveScope.binding, liveScope.authEpoch)
            )
            var callbackRan = false
            val lateService = QuotaService(context) { _, path, _ ->
                assertEquals("/codex", path)
                callbackRan = true
                runBlocking { repo.authorizePhone(fingerprint) }
                """{"id":"codex-local","name":"Codex","measuredAt":${cached.measuredAt!! + 999},"windows":[
                    {"label":"7d","remaining":88,"resetsAt":${System.currentTimeMillis() / 1000 + 7200}}]}"""
            }
            val lateResult = runCatching { lateService.codex() }
            assertTrue(lateResult.isFailure)
            assertTrue(callbackRan)
            assertTrue(lateResult.exceptionOrNull() is IllegalStateException)
            assertTrue(
                lateResult.exceptionOrNull()?.message?.contains("配对或授权已更改") == true
            )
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

    @Test fun fleetCommitRejectsDisabledDevicesWithoutTouchingCacheOrWidget() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        val profile = requireNotNull(before.pairing)
        val prefs = context.getSharedPreferences("sections_v3", 0)
        val wasEnabled = Part.DEVICES.enabled(context)
        val scope = repo.quotaScope()
        val now = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
        val raw = """{"now":$now,"nodes":{"seoul":{"seen":${now - 1},"cpu":10,"memory":20}}}"""
        val widget = repo.widgetSnapshot.first()
        try {
            prefs.edit().putBoolean(Part.DEVICES.name, false).commit()
            assertFalse(Part.DEVICES.enabled(context))
            assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, raw, scope))
            assertEquals(before.fleet, repo.current().fleet)
            assertFalse(
                repo.saveFleetWidgetSnapshot(profile, scope, widget.copy(message = "不应写入"))
            )
            assertEquals(widget, repo.widgetSnapshot.first())
            assertFalse(repo.sampleNote(profile, "不应写入", scope))
            assertEquals(before.sampleNote, repo.current().sampleNote)
        } finally {
            prefs.edit().putBoolean(Part.DEVICES.name, wasEnabled).commit()
        }
    }

    private fun fleetRaw(now: Long, seen: Long = now - 1) =
        """{"now":$now,"nodes":{"seoul":{"seen":$seen,"cpu":10,"memory":20}}}"""

    private suspend fun withFleetState(
        block: suspend (Context, SettingsRepository, SettingsState, Pairing) -> Unit,
    ) {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val rawBefore = repo.fleetStateRawForTest()
        val failedBefore = FleetWrites.failedReceipt.value
        val revisionBefore = Part.revision.value
        val displayBefore = WidgetRefresh.snapshot(context, "DEVICES")
        try {
            val state = repo.current()
            block(context, repo, state, requireNotNull(state.pairing))
        } finally {
            Part.revision.value = revisionBefore
            repo.restoreFleetStateRawForTest(rawBefore)
            FleetWrites.failedReceipt.value = failedBefore
            WidgetRefresh.restore(context, "DEVICES", displayBefore)
        }
    }

    private suspend fun withPcSampleState(
        block: suspend (Context, Pairing) -> Unit,
    ) {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val profile = Pairing(PhoneIdentity.HUB, "device-signature", "123456", "", "")
        PcSampleWorker.cancelAll(context)
        WidgetRefresh.clear(context, "DEVICES")
        try {
            block(context, profile)
        } finally {
            PcSampleWorker.cancelAll(context)
            WidgetRefresh.clear(context, "DEVICES")
        }
    }

    @Test fun editingTheDockCannotReviveAFailedDeviceSample() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val now = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60
            val scope = repo.quotaScope()
            val raw = """{"now":$now,"nodes":{"seoul":{"seen":$now,"cpu":99,"memory":20}}}"""
            val synthetic = FleetEffects(trend = { _, _, _ -> }, alerts = { _, _, _ -> })
            assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, raw, scope, effects = synthetic))
            val state = repo.current().copy(nodeOptions = mapOf("seoul" to NodeOptions(cpuLimit = 90)))
            val receipt = requireNotNull(state.fleet).receivedElapsed
            val host = Device.SEOUL
            assertTrue(state.monitorHost(host, state.monitorClock(receipt, null)).warnings.isNotEmpty())
            val offline = runCatching {
                repo.readFleet(profile, scope, fetch = { throw IOException("synthetic") })
            }.exceptionOrNull()
            assertTrue(offline is IOException)
            val failure = requireNotNull(FleetWrites.failedReceipt.value)
            assertTrue(state.monitorClock(receipt, failure).expired)
            val prefs = context.getSharedPreferences("sections_v3", 0)
            val dock = prefs.getString("dock", null)
            try {
                ModuleLayout.restore(context, "BOOKS,MUSIC,LIBRARY")
                assertTrue(Part.revision.value != scope.moduleRevision)
                assertEquals(failure, FleetWrites.failedReceipt.value)
                val clock = state.monitorClock(receipt + 1_000, failure)
                assertTrue(clock.expired)
                assertTrue(state.monitorHost(host, clock).warnings.isEmpty())
                assertEquals("缓存", widgetReadings(state, listOf(host), clock).single().badge)
                // The request captured before the edit must still fail its original commit gate.
                val newer = fleetRaw(now + 1)
                assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, newer, scope, effects = synthetic))
                assertEquals(failure, FleetWrites.failedReceipt.value)
                assertEquals(FleetSaveResult.Advanced,
                    repo.saveFleet(profile, newer, repo.quotaScope(), effects = synthetic))
                assertNull(FleetWrites.failedReceipt.value)
            } finally {
                prefs.edit().putString("dock", dock).commit()
            }
        }
    }

    @Test fun signedFleetDenialDropsLateDataAndPausesOnlyAutomaticMonitorReads() = runBlocking {
        withFleetState { _, repo, before, profile ->
            val now = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60
            val active = repo.quotaScope()
            val raw = fleetRaw(now)
            assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, raw, active))
            val sample = requireNotNull(repo.current().fleet)
            assertTrue(sample.receivedElapsed > 0L)
            val equal = org.json.JSONObject(raw)
                .put("_receipt_owner", "synthetic")
                .put("_received_elapsed", Long.MAX_VALUE)
            assertEquals(FleetSaveResult.Accepted, repo.saveFleet(profile, equal.toString(), active))
            assertEquals(sample, repo.current().fleet)
            val stored = repo.fleetStateRawForTest()
            val offline = runCatching {
                repo.readFleet(profile, active, fetch = { throw IOException("synthetic") })
            }.exceptionOrNull()
            assertTrue(offline is IOException)
            assertEquals(stored, repo.fleetStateRawForTest())
            assertEquals(sample, repo.current().fleet)
            val failure = requireNotNull(FleetWrites.failedReceipt.value)
            assertEquals(now, failure.serverNow)
            assertEquals(sample.receivedElapsed, failure.receivedElapsed)
            assertTrue(repo.current().monitorClock(sample.receivedElapsed, failure).expired)
            val denial = runCatching {
                repo.readFleet(profile, active, fetch = {
                    PulseService.nodesFrom(true,
                        fetchLocal = { throw PulseServiceError("denied", fleetDenied = true) },
                        fetchNodes = { raw })
                })
            }.exceptionOrNull()
            assertTrue(denial is PulseServiceError && denial.fleetDenied)
            assertNull(repo.current().fleet)
            assertNull(FleetWrites.failedReceipt.value)
            val erased = repo.fleetStateRawForTest()
            assertNull(erased.fleet)
            assertEquals(now, erased.highWater)
            val blocked = repo.quotaScope()
            assertEquals(active.authEpoch, blocked.authEpoch)
            assertFalse(repo.fleetCommitAllowed(profile, active))
            assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, fleetRaw(now + 50), active))
            var calls = 0
            val refused = runCatching {
                repo.readFleet(profile, blocked, fetch = { calls++; raw })
            }.exceptionOrNull()
            assertTrue(refused is PulseServiceError && refused.fleetDenied)
            assertEquals(0, calls)
            val partial = org.json.JSONObject(fleetRaw(now + 1)).put("local_missing", true).toString()
            assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, partial, blocked, manual = true))
            assertNull(repo.current().fleet)
            // Erasing the payload does not make the same server second new.
            for (time in listOf(now - 1, now)) {
                val replay = repo.readFleet(profile, blocked, fetch = { calls++; fleetRaw(time) }, manual = true)
                assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, replay, blocked, manual = true))
                assertEquals(erased, repo.fleetStateRawForTest())
                assertFalse(repo.fleetCommitAllowed(profile, blocked))
                assertNull(repo.current().fleet)
            }
            val fresh = repo.readFleet(profile, blocked, fetch = { calls++; fleetRaw(now + 1) }, manual = true)
            assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, fresh, blocked, manual = true))
            assertEquals(3, calls)
            assertTrue(repo.fleetCommitAllowed(profile, repo.quotaScope()))
            assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, fleetRaw(now + 90), active))
            assertEquals(now + 1, repo.current().fleet?.now)
            assertNull(repo.current().monitorClock(sample.receivedElapsed + 10, failure).failure)
        }
    }

    @Test fun restartAndSameBindingReauthorizationCannotReissueAnErasedReceipt() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val time = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
            val active = repo.quotaScope()
            assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, fleetRaw(time), active))
            val stored = repo.fleetStateRawForTest()
            val raw = requireNotNull(stored.fleet)
            val received = requireNotNull(repo.current().fleet).receivedElapsed
            assertTrue(storedFleet(raw, received - 1).cached)
            assertTrue(storedFleet(raw, received).receiptClock(received + 61_000).expired)
            // An elapsed value can also fit the new uptime after a reboot.
            val legacy = org.json.JSONObject(raw).put("_receipt_owner", "prior-process")
                .put("_received_elapsed", 1L).toString()
            assertTrue(storedFleet(legacy, 50_000L).cached)
            repo.restoreFleetStateRawForTest(stored.copy(fleet = legacy, highWater = null))
            assertFalse(repo.current().monitorClock(50_000L, null).hasReceipt)
            val denied = runCatching {
                repo.readFleet(profile, active, fetch = { throw PulseServiceError("denied", fleetDenied = true) })
            }.exceptionOrNull()
            assertTrue(denied is PulseServiceError && denied.fleetDenied)
            assertEquals(time, repo.fleetStateRawForTest().highWater)
            val other = SettingsRepository(context)
            other.authorizePhone(active.binding)
            val next = other.quotaScope()
            assertNotEquals(active.authEpoch, next.authEpoch)
            assertFalse(other.fleetCommitAllowed(profile, next))
            assertEquals(time, other.fleetStateRawForTest().highWater)
            for (server in listOf(time - 1L, time)) {
                assertEquals(FleetSaveResult.Rejected, other.saveFleet(profile, fleetRaw(server), next, manual = true))
                assertNull(other.current().fleet)
                assertNotNull(other.current().monitorClock(50_000L, null).failure)
            }
            assertEquals(FleetSaveResult.Advanced, other.saveFleet(profile, fleetRaw(time + 1L), next, manual = true))
            val current = other.current()
            assertEquals(time + 1L, current.fleet?.now)
            assertFalse(current.monitorClock(android.os.SystemClock.elapsedRealtime(), null).expired)
            assertTrue(other.fleetCommitAllowed(profile, other.quotaScope()))
        }
    }

    @Test fun deviceClickBeforeSettingsOrFeedbackCannotAdoptANewerGrant() = runBlocking {
        withFleetState { context, repo, initial, _ ->
            WidgetRefresh.clear(context, "DEVICES")
            val revision = Part.revision.value
            val original = repo.quotaScope()
            val sections = context.getSharedPreferences("sections_v3", 0)
            val key = Part.DEVICES.name
            val hadSetting = sections.contains(key)
            check(Part.DEVICES.enabled(context))
            val disabled = try {
                check(sections.edit().putBoolean(key, false).commit())
                DeviceWidgetStart.capture(context, revision)
            } finally {
                val edit = sections.edit()
                if (hadSetting) edit.putBoolean(key, true) else edit.remove(key)
                check(edit.commit())
            }
            assertTrue(Part.DEVICES.enabled(context))
            assertNull(disabled.begin(context, repo, initial, WidgetRefresh.PENDING_SECONDS))
            assertTrue(WidgetRefresh.snapshot(context, "DEVICES").isEmpty())
            val start = DeviceWidgetStart.capture(context, revision)
            repo.authorizePhone(original.binding)
            assertNotEquals(original.authEpoch, repo.quotaScope().authEpoch)
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            var calls = 0
            // The first async settings read saw the new grant, even at the same URL.
            assertEquals(FleetWidgetOutcome.CANCELED, runFleetWidgetRefresh(
                context, repo, repo.current(), revision, start = start,
                afterFeedback = { fail("stale click must not begin") },
                fetch = { calls++; fleetRaw(1000L) },
            ))
            assertEquals(attempt, WidgetRefresh.currentAttempt(context, "DEVICES"))
            for (reauthorize in listOf(false, true)) {
                WidgetRefresh.clear(context, "DEVICES")
                var saved: SettingsRepository.FleetTestState? = null
                var marker: Map<String, Any?>? = null
                val outcome = runFleetWidgetRefresh(context, repo, repo.current(), Part.revision.value,
                    afterFeedback = {
                        if (reauthorize) repo.authorizePhone(original.binding)
                        else {
                            Part.revision.value += 2
                            WidgetRefresh.invalidateDevices(context)
                        }
                        val time = maxOf(initial.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) +
                            if (reauthorize) 120L else 60L
                        val scope = repo.quotaScope()
                        assertEquals(FleetSaveResult.Advanced, repo.saveFleetWithWidgetSnapshot(
                            requireNotNull(scope.pairing), fleetRaw(time), scope, "新任务"))
                        saved = repo.fleetStateRawForTest()
                        assertTrue(WidgetRefresh.begin(context, "DEVICES", System.currentTimeMillis() / 1000,
                            dataToken = "new", explicitCompletion = true))
                        marker = WidgetRefresh.snapshot(context, "DEVICES")
                    },
                    fetch = { calls++; throw PulseServiceError("old denial", fleetDenied = true) },
                )
                assertEquals(FleetWidgetOutcome.CANCELED, outcome)
                assertEquals(saved, repo.fleetStateRawForTest())
                assertEquals(marker, WidgetRefresh.snapshot(context, "DEVICES"))
            }
            assertEquals(0, calls)
        }
    }

    @Test fun deviceClickCannotFollowRebindingOrEraseTheNewDevicesMarker() = runBlocking {
        withFleetState { context, repo, before, old ->
            val routes = ServiceProfile.routes
            val original = repo.quotaScope()
            check(routes.hub == old.url && routes.edge == "https://test.invalid/pulse-edge")
            val time = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
            assertEquals(FleetSaveResult.Advanced, repo.saveFleet(old, fleetRaw(time), original))
            var marker: Map<String, Any?>? = null
            var saved: SettingsRepository.FleetTestState? = null
            var calls = 0
            try {
                WidgetRefresh.clear(context, "DEVICES")
                val click = repo.current()
                val result = runFleetWidgetRefresh(context, repo, click, Part.revision.value,
                    afterFeedback = {
                        val oldId = WidgetRefresh.currentAttempt(context, "DEVICES")
                        ServiceProfile.install(ServiceRoutes.from("https://second.invalid/pulse"))
                        repo.authorizePhone(original.binding)
                        val next = repo.quotaScope()
                        val profile = requireNotNull(next.pairing)
                        assertNotEquals(old.url, profile.url)
                        assertNull(repo.current().fleet)
                        assertNull(repo.fleetStateRawForTest().highWater)
                        // A different server may legitimately use a lower time.
                        assertEquals(FleetSaveResult.Advanced, repo.saveFleetWithWidgetSnapshot(
                            profile, fleetRaw(1000L), next, "新设备"))
                        saved = repo.fleetStateRawForTest()
                        val now = System.currentTimeMillis() / 1000
                        assertTrue(WidgetRefresh.begin(context, "DEVICES", now,
                            dataToken = "new-device", explicitCompletion = true))
                        marker = WidgetRefresh.snapshot(context, "DEVICES")
                        // Even timeout cleanup by the old id must leave this newer marker intact.
                        assertFalse(WidgetRefresh.active(context, "DEVICES", oldId, now + 300))
                        WidgetRefresh.complete(context, "DEVICES", false, now + 300, oldId)
                        WidgetRefresh.restore(context, "DEVICES", emptyMap(), oldId)
                    },
                    fetch = { calls++; throw PulseServiceError("late denial", fleetDenied = true) },
                )
                assertEquals(FleetWidgetOutcome.CANCELED, result)
                assertEquals(0, calls)
                assertEquals(saved, repo.fleetStateRawForTest())
                assertEquals(marker, WidgetRefresh.snapshot(context, "DEVICES"))
                assertEquals(1000L, repo.current().fleet?.now)
            } finally {
                ServiceProfile.install(routes)
                repo.authorizePhone(original.binding)
                repo.desktop(before.rustEnabled, before.forceRelay, before.allowFiles,
                    old.rustdesk, old.rustdeskServer, old.rustdeskKey)
            }
        }
    }

    @Test fun inFlightDeviceDenialAndSuccessCannotTouchAnotherAuthorization() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val base = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
            for (denial in listOf(false, true)) {
                val time = if (denial) base + 1 else base
                val original = repo.quotaScope()
                var marker: Map<String, Any?>? = null
                var saved: SettingsRepository.FleetTestState? = null
                WidgetRefresh.clear(context, "DEVICES")
                val result = runFleetWidgetRefresh(context, repo, repo.current(), Part.revision.value,
                    fetch = { requested ->
                        assertEquals(profile, requested)
                        repo.authorizePhone(original.binding)
                        val next = repo.quotaScope()
                        assertNotEquals(original.authEpoch, next.authEpoch)
                        assertEquals(FleetSaveResult.Advanced,
                            repo.saveFleetWithWidgetSnapshot(profile, fleetRaw(time), next, "新授权"))
                        saved = repo.fleetStateRawForTest()
                        assertTrue(WidgetRefresh.begin(context, "DEVICES", System.currentTimeMillis() / 1000,
                            dataToken = "current", explicitCompletion = true))
                        marker = WidgetRefresh.snapshot(context, "DEVICES")
                        if (denial) throw PulseServiceError("late", fleetDenied = true)
                        fleetRaw(time + 1000L)
                    },
                )
                assertNotNull(saved)
                assertNotNull(marker)
                assertEquals(FleetWidgetOutcome.CANCELED, result)
                assertEquals(saved, repo.fleetStateRawForTest())
                assertEquals(marker, WidgetRefresh.snapshot(context, "DEVICES"))
                assertTrue(repo.fleetCommitAllowed(profile, repo.quotaScope()))
            }
        }
    }

    @Test fun deviceCardSuccessIsVisibleOnReentryEvenAfterAnOlderFailure() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val time = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
            val scope = repo.quotaScope()
            assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, fleetRaw(time), scope))
            val old = repo.current()
            val failure = runCatching { repo.readFleet(profile, scope, fetch = { throw IOException("offline") }) }
            assertTrue(failure.isFailure)
            val oldFailure = requireNotNull(FleetWrites.failedReceipt.value)
            assertTrue(old.monitorClock(android.os.SystemClock.elapsedRealtime(), oldFailure).expired)
            assertEquals(FleetSaveResult.Accepted, repo.saveFleet(profile, fleetRaw(time), scope))
            assertEquals(oldFailure, FleetWrites.failedReceipt.value)
            assertEquals(old.fleet, repo.current().fleet)
            withTimeout(15_000L) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val late = async {
                    runCatching { repo.readFleet(profile, scope, fetch = {
                        entered.complete(Unit)
                        release.await()
                        throw IOException("late")
                    }) }.exceptionOrNull()
                }
                entered.await()
                WidgetRefresh.clear(context, "DEVICES")
                assertEquals(FleetWidgetOutcome.SUCCEEDED, runFleetWidgetRefresh(
                    context, repo, old, Part.revision.value, fetch = { fleetRaw(time + 1L) },
                ))
                release.complete(Unit)
                assertTrue(late.await() is IOException)
                assertNull(FleetWrites.failedReceipt.value)
                // No page fetch. Use the same functions the list and workspace call.
                val state = SettingsRepository(context).current()
                val elapsed = android.os.SystemClock.elapsedRealtime()
                val clock = state.monitorClock(elapsed, oldFailure)
                val device = Device.SEOUL
                val row = state.monitorHost(device, clock)
                val card = widgetReadings(state, listOf(device)).single()
                assertTrue(row.live)
                assertEquals("在线", row.state)
                assertEquals(row.state, card.status)
                assertEquals(row.cpu, card.cpu)
                val at = requireNotNull(state.fleet).receivedElapsed
                assertTrue(state.monitorClock(at + 61_000, null).expired)
                assertFalse(state.monitorClock(at - 1, null).hasReceipt)
                // Reverse the order: a card fails after the page has already advanced.
                val lateWidget = runFleetWidgetRefresh(context, repo, state, Part.revision.value,
                    fetch = {
                        assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, fleetRaw(time + 2L), scope))
                        throw IOException("late widget")
                    },
                )
                assertEquals(FleetWidgetOutcome.CANCELED, lateWidget)
                assertNull(FleetWrites.failedReceipt.value)
                assertNull(WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.ok"])
                assertEquals(time + 2L, repo.current().fleet?.now)
                assertEquals("在线", widgetReadings(repo.current(), listOf(device)).single().status)
                // A completed failed click must also yield to a later page success.
                assertEquals(FleetWidgetOutcome.FAILED, runFleetWidgetRefresh(
                    context, repo, repo.current(), Part.revision.value, fetch = { throw IOException("offline") },
                ))
                assertEquals(0L, WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.ok"])
                assertEquals("缓存", widgetReadings(repo.current(), listOf(device)).single().badge)
                assertEquals(FleetSaveResult.Advanced, repo.saveFleet(profile, fleetRaw(time + 3L), scope))
                assertNull(FleetWrites.failedReceipt.value)
                assertTrue(WidgetRefresh.snapshot(context, "DEVICES").isEmpty())
                assertEquals("在线", widgetReadings(repo.current(), listOf(device)).single().status)
            }
        }
    }

    @Test fun fleetWidgetActionRejectedKeepsSnapshotUpdatedAtAndRefresh() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val target = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
            assertEquals(
                FleetSaveResult.Advanced,
                repo.saveFleet(profile, fleetRaw(target), repo.quotaScope(), Part.revision.value),
            )
            val baseline = repo.current()
            WidgetRefresh.clear(context, "DEVICES")
            val refreshBefore = WidgetRefresh.snapshot(context, "DEVICES")
            val snapshotBefore = repo.widgetSnapshot.first()
            val attemptBefore = WidgetRefresh.currentAttempt(context, "DEVICES")
            val outcome =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { fleetRaw(target - 1, target - 2) },
                )
            assertEquals(FleetWidgetOutcome.REJECTED, outcome)
            assertEquals(baseline, repo.current())
            assertEquals(baseline.fleet, repo.current().fleet)
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())
            assertEquals(snapshotBefore.updatedAt, repo.widgetSnapshot.first().updatedAt)
            assertEquals(refreshBefore, WidgetRefresh.snapshot(context, "DEVICES"))
            assertTrue(WidgetRefresh.currentAttempt(context, "DEVICES") > attemptBefore)
            assertFalse(WidgetRefresh.active(context, "DEVICES", attemptBefore))
        }
    }

    @Test fun fleetWidgetActionDisableReenableInFlightCannotCommit() = runBlocking {
        withFleetState { context, repo, baseline, _ ->
            val revision = Part.revision.value
            WidgetRefresh.clear(context, "DEVICES")
            val snapshotBefore = repo.widgetSnapshot.first()
            val attemptBefore = WidgetRefresh.currentAttempt(context, "DEVICES")
            val outcome =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = revision,
                    fetch = {
                        // A disable followed by a re-enable changes the module revision
                        // while this old request is still waiting on the network.
                        Part.revision.value = revision + 1
                        Part.revision.value = revision + 2
                        WidgetRefresh.clear(context, "DEVICES")
                        val now =
                            maxOf(baseline.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) +
                                86_400L
                        """{"now":$now,"nodes":{"seoul":{"seen":${now - 1},"cpu":10,"memory":20}}}"""
                    },
                )
            assertEquals(FleetWidgetOutcome.CANCELED, outcome)
            assertEquals(baseline, repo.current())
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())
            assertEquals(snapshotBefore.updatedAt, repo.widgetSnapshot.first().updatedAt)
            assertTrue(WidgetRefresh.currentAttempt(context, "DEVICES") > attemptBefore)
            assertFalse(WidgetRefresh.active(context, "DEVICES", attemptBefore))
            assertFalse(WidgetRefresh.active(context, "DEVICES", null))
        }
    }

    @Test fun fleetWidgetActionAcceptedLeavesSnapshotUpdatedAtAndRefresh() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val target = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
            assertEquals(
                FleetSaveResult.Advanced,
                repo.saveFleet(profile, fleetRaw(target), repo.quotaScope(), Part.revision.value),
            )
            val baseline = repo.current()
            WidgetRefresh.clear(context, "DEVICES")
            val refreshBefore = WidgetRefresh.snapshot(context, "DEVICES")
            val snapshotBefore = repo.widgetSnapshot.first()
            val attemptBefore = WidgetRefresh.currentAttempt(context, "DEVICES")
            val outcome =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { fleetRaw(target) },
                )
            assertEquals(FleetWidgetOutcome.UNCHANGED, outcome)
            assertEquals(target, repo.current().fleet?.now)
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())
            assertEquals(snapshotBefore.updatedAt, repo.widgetSnapshot.first().updatedAt)
            assertEquals(refreshBefore, WidgetRefresh.snapshot(context, "DEVICES"))
            assertTrue(WidgetRefresh.currentAttempt(context, "DEVICES") > attemptBefore)
            assertFalse(WidgetRefresh.active(context, "DEVICES", attemptBefore))
        }
    }

    @Test fun fleetWidgetActionAdvancedWritesSnapshotAndSuccessRefresh() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val target = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
            assertEquals(
                FleetSaveResult.Advanced,
                repo.saveFleet(profile, fleetRaw(target), repo.quotaScope(), Part.revision.value),
            )
            repo.saveWidgetSnapshot(
                repo.widgetSnapshot.first().copy(updatedAt = 1L, message = "旧读数", stationMessage = false)
            )
            val baseline = repo.current()
            WidgetRefresh.clear(context, "DEVICES")
            val attemptBefore = WidgetRefresh.currentAttempt(context, "DEVICES")
            val outcome =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { fleetRaw(target + 1) },
                )
            assertEquals(FleetWidgetOutcome.SUCCEEDED, outcome)
            val after = repo.current()
            assertEquals(target + 1, after.fleet?.now)
            val snapshotAfter = repo.widgetSnapshot.first()
            assertTrue(snapshotAfter.updatedAt > 1L)
            assertTrue(snapshotAfter.stationMessage)
            assertTrue(snapshotAfter.message.contains("VPS 已刷新"))
            val refreshAfter = WidgetRefresh.snapshot(context, "DEVICES")
            assertEquals(1L, refreshAfter["DEVICES.ok"])
            assertTrue(WidgetRefresh.active(context, "DEVICES", null))
            assertTrue(WidgetRefresh.currentAttempt(context, "DEVICES") > attemptBefore)
            assertFalse(WidgetRefresh.active(context, "DEVICES", attemptBefore))
        }
    }

    @Test fun fleetWidgetActionFailuresKeepSnapshotAndOnlyMarkRefreshFailure() = runBlocking {
        withFleetState { context, repo, baseline, _ ->
            WidgetRefresh.clear(context, "DEVICES")
            val snapshotBefore = repo.widgetSnapshot.first()
            val networkOutcome =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { throw java.io.IOException("synthetic network failure") },
                )
            assertEquals(FleetWidgetOutcome.FAILED, networkOutcome)
            assertEquals(baseline, repo.current())
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())
            assertEquals(snapshotBefore.updatedAt, repo.widgetSnapshot.first().updatedAt)
            assertEquals(0L, WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.ok"])

            WidgetRefresh.clear(context, "DEVICES")
            val parseOutcome =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { "not-json" },
                )
            assertEquals(FleetWidgetOutcome.FAILED, parseOutcome)
            assertEquals(baseline, repo.current())
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())
            assertEquals(snapshotBefore.updatedAt, repo.widgetSnapshot.first().updatedAt)
            assertEquals(0L, WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.ok"])
        }
    }

    @Test fun fleetWidgetActionRejectedAcceptedRestorePriorSuccessDisplay() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val target = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
            assertEquals(
                FleetSaveResult.Advanced,
                repo.saveFleet(profile, fleetRaw(target), repo.quotaScope(), Part.revision.value),
            )
            val baseline = repo.current()
            WidgetRefresh.clear(context, "DEVICES")
            val priorNow = System.currentTimeMillis() / 1000
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    priorNow,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val priorAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            WidgetRefresh.complete(context, "DEVICES", true, priorNow + 1L, priorAttempt)
            val priorSuccess = WidgetRefresh.snapshot(context, "DEVICES")
            assertEquals(1L, priorSuccess["DEVICES.ok"])
            val rejected =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { fleetRaw(target - 1L, target - 2L) },
                )
            assertEquals(FleetWidgetOutcome.REJECTED, rejected)
            assertEquals(priorSuccess, WidgetRefresh.snapshot(context, "DEVICES"))
            assertTrue(WidgetRefresh.currentAttempt(context, "DEVICES") > priorAttempt)
            val accepted =
                runFleetWidgetRefresh(
                    context = context,
                    repository = repo,
                    settings = baseline,
                    startedRevision = Part.revision.value,
                    fetch = { fleetRaw(target) },
                )
            assertEquals(FleetWidgetOutcome.UNCHANGED, accepted)
            assertEquals(priorSuccess, WidgetRefresh.snapshot(context, "DEVICES"))
            assertTrue(WidgetRefresh.currentAttempt(context, "DEVICES") > priorAttempt + 1L)
        }
    }

    @Test fun deviceSampleOtherNodeUpdateKeepsExplicitPendingUntilComplete() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val now = System.currentTimeMillis() / 1000
            val target = maxOf(before.fleet?.now ?: 0L, now) + 86_400L
            assertEquals(
                FleetSaveResult.Advanced,
                repo.saveFleet(profile, fleetRaw(target), repo.quotaScope(), Part.revision.value),
            )
            val baseline = repo.current()
            WidgetRefresh.clear(context, "DEVICES")
            val token = deviceDataToken(baseline, listOf(Device.PC))
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    now,
                    pendingSeconds = 120L,
                    dataAt = 0L,
                    dataToken = token,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            // The worker's initial list update changes another node while the
            // real PC sample is still in flight.
            assertEquals(
                FleetSaveResult.Advanced,
                repo.saveFleet(
                    profile,
                    fleetRaw(target + 1, target),
                    repo.quotaScope(),
                    Part.revision.value,
                ),
            )
            val updated = repo.current()
            assertEquals(token, deviceDataToken(updated, listOf(Device.PC)))
            assertEquals(
                RefreshPhase.REFRESHING,
                WidgetRefresh.notice(
                    context,
                    "DEVICES",
                    now + 1,
                    0L,
                    dataToken = deviceDataToken(updated, listOf(Device.PC)),
                ).phase,
            )
            assertTrue(WidgetRefresh.active(context, "DEVICES", attempt))
            assertTrue(
                pcSampleCommitAllowed(
                    context,
                    repo,
                    profile,
                    repo.quotaScope(),
                    Part.revision.value,
                    attempt,
                )
            )
            // Even an unrelated token change cannot complete an explicit action.
            assertEquals(
                RefreshPhase.REFRESHING,
                WidgetRefresh.notice(
                    context,
                    "DEVICES",
                    now + 2,
                    0L,
                    dataToken = "unrelated-fleet-token",
                ).phase,
            )
            assertTrue(WidgetRefresh.active(context, "DEVICES", attempt))
            WidgetRefresh.complete(context, "DEVICES", true, now + 3, attempt)
            assertEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(
                    context,
                    "DEVICES",
                    now + 4,
                    0L,
                    dataToken = token,
                ).phase,
            )
        }
    }

    @Test fun expiredExplicitRefreshRejectsLateOrWrongAttemptsAndNeverBecomesSuccess() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val started = 1_000L
        try {
            WidgetRefresh.clear(context, "DEVICES")
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    started,
                    pendingSeconds = 20L,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            WidgetRefresh.complete(context, "DEVICES", true, started + 5L, null)
            WidgetRefresh.complete(context, "DEVICES", true, started + 5L, attempt + 1L)
            assertEquals(0L, WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.done"])
            assertEquals(-1L, WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.ok"])
            assertFalse(WidgetRefresh.active(context, "DEVICES", null, started + 6L))
            assertFalse(WidgetRefresh.active(context, "DEVICES", attempt + 1L, started + 6L))
            assertTrue(WidgetRefresh.active(context, "DEVICES", attempt, started + 6L))

            val expiredAt = started + 20L + WidgetRefresh.FAILURE_SECONDS + 1L
            assertFalse(WidgetRefresh.active(context, "DEVICES", attempt, expiredAt))
            assertTrue(WidgetRefresh.snapshot(context, "DEVICES").isEmpty())
            assertNotEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", expiredAt, 0L).phase,
            )

            val second = started + 1_000L
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    second,
                    pendingSeconds = 20L,
                    explicitCompletion = true,
                )
            )
            val secondAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            WidgetRefresh.complete(
                context,
                "DEVICES",
                true,
                expiredAt + 1_000L,
                secondAttempt,
            )
            assertTrue(WidgetRefresh.snapshot(context, "DEVICES").isEmpty())
            assertNotEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", expiredAt + 1_001L, 0L).phase,
            )

            val third = second + 1_000L
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    third,
                    pendingSeconds = 20L,
                    explicitCompletion = true,
                )
            )
            val thirdAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            WidgetRefresh.complete(context, "DEVICES", true, third + 1L, null)
            WidgetRefresh.complete(context, "DEVICES", true, third + 1L, thirdAttempt + 1L)
            assertTrue(WidgetRefresh.active(context, "DEVICES", thirdAttempt, third + 2L))
            WidgetRefresh.complete(context, "DEVICES", true, third + 3L, thirdAttempt)
            assertEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", third + 4L, 0L).phase,
            )
        } finally {
            WidgetRefresh.clear(context, "DEVICES")
        }
    }

    @Test fun pcSampleAppFirstAttachesWidgetWaiterAndCompletesOnce() = runBlocking {
        withPcSampleState { context, profile ->
            var launches = 0
            val started =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = null,
                    requestedAtMs = 1_000_000L,
                    nowMs = 1_000_000L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, started.outcome)
            assertEquals(1, launches)
            val key = PcSampleWorker.profileKey(profile)
            assertNull(PcSampleCoordinator.current(context, key)?.waiterAttempt)

            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    1_000L,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            val attached =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = attempt,
                    requestedAtMs = 1_000_500L,
                    nowMs = 1_001_000L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.ATTACHED, attached.outcome)
            assertEquals(1, launches)
            assertEquals(attempt, PcSampleCoordinator.current(context, key)?.waiterAttempt)

            val finished =
                PcSampleCoordinator.finish(
                    context,
                    key,
                    started.sessionId,
                    true,
                    1_002_000L,
                ) { it == attempt }
            assertNotNull(finished)
            assertTrue(finished!!.resultOk)
            assertTrue(finished.waiterCompleted)
            assertEquals(1, launches)
            assertEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", 1_003L, 0L).phase,
            )
            assertFalse(WidgetRefresh.active(context, "DEVICES", null, 1_004L))
        }
    }

    @Test fun pcSampleWidgetFirstReusesRunForAppAndCompletesWaiter() = runBlocking {
        withPcSampleState { context, profile ->
            var launches = 0
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    1_000L,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            val started =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = attempt,
                    requestedAtMs = 1_000_000L,
                    nowMs = 1_000_000L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, started.outcome)
            assertEquals(1, launches)
            val key = PcSampleWorker.profileKey(profile)
            assertEquals(attempt, PcSampleCoordinator.current(context, key)?.waiterAttempt)

            val app =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = null,
                    requestedAtMs = 1_000_100L,
                    nowMs = 1_000_200L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.ALREADY_RUNNING, app.outcome)
            assertEquals(1, launches)

            val finished =
                PcSampleCoordinator.finish(
                    context,
                    key,
                    started.sessionId,
                    true,
                    1_002_000L,
                ) { it == attempt }
            assertNotNull(finished)
            assertTrue(finished!!.resultOk)
            assertTrue(finished.waiterCompleted)
            assertEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", 1_003L, 0L).phase,
            )
            assertEquals(1, launches)
        }
    }

    @Test fun pcSampleTimeoutOldTaskRetryReplacesAndIgnoresOldCompletion() = runBlocking {
        withPcSampleState { context, profile ->
            var launches = 0
            val old =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = null,
                    requestedAtMs = 1_000_000L,
                    nowMs = 1_000_000L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, old.outcome)
            assertEquals(1, launches)
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    1_000L,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            val expiredNow = 1_000_000L + PcSampleCoordinator.DEADLINE_MS + 1L
            val retry =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = attempt,
                    requestedAtMs = expiredNow - 1L,
                    nowMs = expiredNow,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, retry.outcome)
            assertNotEquals(old.sessionId, retry.sessionId)
            assertEquals(2, launches)
            val key = PcSampleWorker.profileKey(profile)
            assertNull(
                PcSampleCoordinator.finish(
                    context,
                    key,
                    old.sessionId,
                    true,
                    expiredNow + 500L,
                ) { true }
            )
            assertEquals(0L, WidgetRefresh.snapshot(context, "DEVICES")["DEVICES.done"])
            assertTrue(
                WidgetRefresh.active(
                    context,
                    "DEVICES",
                    attempt,
                    expiredNow / 1000L + 1L,
                )
            )
            val finished =
                PcSampleCoordinator.finish(
                    context,
                    key,
                    retry.sessionId,
                    true,
                    expiredNow + 1_000L,
                ) { it == attempt }
            assertNotNull(finished)
            assertTrue(finished!!.resultOk)
            assertEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", expiredNow / 1000L + 2L, 0L).phase,
            )
            assertEquals(2, launches)
        }
    }

    @Test fun pcSampleDelayedSubmitCannotReplaceNewCardAfterStopOrReauthorization() = runBlocking {
        checkPcSampleOrder(pauseBeforeSubmit = true)
    }

    @Test fun pcSampleLateEnqueueAcknowledgmentCannotReportSupersededStart() = runBlocking {
        checkPcSampleOrder(pauseBeforeSubmit = false)
    }

    private suspend fun checkPcSampleOrder(pauseBeforeSubmit: Boolean) {
        for (reauthorize in listOf(false, true)) withPcSampleState { context, profile ->
            withTimeout(15_000L) {
                val key = PcSampleWorker.profileKey(profile)
                val expectedName = PcSampleWorker.workName(key)
                val now = System.currentTimeMillis()
                val reached = CompletableDeferred<Long>()
                val release = CompletableDeferred<Unit>()
                val submissions = mutableListOf<Pair<Long, androidx.work.ExistingWorkPolicy>>()
                val scheduled = mutableMapOf<String, Long>()
                // Use the real synchronous submission path, replacing just WorkManager.
                fun submit(name: String, run: PcSampleRun): Boolean =
                    PcSampleWorker.submitWork(context, name, run) { actual, policy, _ ->
                        submissions.add(run.sessionId to policy)
                        scheduled[actual] = run.sessionId
                    } != null

                fun beginCard(): Long {
                    assertTrue(WidgetRefresh.begin(context, "DEVICES", now / 1000L,
                        pendingSeconds = 120L, explicitCompletion = true))
                    return WidgetRefresh.currentAttempt(context, "DEVICES")
                }

                val first = beginCard()
                val pending = async {
                    PcSampleWorker.enqueueOrAttach(context, profile, first, now, now,
                        enqueue = { name, run ->
                            val submitted = !pauseBeforeSubmit && submit(name, run)
                            reached.complete(run.sessionId)
                            release.await()
                            if (pauseBeforeSubmit) submit(name, run) else submitted
                        },
                    )
                }
                val oldId = reached.await()
                assertTrue(PcSampleCoordinator.owns(context, key, oldId))
                assertEquals(if (pauseBeforeSubmit) null else oldId, scheduled[expectedName])
                if (reauthorize) PcSampleWorker.onAuthorizationChanged(context)
                else PcSampleWorker.stop(context, profile)
                assertNull(PcSampleCoordinator.current(context, key))
                assertTrue(WidgetRefresh.snapshot(context, "DEVICES").isEmpty())

                val second = beginCard()
                assertNotEquals(first, second)
                val newer = PcSampleWorker.enqueueOrAttach(context, profile, second, now, now,
                    enqueue = { name, run -> submit(name, run) },
                )
                assertEquals(PcSampleEnqueueOutcome.STARTED, newer.outcome)
                assertNotEquals(oldId, newer.sessionId)
                assertEquals(newer.sessionId, scheduled[expectedName])
                val marker = WidgetRefresh.snapshot(context, "DEVICES")
                release.complete(Unit)
                val late = pending.await()
                assertEquals(PcSampleEnqueueOutcome.REJECTED, late.outcome)
                val expected = if (pauseBeforeSubmit) listOf(newer.sessionId) else listOf(oldId, newer.sessionId)
                assertEquals(expected.map { it to androidx.work.ExistingWorkPolicy.REPLACE }, submissions)
                assertEquals(mapOf(expectedName to newer.sessionId), scheduled)
                // The callback for the rejected click and a late worker completion
                // must both leave the newer waiter's marker alone.
                WidgetRefresh.complete(context, "DEVICES", false, now / 1000L, first)
                assertNull(PcSampleCoordinator.finish(context, key, oldId, true, now) { true })
                assertEquals(marker, WidgetRefresh.snapshot(context, "DEVICES"))
                assertEquals(second, PcSampleCoordinator.waiter(context, key, newer.sessionId))
                val finished = requireNotNull(PcSampleCoordinator.finish(
                    context, key, newer.sessionId, true, now + 1_000L,
                ) { it == second })
                assertTrue(finished.resultOk)
                assertTrue(finished.waiterCompleted)
                assertEquals(RefreshPhase.SUCCESS,
                    WidgetRefresh.notice(context, "DEVICES", now / 1000L + 2L, 0L).phase)
            }
        }
    }

    @Test fun pcSampleWaiterCancelledOnDisableOrAuthorizationChange() = runBlocking {
        withPcSampleState { context, profile ->
            var launches = 0
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    1_000L,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            val started =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = attempt,
                    requestedAtMs = 1_000_000L,
                    nowMs = 1_000_000L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, started.outcome)
            val key = PcSampleWorker.profileKey(profile)
            PcSampleWorker.cancelAll(context)
            assertNull(PcSampleCoordinator.current(context, key))
            assertFalse(WidgetRefresh.snapshot(context, "DEVICES").containsKey("DEVICES.pending"))
            assertNull(
                PcSampleCoordinator.finish(
                    context,
                    key,
                    started.sessionId,
                    true,
                    1_002_000L,
                ) { true }
            )
            assertNotEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", 1_003L, 0L).phase,
            )

            val other = Pairing(PhoneIdentity.HUB, "device-signature", "654321", "", "")
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    2_000L,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val otherAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            val otherStarted =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = other,
                    waiterAttempt = otherAttempt,
                    requestedAtMs = 2_000_000L,
                    nowMs = 2_000_000L,
                    enqueue = { _, _ ->
                        launches++
                        true
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, otherStarted.outcome)
            PcSampleWorker.onAuthorizationChanged(context)
            assertNull(
                PcSampleCoordinator.current(
                    context,
                    PcSampleWorker.profileKey(other),
                )
            )
            assertNull(
                PcSampleCoordinator.finish(
                    context,
                    PcSampleWorker.profileKey(other),
                    otherStarted.sessionId,
                    true,
                    2_001_000L,
                ) { true }
            )
            assertFalse(WidgetRefresh.snapshot(context, "DEVICES").containsKey("DEVICES.pending"))
            assertEquals(2, launches)
        }
    }

    @Test fun pcSampleEnqueueFailureAndStalePendingNoteNeverLookSuccessful() = runBlocking {
        withPcSampleState { context, profile ->
            assertTrue(
                WidgetRefresh.begin(
                    context,
                    "DEVICES",
                    1_000L,
                    pendingSeconds = 120L,
                    explicitCompletion = true,
                )
            )
            val attempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            val failed =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = attempt,
                    requestedAtMs = 1_000_000L,
                    nowMs = 1_000_000L,
                    enqueue = { _, _ -> false },
                )
            assertEquals(PcSampleEnqueueOutcome.FAILED, failed.outcome)
            assertNull(
                PcSampleCoordinator.current(
                    context,
                    PcSampleWorker.profileKey(profile),
                )
            )
            WidgetRefresh.complete(
                context,
                "DEVICES",
                sampleRefreshOk(true, false),
                1_001L,
                attempt,
            )
            assertNotEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(context, "DEVICES", 1_002L, 0L).phase,
            )

            val withPending = SettingsState(pairing = profile, sampleNote = PC_SAMPLE_PENDING)
            assertEquals("", pcSampleNote(context, withPending, 1_000_000L))
            val started =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = null,
                    requestedAtMs = 1_000_000L,
                    nowMs = 1_000_000L,
                    enqueue = { _, _ -> true },
                )
            assertEquals(PcSampleEnqueueOutcome.STARTED, started.outcome)
            assertEquals(PC_SAMPLE_PENDING, pcSampleNote(context, withPending, 1_000_001L))
            assertEquals(
                "",
                pcSampleNote(
                    context,
                    withPending,
                    1_000_000L + PcSampleCoordinator.DEADLINE_MS + 1L,
                ),
            )
        }
    }

    @Test fun pcSampleFinishSeesWaiterAttachedAfterBaseCheck() = runBlocking {
        withFleetState { context, repo, _, profile ->
            PcSampleWorker.cancelAll(context)
            WidgetRefresh.clear(context, "DEVICES")
            try {
                val scope = repo.quotaScope()
                val revision = Part.revision.value
                var launches = 0
                val nowMs = System.currentTimeMillis()
                val started =
                    PcSampleWorker.enqueueOrAttach(
                        context = context,
                        profile = profile,
                        waiterAttempt = null,
                        requestedAtMs = nowMs,
                        nowMs = nowMs,
                        enqueue = { _, _ ->
                            launches++
                            true
                        },
                    )
                assertEquals(PcSampleEnqueueOutcome.STARTED, started.outcome)
                var attachAttempt = 0L
                val finished =
                    finishTrackedPcSample(
                        context = context,
                        repository = repo,
                        profile = profile,
                        scope = scope,
                        inputProfileKey = PcSampleWorker.profileKey(profile),
                        sessionId = started.sessionId,
                        requestRevision = revision,
                        requestAttempt = null,
                        ok = true,
                        beforeFinish = {
                            val attachNow = System.currentTimeMillis()
                            assertTrue(
                                WidgetRefresh.begin(
                                    context,
                                    "DEVICES",
                                    attachNow / 1000L,
                                    pendingSeconds = 120L,
                                    explicitCompletion = true,
                                )
                            )
                            attachAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
                            val attached =
                                PcSampleWorker.enqueueOrAttach(
                                    context = context,
                                    profile = profile,
                                    waiterAttempt = attachAttempt,
                                    requestedAtMs = attachNow,
                                    nowMs = attachNow,
                                    enqueue = { _, _ ->
                                        throw AssertionError("attached waiter must not enqueue")
                                    },
                                )
                            assertEquals(PcSampleEnqueueOutcome.ATTACHED, attached.outcome)
                        },
                    )
                assertNotNull(finished)
                assertTrue(finished!!.resultOk)
                assertTrue(finished.waiterCompleted)
                assertEquals(1, launches)
                assertEquals(
                    RefreshPhase.SUCCESS,
                    WidgetRefresh.notice(
                        context,
                        "DEVICES",
                        System.currentTimeMillis() / 1000L + 1L,
                        0L,
                    ).phase,
                )
            } finally {
                PcSampleWorker.cancelAll(context)
                WidgetRefresh.clear(context, "DEVICES")
            }
        }
    }

    @Test fun pcSampleAbortAfterConcurrentAttachClearsWaiter() = runBlocking {
        withPcSampleState { context, profile ->
            var launches = 0
            var attachedAttempt = 0L
            val nowMs = System.currentTimeMillis()
            val result =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = null,
                    requestedAtMs = nowMs,
                    nowMs = nowMs,
                    enqueue = { _, _ ->
                        launches++
                        val attachNow = System.currentTimeMillis()
                        assertTrue(
                            WidgetRefresh.begin(
                                context,
                                "DEVICES",
                                attachNow / 1000L,
                                pendingSeconds = 120L,
                                explicitCompletion = true,
                            )
                        )
                        attachedAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
                        val attached =
                            PcSampleWorker.enqueueOrAttach(
                                context = context,
                                profile = profile,
                                waiterAttempt = attachedAttempt,
                                requestedAtMs = attachNow,
                                nowMs = attachNow,
                                enqueue = { _, _ ->
                                    throw AssertionError("attached waiter must not enqueue")
                                },
                            )
                        assertEquals(PcSampleEnqueueOutcome.ATTACHED, attached.outcome)
                        false
                    },
                )
            assertEquals(PcSampleEnqueueOutcome.FAILED, result.outcome)
            assertEquals(1, launches)
            assertNull(
                PcSampleCoordinator.current(
                    context,
                    PcSampleWorker.profileKey(profile),
                )
            )
            assertFalse(WidgetRefresh.snapshot(context, "DEVICES").containsKey("DEVICES.pending"))
            assertFalse(WidgetRefresh.active(context, "DEVICES", attachedAttempt))
            assertNotEquals(
                RefreshPhase.SUCCESS,
                WidgetRefresh.notice(
                    context,
                    "DEVICES",
                    System.currentTimeMillis() / 1000L + 1L,
                    0L,
                ).phase,
            )
        }
    }

    @Test fun pcSampleWorkNameIsSinglePrefixedAcrossSubmitQueryAndCancel() = runBlocking {
        withPcSampleState { context, _ ->
            val app = context.applicationContext
            val wm = androidx.work.WorkManager.getInstance(app)
            val currentKey =
                SettingsRepository(app).current().pairing?.let {
                    PcSampleWorker.profileKey(it)
                }
            fun choose(suffixes: List<String>): Pairing =
                suffixes
                    .asSequence()
                    .map { Pairing(PhoneIdentity.HUB, "device-signature", it, "", "") }
                    .first { PcSampleWorker.profileKey(it) != currentKey }
            fun active(infos: List<androidx.work.WorkInfo>): Boolean =
                infos.any {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                        it.state == androidx.work.WorkInfo.State.RUNNING ||
                        it.state == androidx.work.WorkInfo.State.BLOCKED
                }

            val profile = choose(listOf("111111", "222222"))
            val key = PcSampleWorker.profileKey(profile)
            val name = PcSampleWorker.workName(key)
            assertEquals("pc-sample-$key", name)
            assertFalse(name.startsWith("pc-sample-pc-sample-"))
            val before =
                wm.getWorkInfosForUniqueWork(name)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS)
                    .map { it.id }
                    .toSet()
            val now = System.currentTimeMillis()
            val submitted =
                PcSampleWorker.enqueueOrAttach(
                    context = context,
                    profile = profile,
                    waiterAttempt = null,
                    requestedAtMs = now,
                    nowMs = now,
                )
            assertTrue(
                submitted.outcome == PcSampleEnqueueOutcome.STARTED ||
                    submitted.outcome == PcSampleEnqueueOutcome.COMPLETED,
            )
            val after =
                wm.getWorkInfosForUniqueWork(name)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS)
            val submittedIds = after.map { it.id }.toSet() - before
            assertTrue("default enqueue must submit under $name", submittedIds.isNotEmpty())
            PcSampleWorker.stop(context, profile)
            assertNull(PcSampleCoordinator.current(context, key))
            var running = true
            for (i in 0 until 60) {
                val infos =
                    wm.getWorkInfosForUniqueWork(name)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS)
                running = active(infos.filter { it.id in submittedIds })
                if (!running) break
                kotlinx.coroutines.delay(50)
            }
            assertFalse("stop must cancel same work name $name", running)

            val compatProfile = choose(listOf("333333", "444444"))
            val compatKey = PcSampleWorker.profileKey(compatProfile)
            val compatName = PcSampleWorker.workName(compatKey)
            assertEquals("pc-sample-$compatKey", compatName)
            assertFalse(compatName.startsWith("pc-sample-pc-sample-"))
            val compatBefore =
                wm.getWorkInfosForUniqueWork(compatName)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS)
                    .map { it.id }
                    .toSet()
            val compat = PcSampleWorker.enqueue(context, compatProfile)
            assertEquals(PcSampleEnqueueOutcome.STARTED, compat.outcome)
            var compatSubmitted = false
            for (i in 0 until 60) {
                val infos =
                    wm.getWorkInfosForUniqueWork(compatName)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS)
                if (infos.any { it.id !in compatBefore }) {
                    compatSubmitted = true
                    break
                }
                kotlinx.coroutines.delay(50)
            }
            assertTrue("compat enqueue must submit under $compatName", compatSubmitted)
            PcSampleWorker.cancelAll(context)
            assertNull(PcSampleCoordinator.current(context, compatKey))
            var compatRunning = true
            for (i in 0 until 60) {
                val infos =
                    wm.getWorkInfosForUniqueWork(compatName)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS)
                compatRunning = active(infos.filter { it.id !in compatBefore })
                if (!compatRunning) break
                kotlinx.coroutines.delay(50)
            }
            assertFalse("cancelAll must cancel same work name $compatName", compatRunning)
        }
    }

    @Test fun oldDenialAfterRestartCannotPauseNewFleet() = runBlocking {
        withFleetState { context, repo, baseline, profile ->
            withTimeout(15_000L) {
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val stale = async {
                    runFleetRefreshWorker(
                        context, repo,
                        fetch = {
                            started.complete(Unit)
                            release.await()
                            throw PulseServiceError("old denial", fleetDenied = true)
                        },
                        updateWidget = { fail("old task must not redraw") },
                    )
                }
                started.await()
                Part.revision.value += 2
                val other = SettingsRepository(context)
                val scope = other.quotaScope()
                val time = maxOf(baseline.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
                assertEquals(FleetSaveResult.Advanced,
                    other.saveFleetWithWidgetSnapshot(profile, fleetRaw(time), scope, "新快照"))
                val fresh = other.fleetStateRawForTest()
                release.complete(Unit)
                assertEquals(FleetWorkerOutcome.SKIPPED, stale.await())
                assertEquals(fresh, other.fleetStateRawForTest())
                assertTrue(other.fleetCommitAllowed(profile, scope))
                assertEquals(fleetRaw(time), other.readFleet(profile, scope, fetch = { fleetRaw(time) }))
            }
        }
    }

    @Test fun denialWhileEffectsWaitSuppressesTrendAndWarningEvenAfterManualRecovery() = runBlocking {
        withFleetState { context, repo, baseline, profile ->
            withTimeout(15_000L) {
                val queued = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val writes = mutableListOf<String>()
                val effects = FleetEffects(
                    beforeCommit = { queued.complete(Unit); release.await() },
                    trend = { _, _, _ -> writes.add("late trend") },
                    alerts = { _, _, _ -> writes.add("late warning") },
                )
                val time = maxOf(baseline.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 60L
                val scope = repo.quotaScope()
                val save = async { repo.saveFleet(profile, fleetRaw(time), scope, effects = effects) }
                queued.await()
                val other = SettingsRepository(context)
                val denied = runCatching {
                    other.readFleet(profile, scope, fetch = {
                        throw PulseServiceError("synthetic denial", fleetDenied = true)
                    })
                }.exceptionOrNull()
                assertTrue(denied is PulseServiceError && denied.fleetDenied)
                assertNull(repo.current().fleet)
                val blocked = other.quotaScope()
                assertFalse(other.fleetCommitAllowed(profile, blocked))
                val recovery = FleetEffects(
                    trend = { _, _, _ ->
                        assertNotSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                        writes.add("current trend")
                    },
                    alerts = { _, _, _ -> writes.add("current warning") },
                )
                // An identical replay must not restore the payload or release any effects.
                assertEquals(FleetSaveResult.Rejected,
                    other.saveFleet(profile, fleetRaw(time), blocked, manual = true, effects = recovery))
                assertTrue(writes.isEmpty())
                assertNull(other.current().fleet)
                assertEquals(FleetSaveResult.Advanced,
                    other.saveFleet(profile, fleetRaw(time + 1), blocked, manual = true, effects = recovery))
                release.complete(Unit)
                assertEquals(FleetSaveResult.Rejected, save.await())
                assertEquals(listOf("current trend", "current warning"), writes)
                assertTrue(repo.fleetCommitAllowed(profile, repo.quotaScope()))
            }
        }
    }

    @Test fun fleetRefreshWorkerRevisionScopeSwitchCannotWrite() = runBlocking {
        withFleetState { context, repo, before, profile ->
            val baseline = before
            val snapshotBefore = repo.widgetSnapshot.first()
            val revision = Part.revision.value
            val target = maxOf(baseline.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
            var updated = false
            val outcome =
                runFleetRefreshWorker(
                    context = context,
                    repo = repo,
                    hookBetweenRevisionAndScope = {
                        // Disable and re-enable between the worker's revision and
                        // scope captures, as in the residual race window.
                        Part.revision.value = revision + 1
                        Part.revision.value = revision + 2
                    },
                    fetch = { fleetRaw(target) },
                    updateWidget = { updated = true },
                )
            assertEquals(FleetWorkerOutcome.SKIPPED, outcome)
            assertFalse(updated)
            assertEquals(baseline, repo.current())
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())

            var calls = 0
            val rejected = runFleetRefreshWorker(
                context, repo,
                hookBetweenRevisionAndScope = {
                    Part.revision.value += 2
                    val fresh = repo.quotaScope()
                    // Even a scope acquired after the switch cannot license an old job.
                    val error = runCatching {
                        repo.readFleet(profile, fresh, fetch = {
                            calls++
                            throw PulseServiceError("denied", fleetDenied = true)
                        }, startedRevision = revision)
                    }.exceptionOrNull()
                    assertTrue(error is IllegalStateException)
                },
                fetch = { calls++; throw PulseServiceError("denied", fleetDenied = true) },
                updateWidget = { updated = true },
            )
            assertEquals(FleetWorkerOutcome.SKIPPED, rejected)
            assertEquals(0, calls)
            assertFalse(updated)
            assertEquals(baseline, repo.current())
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())

            // Even if current revision equals the explicit revision passed to
            // saveFleet, it must never override an older scope.moduleRevision.
            val currentRevision = Part.revision.value
            val oldScope = repo.quotaScope().copy(moduleRevision = revision)
            assertEquals(
                FleetSaveResult.Rejected,
                repo.saveFleet(profile, fleetRaw(target), oldScope, currentRevision),
            )
            assertEquals(
                FleetSaveResult.Rejected,
                repo.saveFleetWithWidgetSnapshot(
                    profile,
                    fleetRaw(target),
                    oldScope,
                    "不应写入",
                    currentRevision,
                ),
            )
            assertFalse(repo.fleetCommitAllowed(profile, oldScope, currentRevision, null))
            assertEquals(baseline, repo.current())
            assertEquals(snapshotBefore, repo.widgetSnapshot.first())
        }
    }

    @Test fun fleetCommitRejectsOldRevisionAndAttemptAfterDisableReenable() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        val profile = requireNotNull(before.pairing)
        val scope = repo.quotaScope()
        val widgetBefore = repo.widgetSnapshot.first()
        val revisionBefore = Part.revision.value
        WidgetRefresh.clear(context, "DEVICES")
        val now = System.currentTimeMillis() / 1000
        assertTrue(WidgetRefresh.begin(context, "DEVICES", now, dataToken = "synthetic"))
        val attemptBefore = WidgetRefresh.currentAttempt(context, "DEVICES")
        try {
            // Same invalidation Part.change applies when disabling and then re-enabling
            // the device module, and the guards PcSampleWorker/RemoteWidgetActions pass to
            // the repository: revision advances and the pending refresh is cleared.
            Part.revision.value = revisionBefore + 1
            Part.revision.value = revisionBefore + 2
            WidgetRefresh.clear(context, "DEVICES")
            val future = maxOf(before.fleet?.now ?: 0L, now) + 86_400L
            val raw =
                """{"now":$future,"nodes":{"seoul":{"seen":${future - 1},"cpu":10,"memory":20}}}"""
            assertEquals(
                FleetSaveResult.Rejected,
                repo.saveFleet(profile, raw, scope, revisionBefore, attemptBefore),
            )
            assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, raw, scope))
            assertFalse(
                repo.fleetCommitAllowed(profile, scope, revisionBefore, attemptBefore)
            )
            assertFalse(repo.fleetCommitAllowed(profile, scope))
            assertFalse(
                pcSampleCommitAllowed(context, repo, profile, scope, revisionBefore, attemptBefore)
            )
            assertFalse(
                repo.saveFleetWidgetSnapshot(
                    profile,
                    scope,
                    widgetBefore.copy(message = "旧请求"),
                    revisionBefore,
                    attemptBefore,
                )
            )
            assertFalse(
                repo.sampleNote(profile, "旧请求", scope, revisionBefore, attemptBefore)
            )
            assertFalse(
                repo.saveFleetWidgetSnapshot(
                    profile,
                    scope,
                    widgetBefore.copy(message = "旧 scope"),
                )
            )
            assertFalse(repo.sampleNote(profile, "旧 scope", scope))
            assertEquals(before.fleet, repo.current().fleet)
            assertEquals(widgetBefore, repo.widgetSnapshot.first())
            assertEquals(before.sampleNote, repo.current().sampleNote)
        } finally {
            WidgetRefresh.clear(context, "DEVICES")
            Part.revision.value = revisionBefore
        }
    }

    @Test fun fleetStaleAuthorizationScopeRejectedWithoutWrites() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        val profile = requireNotNull(before.pairing)
        val scope = repo.quotaScope()
        val staleScope = scope.copy(authEpoch = scope.authEpoch + 1L)
        val revision = Part.revision.value
        val widgetBefore = repo.widgetSnapshot.first()
        val now = maxOf(before.fleet?.now ?: 0L, System.currentTimeMillis() / 1000) + 86_400L
        val raw = """{"now":$now,"nodes":{"seoul":{"seen":${now - 1},"cpu":10,"memory":20}}}"""
        assertFalse(repo.bindingCommitAllowed(profile, staleScope))
        assertFalse(repo.fleetCommitAllowed(profile, staleScope, revision, null))
        assertFalse(pcSampleCommitAllowed(context, repo, profile, staleScope, revision, null))
        assertEquals(FleetSaveResult.Rejected, repo.saveFleet(profile, raw, staleScope, revision))
        assertFalse(
            repo.saveFleetWidgetSnapshot(
                profile,
                staleScope,
                widgetBefore.copy(message = "旧授权"),
                revision,
            )
        )
        assertFalse(repo.sampleNote(profile, "旧授权", staleScope, revision))
        assertEquals(before.fleet, repo.current().fleet)
        assertEquals(widgetBefore, repo.widgetSnapshot.first())
        assertEquals(before.sampleNote, repo.current().sampleNote)
    }

    @Test fun deviceFacesRenderActionHeaderCompactAt250x110WithoutOverlap() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis() / 1000
        val devices =
            listOf(
                Device("LINUX", "Linux 主机", "Linux", "linux"),
                Device("WINDOWS", "Windows 主机", "Windows", "windows"),
                Device("SEOUL", "服务器", "服务器", "seoul"),
                Device("STUDIO", "工作室", "工作室", "studio"),
                Device("LIBRARY", "音乐库", "音乐库", "library"),
                Device("LIVING", "客厅", "客厅", "living"),
            )
        val rows =
            devices.mapIndexed { i, d ->
                DeviceReading(
                    d,
                    13.0 + i * 7,
                    31.0 + i * 9,
                    now - i,
                    listOf(12f, 19f, 9f, 24f, 15f, 20f),
                    29.0 + i * 5,
                )
            }
        fun signature(b: Bitmap): Long {
            var hash = 1125899906842597L
            val stepX = (b.width / 17).coerceAtLeast(1)
            val stepY = (b.height / 11).coerceAtLeast(1)
            var y = 0
            while (y < b.height) {
                var x = 0
                while (x < b.width) {
                    hash = 31 * hash + b.getPixel(x, y)
                    x += stepX
                }
                y += stepY
            }
            return hash
        }
        for ((scale, count) in listOf(1f to 3, 1f to 6, 1.3f to 6, 1.7f to 3, 1.7f to 6)) {
            val cfg = Configuration(base.resources.configuration).apply { fontScale = scale }
            val context = base.createConfigurationContext(cfg)
            val selected = rows.take(count)
            val signatures = mutableSetOf<Long>()
            for (face in Face.entries) {
                val bmp =
                    WidgetPlate.render(
                        context,
                        face,
                        selected,
                        250f,
                        110f,
                        now = now,
                        style = PlateStyle(showArt = false),
                        budget = 620_000,
                        actionHeader = true,
                    )
                assertTrue(bmp.width > 0 && bmp.height > 0)
                assertEquals(
                    (250.0 / 110.0),
                    bmp.width.toDouble() / bmp.height.toDouble(),
                    .04,
                )
                val sx = bmp.width / 250f
                val sy = bmp.height / 110f
                fun px(xDp: Float, yDp: Float): Int =
                    bmp.getPixel((xDp * sx).roundToInt(), (yDp * sy).roundToInt())
                val bg = face.bg.toArgb()
                // Touch targets end at 48dp; content starts below, so the 44..48dp gap stays background.
                for (x in listOf(70f, 125f, 180f)) {
                    for (y in listOf(45.5f, 46.5f)) {
                        assertTrue(
                            "gap painted face=$face scale=$scale count=$count y=$y",
                            px(x, y) == bg,
                        )
                    }
                }
                assertTrue("edit control missing face=$face scale=$scale", px(28f, 38f) != bg)
                assertTrue("refresh control missing face=$face scale=$scale", px(222f, 38f) != bg)
                var nonBackground = 0
                for (x in 20..230 step 10) {
                    for (y in 52..100 step 6) {
                        if (px(x.toFloat(), y.toFloat()) != bg) nonBackground++
                    }
                }
                assertTrue("content missing face=$face scale=$scale count=$count", nonBackground > 10)
                if (count == 3) signatures += signature(bmp)
                bmp.recycle()
            }
            if (count == 3) assertEquals("faces must remain distinct at $scale", 6, signatures.size)
        }
        val customCfg = Configuration(base.resources.configuration).apply { fontScale = 1.7f }
        val customContext = base.createConfigurationContext(customCfg)
        val failed = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now)
        val maxTimeWidth = 88f
        assertTrue(
            deviceActionTitleEnd(250f, maxTimeWidth, false) <=
                deviceActionTimeLeft(250f, maxTimeWidth) - 6f + .01f,
        )
        for (face in Face.entries) {
            val bmp =
                WidgetPlate.render(
                    customContext,
                    face,
                    rows.take(6),
                    250f,
                    110f,
                    now = now,
                    style = PlateStyle(caption = "海岸电台超长自定义名称", showArt = false),
                    budget = 620_000,
                    notice = failed,
                    actionHeader = true,
                )
            assertTrue(bmp.width > 0 && bmp.height > 0)
            val sx = bmp.width / 250f
            val sy = bmp.height / 110f
            assertTrue(
                "custom header gap painted face=$face",
                bmp.getPixel((125f * sx).roundToInt(), (46f * sy).roundToInt()) == face.bg.toArgb(),
            )
            bmp.recycle()
        }
    }

    @Test fun opsWidgetLayoutsRenderFailureCapacityAndBackupReadably() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dm = context.resources.displayMetrics
        val full =
            "巡检正常  ·  原因 磁盘空间  ·  服务器 4 / 4 正常  ·  NAS 容量 剩余 42%  ·  " +
                "活动事件 1  ·  备份失败 2 · 待传 1  ·  空书库 1 项无归档"
        val compactState = opsWidgetCompactState(true, false, RefreshPhase.FAILED, "巡检正常")
        val compact =
            RemoteViews(context.packageName, R.layout.ops_widget_compact).apply {
                setTextViewText(R.id.ops_widget_state, compactState)
                setViewVisibility(R.id.ops_widget_title, View.GONE)
                setViewVisibility(R.id.ops_widget_detail, View.GONE)
                setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
            }
        val compactRoot = compact.apply(context, FrameLayout(context))
        compactRoot.measure(
            View.MeasureSpec.makeMeasureSpec((140f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((70f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
        )
        compactRoot.layout(0, 0, compactRoot.measuredWidth, compactRoot.measuredHeight)
        val state = compactRoot.findViewById<TextView>(R.id.ops_widget_state)
        val refresh = compactRoot.findViewById<TextView>(R.id.ops_widget_refresh)
        assertEquals(View.VISIBLE, state.visibility)
        assertEquals(compactState, state.text.toString())
        assertTrue(state.text.toString().contains("刷新失败"))
        assertTrue(state.text.toString().contains("巡检正常"))
        assertTrue(state.width > 0 && state.height > 0)
        assertTrue(state.lineCount in 2..3)
        for (line in 0 until state.lineCount) {
            assertEquals(0, state.layout.getEllipsisCount(line))
        }
        assertEquals(View.VISIBLE, refresh.visibility)
        val dp48 = (48f * dm.density).roundToInt()
        assertTrue(refresh.width >= dp48 - 1)
        assertTrue(refresh.height >= dp48 - 1)

        val standard = opsWidgetDetailText(full, OPS_WIDGET_STANDARD)
        val standardRoot =
            RemoteViews(context.packageName, R.layout.ops_widget).apply {
                setTextViewText(R.id.ops_widget_title, "巡检与备份")
                setTextViewText(R.id.ops_widget_state, "巡检正常")
                setTextViewText(R.id.ops_widget_detail, standard)
                setViewVisibility(R.id.ops_widget_title, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_detail, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
            }.apply(context, FrameLayout(context))
        standardRoot.measure(
            View.MeasureSpec.makeMeasureSpec((180f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((90f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
        )
        standardRoot.layout(0, 0, standardRoot.measuredWidth, standardRoot.measuredHeight)
        val standardDetail = standardRoot.findViewById<TextView>(R.id.ops_widget_detail)
        assertEquals(View.VISIBLE, standardDetail.visibility)
        assertTrue(standardDetail.text.toString().contains("NAS 容量 剩余 42%"))
        assertTrue(standardDetail.text.toString().contains("备份失败 2"))
        assertTrue(standardDetail.width > 0 && standardDetail.height > 0)
        assertTrue(standardDetail.lineCount in 1..2)
        assertEquals(0, standardDetail.layout.getEllipsisCount(standardDetail.lineCount - 1))

        val largeRoot =
            RemoteViews(context.packageName, R.layout.ops_widget_large).apply {
                setTextViewText(R.id.ops_widget_title, "巡检与备份")
                setTextViewText(R.id.ops_widget_state, "巡检正常")
                setTextViewText(R.id.ops_widget_detail, opsWidgetDetailText(full, OPS_WIDGET_LARGE))
                setViewVisibility(R.id.ops_widget_title, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_detail, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
            }.apply(context, FrameLayout(context))
        largeRoot.measure(
            View.MeasureSpec.makeMeasureSpec((320f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((140f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
        )
        largeRoot.layout(0, 0, largeRoot.measuredWidth, largeRoot.measuredHeight)
        val largeDetail = largeRoot.findViewById<TextView>(R.id.ops_widget_detail)
        assertEquals(View.VISIBLE, largeDetail.visibility)
        assertTrue(largeDetail.text.toString().contains("NAS 容量 剩余 42%"))
        assertTrue(largeDetail.text.toString().contains("备份失败 2"))
        assertTrue(largeDetail.text.toString().contains("空书库 1 项无归档"))
        assertTrue(largeDetail.width > 0 && largeDetail.height > 0)
        assertTrue(largeDetail.lineCount in 1..6)
        assertEquals(0, largeDetail.layout.getEllipsisCount(largeDetail.lineCount - 1))
    }

    @Test fun dataPanelsKeepMeasuredTextInsideSlotsAtLargeFont() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val cfg = Configuration(base.resources.configuration).apply { fontScale = 1.7f }
        val c = base.createConfigurationContext(cfg)
        val scale = WidgetSizing.textScale(1.7f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun textHeight(text: String, baseSize: Float, bold: Boolean): Float {
            paint.typeface =
                Typeface.create(
                    if (bold) "sans-serif" else "sans-serif-medium",
                    if (bold) Typeface.BOLD else Typeface.NORMAL,
                )
            paint.textSize = baseSize.coerceAtLeast(6f) * scale
            val fm = paint.fontMetrics
            return fm.descent - fm.ascent
        }
        fun fits(label: String, text: String, size: Float, band: Float, bold: Boolean = true): Float {
            val height = textHeight(text, size, bold)
            assertTrue("$label text=$text height=$height band=$band", height <= band + .75f)
            return height
        }
        fun drawn(bitmap: Bitmap) {
            assertTrue(bitmap.width > 0 && bitmap.height > 0)
            val colors = mutableSetOf<Int>()
            val x0 = bitmap.width * 12 / 100
            val x1 = (bitmap.width * 88 / 100).coerceAtLeast(x0 + 1)
            val y0 = bitmap.height * 12 / 100
            val y1 = (bitmap.height * 88 / 100).coerceAtLeast(y0 + 1)
            val stepX = maxOf(1, (x1 - x0) / 96)
            val stepY = maxOf(1, (y1 - y0) / 64)
            for (y in y0 until y1 step stepY) {
                for (x in x0 until x1 step stepX) {
                    colors += bitmap.getPixel(x, y)
                }
            }
            assertTrue(
                "rendered bitmap must contain a panel and text (colors=${colors.size})",
                colors.size >= 3,
            )
            bitmap.recycle()
        }
        val now = System.currentTimeMillis() / 1000

        val ownedNode =
            OwnedNode("coast", "海岸一号", now, "", 3_500_000_000L, 15_500_000_000L)
        val ownedFace =
            OwnedFace(
                listOf(ownedNode, ownedNode.copy(id = "wood", label = "林间二号")),
                now,
                failed = true,
            )
        for ((width, height) in listOf(176f to 88f, 242f to 110f)) {
            for (index in 0..1) {
                val slot = ownedSlotGeometry(height, index, scale, compact = true)
                val titleH = fits("owned title", "海岸一号", slot.titleSize, slot.band)
                val totalH = fits("owned total", "19.0 GiB", slot.totalSize, slot.band)
                val subH = fits("owned sub", "刷新失败", slot.subSize, slot.band)
                assertTrue(slot.titleY + maxOf(titleH, totalH) / 2f <= slot.subY - subH / 2f + .1f)
                assertTrue(slot.titleY - slot.band / 2f >= slot.slotTop - .01f)
                assertTrue(slot.subY + slot.band / 2f <= slot.slotBottom + .01f)
            }
            drawn(
                Board.render(c, width, height, 420_000, notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now)) {
                    owned(ownedFace)
                },
            )
        }

        val rss =
            Glimpse(
                title = "FreshRSS",
                note = "订阅源不可用",
                at = now,
                a = 12,
                b = 0,
                c = 24,
                d = 3,
                values = listOf(9, 7, 4),
                labels = listOf("科技", "阅读", "视频"),
                ready = 2,
                services = 3,
            )
        for ((width, height) in listOf(250f to 110f, 320f to 220f)) {
            val bands =
                shelfBands(height, scale, 13f, minOf(38f, height * .264f), 11.6f)
            val headerH = fits("rss header", "FreshRSS", bands.headerSize, bands.headerBand)
            val mainH = fits("rss main", "12", bands.mainSize, bands.mainBand)
            val statsH =
                fits("rss stats", "订阅源不可用 · 上次数据", bands.statsSize, bands.statsBand, false)
            assertTrue(bands.headerY + headerH / 2f <= bands.mainY - mainH / 2f - .5f)
            assertTrue(bands.mainY + mainH / 2f <= bands.statsY - statsH / 2f - .5f)
            val side = shelfSidePlan(3, bands.mainBand, scale)
            if (height >= 200f) assertEquals(3, side.rows) else assertTrue(side.rows in 1..2)
            if (side.rows > 0) {
                val sideH = fits("rss side", "科技", side.fontSize, side.band, false)
                assertTrue(sideH <= side.band + .75f)
                assertTrue(side.band * side.rows + side.gap * (side.rows - 1) <= bands.mainBand + .1f)
            }
            drawn(
                Board.render(
                    c, width, height, 620_000,
                    notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now),
                ) { shelf(Part.RSS, rss) },
            )
        }

        val music = Glimpse(title = "潮汐信笺", at = now, d = 1)
        val musicBands = shelfBands(72f, scale, 12.5f, minOf(22f, 72f * .18f), 11.5f)
        val musicHeaderH = fits("music header", "音乐", musicBands.headerSize, musicBands.headerBand)
        val musicMainH = fits("music main", "0 首", musicBands.mainSize, musicBands.mainBand)
        val musicStatsH = fits("music stats", "失败 1", musicBands.statsSize, musicBands.statsBand, false)
        assertTrue(musicBands.headerY + musicHeaderH / 2f <= musicBands.mainY - musicMainH / 2f - .5f)
        assertTrue(musicBands.mainY + musicMainH / 2f <= musicBands.statsY - musicStatsH / 2f - .5f)
        drawn(
            Board.render(c, 120f, 72f, 420_000, notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now)) {
                shelf(Part.MUSIC, music)
            },
        )

        val traffic =
            TrafficSummary(
                label = "海岸节点",
                left = "12.5 GiB",
                fraction = .62f,
                expires = now + 2 * 86400,
                quota = "100 GiB",
                at = now,
                failed = true,
                id = "coast",
            )
        val trafficGlimpse = Glimpse(traffic = listOf(traffic))
        for ((width, height, area) in listOf(Triple(320f, 160f, 160f), Triple(250f, 110f, 110f))) {
            val bands = trafficBands(area, scale)
            val headerH = fits("traffic header", "节点", bands.headerSize, bands.headerBand)
            val mainH = fits("traffic main", "12.5 GiB", bands.mainSize, bands.mainBand)
            val dueH = fits("traffic due", "剩余 2 天", bands.dueSize, bands.dueBand)
            if (bands.showMeta) {
                val metaH = fits("traffic meta", "上次记录", bands.metaSize, bands.metaBand, false)
                assertTrue(bands.headerY + headerH / 2f <= bands.metaY - metaH / 2f - .25f)
                assertTrue(bands.metaY + metaH / 2f <= bands.mainY - mainH / 2f - .5f)
            } else {
                assertTrue(bands.headerY + headerH / 2f <= bands.mainY - mainH / 2f - .5f)
            }
            assertTrue(bands.mainY + mainH / 2f <= bands.dueY - dueH / 2f - .5f)
            for (phase in listOf(RefreshPhase.REFRESHING, RefreshPhase.STALE)) {
                drawn(
                    Board.render(
                        c, width, height, 560_000,
                        notice = RefreshNotice(phase, "", now),
                    ) { shelf(Part.TRAFFIC, trafficGlimpse) },
                )
            }
        }

        val subs =
            listOf(
                Subscription("a", "Codex", "", windows = listOf(QuotaWindow("7d", 42.0, now + 86400))),
                Subscription("b", "Claude", "", windows = listOf(QuotaWindow("7d", 58.0, now + 86400))),
                Subscription("c", "DeepSeek", "", balance = "2.50", currency = "CNY"),
            )
        val top = minOf(20f, 110f * .172f)
        val start = top * 1.75f
        val available = 110f - start - minOf(110f * .085f, 13f)
        val room = 250f - 2f * minOf(18f, maxOf(10f, 250f * .05f))
        val plan = WidgetCards.quotaCompactPlan(3, available, room, scale)
        val rowNameH = fits("quota name", "Codex", plan.fontSize, plan.rowBand)
        val rowFailH = fits("quota fail", "同步失败", plan.fontSize, plan.rowBand)
        assertTrue(plan.totalHeight <= available + .1f)
        assertTrue(maxOf(rowNameH, rowFailH) <= plan.rowBand + .75f)
        drawn(
            Board.render(c, 250f, 110f, 560_000, notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now)) {
                quota(subs, true, now, setOf("a", "b", "c"))
            },
        )
        val single =
            Subscription(
                "a",
                "Codex",
                "",
                windows = listOf(QuotaWindow("7d", 32.0, now + 86400)),
                measuredAt = now - 7200,
            )
        val info =
            WidgetCards.quotaDetailBands(
                available,
                scale,
                minOf(26f, available * .258f),
                minOf(15f, available * .162f),
            )
        val singleMainH = fits("quota single main", "上次已用 68%", info.mainSize, info.mainBand)
        val singleHintH = fits("quota single hint", "同步失败", info.hintSize, info.hintBand)
        assertTrue(info.mainY + singleMainH / 2f <= info.hintY - singleHintH / 2f - .5f)
        drawn(
            Board.render(c, 250f, 110f, 560_000, notice = RefreshNotice(RefreshPhase.STALE, "待更新", now)) {
                quota(listOf(single), true, now, emptySet())
            },
        )
    }

    @Test fun groupTrafficRendersLargeFontRowsInsideMeasuredBands() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val cfg = Configuration(base.resources.configuration).apply { fontScale = 1.7f }
        val c = base.createConfigurationContext(cfg)
        val scale = WidgetSizing.textScale(1.7f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun textHeight(text: String, baseSize: Float, bold: Boolean): Float {
            paint.typeface =
                Typeface.create(
                    if (bold) "sans-serif" else "sans-serif-medium",
                    if (bold) Typeface.BOLD else Typeface.NORMAL,
                )
            paint.textSize = baseSize.coerceAtLeast(6f) * scale
            val fm = paint.fontMetrics
            return fm.descent - fm.ascent
        }
        fun fits(label: String, text: String, size: Float, band: Float, bold: Boolean): Float {
            val height = textHeight(text, size, bold)
            assertTrue("$label text=$text height=$height band=$band", height <= band + .75f)
            return height
        }
        fun regionHasInk(
            bitmap: Bitmap,
            widthDp: Float,
            heightDp: Float,
            xDp: Float,
            yDp: Float,
            wDp: Float,
            hDp: Float,
            bg: Int,
        ): Boolean {
            assertTrue(wDp > 0f && hDp > 0f)
            val x0 = (xDp * bitmap.width / widthDp).toInt().coerceIn(0, bitmap.width - 1)
            val x1 = ((xDp + wDp) * bitmap.width / widthDp).toInt()
                .coerceIn(x0 + 1, bitmap.width)
            val y0 = (yDp * bitmap.height / heightDp).toInt().coerceIn(0, bitmap.height - 1)
            val y1 = ((yDp + hDp) * bitmap.height / heightDp).toInt()
                .coerceIn(y0 + 1, bitmap.height)
            for (y in y0 until y1) {
                for (x in x0 until x1) {
                    if (bitmap.getPixel(x, y) != bg) return true
                }
            }
            return false
        }
        fun assertGroupContent(bitmap: Bitmap, plan: GroupTrafficPlan, width: Float, height: Float) {
            assertTrue(bitmap.width > 0 && bitmap.height > 0)
            val bg = 0xff102f32.toInt()
            val colors = mutableSetOf<Int>()
            val x0 = bitmap.width * 12 / 100
            val x1 = (bitmap.width * 88 / 100).coerceAtLeast(x0 + 1)
            val y0 = bitmap.height * 12 / 100
            val y1 = (bitmap.height * 88 / 100).coerceAtLeast(y0 + 1)
            val stepX = maxOf(1, (x1 - x0) / 96)
            val stepY = maxOf(1, (y1 - y0) / 64)
            for (y in y0 until y1 step stepY) {
                for (x in x0 until x1 step stepX) {
                    colors += bitmap.getPixel(x, y)
                }
            }
            assertTrue(
                "rendered group traffic must contain panel and text (colors=${colors.size})",
                colors.size >= 3,
            )
            val pad = minOf(18f, maxOf(10f, width * .05f))
            val room = width - 2f * pad
            assertTrue(
                "group header missing at ${width}x$height",
                regionHasInk(
                    bitmap, width, height,
                    pad,
                    plan.headerY - plan.headerBand * .5f,
                    minOf(80f, plan.headerMax, room),
                    plan.headerBand,
                    bg,
                ),
            )
            for (row in 0 until plan.rows) {
                val rowTop = plan.contentTop + row * (plan.rowBand + plan.rowGap)
                assertTrue(
                    "group name missing row=$row at ${width}x$height",
                    regionHasInk(
                        bitmap, width, height,
                        pad, rowTop, minOf(90f, room), plan.nameBand, bg,
                    ),
                )
                assertTrue(
                    "group main reading missing row=$row at ${width}x$height",
                    regionHasInk(
                        bitmap, width, height,
                        pad,
                        rowTop + plan.nameBand + plan.innerGap,
                        minOf(90f, room),
                        plan.mainBand,
                        bg,
                    ),
                )
                assertTrue(
                    "group progress bar missing row=$row at ${width}x$height",
                    regionHasInk(
                        bitmap, width, height,
                        pad,
                        rowTop + plan.rowBand - plan.barH,
                        minOf(room * .5f, 60f),
                        plan.barH,
                        bg,
                    ),
                )
            }
        }
        val now = System.currentTimeMillis() / 1000
        val items =
            (0 until 6).map { i ->
                TrafficSummary(
                    label = "套餐 ${i + 1}",
                    left = "12.5 GiB",
                    fraction = (.62f - i * .07f).coerceAtLeast(.1f),
                    expires = now + (i + 1) * 86400,
                    quota = "100 GiB",
                    at = now - i,
                    failed = i == 0,
                    id = "plan-$i",
                )
            }
        val glimpse = Glimpse(traffic = items, d = 1)
        for ((width, height, expectedRows) in listOf(
            Triple(320f, 180f, 3),
            Triple(160f, 105f, 2),
        )) {
            val plan = groupTrafficPlan(width, height, scale, 6, noticeActive = true)
            assertEquals(1, plan.columns)
            assertEquals(expectedRows, plan.rows)
            assertEquals(expectedRows, plan.shown)
            val headerH = fits("group header", "套餐余量", plan.headerSize, plan.headerBand, true)
            val nameH = fits("group name", "套餐 1", plan.nameSize, plan.nameBand, true)
            val metaH = fits("group meta", "上次记录", plan.metaSize, plan.nameBand, false)
            val mainH = fits("group main", "12.5 GiB", plan.mainSize, plan.mainBand, true)
            val auxH = fits("group aux", "62%", plan.auxSize, plan.mainBand, true)
            assertTrue(plan.headerY + headerH / 2f <= plan.contentTop + .01f)
            val nameCenter = plan.contentTop + plan.nameBand * .5f
            val mainCenter =
                plan.contentTop + plan.nameBand + plan.innerGap + plan.mainBand * .5f
            val barTop = plan.contentTop + plan.rowBand - plan.barH
            assertTrue(nameCenter + maxOf(nameH, metaH) / 2f <= mainCenter - mainH / 2f - .1f)
            assertTrue(mainCenter + maxOf(mainH, auxH) / 2f <= barTop + .05f)
            val lastBottom =
                plan.contentTop + plan.rows * plan.rowBand + (plan.rows - 1) * plan.rowGap
            assertTrue("group rows exceed height", lastBottom <= height + .01f)
            val rendered = mutableMapOf<RefreshPhase, Bitmap>()
            for (phase in listOf(RefreshPhase.FAILED, RefreshPhase.IDLE)) {
                val bitmap =
                    Board.render(
                        c, width, height, 620_000,
                        notice = RefreshNotice(phase, if (phase == RefreshPhase.FAILED) "刷新失败" else "", now),
                    ) { shelf(Part.TRAFFIC, glimpse) }
                assertGroupContent(bitmap, plan, width, height)
                rendered[phase] = bitmap
            }
            val failedBitmap = rendered.getValue(RefreshPhase.FAILED)
            val idleBitmap = rendered.getValue(RefreshPhase.IDLE)
            val diffStepX = maxOf(1, failedBitmap.width / 120)
            val diffStepY = maxOf(1, failedBitmap.height / 80)
            var changed = 0
            for (y in 0 until failedBitmap.height step diffStepY) {
                for (x in 0 until failedBitmap.width step diffStepX) {
                    if (failedBitmap.getPixel(x, y) != idleBitmap.getPixel(x, y)) changed++
                }
            }
            assertTrue(
                "group failed notice must change rendering at ${width}x$height (changed=$changed)",
                changed >= 5,
            )
            val headerX0 = failedBitmap.width * 50 / 100
            val headerX1 = (failedBitmap.width * 95 / 100).coerceAtLeast(headerX0 + 1)
            val headerY0 = ((plan.headerY - plan.headerBand * .5f) * failedBitmap.height / height)
                .toInt().coerceIn(0, failedBitmap.height - 1)
            val headerY1 = ((plan.headerY + plan.headerBand * .5f) * failedBitmap.height / height)
                .toInt().coerceIn(headerY0 + 1, failedBitmap.height)
            var headerChanged = 0
            for (y in headerY0 until headerY1) {
                for (x in headerX0 until headerX1) {
                    if (failedBitmap.getPixel(x, y) != idleBitmap.getPixel(x, y)) headerChanged++
                }
            }
            assertTrue(
                "group failed status text missing at ${width}x$height (headerChanged=$headerChanged)",
                headerChanged >= 5,
            )
            failedBitmap.recycle()
            idleBitmap.recycle()
        }
    }

    @Test fun alertRecordStoreOrdersConcurrentWritesAndBlocksStaleAccountRevival() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val kind = AlertKind.OPS
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        val a = "synthetic-account-a"
        val b = "synthetic-account-b"
        AlertRecordStore.clear(context, kind)
        try {
            val first = (1..60).shuffled()
            first.map { at ->
                pool.submit {
                    AlertRecordStore.append(
                        context, kind, a, "合成巡检 $at", AlertOutcome.SUBMITTED,
                        "合成记录 $at", dataTime = at.toLong(), attemptTime = at.toLong(),
                        active = { true },
                    )
                }
            }.forEach { it.get() }
            val initial = AlertRecordStore.read(context, kind, a)
            assertEquals(60, initial.size)
            assertEquals((60 downTo 1).toList(), initial.map { it.attemptTime.toInt() })

            val more = (61..120).shuffled()
            more.map { at ->
                pool.submit {
                    AlertRecordStore.append(
                        context, kind, a, "合成巡检 $at", AlertOutcome.SUBMITTED,
                        "合成记录 $at", dataTime = at.toLong(), attemptTime = at.toLong(),
                        active = { true },
                    )
                }
            }.forEach { it.get() }
            val limited = AlertRecordStore.read(context, kind, a)
            assertEquals(ALERT_RECORD_LIMIT, limited.size)
            assertEquals((120 downTo 41).toList(), limited.map { it.attemptTime.toInt() })

            AlertRecordStore.append(
                context, kind, b, "新账号", AlertOutcome.SUBMITTED,
                "仅当前账号", attemptTime = 500L, active = { true },
            )
            assertNull(
                AlertRecordStore.append(
                    context, kind, a, "旧账号迟到", AlertOutcome.SUBMITTED,
                    "不能覆盖新账号", attemptTime = 999L, active = { false },
                ),
            )
            assertEquals(listOf("新账号"), AlertRecordStore.read(context, kind, b).map { it.source })
            assertEquals(80, AlertRecordStore.read(context, kind, a).size)

            // Scoped deletion removes only one account; a racing stale callback cannot revive it.
            val gate = java.util.concurrent.CountDownLatch(1)
            val late = pool.submit<AlertRecord?> {
                gate.await()
                AlertRecordStore.append(
                    context, kind, a, "并发旧账号迟到", AlertOutcome.SUBMITTED,
                    "清空后不能复活", attemptTime = 1001L, active = { false },
                )
            }
            AlertRecordStore.clear(context, kind, rawScope = a)
            gate.countDown()
            assertNull(late.get())
            assertTrue(AlertRecordStore.read(context, kind, a).isEmpty())
            assertEquals(listOf("新账号"), AlertRecordStore.read(context, kind, b).map { it.source })

            AlertRecordStore.clear(context, kind)
            assertNull(
                AlertRecordStore.append(
                    context, kind, a, "停用后迟到", AlertOutcome.SUBMITTED,
                    "不能复活旧记录", attemptTime = 1000L, active = { false },
                ),
            )
            assertTrue(AlertRecordStore.read(context, kind, a).isEmpty())
            assertTrue(AlertRecordStore.read(context, kind, b).isEmpty())
            AlertRecordStore.append(
                context, kind, b, "新账号重连", AlertOutcome.SUBMITTED,
                "仅新账号可见", attemptTime = 501L, active = { true },
            )
            assertEquals(
                listOf("新账号重连"),
                AlertRecordStore.read(context, kind, b).map { it.source },
            )
        } finally {
            pool.shutdownNow()
            AlertRecordStore.clear(context, kind)
        }
    }

    @Test fun alertLifecycleHooksPreserveScopedHistoryHideWhenDisabledAndClearPrecisely() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val opsKind = AlertKind.OPS
        val quotaKind = AlertKind.QUOTA
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val previousOps = OpsPrefsStore.read(context)
        val previousQuota = QuotaAlerts.prefs(context)
        val opsA = "synthetic-ops-account-a"
        val opsB = "synthetic-ops-account-b"
        val quotaA = "synthetic-quota-account-a"
        val quotaB = "synthetic-quota-account-b"
        AlertRecordStore.clear(context, opsKind)
        AlertRecordStore.clear(context, quotaKind)
        try {
            for ((scope, label) in listOf(opsA to "A", opsB to "B")) {
                AlertRecordStore.append(
                    context, opsKind, scope, "巡检合成 $label", AlertOutcome.SUBMITTED,
                    "账号隔离记录", attemptTime = if (label == "A") 100L else 101L, active = { true },
                )
            }
            for ((scope, label) in listOf(quotaA to "A", quotaB to "B")) {
                AlertRecordStore.append(
                    context, quotaKind, scope, "额度合成 $label", AlertOutcome.SUBMITTED,
                    "账号隔离记录", attemptTime = if (label == "A") 200L else 201L, active = { true },
                )
            }

            OpsRuntime.onModuleChanged(context, false)
            OpsRuntime.onAuthorizationChanged(context, false)
            assertEquals(1, AlertRecordStore.read(context, opsKind, opsA).size)
            assertEquals(1, AlertRecordStore.read(context, opsKind, opsB).size)

            val started = java.util.concurrent.CountDownLatch(1)
            val gate = java.util.concurrent.CountDownLatch(1)
            val stale = pool.submit<AlertRecord?> {
                started.countDown()
                gate.await()
                AlertRecordStore.append(
                    context, opsKind, opsA, "巡检旧账号迟到", AlertOutcome.SUBMITTED,
                    "旧账号不得复活", attemptTime = 999L, active = { false },
                )
            }
            check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            OpsRuntime.onAuthorizationChanged(context, false)
            gate.countDown()
            assertNull(stale.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, AlertRecordStore.read(context, opsKind, opsA).size)
            assertEquals(1, AlertRecordStore.read(context, opsKind, opsB).size)

            OpsPrefsStore.write(context, OpsPrefs(enabled = false))
            assertTrue(OpsRuntime.records(context).isEmpty())
            assertEquals(1, AlertRecordStore.read(context, opsKind, opsA, enabled = true).size)
            OpsPrefsStore.write(context, previousOps)

            QuotaAlerts.onModuleChanged(context, false)
            QuotaAlerts.onAuthorizationChanged(context)
            assertEquals(1, AlertRecordStore.read(context, quotaKind, quotaA).size)
            assertEquals(1, AlertRecordStore.read(context, quotaKind, quotaB).size)
            QuotaAlerts.save(context, QuotaAlertPrefs(false, previousQuota.threshold))
            assertTrue(QuotaAlerts.records(context).isEmpty())
            assertEquals(1, AlertRecordStore.read(context, quotaKind, quotaA, enabled = true).size)
            QuotaAlerts.save(context, previousQuota)

            QuotaAlerts.clearAccountHistory(context, quotaA)
            assertTrue(AlertRecordStore.read(context, quotaKind, quotaA).isEmpty())
            assertEquals(listOf("额度合成 B"), AlertRecordStore.read(context, quotaKind, quotaB).map { it.source })
            OpsRuntime.clearAccountHistory(context, opsA)
            assertTrue(AlertRecordStore.read(context, opsKind, opsA).isEmpty())
            assertEquals(listOf("巡检合成 B"), AlertRecordStore.read(context, opsKind, opsB).map { it.source })

            // Manual full-kind clears keep their existing explicit meaning.
            AlertRecordStore.clear(context, quotaKind)
            assertTrue(AlertRecordStore.read(context, quotaKind, quotaB).isEmpty())
            AlertRecordStore.clear(context, opsKind)
            assertTrue(AlertRecordStore.read(context, opsKind, opsB).isEmpty())
        } finally {
            QuotaAlerts.save(context, previousQuota)
            OpsPrefsStore.write(context, previousOps)
            pool.shutdownNow()
            AlertRecordStore.clear(context, opsKind)
            AlertRecordStore.clear(context, quotaKind)
        }
    }

    @Test fun explicitLockPhoneClearsOnlyRemovedBoundAccountHistory() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        if (!ServiceProfile.routes.ready) {
            ServiceProfile.install(ServiceRoutes.from("https://test.invalid"))
        }
        val repo = SettingsRepository(context)
        if (repo.quotaScope().binding.isEmpty()) repo.authorizePhone(PhoneIdentity.fingerprint())
        val pairing = checkNotNull(SettingsRepository(context).current().pairing)
        val scope = repo.quotaScope()
        val quotaOld = quotaAlertAccountKey(pairing.url, pairing.token, scope.binding, scope.authEpoch)
        val opsOld = requireNotNull(runCatching {
            if (ServiceProfile.routes.ready) {
                OpsPolicy.accountKey(ServiceProfile.routes.edge, pairing.url, pairing.token)
            } else null
        }.getOrNull())
        val other = "synthetic-other-bound-account"
        AlertRecordStore.clear(context, AlertKind.QUOTA)
        AlertRecordStore.clear(context, AlertKind.OPS)
        try {
            AlertRecordStore.append(
                context, AlertKind.QUOTA, quotaOld, "旧绑定额度", AlertOutcome.SUBMITTED,
                "仅随显式解绑清理", attemptTime = 300L, active = { true },
            )
            AlertRecordStore.append(
                context, AlertKind.OPS, opsOld, "旧绑定巡检", AlertOutcome.SUBMITTED,
                "仅随显式解绑清理", attemptTime = 301L, active = { true },
            )
            for (kind in listOf(AlertKind.QUOTA, AlertKind.OPS)) {
                AlertRecordStore.append(
                    context, kind, other, "其他账号保留", AlertOutcome.SUBMITTED,
                    "不受当前绑定清理影响", attemptTime = 302L, active = { true },
                )
            }
            repo.lockPhone()
            assertTrue(AlertRecordStore.read(context, AlertKind.QUOTA, quotaOld).isEmpty())
            assertTrue(AlertRecordStore.read(context, AlertKind.OPS, opsOld).isEmpty())
            assertEquals(
                listOf("其他账号保留"),
                AlertRecordStore.read(context, AlertKind.QUOTA, other).map { it.source },
            )
            assertEquals(
                listOf("其他账号保留"),
                AlertRecordStore.read(context, AlertKind.OPS, other).map { it.source },
            )
        } finally {
            if (repo.quotaScope().binding.isEmpty()) repo.authorizePhone(PhoneIdentity.fingerprint())
            AlertRecordStore.clear(context, AlertKind.QUOTA)
            AlertRecordStore.clear(context, AlertKind.OPS)
        }
    }
}
