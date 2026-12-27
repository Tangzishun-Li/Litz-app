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
    val scope = QuotaScope(Pairing(routes.hub, "synthetic", "", "", ""), "phone-a", 7L, 3)
    val owner = requireNotNull(DesktopBookOwner.from(routes, scope, true, true))
    assertNull(DesktopBookOwner.from(routes, scope, false, true))
    assertNull(DesktopBookOwner.from(routes, scope, true, false))
    assertNull(DesktopBookOwner.from(routes, scope.copy(pairing = null), true, true))
    assertFalse(owner.matches(DesktopBookOwner.from(routes, scope.copy(binding = "phone-b"), true, true)))
    assertFalse(owner.matches(DesktopBookOwner.from(routes.copy(), scope, true, true)))
    val renewed = requireNotNull(DesktopBookOwner.from(routes, scope.copy(authEpoch = 8), true, true))
    assertFalse(owner.matches(renewed))
    var current: DesktopBookOwner? = null
    var calls = 0
    val delayed = DesktopBookAccess(owner, { current }) { _, _, _ ->
        calls++
        current = if (calls == 1) null else renewed
        """{"v":1,"devices":[],"serverTimeMs":300000,"publication":null}""".toByteArray()
    }
    val closed = DesktopBooks(c, delayed)
    assertTrue(runCatching { closed.requests() }.exceptionOrNull() is LibraryIssue)
    assertEquals(0, calls)
    repeat(2) {
        current = owner
        assertTrue(runCatching { closed.requests() }.exceptionOrNull() is LibraryIssue)
        assertTrue(runCatching { closed.requests() }.exceptionOrNull() is LibraryIssue)
    }
    assertEquals(2, calls)
    val old = DesktopBooks(c, DesktopBookAccess(owner, { owner }) { _, _, _ -> throw LibraryHttp(404) })
    assertTrue((runCatching { old.requests() }.exceptionOrNull() as LibraryIssue).detail.contains("原有同步"))
    val outdated = DesktopBooks(c, DesktopBookAccess(owner, { owner }) { _, _, _ ->
        """{"v":1,"devices":[]}""".toByteArray()
    })
    assertTrue(runCatching { outdated.requests() }.exceptionOrNull() is LibraryIssue)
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
        val objectKey = DesktopBookFiles.verifiedKey(outer, book, source.id, master)
        verifyBookPayloads(c, a, b, book, source.id, master, outer)
        assertFalse(master.contentEquals(objectKey))
        fun pair() = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        val windows = pair()
        val mac = pair()
        fun request(pair: KeyPair, digit: String) = requireNotNull(BookRequest.parse(JSONObject()
            .put("device", digit.repeat(16)).put("session", digit.repeat(32)).put("expires", 2000)
            .put("public", box.encode(box.publicPoint(pair.public as ECPublicKey))),
            1_999_000L, 1000L, "c".repeat(32)))
        val win = request(windows, "1")
        val other = request(mac, "2")
        assertNotEquals(win.fingerprint, other.fingerprint)
        verifyBookTiming(c, owner, win, other)
        fun allow(target: BookRequest = win, confirmed: Boolean = true, now: Long = 1000) =
            box.seal(target, book, source.id, objectKey, confirmed, now)
        assertTrue(runCatching { allow(confirmed = false) }.isFailure)
        assertTrue(runCatching { allow(now = 2000) }.isFailure)
        assertTrue(runCatching { allow(win.copy(file = ref)) }.isFailure)
        assertTrue(runCatching { box.seal(win, book.copy(id = b.id), source.id, objectKey, true, 1000) }.isFailure)
        val grant = allow()
        assertTrue(grant.toString().toByteArray().size <= 4096)
        assertEquals(win.publication, grant.getString("publication"))
        assertFalse(grant.has("serverTimeMs") || grant.has("deadlineMs"))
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
        verifyApprovalFlow(c, a, b, win, owner, renewed, master, outer)
        objectKey.fill(0)
        outer.appendBytes(byteArrayOf(1))
        assertTrue(runCatching { DesktopBookFiles.verifiedKey(outer, book, source.id, master) }.isFailure)
    } finally {
        outer.delete()
        master.fill(0)
    }
}

