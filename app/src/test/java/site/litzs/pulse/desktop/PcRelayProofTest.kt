package site.litzs.pulse.desktop

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class PcRelayProofTest {
    private val token = "a1".repeat(32)
    private val fingerprint = "b2".repeat(32)
    private val epoch = "1700000100"
    private val nonce = "00112233445566778899aabbccddeeff"
    private val key = requireNotNull(PcKey.parse("LITZPC1|100.64.0.1|47126|$fingerprint|$token"))
    private val ok = """{"v":1,"code":"ok","rustdesk":"running","mode":"system"}"""

    private fun hmacHex(key: ByteArray, message: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun expectedKey(): ByteArray =
        hmacBytes(
            token.hexToBytes(),
            ("litz-pc-relay-v1\n" + fingerprint).toByteArray(Charsets.US_ASCII),
        )

    private fun hmacBytes(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { index ->
            substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

    private fun expectedRequestProof(op: String): String = hmacHex(
        expectedKey(),
        ("request\n$op\n$epoch\n$nonce").toByteArray(Charsets.US_ASCII),
    )

    private fun expectedResultProof(op: String, http: Int, body: ByteArray): String = hmacHex(
        expectedKey(),
        ("result\n$op\n$epoch\n$nonce\n$http\n").toByteArray(Charsets.US_ASCII) + body,
    )

    @Test fun requestBodyMatchesFrozenAsciiContractAndHidesPcIdentity() {
        assertEquals(
            "b5e7900af2a3a06653bede1c581a813461dd680dbcc025c2bc5d3ae63d5011a7",
            PcRelayProof.hex(expectedKey()),
        )
        val body = PcRelayProof.requestBody(key, PcRequest.STATUS, epoch, nonce)
        assertEquals(
            "pc1|status|1700000100|00112233445566778899aabbccddeeff|" +
                "43a3a721972a155cc44a2cb20120a1a24f053f3addc96fc35b99ef89423740d1",
            body,
        )
        val fields = body.split('|')
        assertEquals(5, fields.size)
        assertEquals("pc1", fields[0])
        assertEquals("status", fields[1])
        assertTrue(fields[2].matches(Regex("[0-9]{10}")))
        assertTrue(fields[3].matches(Regex("[0-9a-f]{32}")))
        assertTrue(fields[4].matches(Regex("[0-9a-f]{64}")))
        assertEquals(fields[4], PcRelayProof.requestProof(key, PcRequest.STATUS, epoch, nonce))
        assertFalse(body.contains('\n'))
        assertFalse(body.contains('\r'))
        assertEquals(body, body.toByteArray(Charsets.US_ASCII).toString(Charsets.US_ASCII))
        assertFalse(body.contains(token))
        assertFalse(body.contains(fingerprint))
        assertFalse(body.contains("100.64.0.1"))
        assertEquals(listOf("status", "start", "system", "tun"), PcRequest.entries.map { it.relay })
        for (op in PcRequest.entries) {
            val value = PcRelayProof.requestBody(key, op, epoch, nonce)
            val parts = value.split('|')
            assertEquals("pc1", parts[0])
            assertEquals(op.relay, parts[1])
            assertEquals(epoch, parts[2])
            assertEquals(nonce, parts[3])
            assertEquals(expectedRequestProof(op.relay), parts[4])
            assertFalse(value.contains('\n'))
        }
    }

    @Test fun resultProofCoversStatusRawUtf8BytesAndRejectsAnyTampering() {
        val body = ok.toByteArray(Charsets.UTF_8)
        val proof = PcRelayProof.resultProof(key, PcRequest.STATUS, epoch, nonce, 200, body)
        assertEquals(
            "41fc47fdd41099f43d07d9d9b0e01bb328219c2c48e7c611a65ef87b5c183009",
            proof,
        )
        assertEquals(expectedResultProof("status", 200, body), proof)
        assertTrue(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, body, proof))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 201, body, proof))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, body + " ".toByteArray(), proof))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.START, epoch, nonce, 200, body, proof))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, "1700000101", nonce, 200, body, proof))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, "00112233445566778899aabbccddeefe", 200, body, proof))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, body, proof.uppercase()))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, body, proof.dropLast(1)))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, body, proof + "0"))
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, body, null))
        val utf8 = """{"v":1,"code":"ok","rustdesk":"running","mode":"system","note":"合成"}""" + "\n"
        val raw = utf8.toByteArray(Charsets.UTF_8)
        val rawProof = PcRelayProof.resultProof(key, PcRequest.STATUS, epoch, nonce, 200, raw)
        assertEquals(
            "43a646fccd855bfc1d8058b21e98264006a391d46e159eceb24750d9efed8fc6",
            rawProof,
        )
        assertTrue(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, raw, rawProof))
        val changed = raw.copyOf().also { it[it.lastIndex - 1] = (it[it.lastIndex - 1] + 1).toByte() }
        assertFalse(PcRelayProof.verifyResult(key, PcRequest.STATUS, epoch, nonce, 200, changed, rawProof))
    }

    @Test fun invalidChallengeShapesAreRejectedBeforeSigning() {
        for (bad in listOf("170000010", "17000001000", "17000001a0", "")) {
            assertTrue(runCatching { PcRelayProof.requestBody(key, PcRequest.STATUS, bad, nonce) }.isFailure)
        }
        for (bad in listOf("00112233445566778899aabbccddeef", "00112233445566778899aabbccddeeff0",
            "00112233445566778899AABBCCDDEEFF", "zz112233445566778899aabbccddeeff")) {
            assertTrue(runCatching { PcRelayProof.requestBody(key, PcRequest.STATUS, epoch, bad) }.isFailure)
        }
        assertTrue(PcRelayProof.validEpoch("9999999999"))
        assertFalse(PcRelayProof.validEpoch("999999999"))
        assertTrue(PcRelayProof.validNonce(nonce))
        assertFalse(PcRelayProof.validNonce(nonce.uppercase()))
    }
}
