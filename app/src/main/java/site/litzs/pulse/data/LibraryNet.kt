package site.litzs.pulse.data

import java.io.*
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal class LibraryIssue(val detail: String) : IOException(detail)
internal class LibraryHttp(val status: Int) : IOException()
internal data class Edition(val head: String, val size: Long, val at: Long, val files: Int, val bytes: Long)
internal data class LibraryState(val editions: List<Edition>, val copy: String, val copiedAt: Long) {
    val head get() = editions.firstOrNull()?.head.orEmpty()
    val mirrored get() = head.isNotEmpty() && copy == head
}
internal data class BlobId(val id: String, val size: Long) {
    init { require(id.matches(Regex("[a-f0-9]{64}")) && size in 1..(1L shl 30)) }
    fun json() = JSONObject().put("id",id).put("size",size)
    companion object {
        fun read(j: JSONObject) = BlobId(j.getString("id"), j.getLong("size"))
        fun identify(file: File, checkActive: () -> Unit = {}): BlobId {
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            file.inputStream().use { src ->
                while (true) {
                    checkActive()
                    val n = src.read(buffer)
                    if (n <= 0) break
                    hash.update(buffer,0,n)
                }
            }
            return BlobId(hash.digest().joinToString("") { "%02x".format(it) },file.length())
        }
    }
}

