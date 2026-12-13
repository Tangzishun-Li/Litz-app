package site.litzs.pulse.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

/** A device-only sealed value. Names are app constants, never user or server paths. */
internal class LocalSecret(c: Context, scope: String) {
    init { require(scope.matches(Regex("[a-z0-9-]{1,54}"))) }
    private val path = AtomicFile(File(c.noBackupFilesDir, "litz-private-$scope.bin"))
    private val alias = "site.litzs.pulse.private.$scope"
    private companion object { val mutex = Any() }

    private fun key(create: Boolean): SecretKey {
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (vault.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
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

    fun exists() = path.baseFile.isFile || File(path.baseFile.path + ".bak").isFile

    fun load(): String? = synchronized(mutex) {
        if (!exists()) return@synchronized null
        val raw = path.readFully()
        check(raw.size in 29..65564)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(alias.toByteArray())
        val clear = cipher.doFinal(raw, 12, raw.size - 12)
        try { clear.decodeToString() } finally { clear.fill(0) }
    }

    fun save(value: String?) = synchronized(mutex) {
        if (value == null) {
            path.delete()
            check(!exists())
            return@synchronized
        }
        val data = value.toByteArray()
        try {
            require(data.size in 1..65536)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(!exists()))
            cipher.updateAAD(alias.toByteArray())
            check(cipher.iv.size == 12)
            val result = cipher.doFinal(data)
            val output = path.startWrite()
            try {
                output.write(cipher.iv)
                output.write(result)
                path.finishWrite(output)
            } catch (e: Exception) {
                path.failWrite(output)
                throw e
            }
        } finally { data.fill(0) }
    }
}
