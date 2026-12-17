package site.litzs.pulse.beecount

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import site.litzs.pulse.data.Part
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A disabled or replaced screen cannot submit, persist a late response or clear a newer marker. */
internal object BeeSessions {
    private var lease: BeeLease? = null

    @Synchronized
    fun change(context: Context, enabled: Boolean) {
        if (!enabled) lease?.cancel()
        context.getSharedPreferences("sections_v3", 0).edit().putBoolean(Part.BEECOUNT.name, enabled).apply()
    }

    @Synchronized
    fun open(context: Context): BeeLease {
        lease?.cancel()
        val app = context.applicationContext
        return BeeLease { Part.BEECOUNT.enabled(app) }.also { lease = it }
    }
}

internal class BeeVault(context: Context, private val lease: BeeLease) : BeeStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "bee-v1.bin"))

    private fun secret(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        beeCheck(create, BeeProblem.STORAGE)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private fun load(): SavedBee? {
        val input = try {
            file.openRead()
        } catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return null
        }
        val bytes = input.use {
            beeCheck(it.channel.size() in 30L..MAX_BYTES.toLong(), BeeProblem.STORAGE)
            it.readBytes()
        }
        beeCheck(bytes.size in 30..MAX_BYTES && bytes.first().toInt() == 1, BeeProblem.STORAGE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(false), GCMParameterSpec(128, bytes, 1, 12))
        cipher.updateAAD(ALIAS.toByteArray())
        val raw = cipher.doFinal(bytes, 13, bytes.size - 13)
        val json = try { JSONObject(String(raw, Charsets.UTF_8)) } finally { raw.fill(0) }
        val website = if (json.isNull("website")) "" else json.getString("website")
        val connection = BeeConnection.of(json.getString("base"), json.getString("pat"), website,
            identity = json.getString("id"))
        val marker = json.optJSONObject("pending")?.let {
            Pending(it.getString("key"), it.getString("ledger"), it.getString("title"), it.getString("currency"),
                EntryType.valueOf(it.getString("kind")), it.getString("amount"), Instant.parse(it.getString("time")),
                ZoneId.of(it.optString("zone", "Z")))
        }
        return SavedBee(connection, marker)
    }

    private fun save(connection: BeeConnection, marker: Pending?) {
        val data = JSONObject().put("base", connection.service).put("pat", connection.token)
            .put("website", connection.customWebsite).put("id", connection.identity)
        if (marker != null) data.put("pending", JSONObject()
            .put("key", marker.key).put("ledger", marker.ledgerId).put("title", marker.ledgerTitle)
            .put("kind", marker.kind.name).put("currency", marker.currency)
            .put("amount", marker.amount).put("time", marker.instant.toString()).put("zone", marker.zone.id))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret(true))
        cipher.updateAAD(ALIAS.toByteArray())
        beeCheck(cipher.iv.size == 12, BeeProblem.STORAGE)
        val plain = data.toString().toByteArray()
        val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        beeCheck(encrypted.size + 13 <= MAX_BYTES, BeeProblem.STORAGE)
        lease.checkActive()
        val output = file.startWrite()
        try {
            output.write(1)
            output.write(cipher.iv)
            output.write(encrypted)
            lease.checkActive()
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        val verified = load()
        beeCheck(verified != null && verified.connection.identity == connection.identity && verified.pending == marker, BeeProblem.STORAGE)
    }

    private suspend fun <T> access(block: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(ioLock) {
            lease.checkActive()
            try {
                block()
            } catch (e: BeeFailure) {
                throw e
            } catch (_: Exception) {
                throw BeeFailure(BeeProblem.STORAGE)
            }
        }
    }

    override suspend fun read(): SavedBee? = access { load() }

    override suspend fun replace(connection: BeeConnection) = access {
        beeCheck(load()?.pending == null, BeeProblem.LOCKED)
        save(connection, null)
    }

    override suspend fun lock(connection: BeeConnection, pending: Pending) = access {
        val previous = load()
        beeCheck(previous?.connection?.identity == connection.identity, BeeProblem.STOPPED)
        beeCheck(previous?.pending == null, BeeProblem.LOCKED)
        save(connection, pending)
    }

    override suspend fun resolve(connection: BeeConnection, key: String) = access {
        val previous = load()
        beeCheck(previous != null && previous.connection.identity == connection.identity && previous.pending?.key == key, BeeProblem.LOCKED)
        save(connection, null)
    }

    override suspend fun remove() = access {
        // Loss of a hardware key must not strand an unusable connection on this phone.
        val current = try { load() } catch (_: Exception) { null }
        beeCheck(current?.pending == null, BeeProblem.LOCKED)
        lease.checkActive()
        file.delete()
        beeCheck(!file.baseFile.exists(), BeeProblem.STORAGE)
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
    }

    private companion object {
        const val MAX_BYTES = 65536
        const val ALIAS = "litz.beecount.v1"
        val ioLock = Any()
    }
}
