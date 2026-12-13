package site.litzs.pulse.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

internal class ReleaseMismatch : IOException()

/** One user-initiated attempt. The temporary name includes the exact release digest.
 * A partial file is never served through the installation FileProvider.
 */
internal class ReleaseDownload(
    cache: File,
    private val release: Release,
    private val http: OkHttpClient = client,
) {
    companion object {
        private val client by lazy {
            OkHttpClient.Builder()
                .followSslRedirects(false)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.MINUTES)
                .build()
        }
        private val partName = Regex("transfer-[a-f0-9]{64}\\.apk")
        private val finalName = Regex("Litz-[0-9.]+\\.apk")
    }

    init {
        require(release.name.matches(Regex("[0-9]{1,5}(\\.[0-9]{1,5}){1,2}")))
        require(release.digest.matches(Regex("[0-9a-f]{64}")))
        require(release.bytes in 1L..(300L shl 20))
    }

    private val pending = File(cache, "update-parts")
    private val target = File(cache, "install")
    private val part = File(pending, "transfer-" + release.digest + ".apk")
    private val apk = File(target, "Litz-" + release.name + ".apk")
    @Volatile private var active: Call? = null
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

    private fun transfer(offset: Long, progress: (Long) -> Unit): Boolean {
        val call = http.newCall(Request.Builder().url(release.download)
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0L) header("Range", "bytes=$offset-") }
            .build())
        active = call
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
                val buffer = ByteArray(65536)
                FileOutputStream(part, start > 0L).buffered().use { dst ->
                    progress(done)
                    body.byteStream().use { input ->
                        while (true) {
                            checkPaused()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count.toLong() > release.bytes - done) throw ReleaseMismatch()
                            dst.write(buffer, 0, count)
                            done += count
                            val step = done * 500 / release.bytes
                            if (step != last) {
                                progress(done)
                                last = step
                            }
                        }
                    }
                }
                if (done != release.bytes) throw IOException("Truncated download")
                return true
            }
        } finally {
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
        pending.listFiles()?.filter { it != part && partName.matches(it.name) }?.forEach { it.delete() }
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
            val start = part.length()
            if (start < release.bytes && !transfer(start, progress)) {
                if (!part.delete()) throw IOException("Cannot restart")
                transfer(0, progress)
            }
            checkPaused()
            if (!valid(part)) throw ReleaseMismatch()
            checkPaused()
            authorize(part)
            if (!part.renameTo(apk)) throw IOException("Cannot commit package")
            target.listFiles()?.filter { it != apk && finalName.matches(it.name) }?.forEach { it.delete() }
            return apk
        } catch (e: ReleaseMismatch) {
            part.delete()
            apk.delete()
            throw e
        }
    }
}
