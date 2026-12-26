package site.litzs.pulse

import site.litzs.pulse.data.DesktopRoute
import site.litzs.pulse.data.Freshness
import site.litzs.pulse.data.Fleet
import site.litzs.pulse.data.HostTraffic
import site.litzs.pulse.data.receiptClock
import site.litzs.pulse.data.nextStatusDelayMillis
import site.litzs.pulse.data.trafficDetails
import site.litzs.pulse.data.FleetReceiptEffect
import site.litzs.pulse.data.FleetSaveResult
import site.litzs.pulse.data.NodeSample
import site.litzs.pulse.data.Pairing
import site.litzs.pulse.data.RouteFreshness
import site.litzs.pulse.data.QuotaScope
import site.litzs.pulse.data.applied
import site.litzs.pulse.data.clockAt
import site.litzs.pulse.data.fleetSaveCommitAllowed
import site.litzs.pulse.data.fleetSaveResult
import site.litzs.pulse.data.freshness
import site.litzs.pulse.data.receiptEffect
import site.litzs.pulse.data.resourceDetails
import site.litzs.pulse.data.sampleFreshness
import site.litzs.pulse.data.serverTimeFromHttpDate
import org.junit.Assert.*
import org.junit.Test

class FleetTest {
    @Test
    fun rustDeskDistinguishesOfflineAndUnavailable() {
        val route =
            site.litzs.pulse.data.DesktopRoute("123456789", "example.org", "", true, 100, 100)
        assertEquals(true, route.statusAt(135))
        assertNull(route.statusAt(136))
        assertEquals(false, route.copy(online = false).statusAt(101))
        assertNull(route.copy(online = null).statusAt(101))
        assertNull(route.statusAt(99))
    }

    @Test
    fun rustDeskRouteSeparatesOnlineOfflineExpiredAndUnknown() {
        val route = DesktopRoute("123456789", "example.org", "", true, 100, 100)
        assertEquals(RouteFreshness.Online, route.freshness(135))
        assertEquals(RouteFreshness.Stale, route.freshness(136))
        assertEquals(RouteFreshness.Offline, route.copy(online = false).freshness(101))
        assertEquals(RouteFreshness.Missing, route.copy(online = null).freshness(101))
        assertEquals(RouteFreshness.Missing, route.freshness(0))
        assertEquals(RouteFreshness.Missing, route.copy(checked = 0).freshness(101))
    }

    private val fleet = Fleet(1000, emptyMap())
    private val sample = NodeSample(965, 0.0, 2, 20.0, 2.0, 30.0, 40.0, 0.0, 0.0, 80, emptyList())

    @Test
    fun heartbeatExpiresIndependentlyForEachNode() {
        assertTrue(fleet.live(sample))
        assertFalse(fleet.live(sample.copy(seen = 964)))
        assertFalse(fleet.live(null))
        assertFalse(fleet.live(sample.copy(seen = 1001)))
    }

    @Test
    fun realZeroNoDataExpiredAndConfirmedOfflineAreDistinct() {
        val zero = sample.copy(cpu = 0.0, memory = 0.0, disk = 0.0)
        assertEquals(Freshness.Valid, zero.freshness(1000))
        assertTrue(Fleet(1000, mapOf("zero" to zero)).live(zero))

        val missing = NodeSample(
            0, 0.0, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, emptyList(),
            cpuKnown = false, memoryKnown = false, diskKnown = false,
        )
        assertEquals(Freshness.Missing, missing.freshness(1000))
        assertFalse(Fleet(1000, mapOf("missing" to missing)).live(missing))
        assertEquals(Freshness.Missing, missing.copy(seen = 995).freshness(1000))

        val stale = sample.copy(seen = 964)
        assertEquals(Freshness.Stale, stale.freshness(1000))
        assertFalse(Fleet(1000, mapOf("stale" to stale)).live(stale))

        assertEquals(Freshness.Offline, sample.copy(online = false).freshness(1000))
        assertEquals(Freshness.Offline, sample.copy(status = "offline").freshness(1000))
        assertEquals(Freshness.Missing, sample.copy(status = "missing").freshness(1000))
        assertEquals(Freshness.Stale, sample.copy(status = "stale").freshness(1000))
        assertEquals(Freshness.Missing, sample.freshness(0))
        assertEquals(Freshness.Valid, sample.copy(seen = 1000).freshness(1000))
        assertEquals(Freshness.Stale, sample.copy(seen = 1001).freshness(1000))
    }

