package site.litzs.pulse.data

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** One best-effort, cancellable pass over a complete local file. Never resolve a streaming URL. */
internal object MusicWaveform {
    private const val MAX_BYTES = 48L * 1024 * 1024
    private val worker = Mutex()

    suspend fun load(c: Context, t: Track, duration: Long): FloatArray? {
        if (duration !in 1000L..720000L || !t.phoneAudio && !t.onNas) return null
        return withContext(Dispatchers.IO) {
            worker.withLock {
                try {
                    withTimeoutOrNull(12000L) { read(c, t, duration) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Unsupported format, permission revoked, non-seekable descriptor or codec busy.
                    null
                }
            }
        }
    }

    private suspend fun read(c: Context, t: Track, duration: Long): FloatArray? {
        if (!Part.MUSIC.enabled(c)) return null
        val extractor = MediaExtractor()
        try {
            val copy = PhoneAudio.offline(c, t)
            if (copy.isFile) {
                if (copy.length() !in 1..MAX_BYTES) return null
                FileInputStream(copy).use { extractor.setDataSource(it.fd) }
            } else {
                if (!t.phoneAudio) return null
                val uri = Uri.parse(t.document)
                if (uri.scheme != "content" || uri.authority !in setOf("com.android.externalstorage.documents",
                        "com.android.providers.media.documents", "media", c.packageName + ".install")) return null
                val file = c.contentResolver.openFileDescriptor(uri, "r") ?: return null
                file.use {
                    if (it.statSize !in 1..MAX_BYTES) return null
                    extractor.setDataSource(it.fileDescriptor)
                }
            }
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            if (abs(format.getLong(MediaFormat.KEY_DURATION) / 1000 - duration) > 1200) return null
            extractor.selectTrack(index)
            val peaks = Envelope(duration)
            if (mime == "audio/raw") {
                val buffer = ByteBuffer.allocateDirect(256 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    buffer.position(0)
                    buffer.limit(size)
                    peaks.add(buffer, format)
                    extractor.advance()
                }
            } else {
                val codec = MediaCodec.createDecoderByType(mime)
                try {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 1)
                    codec.configure(format, null, null, 0)
                    codec.start()
                    decode(extractor, codec, peaks)
                } finally {
                    codec.release()
                }
            }
            return if (Part.MUSIC.enabled(c)) peaks.finish() else null
        } finally {
            extractor.release()
        }
    }

    private suspend fun decode(source: MediaExtractor, codec: MediaCodec, peaks: Envelope) {
        val info = MediaCodec.BufferInfo()
        var done = false
        var output: MediaFormat? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!done) {
                val index = codec.dequeueInputBuffer(2000)
                if (index >= 0) {
                    val buffer = requireNotNull(codec.getInputBuffer(index))
                    val size = source.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        done = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, source.sampleTime, 0)
                        source.advance()
                    }
                }
            }
            val result = codec.dequeueOutputBuffer(info, 2000)
            if (result == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) output = codec.outputFormat
            if (result < 0) continue
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val buffer = requireNotNull(codec.getOutputBuffer(result))
                    peaks.add(buffer, output ?: codec.outputFormat)
                }
            } finally {
                codec.releaseOutputBuffer(result, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    /** Derive indices from decoded sample counts. Do not stretch a partial decode over the whole song. */
    private class Envelope(private val duration: Long) {
        private val peaks = IntArray(480)
        private var samples = 0L
        private var expected = 0L

        fun add(buffer: ByteBuffer, format: MediaFormat) {
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(rate in 8000..96000 && channels in 1..2)
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                require(format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
            val count = duration * rate * channels / 1000
            require(expected == 0L || count == expected)
            expected = count
            val values = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            while (values.hasRemaining()) {
                val bin = (samples * peaks.size / expected).toInt().coerceAtMost(peaks.lastIndex)
                val end = minOf(values.remaining().toLong(), ((bin + 1) * expected + peaks.size - 1) / peaks.size - samples)
                if (end <= 0) { samples += values.remaining(); break }
                var loudest = peaks[bin]
                repeat(end.toInt()) { loudest = maxOf(loudest, abs(values.get().toInt())) }
                peaks[bin] = loudest
                samples += end
            }
        }

        fun finish(): FloatArray? {
            if (expected == 0L || abs(samples - expected) > expected / 20) return null
            val max = peaks.maxOrNull()?.takeIf { it > 0 } ?: return null
            return FloatArray(peaks.size) { sqrt(peaks[it].toFloat() / max) }
        }
    }
}
