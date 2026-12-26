package site.litzs.pulse.beecount

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val ATT_FORMAT = "LitzAttachments1"
private const val MIB = 1024 * 1024
private const val ATT_COUNT = 1024
private const val LIMIT_TEXT = "附件包超出安全范围。包体最多 32 MiB，解包最多 40 MiB，最多 1024 张，单图最多 4 MiB。"
private const val BAD_ARCHIVE = "附件包清单、图片或目录无效。请使用 Litz 附件 ZIP 或原版专用附件 tar.gz。"
private fun guard(valid: Boolean, message: String = BAD_ARCHIVE) {
    if (!valid) throw BeeMigrationIssue(message)
}

internal class AttachmentSet(
    val originalNumber: Long?, val files: List<String>, val images: BeeReceipt?,
    val invalid: Int, val converted: Int, val matched: Int?,
)
internal class AttachmentPackage(
    val native: Boolean, val groups: List<AttachmentSet>, val skipped: Int, val extra: Int,
)

// Ids of independent CSV imports may differ. Match a shared import key only in tandem
// with a digest of the complete transaction fields, never by time, amount or row order alone.
private fun BeeRow.attachmentProof(): String {
    val values = listOf(
        date.withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), kind, amount.toString(), currency,
        if (transfer) "" else category, account, toAccount, if (transfer) toAmount.toString() else "0", note,
    )
    return beeDigest(values.joinToString("") { it.toByteArray().size.toString() + ":" + it })
}
private fun BeeRow.directKey() = beeDigest("litz|$id").take(32)
private fun ByteArray.sha(): String {
    val digits = "0123456789abcdef"
    val result = MessageDigest.getInstance("SHA-256").digest(this)
    return buildString(64) {
        for (v in result) {
            append(digits[(v.toInt() ushr 4) and 15])
            append(digits[v.toInt() and 15])
        }
    }
}

internal fun BeeBookData.attachmentZip(): ByteArray {
    val output = ByteArrayOutputStream()
    val items = JSONArray()
    val names = hashSetOf<String>()
    ZipOutputStream(output).use { zip ->
        fun put(name: String, bytes: ByteArray) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
        for (row in entries) {
            val album = row.receipt ?: continue
            val direct = row.directKey()
            val key = beeImportKey(row.id) ?: direct
            val proof = row.attachmentProof()
            for ((index, picture) in album.images().withIndex()) {
                guard(items.length() < ATT_COUNT, LIMIT_TEXT)
                val bytes = Base64.decode(picture.data, Base64.NO_WRAP)
                try {
                    val name = "sha_" + bytes.sha() + ".jpg"
                    if (names.add(name)) put("images/$name", bytes)
                    items.put(JSONObject().put("rowKey", direct).put("sourceKey", key).put("proof", proof)
                        .put("sortOrder", index).put("fileName", name).put("fileSize", bytes.size))
                } finally { bytes.fill(0) }
            }
        }
        guard(items.length() > 0, "当前账本没有小票。")
        val header = JSONObject().put("litzFormat", ATT_FORMAT).put("version", 1)
            .put("count", items.length()).put("exportedAt", Instant.now().toString()).put("attachments", items)
        put("metadata.json", header.toString().toByteArray())
    }
    return output.toByteArray()
}

private class Bound(input: InputStream, private var left: Int) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) guard(--left >= 0, LIMIT_TEXT) }
    override fun read(bytes: ByteArray, off: Int, len: Int): Int = super.read(bytes, off, len).also {
        if (it > 0) { left -= it; guard(left >= 0, LIMIT_TEXT) }
    }
    override fun skip(n: Long): Long = super.skip(n.coerceAtMost(left.toLong())).also { left -= it.toInt() }
}

private fun InputStream.exactly(size: Int): ByteArray {
    val buffer = ByteArray(size)
    var seen = 0
    while (seen < size) {
        val n = read(buffer, seen, size - seen)
        guard(n > 0)
        seen += n
    }
    return buffer
}
private fun ByteArray.octal(start: Int, length: Int): Int {
    val s = String(this, start, length, Charsets.US_ASCII).trim('\u0000', ' ')
    guard(s.isNotEmpty() && s.all { it in '0'..'7' })
    return s.toIntOrNull(8) ?: throw BeeMigrationIssue(BAD_ARCHIVE)
}
private fun leaf(s: String): Boolean = s.isNotEmpty() && s.toByteArray().size <= 180 &&
    !s.startsWith('.') && !s.endsWith('.') && !s.endsWith(' ') && ".." !in s &&
    s.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

