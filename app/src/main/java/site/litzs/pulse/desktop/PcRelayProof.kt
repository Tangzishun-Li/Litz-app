package site.litzs.pulse.desktop

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Pure PC1 relay proof material. Secrets never appear in strings or logs. */
internal object PcRelayProof {
    private const val DOMAIN = "litz-pc-relay-v1\n"
    private val EPOCH = Regex("[0-9]{10}")
    private val NONCE = Regex("[0-9a-f]{32}")
    private val HEX64 = Regex("[0-9a-f]{64}")

    fun key(token: String, fingerprint: String): ByteArray {
        require(HEX64.matches(token) && HEX64.matches(fingerprint)) { "invalid relay key material" }
        val raw = decodeHex(token)
        return try {
            hmac(raw, (DOMAIN + fingerprint).toByteArray(Charsets.US_ASCII))
        } finally {
            raw.fill(0)
        }
    }

    fun requestProof(key: PcKey, op: PcRequest, epoch: String, nonce: String): String {
        require(EPOCH.matches(epoch) && NONCE.matches(nonce)) { "invalid relay challenge" }
        val message = "request\n${op.relay}\n$epoch\n$nonce".toByteArray(Charsets.US_ASCII)
        val relayKey = key.relayKey()
        return try {
            hmacHex(relayKey, message)
        } finally {
            relayKey.fill(0)
        }
    }

    fun requestBody(key: PcKey, op: PcRequest, epoch: String, nonce: String): String {
        val body = "pc1|${op.relay}|$epoch|$nonce|" + requestProof(key, op, epoch, nonce)
        check(body.all { it.code in 0x20..0x7e }) { "invalid relay body" }
        return body
    }

    fun resultProof(
        key: PcKey,
        op: PcRequest,
        epoch: String,
        nonce: String,
        http: Int,
        body: ByteArray,
    ): String {
        require(EPOCH.matches(epoch) && NONCE.matches(nonce) && http in 100..599) {
            "invalid relay result"
        }
        val prefix = "result\n${op.relay}\n$epoch\n$nonce\n$http\n".toByteArray(Charsets.US_ASCII)
        val relayKey = key.relayKey()
        return try {
            hmacHex(relayKey, prefix + body)
        } finally {
            relayKey.fill(0)
        }
    }

    fun verifyResult(
        key: PcKey,
        op: PcRequest,
        epoch: String,
        nonce: String,
        http: Int,
        body: ByteArray,
        proof: String?,
    ): Boolean {
        if (proof == null || !HEX64.matches(proof)) return false
        val expected = resultProof(key, op, epoch, nonce, http, body)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.US_ASCII),
            proof.toByteArray(Charsets.US_ASCII),
        )
    }

    fun validEpoch(epoch: String): Boolean = EPOCH.matches(epoch)

    fun validNonce(nonce: String): Boolean = NONCE.matches(nonce)

    fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        bytes.forEachIndexed { index, byte ->
            val value = byte.toInt() and 0xff
            out[index * 2] = digits[value ushr 4]
            out[index * 2 + 1] = digits[value and 0x0f]
        }
        return String(out)
    }

    private fun decodeHex(value: String): ByteArray {
        val out = ByteArray(value.length / 2)
        for (index in out.indices) {
            val high = Character.digit(value[index * 2], 16)
            val low = Character.digit(value[index * 2 + 1], 16)
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(message)
        }

    private fun hmacHex(key: ByteArray, message: ByteArray): String {
        val raw = hmac(key, message)
        return try {
            hex(raw)
        } finally {
            raw.fill(0)
        }
    }
}
