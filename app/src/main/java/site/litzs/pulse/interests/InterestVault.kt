package site.litzs.pulse.interests

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.time.LocalDate
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Part

private fun <T> JSONArray.mapJson(block: (JSONObject) -> T) =
    (0 until length()).map { block(getJSONObject(it)) }

private fun JSONObject.day(key: String) = field(key).takeIf(String::isNotBlank)?.let(LocalDate::parse)
private fun JSONObject.number(key: String) = if (isNull(key)) null else getLong(key)

internal object InterestCodec {
    private fun entry(row: Keepsake): JSONObject = with(row) {
        JSONObject().put("key", key).put("origin", origin.name).put("title", title).put("url", url)
            .put("imported", imported).put("saved", saved?.toString()).put("by", by).put("caption", caption)
            .put("words", JSONArray(words)).put("folders", JSONArray(folders)).put("language", language)
            .put("stars", stars).put("license", license).put("published", published?.toString())
            .put("updated", updated?.toString()).put("external", remoteId).put("missing", unavailable)
            .put("note", note).put("topics", JSONArray(topics)).put("watch", tracking).put("custom", localTitle)
            .put("release", edition?.let {
                JSONObject().put("tag", it.tag).put("label", it.label).put("day", it.day?.toString()).put("new", it.unseen)
            })
    }

    private fun entry(j: JSONObject) = Keepsake(
        key = j.getString("key"), origin = Origin.valueOf(j.getString("origin")), title = j.getString("title"),
        url = j.getString("url"), imported = j.getLong("imported"), saved = j.day("saved"), by = j.optString("by"),
        caption = j.optString("caption"), words = j.optJSONArray("words").texts(),
        folders = j.optJSONArray("folders").texts(MAX_ROWS).toSet(), language = j.optString("language"),
        stars = j.number("stars"), license = j.optString("license"), published = j.day("published"),
        updated = j.day("updated"), remoteId = j.number("external"), unavailable = j.optBoolean("missing"),
        note = j.optString("note"), topics = j.optJSONArray("topics").texts(60).toSet(),
        tracking = j.optBoolean("watch"),
        localTitle = j.optString("custom"),
        edition = j.optJSONObject("release")?.let {
            Edition(it.getString("tag"), it.optString("label"), it.day("day"), it.optBoolean("new"))
        },
    )

    private fun feedbackJson(event: BriefFeedback): JSONObject = JSONObject()
        .put("key", event.key).put("bucket", event.bucket.name).put("delta", event.delta)
        .put("at", event.at).put("seq", event.seq).put("terms", JSONArray(event.terms))

    private fun undoJson(undo: BriefUndo): JSONObject = JSONObject()
        .put("key", undo.key).put("from", undo.from.name).put("to", undo.to.name)
        .put("added", undo.addedSeq).also { box ->
            undo.replaced?.let { box.put("replaced", feedbackJson(it)) }
        }

    private fun encodeBrief(state: BriefState): JSONObject = JSONObject()
        .put("saved", JSONArray(state.saved.sorted().take(6000)))
        .put("ignored", JSONArray(state.ignored.sorted().take(6000)))
        .put("seq", state.seq)
        .put("scores", JSONObject(state.scores))
        .put("feedback", JSONArray(state.feedback.takeLast(48).map { feedbackJson(it) }))
        .put("history", JSONArray(state.history.takeLast(20).map { undoJson(it) }))

    private fun briefStrings(values: JSONArray?, maxItems: Int, maxLength: Int): List<String> =
        if (values == null) emptyList() else (0 until minOf(values.length(), maxItems)).mapNotNull { index ->
            (values.opt(index) as? String)?.trim()?.take(maxLength)?.takeIf(String::isNotEmpty)
        }

    private fun feedback(j: JSONObject?): BriefFeedback? {
        j ?: return null
        val key = j.optString("key").trim().take(180).takeIf(String::isNotEmpty) ?: return null
        val bucket = BriefBucket.entries.firstOrNull { it.name == j.optString("bucket") } ?: return null
        val delta = j.optInt("delta").takeIf { it == 1 || it == -1 } ?: return null
        return BriefFeedback(
            key, bucket, delta, j.optLong("at"), j.optLong("seq"),
            briefStrings(j.optJSONArray("terms"), 32, 64),
        )
    }

    private fun undo(j: JSONObject?): BriefUndo? {
        j ?: return null
        val key = j.optString("key").trim().take(180).takeIf(String::isNotEmpty) ?: return null
        val from = BriefDisposition.entries.firstOrNull { it.name == j.optString("from") } ?: return null
        val to = BriefDisposition.entries.firstOrNull { it.name == j.optString("to") } ?: return null
        val added = j.optLong("added")
        if (added <= 0L) return null
        return BriefUndo(key, from, to, added, j.optJSONObject("replaced")?.let { feedback(it) })
    }

    private fun decodeBrief(j: JSONObject): BriefState {
        val saved = briefStrings(j.optJSONArray("saved"), 6000, 180)
            .map { it.lowercase(Locale.ROOT) }.toSet()
        val ignored = briefStrings(j.optJSONArray("ignored"), 6000, 180)
            .map { it.lowercase(Locale.ROOT) }.toSet() - saved
        val events = j.optJSONArray("feedback")?.let { values ->
            (0 until minOf(values.length(), 48)).mapNotNull { feedback(values.optJSONObject(it)) }
        }.orEmpty()
        val history = j.optJSONArray("history")?.let { values ->
            (0 until minOf(values.length(), 20)).mapNotNull { undo(values.optJSONObject(it)) }
        }.orEmpty()
        val scores = mutableMapOf<String, Int>()
        j.optJSONObject("scores")?.let { obj ->
            for (key in obj.keys().asSequence().take(6000)) {
                val repo = TopicSources.repo(key.removePrefix("g:")) ?: continue
                val value = obj.opt(key) as? Int ?: continue
                if (key == repoBriefKey(repo) && value in 1..10) scores[key] = value
            }
        }
        return BriefState(saved, ignored, events, history, j.optLong("seq").coerceAtLeast(0L), scores)
    }

