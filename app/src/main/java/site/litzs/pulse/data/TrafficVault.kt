package site.litzs.pulse.data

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
import org.json.JSONArray
import org.json.JSONObject

// Only this class and the repository handle plaintext URLs. UI snapshots carry TrafficLine.
internal class StoredTraffic(val line: TrafficLine, val address: String) {
    fun json(): JSONObject {
        val u = line.usage
        return JSONObject()
            .put("id", line.id)
            .put("name", line.label)
            .put("link", address)
            .put("mode", line.route.name)
            .put("days", line.leadDays)
            .put("time", line.checked)
            .put("attempt", line.attempt)
            .put("status", line.state.name)
            .put("via", line.via?.name)
            .put("upload", u.upload)
            .put("download", u.download)
            .put("total", u.total)
            .put("expire", u.expire)
            .put("overrideExpiry",line.manualExpiry)
            .put("client",line.client.name)
    }

    companion object {
        fun parse(j: JSONObject): StoredTraffic {
            fun num(k: String) = j.optLong(k, -1).takeIf { it >= 0 }
            val u = TrafficUsage(num("upload"), num("download"), num("total"), num("expire"))
            val line =
                TrafficLine(
                    j.getString("id"),
                    j.getString("name"),
                    TrafficRoute.valueOf(j.getString("mode")),
                    j.optInt("days"),
                    u,
                    j.optLong("time"),
                    j.optLong("attempt"),
                    LookupState.parse(j.optString("status")),
                    TrafficRoute.entries.firstOrNull { it.name == j.optString("via") },
                    num("overrideExpiry")?.takeIf { it in 1L..253402300799L },
                    TrafficClient.parse(j.optString("client")),
                )
            return StoredTraffic(line, j.getString("link"))
        }
    }
}

internal class TrafficVault(c: Context) {
    private val path = AtomicFile(File(c.noBackupFilesDir, "traffic-v1.dat"))
    private val alias = "site.litzs.pulse.traffic.v1"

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

    fun load(): List<StoredTraffic> {
        if (!exists()) return emptyList()
        val raw = path.readFully()
        check(raw.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(alias.toByteArray())
        val plain = cipher.doFinal(raw, 12, raw.size - 12)
        try {
            val array = JSONArray(plain.decodeToString())
            return List(array.length()) { StoredTraffic.parse(array.getJSONObject(it)) }
        } finally {
            plain.fill(0)
        }
    }

    fun save(all: List<StoredTraffic>) {
        if (all.isEmpty()) {
            path.delete()
            check(!exists())
            return
        }
        val data = JSONArray(all.map { it.json() }).toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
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
}

internal data class TrafficSummary(
    val label: String,
    val left: String,
    val fraction: Float?,
    val expires: Long?,
    val quota: String,
    val at: Long,
    val failed: Boolean,
    val id: String,
) {
    constructor(
        row: TrafficLine
    ) : this(
        row.label,
        row.usage.remainingText,
        row.usage.fraction,
        row.expires,
        if (row.usage.total != null && row.usage.total > 0) volume(row.usage.total) else "",
        row.checked,
        row.hasError,
        row.id,
    )

    fun json() =
        JSONObject()
            .put("label", label)
            .put("left", left)
            .put("portion", fraction)
            .put("expires", expires)
            .put("quota", quota)
            .put("at", at)
            .put("failed", failed)
            .put("id", id)

    companion object {
        fun parse(a: JSONArray?): List<TrafficSummary> {
            if (a == null) return emptyList()
            return List(a.length()) { index ->
                val j = a.getJSONObject(index)
                TrafficSummary(
                    j.optString("label"),
                    j.optString("left"),
                    j.optDouble("portion", -1.0).takeIf { it in 0.0..1.0 }?.toFloat(),
                    j.optLong("expires", -1L).takeIf { it >= 0 },
                    j.optString("quota"),
                    j.optLong("at"),
                    j.optBoolean("failed"),
                    j.optString("id"),
                )
            }
        }
    }
}