private class Photo(val hash: String, val bytes: Int, val image: BeeReceipt?, val converted: Boolean)

// Some Android JPEG encoders include an sRGB ICC profile even for a blank ARGB_8888 bitmap.
// Sample only local output, once. Without a reference no application metadata is retained.
private val receiptJpeg by lazy {
    val reference = runCatching {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output))
            output.toByteArray()
        } finally { bitmap.recycle() }
    }.getOrElse { byteArrayOf() }
    BeeReceiptJpeg(reference)
}

// Preserve already normalized JPEGs across Android round trips. Other input follows the
// same bounded JPEG normalization used for full BeeCount migrations, stripping EXIF.
private fun photo(bytes: ByteArray, name: String): Photo {
    val hash = bytes.sha()
    fun invalid() = Photo(hash, bytes.size, null, false)
    if (name.startsWith("sha_") && !hash.equals(name.removePrefix("sha_").substringBefore('.'), true)) return invalid()
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    val longest = maxOf(opts.outWidth, opts.outHeight)
    if (longest !in 1..7000 || minOf(opts.outWidth, opts.outHeight) <= 0 ||
        opts.outWidth.toLong() * opts.outHeight > 18L * MIB ||
        opts.outMimeType !in setOf("image/jpeg", "image/webp", "image/png")) return invalid()
    val raw = opts.outMimeType == "image/jpeg" && bytes.size in 4..1_200_000 && longest <= BEE_RECEIPT_MAX_EDGE &&
        receiptJpeg.canKeep(bytes)
    if (raw) {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return invalid()
        bitmap.recycle()
        return Photo(hash, bytes.size, BeeReceipt("image/jpeg", Base64.encodeToString(bytes, Base64.NO_WRAP)), false)
    }
    return Photo(hash, bytes.size, beeOriginalImage(bytes), true)
}

private class Media {
    private var header: ByteArray? = null
    private var count = 0
    private var remaining = 40 * MIB
    private var skipped = 0
    private var held = 0L
    private val images = linkedMapOf<String, Photo>()

    private fun accept(name: String, dir: Boolean, read: (Int) -> ByteArray) {
        guard(++count <= ATT_COUNT + 128, LIMIT_TEXT)
        val folder = name.substringBefore('/')
        val base = name.substringAfter('/', "")
        val allowed = folder in setOf("images", "avatar", "custom_icons")
        guard(if (dir) allowed && (name == folder || name == "$folder/")
            else name == "metadata.json" || allowed && leaf(base))
        val data = read(minOf(remaining, if (dir) 0 else if (name == "metadata.json") 2*MIB else 4*MIB))
        remaining -= data.size
        when {
            dir -> guard(data.isEmpty())
            name == "metadata.json" -> { guard(header == null); header = data }
            folder == "images" -> {
                val old = images[base]
                if (old == null) {
                    guard(images.size < ATT_COUNT, LIMIT_TEXT)
                    val picture = photo(data, base)
                    held += picture.image?.encodedSize ?: 0
                    guard(held <= 36L*MIB, LIMIT_TEXT)
                    images[base] = picture
                } else guard(old.hash == data.sha())
            }
            else -> skipped++
        }
        if (name != "metadata.json") data.fill(0)
    }

