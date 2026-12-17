package site.litzs.pulse

import java.net.Proxy
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.CipherSuite
import okhttp3.Connection
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.TlsVersion
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.beecount.*

/** Public synthetic certificates only. No network, private key, device enrollment or app credentials. */
class BeePrivateTest {
    private val token = "bcmcp_synthetic_fixture"
    private val sample = "100.64.0.7"

    private fun parse(der: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(Base64.getDecoder().decode(der).inputStream())
            as X509Certificate

    private fun route(ip: String = sample, cert: X509Certificate = parse(VALID)) =
        "LITZBEE1|$ip|47127|" + cert.encoded.toByteString().sha256().hex()

    @Test fun strictFormatOnlyCanonicalPrivateAddressesAndFixedPort() {
        val input = route()
        for (ip in listOf("100.64.0.0", "100.127.255.255", sample)) {
            val target = BeePrivateRoute.parse(route(ip))
            assertEquals("https://$ip:47127/api/v1/mcp", target.endpoint.toString())
            assertEquals(ip, target.lookup(ip).single().hostAddress)
            assertTrue(runCatching { target.lookup("other.invalid") }.isFailure)
        }
        for (ip in listOf("100.63.255.255", "100.128.0.0", "99.64.0.0", "100.064.0.7",
                "100.64.00.7", "100.64.0.007", "100.64.0.256", "100.64.0.-1", "100.64.7",
                "100.64.0.7:47127", "100.64.0.7/path", "[::1]", "100.64.0.7@other.invalid")) {
            assertTrue(runCatching { BeeConnection.of(input.replace(sample, ip), token) }.isFailure)
        }
        for (bad in listOf(input.replace("|47127|", "|47126|"), input.uppercase(), input.dropLast(1),
                " $input", "$input\n", "$input|$token", input.replace("LITZBEE1", "LITZPC1"))) {
            assertTrue(runCatching { BeeConnection.of(bad, token) }.isFailure)
        }
        assertTrue(runCatching { BeeConnection.of(input, "") }.isFailure)
    }

    @Test fun exactDerNotJustSameKeyAndIpSanNotDnsOrCn() {
        val leaf = parse(VALID)
        val trust = BeeLeafTrust(BeePrivateRoute.parse(route()))
        trust.checkServerTrusted(arrayOf(leaf), "ECDHE_ECDSA")
        val other = parse(RENEWED)
        assertArrayEquals(leaf.publicKey.encoded, other.publicKey.encoded)
        fun fails(manager: BeeLeafTrust, vararg chain: X509Certificate) {
            val error = runCatching { manager.checkServerTrusted(chain, "ECDHE_ECDSA") }.exceptionOrNull()
            assertTrue(error is CertificateException)
        }
        fails(trust)
        fails(trust, other)
        fails(trust, other, leaf)
        fails(BeeLeafTrust(BeePrivateRoute.parse(route("100.64.0.8"))), leaf)
        for (invalid in listOf(parse(EXPIRED), parse(DNS_ONLY))) {
            fails(BeeLeafTrust(BeePrivateRoute.parse(route(cert = invalid))), invalid)
        }
        assertTrue(runCatching { trust.checkClientTrusted(arrayOf(leaf), "EC") }.isFailure)
        assertTrue(trust.acceptedIssuers.isEmpty())
    }

    @Test fun privateClientGatesAuthAndCannotRedirectReuseWebOrProxy() {
        val connection = BeeConnection.of(route(), token)
        val req = BeeHttp.request(connection, JSONObject().put("id", 4), "2025-06-18")
        val lease = BeeLease { true }
        val client = privateBeeClient(connection, lease)
        assertNull(req.header("Authorization"))
        assertEquals(connection.privateRoute!!.endpoint, req.url)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertFalse(client.followRedirects || client.followSslRedirects || client.retryOnConnectionFailure)
        assertSame(BeeHttp.client.hostnameVerifier, client.hostnameVerifier)
        assertEquals(1, client.networkInterceptors.size)
        assertTrue(req.body!!.isOneShot())
        assertNull(connection.web)
        assertNull(BeeConnection.browser(route(), ""))
        assertNull(BeeConnection.of(req.url.toString(), token).privateRoute)
        val app = BeeConnection.of(route(), token, "https://console.example.invalid/dashboard")
        assertEquals(req.url, app.endpoint)
        assertEquals("console.example.invalid", app.web!!.host)
        assertFalse(app.web.toString().contains(token))
        assertFalse(app.service.contains(token))
        assertTrue(runCatching { BeeConnection.of(route(), token, "https://console.example.invalid/$token") }.isFailure)
        assertTrue(runCatching { BeeConnection.of(route(), token, "http://console.example.invalid") }.isFailure)
        val call = client.newCall(req)
        lease.attach(call)
        lease.cancel()
        assertTrue(call.isCanceled())
        assertTrue(runCatching { lease.attach(client.newCall(req)) }.isFailure)
    }

    @Test fun accessRedirectIsClassifiedLocallyNeverUsedAsWebOrigin() {
        val c = BeeConnection.of("https://api.example.invalid/app", token, "https://console.example.invalid/")
        val req = BeeHttp.request(c, JSONObject(), null)
        fun redirected(location: String): BeeProblem {
            val reply = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302)
                .message("login").header("Location", location).body("".toResponseBody()).build()
            val error = reply.use { runCatching { BeeHttp.decode(it, true) }.exceptionOrNull() as BeeFailure }
            assertFalse(error.toString().contains(location))
            return error.problem
        }
        assertEquals(BeeProblem.ACCESS, redirected("/cdn-cgi/access/login/api.example.invalid?ticket=synthetic"))
        assertEquals(BeeProblem.ACCESS, redirected("https://access.example.invalid/cdn-cgi/access/login"))
        assertEquals(BeeProblem.REDIRECT, redirected("https://cloudflareaccess.com.example.invalid/welcome"))
        assertEquals(BeeProblem.REDIRECT, redirected("https://api.example.invalid/app/"))
        assertEquals("console.example.invalid", c.web!!.host)
        assertEquals("api.example.invalid", req.url.host)
        assertEquals("Bearer $token", req.header("Authorization"))
    }

