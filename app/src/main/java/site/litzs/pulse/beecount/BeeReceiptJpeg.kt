package site.litzs.pulse.beecount

/** The reference must come from the local encoder, never the incoming archive. */
internal class BeeReceiptJpeg(private val reference: ByteArray) {
    private class Tags(var jfif: IntRange? = null, var icc: IntRange? = null)
    private val trusted = tags(reference)

    fun canKeep(bytes: ByteArray): Boolean {
        val incoming = tags(bytes) ?: return false
        fun matches(actual: IntRange?, expected: IntRange?): Boolean = actual == null ||
            expected != null && actual.count() == expected.count() &&
                actual.all { bytes[it] == reference[expected.first + (it - actual.first)] }
        return matches(incoming.jfif, trusted?.jfif) && matches(incoming.icc, trusted?.icc)
    }

    // Read marker lengths, not marker-like bytes inside tables or colour profiles.
    // Pixel dimensions and a full decode are checked separately by the caller.
    private fun tags(bytes: ByteArray): Tags? {
        fun byte(i: Int) = bytes[i].toInt() and 255
        fun word(i: Int) = (byte(i) shl 8) or byte(i + 1)
        fun at(i: Int, text: String) = text.indices.all { byte(i + it) == text[it].code }
        if (bytes.size < 4 || word(0) != 0xffd8) return null
        val tags = Tags()
        var pos = 2
        var frame = false
        var scan = false
        while (pos < bytes.size) {
            if (scan) while (pos < bytes.size && byte(pos) != 0xff) pos++
            if (pos == bytes.size || byte(pos) != 0xff) return null
            while (pos < bytes.size && byte(pos) == 0xff) pos++
            if (pos == bytes.size) return null
            val marker = byte(pos++)
            if (scan && (marker == 0 || marker in 0xd0..0xd7)) continue
            if (marker == 0xd9) return tags.takeIf { scan && pos == bytes.size }
            scan = false
            if (bytes.size - pos < 2) return null
            val length = word(pos)
            if (length !in 2..(bytes.size - pos)) return null
            val end = pos + length
            pos += 2
            when (marker) {
                0xe0 -> {
                    if (frame || tags.jfif != null || length != 16 || !at(pos, "JFIF\u0000") ||
                        word(end - 2) != 0) return null // No embedded thumbnail.
                    tags.jfif = pos until end
                }
                0xe2 -> {
                    // One complete RGB profile. A label alone never authorizes its contents.
                    val profile = pos + 14
                    if (frame || tags.icc != null || length < 16 + 132 ||
                        !at(pos, "ICC_PROFILE\u0000\u0001\u0001") || word(profile) != 0 ||
                        word(profile + 2) != end - profile || !at(profile + 16, "RGB ") ||
                        !at(profile + 36, "acsp")) return null
                    tags.icc = pos until end
                }
                0xc0, 0xc1, 0xc2 -> {
                    if (frame || length < 11 || length != 8 + 3 * byte(pos + 5)) return null
                    frame = true
                }
                0xda -> {
                    if (!frame || length < 8 || length != 6 + 2 * byte(pos)) return null
                    scan = true
                }
                0xc4, 0xdb -> if (length <= 2) return null
                0xdd -> if (length != 4) return null
                else -> return null // Including EXIF, XMP, comments and other APP segments.
            }
            pos = end
        }
        return null
    }
}
