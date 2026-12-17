package site.litzs.pulse.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.reader.digest

/**
 * Disposable metadata, separate from personal mixes, offline audio and the playback queue.
 * The index and each completed playlist are independent atomic files. A device-keystore
 * protected key allows large lists without a keystore entry per song or page.
 * Called under the playlist store's disk lock, off the main thread.
 */
internal class PlaylistVault(c: Context, binding: String) {
    private val owner = digest(binding)
    private val directory = File(c.cacheDir, "netease-lists-" + owner)
    private val key = LocalSecret(c, "netease-lists-" + owner)

    private fun path(slot: String) = AtomicFile(File(directory, digest(slot)))
    private fun cipher(slot: String, mode: Int, iv: ByteArray): Cipher {
        val encoded = key.load() ?: run {
            check(mode == Cipher.ENCRYPT_MODE)
            val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
            try { Base64.getEncoder().encodeToString(seed).also { key.save(it) } }
            finally { seed.fill(0) }
        }
        val bytes = Base64.getDecoder().decode(encoded)
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, iv))
                updateAAD((owner + "/" + slot).toByteArray())
            }
        } finally { bytes.fill(0) }
    }

    private fun read(slot: String): JSONObject? {
        val file = path(slot)
        if (!file.baseFile.isFile && !File(file.baseFile.path + ".bak").isFile) return null
        val sealed = file.readFully()
        require(sealed.size in 29..MAX_FILE + 28)
        val plain = cipher(slot, Cipher.DECRYPT_MODE, sealed.copyOf(12)).doFinal(sealed, 12, sealed.size - 12)
        return try { JSONObject(plain.decodeToString()) } finally { plain.fill(0) }
    }

    private fun save(slot: String, body: JSONObject) {
        val plain = body.toString().toByteArray()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val sealed = try {
            require(plain.size in 1..MAX_FILE)
            cipher(slot, Cipher.ENCRYPT_MODE, iv).doFinal(plain)
        } finally { plain.fill(0) }
        val file = path(slot)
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

    // Build a fresh allowlist. Never persist raw responses, paging cursors, links from the
    // clipboard, access tokens, signed streams, mutable download status or local file paths.
    private fun snapshot(rows: List<Track>, at: Long): JSONObject {
        val items = JSONArray()
        for (row in rows) {
            val cover = row.cover.takeIf { it.length in 1..350 }?.toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.host.endsWith(".music.126.net") && it.port == 443 &&
                    it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null &&
                    it.encodedPath.substringAfterLast('.').lowercase() in imageTypes
            }
            items.put(JSONObject().put("key", row.key).put("name", row.name.take(300))
                .put("source", "netease").put("kind", row.kind).put("duration", row.duration)
                .put("artist", row.artist.take(300)).put("album", row.album.take(300))
                .put("cover", cover?.toString().orEmpty()))
        }
        return JSONObject().put("items", items).put("at", at)
    }

    fun index(): CloudIndex? {
        val body = read(INDEX) ?: return null
        val scope = body.getString("scope")
        val rows = Track.parse(body)
        require(CLOUD_SCOPE.matches(scope) && rows.size in 1..50 && rows.all { it.kind == "playlist" })
        return CloudIndex(rows, scope, body.optString("heart").ifEmpty { null }, body.getLong("at"))
    }

    fun store(index: CloudIndex) {
        require(CLOUD_SCOPE.matches(index.scope) && index.cards.isNotEmpty())
        save(INDEX, snapshot(index.cards, index.at).put("scope", index.scope).put("heart", index.heart))
        prune(index)
    }

    fun songs(scope: String, key: String): CloudSongsPage? {
        require(CLOUD_SCOPE.matches(scope))
        val body = read(scope + "-" + key) ?: return null
        val rows = Track.parse(body)
        require(rows.size <= 3000 && rows.all { it.song && it.source == "netease" })
        return CloudSongsPage(rows, rows.size, body.getLong("at"))
    }

    fun store(index: CloudIndex, key: String, page: CloudSongsPage) {
        require(CLOUD_SCOPE.matches(index.scope) && page.complete)
        save(index.scope + "-" + key, snapshot(page.rows, page.at))
        prune(index)
    }

    private fun prune(index: CloudIndex) {
        val allowed = index.cards.mapTo(hashSetOf()) { digest(index.scope + "-" + it.key) }
        val keep = setOf(digest(INDEX), digest(index.scope + "-" + index.heart))
        var amount = 0L
        for (file in directory.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            if (!file.isFile || file.name in keep) continue
            if (file.name !in allowed || amount + file.length() > 24L * 1024 * 1024) file.delete()
            else amount += file.length()
        }
    }

    /** Invalidate the wrapping material first. Even interrupted cleanup cannot reopen old data. */
    fun erase() {
        key.save(null)
        directory.listFiles()?.forEach { if (it.isFile) it.delete() }
    }

    private companion object {
        val imageTypes = setOf("jpg", "jpeg", "png", "webp", "gif")
        const val INDEX = "cards"
        const val MAX_FILE = 4 * 1024 * 1024
    }
}
