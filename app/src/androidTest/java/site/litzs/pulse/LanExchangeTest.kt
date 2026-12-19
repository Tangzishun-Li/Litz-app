package site.litzs.pulse

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.sync.LanFrames
import site.litzs.pulse.sync.LanPeer
import site.litzs.pulse.reader.cast.ReadingAddress

class LanExchangeTest {
    // Public DER only, generated with the desktop rcgen build for three synthetic
    // IP SANs. No private key exists in the fixture. Only the private IP may pass.
    private val certificate = "MIIBZTCCAQugAwIBAgIUEX6gujTs4CnyCuwsTpvmHyXbDOAwCgYIKoZIzj0EAwIwITEfMB0GA1UEAwwWcmNnZW4gc2VsZiBzaWduZWQgY2VydDAgFw03NTAxMDEwMDAwMDBaGA80MDk2MDEwMTAwMDAwMFowITEfMB0GA1UEAwwWcmNnZW4gc2VsZiBzaWduZWQgY2VydDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABAmMzuF4lPo3sQbLetUk6BnxgDQplK84-_fC4BJ2VwKsZPolgsFNewDesHJmvgIwByorGvEEFP0dGVxAoGlYsp2jHzAdMBsGA1UdEQQUMBKHBMCoTQiHBMsAcQWHBH8AAAEwCgYIKoZIzj0EAwIDSAAwRQIhAIPlWJHPxOTI3SzJx1om_55RMG6P8aMdPWT6lB10h1HcAiBLDd1tpNrLjj7cHdR5zap5TBZioU5b_o0VT9bPMGezKQ"

    @Test fun desktopCertificateBindsRoleFileAndPrivateSubnet() {
        val token = "A".repeat(43)
        fun ticket(ip: String, action: String, ext: String) = "LZ1|$ip|49801|$action|$ext|$token|$certificate"
        fun network(ip: String) = ReadingAddress(InetAddress.getByName(ip) as Inet4Address, 24, 123L)
        for (ext in listOf("epub", "mp3")) {
            for (action in listOf("S", "R")) {
                val text = ticket("192.168.77.8", action, ext)
                val peer = checkNotNull(LanPeer.parse(text))
                assertEquals(action == "S", peer.receiving)
                assertEquals(ext, peer.ext)
                assertArrayEquals(ByteArray(32), peer.token)
                assertTrue(peer.accepts(network("192.168.77.10")))
                assertFalse(peer.accepts(network("192.168.76.10")))
                assertNull(LanPeer.parse(text.replace(token, token.dropLast(2))))
                assertNull(LanPeer.parse(text.replace("|49801|", "|22|")))
            }
        }
        for (ip in listOf("203.0.113.5", "127.0.0.1", "192.168.77.9")) {
            assertNull(LanPeer.parse(ticket(ip, "R", "mp3")))
        }
        assertNull(LanPeer.parse(ticket("192.168.77.8", "R", "exe")))
    }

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
