package site.litzs.pulse.data

import android.util.Base64
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

internal data class DesktopOriginal(
    val head: String, val file: BlobId, val id: String, val ext: String,
    val title: String, val length: Long
)

internal data class BookRequest(
    val device: String, val session: String, val publicKey: String, val expires: Long,
    val publication: String?, val deadlineMs: Long,
    val file: BlobId? = null, val head: String? = null
) {
    val fingerprint get() = MessageDigest.getInstance("SHA-256")
        .digest(DesktopBookBox.decode(publicKey)).take(8).joinToString("") { "%02x".format(it) }

    fun command(action: String) = JSONObject().put("v", 1).put("action", action)
        .put("device", device).put("session", session)

    fun pending(elapsedMs: Long) = file == null && publication != null && elapsedMs in 0L until deadlineMs

    // A re-query may shorten the original deadline, never renew an approval.
    fun reconfirm(latest: BookRequest?, elapsedMs: Long): BookRequest {
        if (latest == null || copy(deadlineMs = latest.deadlineMs) != latest ||
            !pending(elapsedMs) || !latest.pending(elapsedMs)) {
            throw LibraryIssue("申请、有效期或书库版本已变化，请刷新后重新核对")
        }
        return copy(deadlineMs = minOf(deadlineMs, latest.deadlineMs))
    }

    companion object {
        fun parse(row: JSONObject, serverTimeMs: Long, startedMs: Long, publication: String?): BookRequest? {
            require(serverTimeMs in 1L..253402300799999L && startedMs in 0L..(Long.MAX_VALUE - 1800000L))
            require(publication == null || publication.matches(Regex("[0-9a-f]{32}")))
            // Exclude only this expired or impossible interval, never the other
            // computers. Count transport time against the server's remaining TTL.
            val expires = strictInt(row.opt("expires")) ?: return null
            if (expires !in 1L..253402300799L) return null
            val remaining = expires * 1000L - serverTimeMs
            if (remaining !in 1L..1800000L) return null
            fun hex(key: String, length: Int) = (row.get(key) as String).also {
                require(it.length == length && it.matches(Regex("[0-9a-f]+")))
            }
            fun number(key: String): Long {
                val n = row.get(key)
                require(n is Int || n is Long)
                return (n as Number).toLong()
            }
            val key = row.get("public") as String
            val raw = DesktopBookBox.decode(key)
            require(raw.size == 65 && raw[0] == 4.toByte())
            val approved = row.has("blob")
            require(row.length() == if (approved) 7 else 4)
            return BookRequest(hex("device", 16), hex("session", 32), key, expires,
                publication, startedMs + remaining,
                if (approved) BlobId(hex("blob", 64), number("size")) else null,
                if (approved) hex("head", 64) else null)
        }
    }
}

/** The ephemeral recipient key is shown on both screens. No password, index,
 * master key or other books' keys are included in this projection. */
internal object DesktopBookBox {
    fun encode(data: ByteArray): String = Base64.encodeToString(data, Base64.NO_WRAP)
    fun decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP).also {
        require(encode(it) == text)
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(input)
        }

    fun publicPoint(key: ECPublicKey): ByteArray {
        fun coordinate(n: BigInteger): ByteArray {
            val raw = n.toByteArray()
            require(n.signum() >= 0 && n.bitLength() <= 256)
            return (ByteArray(32) + raw).takeLast(32).toByteArray()
        }
        return byteArrayOf(4) + coordinate(key.w.affineX) + coordinate(key.w.affineY)
    }

    fun context(target: BookRequest, peer: String, file: BlobId) = listOf(
        "litz-desktop-book-v1", target.device, target.session, target.expires.toString(),
        target.publicKey, peer, file.id, file.size.toString()
    ).joinToString("\n").toByteArray(Charsets.US_ASCII)

    // RFC 5869 HKDF-SHA256, exactly one 32-byte output block.
    fun wrappingKey(secret: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(salt, secret)
        return try { hmac(prk, info + byteArrayOf(1)) } finally { prk.fill(0) }
    }

    fun seal(target: BookRequest, book: DesktopOriginal, hash: String,
             key: ByteArray, confirmed: Boolean, elapsedMs: Long): JSONObject {
        require(confirmed && target.pending(elapsedMs) && key.size == 32)
        require(book.id.length == 32 && hash.matches(Regex("[0-9a-f]{64}")) && hash.startsWith(book.id))
        require(book.length in 1..DesktopBooks.limit(book.ext) && book.file.size <= DesktopBooks.CAP)
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val sender = pair.public as ECPublicKey
        val peer = encode(publicPoint(sender))
        val raw = decode(target.publicKey)
        require(raw.size == 65 && raw[0] == 4.toByte())
        val point = ECPoint(BigInteger(1, raw.copyOfRange(1, 33)), BigInteger(1, raw.copyOfRange(33, 65)))
        val recipient = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, sender.params))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(recipient, true)
            generateSecret()
        }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val aad = context(target, peer, book.file)
        val wrapping = try { wrappingKey(secret, nonce, aad) } finally { secret.fill(0) }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrapping, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
            }
            val fields = JSONObject().put("key", encode(key)).put("hash", hash)
                .put("length", book.length).put("ext", book.ext).put("title", book.title)
                .toString().toByteArray()
            val box = try { encode(cipher.doFinal(fields)) } finally { fields.fill(0) }
            return target.command("allow").put("public", target.publicKey).put("expires", target.expires)
                .put("publication", requireNotNull(target.publication))
                .put("head", book.head).put("blob", book.file.id).put("size", book.file.size)
                .put("peer", peer).put("nonce", encode(nonce)).put("box", box)
        } finally { wrapping.fill(0) }
    }
}
