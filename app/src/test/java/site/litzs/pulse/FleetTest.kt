package site.litzs.pulse

import site.litzs.pulse.data.DesktopRoute
import site.litzs.pulse.data.Freshness
import site.litzs.pulse.data.Fleet
import site.litzs.pulse.data.NodeSample
import site.litzs.pulse.data.RouteFreshness
import site.litzs.pulse.data.freshness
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
}
