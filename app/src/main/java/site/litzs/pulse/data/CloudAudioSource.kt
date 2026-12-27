package site.litzs.pulse.data

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import okhttp3.Response

private val audioKey = Regex("[0-9a-f]{24}")
internal val Track.routeOnlineAudio: Boolean
    get() = song && source == "netease" && document.isEmpty() && audioKey.matches(key)

/** Marker assigned by the local player after matching its own queue. Never read an HTTP
 * destination, a request body or any credential from an incoming media item. */
internal object OnlineAudio

/** Only in memory and only for a failed queue occurrence. A service rebuild must
 * validate the same recording before it can start feeding the new decoder. */
internal class AudioRecording(
    val owner: AudioLane, val key: String, val base: String, val type: String, val size: Long, val etag: String,
)

internal class AudioInterrupted(val recording: AudioRecording) : IOException("音频读取中断")

/** Pin the representation on this Media3 source, not on a song ID shared by repeated
 * queue entries. A seek or loader retry closes and reopens the same source. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class CloudAudioSource(
    private val original: DataSource,
    private val session: () -> AudioLane,
) : DataSource by original {
    private val listeners = mutableSetOf<TransferListener>()
    private var lane: AudioLane? = null
    private var recording: AudioRecording? = null
    private var songKey: String? = null
    private var otherMedia = false
    private var stayOriginal = false
    private var reply: AudioReply? = null
    private var spec: DataSpec? = null
    private var remaining = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        original.addTransferListener(transferListener)
        listeners.add(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val resume = dataSpec.customData as? AudioRecording
        if (dataSpec.customData !== OnlineAudio && resume == null) {
            if (songKey != null) throw AudioRouteChanged()
            otherMedia = true
            return original.open(dataSpec)
        }
        if (otherMedia) throw AudioRouteChanged()
        val key = dataSpec.uri.lastPathSegment ?: throw IOException()
        if (dataSpec.uri.toString() != "litz://station/" + key || !audioKey.matches(key) ||
            dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || dataSpec.httpBody != null) throw IOException()
        if (songKey != null && songKey != key) throw AudioRouteChanged()
        songKey = key
        val route = lane ?: session().also { lane = it }
        route.check()
        val pinned = recording ?: resume
        if (pinned != null) {
            if (pinned.owner !== route || pinned.key != key || stayOriginal) throw AudioRouteChanged()
            recording = pinned
            if (dataSpec.position > pinned.size)
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            if (dataSpec.position == pinned.size) return start(dataSpec, null)
        }
        val base = if (stayOriginal) null else pinned?.base ?: route.target()
        if (base != null) {
            lateinit var accepted: AudioRecording
            val feed = try {
                val range = range(dataSpec.position, dataSpec.length, pinned?.size ?: MAX)
                val request = route.accelerated(base, key).newBuilder().apply {
                    if (range != null) {
                        header("Range", range)
                        pinned?.etag?.let { header("If-Match", it) }
                    }
                }.build()
                route.open(request, 4000) { response ->
                    accepted = verify(response, dataSpec, base, pinned, route, key)
                    val bytes = response.peekBody(if (dataSpec.position == 0L) 16L else 1L).bytes()
                    require(bytes.isNotEmpty() && (dataSpec.position != 0L || playablePrefix(bytes) ||
                        pinned != null && response.body.contentLength() < 8))
                }
            } catch (failure: Exception) {
                route.check()
                if (pinned != null && failure is AudioNetworkDelay) throw AudioInterrupted(pinned)
                route.failed()
                if (pinned != null) throw AudioRouteChanged()
                null
            }
            if (feed != null) {
                try {
                    route.check()
                    recording = accepted
                } catch (failure: Exception) {
                    feed.close()
                    throw failure
                }
                route.playing(key, true)
                return start(dataSpec, feed)
            }
        }
        // A completely new proof and only the normal preview path. Never append bytes
        // from a second origin once the accelerated representation has been exposed.
        stayOriginal = true
        val request = route.original(key)
        val length = original.open(dataSpec.buildUpon().setUri(Uri.parse(request.url.toString()))
            .setHttpRequestHeaders(request.headers.toMap()).setCustomData(null).build())
        route.playing(key, false)
        return length
    }

    // Media3 returns the requested length for a bounded open, even when fewer
    // bytes remain. An open right at the known end is a valid empty transfer.
    private fun start(request: DataSpec, feed: AudioReply?): Long {
        reply = feed
        spec = request
        remaining = feed?.response?.body?.contentLength() ?: 0L
        listeners.forEach { it.onTransferInitializing(this, request, true) }
        listeners.forEach { it.onTransferStart(this, request, true) }
        return if (request.length == C.LENGTH_UNSET.toLong()) remaining else request.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val request = spec ?: return original.read(buffer, offset, length)
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val route = requireNotNull(lane)
        val active = requireNotNull(reply)
        route.check()
        val count = try {
            active.response.body.byteStream().read(buffer, offset, minOf(remaining, length.toLong()).toInt())
        } catch (_: IOException) {
            route.check()
            throw AudioInterrupted(requireNotNull(recording))
        }
        route.check()
        if (count <= 0) throw AudioInterrupted(requireNotNull(recording))
        remaining -= count
        listeners.forEach { it.onBytesTransferred(this, request, true, count) }
        return count
    }

    override fun getUri(): Uri? = spec?.uri ?: original.uri
    override fun getResponseHeaders(): Map<String, List<String>> {
        if (spec == null) return original.responseHeaders
        val response = reply?.response ?: return emptyMap()
        val headers = java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER)
        for (name in safeHeaders) response.headers(name).takeIf { it.isNotEmpty() }?.let { headers[name] = it }
        return headers
    }

    override fun close() {
        val previous = spec ?: return original.close()
        val active = reply
        reply = null
        spec = null
        try { active?.close() } finally { listeners.forEach { it.onTransferEnd(this, previous, true) } }
    }

    private companion object {
        const val MAX = 32L * 1024 * 1024
        val contentRange = Regex("bytes ([0-9]{1,10})-([0-9]{1,10})/([0-9]{1,10})")
        val strongTag = Regex("\"[!#-~]{1,255}\"")
        val safeHeaders = setOf("content-type", "content-range", "content-length", "accept-ranges")
        val types = setOf("audio/mpeg", "audio/mp3", "audio/mp4", "audio/aac", "audio/ogg", "audio/flac", "audio/x-flac")

        fun range(start: Long, length: Long, limit: Long): String? {
            require(start in 0 until limit)
            if (length == C.LENGTH_UNSET.toLong()) return if (start == 0L) null else "bytes=$start-"
            require(length > 0)
            return "bytes=$start-" + (start + minOf(length, limit - start) - 1)
        }

        fun verify(r: Response, request: DataSpec, base: String, previous: AudioRecording?,
                   route: AudioLane, key: String): AudioRecording {
            fun field(name: String): String? {
                val values = r.headers(name)
                require(values.size <= 1)
                return values.singleOrNull()
            }
            require(field("Transfer-Encoding") == null && field("Content-Encoding").orEmpty().lowercase() in setOf("", "identity"))
            val type = requireNotNull(field("Content-Type")).substringBefore(';').trim().lowercase()
            require(type in types)
            val count = requireNotNull(field("Content-Length")?.takeIf { it.length in 1..10 &&
                it.all { digit -> digit in '0'..'9' } }?.toLongOrNull())
            require(count in 1..MAX && count == r.body.contentLength())
            val start = request.position
            val size = if (start == 0L && request.length == C.LENGTH_UNSET.toLong()) {
                require(r.code == 200 && field("Content-Range") == null)
                count
            } else {
                require(r.code == 206)
                val (_, first, last, total) = requireNotNull(contentRange.matchEntire(field("Content-Range").orEmpty())).groupValues
                val size = total.toLong()
                val end = if (request.length < 0) size - 1 else start + minOf(request.length, size - start) - 1
                require(size in 1..MAX && first.toLong() == start && last.toLong() == end && count == end - start + 1)
                size
            }
            // Equal length and MIME alone cannot identify a recording across seeks.
            val tag = requireNotNull(field("ETag")?.takeIf { strongTag.matches(it) })
            require(previous == null || previous.size == size && previous.etag == tag && previous.type == type)
            return AudioRecording(route, key, base, type, size, tag)
        }

    }
}

internal fun playablePrefix(bytes: ByteArray): Boolean {
    if (bytes.size < 8) return false
    val head = bytes.decodeToString(0, 8)
    return head.startsWith("ID3") || head.startsWith("fLaC") || head.startsWith("OggS") ||
        head.endsWith("ftyp") || bytes[0] == 0xff.toByte() && (bytes[1].toInt() and 0xe0) == 0xe0 ||
        head.startsWith("RIFF") && bytes.size >= 12 && bytes.decodeToString(8, 12) == "WAVE"
}
