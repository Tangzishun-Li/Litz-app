package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.monitorHost
import site.litzs.pulse.ops.*
import site.litzs.pulse.widget.*

class WidgetDataCardsTest {
    @Test
    fun sizingRejectsInvalidSizesCapsVariantsAndKeepsPixelBudgetBounded() {
        assertNull(WidgetSizing.normalize(Float.NaN, 80f))
        assertNull(WidgetSizing.normalize(120f, Float.POSITIVE_INFINITY))
        assertNull(WidgetSizing.normalize(0f, 80f))
        assertNull(WidgetSizing.normalize(120f, -1f))
        assertEquals(WidgetVariant(920f, 730f), WidgetSizing.normalize(5000f, 5000f))

        val fallback = WidgetSizing.fallback(0, 0, 0, 0)
        assertEquals(listOf(WidgetVariant(285f, 136f)), fallback)
        val landscape = WidgetSizing.fallback(120, 72, 250, 110)
        assertEquals(listOf(WidgetVariant(250f, 72f), WidgetVariant(120f, 110f)), landscape)

        val raw = listOf(
            WidgetVariant(Float.NaN, 100f),
            WidgetVariant(140f, 70f), WidgetVariant(140f, 70f),
            WidgetVariant(180f, 90f), WidgetVariant(250f, 110f),
            WidgetVariant(320f, 140f), WidgetVariant(360f, 160f),
        )
        val variants = WidgetSizing.variants(raw, landscape)
        assertEquals(4, variants.size)
        assertEquals(WidgetVariant(140f, 70f), variants.first())
        assertEquals(2, WidgetSizing.variants(emptyList(), landscape, 6).size)
        assertEquals(
            listOf(WidgetVariant(120f, 72f), WidgetVariant(120f, 110f)),
            WidgetSizing.fallback(120, 72, 120, 110),
        )

        val area = 1080L * 2400L
        for (count in 1..4) {
            val budget = WidgetSizing.pixels(1080, 2400, count)
            assertTrue(budget > 0)
            assertTrue(budget.toLong() * count <= area)
            assertTrue(budget <= 2_000_000)
        }
        assertEquals(WidgetSizing.pixels(1080, 2400, 2), WidgetSizing.pixels(1080, 2400, 2))
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(1f) - 1f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(1.3f) - 1.3f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(1.7f) - 1.7f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(4f) - 2f) < 0.0001f)
        assertTrue(kotlin.math.abs(WidgetSizing.textScale(Float.NaN) - 1f) < 0.0001f)
    }

    @Test
    fun refreshFeedbackSeparatesPendingFailureOldValueAndSuccess() {
        val now = 10_000L
        assertEquals(RefreshPhase.MISSING, WidgetRefresh.classify(now, 0L).phase)
        assertEquals(RefreshPhase.IDLE, WidgetRefresh.classify(now, now - 60L, staleAfter = 3600L).phase)
        val stale = WidgetRefresh.classify(now, now - 4000L, staleAfter = 3600L)
        assertEquals(RefreshPhase.STALE, stale.phase)
        assertTrue(stale.visible)
        assertEquals("待更新", stale.short)

        val failed = WidgetRefresh.classify(now, now - 60L, failed = true)
        assertEquals(RefreshPhase.FAILED, failed.phase)
        assertEquals("上次记录", failed.label)

        val pending = WidgetRefresh.classify(now, now - 60L, pendingAt = now - 5L)
        assertEquals(RefreshPhase.REFRESHING, pending.phase)
        assertEquals("更新中", pending.short)
        // A newer data timestamp alone must never turn an unfinished click into success.
        assertEquals(
            RefreshPhase.REFRESHING,
            WidgetRefresh.classify(now, now, pendingAt = now - 5L, dataAdvanced = false).phase,
        )
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(now, now - 60L, pendingAt = now - 21L).phase,
        )
        assertEquals(
            RefreshPhase.REFRESHING,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 100L, pendingSeconds = 120L,
            ).phase,
        )

        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(now, now, pendingAt = now - 5L, doneAt = now - 2L, doneOk = true).phase,
        )
        val failedRefresh =
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L, doneOk = false,
            )
        assertEquals(RefreshPhase.FAILED, failedRefresh.phase)
        assertEquals("刷新失败", failedRefresh.label)
        assertEquals(now - 60L, failedRefresh.dataAt)
        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, dataAdvanced = true,
            ).phase,
        )
        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L,
                doneOk = false, dataAdvanced = true,
            ).phase,
        )
    }

    @Test
    fun refreshFailureAndTimeoutAutoRecoverAndDuplicateClicksAreBounded() {
        val failureAt = 1_000L
        val doneAt = 1_010L
        val oldData = 900L
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(
                doneAt + WidgetRefresh.FAILURE_SECONDS, oldData,
                pendingAt = failureAt, doneAt = doneAt, doneOk = false, staleAfter = 10_000L,
            ).phase,
        )
        assertEquals(
            RefreshPhase.IDLE,
            WidgetRefresh.classify(
                doneAt + WidgetRefresh.FAILURE_SECONDS + 1L, oldData,
                pendingAt = failureAt, doneAt = doneAt, doneOk = false, staleAfter = 10_000L,
            ).phase,
        )
        val timeoutEnd = failureAt + WidgetRefresh.PENDING_SECONDS
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(
                timeoutEnd + WidgetRefresh.FAILURE_SECONDS, oldData,
                pendingAt = failureAt, staleAfter = 10_000L,
            ).phase,
        )
        assertEquals(
            RefreshPhase.IDLE,
            WidgetRefresh.classify(
                timeoutEnd + WidgetRefresh.FAILURE_SECONDS + 1L, oldData,
                pendingAt = failureAt, staleAfter = 10_000L,
            ).phase,
        )

        assertFalse(
            WidgetRefresh.beginAllowed(
                now = 1_005L, pendingAt = 1_000L, doneAt = 0L, pendingSeconds = 20L,
            ),
        )
        assertTrue(
            WidgetRefresh.beginAllowed(
                now = 1_021L, pendingAt = 1_000L, doneAt = 0L, pendingSeconds = 20L,
            ),
        )
        assertTrue(
            WidgetRefresh.beginAllowed(
                now = 1_005L, pendingAt = 1_000L, doneAt = 1_002L, pendingSeconds = 20L,
            ),
        )
        assertTrue(WidgetRefresh.matchesAttempt(2L, null))
        assertTrue(WidgetRefresh.matchesAttempt(2L, 2L))
        assertFalse(WidgetRefresh.matchesAttempt(2L, 1L))
    }

    @Test
    fun dataTokensArePerCardAndDeviceCompletionNeedsChangedReadings() {
        val rssBefore = widgetDataToken("{\"title\":\"RSS\",\"at\":1}")
        val rssAfter = widgetDataToken("{\"title\":\"RSS\",\"at\":2}")
        assertNotEquals(rssBefore, rssAfter)
        val musicToken = widgetDataToken("{\"title\":\"Song\",\"at\":1}")
        val unrelatedCard = widgetDataToken("{\"title\":\"RSS\",\"at\":1}")
        assertEquals(musicToken, widgetDataToken("{\"title\":\"Song\",\"at\":1}"))
        assertNotEquals(musicToken, unrelatedCard)

        fun node(seen: Long, cpu: Double) =
            NodeSample(seen, cpu, 4, 40.0, 8.0, 30.0, 100.0, 0.0, 0.0, 1_000L, emptyList())
        val before = SettingsState(fleet = Fleet(100L, mapOf("pc" to node(100L, 10.0))))
        val same = SettingsState(fleet = Fleet(100L, mapOf("pc" to node(100L, 10.0))))
        val changed = SettingsState(fleet = Fleet(101L, mapOf("pc" to node(101L, 11.0))))
        assertEquals(deviceDataToken(before), deviceDataToken(same))
        assertNotEquals(deviceDataToken(before), deviceDataToken(changed))
    }

    @Test
    fun pcSampleTokenIgnoresOtherNodesAndExplicitCompletionWaitsForWorker() {
        val pairing = Pairing("https://test.invalid/pulse", "", "123456", "", "")
        val pc = PcMetrics("123456", 100L, 12.0, 40L, 100L)
        val seoul =
            NodeSample(100L, 20.0, 4, 40.0, 8.0, 30.0, 100.0, 0.0, 0.0, 1_000L, emptyList())
        val baseFleet = Fleet(100L, mapOf("seoul" to seoul), pcMetrics = pc)
        val base = SettingsState(pairing = pairing, fleet = baseFleet)
        val otherChanged =
            SettingsState(
                pairing = pairing,
                fleet =
                    baseFleet.copy(
                        now = 200L,
                        nodes = mapOf("seoul" to seoul.copy(seen = 200L, cpu = 55.0)),
                    ),
            )
        assertEquals(
            deviceDataToken(base, listOf(Device.PC)),
            deviceDataToken(otherChanged, listOf(Device.PC)),
        )
        assertEquals(deviceDataToken(base), deviceDataToken(otherChanged))
        assertNotEquals(
            deviceDataToken(base, listOf(Device.PC, Device.SEOUL)),
            deviceDataToken(otherChanged, listOf(Device.PC, Device.SEOUL)),
        )
        val pcChanged =
            SettingsState(
                pairing = pairing,
                fleet = baseFleet.copy(pcMetrics = pc.copy(at = 101L, cpu = 33.0)),
            )
        assertNotEquals(
            deviceDataToken(base, listOf(Device.PC)),
            deviceDataToken(pcChanged, listOf(Device.PC)),
        )
        assertFalse(refreshDataAdvanced(100L, 101L, "old", "new", explicitCompletion = true))
        assertTrue(refreshDataAdvanced(100L, 101L, "old", "new", explicitCompletion = false))
        assertFalse(refreshDataAdvanced(-1L, 101L, "old", "new", explicitCompletion = true))
        assertTrue(refreshDataAdvanced(-1L, 101L, "old", "new", explicitCompletion = false))
    }

    @Test
    fun expiredPendingAndMissingOrWrongAttemptCannotCompleteRefresh() {
        assertFalse(refreshPendingExpired(1_000L, 20L, 1_020L))
        assertTrue(refreshPendingExpired(1_000L, 20L, 1_021L))
        assertTrue(refreshCompletionAttempt(1L, 1L))
        assertFalse(refreshCompletionAttempt(1L, null))
        assertFalse(refreshCompletionAttempt(1L, 2L))
        assertTrue(refreshActiveAttempt(1L, null, explicitCompletion = false))
        assertFalse(refreshActiveAttempt(1L, null, explicitCompletion = true))
        assertFalse(refreshActiveAttempt(1L, 2L, explicitCompletion = true))
        assertTrue(refreshActiveAttempt(1L, 1L, explicitCompletion = true))

        assertTrue(refreshCanComplete(1_000L, 20L, 1_010L, 1L, 1L))
        assertFalse(refreshCanComplete(1_000L, 20L, 1_010L, 1L, null))
        assertFalse(refreshCanComplete(1_000L, 20L, 1_010L, 1L, 2L))
        assertFalse(refreshCanComplete(1_000L, 20L, 2_000L, 1L, 1L))
        assertTrue(refreshCanBeActive(1_000L, 20L, 1_010L, 1L, 1L, true))
        assertFalse(refreshCanBeActive(1_000L, 20L, 1_010L, 1L, null, true))
        assertFalse(refreshCanBeActive(1_000L, 20L, 2_000L, 1L, 1L, true))
        assertNotEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(2_000L, 0L, pendingAt = 1_000L, pendingSeconds = 20L).phase,
        )
    }

    @Test
    fun fleetRefreshCommitNeedsEnabledModuleIdentityRevisionAndLiveAttempt() {
        assertTrue(fleetRefreshCommitAllowed(true, true, true, true))
        assertFalse(fleetRefreshCommitAllowed(false, true, true, true))
        assertFalse(fleetRefreshCommitAllowed(true, false, true, true))
        assertFalse(fleetRefreshCommitAllowed(true, true, false, true))
        assertFalse(fleetRefreshCommitAllowed(true, true, true, false))
    }

    @Test
    fun deviceCardUsesTheSameStatusAtThirtyFiveAndThirtySixSecondsDespiteClockSkew() {
        val device = Device("LINUX", "Linux 主机", "Linux", "linux")
        val node = NodeSample(995, 10.0, 2, 20.0, 2.0, 30.0, 40.0, 0.0, 0.0, 80, emptyList())
        val fleet = Fleet(1000, mapOf("linux" to node), receivedElapsed = 10_000L)
        fun row(value: Fleet, elapsed: Long, failure: FleetFailure? = null): DeviceReading {
            val settings = SettingsState(fleet = value, fleetAuthEpoch = 4L, fleetRevision = 2L)
            val clock = settings.monitorClock(elapsed, failure, 6)
            val result = widgetReadings(settings, listOf(device), clock).single()
            val page = settings.monitorHost(device, clock)
            assertEquals(page.state, result.status)
            assertEquals(page.cpu, result.cpu)
            assertEquals(page.ram, result.ram)
            return result
        }
        for (offset in listOf(-300_000L, 300_000L)) {
            val base = 1_000_000L + offset
            val skewed = fleet.copy(receivedElapsed = base)
            assertEquals("在线", row(skewed, base + 30_999).status)
            assertEquals("", row(skewed, base + 30_999).badge)
            assertEquals("过期", row(skewed, base + 31_000).badge)
            assertEquals("缓存", row(skewed, base + 61_000).badge)
        }
        val offline = fleet.copy(nodes = mapOf("linux" to node.copy(status = "offline", seen = 0L)),
            hubMissing = true)
        assertEquals("离线", row(offline, 10_000L).badge)
        assertTrue(deviceDescription(listOf(row(offline, 10_000L))).contains("已离线"))
        assertEquals("未知", row(fleet.copy(nodes = mapOf("linux" to null)), 10_000L).badge)
        assertEquals("未知", row(fleet.copy(now = 0L), 10_000L).badge)
        assertEquals("未知", row(fleet.copy(nodes = mapOf("linux" to node.copy(
            cpuKnown = false, memoryKnown = false))), 10_000L).badge)
        val partial = row(fleet.copy(hubMissing = true), 10_000L)
        assertEquals("缓存", partial.badge)
        assertEquals("服务暂不可用", partial.status)
        assertEquals("在线", row(fleet.copy(localMissing = true), 10_000L).status)
        val failure = FleetFailure(4L, 2L, 6, 1000L, 10_000L, "测试断网")
        assertEquals("缓存", row(fleet, 10_000L, failure).badge)
        for (late in listOf(failure.copy(serverNow = 999L), failure.copy(receivedElapsed = 9_999L),
            failure.copy(moduleRevision = 4), failure.copy(fleetRevision = 0L), failure.copy(authEpoch = 3L)))
            assertEquals("在线", row(fleet, 10_000L, late).status)
        assertEquals("缓存", row(fleet, 9_999L).badge)
        assertEquals("缓存", row(fleet.copy(receivedElapsed = 0L), 10_000L).badge)
        assertEquals("缓存", widgetReadings(SettingsState(fleet = fleet.copy(receivedElapsed = 0L)),
            listOf(device)).single().badge)
    }

    @Test
    fun deviceCardsKeepUnknownMetricsDistinctFromRealZero() {
        val device = Device("LINUX", "Linux 主机", "Linux", "linux")
        val missing = NodeSample(
            seen = 995L,
            cpu = 0.0,
            cores = 2,
            memory = 40.0,
            memoryGb = 8.0,
            disk = 0.0,
            diskGb = 0.0,
            rx = 0.0,
            tx = 0.0,
            uptime = 0L,
            history = emptyList(),
            cpuKnown = false,
            memoryKnown = true,
            diskKnown = false,
        )
        val zeros = missing.copy(cpuKnown = true, diskKnown = true)
        val unknownRows = widgetReadings(
            SettingsState(fleet = Fleet(1_000L, mapOf("linux" to missing))),
            listOf(device),
        )
        val zeroRows = widgetReadings(
            SettingsState(fleet = Fleet(1_000L, mapOf("linux" to zeros))),
            listOf(device),
        )
        assertNull("omitted CPU must stay unknown, not 0%", unknownRows.single().cpu)
        assertNull("omitted disk must stay unknown, not 0%", unknownRows.single().disk)
        assertEquals(40.0, unknownRows.single().ram!!, 0.0)
        assertEquals("explicit zero CPU stays 0", 0.0, zeroRows.single().cpu!!, 0.0)
        assertEquals("explicit zero disk stays 0", 0.0, zeroRows.single().disk!!, 0.0)

        val unknownDescription = deviceDescription(unknownRows)
        assertTrue(unknownDescription.contains("CPU —"))
        assertTrue(unknownDescription.contains("磁盘 —"))
        assertFalse(unknownDescription.contains("CPU 0%"))
        assertFalse(unknownDescription.contains("磁盘 0%"))
        val zeroDescription = deviceDescription(zeroRows)
        assertTrue(zeroDescription.contains("CPU 0%"))
        assertTrue(zeroDescription.contains("磁盘 0%"))

        val unknownSettings = SettingsState(fleet = Fleet(1_000L, mapOf("linux" to missing)))
        val zeroSettings = SettingsState(fleet = Fleet(1_000L, mapOf("linux" to zeros)))
        val linuxCard = listOf(device)
        assertEquals("a Linux-only change must not complete PC sampling",
            deviceDataToken(unknownSettings), deviceDataToken(zeroSettings))
        assertNotEquals(
            "known flags must change the device widget fingerprint",
            deviceDataToken(unknownSettings, linuxCard),
            deviceDataToken(zeroSettings, linuxCard),
        )
        assertEquals(
            deviceDataToken(zeroSettings, linuxCard),
            deviceDataToken(SettingsState(fleet = Fleet(1_000L, mapOf("linux" to zeros.copy()))), linuxCard),
        )
    }

    @Test
    fun shelfRefreshDistinguishesFailureNoChangeAndPendingFailedState() {
        val now = 10_000L
        // A failed source writing a new token must stay pending, not auto-succeed.
        val pendingFailed =
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, failed = true, dataAdvanced = true,
            )
        assertEquals(RefreshPhase.REFRESHING, pendingFailed.phase)
        assertTrue(pendingFailed.visible)
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L,
                doneOk = false, failed = true, dataAdvanced = true,
            ).phase,
        )
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L,
                doneOk = true, failed = true, dataAdvanced = true,
            ).phase,
        )
        // No pairing, no data and actual failures must fail and preserve old values.
        assertEquals(
            ShelfRefreshOutcome.FAILED,
            shelfRefreshOutcome(
                workSucceeded = true, paired = false, hasData = true, failedState = false, changed = true,
            ),
        )
        assertEquals(
            ShelfRefreshOutcome.FAILED,
            shelfRefreshOutcome(
                workSucceeded = true, paired = true, hasData = false, failedState = false, changed = true,
            ),
        )
        assertEquals(
            ShelfRefreshOutcome.FAILED,
            shelfRefreshOutcome(
                workSucceeded = false, paired = true, hasData = true, failedState = false, changed = true,
            ),
        )
        assertEquals(
            ShelfRefreshOutcome.FAILED,
            shelfRefreshOutcome(
                workSucceeded = true, paired = true, hasData = true, failedState = true, changed = true,
            ),
        )
        // A paired worker that truly succeeded but produced the same data fingerprint is not a failure.
        val unchanged =
            shelfRefreshOutcome(
                workSucceeded = true, paired = true, hasData = true, failedState = false, changed = false,
            )
        assertEquals(ShelfRefreshOutcome.UNCHANGED, unchanged)
        assertTrue(unchanged != ShelfRefreshOutcome.FAILED)
        assertEquals(
            RefreshPhase.SUCCESS,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L,
                doneOk = unchanged != ShelfRefreshOutcome.FAILED,
            ).phase,
        )
        assertEquals(
            ShelfRefreshOutcome.SUCCESS,
            shelfRefreshOutcome(
                workSucceeded = true, paired = true, hasData = true, failedState = false, changed = true,
            ),
        )
        val failedOutcome =
            shelfRefreshOutcome(
                workSucceeded = true, paired = false, hasData = true, failedState = false, changed = true,
            )
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L,
                doneOk = failedOutcome != ShelfRefreshOutcome.FAILED,
            ).phase,
        )
        // Fleet refresh must be a failure when networkPairing() is missing, even with a claimed update.
        assertFalse(fleetRefreshOk(false, true))
        assertFalse(fleetRefreshOk(false, false))
        assertFalse(fleetRefreshOk(true, false))
        assertTrue(fleetRefreshOk(true, true))
        val noPairing = fleetRefreshOk(false, true)
        assertEquals(
            RefreshPhase.FAILED,
            WidgetRefresh.classify(
                now, now - 60L, pendingAt = now - 5L, doneAt = now - 2L, doneOk = noPairing,
            ).phase,
        )
        assertFalse(sampleRefreshOk(false, true))
        assertFalse(sampleRefreshOk(true, false))
        assertTrue(sampleRefreshOk(true, true))
    }

    @Test
    fun compactDeviceFacesKeepMultipleDevicesAndVisibleCount() {
        assertEquals("海岸电台 · 6台", compactDeviceTitle("海岸电台", 6, true))
        assertEquals("海岸电台 · 3/6台", compactDeviceTitle("海岸电台", 6, true, 3))
        assertEquals("海岸电台", compactDeviceTitle("海岸电台", 6, false))
        assertEquals("", compactDeviceTitle("", 6, true))
        assertEquals(6, Face.entries.size)
        for (face in Face.entries) {
            assertEquals(0, WidgetCards.deviceCompactPlan(face, 0, 1f, 53.2f).shown)
            assertEquals(1, WidgetCards.deviceCompactPlan(face, 1, 1f, 53.2f).shown)
            val regular3 = WidgetCards.deviceCompactPlan(face, 3, 1f, 53.2f)
            assertEquals(3, regular3.shown)
            assertEquals(3, regular3.columns * regular3.rows)
            val regular6 = WidgetCards.deviceCompactPlan(face, 6, 1f, 53.2f)
            assertEquals(6, regular6.shown)
            assertEquals(6, regular6.columns * regular6.rows)
            val large3 = WidgetCards.deviceCompactPlan(face, 3, 1.7f, 53.2f)
            assertEquals(3, large3.shown)
            val large6 = WidgetCards.deviceCompactPlan(face, 6, 1.7f, 53.2f)
            if (face == Face.TABLE) {
                assertEquals(6, large6.shown)
                assertEquals(2, large6.columns)
                assertEquals(3, large6.rows)
            } else {
                assertEquals(3, large6.shown)
                assertEquals(3, large6.columns)
                assertEquals(1, large6.rows)
            }
            assertTrue(large6.shown in 1..6)
        }
        val blocs4 = WidgetCards.deviceCompactPlan(Face.BLOCKS, 4, 1f, 53.2f)
        assertEquals(4, blocs4.shown)
        assertEquals(2, blocs4.columns)
        assertEquals(2, blocs4.rows)
        val band = 53.2f * .30f
        val fitted = compactFont(9.5f, band, 1.7f)
        assertTrue(fitted * 1.7f * 1.35f <= band + .01f)
        assertTrue(compactFont(9.5f, band, 1.7f) <= compactFont(9.5f, band, 1f))
    }

    @Test
    fun hiddenMusicNeverRendersTheTrackTitleAndWidgetPrivacyHelpersStayPure() {
        val g = Glimpse(
            title = "秘密曲名",
            note = "飞牛已连接",
            at = 100L,
            a = 2,
            b = 1,
            c = 3,
            d = 0,
        )
        val hidden = redactMusicGlimpse(g, true)
        assertEquals("", hidden.title)
        assertEquals("飞牛已连接", hidden.note)
        assertEquals(3, hidden.c)
        assertEquals("已隐藏曲名", musicCardTitle(g, true))
        assertFalse(musicCardTitle(g, true).contains("秘密曲名"))
        assertEquals("秘密曲名", musicCardTitle(g, false))
        assertEquals("队列已暂停", musicCardTitle(g.copy(title = "", note = "队列已暂停"), false))
    }

    @Test
    fun compactOpsCardKeepsRefreshEntryAndRedrawActionsStayCacheOnly() {
        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(140f, 70f, 1f))
        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(140f, 70f, 1.7f))
        assertTrue(opsWidgetRefreshVisible(true))
        assertFalse(opsWidgetRefreshVisible(false))
        assertEquals(OPS_ACTION_REDRAW, opsWidgetActionKind(OpsWidget.REDRAW_ACTION))
        assertNotEquals(OPS_ACTION_REFRESH, opsWidgetActionKind(OpsWidget.REDRAW_ACTION))
        assertEquals(OPS_ACTION_REFRESH, opsWidgetActionKind(OpsWidget.REFRESH_ACTION))
        assertEquals(OPS_ACTION_OTHER, opsWidgetActionKind(OpsWidget.REFRESH_ACTION + "?"))
    }

    @Test
    fun eightDataCardsUseFontAndSizeBreakpointsWithoutMixingZeroWithUnavailable() {
        assertEquals("—", WidgetCards.countText(false, 0))
        assertEquals("0", WidgetCards.countText(true, 0))
        assertEquals("3", WidgetCards.countText(true, 3))

        val faces = Face.entries
        val counts = listOf(0, 1, 3, 4, 5, 6)
        for (face in faces) {
            for (count in counts) {
                val cells = WidgetCards.deviceCells(count, 350f, 150f, face, 1.3f)
                assertTrue(cells in 1..4)
            }
        }
        assertTrue(
            WidgetCards.deviceCells(4, 350f, 150f, Face.ORBIT, 1.3f) >=
                WidgetCards.deviceCells(4, 350f, 150f, Face.ORBIT, 1.7f),
        )

        assertEquals(1, WidgetCards.quotaColumns(1, 160f, 120f, 1f))
        assertTrue(WidgetCards.quotaColumns(4, 170f, 300f, 1f) >= 2)
        assertTrue(WidgetCards.quotaSingleDetails(140f, 1f))
        assertFalse(WidgetCards.quotaSingleDetails(140f, 1.3f))
        assertTrue(WidgetCards.quotaCompact(60f, 80f, 1f))
        assertTrue(WidgetCards.quotaCompact(70f, 80f, 1.3f))

        assertEquals(0, WidgetCards.trafficOthers(180f, 120f, 1f))
        assertTrue(WidgetCards.trafficOthers(320f, 220f, 1f) > 0)
        assertEquals(0, WidgetCards.trafficOthers(320f, 220f, 1.3f))
        assertTrue(
            WidgetCards.trafficGroupMaxRows(240f, 29f, 1.3f) <=
                WidgetCards.trafficGroupMaxRows(240f, 29f, 1f),
        )
        assertEquals(1, WidgetCards.trafficGroupColumns(300f, 3, 2, 120f, 1.3f))

        assertTrue(WidgetCards.shelfRssDetail(320f, 220f, 1f))
        assertFalse(WidgetCards.shelfRssDetail(320f, 220f, 1.3f))
        assertTrue(WidgetCards.ownedCompact(176f, 88f, 1f))
        assertTrue(WidgetCards.ownedCompact(300f, 140f, 1.3f))
        assertFalse(WidgetCards.ownedCompact(300f, 140f, 1f))

        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(140f, 70f, 1f))
        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(Float.NaN, 70f, 1f))
        assertEquals(OPS_WIDGET_STANDARD, opsWidgetLayoutKind(180f, 90f, 1f))
        assertEquals(OPS_WIDGET_COMPACT, opsWidgetLayoutKind(180f, 90f, 1.7f))
        assertEquals(OPS_WIDGET_LARGE, opsWidgetLayoutKind(320f, 140f, 1f))
        assertTrue(opsWidgetRefreshVisible(true))
        assertFalse(opsWidgetRefreshVisible(false))
        assertEquals(OPS_ACTION_REDRAW, opsWidgetActionKind(OpsWidget.REDRAW_ACTION))
        assertEquals(OPS_ACTION_REFRESH, opsWidgetActionKind(OpsWidget.REFRESH_ACTION))
        assertEquals(OPS_ACTION_OTHER, opsWidgetActionKind("site.litzs.pulse.OPS_OTHER"))
        // Header actions live in the themed title band; the old fixed 48dp bottom bar is gone.
        assertEquals(DEVICE_ACTION_HEADER, deviceHeaderHeight(true, 120f))
        assertEquals(DEVICE_ACTION_WIDTH, 48f)
        assertEquals(DEVICE_ACTION_TOUCH, 48f)
        assertTrue(DEVICE_ACTION_INSET > DEVICE_ACTION_WIDTH)
        assertTrue(deviceContentTop(DEVICE_ACTION_HEADER, true) >= DEVICE_ACTION_TOUCH)
        assertTrue(deviceContentUsable(120f, deviceHeaderHeight(true, 120f), true) >= 60f)
        assertTrue(deviceContentUsable(110f, deviceHeaderHeight(true, 110f), true) >= 50f)
        val safeTime = 88f
        val titleEnd = deviceActionTitleEnd(250f, safeTime, false)
        val timeLeft = deviceActionTimeLeft(250f, safeTime)
        assertTrue(titleEnd <= timeLeft - 6f + .01f)
        assertTrue(titleEnd >= DEVICE_ACTION_INSET + 16f - .01f)
        assertTrue(timeLeft - DEVICE_ACTION_INSET >= 16f)
        val pcTitleEnd = deviceActionTitleEnd(360f, 60f, true)
        val pcTagStart = 360f - DEVICE_ACTION_INSET - 60f - 6f - 88f
        assertTrue(pcTitleEnd <= pcTagStart - 4f + .01f)
        assertTrue(deviceTitleWidth(250f, false, false) > 0f)
        val fullDetail =
            "巡检正常  ·  原因 磁盘空间  ·  服务器 4 / 4 正常  ·  NAS 容量 剩余 42%  ·  " +
                "活动事件 1  ·  备份失败 2 · 待传 1  ·  空书库 1 项无归档"
        val essential = opsWidgetEssentialDetail(fullDetail)
        assertTrue(essential.contains("NAS 容量 剩余 42%"))
        assertTrue(essential.contains("备份失败 2 · 待传 1"))
        assertFalse(essential.contains("巡检正常"))
        assertFalse(essential.contains("空书库"))
        assertEquals(essential, opsWidgetDetailText(fullDetail, OPS_WIDGET_STANDARD))
        val largeText = opsWidgetDetailText(fullDetail, OPS_WIDGET_LARGE)
        assertTrue(largeText.contains("巡检正常"))
        assertTrue(largeText.indexOf("NAS 容量 剩余 42%") < largeText.indexOf("巡检正常"))
        assertTrue(largeText.indexOf("备份失败 2 · 待传 1") < largeText.indexOf("巡检正常"))
        assertEquals("尚未收到巡检报告", opsWidgetEssentialDetail("尚未收到巡检报告"))
        assertEquals(
            "更新中\n巡检正常",
            opsWidgetCompactState(true, true, RefreshPhase.REFRESHING, "巡检正常"),
        )
        assertEquals(
            "刷新失败\n巡检正常",
            opsWidgetCompactState(true, false, RefreshPhase.FAILED, "巡检正常"),
        )
        assertEquals(
            "待更新\n巡检正常",
            opsWidgetCompactState(true, false, RefreshPhase.STALE, "巡检正常"),
        )
        assertEquals(
            "巡检已关闭",
            opsWidgetCompactState(false, false, RefreshPhase.IDLE, "巡检正常"),
        )
    }

    @Test
    fun largeFontDataPanelsAllocateNonOverlappingTextBands() {
        fun fits(label: String, size: Float, band: Float, scale: Float) {
            val line = size.coerceAtLeast(6f) * scale * 1.35f
            assertTrue("$label line=$line band=$band", line <= band + .05f)
        }

        for (scale in listOf(1.7f, 2f)) {
            for (height in listOf(88f, 110f)) {
                for (index in 0..1) {
                    val slot = ownedSlotGeometry(height, index, scale, compact = true)
                    assertTrue(slot.titleY - slot.band * .5f >= slot.slotTop - .01f)
                    assertTrue(slot.subY + slot.band * .5f <= slot.slotBottom + .01f)
                    assertTrue(
                        slot.titleY + slot.band * .5f + slot.gap <=
                            slot.subY - slot.band * .5f + .01f,
                    )
                    fits("owned title", slot.titleSize, slot.band, scale)
                    fits("owned total", slot.totalSize, slot.band, scale)
                    fits("owned sub", slot.subSize, slot.band, scale)
                }
            }
        }

        val rss110 = shelfBands(110f, 1.7f, 13f, minOf(38f, 110f * .264f), 11.6f)
        val rss220 = shelfBands(220f, 1.7f, 13f, minOf(38f, 220f * .264f), 11.6f)
        val music72 = shelfBands(72f, 1.7f, 12.5f, minOf(22f, 72f * .18f), 11.5f)
        for ((name, b) in listOf("rss110" to rss110, "rss220" to rss220, "music72" to music72)) {
            assertTrue("$name header/main", b.headerY + b.headerBand * .5f <= b.mainTop + .01f)
            assertTrue("$name main/stats", b.mainTop + b.mainBand <= b.statsY - b.statsBand * .5f + .01f)
            assertTrue("$name main band", b.mainBand > 0f)
            fits("$name header", b.headerSize, b.headerBand, 1.7f)
            fits("$name main", b.mainSize, b.mainBand, 1.7f)
            fits("$name stats", b.statsSize, b.statsBand, 1.7f)
        }
        val sideLarge = shelfSidePlan(3, rss220.mainBand, 1.7f)
        assertEquals(3, sideLarge.rows)
        assertTrue(sideLarge.band * 3 + sideLarge.gap * 2 <= rss220.mainBand + .01f)
        fits("side large", sideLarge.fontSize, sideLarge.band, 1.7f)
        val sideSmall = shelfSidePlan(3, rss110.mainBand, 1.7f)
        assertTrue(sideSmall.rows in 1..3)
        assertTrue(sideSmall.band * sideSmall.rows + sideSmall.gap * (sideSmall.rows - 1) <= rss110.mainBand + .01f)
        fits("side small", sideSmall.fontSize, sideSmall.band, 1.7f)

        for ((area, meta) in listOf(160f to true, 110f to false)) {
            val b = trafficBands(area, 1.7f)
            assertEquals(meta, b.showMeta)
            val metaTop = if (meta) b.metaY - b.metaBand * .5f else b.mainTop
            assertTrue("traffic header/meta", b.headerY + b.headerBand * .5f <= metaTop + .01f)
            if (meta) assertTrue(b.metaY + b.metaBand * .5f <= b.mainTop + .01f)
            assertTrue("traffic main/due", b.mainTop + b.mainBand <= b.dueY - b.dueBand * .5f + .01f)
            assertTrue(b.dueY + b.dueBand * .5f <= area + .01f)
            fits("traffic header", b.headerSize, b.headerBand, 1.7f)
            if (meta) fits("traffic meta", b.metaSize, b.metaBand, 1.7f)
            fits("traffic main", b.mainSize, b.mainBand, 1.7f)
            fits("traffic due", b.dueSize, b.dueBand, 1.7f)
        }

        val h = 110f
        val top = minOf(20f, h * .172f)
        val start = top * 1.75f
        val available = h - start - minOf(h * .085f, 13f)
        val room = 250f - 2f * minOf(18f, maxOf(10f, 250f * .05f))
        val headerSize = WidgetCards.quotaHeaderSize(h, 1.7f)
        fits("quota header", headerSize, h * .22f, 1.7f)
        assertTrue(top + h * .22f * .5f <= start + .01f)
        val plan3 = WidgetCards.quotaCompactPlan(3, available, room, 1.7f)
        assertEquals(3, plan3.shown)
        assertEquals(3, plan3.rows)
        assertEquals(1, plan3.columns)
        assertTrue(plan3.totalHeight <= available + .01f)
        fits("quota row", plan3.fontSize, plan3.rowBand, 1.7f)
        val plan2 = WidgetCards.quotaCompactPlan(2, available, room, 1.7f)
        assertEquals(2, plan2.shown)
        assertTrue(plan2.totalHeight <= available + .01f)
        fits("quota stale row", plan2.fontSize, plan2.rowBand, 1.7f)
        val info =
            WidgetCards.quotaDetailBands(
                available,
                1.7f,
                minOf(26f, available * .258f),
                minOf(15f, available * .162f),
            )
        assertTrue(info.mainY + info.mainBand * .5f <= info.hintY - info.hintBand * .5f + .01f)
        fits("quota single main", info.mainSize, info.mainBand, 1.7f)
        fits("quota single hint", info.hintSize, info.hintBand, 1.7f)
    }

    @Test
    fun groupTrafficAllocatesReadableRowsAtLargeFont() {
        for ((width, height, expectedRows) in listOf(
            Triple(320f, 180f, 3),
            Triple(160f, 105f, 2),
        )) {
            val plan = groupTrafficPlan(width, height, 1.7f, 6, noticeActive = true)
            assertEquals(1, plan.columns)
            assertEquals(expectedRows, plan.rows)
            assertEquals(expectedRows, plan.shown)
            fun fits(label: String, size: Float, band: Float) {
                val line = size.coerceAtLeast(6f) * 1.7f * 1.35f
                assertTrue("$label line=$line band=$band", line <= band + .05f)
            }
            fits("group header", plan.headerSize, plan.headerBand)
            fits("group name", plan.nameSize, plan.nameBand)
            fits("group meta", plan.metaSize, plan.nameBand)
            fits("group main", plan.mainSize, plan.mainBand)
            fits("group aux", plan.auxSize, plan.mainBand)
            assertTrue(
                plan.nameBand + plan.innerGap + plan.mainBand + plan.innerGap + plan.barH <=
                    plan.rowBand + .05f,
            )
            assertTrue(plan.headerY + plan.headerBand * .5f <= plan.contentTop + .01f)
            assertTrue(plan.barH >= 2f)
            val lastBottom =
                plan.contentTop + plan.rows * plan.rowBand + (plan.rows - 1) * plan.rowGap
            assertTrue("$width x $height bottom=$lastBottom", lastBottom <= height + .01f)
            val nameCenter = plan.contentTop + plan.nameBand * .5f
            val mainCenter =
                plan.contentTop + plan.nameBand + plan.innerGap + plan.mainBand * .5f
            assertTrue(nameCenter + plan.nameBand * .5f <= mainCenter - plan.mainBand * .5f + .01f)
        }
    }
}
