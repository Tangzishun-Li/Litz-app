package site.litzs.pulse.reader.cast

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal data class ReadingAddress(val ip: Inet4Address, val prefix: Int, val networkHandle: Long = 0) {
    init {
        require(prefix in 8..32)
        require(ip.isSiteLocalAddress || ip.isLoopbackAddress)
    }

    fun accepts(peer: Inet4Address): Boolean {
        if (ip.isLoopbackAddress) return peer.isLoopbackAddress
        if (!peer.isSiteLocalAddress) return false
        return peer.address.indices.all { i ->
            val bits = (prefix - 8 * i).coerceIn(0, 8)
            val mask = (0xff shl (8 - bits)) and 0xff
            ((ip.address[i].toInt() xor peer.address[i].toInt()) and mask) == 0
        }
    }
}

/** All input is numeric or a session-scoped opaque handle. No paths, URLs or request bodies. */
internal data class ShelfRequest(
    val route: String, val book: String, val chapter: String, val page: String,
    val ticket: String, val offset: String
)

internal data class ShelfReply(val status: Int, val json: String = "{}")

internal fun interface ShelfEndpoint {
    // Commit progress or issue a ticket only if the same browser still owns the session.
    fun handle(request: ShelfRequest, commit: (() -> Unit) -> Boolean): ShelfReply
}

