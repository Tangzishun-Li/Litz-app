package site.litzs.pulse.data

import android.content.Context
import android.os.SystemClock
import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import site.litzs.pulse.rss.ReaderWeb

/** Live transport state, never part of the queue, account vault, logs or backup. */
internal object CloudAudioRoute {
    private const val OPTION = "netease-fast-audio"
    private var current: AudioLane? = null
    private var owner: ServiceRoutes? = null
    val recent = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    fun enabled(c: Context) = MusicRoutes.prefs(c).getBoolean(OPTION, true)

    fun setEnabled(c: Context, enabled: Boolean) {
        MusicRoutes.prefs(c).edit().putBoolean(OPTION, enabled).apply()
        NasAccess.notifyRoutes()
        if (!enabled) {
            forget()
            LitzPlayer.service?.reloadOnlineAudio()
            LitzPlayer.service?.reloadMatched()
        }
    }

    @Synchronized fun forget() {
        current?.stop()
        current = null
        owner = null
        recent.value = emptyMap()
    }

    @Synchronized fun interruptTransfers() {
        current?.interruptTransfers()
    }

    @Synchronized fun session(c: Context): AudioLane {
        val app = c.applicationContext
        val routes = ServiceProfile.routes
        if (owner !== routes) forget()
        current?.let { return it }
        owner = routes
        return AudioLane(
            sign = { path -> PhoneIdentity.request(routes.edge, path) },
            checkNetwork = {
                if (ServiceProfile.routes !== routes || !routes.ready) throw AudioRouteChanged()
                if (!Part.MUSIC.enabled(app)) throw StreamRestricted()
                MusicRoutes.ensureNetwork(app)
            },
            enabled = { enabled(app) },
            paired = {
                CloudCache.device(app).ticket()
                runBlocking { Seoul.supports(SettingsRepository(app).current().pairing) }
            },
            report = { key, fast ->
                recent.update { (it - key).toList().takeLast(7).toMap() + (key to fast) }
            },
        ).also { current = it }
    }

    suspend fun warm(c: Context, pairing: Pairing?) {
        if (!Seoul.supports(pairing) || !enabled(c)) return
        withContext(Dispatchers.IO) {
            try { session(c).target() } catch (_: IOException) { /* Playback can still use the original. */ }
        }
    }
}

internal class AudioRouteChanged : IOException("播放线路已变更，请重新播放")
internal class AudioNetworkDelay : IOException()

private fun Exception.redacted(): IOException = when (this) {
    is AudioNetworkDelay, is java.net.SocketTimeoutException, is java.net.SocketException,
    is java.net.UnknownHostException, is java.io.EOFException -> AudioNetworkDelay()
    else -> IOException()
}

/** No destination from a song or its metadata. OkHttp may bypass DNS for IP literals,
 * so check their raw spelling and address before constructing the playback request. */
internal object AudioOrigin {
    private val root = Regex("https://[a-zA-Z0-9.-]{3,253}(?::443)?/?")
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val local = setOf("local", "localhost", "home", "lan", "internal", "onion", "arpa")
    private val proof = listOf("X-Pulse-Key", "X-Pulse-Time", "X-Pulse-Nonce", "X-Pulse-Sig")

    private fun publicAddress(ip: InetAddress): Boolean {
        if (!ReaderWeb.routable(ip)) return false
        val b = ip.address
        // Exclude the dedicated AS112 and AMT anycast networks too.
        if (b.size == 4 && b[0] == 192.toByte() &&
            ((b[1] == 31.toByte() && b[2] == 196.toByte()) ||
             (b[1] == 52.toByte() && b[2] == 193.toByte()) ||
             (b[1] == 175.toByte() && b[2] == 48.toByte()))) return false
        return try { NetworkInterface.getByInetAddress(ip) == null } catch (_: Exception) { false }
    }

    // Check the actual connection records. Never validate one lookup and connect using another.
    fun publicDns(resolver: Dns = Dns.SYSTEM) = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val answers = resolver.lookup(hostname)
            if (answers.isEmpty() || !answers.all { publicAddress(it) }) throw UnknownHostException()
            return answers
        }
    }

    fun parse(bytes: ByteArray): String? {
        require(bytes.size in 1..2048)
        JsonReader(bytes.inputStream().reader(Charsets.UTF_8)).use { json ->
            val seen = hashSetOf<String>()
            var base: String? = null
            var enabled = false
            json.beginObject()
            while (json.hasNext()) {
                val name = json.nextName()
                require(seen.add(name))
                when (name) {
                    "v" -> require(json.peek() == JsonToken.NUMBER && json.nextString() == "1")
                    "enabled" -> enabled = json.nextBoolean()
                    "base" -> base = json.nextString()
                    else -> throw IOException()
                }
            }
            json.endObject()
            require(json.peek() == JsonToken.END_DOCUMENT && "v" in seen && "enabled" in seen)
            if (!enabled) return null
            val text = requireNotNull(base)
            require(root.matches(text))
            val host = requireNotNull(text.toHttpUrlOrNull()).host
            val labels = host.split('.')
            if (host.all { it == '.' || it in '0'..'9' }) {
                require(text.removePrefix("https://").removeSuffix("/") == host && labels.size == 4)
                val octets = ByteArray(4) { i ->
                    val n = labels[i].toInt()
                    require(n in 0..255 && labels[i] == n.toString())
                    n.toByte()
                }
                require(publicAddress(InetAddress.getByAddress(octets)))
            } else {
                require(labels.size > 1 && labels.all(label::matches) && labels.last().first() in 'a'..'z' &&
                    labels.last() !in local && !host.startsWith("0x"))
            }
            return "https://" + host
        }
    }

    fun request(signed: Request, url: String): Request {
        val next = Request.Builder().url(url).header("Accept-Encoding", "identity")
        for (name in proof) next.header(name, requireNotNull(signed.headers(name).singleOrNull()))
        return next.build()
    }

    val client: OkHttpClient by lazy {
        // Keep the platform TLS chain and OkHttp's normal IP subjectAltName checks.
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(publicDns())
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            // Block OkHttp's transparent 503 Retry-After: 0 replay of a one-use proof.
            .addNetworkInterceptor { chain ->
                val result = chain.proceed(chain.request())
                if (result.code != 200 && result.code != 206) {
                    result.close()
                    if (result.code in transientCodes) throw AudioNetworkDelay()
                    throw IOException()
                }
                result
            }.build()
    }

    val transientCodes = setOf(408, 500, 502, 503, 504)
}