private suspend fun verifyBookTiming(
    c: Context, owner: DesktopBookOwner, win: BookRequest, mac: BookRequest,
) {
    fun row(value: BookRequest, end: Any) = JSONObject().put("device", value.device)
        .put("session", value.session).put("public", value.publicKey).put("expires", end)
    val clientSeconds = 1_800_000_000L
    for (skew in listOf(-5L, 60L)) {
        val server = clientSeconds - skew
        var serverMs = server * 1000L
        var elapsed = 7000L
        val revoked = mutableListOf<String>()
        val access = DesktopBookAccess(owner, { owner }) { _, body, _ ->
            val command = JSONObject(requireNotNull(body).decodeToString())
            val result = JSONObject().put("v", 1)
            if (command.getString("action") == "list") {
                val rows = org.json.JSONArray()
                    .put(row(win, server + 1800))
                    .put(row(mac, server + 45).put("head", "a".repeat(64))
                        .put("blob", "b".repeat(64)).put("size", 123))
                val tooLong = serverMs / 1000L + 1801L
                for (bad in listOf(server, server - 1, tooLong, -1L, Long.MAX_VALUE, "1", 1.5, true)) {
                    rows.put(row(win, bad))
                }
                result.put("devices", rows).put("publication", win.publication).put("serverTimeMs", serverMs)
                elapsed += 250L // Transmission time must never be added to the TTL.
            } else {
                assertEquals("revoke", command.getString("action"))
                assertEquals(4, command.length())
                val id = command.getString("session")
                assertEquals(if (id == win.session) win.device else mac.device, command.getString("device"))
                revoked += id
                result.put("session", id)
            }
            result.toString().toByteArray()
        }
        val api = DesktopBooks(c, access) { elapsed }
        val first = api.requests()
        assertEquals(2, first.size)
        val pending = first.first()
        val approved = first.last()
        assertEquals(1_799_750L, pending.deadlineMs - elapsed)
        assertEquals(44_750L, approved.deadlineMs - elapsed)
        assertTrue(pending.pending(elapsed))
        assertFalse(approved.pending(elapsed))
        assertFalse(pending.pending(pending.deadlineMs))
        assertTrue(pending.pending(pending.deadlineMs - 1))
        assertFalse(pending.copy(publication = null).pending(elapsed))
        assertEquals(pending, pending.reconfirm(api.requests().first(), elapsed))
        serverMs += 44_999L
        val near = api.requests().last()
        assertTrue(near.deadlineMs <= elapsed)
        api.revoke(near) // A conservative timer must not hide the revoke action.
        serverMs += 1L
        val fresh = api.requests().single()
        assertTrue(pending.reconfirm(fresh, elapsed).deadlineMs < pending.deadlineMs)
        api.revoke(fresh) // Reject a still pending request with the same scoped command.
        assertEquals(listOf(mac.session, win.session), revoked)
        serverMs = Long.MAX_VALUE
        assertTrue(runCatching { api.requests() }.isFailure)
        serverMs = 0L
        assertTrue(runCatching { api.requests() }.isFailure)
    }
}

private suspend fun verifyBookPayloads(
    c: Context, a: Volume, b: Volume, book: DesktopOriginal, hash: String, master: ByteArray, valid: File,
) {
    val cache = java.nio.file.Files.createTempDirectory(c.cacheDir.toPath(), "book-test-").toFile()
    try {
        val abandoned = File(cache, "approval-1234.clear").apply { writeText("合成旧目录") }
        val unrelated = File(cache, "reader-5678.clear").apply { writeText("其他模块") }
        DesktopBookFiles.temporary(cache, ".clear") { active ->
            active.writeText("核对中")
            DesktopBookFiles.reap(cache)
            assertFalse(abandoned.exists())
            assertTrue(active.isFile && unrelated.isFile)
        }
        assertEquals(listOf(unrelated), cache.listFiles()!!.toList())
        unrelated.delete()
        val wrong = File(cache, "fixture.blob")
        suspend fun reject() {
            val candidate = book.copy(file = BlobId.identify(wrong))
            assertTrue(runCatching { DesktopBookFiles.verifiedKey(wrong, candidate, hash, master) }.isFailure)
            assertEquals(listOf(wrong), cache.listFiles()!!.toList())
        }
        LibraryBooks.saveOriginal(c, b, wrong, master)
        reject() // B is a valid authenticated object referenced by A.
        val bytes = ReaderStore.file(c, a.id).readBytes()
        for (variant in listOf("wrong hash", "wrong name", "too long", "extra")) {
            wrong.outputStream().use { dst ->
                ArchiveCipher.seal(dst, CharArray(0), master) { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry(if (variant == "wrong name") "other" else "original"))
                    zip.write(if (variant == "wrong hash") ByteArray(bytes.size) else bytes)
                    if (variant == "too long") zip.write(0)
                    zip.closeEntry()
                    if (variant == "extra") {
                        zip.putNextEntry(java.util.zip.ZipEntry("extra"))
                        zip.closeEntry()
                    }
                }
            }
            reject()
        }
        wrong.writeBytes(valid.readBytes().dropLast(8).toByteArray())
        reject()
        val payload = ZipInputStream(valid.inputStream()).use { zip ->
            requireNotNull(zip.nextEntry)
            zip.readBytes()
        }
        for (content in listOf(payload.copyOf(payload.size - 20),
            payload.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })) {
            java.util.zip.ZipOutputStream(wrong.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("litz-v1.enc"))
                zip.write(content)
                zip.closeEntry()
            }
            reject() // Fresh outer ZIP and digest, but missing or invalid final authenticated segment.
        }
        wrong.delete()
        assertTrue(runCatching {
            DesktopBookFiles.verifiedKey(valid, book.copy(length = Long.MAX_VALUE), hash, master)
        }.isFailure)
        assertTrue(cache.listFiles()!!.isEmpty())
    } finally {
        cache.listFiles()?.forEach { it.delete() }
        cache.delete()
    }
}