/** One in-memory viewer on one interface. Only a shelf session can hand its place to another browser. */
internal class PageLink(
    val address: ReadingAddress,
    html: String,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    port: Int = 0,
    private val library: ShelfEndpoint? = null,
    private val turn: (Boolean) -> Boolean,
) : Closeable {
    private companion object {
        // A closed socket can retain its OS binding until the blocked accept() returns.
        // Keep only a short-lived signal, never a session, a book or an access code.
        val retiring = ConcurrentHashMap<InetSocketAddress, CountDownLatch>()
    }

    private val rng = SecureRandom()
    private fun newCode() = rng.nextInt(100_000_000).toString().padStart(8, '0')
    private var code = newCode()
    private var offeredUntil = 0L
    private fun secret(size: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(
        ByteArray(size).also { rng.nextBytes(it) })
    private val nonce = secret(18)
    private val index = html.replace("{{NONCE}}", nonce).toByteArray()
    private val live = AtomicBoolean(true)
    private val released = CountDownLatch(1)
    private val server = ServerSocket().apply {
        try {
            require(port == 0 || port in 1024..65535)
            val endpoint = InetSocketAddress(address.ip, port)
            // Only the next fixed-port opener, on the service's I/O dispatcher, waits.
            // A live listener (including another app) goes straight to the real bind.
            if (port != 0) retiring[endpoint]?.await(2, TimeUnit.SECONDS)
            reuseAddress = true
            bind(endpoint, 4)
        } catch (error: Exception) {
            close()
            throw error
        }
    }
    val boundPort get() = server.localPort
    private val binding = InetSocketAddress(address.ip, boundPort)
    private val host = address.ip.hostAddress + ":" + server.localPort
    val url = "http://$host/"
    private val clients = ConcurrentHashMap<Socket, Long>()
    private val workers = ThreadPoolExecutor(0, 3, 10, TimeUnit.SECONDS, SynchronousQueue())
    private val born = clock()
    private var touched = born
    private var failures = 0
    private var bearer = ""
    private var peer = ""
    private var lastStep = -1L
    private var turnedAt = born
    private data class Snapshot(val revision: Long, val body: ByteArray, val controls: Boolean)
    private var snapshot = Snapshot(1, """{"loading":true}""".toByteArray(), false)

    enum class State { WAITING, VIEWING, CLOSED }

    @Synchronized fun state(): State {
        if (!live.get()) return State.CLOSED
        val now = clock()
        // Read timeouts do not cover slow or abandoned response bodies.
        clients.entries.forEach { if (now - it.value > 12_000L) discard(it.key) }
        val idleLimit = if (library != null) 1_800_000L else 90_000L
        if (failures >= 5 || (bearer.isEmpty() && now - born >= 180_000) ||
            now - touched >= idleLimit && bearer.isNotEmpty() || now - born >= 14_400_000) {
            close()
            return State.CLOSED
        }
        return if (bearer.isEmpty()) State.WAITING else State.VIEWING
    }

    @Synchronized fun pairingCode(): String? = when (state()) {
        State.WAITING -> code
        State.VIEWING -> code.takeIf { library != null && clock() < offeredUntil }
        State.CLOSED -> null
    }

    @Synchronized fun offerHandoff(): String? {
        if (library == null || state() != State.VIEWING) return null
        code = newCode()
        offeredUntil = clock() + 180_000
        return code
    }

    @Synchronized fun cancelHandoff() { offeredUntil = 0 }

    @Synchronized fun publish(json: String, controls: Boolean) {
        if (!live.get()) return
        val data = json.toByteArray()
        require(data.size <= 4 * 1024 * 1024)
        if (snapshot.body.contentEquals(data) && controls == snapshot.controls) return
        snapshot = Snapshot(snapshot.revision + 1, data, controls)
    }

    private val listener: Thread

    init {
        listener = thread(name = "Litz reading page", isDaemon = true) {
            try { listen() } finally {
                try { close() } finally {
                    retiring.remove(binding, released)
                    released.countDown()
                }
            }
        }
    }

    private fun listen() {
        while (live.get()) {
            val client = try { server.accept() } catch (_: java.io.IOException) { break }
            clients[client] = clock()
            try {
                val source = client.inetAddress as? Inet4Address
                if (!live.get() || source == null || !address.accepts(source)) {
                    discard(client)
                    continue
                }
                workers.execute {
                    try {
                        client.soTimeout = 2_500
                        serve(client, source.hostAddress.orEmpty())
                    } catch (_: java.io.IOException) {
                        // A tab can close while a page is being delivered.
                    } finally { discard(client) }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { discard(client) }
        }
    }

    // Revocation is synchronous. The platform can finish unblocking accept()
    // on its own thread a little later. Never wait for that thread on the UI.
    internal fun awaitListenerExit(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        if (live.get()) return false
        listener.join(timeoutMillis)
        return !listener.isAlive && server.isClosed
    }

    private fun discard(s: Socket) {
        clients.remove(s)
        runCatching { s.close() }
    }

    private fun header(stream: BufferedInputStream): List<String>? {
        val raw = ByteArrayOutputStream(512)
        val start = clock()
        var tail = 0
        while (raw.size() < 8192 && clock() - start < 3000) {
            val ch = stream.read()
            if (ch !in 32..126 && ch != 10 && ch != 13 && ch != 9) return null
            tail = (tail shl 8) or ch
            raw.write(ch)
            if (tail == 0x0d0a0d0a) {
                return raw.toString("US-ASCII").dropLast(4).split("\r\n")
            }
        }
        return null
    }

    private fun serve(socket: Socket, source: String) {
        fun respond(status: Int, bytes: ByteArray = byteArrayOf(), type: String = "text/plain", tag: String? = null) {
            val info = buildString {
                append("HTTP/1.1 $status ").append(if (status in 200..299) "OK" else "Unavailable").append("\r\n")
                append("Content-Type: $type; charset=utf-8\r\n")
                if (status !in listOf(204,304)) append("Content-Length: ${bytes.size}\r\n")
                append("Cache-Control: no-store, private\r\nConnection: close\r\n")
                if (tag != null) append("ETag: $tag\r\n")
                append("X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n")
                append("Cross-Origin-Resource-Policy: same-origin\r\nX-Frame-Options: DENY\r\n")
                append("Content-Security-Policy: default-src 'none'; script-src 'nonce-$nonce'; ")
                append("style-src 'unsafe-inline'; img-src data:; connect-src 'self'; base-uri 'none'; ")
                append("frame-ancestors 'none'; form-action 'none'\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(info.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }
        val lines = header(socket.getInputStream().buffered()) ?: return respond(400)
        val path = lines.first().removeSuffix(" HTTP/1.1")
        if (path == lines.first() || lines.size > 60) return respond(400)
        val fields = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val field = line.substringBefore(':').lowercase()
            if (':' !in line || field.isBlank() || field != field.trim() || '\n' in line || '\r' in line ||
                fields.put(field, line.substringAfter(':').trim()) != null) return respond(400)
        }
        if (fields["host"] != host || fields["content-length"]?.let { it != "0" } == true ||
            "transfer-encoding" in fields || "upgrade" in fields) return respond(400)
        val origin = fields["origin"]
        if ((origin != null || path.startsWith("POST ")) && origin != "http://$host") return respond(403)
        if (state() == State.CLOSED) return
        if (path == "GET /") return respond(200, index, "text/html")
        if (path == "POST /link") {
            val key = pair(source, fields["x-reading-code"].orEmpty()) ?: return respond(403)
            return respond(200, key.toByteArray())
        }
        val auth = fields["authorization"].orEmpty()
        if (!known(source, auth)) return respond(403)
        if (library != null) {
            when (path) {
                "POST /leave" -> {
                    // Do not let an old browser stop a successor in flight.
                    synchronized(this) {
                        if (!known(source, auth)) return respond(403)
                        try { respond(204) } finally { close() }
                    }
                    return
                }
                "POST /handoff" -> {
                    val pin = synchronized(this) { if (known(source, auth)) offerHandoff() else null }
                    return if (pin == null) respond(403) else respond(200, pin.toByteArray())
                }
                "POST /cancel" -> {
                    synchronized(this) {
                        if (!known(source, auth)) return respond(403)
                        cancelHandoff()
                    }
                    return respond(204)
                }
                "GET /ping" -> return respond(204)
                "GET /shelf", "GET /cover", "GET /contents", "GET /chapter", "POST /position" -> Unit
                else -> return respond(404)
            }
            val request = ShelfRequest(path, fields["x-book"].orEmpty(), fields["x-chapter"].orEmpty(),
                fields["x-page"].orEmpty(), fields["x-ticket"].orEmpty(), fields["x-offset"].orEmpty())
            val reply = try {
                library.handle(request) { save ->
                    synchronized(this) {
                        if (!known(source, auth)) false else { save(); true }
                    }
                }
            } catch (_: Exception) { return respond(422) }
            if (!known(source, auth)) return respond(403)
            val bytes = reply.json.toByteArray()
            if (bytes.size > 4 * 1024 * 1024) return respond(413)
            return respond(reply.status, bytes, "application/json")
        }
        when (path) {
            "GET /page" -> {
                val current = synchronized(this) { snapshot }
                val tag = "\"${current.revision}\""
                if (fields["if-none-match"] == tag) return respond(304, tag = tag)
                respond(200, current.body, "application/json", tag)
            }
            "POST /previous", "POST /next" -> {
                if (step(path == "POST /next", fields["if-match"])) respond(204) else respond(409)
            }
            "POST /leave" -> {
                try { respond(204) } finally { close() }
            }
            else -> respond(404)
        }
    }

    @Synchronized private fun pair(source: String, value: String): String? {
        val expected = pairingCode() ?: return null
        if (!MessageDigest.isEqual(expected.toByteArray(), value.toByteArray())) {
            failures++
            return null
        }
        offeredUntil = 0L
        failures = 0
        code = ""
        bearer = secret(32)
        peer = source
        touched = clock()
        return bearer
    }

    @Synchronized private fun known(source: String, value: String): Boolean {
        if (state() != State.VIEWING || source != peer ||
            !MessageDigest.isEqual("Bearer $bearer".toByteArray(), value.toByteArray())) return false
        touched = clock()
        return true
    }

    @Synchronized private fun step(next: Boolean, tag: String?): Boolean {
        val now = clock()
        if (!live.get() || !snapshot.controls || tag != "\"${snapshot.revision}\"" ||
            lastStep == snapshot.revision && now - turnedAt < 1500) return false
        if (!turn(next)) return false
        lastStep = snapshot.revision
        turnedAt = now
        return true
    }

    @Synchronized override fun close() {
        if (!live.getAndSet(false)) return
        retiring[binding] = released
        bearer = ""
        peer = ""
        snapshot = Snapshot(0, byteArrayOf(), false)
        runCatching { server.close() }
        clients.keys.forEach { discard(it) }
        workers.shutdownNow()
    }
}
