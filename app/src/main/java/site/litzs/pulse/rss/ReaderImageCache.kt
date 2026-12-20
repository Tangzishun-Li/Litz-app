package site.litzs.pulse.rss

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import site.litzs.pulse.data.PulseServiceError

/** One session's decoded pictures and one account's evictable originals. No plaintext URLs in filenames. */
internal class ReaderImageCache(cache: File, private val account: String) {
    private val folder = File(cache, "rss-media/" + account)
    private val locks = Array(24) { Mutex() }
    private val slots = Semaphore(3)
    private val pictures = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val failures = LruCache<String, Long>(64)

    private fun decode(bytes: ByteArray, edge: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 3..50000 || options.outHeight !in 3..50000) return null
        options.inJustDecodeBounds = false
        val size = maxOf(options.outWidth, options.outHeight)
        options.inSampleSize = 1
        while (size / options.inSampleSize > edge) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun cached(file: File, edge: Int): Bitmap? = try {
        if (file.length() in 1L..(5L * 1024 * 1024) &&
            System.currentTimeMillis() - file.lastModified() in 0L..MAX_AGE) decode(file.readBytes(), edge)
        else null
    } catch (_: IOException) { null }

    /** Read-only cache probe for surfaces without network permission, using the same key as get(). */
    fun peek(url: String, edge: Int): Bitmap? {
        if (url.isBlank()) return null
        require(edge in 32..2048)
        val hash = readerScope("image", account, url)
        val key = hash + "-" + edge
        pictures.get(key)?.let { return it }
        return cached(File(folder, hash), edge)?.also { pictures.put(key, it) }
    }

    private fun trim() {
        var total = 0L
        val now = System.currentTimeMillis()
        folder.listFiles()?.filter { it.name.length == 64 }?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { index, file ->
                total += file.length()
                if (index >= 96 || total > 24L * 1024 * 1024 || now - file.lastModified() > MAX_AGE) file.delete()
            }
    }

    suspend fun get(
        url: String, edge: Int, automatic: Boolean, fetch: suspend () -> ByteArray,
        commit: (() -> Unit) -> Unit,
    ): Bitmap {
        require(edge in 32..2048)
        val hash = readerScope("image", account, url)
        val key = hash + "-" + edge
        return locks[hash.take(2).toInt(16) % locks.size].withLock {
            pictures.get(key)?.let { return@withLock it }
            val last = failures.get(hash)
            if (automatic && last != null && System.currentTimeMillis() - last in 0L..60_000L)
                throw PulseServiceError("图片暂时不可用")
            slots.withPermit {
                val file = File(folder, hash)
                val existing = cached(file, edge)
                if (existing != null) {
                    commit { pictures.put(key, existing) }
                    return@withPermit existing
                }
                val bytes: ByteArray
                val picture: Bitmap
                try {
                    bytes = fetch()
                    currentCoroutineContext().ensureActive()
                    picture = decode(bytes, edge) ?: throw PulseServiceError("图片格式不支持")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures.put(hash, System.currentTimeMillis())
                    throw e
                }
                // A full disk must not prevent reading. Only publish a complete file while the
                // request, account, part and privacy preference are still current.
                val tmp = try {
                    folder.mkdirs()
                    File.createTempFile("img", ".part", folder)
                } catch (_: IOException) { null }
                try {
                    val saved = try {
                        tmp?.writeBytes(bytes)
                        tmp != null
                    } catch (_: IOException) { false }
                    commit {
                        failures.remove(hash)
                        pictures.put(key, picture)
                        if (saved) tmp?.renameTo(file)
                    }
                } finally {
                    tmp?.delete()
                }
                trim()
                picture
            }
        }
    }

    fun close() {
        pictures.evictAll()
        failures.evictAll()
    }

    private companion object {
        const val MAX_AGE = 7L * 24 * 60 * 60 * 1000
    }
}
