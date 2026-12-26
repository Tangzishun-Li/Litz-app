package site.litzs.pulse.data

import android.system.Os
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Only disposable files in the phone's private cache. No library/shelf mutations. */
internal object DesktopBookFiles {
    const val INDEX_CAP = 26L shl 20
    private val disposable = Regex("approval--?[0-9]{1,20}[.](index|blob|clear)")
    private val active = mutableSetOf<File>()

    // The application has one process. Registration and the startup sweep
    // cannot interleave. Never keep a lock across a download or decryption.
    @Synchronized
    fun reap(cache: File) {
        cache.listFiles()?.forEach { file ->
            if (disposable.matches(file.name) && file !in active && file.isFile) file.delete()
        }
    }

    suspend fun <T> temporary(cache: File, suffix: String, useFile: suspend (File) -> T): T {
        require(suffix in listOf(".index", ".blob", ".clear"))
        val file = synchronized(this) {
            File.createTempFile("approval-", suffix, cache).also { active.add(it) }
        }
        try {
            Os.chmod(file.path, 0x180) // 0600
            return useFile(file)
        } finally {
            synchronized(this) {
                file.delete()
                active.remove(file)
            }
        }
    }

    // Same single-entry bounds as the desktop reader. Reject oversized
    // directories, split/ZIP64 archives and incomplete downloads before ZipFile.
    private fun single(file: File, name: String, max: Long): ZipFile {
        RandomAccessFile(file, "r").use { src ->
            val end = src.length() - 22
            require(end > 0 && src.length() <= DesktopBooks.CAP)
            src.seek(end)
            val bytes = ByteArray(22).also { src.readFully(it) }
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(header.int == 0x06054b50 && header.int == 0 && header.int == 0x00010001)
            val size = header.int
            val offset = header.int
            require(size in 46..4096 && offset > 0 && offset.toLong() + size == end &&
                header.short.toInt() == 0)
            src.seek(offset.toLong() + 42)
            require(src.readInt() == 0) // entry starts at the beginning of this file
        }
        val archive = ZipFile(file)
        try {
            val entry = requireNotNull(archive.getEntry(name))
            require(archive.size() == 1 && !entry.isDirectory && entry.size in 1..max)
            return archive
        } catch (t: Throwable) {
            archive.close()
            throw t
        }
    }

    private suspend fun decrypt(
        file: File, plain: File, password: CharArray, master: ByteArray?, limit: Long,
    ): ByteArray? {
        require(plain.parentFile!!.usableSpace > limit + (16L shl 20))
        val cap = if (master == null) INDEX_CAP else DesktopBooks.CAP
        return single(file, "litz-v1.enc", cap).use { zip ->
            val part = requireNotNull(zip.getEntry("litz-v1.enc"))
            CheckedInputStream(zip.getInputStream(part), CRC32()).use { input ->
                val key = ArchiveCipher.openApprovalEntry(input, plain, password, master, limit)
                if (input.checksum.value != part.crc) {
                    key?.fill(0)
                    throw LibraryIssue("原件校验失败，请重新上传")
                }
                key
            }
        }
    }

    suspend fun readIndex(file: File, password: CharArray): JSONObject =
        temporary(file.parentFile!!, ".clear") { plain ->
            require(file.length() in 1..INDEX_CAP)
            decrypt(file, plain, password, null, INDEX_CAP)
            single(plain, "index", 24L shl 20).close()
            LibraryBooks.readIndex(plain)
        }

    private suspend fun digest(input: InputStream, length: Long): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var size = 0L
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                size += n
                require(n > 0 && size <= length)
                hash.update(buffer, 0, n)
            }
            require(size == length)
            return hash.digest().joinToString("") { "%02x".format(it) }
        } finally { buffer.fill(0) }
    }

    suspend fun localHash(source: File, book: DesktopOriginal): String {
        require(book.length in 1..DesktopBooks.limit(book.ext) && book.id.matches(Regex("[a-f0-9]{32}")))
        require(source.isFile && source.length() == book.length)
        return source.inputStream().use { digest(it, book.length) }.also { require(it.startsWith(book.id)) }
    }

    /** A valid encrypted object belonging to another book must never be delegated. */
    suspend fun verifiedKey(file: File, book: DesktopOriginal, hash: String, master: ByteArray): ByteArray =
        temporary(file.parentFile!!, ".clear") { plain ->
            require(book.length in 1..DesktopBooks.limit(book.ext) && book.file.size <= DesktopBooks.CAP)
            require(hash.startsWith(book.id) && file.length() == book.file.size && BlobId.identify(file) == book.file)
            val key = requireNotNull(decrypt(file, plain, CharArray(0), master, book.length + (1L shl 20)))
            try {
                single(plain, "original", book.length).use { zip ->
                    val part = requireNotNull(zip.getEntry("original"))
                    require(part.size == book.length)
                    CheckedInputStream(zip.getInputStream(part), CRC32()).use { input ->
                        require(digest(input, book.length) == hash && input.checksum.value == part.crc)
                    }
                }
                key
            } catch (t: Throwable) {
                key.fill(0)
                throw t
            }
        }
}
