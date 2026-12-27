package site.litzs.pulse.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

internal class ReleaseMismatch : IOException()
internal enum class UpdateSource(val title: String) { SERVER("已绑定服务器"), RELEASE("GitHub"), ASSET("GitHub 资源接口") }

/** One user-initiated attempt. The temporary name includes the exact release digest.
 * A partial file is never served through the installation FileProvider.
 */
internal class ReleaseDownload(
    cache: File,
    private val release: Release,
    private val http: OkHttpClient = client,
    private val server: (() -> Request)? = null,
    private val onRoute: (UpdateSource,Int,Int) -> Unit = { _,_,_ -> },
    private val firstByteMs: Long = 10_000,
    cacheScope: UUID? = null,
) {
    companion object {
        private val client by lazy {
            OkHttpClient.Builder()
                .followSslRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .callTimeout(30, TimeUnit.MINUTES)
                .build()
        }
        private val partName = Regex("transfer-[a-f0-9]{64}\\.apk")
        private fun managedApk(name: String) = name.startsWith("Litz-") && name.endsWith(".apk") &&
            LitzVersion.read(name.removePrefix("Litz-").removeSuffix(".apk")) != null
    }

    init {
        require(LitzVersion.read(release.name) != null)
        require(release.download == Releases.PAGE + "/download/v" + release.name + "/Litz-" + release.name + ".apk")
        require(release.digest.matches(Regex("[0-9a-f]{64}")))
        require(release.bytes in 1L..(300L shl 20))
    }

    // An isolated transfer can only narrow both roots. Normal attempts share
    // the original digest-bound parts and verified files across restarts.
    private val suffix = cacheScope?.let { "/$it" }.orEmpty()
    private val pending = File(cache, "update-parts$suffix")
    private val target = File(cache, "install$suffix")
    private val part = File(pending, "transfer-" + release.digest + ".apk")
    private val apk = File(target, "Litz-" + release.name + ".apk")
    private val sources = buildList {
        if (server != null) add(UpdateSource.SERVER)
        add(UpdateSource.RELEASE)
        if (release.asset > 0L) add(UpdateSource.ASSET)
    }
    @Volatile private var active: Call? = null
    fun next() { active?.cancel() }
    @Volatile var paused = false
        private set

    fun pause() {
        paused = true
        active?.cancel()
    }

    private fun checkPaused() {
        if (paused) throw IOException("Paused")
    }

    fun present(): Long = when {
        apk.isFile && apk.length() == release.bytes -> release.bytes
        part.isFile && part.length() <= release.bytes -> part.length()
        else -> 0L
    }

    fun ready(file: File): Boolean = file == apk && file.isFile && valid(file)

    private fun valid(file: File): Boolean {
        if (file.length() != release.bytes) return false
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                checkPaused()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == release.digest
    }

    private fun transfer(route: UpdateSource, offset: Long, progress: (Long) -> Unit): Boolean {
        val builder = when(route) {
            UpdateSource.SERVER -> try {
                checkNotNull(server).invoke().newBuilder()
            } catch (e: Exception) {
                // The signing key can be temporarily unavailable during a lock screen transition.
                // Public downloads remain usable, without any proof copied to the other channels.
                throw IOException("Server signing unavailable", e)
            }
            UpdateSource.RELEASE -> Request.Builder().url(release.download)
            UpdateSource.ASSET -> Request.Builder()
                .url("https://api.github.com/repos/Tangzishun-Li/Litz-app/releases/assets/" + release.asset)
                .header("Accept","application/octet-stream")
        }
        // Never forward the installation proof across an HTTP redirect.
        val engine = http.newBuilder().followRedirects(false).followSslRedirects(false).apply {
            if (route == UpdateSource.SERVER) retryOnConnectionFailure(false)
            else addInterceptor(ReleaseRedirects)
        }.build()
        val call = engine.newCall(builder
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0L) header("Range", "bytes=$offset-") }
            .build())
        active = call
        // Bound DNS, redirects, TLS and response headers together. A stuck first byte no
        // longer leaves the progress label at zero for the entire call timeout.
        val watchdog = java.util.Timer("litz-first-byte",true)
        watchdog.schedule(object:java.util.TimerTask() {
            override fun run() { call.cancel() }
        },firstByteMs)
        try {
            checkPaused()
            call.execute().use { response ->
                if (!response.request.url.isHttps) throw ReleaseMismatch()
                val start = when (response.code) {
                    200 -> 0L // No range support. Replace the old prefix, never append a full body.
                    206 -> {
                        val expected = "bytes " + offset + "-" + (release.bytes - 1) + "/" + release.bytes
                        if (response.header("Content-Range") != expected) throw ReleaseMismatch()
                        offset
                    }
                    416 -> if (offset > 0) return false else throw ReleaseMismatch()
                    else -> throw IOException("Release unavailable")
                }
                if (!response.header("Content-Encoding", "identity").equals("identity", true)) throw ReleaseMismatch()
                val expectedLength = release.bytes - start
                val body = response.body
                val length = body.contentLength()
                if (length != -1L && length != expectedLength) throw ReleaseMismatch()
                var done = start
                var last = -1L
                var lastNotice = 0L
                val buffer = ByteArray(65536)
                body.byteStream().use { input ->
                    // A stalled 200 which ignored Range must not truncate the previous download.
                    var count = input.read(buffer)
                    if (count < 1) throw IOException("No body")
                    watchdog.cancel()
                    checkPaused()
                    FileOutputStream(part, start > 0L).buffered().use { dst ->
                        progress(done)
                        while (count >= 0) {
                            checkPaused()
                            if (count.toLong() > release.bytes - done) throw ReleaseMismatch()
                            dst.write(buffer, 0, count)
                            done += count
                            val step = done * 500 / release.bytes
                            val clock = System.nanoTime()
                            if (step != last || clock-lastNotice > 300_000_000L) {
                                progress(done)
                                last = step
                                lastNotice = clock
                            }
                            checkPaused()
                            count = input.read(buffer)
                        }
                    }
                }
                if (done != release.bytes) throw IOException("Truncated download")
                return true
            }
        } finally {
            watchdog.cancel()
            active = null
        }
    }

    /** Called on the IO dispatcher. Only one application transfer can own the cache. */
    fun fetch(progress: (Long) -> Unit, verifyPackage: (File) -> Unit): File {
        fun authorize(file: File) {
            try { verifyPackage(file) } catch (_: Exception) { throw ReleaseMismatch() }
        }
        if ((!pending.mkdirs() && !pending.isDirectory) || (!target.mkdirs() && !target.isDirectory))
            throw IOException("Update cache unavailable")
        // A paused module keeps its digest-bound prefix when the user tries another module.
        // Bound leftovers to four alternate downloads (including the stable channel).
        pending.listFiles()?.filter { it != part && partName.matches(it.name) }
            ?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        try {
            if (apk.isFile) {
                if (valid(apk)) {
                    checkPaused()
                    authorize(apk)
                    return apk
                }
                if (!apk.delete()) throw IOException("Cannot replace old package")
            }
            if (part.length() > release.bytes) part.delete()
            var checked = part.length() == release.bytes && valid(part)
            if (!checked && part.length() == release.bytes) {
                if (!part.delete()) throw IOException("Cannot replace partial file")
            }
            for ((index, route) in sources.withIndex()) {
                checkPaused()
                if (checked) break
                onRoute(route,index+1,sources.size)
                try {
                    if (!transfer(route,part.length(),progress)) {
                        if (!part.delete()) throw IOException("Cannot restart")
                        transfer(route,0,progress)
                    }
                    if (!valid(part)) throw ReleaseMismatch()
                    checked = true
                } catch (e: ReleaseMismatch) {
                    // A corrupt range must never be spliced onto the next source.
                    part.delete()
                    progress(0)
                    if (index == sources.lastIndex) throw e
                } catch (e: IOException) {
                    checkPaused()
                    if (part.length() == release.bytes) {
                        checked = valid(part)
                        if (!checked) { part.delete(); progress(0) }
                    }
                    if (!checked && index == sources.lastIndex) throw e
                }
            }
            if (!checked) throw ReleaseMismatch()
            checkPaused()
            authorize(part)
            if (!part.renameTo(apk)) throw IOException("Cannot commit package")
            target.listFiles()?.filter { it != apk && managedApk(it.name) }?.forEach { it.delete() }
            return apk
        } catch (e: ReleaseMismatch) {
            part.delete()
            apk.delete()
            throw e
        }
    }
}
