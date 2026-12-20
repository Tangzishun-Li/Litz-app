package site.litzs.pulse.ops

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface OpsVaultPort {
    fun read(): String?
    fun write(value: String?)
    fun clear()
}

/**
 * Device-only AES-GCM storage for account-scoped ops summaries, histories and event state.
 * Nothing in this file leaves the app sandbox; the encrypted file is excluded from backup data.
 */
internal class OpsVault(context: Context) : OpsVaultPort {
    private val app = context.applicationContext
    private val path = AtomicFile(File(app.noBackupFilesDir, "ops-v1.dat"))
    private val alias = "site.litzs.pulse.ops.v1"
    private companion object {
        // Widgets, background work and the app create separate vault instances
        // for the same AtomicFile and Android Keystore alias.
        val lock = Any()
    }

    private fun key(create: Boolean): SecretKey {
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (vault.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }

    private fun exists(): Boolean = path.baseFile.isFile || File(path.baseFile.path + ".bak").isFile

    private fun delete() {
        runCatching { path.delete() }
        if (exists()) {
            runCatching { path.baseFile.delete() }
            runCatching { File(path.baseFile.path + ".bak").delete() }
        }
    }

    override fun read(): String? = synchronized(lock) {
        if (!exists()) return@synchronized null
        try {
            val raw = path.readFully()
            check(raw.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw, 0, 12))
            cipher.updateAAD(alias.toByteArray())
            val plain = cipher.doFinal(raw, 12, raw.size - 12)
            try {
                plain.decodeToString()
            } finally {
                plain.fill(0)
            }
        } catch (_: Exception) {
            delete()
            null
        }
    }

    override fun write(value: String?) = synchronized(lock) {
        if (value == null) {
            delete()
            return@synchronized
        }
        val data = value.toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(!exists()))
            cipher.updateAAD(alias.toByteArray())
            check(cipher.iv.size == 12)
            val encrypted = cipher.doFinal(data)
            val output = path.startWrite()
            try {
                output.write(cipher.iv)
                output.write(encrypted)
                path.finishWrite(output)
            } catch (e: Exception) {
                path.failWrite(output)
                throw e
            }
        } finally {
            data.fill(0)
        }
    }

    override fun clear() = synchronized(lock) { delete() }
}
