package site.litzs.pulse.data

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.util.LinkedHashMap
import site.litzs.pulse.reader.digest

/**
 * Playback-only read-through window. A hit requires a fresh authorized HTTP response
 * for the requested recording, byte range and representation. Keep no requests, URLs,
 * headers, artwork indexes or files. Dialogs for saved/offline songs never see this.
 */
internal class NasReadBuffer(private val maxBytes: Int = 24 * 1024 * 1024) {
    private data class BlockKey(val stamp: String, val index: Long)
    private class Block(val data: ByteArray = ByteArray(BLOCK), var start: Int = BLOCK, var end: Int = 0)
    private val blocks = object : LinkedHashMap<BlockKey, Block>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BlockKey, Block>?) =
            size > maxBytes / BLOCK
    }
    private var closed = false

    @Synchronized fun release() { closed = true; blocks.clear() }
    @Synchronized fun allocatedBytes() = blocks.size * BLOCK

    @Synchronized
    fun put(stamp: String, cursor: Long, src: ByteArray, offset: Int, length: Int) {
        if (closed) return
        var used = 0
        while (used < length) {
            val pos = cursor + used
            val at = (pos % BLOCK).toInt()
            val n = minOf(BLOCK - at, length - used)
            val block = blocks.getOrPut(BlockKey(stamp, pos / BLOCK)) { Block() }
            // A seek can start anywhere. Never mistake a gap for buffered silence.
            if (at > block.end || at + n < block.start) {
                block.start = at
                block.end = at + n
            } else {
                block.start = minOf(block.start, at)
                block.end = maxOf(block.end, at + n)
            }
            src.copyInto(block.data, at, offset + used, offset + used + n)
            used += n
        }
    }

    @Synchronized
    fun copy(stamp: String, pos: Long, dst: ByteArray, offset: Int, length: Int): Int {
        val block = blocks[BlockKey(stamp, pos / BLOCK)] ?: return 0
        val at = (pos % BLOCK).toInt()
        if (at !in block.start until block.end) return 0
        val n = minOf(length, block.end - at)
        block.data.copyInto(dst, offset, at, at + n)
        return n
    }

    @Synchronized
    fun covers(stamp: String, pos: Long, length: Long): Boolean {
        var left = length
        while (left > 0) {
            val p = pos + (length - left)
            val block = blocks[BlockKey(stamp, p / BLOCK)] ?: return false
            val offset = (p % BLOCK).toInt()
            if (offset !in block.start until block.end) return false
            left -= block.end - offset
        }
        return true
    }

    companion object {
        const val BLOCK = 128 * 1024
        fun key(identity: String, track: Track) = "nas-window/" + digest(identity + "|" + track.key + "|" + track.bytes)
    }
}

@UnstableApi
internal class NasBufferSource(
    private val upstream: DataSource,
    private val cache: NasReadBuffer,
    private val stillAllowed: () -> Unit,
) : DataSource by upstream {
    private var spec: DataSpec? = null
    private var stamp: String? = null
    private var consumed = 0L
    private var total = 0L
    private var readingCache = false
    private var uri: Uri? = null
    private var headers: Map<String, List<String>> = emptyMap()

    private fun version(request: DataSpec, count: Long): String? {
        val key = request.key?.takeIf { it.startsWith("nas-window/") } ?: return null
        if (request.httpMethod != DataSpec.HTTP_METHOD_POST || count <= 0 || request.position > Long.MAX_VALUE - count) return null
        fun h(name: String) = upstream.responseHeaders.entries.firstOrNull { it.key.equals(name, true) }
            ?.value?.singleOrNull()?.trim()
        if (h("Cache-Control")?.contains("no-store", true) == true ||
            !h("Content-Encoding").isNullOrEmpty() && h("Content-Encoding") != "identity") return null
        val validator = h("ETag")?.takeIf { it.startsWith('"') && it.endsWith('"') }
            ?: h("Last-Modified")?.takeIf { it.isNotBlank() } ?: return null
        val range = h("Content-Range")
        val size = if (range == null) {
            if (request.position != 0L || request.length != C.LENGTH_UNSET.toLong() ||
                h("Content-Length")?.toLongOrNull() != count) return null
            count
        } else {
            val size = range.substringAfterLast('/').toLongOrNull() ?: return null
            val last = request.position + count - 1
            if (size <= last || range != "bytes " + request.position + "-" + last + "/" + size) return null
            size
        }
        return digest(key + "|" + size + "|" + validator)
    }

    override fun open(dataSpec: DataSpec): Long {
        val length = upstream.open(dataSpec)
        val key = version(dataSpec, length) ?: return length
        spec = dataSpec
        stamp = key
        consumed = 0L
        total = length
        // Don't abort a live connection for a tiny fragment. Preserve the normal
        // Media3 contract (URI and response headers remain valid until close).
        if (cache.covers(key, dataSpec.position, minOf(length, NasReadBuffer.BLOCK.toLong()))) {
            uri = upstream.uri
            headers = upstream.responseHeaders
            upstream.close()
            readingCache = true
        }
        return length
    }

    override fun getUri(): Uri? = if (readingCache) uri else upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> =
        if (readingCache) headers else upstream.responseHeaders

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val request = spec ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (consumed >= total) return C.RESULT_END_OF_INPUT
        val key = checkNotNull(stamp)
        val pos = request.position + consumed
        val wanted = minOf(total - consumed, length.toLong()).toInt()
        if (readingCache) {
            val hit = cache.copy(key, pos, buffer, offset, wanted)
            if (hit > 0) {
                consumed += hit
                return hit
            }
            stillAllowed()
            val continuation = request.subrange(consumed)
            readingCache = false
            val left = upstream.open(continuation)
            if (left != total - consumed || version(continuation, left) != key) throw RecordingConflict()
        }
        val n = upstream.read(buffer, offset, wanted)
        if (n == C.RESULT_END_OF_INPUT) throw EOFException("Incomplete audio range")
        if (n > 0) {
            cache.put(key, pos, buffer, offset, n)
            consumed += n
        }
        return n
    }

    override fun close() {
        val held = readingCache
        readingCache = false
        spec = null
        stamp = null
        headers = emptyMap()
        uri = null
        consumed = 0
        total = 0
        if (!held) upstream.close()
    }
}
