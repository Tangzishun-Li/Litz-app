package site.litzs.pulse

import site.litzs.pulse.data.Pairing
import org.junit.Assert.*
import org.junit.Test

class PairingTest {
    private val saved = Pairing("https://example.org/pulse", "first-device-token", "123456")

    @Test
    fun sameOriginCanReuseMaskedToken() {
        val edited = Pairing.fromFields("https://example.org/pulse/", "", "123 456", "", "", saved)
        assertEquals(saved, edited)
    }

    @Test
    fun changingHostOrPortRequiresItsOwnToken() {
        for (address in listOf("https://other.example/pulse", "https://example.org:444/pulse")) {
            assertTrue(runCatching { Pairing.fromFields(address, "", "", "", "", saved) }.isFailure)
            assertEquals("new-token", Pairing.fromFields(address, "new-token", "", "", "", saved).token)
        }
    }
}
