package site.litzs.pulse.reader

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
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Optional HTTP Basic login only for a user-configured HTTPS OPDS catalog. Never part of source
 * JSON, shelf state, debug text or a Pulse station request.
 */
internal object CatalogAccess {
    private const val KEY = "site.litzs.pulse.opds.1"

    private fun file(c: Context, s: ReadingSource) =
        AtomicFile(File(c.noBackupFilesDir, "opds-" + digest(s.id + "\n" + s.url)))

    private fun identity(s: ReadingSource) = (KEY + "\n" + s.id + "\n" + s.url).toByteArray()

    fun saved(c: Context, s: ReadingSource) =
        file(c, s).let { it.baseFile.isFile || File(it.baseFile.path + ".bak").isFile }

    @Synchronized
    fun clear(c: Context, s: ReadingSource) {
        file(c, s).delete()
    }

    fun allowed(s: ReadingSource, url: String): Boolean {
        if (s.mode != "opds") return false
        val home = s.url.toHttpUrlOrNull() ?: return false
        val dest = url.toHttpUrlOrNull() ?: return false
        return home.isHttps &&
            dest.isHttps &&
            home.host == dest.host &&
            home.port == dest.port &&
            home.username.isEmpty() &&
            home.password.isEmpty() &&
            dest.username.isEmpty() &&
            dest.password.isEmpty()
    }

    private fun key(make: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY, null) as? SecretKey)?.let {
            return it
        }
        check(make) { "请在书源管理中重新填写书库账号" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                        KEY,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    @Synchronized
    fun save(c: Context, s: ReadingSource, user: String, password: String) {
        require(allowed(s, s.url)) { "书库账号只支持 HTTPS 地址" }
        require(
            user.isNotBlank() &&
                user.length <= 255 &&
                ':' !in user &&
                password.isNotEmpty() &&
                password.length <= 2048
        ) {
            "请填写有效的书库账号和密码"
        }
        val value = Credentials.basic(user, password, Charsets.UTF_8).toByteArray()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(identity(s))
            require(cipher.iv.size == 12)
            BookFiles.atomic(file(c, s).baseFile, cipher.iv + cipher.doFinal(value))
        } finally {
            value.fill(0)
        }
    }

    @Synchronized
    fun header(c: Context, s: ReadingSource, url: String): String? {
        if (!allowed(s, url) || !saved(c, s)) return null
        try {
            val raw = file(c, s).readFully()
            require(raw.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw, 0, 12))
            cipher.updateAAD(identity(s))
            val value = cipher.doFinal(raw, 12, raw.size - 12)
            return try {
                value.decodeToString()
            } finally {
                value.fill(0)
            }
        } catch (_: Exception) {
            error("无法读取书库账号，请在书源管理中重新填写")
        }
    }
}
