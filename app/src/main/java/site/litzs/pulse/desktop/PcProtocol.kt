package site.litzs.pulse.desktop

import android.util.JsonReader
import android.util.JsonToken
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.io.StringReader
import java.net.InetAddress
import java.net.Proxy
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

// Intentionally neither serializable nor a data class. Never attach this to an Intent or saved state.
internal class PcKey private constructor(val address: String, val fingerprint: String, private val token: String) {
    companion object {
        private val hex = Regex("[a-f0-9]{64}")
        fun parse(raw: String): PcKey? {
            if (raw.length !in 154..160) return null
            val parts = raw.split('|')
            if (parts.size != 5 || parts[0] != "LITZPC1" || parts[2] != "47126" ||
                !hex.matches(parts[3]) || !hex.matches(parts[4])) return null
            val ip = parts[1].split('.')
            if (ip.size != 4 || ip[0] != "100") return null
            val octets = ip.map { s ->
                s.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == s } ?: return null
            }
            if (octets[1] !in 64..127) return null
            return PcKey(parts[1], parts[3], parts[4])
        }
    }

    fun authorize(request: Request): Request =
        request.newBuilder().header("Authorization", "Bearer $token").build()

    fun relayKey(): ByteArray = PcRelayProof.key(token, fingerprint)
}

internal enum class PcRequest(val path: String, val relay: String) {
    STATUS("/v1/status", "status"), START("/v1/rustdesk/start", "start"),
    SYSTEM("/v1/bettbox/system", "system"), TUN("/v1/bettbox/tun", "tun")
}

internal data class PcStatus(val rustdesk: String, val mode: String, val already: Boolean)

internal class PcFailure(val issue: PcIssue) : IOException()

/** Trust only the exact DER leaf learned locally. OkHttp's normal IP verifier also stays enabled. */
internal class PcTrust(private val key: PcKey) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        leaf.checkValidity()
        if (leaf.encoded.toByteString().sha256().hex() != key.fingerprint ||
            leaf.subjectAlternativeNames?.any { it.firstOrNull() == 7 && it.getOrNull(1) == key.address } != true)
            throw CertificateException()
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String): Unit =
        throw CertificateException()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

internal object PcProtocol {
    // One-shot even with an empty body. A 503 with Retry-After: 0 must not replay a POST.
    private object EmptyAction : RequestBody() {
        override fun contentType() = null
        override fun contentLength() = 0L
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = Unit
    }

    fun request(key: PcKey, op: PcRequest): Request = Request.Builder()
        .url("https://" + key.address + ":47126" + op.path)
        .header("Accept", "application/json")
        .header("Accept-Encoding", "identity")
        .header("Connection", "close")
        .apply { if (op != PcRequest.STATUS) post(EmptyAction) }
        .build()

    // Isolated client per exchange. No proxy, redirection, DNS resolution, cookie jar or logging.
    fun exchange(key: PcKey, op: PcRequest, guard: () -> Unit): PcStatus {
        return client(key, op, guard).newCall(request(key, op)).execute().use { response -> read(response, op) }
    }

    fun client(key: PcKey, op: PcRequest, guard: () -> Unit): OkHttpClient {
        val seconds = if (op == PcRequest.STATUS) 4L else 12L
        val trust = PcTrust(key)
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname != key.address) throw java.net.UnknownHostException()
                    return listOf(InetAddress.getByAddress(hostname.split('.').map { it.toInt().toByte() }.toByteArray()))
                }
            })
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .sslSocketFactory(tls.socketFactory, trust)
            .connectTimeout(4, TimeUnit.SECONDS)
            .callTimeout(seconds, TimeUnit.SECONDS)
            .readTimeout(seconds, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                // A network interceptor runs after TLS setup and before the first request byte.
                if (chain.connection()?.handshake() == null || chain.request().url != request(key, op).url)
                    throw PcFailure(PcIssue.CERTIFICATE)
                guard()
                chain.proceed(key.authorize(chain.request()))
            }
            .build()
    }

    fun read(response: Response, op: PcRequest): PcStatus {
        val body = response.body
        val length = response.headers("Content-Length").singleOrNull()?.toLongOrNull()
        if (length == null || length !in 1L..2048L || response.header("Transfer-Encoding") != null ||
            response.header("Content-Encoding") != null ||
            response.header("Content-Type")?.substringBefore(';')?.trim() != "application/json" ||
            body.contentLength() != length || body.source().request(2049) || !body.source().request(length))
            throw PcFailure(PcIssue.UNCONFIRMED)
        return decode(response.code, body.source().readUtf8(), op)
    }

    fun decode(http: Int, raw: String, op: PcRequest): PcStatus {
        fun invalid(): Nothing = throw PcFailure(PcIssue.UNCONFIRMED)
        val values = mutableMapOf<String, String>()
        try {
            JsonReader(StringReader(raw)).use { input ->
                input.beginObject()
                while (input.hasNext()) {
                    val name = input.nextName()
                    if (name in values) invalid()
                    when (name) {
                        "v" -> if (input.peek() != JsonToken.NUMBER) invalid()
                        "code", "rustdesk", "mode" -> if (input.peek() != JsonToken.STRING) invalid()
                        else -> invalid()
                    }
                    values[name] = input.nextString()
                }
                input.endObject()
                if (input.peek() != JsonToken.END_DOCUMENT) invalid()
            }
        } catch (_: Exception) { invalid() }
        if (values["v"] != "1") invalid()
        val code = values["code"]
        val desk = values["rustdesk"]
        val mode = values["mode"]?.takeIf { it in setOf("system", "tun", "unknown") }
        // Only a complete PC1 reply to this start attempt can diagnose the service.
        // Neither a cached status nor a Bettbox error describes that attempt.
        if (op == PcRequest.START && mode != null &&
            (http == 503 && code == "unavailable" || http == 502 && code == "failed")) {
            rustServiceIssue(desk)?.let { throw PcFailure(it) }
        }
        if (http != 200) throw PcFailure(when (http to code) {
            401 to "unauthorized" -> PcIssue.REVOKED
            403 to "denied" -> PcIssue.DENIED
            409 to "busy" -> PcIssue.BUSY
            409 to "rolled_back" -> PcIssue.ROLLED_BACK
            503 to "unavailable" -> PcIssue.UNAVAILABLE
            504 to "timeout" -> PcIssue.TIMEOUT
            502 to "failed" -> when (op) {
                PcRequest.SYSTEM, PcRequest.TUN -> PcIssue.MODE_FAILED
                PcRequest.STATUS, PcRequest.START -> PcIssue.FAILED
            }
            else -> PcIssue.UNCONFIRMED
        })
        if (code != "ok" && code != "already") invalid()
        if (mode == null || desk == null || desk !in setOf("running", "stopped", "disabled", "missing", "unknown")) invalid()
        when (op) {
            PcRequest.START -> if (desk != "running") invalid()
            PcRequest.SYSTEM -> if (mode != "system") invalid()
            PcRequest.TUN -> if (mode != "tun") invalid()
            PcRequest.STATUS -> Unit
        }
        return PcStatus(desk, mode, code == "already")
    }
}