    @Test
    fun partialFleetKeepsPerHostCausesWithoutTurningAllHostsOffline() {
        val fleet = Fleet(
            1000,
            mapOf(
                "seoul" to sample.copy(status = "missing", cpuKnown = false, memoryKnown = false),
                "linux" to sample.copy(seen = 990, online = true),
                "node" to sample.copy(seen = 990, online = false),
            ),
            hubMissing = true,
            localMissing = true,
        )
        assertTrue(fleet.partial)
        assertEquals(Freshness.Missing, fleet.nodes["seoul"]!!.freshness(1000))
        assertEquals(Freshness.Valid, fleet.nodes["linux"]!!.freshness(1000))
        assertEquals(Freshness.Offline, fleet.nodes["node"]!!.freshness(1000))
        assertTrue(fleet.live(fleet.nodes["linux"]))
        assertFalse(fleet.live(fleet.nodes["node"]))
        assertFalse(fleet.live(fleet.nodes["seoul"]))
    }

    @Test
    fun resourceDetailsSeparateKnownZerosFromLegacyMissingFields() {
        val legacy = NodeSample(
            seen = 995, cpu = 10.0, cores = 0, memory = 20.0, memoryGb = 0.0,
            disk = 0.0, diskGb = 0.0, rx = 0.0, tx = 0.0, uptime = 0,
            history = emptyList(), cpuKnown = true, memoryKnown = true,
            diskKnown = false, coresKnown = false, memoryGbKnown = false,
            diskGbKnown = false, rxKnown = false, txKnown = false, uptimeKnown = false,
        )
        assertFalse(legacy.coresKnown)
        assertFalse(legacy.memoryGbKnown)
        assertFalse(legacy.diskKnown)
        assertFalse(legacy.diskGbKnown)
        assertFalse(legacy.uptimeKnown)
        val legacyRows = legacy.resourceDetails().toMap()
        assertEquals("未提供", legacyRows["处理器"])
        assertEquals("20.0% · 总量未提供", legacyRows["内存占用"])
        assertEquals("未提供", legacyRows["磁盘占用"])
        assertEquals("未提供", legacyRows["持续运行"])
        assertFalse(legacyRows.values.any { it.contains("0 核") || it.contains("/ 0.00 GiB") || it.contains("/ 0.0 GiB") || it.contains("0 天 0 小时") })

        val partialOld = NodeSample(
            seen = 995, cpu = 10.0, cores = 0, memory = 40.0, memoryGb = 0.0,
            disk = 29.0, diskGb = 0.0, rx = 0.0, tx = 0.0, uptime = 0,
            history = emptyList(), cpuKnown = true, memoryKnown = true,
            diskKnown = true, coresKnown = false, memoryGbKnown = false,
            diskGbKnown = false, rxKnown = false, txKnown = false, uptimeKnown = false,
        )
        val partialRows = partialOld.resourceDetails().toMap()
        assertEquals("未提供", partialRows["处理器"])
        assertEquals("40.0% · 总量未提供", partialRows["内存占用"])
        assertEquals("29.0% · 总量未提供", partialRows["磁盘占用"])
        assertEquals("未提供", partialRows["持续运行"])

        val totalOnly = NodeSample(
            seen = 995, cpu = 10.0, cores = 0, memory = 0.0, memoryGb = 8.0,
            disk = 0.0, diskGb = 100.0, rx = 0.0, tx = 0.0, uptime = 0,
            history = emptyList(), cpuKnown = true, memoryKnown = false,
            diskKnown = false, coresKnown = false, memoryGbKnown = true,
            diskGbKnown = true, rxKnown = false, txKnown = false, uptimeKnown = false,
        )
        val totalRows = totalOnly.resourceDetails().toMap()
        assertEquals("总量 8.00 GiB · 占比未提供", totalRows["内存占用"])
        assertEquals("总量 100.0 GiB · 占比未提供", totalRows["磁盘占用"])

        val zeros = NodeSample(
            seen = 995, cpu = 0.0, cores = 0, memory = 0.0, memoryGb = 0.0,
            disk = 0.0, diskGb = 0.0, rx = 0.0, tx = 0.0, uptime = 0,
            history = emptyList(), cpuKnown = true, memoryKnown = true,
            diskKnown = true, coresKnown = true, memoryGbKnown = true,
            diskGbKnown = true, rxKnown = true, txKnown = true, uptimeKnown = true,
        )
        assertTrue(zeros.coresKnown && zeros.memoryKnown && zeros.memoryGbKnown)
        assertTrue(zeros.diskKnown && zeros.diskGbKnown && zeros.uptimeKnown)
        val zeroRows = zeros.resourceDetails().toMap()
        assertEquals("0 核", zeroRows["处理器"])
        assertEquals("0.00 / 0.00 GiB", zeroRows["内存占用"])
        assertEquals("0.0 / 0.0 GiB", zeroRows["磁盘占用"])
        assertEquals("0 天 0 小时 0 分钟", zeroRows["持续运行"])

        val populated = NodeSample(
            seen = 995, cpu = 10.0, cores = 4, memory = 50.0, memoryGb = 8.0,
            disk = 25.0, diskGb = 100.0, rx = 0.0, tx = 0.0, uptime = 90061,
            history = emptyList(), cpuKnown = true, memoryKnown = true,
            diskKnown = true, coresKnown = true, memoryGbKnown = true,
            diskGbKnown = true, rxKnown = true, txKnown = true, uptimeKnown = true,
        )
        val populatedRows = populated.resourceDetails().toMap()
        assertEquals("4 核", populatedRows["处理器"])
        assertEquals("4.00 / 8.00 GiB", populatedRows["内存占用"])
        assertEquals("25.0 / 100.0 GiB", populatedRows["磁盘占用"])
        assertEquals("1 天 1 小时 1 分钟", populatedRows["持续运行"])
    }

