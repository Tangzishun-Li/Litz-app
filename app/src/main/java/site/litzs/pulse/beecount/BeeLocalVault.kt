package site.litzs.pulse.beecount

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import site.litzs.pulse.data.Part
import site.litzs.pulse.widget.BeeWidget
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class BeeRevisionConflict : Exception()

/** Independent of BeeVault and its connection token. No reference in system backups. */
internal object BeeLocalVault {
    private const val ALIAS = "litz.beecount.local.v1"
    private const val MAX_BYTES = 24 * 1024 * 1024
    private val lock = Any()

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "bee-local-v1.bin"))

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    private fun load(file: AtomicFile): BeeLibrary? {
        val input = try {
            file.openRead()
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw e
            return null
        }
        val bytes = input.use {
            check(it.channel.size() in 30L..MAX_BYTES.toLong())
            it.readBytes()
        }
        check(bytes.first().toInt() == 1 && bytes.size in 30..MAX_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 1, 12))
        cipher.updateAAD(ALIAS.toByteArray())
        val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
        return try {
            BeeLocalJson.library(JSONObject(String(plain, Charsets.UTF_8)))
        } finally {
            plain.fill(0)
        }
    }

    suspend fun read(context: Context): BeeLibrary? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            ensureActive()
            if (!Part.BEECOUNT.enabled(context)) null
            else load(file(context)).takeIf { Part.BEECOUNT.enabled(context) }
        }
    }

    suspend fun save(
        context: Context, next: BeeLibrary, previous: BeeLibrary? = null, ensureActive: () -> Unit = {},
    ): BeeLibrary = withContext(Dispatchers.IO) {
        val jobContext = coroutineContext
        fun guard() {
            jobContext.ensureActive()
            check(Part.BEECOUNT.enabled(context))
            ensureActive.invoke()
        }
        val app = context.applicationContext
        val (committed, ticket) = synchronized(lock) {
            guard()
            val file = file(context)
            val current = load(file)
            val revision = current?.revision ?: 0L
            val candidate = when {
                revision == next.revision -> next
                !matchesAfterNotifications(previous, current) -> throw BeeRevisionConflict()
                else -> next.copy(
                    remindedOn = checkNotNull(current).remindedOn,
                    cardNotifiedOn = checkNotNull(current).cardNotifiedOn,
                    notified = if (next.budgetNotices) checkNotNull(current).notified else emptySet(),
                )
            }
            val saved = candidate.copy(revision = Math.incrementExact(revision))
            saved.validate()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(revision == 0L))
            cipher.updateAAD(ALIAS.toByteArray())
            val plain = BeeLocalJson.encode(saved).toString().toByteArray()
            val bytes = try {
                require(plain.size <= MAX_BYTES - 29)
                cipher.doFinal(plain)
            } finally {
                plain.fill(0)
            }
            check(cipher.iv.size == 12)
            guard()
            val output = file.startWrite()
            try {
                output.write(1)
                output.write(cipher.iv)
                output.write(bytes)
                synchronized(BeeSessions) {
                    guard()
                    file.finishWrite(output)
                }
            } catch (e: Exception) {
                file.failWrite(output)
                throw e
            }
            // Some platform versions report a failed AtomicFile rename only in logcat.
            check(load(file)?.revision == saved.revision)
            val ticket = BeeWidget.invalidate(current, saved)
            // A secondary UI failure must never invite the user to submit a committed row twice.
            runCatching { BeeLocalSchedule.update(app, saved) }
            saved to ticket
        }
        runCatching { BeeWidget.afterSave(app, ticket, committed) }
        committed
    }

    // A reminder can fire while the user is typing. Rebase only notification markers,
    // never merge different transactions, budget settings, account metadata or schedules.
    private fun matchesAfterNotifications(before: BeeLibrary?, current: BeeLibrary?): Boolean =
        before != null && current != null && current.copy(
            revision = before.revision, remindedOn = before.remindedOn, notified = before.notified,
            cardNotifiedOn = before.cardNotifiedOn,
        ) == before
}
