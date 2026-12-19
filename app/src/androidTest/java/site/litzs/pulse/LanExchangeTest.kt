package site.litzs.pulse

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.sync.LanFrames
import site.litzs.pulse.sync.LanPeer

class LanExchangeTest {
    @Test fun chunkBoundariesAndHashMatchDesktopFormat() {
        val raw = ByteArray(165537) { (it and 255).toByte() }
        val framed = ByteArrayOutputStream()
        LanFrames.send(raw.inputStream(), DataOutputStream(framed)) { assertTrue(it <= raw.size) }
        val truncated = ByteArrayOutputStream()
        assertTrue(runCatching {
            LanFrames.send(raw.inputStream(), DataOutputStream(truncated), raw.size + 1L) {}
        }.isFailure)
        assertTrue(truncated.size() < framed.size())
        val data = framed.toByteArray()
        assertArrayEquals(byteArrayOf(0, 1, 0, 0), data.copyOfRange(0, 4))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(raw), data.takeLast(32).toByteArray())
        val output = ByteArrayOutputStream()
        LanFrames.receive(DataInputStream(data.inputStream()), output) {}
        assertArrayEquals(raw, output.toByteArray())
        for (bad in listOf(data.dropLast(1).toByteArray(), data.clone().also { it[6]++ },
                byteArrayOf(0, 1, 0, 1), byteArrayOf(-1, -1, -1, -1))) {
            assertTrue(runCatching {
                LanFrames.receive(DataInputStream(bad.inputStream()), ByteArrayOutputStream()) {}
            }.isFailure)
        }
    }

    @Test fun noHostnamePublicLoopbackOrMissingCapability() {
        for (host in listOf("example.invalid", "127.0.0.1", "203.0.113.5", "0.0.0.0", "192.168.1.3")) {
            assertNull(LanPeer.parse("LZ1|$host|8044|S|txt|" + "A".repeat(43) + "|invalid"))
        }
    }
}
