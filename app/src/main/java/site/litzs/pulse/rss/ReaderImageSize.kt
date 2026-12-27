package site.litzs.pulse.rss

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import kotlin.math.roundToInt

/** Decoded variants share the account's original bytes, never a smaller variant's pixels. */
internal sealed class ReaderImageSize(val key: String) {
    class Edge(private val edge: Int) : ReaderImageSize(edge.toString()) {
        init { require(edge in 32..2048) }

        override fun decode(bytes: ByteArray, options: BitmapFactory.Options): Bitmap? {
            // Keep ordinary article, thumbnail and cache-only probes on their existing policy.
            val size = maxOf(options.outWidth, options.outHeight)
            options.inSampleSize = 1
            while (size / options.inSampleSize > edge) options.inSampleSize *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }
    }

    class Brief private constructor(
        key: String, private val width: Int, private val height: Int,
    ) : ReaderImageSize(key) {
        companion object {
            private const val PREVIEW_EDGE = 1536
            private const val MAX_EDGE = 4096
            private const val MAX_PIXELS = 4L * 1024 * 1024
            val Detail = Brief("brief-detail", MAX_EDGE, MAX_EDGE)

            fun preview(widthPx: Int, heightPx: Int): Brief {
                val width = widthPx.coerceIn(1, PREVIEW_EDGE)
                val height = heightPx.coerceIn(1, PREVIEW_EDGE)
                return Brief("brief-$width-$height", width, height)
            }
        }

        // Sample conservatively ABOVE the fitted size, unless the decoded pixels would
        // exceed 16 MiB (ARGB_8888) or a 4096 px side. Never multiply dimensions as Int.
        fun sample(w: Int, h: Int): Int {
            val fit = minOf(1.0, width.toDouble() / w, height.toDouble() / h)
            var step = 1
            while (step * 2 * fit <= 1.0) step *= 2
            while (true) {
                val x = (w + step - 1) / step
                val y = (h + step - 1) / step
                if (maxOf(x, y) <= MAX_EDGE && x.toLong() * y <= MAX_PIXELS) return step
                step *= 2
            }
        }

        override fun decode(bytes: ByteArray, options: BitmapFactory.Options): Bitmap? {
            options.inSampleSize = sample(options.outWidth, options.outHeight)
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            options.inScaled = false
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            if (maxOf(raw.width, raw.height) > MAX_EDGE || raw.allocationByteCount > MAX_PIXELS * 4) {
                raw.recycle()
                return null
            }
            val scale = minOf(width.toDouble() / raw.width, height.toDouble() / raw.height)
            if (scale >= 1.0) return raw
            // Only this local, unpublished intermediate may be recycled.
            val fitted = Bitmap.createScaledBitmap(raw, (raw.width * scale).roundToInt().coerceAtLeast(1),
                (raw.height * scale).roundToInt().coerceAtLeast(1), true)
            if (fitted !== raw) raw.recycle()
            return fitted
        }
    }

    abstract fun decode(bytes: ByteArray, options: BitmapFactory.Options): Bitmap?
}
