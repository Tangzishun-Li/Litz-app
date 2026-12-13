package site.litzs.pulse

import site.litzs.pulse.data.Fleet
import site.litzs.pulse.data.NodeSample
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

    private val fleet = Fleet(1000, emptyMap())
    private val sample = NodeSample(965, 0.0, 2, 20.0, 2.0, 30.0, 40.0, 0.0, 0.0, 80, emptyList())

    @Test
    fun heartbeatExpiresIndependentlyForEachNode() {
        assertTrue(fleet.live(sample))
        assertFalse(fleet.live(sample.copy(seen = 964)))
        assertFalse(fleet.live(null))
        assertFalse(fleet.live(sample.copy(seen = 1001)))
    }
}