    @Test
    fun cachedFleetRollsAtBeijingMidnightWithoutRestartingTheLiveClock() {
        val midnight = 20_000L * 86_400L - 28_800L
        val traffic = HostTraffic(4096, 8192, midnight - 3600, 1024, 2048)
        val node = NodeSample(midnight - 120, 10.0, 2, 20.0, 2.0, 30.0, 40.0,
            0.0, 0.0, 80, emptyList(), traffic = traffic)
        val fleet = Fleet(midnight - 90, mapOf("seoul" to node), receivedElapsed = 1_000L, cached = true)
        val before = fleet.receiptClock(90_999L)
        val after = fleet.receiptClock(91_000L)
        assertTrue(before.expired && after.expired)
        assertEquals(1L, before.secondsToBeijingMidnight())
        assertEquals(86_400L, after.secondsToBeijingMidnight())
        assertEquals(midnight, after.trafficReference)
        assertEquals("1.0 KiB", node.trafficDetails(before.trafficReference).toMap()["今日接收"])
        val rows = node.trafficDetails(after.trafficReference).toMap()
        assertEquals("未记录", rows["今日接收"])
        assertEquals("未记录", rows["今日发送"])
        assertEquals("4.0 KiB", rows["累计接收"])
        assertEquals("8.0 KiB", rows["累计发送"])
        assertFalse(traffic.current(midnight - 120, midnight + 86_400))
        assertFalse(traffic.copy(since = midnight).current(midnight, midnight))
        assertTrue(traffic.copy(since = midnight).current(midnight + 1, midnight + 1))
        assertEquals(0L, fleet.receiptClock(5L).trafficReference)
        assertNull(fleet.copy(receivedElapsed = 0L).receiptClock(91_000L).secondsToBeijingMidnight())
    }

    @Test
    fun localRedrawStopsAtCacheExpiryAndDoesNotUsePhoneTime() {
        val node = NodeSample(995, 10.0, 2, 20.0, 2.0, 30.0, 40.0, 0.0, 0.0, 80, emptyList())
        val fleet = Fleet(1000, mapOf("seoul" to node), receivedElapsed = 23_000L)
        assertEquals(31_000L, fleet.nextStatusDelayMillis(23_000L))
        assertEquals(1L, fleet.nextStatusDelayMillis(53_999L))
        assertEquals(30_000L, fleet.nextStatusDelayMillis(54_000L))
        assertEquals(1L, fleet.nextStatusDelayMillis(83_999L))
        assertNull(fleet.nextStatusDelayMillis(84_000L))
        assertNull(fleet.copy(cached = true).nextStatusDelayMillis(23_000L))
        assertNull(fleet.copy(now = 0L).nextStatusDelayMillis(23_000L))
        assertNull(fleet.nextStatusDelayMillis(22_999L))
    }

    @Test
    fun fleetFreshnessUsesServerTimeWithLocalElapsedAndNeverStaysFreshForever() {
        val sample = NodeSample(995, 10.0, 2, 20.0, 2.0, 30.0, 40.0, 0.0, 0.0, 80, emptyList())
        val fleet = Fleet(1000, mapOf("seoul" to sample))
        assertEquals(1000L, fleet.clockAt().reference)
        assertEquals(1030L, fleet.clockAt(30).reference)
        assertEquals(1000L, fleet.clockAt(-20).reference)
        assertFalse(fleet.clockAt(60).expired)
        assertTrue(fleet.clockAt(61).expired)
        assertEquals(Freshness.Valid, fleet.sampleFreshness(sample, 30))
        assertEquals(Freshness.Stale, fleet.sampleFreshness(sample, 31))
        assertTrue(fleet.live(sample))
        assertFalse(fleet.live(sample, 31))

        val unknownClock = Fleet(0, mapOf("seoul" to sample))
        assertEquals(0L, unknownClock.clockAt(0).reference)
        assertTrue(unknownClock.clockAt(0).expired)
        assertEquals(Freshness.Missing, unknownClock.sampleFreshness(sample, 0))
        assertFalse(unknownClock.live(sample, 0))
    }

