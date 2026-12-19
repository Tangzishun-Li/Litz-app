package site.litzs.pulse.sync

import android.content.Context
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.MusicRoutes
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ProgressReview
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.rss.ReaderSchedule

/** Keep account authorization, data projection and transport separate. The relay
 * client receives only these allowlisted values. It never sees module stores. */
internal class SyncMapping(context: Context) : SyncSource {
    private val app = context.applicationContext
    private val interests = InterestMapping(app)
    private val music = MusicMapping(app)
    private val books = BookMapping(app)
    private val feeds = FeedMapping(app)
    @Volatile private var projection: Pair<SyncItem, SyncItem>? = null

    // The queue owner calls apply and reads its receipt serially. Capturing the
    // projection in the write transaction avoids swallowing a later user edit.
    override fun appliedProjection(kind: String, source: SyncItem): SyncItem =
        projection?.takeIf { it.first === source }?.second ?: source

    override fun accepts(kind: String, scope: String, item: SyncItem): Boolean =
        item.id.matches(syncId(kind)) && (kind != "interest" || item.value == null || item.value.opt("scope") == scope)

    override fun canSend(kind: String, scope: String, item: SyncItem): Boolean = when (kind) {
        "book", "position" -> books.canSend(item)
        "read", "star" -> feeds.current(scope)
        "playlist", "favorites", "history", "queue" -> music.active(kind, scope)
        "interest" -> interests.active() && accepts(kind, scope, item)
        else -> accepts(kind, scope, item)
    }

    override suspend fun scope(kind: String): String? = withContext(Dispatchers.IO) {
        when (kind) {
            "book", "position" -> if (Part.READER.enabled(app)) syncDigest("shelf") else null
            "playlist", "favorites", "history", "queue" -> if (Part.MUSIC.enabled(app) &&
                (kind != "history" || MusicRoutes.prefs(app).getBoolean("record", true))) music.scope() else null
            "read", "star" -> if (Part.READ_YOU.enabled(app)) ReaderSchedule.owner(app) else null
            "interest" -> if (Part.INTERESTS.enabled(app)) interests.scope() else null
            else -> null
        }
    }

    override suspend fun scan(kind: String, scope: String): List<SyncItem> = withContext(Dispatchers.IO) {
        check(scope == this@SyncMapping.scope(kind))
        val items = when (kind) {
            "book", "position" -> books.scan(kind)
            "playlist", "favorites", "history", "queue" -> music.scan(kind, scope)
            "read", "star" -> feeds.scan(kind, scope)
            "interest" -> interests.scan(scope)
            else -> error("不支持的同步类别")
        }
        currentCoroutineContext().ensureActive()
        check(scope == this@SyncMapping.scope(kind))
        items
    }

    override suspend fun apply(kind: String, scope: String, item: SyncItem, expected: SyncItem?): Boolean =
        withContext(Dispatchers.IO) {
            if (scope != this@SyncMapping.scope(kind) || expected != null && expected.id != item.id ||
                item.modifiedMs !in 1..253402300799999L || !item.id.matches(syncId(kind))) return@withContext false
            val value = item.value
            if (value != null && value.opt("version") != 1) return@withContext false
            currentCoroutineContext().ensureActive()
            val result = when (kind) {
                "book", "position" -> books.apply(kind, item, expected)
                "playlist", "favorites", "history", "queue" -> music.apply(kind, scope, item, expected)
                "read", "star" -> feeds.apply(kind, scope, item, expected)
                "interest" -> interests.apply(scope, item, expected)
                else -> null
            } ?: return@withContext false
            projection = item to result
            true
        }
}

private val identifiers = syncKinds.keys.associateWith { kind ->
    when (kind) {
        "book", "position", "playlist", "history" -> Regex("$kind-[a-f0-9]{32}")
        "read", "star", "interest" -> Regex("$kind-[a-f0-9]{64}")
        "queue", "favorites" -> Regex(kind)
        else -> error("不支持的同步类别")
    }
}
internal fun syncId(kind: String) = identifiers.getValue(kind)

/** Resolve a caption on demand for the authorized conflict dialog. A stale
 * inbox entry can never supply a previously public book's title. */
internal suspend fun syncConflictTitle(context: Context, kind: String, scope: String, id: String): String? =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (kind !in syncKinds || !id.matches(syncId(kind))) return@withContext null
        val source = SyncMapping(app)
        if (scope != source.scope(kind)) return@withContext null
        val title = when (kind) {
            "book", "position" -> {
                val key = id.substringAfter('-')
                if (!ReaderStore.meta(app, key).isFile) return@withContext null
                val book = runCatching { ReaderStore.load(app, key) }.getOrNull() ?: return@withContext null
                if (!book.online && ProgressReview.enabled(book)) book.title else null
            }
            "read", "star" -> FeedMapping(app).localTitle(kind, scope, id)
            else -> null
        }
        if (scope != source.scope(kind)) return@withContext null
        title?.takeIf { it.isNotBlank() && it.syncText(1024) }
    }

private const val HEX = "0123456789abcdef"
internal fun syncDigest(text: String): String = buildString(64) {
    for (byte in MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))) {
        append(HEX[(byte.toInt() ushr 4) and 15])
        append(HEX[byte.toInt() and 15])
    }
}

private val sensitive = Regex(
    """(?i)(?:://|content:|file:|\\|\.\./|^/|\s/\S|[a-z]:/|(?:bearer|basic)\s+|(?:cookie|authorization|key|signature|auth|token|pass(?:word)?|secret)\s*[:=])"""
)

internal fun String.syncText(limit: Int) =
    Character.codePointCount(this, 0, length) <= limit && none { it.isISOControl() } && !sensitive.containsMatchIn(this)

internal fun JSONObject.allowed(vararg fields: String): Boolean =
    keys().asSequence().all { it == "version" || it in fields }

internal fun JSONObject.number(field: String, min: Long, max: Long): Long? =
    (opt(field) as? Number)?.takeIf { it is Int || it is Long }?.toLong()?.takeIf { it in min..max }

internal fun JSONObject.text(field: String, limit: Int) =
    (opt(field) as? String)?.takeIf { it.syncText(limit) }

internal fun syncValue(): JSONObject = JSONObject().put("version", 1)

// Order of object members can differ across platforms or after a restart.
// Playback order and duplicate tracks in arrays are always significant.
internal fun matchesSnapshot(actual: SyncItem?, expected: SyncItem?): Boolean =
    if (actual == null || expected == null) actual == expected
    else actual.id == expected.id && equivalent(actual.value, expected.value)

private fun equivalent(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject ->
        a.length() == b.length() && a.keys().asSequence().all { b.has(it) && equivalent(a.opt(it), b.opt(it)) }
    a is JSONArray && b is JSONArray ->
        a.length() == b.length() && (0 until a.length()).all { equivalent(a.opt(it), b.opt(it)) }
    a is Number && b is Number -> a.toString() == b.toString()
    else -> a == b
}