/** A single account generation. No lock is held over DNS, discovery or audio I/O. */
internal class AudioLane(
    private val sign: (String) -> Request,
    private val checkNetwork: () -> Unit,
    private val enabled: () -> Boolean,
    private val paired: () -> Boolean,
    private val report: (String, Boolean) -> Unit,
    private val client: Call.Factory = AudioOrigin.client,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    @Volatile private var stopped = false
    private val calls = mutableSetOf<Call>()
    private var fetching: CompletableFuture<String?>? = null
    private var cached: String? = null
    private var expires = 0L
    private var cooldown = 0L

    @Synchronized fun stop() {
        stopped = true
        cached = null
        fetching?.complete(null)
        interruptTransfers()
    }

    @Synchronized fun interruptTransfers() {
        calls.forEach { it.cancel() }
        calls.clear()
    }

    @Synchronized fun playing(key: String, fast: Boolean) {
        if (!stopped) report(key, fast)
    }

    @Synchronized fun failed() {
        cooldown = now() + 30_000
    }

    fun checkSession() {
        if (stopped) throw AudioRouteChanged()
    }

    fun check() {
        checkSession()
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        checkNetwork()
    }

    fun original(key: String): Request {
        check()
        val signed = try { sign("/music/preview/" + key) } catch (_: Exception) { throw IOException() }
        check()
        return AudioOrigin.request(signed, signed.url.toString())
    }

    fun accelerated(base: String, key: String): Request {
        check()
        if (!enabled()) throw AudioRouteChanged()
        val path = "/music/accelerated/" + key
        return AudioOrigin.request(sign(path), base + path)
    }

    fun target(): String? {
        check()
        if (!enabled()) return null
        var start = false
        val pending = synchronized(this) {
            if (now() < cooldown) return null
            if (now() < expires) return cached
            fetching ?: CompletableFuture<String?>().also { fetching = it; start = true }
        }
        if (start) {
            val value = try {
                if (!paired()) null else {
                    val signed = sign("/music/audio-route")
                    val request = AudioOrigin.request(signed, signed.url.toString())
                    val reply = open(request, 1_500) { response ->
                        require(response.code == 200 && response.body.contentLength() <= 2048)
                        response.peekBody(2049)
                    }
                    reply.use { AudioOrigin.parse(it.response.peekBody(2049).bytes()) }
                }
            } catch (_: Exception) { null }
            synchronized(this) {
                if (!stopped) {
                    cached = value
                    expires = now() + if (value == null) 60_000 else 180_000
                }
                fetching = null
                pending.complete(if (stopped) null else value)
            }
        }
        return try {
            pending.get(1500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException()
        } catch (_: Exception) { null }
    }

    /** Bound DNS/TLS/headers and first bytes together, without timing out a whole song. */
    fun open(request: Request, timeout: Long, validate: (Response) -> Unit): AudioReply {
        check()
        val call = client.newCall(request)
        synchronized(this) {
            if (stopped) throw AudioRouteChanged()
            calls.add(call)
        }
        val ready = CompletableFuture<Response>()
        try {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    ready.completeExceptionally(e.redacted())
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        if (response.code in AudioOrigin.transientCodes) throw AudioNetworkDelay()
                        validate(response)
                        if (!ready.complete(response)) response.close()
                    } catch (failure: Exception) {
                        response.close()
                        ready.completeExceptionally(failure.redacted())
                    }
                }
            })
            val response = ready.get(timeout, TimeUnit.MILLISECONDS)
            return AudioReply(response) { synchronized(this) { calls.remove(call) } }
        } catch (failure: Exception) {
            synchronized(this) { calls.remove(call) }
            call.cancel()
            if (!ready.cancel(false)) ready.thenAccept { it.close() }
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            if (failure is java.util.concurrent.TimeoutException || failure.cause is AudioNetworkDelay)
                throw AudioNetworkDelay()
            throw IOException()
        }
    }
}

internal class AudioReply(val response: Response, private val release: () -> Unit) : java.io.Closeable {
    override fun close() {
        try { response.close() } finally { release() }
    }
}
