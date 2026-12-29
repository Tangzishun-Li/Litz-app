package site.litzs.pulse.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class QuotaDocument(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val repo = SettingsRepository(context)
    private val readFlag = Intent.FLAG_GRANT_READ_URI_PERMISSION

    suspend fun connect(uri: Uri) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                require(uri.scheme == "content") { "请选择系统文件选择器中的文件" }
                val records = read(uri)
                val old = repo.current().quotaDocument
                val persisted =
                    try {
                        resolver.takePersistableUriPermission(uri, readFlag)
                        true
                    } catch (_: SecurityException) {
                        false
                    }
                val document = if (persisted) uri.toString() else ""
                try {
                    repo.importSubscriptions(records, document, true)
                } catch (e: Exception) {
                    if (persisted && old != document) release(document)
                    throw e
                }
                if (old != document) release(old)
                persisted
            }
        }

    suspend fun refresh(needed: (suspend () -> Boolean)? = null): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val uri = repo.current().quotaDocument
                if (uri.isEmpty() || needed?.invoke() == false) return@withLock false
                try {
                    val records = runInterruptible { read(Uri.parse(uri)) }
                    if (needed?.invoke() == false) return@withLock false
                    repo.importSubscriptions(records, uri, false)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (needed?.invoke() != false) repo.markQuotaDocumentFailed(uri)
                    throw e
                }
            }
        }

    suspend fun disconnect() =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val old = repo.current().quotaDocument
                repo.unlinkQuotaDocument()
                release(old)
            }
        }

    private fun release(raw: String) {
        if (raw.isNotBlank())
            try {
                resolver.releasePersistableUriPermission(Uri.parse(raw), readFlag)
            } catch (_: SecurityException) {}
    }

    private fun read(uri: Uri): List<Subscription> {
        val raw =
            resolver.openInputStream(uri)?.buffered()?.use { stream ->
                val buffer = ByteArray(256 * 1024 + 1)
                var count = 0
                while (count < buffer.size) {
                    val n = stream.read(buffer, count, buffer.size - count)
                    if (n < 0) break
                    count += n
                }
                require(count < buffer.size) { "快照文件超过 256 KB" }
                buffer.decodeToString(0, count).removePrefix("\uFEFF")
            } ?: error("无法读取快照文件")
        return importQuotaSnapshot(raw)
    }

    private companion object {
        val lock = Mutex()
    }
}
