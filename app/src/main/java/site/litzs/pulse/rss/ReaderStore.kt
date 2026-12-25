package site.litzs.pulse.rss

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*

internal data class ReaderShelf(
    val rows: List<Story> = emptyList(),
    val directory: RssSnapshot = RssSnapshot(emptyList(), emptyList(), 0),
    val style: ReadingStyle = ReadingStyle(),
    val votes: List<InterestEvent> = emptyList(),
    val assigned: Map<Long, Kind> = emptyMap(),
    val pages: Map<String, String> = emptyMap(),
    val profile: ReaderProfile = ReaderProfile(),
    val rules: Map<Long, SourceRule> = emptyMap(),
    val lastOpened: String? = null,
) {
    override fun toString() = "ReaderShelf(private)"
}

internal fun readerDatabase(context: Context, account: String): File {
    require(account.matches(Regex("[0-9a-f]{64}")))
    return File(context.noBackupFilesDir, "rss-library-" + account + ".db")
}

internal val RssQuery.pageKey get() = "page." + streamName + "." + (feed ?: 0)

internal class ArticlePage(
    val entry: RssEntry, val saved: ReaderContent?, val automatic: Boolean, val dismissed: Boolean,
)

// The native ID is local-only. The relay receives its account-scoped digest.
internal class LocalFlag(val id: String, val value: Boolean, val touched: Long, val pending: Boolean, val known: Boolean)

/** All calls run in an IO transaction. Article IDs remain opaque text. The server's
 * last observation and the user's pending intent are separate until an exact ack.
 */
