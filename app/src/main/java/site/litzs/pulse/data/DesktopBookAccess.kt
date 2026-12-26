package site.litzs.pulse.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response

/** Bound to the open sheet, never persisted or transferred to another pairing. */
internal class DesktopBookOwner private constructor(
    val service: ServiceRoutes,
    private val pairing: Pairing,
    private val binding: String,
    private val epoch: Long,
    private val revision: Int?,
) {
    fun matches(other: DesktopBookOwner?): Boolean =
        other != null && service === other.service && pairing == other.pairing &&
            binding == other.binding && epoch == other.epoch && revision == other.revision

    companion object {
        fun from(service: ServiceRoutes, scope: QuotaScope, registered: Boolean, enabled: Boolean): DesktopBookOwner? {
            val profile = scope.pairing ?: return null
            if (!registered || !enabled || !service.ready || scope.binding.isBlank() ||
                profile.url.trimEnd('/') != service.hub) return null
            return DesktopBookOwner(service, profile, scope.binding, scope.authEpoch, scope.moduleRevision)
        }

        suspend fun current(c: Context, repo: SettingsRepository): DesktopBookOwner? {
            val service = ServiceProfile.routes
            val scope = repo.quotaScope()
            val registered = repo.registered()
            val latest = repo.quotaScope()
            if (service !== ServiceProfile.routes || scope.pairing != latest.pairing ||
                scope.binding != latest.binding || scope.authEpoch != latest.authEpoch ||
                scope.moduleRevision != latest.moduleRevision) return null
            return from(service, latest, registered, Part.READER.enabled(c))
        }

        fun observe(c: Context): Flow<DesktopBookOwner?> {
            val repo = SettingsRepository(c)
            return repo.settings.map { current(c, repo) }.flowOn(Dispatchers.IO)
        }
    }
}

/** One signed exchange per approval step. No redirects, follow-ups, cached replies
 * or retry of a previous signature. Ordinary library sync keeps its own transport. */
internal class DesktopBookAccess(
    private val owner: DesktopBookOwner,
    private val current: suspend () -> DesktopBookOwner?,
    private val exchange: (suspend (String, ByteArray?, Int) -> ByteArray)? = null,
) {
    suspend fun checkOwner() {
        currentCoroutineContext().ensureActive()
        if (!owner.matches(current())) throw LibraryIssue("手机已解绑或服务已变化，请重新打开单本授权")
        currentCoroutineContext().ensureActive()
    }

    suspend fun status() = read("/library/status", null, BLOCK)

    suspend fun command(raw: ByteArray): ByteArray {
        require(raw.size in 1..4096)
        return read("/library/desktop-books", raw, 16384)
    }

    private suspend fun read(path: String, body: ByteArray?, limit: Int): ByteArray {
        checkOwner()
        val data = try {
            if (exchange != null) exchange.invoke(path, body, limit)
            else signed(path, body, limit)
        } finally {
            checkOwner()
        }
        require(data.size in 1..limit)
        return data
    }

    private suspend fun signed(path: String, body: ByteArray?, limit: Int): ByteArray {
        val request = PhoneIdentity.request(owner.service.edge, path, body).newBuilder()
            .header("Cache-Control", "no-store").header("Accept-Encoding", "identity").build()
        checkOwner()
        return suspendCancellableCoroutine { wait ->
            val sent = java.util.concurrent.atomic.AtomicBoolean()
            val call = http.newBuilder().addNetworkInterceptor { chain ->
                if (!sent.compareAndSet(false, true) || chain.request().url != request.url ||
                    !wait.isActive || owner.service !== ServiceProfile.routes)
                    throw LibraryIssue("服务已变化，请刷新核对结果")
                chain.proceed(chain.request())
            }.build().newCall(request)
            wait.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = wait.resumeWith(Result.failure(e))
                override fun onResponse(call: Call, response: Response) {
                    wait.resumeWith(runCatching {
                        response.use {
                            if (it.priorResponse != null || it.request.url != request.url ||
                                it.cacheResponse != null) throw LibraryIssue("服务响应异常，请重新核对")
                            if (it.code != 200) throw LibraryHttp(it.code)
                            require(it.body.contentLength() in -1L..limit.toLong())
                            it.peekBody(limit + 1L).bytes()
                        }
                    })
                }
            })
        }
    }

    suspend fun download(ref: BlobId, file: File) {
        require(ref.size <= DesktopBooks.CAP && file.length() == 0L)
        require(file.parentFile!!.usableSpace > ref.size + (32L shl 20))
        file.outputStream().use { dst ->
            var offset = 0L
            while (offset < ref.size) {
                val size = minOf(ref.size - offset, BLOCK.toLong()).toInt()
                val chunk = read("/library/get/" + ref.id + "/" + offset / BLOCK, null, size)
                require(chunk.size == size)
                dst.write(chunk)
                offset += size
            }
        }
        check(file.length() == ref.size)
        checkOwner()
    }

    companion object {
        const val BLOCK = 512 * 1024
        fun bound(c: Context, owner: DesktopBookOwner): DesktopBookAccess {
            val repo = SettingsRepository(c)
            return DesktopBookAccess(owner, {
                withContext(Dispatchers.IO) { DesktopBookOwner.current(c, repo) }
            })
        }

        private val http by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
        }
    }
}