    @Test
    fun partialServerDateAndRejectedReportsNeverSelfCertifyFreshnessOrReceipt() {
        assertEquals(
            java.time.Instant.parse("2026-12-23T20:45:00Z").epochSecond,
            serverTimeFromHttpDate("Wed, 23 Dec 2026 20:45:00 GMT"),
        )
        assertNull(serverTimeFromHttpDate(null))
        assertNull(serverTimeFromHttpDate(""))
        assertNull(serverTimeFromHttpDate("not-an-http-date"))

        assertEquals(FleetSaveResult.Advanced, fleetSaveResult(1000, 990))
        assertEquals(FleetSaveResult.Accepted, fleetSaveResult(1000, 1000))
        assertEquals(FleetSaveResult.Rejected, fleetSaveResult(990, 1000))
        assertEquals(FleetSaveResult.Accepted, fleetSaveResult(0, 1000))
        assertEquals(FleetSaveResult.Advanced, fleetSaveResult(1000, 0))

        assertEquals(FleetReceiptEffect.RefreshFresh, FleetSaveResult.Advanced.receiptEffect(1000))
        assertEquals(FleetReceiptEffect.Keep, FleetSaveResult.Accepted.receiptEffect(1000))
        assertEquals(FleetReceiptEffect.ClearFresh, FleetSaveResult.Accepted.receiptEffect(0))
        assertEquals(FleetReceiptEffect.Keep, FleetSaveResult.Rejected.receiptEffect(1000))
        assertEquals(FleetReceiptEffect.Keep, FleetSaveResult.Rejected.receiptEffect(0))

        val sample = NodeSample(995, 10.0, 2, 20.0, 2.0, 30.0, 40.0, 0.0, 0.0, 80, emptyList())
        val dated = Fleet(1000, mapOf("seoul" to sample))
        assertEquals(Freshness.Valid, dated.sampleFreshness(sample, 30))
        assertEquals(Freshness.Stale, dated.sampleFreshness(sample, 31))
        val unknown = Fleet(0, mapOf("seoul" to sample))
        assertEquals(Freshness.Missing, unknown.sampleFreshness(sample, 0))
        assertNotEquals(Freshness.Stale, unknown.sampleFreshness(sample, 0))
        assertTrue(unknown.clockAt(0).expired)
        assertFalse(unknown.live(sample, 0))
    }

    @Test
    fun fleetCommitRequiresModuleProfileBindingAndAuthEpoch() {
        val profile = Pairing("https://test.invalid/pulse", "fixture-token", "123456")
        val scope = QuotaScope(profile, "fixture-phone", 4L)
        assertTrue(
            fleetSaveCommitAllowed(true, profile, profile, scope, profile, "fixture-phone", 4L)
        )
        assertFalse(
            fleetSaveCommitAllowed(false, profile, profile, scope, profile, "fixture-phone", 4L)
        )
        assertFalse(
            fleetSaveCommitAllowed(
                true,
                profile,
                profile.copy(token = "other-token"),
                scope,
                profile.copy(token = "other-token"),
                "fixture-phone",
                4L,
            )
        )
        assertFalse(
            fleetSaveCommitAllowed(true, profile, null, scope, null, "fixture-phone", 4L)
        )
        assertFalse(
            fleetSaveCommitAllowed(true, profile, profile, scope, profile, "other-phone", 4L)
        )
        assertFalse(
            fleetSaveCommitAllowed(true, profile, profile, scope, profile, "fixture-phone", 5L)
        )
        assertFalse(
            fleetSaveCommitAllowed(
                true,
                profile,
                profile,
                scope,
                profile,
                "fixture-phone",
                4L,
                expectedRevision = 1,
                currentRevision = 2,
            )
        )
        assertFalse(
            fleetSaveCommitAllowed(
                true,
                profile,
                profile,
                scope,
                profile,
                "fixture-phone",
                4L,
                expectedRevision = 1,
                currentRevision = 1,
                attemptActive = false,
            )
        )
        assertTrue(
            fleetSaveCommitAllowed(
                true,
                profile,
                profile,
                scope,
                profile,
                "fixture-phone",
                4L,
                expectedRevision = 1,
                currentRevision = 1,
                attemptActive = true,
            )
        )
        assertTrue(
            fleetSaveCommitAllowed(true, profile, profile, null, profile, "ignored", 99L)
        )
        assertTrue(FleetSaveResult.Advanced.applied)
        assertTrue(FleetSaveResult.Accepted.applied)
        assertFalse(FleetSaveResult.Rejected.applied)
    }
}