    @Test fun networkGuardAddsPatOnlyAfterTlsAndForTheUnchangedMcpPost() {
        val connection = BeeConnection.of(route(), token)
        val request = BeeHttp.request(connection, JSONObject(), null)
        val handshake = Handshake.get(TlsVersion.TLS_1_3, CipherSuite.TLS_AES_128_GCM_SHA256,
            listOf(parse(VALID)), emptyList())
        val lease = BeeLease { true }
        val guard = privateBeeClient(connection, lease).networkInterceptors.single()
        val valid = OfflineChain(request, handshake)
        guard.intercept(valid).close()
        assertEquals("Bearer $token", valid.sent!!.header("Authorization"))
        assertNull(request.header("Authorization"))
        val invalid = listOf(OfflineChain(request, null),
            OfflineChain(request.newBuilder().url("https://other.invalid/api/v1/mcp").build(), handshake),
            OfflineChain(request.newBuilder().url(connection.endpoint.newBuilder().encodedPath("/").build()).build(), handshake),
            OfflineChain(request.newBuilder().get().build(), handshake),
            OfflineChain(request.newBuilder().header("Authorization", "preexisting").build(), handshake))
        for (attempt in invalid) {
            assertTrue(runCatching { guard.intercept(attempt) }.isFailure)
            assertNull(attempt.sent)
        }
        lease.cancel()
        val cancelled = OfflineChain(request, handshake)
        assertTrue(runCatching { guard.intercept(cancelled) }.isFailure)
        assertNull(cancelled.sent)
    }

