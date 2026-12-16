package site.litzs.pulse.rss

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import site.litzs.pulse.data.*

internal data class ReaderShelf(
    val rows: List<Story> = emptyList(),
    val directory: RssSnapshot = RssSnapshot(emptyList(), emptyList(), 0),
    val style: ReadingStyle = ReadingStyle(),
    val votes: List<InterestEvent> = emptyList(),
    val assigned: Map<Long, Kind> = emptyMap(),
    val pages: Map<String, String> = emptyMap(),
) {
    override fun toString() = "ReaderShelf(private)"
}

internal fun readerDatabase(context: Context, account: String): File {
    require(account.matches(Regex("[0-9a-f]{64}")))
    return File(context.noBackupFilesDir, "rss-library-" + account + ".db")
}

internal val RssQuery.pageKey get() = "page." + streamName + "." + (feed ?: 0)

/** All calls run in an IO transaction. Article IDs remain opaque text. The server's
 * last observation and the user's pending intent are separate until an exact ack.
 */
internal class ReaderStore(private val db: SQLiteDatabase, private val account: String) {
    init {
        if (db.version == 0) {
            db.execSQL("""CREATE TABLE sources(
                feed INTEGER PRIMARY KEY, name TEXT, folder INTEGER, label TEXT,
                kind TEXT, assigned TEXT, subscribed INTEGER)""")
            db.execSQL("""CREATE TABLE articles(
                id TEXT PRIMARY KEY, source INTEGER NOT NULL, title TEXT, link TEXT,
                published INTEGER, summary TEXT, html TEXT, truncated INTEGER, touched INTEGER,
                seen INTEGER, star INTEGER, want_read INTEGER, want_star INTEGER,
                section TEXT, marker TEXT, position INTEGER DEFAULT 0)""")
            db.execSQL("CREATE INDEX by_time ON articles(published DESC)")
            db.execSQL("""CREATE TABLE interests(
                id TEXT PRIMARY KEY, heading TEXT, focus TEXT, positive INTEGER,
                features TEXT, created INTEGER, expires INTEGER)""")
            db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.version = 1
        }
        check(db.version == 1)
    }

