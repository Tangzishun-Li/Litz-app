package site.litzs.pulse.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal object PhoneIdentity {
    val HUB get() = ServiceProfile.routes.hub
    val EDGE get() = ServiceProfile.routes.edge
    private const val ALIAS = "site.litzs.pulse.signing.v1"
    private val http =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    @Synchronized
    private fun keys(): KeyPair {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cert = store.getCertificate(ALIAS)
        if (cert != null) return KeyPair(cert.publicKey, store.getKey(ALIAS, null) as PrivateKey)
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            .apply {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build()
                )
            }
            .generateKeyPair()
    }

    private fun digest(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun fingerprint() = digest(keys().public.encoded).take(32)

    fun request(base: String, path: String, body: ByteArray? = null): Request {
        val service = ServiceProfile.routes
        require(service.ready && (base == service.hub || base == service.edge))
        return sign(service, base, path, body)
    }

    private fun sign(service: ServiceRoutes, base: String, path: String, body: ByteArray?): Request {
        require(path.startsWith("/") && !path.contains("..") && !path.contains("?"))
        val id = keys()
        val now = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val parts =
            listOf(
                "pulse-1",
                if (base == service.hub) "hub" else "seoul",
                if (body == null) "GET" else "POST",
                path,
                now,
                nonce,
                digest(body ?: byteArrayOf()),
            )
        val proof =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(id.private)
                update(parts.joinToString("\n").toByteArray(Charsets.US_ASCII))
                sign()
            }
        val b =
            Request.Builder()
                .url(base + path)
                .header("X-Pulse-Key", Base64.getEncoder().encodeToString(id.public.encoded))
                .header("X-Pulse-Time", now)
                .header("X-Pulse-Nonce", nonce)
                .header("X-Pulse-Sig", Base64.getEncoder().encodeToString(proof))
        if (body != null) b.post(body.toRequestBody())
        return b.build()
    }

    internal fun profile(service: ServiceRoutes, edge: Boolean): org.json.JSONObject {
        val base = if (edge) service.edge else service.hub
        val req = sign(service, base, "/device/profile", null)
        return http.newCall(req).execute().use {
            check(it.code == 200)
            val data = it.peekBody(8193).bytes()
            require(data.size in 1..8192)
            org.json.JSONObject(data.toString(Charsets.UTF_8))
        }
    }

    // Only the original read-only monitor route can be used before discovery completes.
    internal fun legacyNodes(pair: Pairing): Request {
        require(!ServiceProfile.routes.ready && pair.token == "device-signature")
        val route = ServiceRoutes.from(pair.url)
        require(route.hub == pair.url)
        return sign(route, route.hub, "/nodes", null)
    }

    private fun verify(service: ServiceRoutes, base: String, code: String?): Boolean {
        fun perform(path: String, data: ByteArray? = null): Boolean =
            http.newCall(sign(service, base, path, data)).execute().use {
                when (it.code) {
                    204 -> true
                    401,
                    403 -> false
                    else -> throw java.io.IOException()
                }
            }
        if (perform("/device/check")) return true
        if (code == null) return false
        return perform("/device/activate", code.toByteArray(Charsets.US_ASCII)) ||
            perform("/device/check")
    }

    suspend fun diagnostics(): List<String> = withContext(Dispatchers.IO) {
        val service=ServiceProfile.routes
        check(service.ready)
        listOf("设备监控" to service.hub, "用量与内容" to service.edge).map { (label,endpoint) ->
            async {
                val start=android.os.SystemClock.elapsedRealtime()
                val result=try {
                    if (verify(service,endpoint,null))
                        "签名通过  ·  " + (android.os.SystemClock.elapsedRealtime()-start) + " ms"
                    else "身份未通过，请核对系统时间与绑定"
                } catch (e:CancellationException) { throw e }
                catch (_:java.net.UnknownHostException) { "无法解析服务器地址" }
                catch (_:javax.net.ssl.SSLException) { "证书校验未通过" }
                catch (_:Exception) { "暂未连通，已保留原配置" }
                label+"  "+result
            }
        }.awaitAll()
    }

    private val binding = kotlinx.coroutines.sync.Mutex()
    suspend fun activate(repo: SettingsRepository, entered: String, service: ServiceRoutes = ServiceProfile.routes): Boolean =
        withContext(Dispatchers.IO) {
            val code =
                entered
                    .filterNot { it.isWhitespace() || it == '-' }
                    .uppercase(java.util.Locale.ROOT)
            if (!code.matches(Regex("[A-Z2-7]{24}"))) return@withContext false

            if (!service.ready || service != ServiceRoutes.from(service.hub, service.edge)) return@withContext false
            if (!binding.tryLock()) return@withContext false
            try {
                // Do not silently forward an existing account's subscriptions to a replacement origin.
                if (repo.registered() && (!ServiceProfile.routes.ready || ServiceProfile.routes != service)) return@withContext false
                if (!verify(service, service.hub, code) || !verify(service, service.edge, code)) return@withContext false
                ServiceProfile.install(service)
                repo.authorizePhone(fingerprint())
                true
            } finally { binding.unlock() }
        }
}
