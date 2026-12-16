package site.litzs.pulse.rss

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import okhttp3.Request
import site.litzs.pulse.data.*

/** Only the encrypted catalog contains subscription URLs. They may include private query tokens.
 * An independent device key lets a large OPML collection exceed the small account vault's limit.
 */
private class DeviceCatalog(private val c: Context, private val account: String) {
    private val key = LocalSecret(c, "rss-feeds-" + account.take(40))
    private val file = AtomicFile(File(c.noBackupFilesDir, "rss-sources-" + account + ".bin"))

    private fun cipher(mode: Int, iv: ByteArray): Cipher {
        val encoded = key.load() ?: run {
            check(mode == Cipher.ENCRYPT_MODE && !file.baseFile.exists())
            val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
            Base64.getEncoder().encodeToString(seed).also { key.save(it); seed.fill(0) }
        }
        val bytes = Base64.getDecoder().decode(encoded)
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, iv))
                updateAAD(account.toByteArray())
            }
        } finally { bytes.fill(0) }
    }

    fun read(): List<ReaderSource> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        val sealed = file.readFully()
        require(sealed.size in 29..2_097_180)
        val plain = cipher(Cipher.DECRYPT_MODE, sealed.copyOf(12)).doFinal(sealed, 12, sealed.size - 12)
        return try {
            val parsed = ReaderOpml.read(plain.decodeToString())
            check(parsed.skipped == 0)
            parsed.entries.map { it.copy(id = sourceId(account, it.address)) }
        } finally { plain.fill(0) }
    }

    fun write(rows: List<ReaderSource>) {
        require(rows.size <= 2000)
        if (rows.isEmpty()) {
            file.delete()
            check(!file.baseFile.exists())
            return
        }
        check(rows.all { it.address == httpsSource(it.address) && it.address.isNotBlank() })
        check(rows.distinctBy { sourceId(account, it.address) }.size == rows.size)
        val xml = ReaderOpml.write(rows, true).toByteArray()
        require(xml.size <= 2_097_152)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val sealed = try { cipher(Cipher.ENCRYPT_MODE, iv).doFinal(xml) } finally { xml.fill(0) }
        val stream = file.startWrite()
        try {
            stream.write(iv)
            stream.write(sealed)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
}

internal class DeviceReader(
    context: Context, login: ReaderLogin, private val active: () -> Boolean,
    private val exchange: suspend (Request) -> String,
) : ReaderRemote, ReaderSubscriptions {
    init { require(login.service == ReaderService.Local) }
    override val localOnly = true
    override val account = login.id
    override val writable = true
    override val editable = true
    private val catalog = DeviceCatalog(context, account)
    private var latest = emptyMap<Long, ReaderSource>()

    override fun current() = active()
    private fun checkCurrent() {
        if (!current()) throw CancellationException("已离开本地账号")
    }

    override suspend fun sources() = synchronized(catalogLock) { checkCurrent(); catalog.read() }

    override suspend fun subscribe(rows: List<ReaderSource>) = synchronized(catalogLock) {
        checkCurrent()
        val next = catalog.read() + rows.map { it.copy(address = httpsSource(it.address)) }
        catalog.write(next.distinctBy { it.address })
    }

    override suspend fun edit(before: ReaderSource, after: ReaderSource?) = synchronized(catalogLock) {
        checkCurrent()
        val rows = catalog.read()
        check(before in rows)
        val edited = rows.mapNotNull { if (it.id != before.id) it else after }
        catalog.write(edited)
    }

    override suspend fun directory(): RssSnapshot {
        val sources = sources()
        latest = sources.associateBy { it.id }
        val folders = linkedMapOf<Long, FeedCategory>()
        val feeds = sources.map { row ->
            val name = row.folder.ifBlank { "未分类" }
            val group = sourceId(account, name)
            folders[group] = FeedCategory(group, name)
            Feed(row.id, row.title, "", 0, false, group, kind = Kind.guess(row.title, row.address).code)
        }
        return RssSnapshot(folders.values.toList(), feeds, System.currentTimeMillis() / 1000)
    }

    override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch {
        val source = latest.getValue(checkNotNull(query.feed))
        require(directory.feeds.any { it.id == source.id })
        checkCurrent()
        val raw = exchange(Request.Builder().url(source.address).build())
        checkCurrent()
        val items = FeedDocument.parse(raw, source).rows
        return RssBatch(items.take(query.limit), null)
    }

    override suspend fun submit(batch: FlagBatch): Set<String> = error("本地账号没有远程标记接口")

    private companion object { val catalogLock = Any() }
}