    private fun run(sql: String, vararg args: Any?) = db.execSQL(sql, args)
    private fun <T> list(sql: String, vararg args: String, read: Cursor.() -> T) =
        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.read()) } }
    private fun meta(key: String, value: String) =
        run("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)", key, value)
    private fun bit(flag: Boolean) = if (flag) 1 else 0

    fun saveSources(directory: RssSnapshot) {
        val folders = directory.categories.associate { it.id to it.title }
        db.execSQL("UPDATE sources SET subscribed=0")
        directory.feeds.forEach { source ->
            run("INSERT OR IGNORE INTO sources(feed) VALUES(?)", source.id)
            run("UPDATE sources SET name=?,folder=?,label=?,kind=?,subscribed=1 WHERE feed=?",
                source.title, source.categoryId, folders[source.categoryId] ?: "未分类",
                source.defaultKind().code, source.id)
        }
    }

    fun accept(query: RssQuery, batch: RssBatch, now: Long) {
        for (item in batch.items) {
            run("INSERT OR IGNORE INTO articles(id,source) VALUES(?,?)", item.id, item.feed)
            // A different source cannot inherit another article's flags, position or notes.
            check(list("SELECT source FROM articles WHERE id=?", item.id) { getLong(0) }.single() == item.feed)
            run("""UPDATE articles SET title=?,link=?,published=?,summary=?,html=?,truncated=?,
                touched=?,seen=?,star=? WHERE id=? AND source=?""",
                item.title, item.link, item.published, item.summary, item.content.orEmpty(), bit(item.truncated),
                now, bit(!item.unread), bit(item.starred), item.id, item.feed)
        }
        meta("synced", (now / 1000).toString())
        meta(query.pageKey, batch.next.orEmpty())
        run("DELETE FROM interests WHERE expires<=?", now)
        // Retain personal work and any unconfirmed changes. Limit transient article bodies.
        db.execSQL("""DELETE FROM articles WHERE id IN (
            SELECT id FROM articles WHERE want_read IS NULL AND want_star IS NULL AND star=0
            AND section IS NULL AND marker IS NULL AND id NOT IN (SELECT id FROM interests)
            ORDER BY touched DESC, published DESC, rowid DESC LIMIT -1 OFFSET 1200)""")
    }

    private val rowQuery = """SELECT a.id,a.source,a.title,a.link,a.published,a.summary,
        COALESCE(want_read,seen),COALESCE(want_star,star),truncated,
        name,label,folder,COALESCE(assigned,kind),section,marker,
        want_read IS NOT NULL OR want_star IS NOT NULL,position"""
    private val from = " FROM articles a JOIN sources s ON a.source=s.feed"
    private fun Cursor.story(content: Boolean) = Story(
        RssEntry(getString(0), getLong(1), getString(2), getString(3), getLong(4), getString(5),
            getInt(6) == 0, getInt(7) != 0, if (content) getString(17) else null,
            truncated = getInt(8) != 0),
        getString(9), getString(10), getLong(11), Kind.parse(getString(12)) ?: Kind.Article,
        Kind.parse(getString(13)), Marker.parse(getString(14)), getInt(15) != 0, getInt(16),
    )

    fun article(id: String): Story = list(rowQuery + ",html" + from + " WHERE id=?", id) {
        story(true)
    }.single()

    fun query(q: RssQuery): RssBatch {
        val offset = q.cursor?.let { it.toInt().also { n -> require(n >= 0) } } ?: 0
        val args = mutableListOf<String>()
        val sql = buildString {
            append(rowQuery).append(",html").append(from).append(" WHERE 1=1")
            q.feed?.let { append(" AND source=?"); args.add(it.toString()) }
            q.category?.let { append(" AND folder=?"); args.add(it.toString()) }
            if (q.unreadOnly) append(" AND COALESCE(want_read,seen)=0")
            if (q.starredOnly) append(" AND COALESCE(want_star,star)=1")
            if (q.search.isNotBlank()) {
                append(" AND instr(lower(title||' '||name||' '||summary||' '||html),lower(?))>0")
                args.add(q.search.trim())
            }
            append(" ORDER BY published DESC,id DESC LIMIT ? OFFSET ?")
            args.add((q.limit + 1).toString())
            args.add(offset.toString())
        }
        val rows = list(sql, *args.toTypedArray()) { story(true).entry }
        return RssBatch(rows.take(q.limit), if (rows.size > q.limit) (offset + q.limit).toString() else null)
    }

    fun shelf(now: Long): ReaderShelf {
        val values = list("SELECT key,value FROM meta") { getString(0) to getString(1) }.toMap()
        val rows = list(rowQuery + from + " ORDER BY published DESC,id DESC") { story(false) }
        val assigned = mutableMapOf<Long, Kind>()
        val categories = linkedMapOf<Long, FeedCategory>()
        val feeds = list("SELECT feed,name,folder,label,kind,assigned FROM sources WHERE subscribed=1 ORDER BY name") {
            val id = getLong(0)
            val folder = getLong(2)
            categories[folder] = FeedCategory(folder, getString(3))
            Kind.parse(getString(5))?.let { assigned[id] = it }
            Feed(id, getString(1), "", 0, false, folder, kind = getString(4))
        }
        val votes = list("SELECT * FROM interests WHERE expires>? ORDER BY created DESC", now.toString()) {
            InterestEvent(account, getString(0), getString(1), getString(2), getInt(3) != 0,
                getString(4), getLong(5), getLong(6))
        }
        return ReaderShelf(rows, RssSnapshot(categories.values.toList(), feeds,
            values["synced"]?.toLongOrNull() ?: 0L), savedStyle(values["style"]), votes,
            assigned, values.filterKeys { it.startsWith("page.") })
    }

    fun enqueue(changes: List<RssMutation>) {
        for (change in changes) {
            check(list("SELECT 1 FROM articles WHERE id=?", change.entryId) { getInt(0) }.isNotEmpty())
            change.read?.let { run("UPDATE articles SET want_read=? WHERE id=?", bit(it), change.entryId) }
            change.starred?.let { run("UPDATE articles SET want_star=? WHERE id=?", bit(it), change.entryId) }
        }
    }

    fun pending(ids: Set<String>?): List<FlagBatch> = buildList {
        for (field in Flag.entries) {
            val key = if (field == Flag.Read) "want_read" else "want_star"
            for (value in listOf(true, false)) {
                val items = list("SELECT id,source FROM articles WHERE " + key + "=? ORDER BY rowid",
                    bit(value).toString()) { ArticleTarget(getString(0), getLong(1)) }
                items.filter { ids == null || it.id in ids }.chunked(12).forEach { add(FlagBatch(field, value, it)) }
            }
        }
    }

    fun acknowledge(batch: FlagBatch) {
        val (base, target) = if (batch.field == Flag.Read) "seen" to "want_read" else "star" to "want_star"
        // A new swipe can arrive while the request is on the wire. Retain a newer opposite choice.
        val sql = "UPDATE articles SET " + base + "=?, " + target + "=NULLIF(" + target +
            ",?) WHERE id=? AND source=?"
        batch.targets.forEach { run(sql, bit(batch.value), bit(batch.value), it.id, it.feed) }
    }

    fun discard(id: String) = run("UPDATE articles SET want_read=NULL,want_star=NULL WHERE id=?", id)
    fun position(id: String, offset: Int) = run("UPDATE articles SET position=? WHERE id=?", offset.coerceAtLeast(0), id)
    fun assign(feed: Long, kind: Kind?) = run("UPDATE sources SET assigned=? WHERE feed=?", kind?.code, feed)
    fun section(id: String, kind: Kind?) = run("UPDATE articles SET section=? WHERE id=?", kind?.code, id)
    fun mark(id: String, marker: Marker?) = run("UPDATE articles SET marker=? WHERE id=?", marker?.name, id)
    fun style(style: ReadingStyle) = meta("style", style.encode())
    fun forget(id: String) = run("DELETE FROM interests WHERE id=?", id)
    fun vote(event: InterestEvent) {
        require(event.accountId == account)
        run("INSERT OR REPLACE INTO interests VALUES(?,?,?,?,?,?,?)", event.articleId, event.heading, event.focus,
            bit(event.positive), event.features, event.created, event.expires)
    }
}
