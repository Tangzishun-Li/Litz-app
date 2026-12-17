package site.litzs.pulse.beecount

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.ByteString.Companion.decodeHex

/** Manual, opt-in route. Neither a browser URL nor an authorization credential. */
internal class BeePrivateRoute private constructor(
    val ip: String,
    private val octets: ByteArray,
    private val digest: ByteArray,
) : Dns {
    val endpoint: HttpUrl = HttpUrl.Builder().scheme("https").host(ip).port(47127)
        .addPathSegments("api/v1/mcp").build()

    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != ip) throw UnknownHostException()
        return listOf(InetAddress.getByAddress(octets))
    }

    fun matches(leaf: X509Certificate): Boolean {
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        return MessageDigest.isEqual(actual, digest) &&
            leaf.subjectAlternativeNames?.any { san ->
                san?.firstOrNull() == 7 && san.getOrNull(1) == ip
            } == true
    }

    companion object {
        private val format = Regex("""LITZBEE1\|(100\.(?:[0-9]{1,3}\.){2}[0-9]{1,3})\|47127\|([0-9a-f]{64})""")

        fun parse(input: String): BeePrivateRoute {
            val match = format.matchEntire(input) ?: throw BeeFailure(BeeProblem.PRIVATE_FORMAT)
            val ip = match.groupValues[1]
            val numbers = ip.split('.').map { segment ->
                val value = segment.toInt()
                beeCheck(value in 0..255 && value.toString() == segment, BeeProblem.PRIVATE_FORMAT)
                value
            }
            beeCheck(numbers[1] in 64..127, BeeProblem.PRIVATE_FORMAT)
            return BeePrivateRoute(ip, ByteArray(4) { numbers[it].toByte() },
                match.groupValues[2].decodeHex().toByteArray())
        }
    }
}

/** Match the exact self-signed DER leaf. A pinned issuer does not authorize other leaves. */
internal class BeeLeafTrust(private val route: BeePrivateRoute) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        leaf.checkValidity()
        if (!route.matches(leaf) || leaf.subjectX500Principal != leaf.issuerX500Principal) throw CertificateException()
        try {
            leaf.verify(leaf.publicKey)
        } catch (_: GeneralSecurityException) {
            throw CertificateException()
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String): Unit =
        throw CertificateException()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** OkHttp also applies its default IP hostname verifier before reaching this interceptor. */
internal fun privateBeeClient(connection: BeeConnection, lease: BeeLease): OkHttpClient {
    val route = checkNotNull(connection.privateRoute)
    val trust = BeeLeafTrust(route)
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    return BeeHttp.base()
        .dispatcher(BeeHttp.client.dispatcher)
        .proxy(Proxy.NO_PROXY)
        .dns(route)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .protocols(listOf(Protocol.HTTP_1_1))
        .sslSocketFactory(tls.socketFactory, trust)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (chain.connection()?.handshake() == null || request.url != route.endpoint ||
                request.method != "POST" || request.header("Authorization") != null)
                throw SSLPeerUnverifiedException("Unexpected private endpoint")
            try {
                lease.checkActive()
            } catch (_: BeeFailure) {
                throw IOException("Stopped")
            }
            chain.proceed(request.newBuilder().header("Authorization", "Bearer " + connection.token).build())
        }.build()
}
