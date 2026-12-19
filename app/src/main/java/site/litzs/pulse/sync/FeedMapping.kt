package site.litzs.pulse.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssIntegration
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.rss.Flag
import site.litzs.pulse.rss.LocalFlag
import site.litzs.pulse.rss.ReaderCards
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.rss.ReaderSession
import site.litzs.pulse.rss.ReaderStore
import site.litzs.pulse.rss.readerDatabase

private fun field(kind: String) = if (kind == "read") Flag.Read else Flag.Star

private fun LocalFlag.project(kind: String, hash: String): SyncItem? {
    if (!value && !pending && !known) return null
    return SyncItem("$kind-$hash", touched.coerceIn(1L, 253402300799999L),
        syncValue().put(field(kind).wire, value))
}

internal class FeedMapping(private val app: Context) {
    private var owner = ""
    // Keep native identifiers only in this process and invalidate on account changes.
    private var localIds = emptyMap<String, String>()

    fun current(scope: String) = Part.READ_YOU.enabled(app) && ReaderSchedule.owner(app) == scope

    private suspend fun <T> transaction(scope: String, write: Boolean, block: ReaderStore.() -> T): T? {
        val ticket = RssRequests.reading.generation.value
        val epoch = ReaderSchedule.epoch
        if (!current(scope)) return null
        val session = RssIntegration.installed(app)
        if (session != null) {
            if (session !is ReaderSession || session.account != scope) return null
            return session.relayTransaction(write, block)
        }
        // The reader page need not be open. Never create an empty account DB.
        val file = readerDatabase(app, scope)
        if (!file.isFile) return null
        val job = currentCoroutineContext()
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.beginTransaction()
            try {
                val store = ReaderStore(db, scope)
                val result = store.block()
                val next = if (write && result != null && ReaderCards.face(app, scope).enabled)
                    store.shelf(System.currentTimeMillis()) else null
                synchronized(RssRequests) {
                    job.ensureActive()
                    check(ReaderSchedule.epoch == epoch && RssRequests.reading.active(app, ticket) &&
                        current(scope) && RssIntegration.installed(app) == null)
                    db.setTransactionSuccessful()
                    db.endTransaction()
                    if (next != null) ReaderCards.publish(app, scope, next)
                }
                result
            } finally {
                if (db.inTransaction()) db.endTransaction()
            }
        }
    }

    suspend fun scan(kind: String, scope: String): List<SyncItem> {
        val rows = transaction(scope, false) { relayFlags(field(kind)) }.orEmpty()
        val index = HashMap<String, String>()
        val items = rows.mapNotNull { flag ->
            val hash = syncDigest(scope + "\u0000" + flag.id)
            index[hash] = flag.id
            flag.project(kind, hash)
        }
        owner = scope
        localIds = index
        return items
    }

    suspend fun localTitle(kind: String, scope: String, id: String): String? = transaction(scope, false) {
        val hash = id.substringAfter('-')
        val row = relayFlags(field(kind)).firstOrNull { syncDigest(scope + "\u0000" + it.id) == hash }
            ?: return@transaction null
        article(row.id).entry.title
    }

    suspend fun apply(kind: String, scope: String, item: SyncItem, expected: SyncItem?): SyncItem? {
        val flag = field(kind)
        val hash = item.id.substringAfter('-')
        val value = item.value
        if (value == null) return expected ?: item // Deleting a sync record never deletes an article.
        val incoming = value.opt(flag.wire) as? Boolean ?: return null
        if (!value.allowed(flag.wire)) return null
        if (owner != scope) scan(kind, scope)
        val id = localIds[hash] ?: return null
        if (hash != syncDigest(scope + "\u0000" + id)) return null
        return transaction(scope, true) {
            val actual = relayFlags(flag, id).singleOrNull() ?: return@transaction null
            if (!matchesSnapshot(actual.project(kind, hash), expected)) return@transaction null
            // A queued user action is owned by the original provider. Do not
            // erase it or turn relay data into a network write.
            if (actual.pending && actual.value != incoming) return@transaction null
            if (!actual.pending) receiveFlag(flag, id, incoming)
            item
        }
    }
}