    private class OfflineChain(private val input: Request, private val tls: Handshake?) : Interceptor.Chain {
        var sent: Request? = null
        override fun request() = input
        override fun connection() = object : Connection {
            override fun handshake() = tls
            override fun protocol() = Protocol.HTTP_1_1
            override fun route(): Nothing = error("No route")
            override fun socket(): Nothing = error("No socket")
        }
        override fun proceed(request: Request): Response {
            check(sent == null)
            sent = request
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(202)
                .message("fixture").body("".toResponseBody()).build()
        }
        override fun call(): Nothing = error("No call")
        override fun connectTimeoutMillis() = 0
        override fun readTimeoutMillis() = 0
        override fun writeTimeoutMillis() = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit) = this
        override fun withReadTimeout(timeout: Int, unit: TimeUnit) = this
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit) = this
    }

    // Fixed synthetic P-256 leaves with one public key. Reissuing changes the DER digest.
    private val VALID =
        "MIIBVjCB/qADAgECAgELMAoGCCqGSM49BAMCMCMxITAfBgNVBAMMGGJlZWNvdW50LWZpeHR1cmUuaW52YWxpZDAgFw" +
        "0yMDAxMDEwMDAwMDBaGA8yMTAwMDEwMTAwMDAwMFowIzEhMB8GA1UEAwwYYmVlY291bnQtZml4dHVyZS5pbnZhbGlk" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAESY9b+jotmRn5ilZtbSifGP2nddnQOk4P51E+T9QtSgiqPl/7b4cgT6" +
        "Y8UMpH9++ONsyka2J6TK1ZUE7VGLiunKMhMB8wDwYDVR0RBAgwBocEZEAABzAMBgNVHRMBAf8EAjAAMAoGCCqGSM49" +
        "BAMCA0cAMEQCIBqtBvWmVoHqh+QhBzYkIsvVN84ideRa9c8O8S5rpZotAiBl9DO57kc90jOE9QZ7wNwSv8+lWzxSa9" +
        "9pxl5rwONGNg=="

    private val RENEWED =
        "MIIBVzCB/qADAgECAgEMMAoGCCqGSM49BAMCMCMxITAfBgNVBAMMGGJlZWNvdW50LWZpeHR1cmUuaW52YWxpZDAgFw" +
        "0yMDAxMDEwMDAwMDBaGA8yMTAwMDEwMTAwMDAwMFowIzEhMB8GA1UEAwwYYmVlY291bnQtZml4dHVyZS5pbnZhbGlk" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAESY9b+jotmRn5ilZtbSifGP2nddnQOk4P51E+T9QtSgiqPl/7b4cgT6" +
        "Y8UMpH9++ONsyka2J6TK1ZUE7VGLiunKMhMB8wDwYDVR0RBAgwBocEZEAABzAMBgNVHRMBAf8EAjAAMAoGCCqGSM49" +
        "BAMCA0gAMEUCIQCUbD0pQjsU7z2u5oN280axwejlHKz2yjs/rpKW/0kmRgIgYQ35IdLUcslUr/QFK5m4GUwWLBHNUF" +
        "wIiOZoDbcuBPs="

    private val EXPIRED =
        "MIIBVDCB/KADAgECAgENMAoGCCqGSM49BAMCMCMxITAfBgNVBAMMGGJlZWNvdW50LWZpeHR1cmUuaW52YWxpZDAeFw" +
        "0yMDAxMDEwMDAwMDBaFw0yMTAxMDEwMDAwMDBaMCMxITAfBgNVBAMMGGJlZWNvdW50LWZpeHR1cmUuaW52YWxpZDBZ" +
        "MBMGByqGSM49AgEGCCqGSM49AwEHA0IABEmPW/o6LZkZ+YpWbW0onxj9p3XZ0DpOD+dRPk/ULUoIqj5f+2+HIE+mPF" +
        "DKR/fvjjbMpGtiekytWVBO1Ri4rpyjITAfMA8GA1UdEQQIMAaHBGRAAAcwDAYDVR0TAQH/BAIwADAKBggqhkjOPQQD" +
        "AgNHADBEAiBJGRPPvue5UiW6tHRNShVuNB2jp52l3b+QyeQAX+aJXQIgMdIbSyLVPctLwvum3ALq+eH32ASVBNdaQC" +
        "enr6O7MZQ="

    private val DNS_ONLY =
        "MIIBXzCCAQSgAwIBAgIBDjAKBggqhkjOPQQDAjAjMSEwHwYDVQQDDBhiZWVjb3VudC1maXh0dXJlLmludmFsaWQwIB" +
        "cNMjAwMTAxMDAwMDAwWhgPMjEwMDAxMDEwMDAwMDBaMCMxITAfBgNVBAMMGGJlZWNvdW50LWZpeHR1cmUuaW52YWxp" +
        "ZDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABEmPW/o6LZkZ+YpWbW0onxj9p3XZ0DpOD+dRPk/ULUoIqj5f+2+HIE" +
        "+mPFDKR/fvjjbMpGtiekytWVBO1Ri4rpyjJzAlMBUGA1UdEQQOMAyCCjEwMC42NC4wLjcwDAYDVR0TAQH/BAIwADAK" +
        "BggqhkjOPQQDAgNJADBGAiEA0IN8FV4B/E78VYFY77LflmOD4cORCh71jf6fW/wavF8CIQDTMp15fG9ush8sgjcGuC" +
        "Zpk+fbWGhreG1xAKF8yQ3auQ=="
}