/** Signed paths only. Retry a lost response by querying the committed offset with a fresh nonce. */
internal class LibraryNet(
    val server: String = PhoneIdentity.EDGE,
    client: OkHttpClient? = null,
    private val notice: (String) -> Unit = {},
) {
    private val http by lazy { (client ?: OkHttpClient()).newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10,TimeUnit.SECONDS).callTimeout(45,TimeUnit.SECONDS).build() }
    private val block = 512 * 1024
    private suspend fun call(path: String, body: ByteArray? = null): ByteArray {
        currentCoroutineContext().ensureActive()
        val req = PhoneIdentity.request(server,"/library/"+path,body)
        return http.newCall(req).execute().use { res ->
            if (res.code != 200) throw LibraryHttp(res.code)
            val data = res.peekBody(block+1L).bytes()
            require(data.size in 1..block)
            data
        }
    }
    private suspend fun json(path: String, body: JSONObject? = null) =
        JSONObject(call(path, body?.toString()?.toByteArray()).decodeToString())

    private fun state(j: JSONObject): LibraryState {
        require(j.getInt("block") == block)
        val history = j.getJSONArray("versions")
        require(history.length() <= 5)
        val entries = List(history.length()) { i ->
            val row = history.getJSONObject(i)
            val ref = BlobId(row.getString("head"),row.getLong("size"))
            require(ref.size <= (64L shl 20))
            Edition(ref.id,ref.size,row.getLong("at"),row.getInt("files"),row.getLong("bytes"))
        }
        val result = LibraryState(entries,j.optString("copies"),j.optLong("copiedAt"))
        check(result.head == j.getString("head"))
        return result
    }
    suspend fun status() = state(json("status"))
    suspend fun publish(ref: BlobId, expected: String, files: List<BlobId>): LibraryState {
        require(files.size <= 4096)
        return state(json("publish",JSONObject().put("base",expected).put("head",ref.id)
            .put("files",JSONArray(files.map { it.id }))))
    }
    suspend fun upload(file: File, label: String): BlobId {
        val ref = BlobId.identify(file)
        var attempts = 0
        while (true) {
            try {
                var offset = json("begin",ref.json()).getLong("offset")
                require(offset in 0..ref.size && (offset == ref.size || offset % block == 0L))
                RandomAccessFile(file,"r").use { src ->
                    src.seek(offset)
                    while (offset < ref.size) {
                        val data = ByteArray(minOf(ref.size-offset,block.toLong()).toInt())
                        src.readFully(data)
                        val route = "put/"+ref.id+"/"+(offset/block)
                        val response = JSONObject(call(route,data).decodeToString())
                        offset += data.size
                        require(response.getLong("offset") == offset)
                        if (ref.size > block) notice(label+"  ·  "+offset*100/ref.size+"%")
                    }
                }
                return ref
            } catch (e: IOException) {
                if (e is LibraryHttp && e.status !in listOf(409,502,503,504) || ++attempts > 2) throw e
                delay(650L*attempts)
            }
        }
    }
    private class Chunk(val bytes: ByteArray, val route: String?)

    // OkHttp can follow up a 503 with Retry-After: 0 even when connection retries
    // are disabled. One signature authorizes exactly one network exchange.
    private suspend fun receive(req: Request, expected: Int): Chunk = suspendCancellableCoroutine { wait ->
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        val call = http.newBuilder().cache(null).addNetworkInterceptor { chain ->
            val wire = chain.request()
            if (wire.url != req.url || wire.method != "GET" || wire.header("Authorization") != null)
                throw LibraryIssue("书库地址已变化，请核对原绑定服务")
            if (!sent.compareAndSet(false, true)) throw LibraryHttp(421)
            val response = chain.proceed(wire)
            if (response.code == 503 || response.code == 408)
                response.newBuilder().header("Retry-After", "1").build() else response
        }.build().newCall(req)
        wait.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = wait.resumeWith(Result.failure(e))

            override fun onResponse(call: Call, response: Response) {
                wait.resumeWith(runCatching {
                    response.use {
                        if (it.request.url != req.url || it.priorResponse != null || it.cacheResponse != null)
                            throw LibraryIssue("书库地址已变化，请核对原绑定服务")
                        if (it.code != 200) throw LibraryHttp(it.code)
                        val length = it.body.contentLength()
                        if (length != -1L && length != expected.toLong())
                            throw LibraryIssue("书库分块长度错误，请重新下载")
                        val bytes = it.peekBody(expected + 1L).bytes()
                        if (bytes.size != expected) throw LibraryIssue("书库分块不完整，请重新下载")
                        Chunk(bytes, Transfer.BOOK.route(req, it))
                    }
                })
            }
        })
    }

    private suspend fun chunk(path: String, size: Int, guard: () -> Unit): Chunk {
        var failures = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            guard()
            val req = PhoneIdentity.request(server, path).newBuilder().header("Cache-Control", "no-store")
                .header("Accept-Encoding", "identity").build()
            try {
                return receive(req, size)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e is LibraryHttp && e.status in listOf(401, 403)) deliveryEvidence.reset()
                if (e is LibraryIssue || e is javax.net.ssl.SSLException ||
                    e is LibraryHttp && e.status !in listOf(500, 502, 503, 504) || ++failures > 2) throw e
                delay(350L * failures)
            }
        }
    }

    suspend fun download(ref: BlobId, file: File, label: String, observe: Boolean = false,
                         allowed: () -> Unit = {}) {
        val revision = ServiceProfile.revision.value
        val context = currentCoroutineContext()
        fun guard() {
            context.ensureActive()
            if (revision != ServiceProfile.revision.value || server != PhoneIdentity.EDGE)
                throw LibraryIssue("书库连接已变化，请重新核对")
            allowed()
        }
        guard()
        val ticket = if (observe) deliveryEvidence.begin(Transfer.BOOK) else null
        var lastRoute: String? = null
        require(file.parentFile!!.usableSpace > ref.size + (32L shl 20))
        var offset = if (file.isFile) file.length() else 0L
        if (offset !in 0..ref.size || offset != ref.size && offset % block != 0L) {
            check(file.delete())
            offset = 0
        }
        FileOutputStream(file,true).use { dst ->
            while (offset < ref.size) {
                val part = chunk("/library/get/"+ref.id+"/"+(offset/block),
                    minOf(ref.size-offset, block.toLong()).toInt(), ::guard)
                guard()
                dst.write(part.bytes)
                lastRoute = part.route
                offset += part.bytes.size
                if (ref.size > block) notice(label+"  ·  "+offset*100/ref.size+"%")
            }
        }
        guard()
        if (BlobId.identify(file) { context.ensureActive() } != ref) {
            file.delete()
            throw LibraryIssue("文件校验失败，请重新下载")
        }
        guard()
        deliveryEvidence.record(ticket, lastRoute)
    }
}