    fun zip(stream: InputStream) {
        ZipInputStream(stream).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                accept(e.name, e.isDirectory) { max ->
                    guard(e.size <= max.toLong(), LIMIT_TEXT)
                    try { zip.beeRead(max) } catch (_: IllegalArgumentException) { throw BeeMigrationIssue(LIMIT_TEXT) }
                }
                zip.closeEntry()
            }
        }
    }

    // Only regular, bounded ustar records are consumed. Never follow links or write member paths.
    fun gzip(stream: InputStream) {
        Bound(GZIPInputStream(stream), 42*MIB).use { source ->
            while (true) {
                val block = source.exactly(512)
                if (block.all { it.toInt() == 0 }) {
                    val padding = source.beeRead(2*MIB)
                    guard(padding.size >= 512 && padding.size%512 == 0 && padding.all { it.toInt() == 0 })
                    break
                }
                val checksum = block.octal(148, 8)
                var sum = 0
                for (i in block.indices) sum += if (i in 148..155) 32 else (block[i].toInt() and 255)
                guard(sum == checksum && block[156].toInt() in setOf(0, 48, 53))
                guard((345 until 500).all { block[it].toInt() == 0 })
                val nameEnd = (0 until 100).firstOrNull { block[it].toInt() == 0 } ?: 100
                guard((nameEnd until 100).all { block[it].toInt() == 0 })
                val name = block.copyOfRange(0, nameEnd).decodeToString(throwOnInvalidSequence = true)
                val size = block.octal(124,12)
                accept(name, block[156].toInt() == 53) { max ->
                    guard(size <= max, LIMIT_TEXT)
                    source.exactly(size)
                }
                guard(source.exactly((512-size%512)%512).all { it.toInt() == 0 })
            }
        }
    }

    fun review(book: BeeBookData): AttachmentPackage {
        val raw = header ?: throw BeeMigrationIssue(BAD_ARCHIVE)
        val text = raw.decodeToString(throwOnInvalidSequence = true)
        var depth = 0
        var literal = false
        var escape = false
        for (c in text) {
            when {
                escape -> escape = false
                literal && c == '\\' -> escape = true
                c == '"' -> literal = !literal
                !literal && (c.code == 39 || c == '/' || c == '#' || c.code == 92) -> throw BeeMigrationIssue(BAD_ARCHIVE)
                !literal && (c == '[' || c == '{') -> guard(++depth <= 12)
                !literal && (c == ']' || c == '}') -> guard(--depth >= 0)
            }
        }
        guard(depth == 0 && !literal)
        val meta = JSONObject(text)
        val native = meta.optString("litzFormat") == ATT_FORMAT
        guard(if (native) meta.getInt("version") == 1 else !meta.has("litzFormat") && meta.optInt("version", 1) in 1..3)
        val items = meta.getJSONArray("attachments")
        guard(items.length() <= ATT_COUNT, LIMIT_TEXT)
        guard(!meta.has("count") || meta.getInt("count") == items.length())
        guard(items.length() > 0, "包中没有流水小票。头像和自定义图标不会导入。")
        val groups = sortedMapOf<String, MutableList<JSONObject>>()
        fun hash(value: String, n: Int) = value.length == n && value.all { it in 'a'..'f' || it in '0'..'9' }
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            guard(leaf(item.getString("fileName")))
            val key = if (native) {
                val direct = item.getString("rowKey")
                guard(hash(direct,32) && hash(item.getString("sourceKey"),32) && hash(item.getString("proof"),64))
                direct
            } else {
                val number = item.optLong("transactionId",0)
                if (number > 0) "tx-$number" else "file-$i"
            }
            groups.getOrPut(key) { mutableListOf() }.add(item)
        }
        val known = hashMapOf<String, MutableList<Int>>()
        if (native) for ((i,row) in book.entries.withIndex()) {
            known.getOrPut(row.directKey()) { mutableListOf() }.add(i)
            beeImportKey(row.id)?.let { known.getOrPut(it) { mutableListOf() }.add(i) }
        }
        val referenced = mutableSetOf<String>()
        val result = groups.map { (key,group) ->
            group.sortBy { it.optLong("sortOrder", 0) }
            val master = group.first()
            val target = if (native) {
                val candidates = known[key].orEmpty() + known[master.getString("sourceKey")].orEmpty()
                candidates.distinct().singleOrNull()?.takeIf { book.entries[it].attachmentProof() == master.getString("proof") }
            } else null
            val incoming = mutableListOf<BeeReceipt>()
            val files = mutableListOf<String>()
            var converted = 0
            var invalid = 0
            for ((position,item) in group.withIndex()) {
                val file = item.getString("fileName")
                val photo = images[file]
                files += file
                referenced += file
                if (native) {
                    guard(item.getString("proof") == master.getString("proof") &&
                        item.getString("sourceKey") == master.getString("sourceKey") &&
                        item.getInt("sortOrder") == position && file.startsWith("sha_"))
                    if (item.getInt("fileSize") != photo?.bytes) { invalid++; continue }
                }
                if (position >= 9 || photo?.image == null) { invalid++; continue }
                incoming += photo.image
                if (photo.converted) converted++
            }
            AttachmentSet(if (native) null else master.optLong("transactionId",0).takeIf { it > 0 },
                files, BeeReceipt.combine(incoming),invalid,converted,target)
        }
        return AttachmentPackage(native, result, skipped, images.keys.count { it !in referenced })
    }
}

internal fun attachmentPackage(input: InputStream, book: BeeBookData): AttachmentPackage {
    val stream = BufferedInputStream(Bound(input,32*MIB))
    stream.mark(4)
    val prefix = (stream.read() shl 8) or stream.read()
    stream.reset()
    val media = Media()
    when (prefix) {
        0x504b -> media.zip(stream)
        0x1f8b -> media.gzip(stream)
        else -> throw BeeMigrationIssue(BAD_ARCHIVE)
    }
    return media.review(book)
}
