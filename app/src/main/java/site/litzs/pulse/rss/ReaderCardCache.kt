package site.litzs.pulse.rss

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.RssRequests

/**
 * A shelf row normally omits its HTML. Read only the missing snippets for this card,
 * without opening a ReaderSession, creating a database or marking any article read.
 */
internal suspend fun cachedReaderCardExcerpts(
    c: Context,
    account: String,
    missing: List<Story>,
): Map<String, String> {
    if (missing.isEmpty() || !account.matches(Regex("[0-9a-f]{64}"))) return emptyMap()
    val app = c.applicationContext
    val epoch = ReaderSchedule.epoch
    val ticket = RssRequests.reading.generation.value
    fun current() = ReaderSchedule.epoch == epoch && RssRequests.reading.active(app, ticket) &&
        ReaderSchedule.owner(app) == account
    return withContext(Dispatchers.IO) {
        val requested = missing.take(15).filter { it.entry.id.validId() }.associateBy { it.entry.id }
        if (requested.isEmpty() || !current()) return@withContext emptyMap()
        val file = readerDatabase(app, account)
        val slots = requested.keys.joinToString(",") { "?" }
        val sql = """SELECT a.id, a.source, a.link, a.title, a.published,
            substr(a.html,1,4096), substr(f.html,1,4096)
            FROM articles a JOIN sources s ON s.feed=a.source AND s.subscribed=1
            LEFT JOIN fulltext f ON f.id=a.id AND f.link=a.link
            WHERE a.id IN ($slots)"""
        val fragments = mutableMapOf<String, Pair<String, String>>()
        try {
            ReaderIntents.lock(account).withLock {
                ensureActive()
                if (!current() || !file.isFile) return@withContext emptyMap()
                // The default corruption handler may delete a database. A widget must leave recovery to the reader.
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) {
                    throw SQLiteException("Unreadable article cache")
                }.use { db ->
                    db.rawQuery(sql, requested.keys.toTypedArray()).use { rows ->
                        while (rows.moveToNext()) {
                            ensureActive()
                            val id = rows.getString(0)
                            val entry = requested[id]?.entry ?: continue
                            if (entry.feed != rows.getLong(1) || entry.link != rows.getString(2) ||
                                entry.title != rows.getString(3) || entry.published != rows.getLong(4)) continue
                            fragments[id] = rows.getString(5).orEmpty() to rows.getString(6).orEmpty()
                        }
                    }
                }
            }
        } catch (_: SQLiteException) {
            // Older, busy or unavailable caches must not cause a migration or a fetch.
            return@withContext emptyMap()
        }
        // Parsing is bounded and runs after releasing both the cursor and the account lock.
        val result = mutableMapOf<String, String>()
        for ((id, html) in fragments) {
            ensureActive()
            val story = requested.getValue(id)
            result[id] = story.readerCardBody(html.first).ifBlank { story.readerCardBody(html.second) }
        }
        if (current()) result else emptyMap()
    }
}