private suspend fun verifyApprovalFlow(
    c: Context, a: Volume, b: Volume, request: BookRequest, owner: DesktopBookOwner,
    renewed: DesktopBookOwner, master: ByteArray, original: File,
) {
    val password = "synthetic-books-only"
    val target = request.copy(deadlineMs = 1_701_000L)
    val index = File.createTempFile("synthetic-", ".index", c.cacheDir)
    val swapped = File.createTempFile("synthetic-", ".blob", c.cacheDir)
    try {
        LibraryBooks.saveOriginal(c, b, swapped, master)
        for (payload in listOf(swapped, original)) {
            val ref = BlobId.identify(payload)
            val row = JSONObject().put("id", a.id).put("kind", a.kind).put("title", a.title)
                .put("at", 1).put("file", ref.json())
            val root = JSONObject().put("version", 2).put("key", DesktopBookBox.encode(master))
                .put("books", org.json.JSONArray().put(row))
            LibraryBooks.saveIndex(index, root, password.toCharArray())
            val head = BlobId.identify(index)
            var current: DesktopBookOwner? = owner
            var approvals = 0
            var revoked = false
            var changeDuringBlock = false
            var republishDuringBlock = false
            var publication = target.publication
            val access = DesktopBookAccess(owner, { current }) { path, body, _ ->
                when (path) {
                    "/library/status" -> JSONObject().put("head", head.id).put("block", DesktopBookAccess.BLOCK)
                        .put("versions", org.json.JSONArray().put(JSONObject().put("head", head.id)
                            .put("size", head.size))).toString().toByteArray()
                    "/library/get/" + head.id + "/0" -> index.readBytes()
                    "/library/get/" + ref.id + "/0" -> {
                        if (changeDuringBlock) current = renewed
                        if (republishDuringBlock) publication = "d".repeat(32)
                        payload.readBytes()
                    }
                    "/library/desktop-books" -> {
                        val command = JSONObject(requireNotNull(body).decodeToString())
                        val result = JSONObject().put("v", 1)
                        when (command.getString("action")) {
                            "list" -> {
                                val rows = org.json.JSONArray()
                                if (!revoked) rows.put(JSONObject().put("device", target.device)
                                    .put("session", target.session).put("public", target.publicKey)
                                    .put("expires", target.expires))
                                result.put("devices", rows).put("serverTimeMs", 300_000L)
                                    .put("publication", publication)
                            }
                            "allow" -> {
                                approvals++
                                check(!revoked && command.getString("blob") == ref.id)
                                check(command.getString("publication") == publication)
                                result.put("session", target.session)
                            }
                            "revoke" -> {
                                revoked = true
                                result.put("session", target.session)
                            }
                            else -> error("Unexpected action")
                        }
                        result.toString().toByteArray()
                    }
                    else -> error("Unexpected path")
                }
            }
            val api = DesktopBooks(c, access) { 1000L }
            assertEquals(target, api.requests().single())
            val chosen = api.books(password).single()
            if (payload == swapped) {
                assertTrue(runCatching { api.allow(target, chosen, password, true) }.isFailure)
                assertEquals(0, approvals)
            } else {
                changeDuringBlock = true
                assertTrue(runCatching { api.allow(target, chosen, password, true) }.exceptionOrNull() is LibraryIssue)
                assertEquals(0, approvals)
                current = owner
                changeDuringBlock = false
                republishDuringBlock = true
                assertTrue(runCatching { api.allow(target, chosen, password, true) }.exceptionOrNull() is LibraryIssue)
                assertEquals(0, approvals)
                republishDuringBlock = false
                val refreshed = api.requests().single()
                api.allow(refreshed, chosen, password, true)
                api.revoke(refreshed.copy(file = ref, head = head.id))
                assertTrue(revoked && api.requests().isEmpty())
                assertTrue(runCatching { api.allow(target, chosen, password, true) }.isFailure)
                assertEquals(1, approvals)
            }
        }
    } finally {
        index.delete()
        swapped.delete()
    }
}