internal class ReaderStore(
    private val db: SQLiteDatabase, private val account: String, private val gateway: Boolean = false,
) {
    internal var lastSyncedWrite: Long = 0L
        private set
    internal var syncedBeforeWrite: Long = 0L
        private set
    internal var syncOwner: String = ""
    internal var deferSynced: Boolean = false
    internal var lastSyncedGeneration: Long = 0L
        private set
    internal var lastSyncedOwner: String = ""
        private set
    internal var syncedBeforeOwner: String = ""
        private set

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
        if (db.version == 1) {
            db.execSQL("ALTER TABLE articles ADD COLUMN thumbnail TEXT")
            db.version = 2
        }
        if (db.version == 2) {
            db.execSQL("""CREATE TABLE fulltext(
                id TEXT PRIMARY KEY, link TEXT NOT NULL, html TEXT NOT NULL, images TEXT, truncated INTEGER)""")
            db.version = 3
        }
        if (db.version == 3) {
            db.execSQL("CREATE TABLE read_local(id TEXT PRIMARY KEY, source INTEGER NOT NULL)")
            db.execSQL("ALTER TABLE sources ADD COLUMN paused INTEGER NOT NULL DEFAULT 0")
            db.version = 4
        }
        check(db.version == 4)
    }

    private fun run(sql: String, vararg args: Any?) = db.execSQL(sql, args)
    private fun <T> list(sql: String, vararg args: String, read: Cursor.() -> T) =
        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.read()) } }
    private fun meta(key: String, value: String) =
        run("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)", key, value)

    // Optional metadata is compatible with older installations and is pruned with the article.
    private fun byline(item: RssEntry) {
        if (item.author.isEmpty()) run("DELETE FROM meta WHERE key=?", "byline." + item.id)
        else meta("byline." + item.id, item.author)
        GatewayImages.image(item.sourceIcon, gateway)?.let { meta("icon." + item.feed, it) }
    }
    private fun bit(flag: Boolean) = if (flag) 1 else 0

    /** A fresh unread/unstarred article has no local intent. Explicit changes,
     * including false, stay distinguishable after a provider acknowledgement. */
    fun relayFlags(field: Flag, nativeId: String? = null): List<LocalFlag> {
        val (base, intent) = if (field == Flag.Read) "seen" to "want_read" else "star" to "want_star"
        val key = "sync." + field.wire + "."
        val args = if (nativeId == null) arrayOf(key) else arrayOf(key, nativeId)
        val sql = """SELECT a.id,COALESCE($intent,$base),a.touched,$intent IS NOT NULL,
            EXISTS(SELECT 1 FROM meta WHERE key=?||a.id)
            FROM articles a JOIN sources s ON a.source=s.feed WHERE s.subscribed=1""" +
            if (nativeId == null) "" else " AND a.id=?"
        return list(sql, *args) {
            LocalFlag(getString(0), getInt(1) != 0, getLong(2), getInt(3) != 0, getInt(4) != 0)
        }
    }

    // No enqueue here. A sync change updates the local reader without creating
    // a FreshRSS mutation. Keep a local override until the provider catches up
    // or this reader makes its own explicit choice.
    fun receiveFlag(field: Flag, id: String, enabled: Boolean) {
        val base = if (field == Flag.Read) "seen" else "star"
        meta("sync." + field.wire + "." + id, bit(enabled).toString())
        run("UPDATE articles SET $base=? WHERE id=?", bit(enabled), id)
        if (field == Flag.Read && !enabled) run("DELETE FROM read_local WHERE id=?", id)
    }

    private fun observed(field: Flag, id: String, enabled: Boolean, observedAt: Long): Int {
        val key = "sync." + field.wire + "." + id
        val stored = list("SELECT value FROM meta WHERE key=?", key) { getString(0) }.firstOrNull()
        val localValue = stored?.toIntOrNull()
        if (localValue != null && localValue != bit(enabled)) return localValue
        if (localValue != null || enabled && stored == null) meta(key, "changed")
        // A response requested before our acknowledged change may carry the older provider state.
        val acked = list("SELECT value FROM meta WHERE key=?", "acked." + field.wire + "." + id) {
            getString(0)
        }.firstOrNull()?.toLongOrNull()
        val base = if (field == Flag.Read) "seen" else "star"
        if (acked != null && observedAt <= acked)
            return list("SELECT $base FROM articles WHERE id=?", id) { getInt(0) }.firstOrNull() ?: 0
        return bit(enabled)
    }

    fun saveSources(directory: RssSnapshot) {
        val folders = directory.categories.associate { it.id to it.title }
        db.execSQL("UPDATE sources SET subscribed=0")
        directory.feeds.forEach { source ->
            run("INSERT OR IGNORE INTO sources(feed) VALUES(?)", source.id)
            run("UPDATE sources SET name=?,folder=?,label=?,kind=?,paused=?,subscribed=1 WHERE feed=?",
                source.title, source.categoryId, folders[source.categoryId] ?: "未分类",
                source.defaultKind().code, bit(source.disabled), source.id)
        }
    }

    fun accept(query: RssQuery, batch: RssBatch, now: Long, keepFlags: Boolean = false,
               rememberPage: Boolean = true, observedAt: Long = Long.MAX_VALUE) {
        for (item in batch.items) {
            if (keepFlags) {
                run("""INSERT OR IGNORE INTO articles(id,source,seen,star)
                    VALUES(?,?,EXISTS(SELECT 1 FROM read_local WHERE id=? AND source=?),?)""",
                    item.id, item.feed, item.id, item.feed, bit(item.starred))
            } else run("INSERT OR IGNORE INTO articles(id,source,seen,star) VALUES(?,?,?,?)",
                item.id, item.feed, bit(!item.unread), bit(item.starred))
            // A different source cannot inherit another article's flags, position or notes.
            check(list("SELECT source FROM articles WHERE id=?", item.id) { getLong(0) }.single() == item.feed)
            byline(item)
            if (list("SELECT 1 FROM articles WHERE id=? AND link<>?", item.id, item.link) { true }.isNotEmpty())
                forgetText(item.id)
            run("""UPDATE articles SET title=?,link=?,published=?,summary=?,html=?,truncated=?,
                touched=?,thumbnail=? WHERE id=? AND source=?""",
                item.title, item.link, item.published, item.summary, item.content.orEmpty(), bit(item.truncated),
                now, item.thumbnail, item.id, item.feed)
            if (!keepFlags) {
                run("UPDATE articles SET seen=? WHERE id=?",
                    observed(Flag.Read, item.id, !item.unread, observedAt), item.id)
                run("UPDATE articles SET star=? WHERE id=?",
                    observed(Flag.Star, item.id, item.starred, observedAt), item.id)
            }
        }
        if (!deferSynced) {
            val written = now / 1000
            val before = syncedAt()
            val beforeOwner = syncedOwner()
            val generation = syncedGeneration() + 1L
            meta("synced", written.toString())
            meta("syncedGen", generation.toString())
            meta("syncedOwner", syncOwner)
            lastSyncedWrite = written
            syncedBeforeWrite = before
            lastSyncedGeneration = generation
            lastSyncedOwner = syncOwner
            syncedBeforeOwner = beforeOwner
        }
        if (rememberPage) meta(query.pageKey, batch.next.orEmpty())
        run("DELETE FROM interests WHERE expires<=?", now)
        val days = list("SELECT value FROM meta WHERE key='archive'") { getInt(0) }.firstOrNull() ?: 0
        if (days > 0) prune(keepFlags, now - days * 86_400_000L)
        prune(keepFlags, null)
    }

    private fun metaValue(key: String): String? =
        list("SELECT value FROM meta WHERE key=?", key) { getString(0) }.firstOrNull()

    internal fun syncedAt(): Long = metaValue("synced")?.toLongOrNull() ?: 0L
    internal fun syncedGeneration(): Long = metaValue("syncedGen")?.toLongOrNull() ?: 0L
    internal fun syncedOwner(): String = metaValue("syncedOwner").orEmpty()

    internal fun commitSyncedAt(seconds: Long): Long {
        val current = syncedAt()
        if (current > seconds) return current
        val beforeOwner = syncedOwner()
        val generation = syncedGeneration() + 1L
        meta("synced", seconds.toString())
        meta("syncedGen", generation.toString())
        meta("syncedOwner", syncOwner)
        lastSyncedWrite = seconds
        syncedBeforeWrite = current
        lastSyncedGeneration = generation
        lastSyncedOwner = syncOwner
        syncedBeforeOwner = beforeOwner
        return seconds
    }

    /**
     * Roll back only when the persisted sync token still belongs to this refresh.
     * A concurrent successful sync (even in the same second) stays authoritative.
     */
    internal fun restoreSyncedAt(
        previous: Long,
        owner: String = "",
        generation: Long = 0L,
        preserved: Long = 0L,
    ): Long {
        val current = syncedAt()
        if (owner.isEmpty() || generation <= 0L ||
            syncedGeneration() != generation || syncedOwner() != owner) return current
        val target = maxOf(previous, preserved)
        if (target > 0L) meta("synced", target.toString())
        else run("DELETE FROM meta WHERE key='synced'")
        meta("syncedGen", (generation + 1L).toString())
        meta("syncedOwner", "")
        return target
    }

    // A local feed has no server to restore old read state. Keep only the opaque
    // identifiers of read articles that fall out of the transient cache.
    private fun prune(local: Boolean, before: Long?) {
        val condition = """want_read IS NULL AND want_star IS NULL AND star=0 AND position=0
            AND section IS NULL AND marker IS NULL AND id NOT IN (SELECT id FROM interests)
            AND id NOT IN (SELECT id FROM fulltext)"""
        val targets = "SELECT id FROM articles WHERE " + condition + if (before != null)
            " AND seen=1 AND touched<" + before else " ORDER BY touched DESC, published DESC, rowid DESC LIMIT -1 OFFSET 1200"
        if (local) db.execSQL("INSERT OR REPLACE INTO read_local SELECT id,source FROM articles WHERE seen=1 AND id IN (" + targets + ")")
        db.execSQL("DELETE FROM articles WHERE id IN (" + targets + ")")
        db.execSQL("DELETE FROM meta WHERE key GLOB 'byline.*' AND NOT EXISTS (SELECT 1 FROM articles WHERE id=substr(key,8))")
        db.execSQL("DELETE FROM meta WHERE key GLOB 'auto.*' AND NOT EXISTS (SELECT 1 FROM articles WHERE id=substr(key,6))")
        for (flag in Flag.entries) {
            val prefix = "sync." + flag.wire + "."
            // A 0 or 1 still overrides the provider when the article returns.
            // Only the acknowledged change marker belongs to the transient cache.
            run("DELETE FROM meta WHERE key GLOB ? AND value='changed' AND NOT EXISTS (SELECT 1 FROM articles WHERE id=substr(key,?))",
                prefix + "*", prefix.length + 1)
            val ack = "acked." + flag.wire + "."
            run("DELETE FROM meta WHERE key GLOB ? AND NOT EXISTS (SELECT 1 FROM articles WHERE id=substr(key,?))",
                ack + "*", ack.length + 1)
        }
        db.execSQL("DELETE FROM meta WHERE key GLOB 'cover.*' AND NOT EXISTS (SELECT 1 FROM fulltext WHERE id=substr(key,7))")
        db.execSQL("DELETE FROM meta WHERE key='last-opened' AND NOT EXISTS (SELECT 1 FROM articles WHERE id=value)")
    }

    fun retention(days: Int) {
        require(days in listOf(0, 1, 2, 3, 7, 14, 30))
        meta("archive", days.toString())
    }

    fun clearRead(local: Boolean) = prune(local, Long.MAX_VALUE)

    fun fullText(id: String): ReaderContent? = list(
        "SELECT f.html,f.images,f.truncated FROM fulltext f JOIN articles a ON f.id=a.id AND a.link=f.link WHERE f.id=?",
        id,
    ) {
        val media = JSONArray(getString(1))
        ReaderContent(getString(0), "", List(media.length()) { media.getString(it) }, getInt(2) != 0)
    }.singleOrNull()

    fun page(id: String, opened: Boolean = true): ArticlePage {
        val entry = if (opened) openArticle(id).entry else article(id).entry
        val state = list("SELECT value FROM meta WHERE key=?", "auto." + id) { getString(0) }.singleOrNull()
        return ArticlePage(entry, fullText(id), state == "saved", state == "dismissed")
    }

    fun cacheText(id: String, link: String, content: ReaderContent, automatic: Boolean = false) {
        require(link.isNotBlank() && article(id).entry.link == link)
        forgetText(id)
        run("INSERT OR REPLACE INTO fulltext VALUES(?,?,?,?,?)", id, link, content.html,
            JSONArray(content.images).toString(), bit(content.truncated))
        content.images.firstOrNull()?.let { meta("cover." + id, it) }
        if (automatic) {
            meta("auto." + id, "saved")
            // Keep user downloads intact. Only the last 32 automatic extractions are retained.
            list("""SELECT substr(key,6) FROM meta WHERE key GLOB 'auto.*' AND value='saved'
                ORDER BY rowid DESC LIMIT -1 OFFSET 32""") { getString(0) }.forEach(::forgetText)
        }
    }

    private fun forgetText(id: String) {
        run("DELETE FROM fulltext WHERE id=?", id)
        run("DELETE FROM meta WHERE key IN (?,?)", "auto." + id, "cover." + id)
    }

    fun clearText(id: String) {
        forgetText(id)
        meta("auto." + id, "dismissed")
    }

    fun polled(id: Long, timestamp: Long) = meta("poll." + id, timestamp.toString())
    fun polls() = list("SELECT key,value FROM meta WHERE key LIKE 'poll.%'") {
        getString(0).substringAfter('.').toLong() to getString(1).toLong()
    }.toMap()

    private val columns = """SELECT a.id,a.source,a.title,a.link,a.published,a.summary,
        COALESCE(want_read,seen),COALESCE(want_star,star),truncated,
        name,label,folder,COALESCE(assigned,kind),section,marker,
        want_read IS NOT NULL OR want_star IS NOT NULL,position,"""
    private val sourceIcon = ",(SELECT value FROM meta WHERE key='icon.'||a.source)"
    private val rowQuery = columns + "COALESCE(NULLIF(thumbnail,''),(SELECT value FROM meta WHERE key='cover.'||a.id))" + sourceIcon
    private val bodyColumns = ",a.html,(SELECT value FROM meta WHERE key='byline.'||a.id)"
    private val from = " FROM articles a JOIN sources s ON a.source=s.feed"
    fun replaceBody(item: RssEntry): Boolean {
        val old = article(item.id).entry
        check(old.feed == item.feed)
        if (old.title == item.title && old.content == item.content && old.summary == item.summary &&
            old.link == item.link && old.thumbnail == item.thumbnail && old.truncated == item.truncated &&
            old.author == item.author && (item.sourceIcon == null || item.sourceIcon == old.sourceIcon)) return false
        byline(item)
        if (old.link != item.link) forgetText(item.id)
        run("""UPDATE articles SET title=?,link=?,summary=?,html=?,truncated=?,thumbnail=?
            WHERE id=? AND source=?""", item.title, item.link, item.summary, item.content.orEmpty(),
            bit(item.truncated), item.thumbnail, item.id, item.feed)
        return true
    }
    private fun Cursor.story(content: Boolean) = Story(
        RssEntry(getString(0), getLong(1), getString(2), getString(3), getLong(4), getString(5),
            getInt(6) == 0, getInt(7) != 0, if (content) getString(19) else null, getString(17),
            truncated = getInt(8) != 0, author = if (content) getString(20).orEmpty() else "", sourceIcon = getString(18)),
        getString(9), getString(10), getLong(11), Kind.parse(getString(12)) ?: Kind.Article,
        Kind.parse(getString(13)), Marker.parse(getString(14)), getInt(15) != 0, getInt(16),
    )

    // The list can borrow a cover from the full version. The original subscription must stay independent.
    fun article(id: String): Story = list(columns + "a.thumbnail" + sourceIcon + bodyColumns + from + " WHERE id=?", id) {
        story(true)
    }.single()

    fun openArticle(id: String) = article(id).also { meta("last-opened", id) }

    fun query(q: RssQuery): RssBatch {
        val offset = q.cursor?.let { it.toInt().also { n -> require(n >= 0) } } ?: 0
        val args = mutableListOf<String>()
        val sql = buildString {
            append(rowQuery).append(bodyColumns).append(from).append(" WHERE 1=1")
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
        val values = list("""SELECT key,value FROM meta WHERE key NOT GLOB 'byline.*'
            AND key NOT GLOB 'icon.*' AND key NOT GLOB 'auto.*' AND key NOT GLOB 'cover.*'
            AND key NOT GLOB 'sync.*' AND key NOT GLOB 'acked.*'""") {
            getString(0) to getString(1)
        }.toMap()
        val rules = values.filterKeys { it.startsWith("rule.") }.entries.associate { (key, value) ->
            key.substringAfter('.').toLong() to decodeRule(value)
        }
        val rows = list(rowQuery + from + " ORDER BY published DESC,id DESC") { story(false) }
        val assigned = mutableMapOf<Long, Kind>()
        val categories = linkedMapOf<Long, FeedCategory>()
        val feeds = list("SELECT feed,name,folder,label,kind,assigned,paused FROM sources WHERE subscribed=1 ORDER BY name") {
            val id = getLong(0)
            val folder = getLong(2)
            categories[folder] = FeedCategory(folder, getString(3))
            Kind.parse(getString(5))?.let { assigned[id] = it }
            Feed(id, getString(1), "", 0, getInt(6) != 0, folder, kind = getString(4))
        }
        val votes = list("SELECT * FROM interests WHERE expires>? ORDER BY created DESC", now.toString()) {
            InterestEvent(account, getString(0), getString(1), getString(2), getInt(3) != 0,
                getString(4), getLong(5), getLong(6))
        }
        return ReaderShelf(rows, RssSnapshot(categories.values.toList(), feeds,
            values["synced"]?.toLongOrNull() ?: 0L), savedStyle(values["style"]), votes,
            assigned, values.filterKeys { it.startsWith("page.") },
            ReaderProfile(values["nickname"].orEmpty(), values["bio"].orEmpty(), values["portrait"].orEmpty()), rules,
            values["last-opened"]?.takeIf { id -> rows.any { it.entry.id == id } })
    }

    fun enqueue(changes: List<RssMutation>) {
        for (change in changes) {
            check(list("SELECT 1 FROM articles WHERE id=?", change.entryId) { getInt(0) }.isNotEmpty())
            change.read?.let {
                meta("sync.read." + change.entryId, "changed")
                run("DELETE FROM meta WHERE key=?", "acked.read." + change.entryId)
                run("UPDATE articles SET want_read=? WHERE id=?", bit(it), change.entryId)
            }
            change.starred?.let {
                meta("sync.starred." + change.entryId, "changed")
                run("DELETE FROM meta WHERE key=?", "acked.starred." + change.entryId)
                run("UPDATE articles SET want_star=? WHERE id=?", bit(it), change.entryId)
            }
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

    fun acknowledge(batch: FlagBatch, now: Long = System.currentTimeMillis()) {
        val (base, target) = if (batch.field == Flag.Read) "seen" to "want_read" else "star" to "want_star"
        // A new swipe can arrive while the request is on the wire. Retain a newer opposite choice.
        val sql = "UPDATE articles SET " + base + "=?, " + target + "=NULLIF(" + target +
            ",?) WHERE id=? AND source=?"
        batch.targets.forEach {
            run(sql, bit(batch.value), bit(batch.value), it.id, it.feed)
            meta("acked." + batch.field.wire + "." + it.id, now.toString())
        }
        if (batch.field == Flag.Read && !batch.value) batch.targets.forEach {
            run("DELETE FROM read_local WHERE id=? AND source=?", it.id, it.feed)
        }
    }

    fun discard(id: String) = run("UPDATE articles SET want_read=NULL,want_star=NULL WHERE id=?", id)
    fun position(id: String, offset: Int) = run("UPDATE articles SET position=? WHERE id=?", offset.coerceAtLeast(0), id)
    fun assign(feed: Long, kind: Kind?) = run("UPDATE sources SET assigned=? WHERE feed=?", kind?.code, feed)
    fun section(id: String, kind: Kind?) = run("UPDATE articles SET section=? WHERE id=?", kind?.code, id)
    fun mark(id: String, marker: Marker?) = run("UPDATE articles SET marker=? WHERE id=?", marker?.name, id)
    fun style(style: ReadingStyle) = meta("style", style.encode())
    fun profile(profile: ReaderProfile) {
        meta("nickname", profile.nickname.trim().take(32))
        meta("bio", profile.bio.trim().take(160))
        require(profile.portrait.length <= 96_000)
        meta("portrait", profile.portrait)
    }
    fun clearVotes() = db.execSQL("DELETE FROM interests")
    private fun decodeRule(value: String): SourceRule {
        val data = JSONObject(value)
        val times = data.optString("times").split(',').mapNotNull { it.toIntOrNull() }
            .filter { it in 0..1439 }.take(6).toSet()
        return SourceRule(ReaderPriority.valueOf(data.getString("priority")),
            data.optBoolean("notify"), data.optBoolean("full"), data.optBoolean("browser"), times)
    }

    // Read just the subscribed, still unread IDs. No HTML, titles of articles or network work on wake.
    fun waitingNotices(): List<ReaderNotice> {
        val rules = list("SELECT key,value FROM meta WHERE key GLOB 'rule.*'") {
            getString(0).substringAfter('.').toLong() to decodeRule(getString(1))
        }.toMap().filterValues { it.notify && it.priority != ReaderPriority.Off && it.reminders.isNotEmpty() }
        if (rules.isEmpty()) return emptyList()
        return list("SELECT a.id,a.source,s.name" + from +
            " WHERE s.subscribed=1 AND s.paused=0 AND COALESCE(a.want_read,a.seen)=0") {
            val feed = getLong(1)
            rules[feed]?.let { ReaderNotice(getString(0), feed, getString(2), it) }
        }.filterNotNull()
    }

    /** Evidence for a queued reminder that disappeared from waitingNotices(). */
    fun noticeRead(feed: Long, articleId: String): Boolean? =
        list("SELECT COALESCE(a.want_read,a.seen) FROM articles a WHERE a.id=? AND a.source=?",
            articleId, feed.toString()) { getInt(0) }.firstOrNull()?.let { it != 0 }

    fun noticeSourceActive(feed: Long): Boolean? =
        list("SELECT subscribed,paused FROM sources WHERE feed=?",
            feed.toString()) { getInt(0) != 0 && getInt(1) == 0 }.firstOrNull()

    fun rule(feed: Long, rule: SourceRule) = meta("rule." + feed, JSONObject()
        .put("priority", rule.priority.name).put("notify", rule.notify).put("full", rule.fullContent)
        .put("browser", rule.browser).put("times", rule.reminders.sorted().joinToString(",")).toString())
    fun forget(id: String) = run("DELETE FROM interests WHERE id=?", id)
    fun vote(event: InterestEvent) {
        require(event.accountId == account)
        run("INSERT OR REPLACE INTO interests VALUES(?,?,?,?,?,?,?)", event.articleId, event.heading, event.focus,
            bit(event.positive), event.features, event.created, event.expires)
    }
}