    fun encode(atlas: Atlas): String {
        val spaces = JSONArray()
        for (cabinet in atlas.spaces) with(cabinet) {
            val batches = JSONArray(imports.map { saved ->
                JSONObject().put("name", saved.label).put("when", saved.date).put("pages", saved.pages)
                    .put("rows", saved.rows).put("skipped", saved.skipped).put("gap", saved.gap).put("full", saved.lastFull)
            })
            val box = JSONObject().put("name", name).put("user", github).put("entries", JSONArray(entries.map { entry(it) }))
                .put("removed", JSONObject(removed))
                .put("reports", batches).put("analyze", analyze).put("hidden", JSONArray(hidden))
                .put("checked", lastChecked).put("info", updateInfo)
            if (!brief.isEmpty) box.put("brief", encodeBrief(brief))
            spaces.put(box)
        }
        return JSONObject().put("schema", 1).put("selected", atlas.current)
            .put("revision", atlas.revision).put("spaces", spaces).toString()
    }

    fun decode(text: String): Atlas {
        val obj = JSONObject(text)
        require(obj.getInt("schema") == 1)
        val spaces = obj.getJSONArray("spaces").mapJson {
            val log = it.getJSONArray("reports").mapJson { j ->
                Capture(j.getString("name"), j.getLong("when"), j.getInt("pages"), j.getInt("rows"),
                    j.optInt("skipped"), j.optString("gap"), j.number("full"))
            }
            Cabinet(
                name = it.getString("name"), github = it.getString("user"),
                entries = it.getJSONArray("entries").mapJson { row -> entry(row) },
                imports = log, analyze = it.optBoolean("analyze", true),
                hidden = it.optJSONArray("hidden").texts(MAX_ROWS).toSet(),
                lastChecked = it.number("checked"), updateInfo = it.optString("info"),
                removed = it.optJSONObject("removed")?.let { ids ->
                    ids.keys().asSequence().associateWith { key -> ids.getLong(key) }
                }.orEmpty(),
                brief = it.optJSONObject("brief")?.let { raw -> decodeBrief(raw) } ?: BriefState(),
            )
        }
        val selected = obj.getInt("selected")
        require(selected in spaces.indices)
        return Atlas(spaces, selected, obj.optLong("revision", 0))
    }
}

internal class StaleInterestSnapshot : Exception()

/** Keystore-sealed local data only. A failed open never creates a replacement key or an empty store. */
internal class InterestVault(private val context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "interest-atlas-v1.bin"))
    private val alias = "site.litzs.pulse.interest-atlas-v1"
    companion object {
        private const val LIMIT = 20 * 1024 * 1024
        private val mutex = Mutex()
        // Multiple Android tasks can retain the same in-memory snapshot. Only the latest may write.
        private var revision: Long? = null
        private var owner: String? = null
        val spaceRevision = MutableStateFlow(0L)
        val incomingRevision = MutableStateFlow(0L)
    }

    private fun remember(atlas: Atlas) {
        if (owner != null && owner != atlas.active.github) spaceRevision.update { it + 1 }
        owner = atlas.active.github
        revision = atlas.revision
    }

    suspend fun activeSpace(): String = mutex.withLock {
        if (revision == null) remember(readLocked())
        checkNotNull(owner)
    }

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val params = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(params) }.generateKey()
    }

    private fun exists() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    suspend fun load(): Atlas = mutex.withLock {
        revision = null
        readLocked().also(::remember)
    }

    private fun readLocked(): Atlas {
        if (!exists()) return Atlas()
        val raw = file.openRead().use { it.readLimited(LIMIT + 1024 * 1024) }
        require(raw.size >= 29)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(alias.toByteArray())
        val compressed = cipher.doFinal(raw, 12, raw.size - 12)
        val bytes = GZIPInputStream(compressed.inputStream()).use { it.readLimited(LIMIT) }
        return try { InterestCodec.decode(bytes.decodeToString()) } finally { bytes.fill(0); compressed.fill(0) }
    }

    suspend fun save(next: Atlas): Atlas = save(next, false)

    suspend fun saveIncoming(next: Atlas): Atlas = save(next, true)

    private suspend fun save(next: Atlas, incoming: Boolean): Atlas = mutex.withLock {
        check(Part.INTERESTS.enabled(context))
        if (revision != next.revision) throw StaleInterestSnapshot()
        val updated = next.copy(revision = next.revision + 1L)
        val bytes = InterestCodec.encode(updated).toByteArray()
        if (bytes.size > LIMIT) throw InterestProblem("本机收藏夹已达容量上限，本次更改未写入。")
        val gzip = ByteArrayOutputStream()
        try { GZIPOutputStream(gzip).use { it.write(bytes) } } finally { bytes.fill(0) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(!exists()))
        cipher.updateAAD(alias.toByteArray())
        require(cipher.iv.size == 12)
        val encrypted = cipher.doFinal(gzip.toByteArray())
        currentCoroutineContext().ensureActive()
        check(Part.INTERESTS.enabled(context))
        val out = file.startWrite()
        try {
            out.write(cipher.iv)
            out.write(encrypted)
            currentCoroutineContext().ensureActive()
            check(Part.INTERESTS.enabled(context))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        remember(updated)
        if (incoming) incomingRevision.value = updated.revision
        updated
    }
}
