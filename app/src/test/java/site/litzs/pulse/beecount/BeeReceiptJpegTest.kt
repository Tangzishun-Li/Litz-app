package site.litzs.pulse.beecount

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Synthetic marker streams exercise the privacy gate. BeeJourneyTest also decodes real JPEGs.
class BeeReceiptJpegTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun segment(marker: Int, payload: ByteArray) =
        bytes(255, marker, (payload.size + 2) shr 8, payload.size + 2) + payload

    private val jfif = segment(0xe0, "JFIF\u0000".toByteArray() + bytes(1, 1, 0, 0, 1, 0, 1, 0, 0))
    private val profile = ByteArray(132).apply {
        this[3] = size.toByte()
        "RGB ".toByteArray().copyInto(this, 16)
        "acsp".toByteArray().copyInto(this, 36)
        bytes(255, 225).copyInto(this, 56) // Not an APP1 marker inside a profile.
    }
    private val icc = segment(0xe2, "ICC_PROFILE\u0000".toByteArray() + bytes(1, 1) + profile)
    private val frame = segment(0xc0, bytes(8, 0, 1, 0, 1, 1, 1, 17, 0))
    private val scan = segment(0xda, bytes(1, 1, 0, 0, 63, 0)) + bytes(1, 255, 0, 225, 255, 208, 2)
    private fun jpeg(tags: ByteArray) = bytes(255, 216) + tags + frame + scan + bytes(255, 217)
    private val reference = jpeg(jfif + icc)
    private val policy = BeeReceiptJpeg(reference)

    @Test fun exactEncoderMetadataAndUnmarkedImagesCanRoundTrip() {
        assertTrue(policy.canKeep(reference.copyOf()))
        assertTrue(policy.canKeep(jpeg(jfif)))
        assertTrue(policy.canKeep(jpeg(byteArrayOf())))
        assertFalse(BeeReceiptJpeg(jpeg(jfif)).canKeep(reference))
        assertFalse(policy.canKeep(jpeg(jfif + icc.copyOf().apply { this[70] = 1 })))
        assertFalse(policy.canKeep(jpeg(jfif.copyOf().apply { this[12] = 1 })))
    }

    @Test fun fragmentsDuplicatesThumbnailsAndExtraMetadataAreNeverTrusted() {
        val extra = segment(0xfe, "synthetic".toByteArray())
        for (tags in listOf(
            jfif + jfif, icc + icc, jfif.copyOf().apply { this[lastIndex] = 1 },
            icc.copyOf().apply { this[17] = 2 }, icc.copyOf().apply { this[21] = 1 },
            jfif + extra, jfif + icc + segment(0xe1, "Exif".toByteArray()),
            segment(0xe2, "ICC_PROFILE".toByteArray()), segment(0xee, bytes(1)),
        )) {
            val suspect = jpeg(tags)
            assertFalse(policy.canKeep(suspect))
            assertFalse(BeeReceiptJpeg(suspect).canKeep(suspect))
        }
        assertFalse(policy.canKeep(reference.dropLast(2).toByteArray() + extra + scan + bytes(255, 217)))
    }

    @Test fun truncatedSegmentsBadLengthsAndTrailingBytesFailClosed() {
        for (end in reference.indices) assertFalse(policy.canKeep(reference.copyOf(end)))
        assertFalse(policy.canKeep(reference + bytes(255, 217)))
        assertFalse(policy.canKeep(jpeg(bytes(255, 224, 255, 255))))
        assertFalse(policy.canKeep(jpeg(bytes(255, 224, 0, 1))))
    }
}
