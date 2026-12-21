package site.litzs.pulse.desktop

import java.net.Proxy
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import site.litzs.pulse.data.PhoneIdentity
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.data.SettingsRepository

internal class PcRelayCall internal constructor(
    val op: PcRequest,
    val epoch: String,
    val nonce: String,
    val request: Request,
)

/** PC1 action forwarding through the fixed signed phone edge route. */
internal object PcRelay {
    const val PATH = "/pc/v1/action"
    private const val STATUS_TIMEOUT_SECONDS = 10L
    private const val ACTION_TIMEOUT_SECONDS = 18L
    private val random = SecureRandom()

    // The phone binding epoch rotates on unlock, removal and local-only use.
    // Persist only its scoped digest. Re-enrollment cannot revive old consent.
    suspend fun scope(settings: SettingsRepository): String? {
        val auth = settings.quotaScope()
        val routes = ServiceProfile.routes
        if (!routes.ready || auth.binding.isEmpty() || auth.binding != PhoneIdentity.fingerprint() ||
            auth.pairing?.url != routes.hub) return null
        val scope = listOf(auth.binding, auth.authEpoch.toString(), routes.hub, routes.edge).joinToString("\n")
        return PcRelayProof.hex(MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()))
    }

    fun request(key: PcKey, op: PcRequest): PcRelayCall =
        request(key, op, epochNow(), nonceNow())

    internal fun request(key: PcKey, op: PcRequest, epoch: String, nonce: String): PcRelayCall {
        val body = PcRelayProof.requestBody(key, op, epoch, nonce).toByteArray(Charsets.US_ASCII)
        val signed = try {
            PhoneIdentity.request(PhoneIdentity.EDGE, PATH, body)
        } catch (_: IllegalArgumentException) {
            throw PcFailure(PcIssue.LOCAL)
        }
        val request = signed.newBuilder()
            .header("Accept-Encoding", "identity")
            .header("Connection", "close")
            .post(RelayBody(body))
            .build()
        return PcRelayCall(op, epoch, nonce, request)
    }

    fun exchange(key: PcKey, op: PcRequest, guard: () -> Unit): PcStatus {
        val call = request(key, op)
        return client(call, guard).newCall(call.request).execute().use { response ->
            read(response, key, call)
        }
    }

    fun client(call: PcRelayCall, guard: () -> Unit): OkHttpClient {
        val seconds = if (call.op == PcRequest.STATUS) STATUS_TIMEOUT_SECONDS else ACTION_TIMEOUT_SECONDS
        return OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(seconds, TimeUnit.SECONDS)
            .readTimeout(seconds, TimeUnit.SECONDS)
            .writeTimeout(seconds, TimeUnit.SECONDS)
            .callTimeout(seconds, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                if (chain.connection()?.handshake() == null || chain.request().url != call.request.url)
                    throw PcFailure(PcIssue.CERTIFICATE)
                guard()
                chain.proceed(chain.request())
            }
            .build()
    }

    fun read(response: Response, key: PcKey, call: PcRelayCall): PcStatus {
        fun invalid(): Nothing = throw PcFailure(PcIssue.UNCONFIRMED)
        if (response.isRedirect || response.code in 300..399) invalid()
        if (response.headers.names().any { response.headers(it).size != 1 }) invalid()
        if (!response.header("Content-Type")?.substringBefore(';')?.trim().equals("application/json", true))
            invalid()
        if (response.header("Content-Encoding") != null || response.header("Transfer-Encoding") != null)
            invalid()
        val length = response.headers("Content-Length").singleOrNull()?.toLongOrNull()
        if (length == null || length !in 1L..2048L) invalid()
        val body = response.body
        if (body.contentLength() != length) invalid()
        val source = body.source()
        if (source.request(2049) || !source.request(length)) invalid()
        val raw = source.readByteArray(length)
        if (source.request(1)) invalid()
        // Unsigned 401/403/404/409/502/503/504 are gateway failures. Proof is
        // verified before decode so they can never be presented as PC1 replies.
        val proof = response.headers("X-Litz-PC-Proof").singleOrNull()
        if (proof == null ||
            !PcRelayProof.verifyResult(key, call.op, call.epoch, call.nonce, response.code, raw, proof))
            invalid()
        return PcProtocol.decode(response.code, raw.toString(Charsets.UTF_8), call.op)
    }

    private fun epochNow(): String {
        val epoch = (System.currentTimeMillis() / 1000L).toString()
        require(PcRelayProof.validEpoch(epoch)) { "invalid relay timestamp" }
        return epoch
    }

    private fun nonceNow(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return PcRelayProof.hex(bytes)
    }

    private class RelayBody(private val bytes: ByteArray) : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = bytes.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }
}
