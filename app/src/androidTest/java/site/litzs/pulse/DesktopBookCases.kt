package site.litzs.pulse

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.junit.Assert.*
import site.litzs.pulse.data.*

/** Invoked by the registered ReadingLibraryTest, using only its sandbox volumes. */
internal suspend fun verifyDesktopBookApproval(c: Context, a: Volume, b: Volume) {
    val routes = ServiceRoutes.from("https://books.invalid")
    assertTrue(DesktopBooks.inScope(true, routes.edge, routes))
    assertFalse(DesktopBooks.inScope(false, routes.edge, routes))
    assertFalse(DesktopBooks.inScope(true, "https://other.invalid", routes))
    assertTrue(DesktopBooks.eligible(a))
    assertFalse(DesktopBooks.eligible(a.copy(syncBook = false)))
    assertFalse(DesktopBooks.eligible(a.copy(secret = true)))
    assertFalse(DesktopBooks.eligible(a.copy(archived = true)))
    assertEquals(0L, DesktopBooks.limit("../txt"))

    val outer = File.createTempFile("synthetic-", ".enc", c.cacheDir)
    val master = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val box = DesktopBookBox
    try {
        LibraryBooks.saveOriginal(c, a, outer, master)
        val source = BlobId.identify(ReaderStore.file(c, a.id))
        val ref = BlobId.identify(outer)
        val book = DesktopOriginal("a".repeat(64), ref, a.id, "txt", a.title, source.size)
        val objectKey = box.objectKey(outer, ref, master)
        assertFalse(master.contentEquals(objectKey))
        fun pair() = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        val windows = pair()
        val mac = pair()
        fun request(pair: KeyPair, digit: String) = BookRequest.parse(JSONObject()
            .put("device", digit.repeat(16)).put("session", digit.repeat(32)).put("expires", 2000)
            .put("public", box.encode(box.publicPoint(pair.public as ECPublicKey))))
        val win = request(windows, "1")
        val other = request(mac, "2")
        assertNotEquals(win.fingerprint, other.fingerprint)
        fun allow(target: BookRequest = win, confirmed: Boolean = true, now: Long = 1000) =
            box.seal(target, book, source.id, objectKey, confirmed, now)
        assertTrue(runCatching { allow(confirmed = false) }.isFailure)
        assertTrue(runCatching { allow(now = 2000) }.isFailure)
        assertTrue(runCatching { allow(win.copy(file = ref)) }.isFailure)
        assertTrue(runCatching { box.seal(win, book.copy(id = b.id), source.id, objectKey, true, 1000) }.isFailure)
        val grant = allow()
        assertTrue(grant.toString().toByteArray().size <= 4096)
        assertFalse(grant.toString().contains(b.id))
        assertFalse(grant.toString().contains(a.title))
        assertFalse(grant.toString().contains(box.encode(master)))
        assertEquals("revoke", win.command("revoke").getString("action"))
        assertEquals(win.session, win.command("revoke").getString("session"))
        assertFalse(win.command("revoke").has("box"))

        fun open(receiver: KeyPair, target: BookRequest, blob: BlobId = ref): JSONObject {
            val peer = grant.getString("peer")
            val encoded = receiver.public.encoded.copyOf()
            box.decode(peer).copyInto(encoded, encoded.size - 65)
            val publicKey = java.security.KeyFactory.getInstance("EC").generatePublic(
                java.security.spec.X509EncodedKeySpec(encoded))
            val secret = KeyAgreement.getInstance("ECDH").run {
                init(receiver.private)
                doPhase(publicKey, true)
                generateSecret()
            }
            val aad = box.context(target, peer, blob)
            val nonce = box.decode(grant.getString("nonce"))
            val key = box.wrappingKey(secret, nonce, aad)
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
                JSONObject(doFinal(box.decode(grant.getString("box"))).decodeToString())
            }
        }
        assertTrue(runCatching { open(mac, win) }.isFailure)
        assertTrue(runCatching { open(windows, other) }.isFailure)
        assertTrue(runCatching { open(windows, win, ref.copy(size = ref.size + 1)) }.isFailure)
        val fields = open(windows, win)
        assertEquals(source.id, fields.getString("hash"))
        assertEquals(source.size, fields.getLong("length"))
        assertEquals(a.title, fields.getString("title"))
        assertEquals(5, fields.length())
        // Independently check that ArchiveCipher actually used the delegated key.
        ZipInputStream(outer.inputStream()).use { zip ->
            assertEquals("litz-v1.enc", requireNotNull(zip.nextEntry).name)
            val input = DataInputStream(zip)
            val header = ByteArray(32).also { input.readFully(it) }
            val count = input.readInt()
            val segment = ByteArray(count + 16).also { input.readFully(it) }
            val iv = ByteBuffer.allocate(12).put(header, 24, 8).putInt(0).array()
            val decrypted = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(box.decode(fields.getString("key")), "AES"),
                    GCMParameterSpec(128, iv))
                updateAAD(header)
                updateAAD(ByteBuffer.allocate(8).putInt(0).putInt(count).array())
                doFinal(segment)
            }
            assertArrayEquals("PK".toByteArray(), decrypted.copyOf(2))
        }
        outer.appendBytes(byteArrayOf(1))
        assertTrue(runCatching { box.objectKey(outer, ref, master) }.isFailure)
    } finally {
        outer.delete()
        master.fill(0)
    }
}
