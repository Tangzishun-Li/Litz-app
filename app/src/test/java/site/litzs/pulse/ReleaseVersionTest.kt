package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.Releases

class ReleaseVersionTest {
    @Test fun acceptsPatchAndMultiDigitUpdates() {
        for ((next, current) in listOf("5.1.1" to "5.1", "5.10" to "5.9.99",
            "6.0" to "5.12.9", "5.2.10" to "5.2.2")) {
            assertTrue(next, Releases.newer(next, current))
            assertFalse(current, Releases.newer(current, next))
        }
    }

    @Test fun doesNotLoopOrOfferUnrecognizedTags() {
        assertFalse(Releases.newer("5.1", "5.1.0"))
        assertFalse(Releases.newer("5.1.0", "5.1"))
        for (bad in listOf("5", "5.1.2.1", "5.2-beta", "", "6.x", "6.-1", " 6.0", "100000.1")) {
            assertFalse(bad, Releases.newer(bad, "5.1"))
            assertFalse(bad, Releases.newer("6.0", bad))
        }
    }
}
