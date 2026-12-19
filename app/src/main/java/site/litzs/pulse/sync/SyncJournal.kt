package site.litzs.pulse.sync

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import org.json.JSONObject

/** Payload columns only contain authenticated ciphertext. Scope, id and fingerprints
 * are keyed digests. Credentials and the content key live separately in LocalSecret.
 * One sync worker owns the DB, including during a manual conflict resolution. */
internal class SyncJournal(file: File) : Closeable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)

    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS cursors (space TEXT PRIMARY KEY, cursor INTEGER NOT NULL)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS objects (
                space TEXT NOT NULL, id TEXT NOT NULL, base INTEGER NOT NULL DEFAULT 0,
                stamp TEXT, pending TEXT, outbox TEXT, inbox TEXT, incoming INTEGER, retry INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(space,id))"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS byIncoming ON objects(space,incoming)")
    }

    override fun close() = db.close()

    fun cursor(space: String): Long =
        db.rawQuery("SELECT cursor FROM cursors WHERE space=?", arrayOf(space)).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

    class State(val base: Long = 0, val stamp: String? = null, val pending: String? = null)

    fun states(space: String): Map<String, State> {
        val result = mutableMapOf<String, State>()
        db.rawQuery("SELECT id,base,stamp,pending FROM objects WHERE space=?", arrayOf(space)).use {
            while (it.moveToNext()) result[it.getString(0)] = State(it.getLong(1), it.getString(2), it.getString(3))
        }
        return result
    }

    fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val value = block()
            db.setTransactionSuccessful()
            return value
        } finally {
            db.endTransaction()
        }
    }

    private fun ensure(space: String, key: String) {
        db.execSQL("INSERT OR IGNORE INTO objects(space,id) VALUES(?,?)", arrayOf(space, key))
    }

    /** On recovery the new device starts at cursor and base zero. Remember only which
     * objects were previously known so explicit local deletions can still be compared.
     * Local module data, old outbox and unconfirmed remote copies are untouched. */
    fun rebase(previous: String, current: String) {
        db.execSQL(
            """INSERT INTO objects(space,id,stamp) SELECT ?,id,'' FROM objects
               WHERE space=? AND (base>0 OR pending IS NOT NULL)""", arrayOf(current, previous),
        )
    }

    fun stage(space: String, key: String, stamp: String, operation: JSONObject, replace: Long? = null) {
        ensure(space, key)
        val values = ContentValues().apply {
            put("outbox", operation.toString())
            put("pending", stamp)
            if (replace != null) {
                put("base", replace)
                putNull("inbox")
                putNull("incoming")
            }
        }
        check(db.update("objects", values, "space=? AND id=?", arrayOf(space, key)) == 1)
    }

    fun abandon(space: String, key: String) {
        db.execSQL("UPDATE objects SET pending=NULL,outbox=NULL WHERE space=? AND id=?", arrayOf(space, key))
    }

    /** Advance a pull cursor only in the transaction persisting ALL deferred and conflicting rows. */
    fun receive(space: String, rows: List<JSONObject>, next: Long? = null) = transaction {
        for (row in rows) {
            val key = row.getString("key")
            val rev = row.number("rev")
            ensure(space, key)
            db.execSQL(
                """UPDATE objects SET inbox=?,incoming=?,retry=0 WHERE space=? AND id=?
                   AND base < ? AND (incoming IS NULL OR incoming < ?)""",
                arrayOf(row.toString(), rev, space, key, rev, rev),
            )
        }
        if (next != null) {
            check(next >= cursor(space))
            db.execSQL("INSERT OR REPLACE INTO cursors(space,cursor) VALUES(?,?)", arrayOf(space, next))
        }
    }

    fun accept(space: String, key: String, rev: Long, stamp: String) {
        val values = ContentValues().apply {
            put("base", rev)
            put("stamp", stamp)
            putNull("pending")
            putNull("outbox")
            putNull("inbox")
            putNull("incoming")
        }
        check(db.update("objects", values, "space=? AND id=?", arrayOf(space, key)) == 1)
    }

    fun outgoing(space: String, limit: Int): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        db.rawQuery(
            """SELECT outbox FROM objects WHERE space=? AND outbox IS NOT NULL
               AND inbox IS NULL ORDER BY rowid LIMIT ?""",
            arrayOf(space, limit.toString()),
        ).use { while (it.moveToNext()) result.add(JSONObject(it.getString(0))) }
        return result
    }

    class Incoming(val row: JSONObject, val pending: String?)

    fun incoming(space: String, after: Long, now: Long? = null): List<Incoming> {
        val result = mutableListOf<Incoming>()
        val filter = if (now == null) "" else " AND (pending IS NOT NULL OR retry <= ? OR retry > ?)"
        val args = mutableListOf(space, after.toString())
        if (now != null) {
            args += now.toString()
            args += (now + 60_000).toString()
        }
        db.rawQuery(
            "SELECT inbox,pending FROM objects WHERE space=? AND incoming>?$filter ORDER BY incoming LIMIT 16",
            args.toTypedArray(),
        ).use {
            while (it.moveToNext()) result.add(Incoming(JSONObject(it.getString(0)), it.getString(1)))
        }
        return result
    }

    // A feed may contain many flags for uncached articles. Do not reopen all of them
    // on each short foreground wait. A new revision or a local edit bypasses the delay.
    fun defer(space: String, keys: List<String>, now: Long) = transaction {
        for (key in keys) {
            db.execSQL("UPDATE objects SET retry=? WHERE space=? AND id=?", arrayOf(now + 60_000, space, key))
        }
    }

    fun deferredCount(space: String): Int =
        db.rawQuery(
            "SELECT COUNT(*) FROM objects WHERE space=? AND incoming IS NOT NULL AND pending IS NULL",
            arrayOf(space),
        ).use {
            check(it.moveToFirst())
            it.getInt(0)
        }

    fun outstanding(space: String): Int =
        db.rawQuery(
            "SELECT COUNT(*) FROM objects WHERE space=? AND outbox IS NOT NULL AND inbox IS NULL",
            arrayOf(space),
        ).use {
            check(it.moveToFirst())
            it.getInt(0)
        }
}
