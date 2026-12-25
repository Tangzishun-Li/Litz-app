package site.litzs.pulse

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import site.litzs.pulse.ops.*

class OpsPolicyTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    private fun epoch(iso: String) = Instant.parse(iso).epochSecond

    private fun event(
        seq: Long,
        host: String = "ca",
        code: String = "offline",
        phase: String = "open",
        since: Long = 100,
        at: Long = 100,
        service: String? = null,
        group: String? = null,
    ) = OpsEvent(seq, host, code, phase, since, at, service, group)

    private fun enabledPrefs(
        repeatMin: Int = 360,
        quietStart: Int = -1,
        quietEnd: Int = -1,
        offlineStart: Int = -1,
        offlineEnd: Int = -1,
    ) = OpsPrefs(
        enabled = true,
        notify = true,
        intervalMin = 30,
        repeatMin = repeatMin,
        quietStart = quietStart,
        quietEnd = quietEnd,
        offlineStart = offlineStart,
        offlineEnd = offlineEnd,
    )

    @Test
    fun prefsValidationAcceptsProtocolRangesOnly() {
        OpsPolicy.validatePrefs(OpsPrefs())
        OpsPolicy.validatePrefs(OpsPrefs(intervalMin = 15, repeatMin = 0))
        OpsPolicy.validatePrefs(OpsPrefs(intervalMin = 1440, repeatMin = 10080))
        OpsPolicy.validatePrefs(OpsPrefs(quietStart = 0, quietEnd = 1439, offlineStart = 0, offlineEnd = 1439))
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(intervalMin = 14))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(intervalMin = 1441))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(repeatMin = 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(repeatMin = 29))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(repeatMin = 10081))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(quietStart = -2))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpsPolicy.validatePrefs(OpsPrefs(offlineEnd = 1440))
        }
        assertFalse(OpsPrefs().faultHigh)
        OpsPolicy.validatePrefs(OpsPrefs(notify = true, faultHigh = true))
    }

    @Test
    fun optionalFaultHighChannelNeverRevivesDisabledLegacyChannel() {
        assertNull(OpsPolicy.notifyChannel(highPriority = true, legacyAllowed = false, highAllowed = true))
        assertNull(OpsPolicy.notifyChannel(highPriority = false, legacyAllowed = false, highAllowed = true))
        assertEquals("ops_fault", OpsPolicy.notifyChannel(true, legacyAllowed = true, highAllowed = true))
        assertNull(OpsPolicy.notifyChannel(true, legacyAllowed = true, highAllowed = false))
        assertEquals("ops", OpsPolicy.notifyChannel(false, legacyAllowed = true, highAllowed = true))
    }

    @Test
    fun dailyWindowsUseLocalZoneAndSupportCrossMidnightAndDisabled() {
        // 23:00 Asia/Shanghai.
        val late = epoch("2026-12-20T15:00:00Z")
        // 03:00 next day Asia/Shanghai.
        val early = epoch("2026-12-20T19:00:00Z")
        assertTrue(OpsPolicy.insideWindow(late, 22 * 60 + 30, 7 * 60, shanghai))
        assertTrue(OpsPolicy.insideWindow(early, 22 * 60 + 30, 7 * 60, shanghai))
        // Local daily windows are [start, end): 23:00 is included, 22:59:59 is not.
        assertTrue(OpsPolicy.insideWindow(late, 23 * 60, 7 * 60, shanghai))
        assertFalse(
            OpsPolicy.insideWindow(epoch("2026-12-20T14:59:59Z"), 23 * 60, 7 * 60, shanghai)
        )
        // 06:59:59 local is still inside; 07:00:00 local is the excluded end.
        assertTrue(
            OpsPolicy.insideWindow(epoch("2026-12-20T22:59:59Z"), 23 * 60, 7 * 60, shanghai)
        )
        assertFalse(
            OpsPolicy.insideWindow(epoch("2026-12-20T23:00:00Z"), 23 * 60, 7 * 60, shanghai)
        )
        assertFalse(OpsPolicy.insideWindow(late, -1, 7 * 60, shanghai))
        assertFalse(OpsPolicy.insideWindow(late, 22 * 60, -1, shanghai))
        assertFalse(OpsPolicy.insideWindow(late, 9 * 60, 9 * 60, shanghai))
        assertTrue(
            OpsPolicy.insideWindow(epoch("2026-12-20T02:00:00Z"), 9 * 60, 17 * 60, shanghai)
        )
        assertFalse(
            OpsPolicy.insideWindow(epoch("2026-12-20T09:00:00Z"), 9 * 60, 17 * 60, shanghai)
        )

        val prefs = OpsPrefs(quietStart = 23 * 60, quietEnd = 6 * 60)
        assertTrue(OpsPolicy.silentAt(prefs, late, shanghai))
        assertTrue(OpsPolicy.silentAt(prefs, epoch("2026-12-20T21:59:59Z"), shanghai))
        assertFalse(OpsPolicy.silentAt(prefs, epoch("2026-12-20T22:00:00Z"), shanghai))
        assertFalse(OpsPolicy.silentAt(prefs, epoch("2026-12-20T07:00:00Z"), shanghai))
        val offline = OpsPrefs(offlineStart = 2 * 60, offlineEnd = 4 * 60)
        assertTrue(OpsPolicy.expectedOfflineAt(offline, epoch("2026-12-20T18:30:00Z"), shanghai))
        assertFalse(OpsPolicy.expectedOfflineAt(offline, epoch("2026-12-20T20:01:00Z"), shanghai))
    }

    @Test
    fun effectiveSummaryAddsLocalElapsedAndMarksOldReportStale() {
        val latest = OpsReport(
            checked = 1000,
            scheduled = true,
            hosts = emptyList(),
            backups = emptyList(),
            issues = emptyList(),
        )
        val events = listOf(event(5))
        val source = OpsSummary(now = 1000, state = "ok", latest = latest, events = events, cursor = 5)
        val fresh = OpsPolicy.effectiveSummary(source, 5400)
        assertEquals(6400L, fresh.now)
        assertEquals("ok", fresh.state)
        assertEquals(latest, fresh.latest)
        assertEquals(events, fresh.events)
        assertEquals(5L, fresh.cursor)
        // Explicit minute-clock boundaries around the 90-minute stale window.
        assertEquals("ok", OpsPolicy.effectiveSummary(source, 89 * 60).state)
        assertEquals("ok", OpsPolicy.effectiveSummary(source, 90 * 60).state)
        assertEquals("stale", OpsPolicy.effectiveSummary(source, 91 * 60).state)
        val stale = OpsPolicy.effectiveSummary(source, 5401)
        assertEquals(6401L, stale.now)
        assertEquals("stale", stale.state)
        assertEquals(latest, stale.latest)
        assertEquals(5L, stale.cursor)
        assertEquals(1000L, source.now)
        assertEquals("ok", source.state)
        val clamped = OpsPolicy.effectiveSummary(source, -50)
        assertEquals(1000L, clamped.now)
        assertEquals("ok", clamped.state)
    }

    @Test
    fun historyKeepsThirtyDaysDeduplicatesAndCapsAt720Points() {
        val now = 10_000_000L
        val old = OpsPoint(now - OpsPolicy.RETENTION_SECONDS - 1, "ok", load = 0.1)
        val cutoff = OpsPoint(now - OpsPolicy.RETENTION_SECONDS, "ok", load = 0.2)
        val small = listOf(
            old,
            cutoff,
            OpsPoint(now - 10, "ok", load = 0.3),
            OpsPoint(now - 10, "issue", load = 0.4),
        )
        val trimmedSmall = OpsPolicy.trimHistory(small, now)
        assertEquals(listOf(cutoff, OpsPoint(now - 10, "ok", load = 0.3)), trimmedSmall)
        val points = (0 until 800).map { OpsPoint(now - 1000 + it, "ok", load = 0.5) }
        val trimmed = OpsPolicy.trimHistory(points, now)
        assertEquals(720, trimmed.size)
        assertEquals(720, trimmed.map { it.checked }.distinct().size)
        assertEquals(trimmed.sortedBy { it.checked }, trimmed)
        assertEquals(now - 1000 + 80, trimmed.first().checked)
        assertEquals(720, OpsPolicy.HISTORY_LIMIT)
    }

    @Test
    fun accountKeyIsStableScopedAndDoesNotExposeInput() {
        val a = OpsPolicy.accountKey("https://edge.example/pulse-edge", "https://hub.example/pulse", "pair-1")
        val b = OpsPolicy.accountKey("https://edge.example/pulse-edge", "https://hub.example/pulse", "pair-1")
        val otherToken = OpsPolicy.accountKey("https://edge.example/pulse-edge", "https://hub.example/pulse", "pair-2")
        val otherRoute = OpsPolicy.accountKey("https://other.example/pulse-edge", "https://hub.example/pulse", "pair-1")
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f]{64}")))
        assertFalse(a == otherToken)
        assertFalse(a == otherRoute)
        assertFalse(a.contains("edge.example"))
        assertFalse(a.contains("pair-1"))
    }

    @Test
    fun baselineEventsSeedOpensWithoutHistoricalAlerts() {
        val first = event(3, code = "backup_late", since = 90, at = 90)
        val seconds = event(4, host = "gz", code = "backup_late", since = 95, at = 95)
        val recovered = event(2, code = "offline", phase = "recovered", since = 50, at = 60)
        val summary = OpsSummary(
            now = 1000,
            state = "issue",
            latest = null,
            events = listOf(first, seconds, recovered),
            cursor = 1,
        )
        val state = initialEventState(summary)
        assertTrue(state.initialized)
        assertEquals(4L, state.cursor)
        assertEquals(setOf(OpsPolicy.eventKey(first), OpsPolicy.eventKey(seconds)), state.active.keys)
        assertTrue(state.notified.isEmpty())
        assertTrue(state.recovered.isEmpty())
        assertEquals("none", state.noticeState)
        assertEquals(0L, state.lastNoticeAt)
    }

    @Test
    fun replayPreservesBriefRecoveryAndReopenWhileIgnoringUnknownRecovery() {
        val opened = event(10)
        val base = OpsEventState(
            initialized = true,
            cursor = 10,
            active = mapOf(OpsPolicy.eventKey(opened) to opened),
            notified = mapOf(OpsPolicy.eventKey(opened) to 10L),
        )
        val newOpen = event(11, host = "gz", code = "service", service = "web")
        val recoverA = event(12, phase = "recovered")
        val recoverNew = event(13, host = "gz", code = "service", service = "web", phase = "recovered")
        val unknownRecover = event(14, host = "tw", phase = "recovered")
        val reopenA = event(15)
        val replay = listOf(newOpen, recoverA, recoverNew, unknownRecover, reopenA)
        val next = base.applyEvents(replay)
        assertEquals(15L, next.cursor)
        assertEquals(setOf(OpsPolicy.eventKey(opened)), next.active.keys)
        assertEquals(15L, next.active[OpsPolicy.eventKey(opened)]?.seq)
        assertTrue(next.notified.isEmpty())
        assertEquals(setOf(OpsPolicy.eventKey(newOpen)), next.recovered.keys)
        assertEquals(13L, next.recovered[OpsPolicy.eventKey(newOpen)]?.seq)
        assertFalse(next.recovered.containsKey(OpsPolicy.eventKey(unknownRecover)))

        // Duplicate or older events never advance state or fabricate changes.
        val unchanged = next.applyEvents(listOf(event(15, phase = "recovered")))
        assertEquals(next, unchanged)
    }

    @Test
    fun noticePlanCoalescesQuietRecoveryRepeatAndExpectedOffline() {
        val opened = event(5, host = "ca", code = "offline")
        val key = OpsPolicy.eventKey(opened)
        val initial = OpsEventState(
            initialized = true,
            cursor = 5,
            active = mapOf(key to opened),
        )
        val prefs = enabledPrefs(repeatMin = 30)

        val quiet = planNotice(initial, prefs, 1000, canDeliver = true, quiet = true, expectedOffline = false)
        assertEquals(OpsNoticeAction.NONE, quiet.action)
        assertTrue(quiet.state.notified.isEmpty())
        val quietRecovery = planNotice(
            OpsEventState(
                initialized = true,
                cursor = 6,
                recovered = mapOf(key to event(6, phase = "recovered")),
                noticeState = "open",
            ),
            prefs,
            2000,
            canDeliver = true,
            quiet = true,
            expectedOffline = false,
        )
        assertEquals(OpsNoticeAction.NONE, quietRecovery.action)
        assertTrue(quietRecovery.state.recovered.isNotEmpty())

        val first = planNotice(initial, prefs, 1000, canDeliver = true, quiet = false, expectedOffline = false)
        assertEquals(OpsNoticeAction.POST_OPEN, first.action)
        assertEquals(5L, first.state.notified[key])
        assertEquals(1000L, first.state.lastNoticeAt)
        assertEquals("open", first.state.noticeState)
        val notifyOff = planNotice(first.state, prefs.copy(notify = false), 100000, true, false, false)
        assertEquals(OpsNoticeAction.NONE, notifyOff.action)
        assertTrue(notifyOff.state.notified.isNotEmpty())

        val earlyRepeat = planNotice(first.state, prefs, 1000 + 30 * 60 - 1, true, false, false)
        assertEquals(OpsNoticeAction.NONE, earlyRepeat.action)
        val dueRepeat = planNotice(first.state, prefs, 1000 + 30 * 60, true, false, false)
        assertEquals(OpsNoticeAction.POST_OPEN, dueRepeat.action)
        assertEquals(2800L, dueRepeat.state.lastNoticeAt)
        val once = planNotice(first.state, prefs.copy(repeatMin = 0), 1_000_000, true, false, false)
        assertEquals(OpsNoticeAction.NONE, once.action)

        val recoveredState = first.state.applyEvents(
            listOf(event(6, host = "ca", code = "offline", phase = "recovered"))
        )
        assertEquals(OpsNoticeAction.NONE, planNotice(recoveredState, prefs, 3000, true, true, false).action)
        val recovery = planNotice(recoveredState, prefs, 3000, true, false, false)
        assertEquals(OpsNoticeAction.POST_RECOVERY, recovery.action)
        assertEquals("recovery", recovery.state.noticeState)
        assertTrue(recovery.state.recovered.isEmpty())
        assertEquals(
            OpsNoticeAction.NONE,
            planNotice(recovery.state, prefs, 4000, true, false, false).action,
        )

        val gone = first.state.applyEvents(
            listOf(event(6, host = "ca", code = "offline", phase = "recovered"))
        )
        val cancelled = planNotice(gone, prefs, 3000, true, false, false)
        assertEquals(OpsNoticeAction.POST_RECOVERY, cancelled.action)
    }

    @Test
    fun expectedOfflineHoldsOnlyStaleAndRealertsAfterWindowEnds() {
        val stale = event(5, code = "stale")
        val offline = event(6, host = "gz", code = "offline")
        val staleKey = OpsPolicy.eventKey(stale)
        val offlineKey = OpsPolicy.eventKey(offline)
        val state = OpsEventState(
            initialized = true,
            cursor = 6,
            active = mapOf(staleKey to stale, offlineKey to offline),
            notified = mapOf(staleKey to 5L),
            noticeState = "open",
            lastNoticeAt = 1000,
        )
        val prefs = enabledPrefs()
        val held = planNotice(state, prefs, 1000, true, false, expectedOffline = true)
        // The non-stale open still alerts; stale remains active but loses its delivered marker.
        assertEquals(OpsNoticeAction.POST_OPEN, held.action)
        assertFalse(held.state.notified.containsKey(staleKey))
        assertTrue(held.state.notified.containsKey(offlineKey))
        assertTrue(held.state.active.containsKey(staleKey))

        val onlyStale = OpsEventState(
            initialized = true,
            cursor = 5,
            active = mapOf(staleKey to stale),
            notified = mapOf(staleKey to 5L),
            noticeState = "open",
            lastNoticeAt = 1000,
        )
        val suppressed = planNotice(onlyStale, prefs, 1500, true, false, expectedOffline = true)
        assertEquals(OpsNoticeAction.CANCEL, suppressed.action)
        assertTrue(suppressed.state.active.containsKey(staleKey))
        assertFalse(suppressed.state.notified.containsKey(staleKey))
        val afterWindow = planNotice(suppressed.state, prefs, 2000, true, false, expectedOffline = false)
        assertEquals(OpsNoticeAction.POST_OPEN, afterWindow.action)
        assertEquals(5L, afterWindow.state.notified[staleKey])

        val staleRecovered = OpsEventState(
            initialized = true,
            cursor = 6,
            active = emptyMap(),
            recovered = mapOf(staleKey to event(6, code = "stale", phase = "recovered")),
            noticeState = "none",
        )
        val suppressedRecovery = planNotice(staleRecovered, prefs, 1500, true, false, expectedOffline = true)
        assertEquals(OpsNoticeAction.NONE, suppressedRecovery.action)
        assertTrue(suppressedRecovery.state.recovered.isEmpty())
    }

    @Test
    fun eventKeySeparatesHostsCodesServicesAndGroups() {
        val base = OpsPolicy.eventKey("ca", "service", "web", null)
        assertEquals(base, OpsPolicy.eventKey("ca", "service", "web", null))
        assertFalse(base == OpsPolicy.eventKey("ca", "service", "api", null))
        assertFalse(base == OpsPolicy.eventKey("ca", "offline", "web", null))
        assertFalse(base == OpsPolicy.eventKey("gz", "service", "web", null))
        assertFalse(
            OpsPolicy.eventKey("ca", "backup_failed", null, "site") ==
                OpsPolicy.eventKey("ca", "backup_failed", null, "release")
        )
    }
}
