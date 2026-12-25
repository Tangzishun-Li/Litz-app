package site.litzs.pulse.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class SyncIssue(
    val kind: String, val space: String, val key: String, val rev: Long,
    val here: SyncItem?, val there: SyncItem, val pending: String?,
)

internal class SyncReport {
    var queued = 0
    var held = 0
    var blocked = 0
    var oversized = 0
    var more = false
    val issues = mutableListOf<SyncIssue>()
    val books = mutableListOf<SyncItem>()
}

internal class SyncScopeChanged(val kind: String? = null) : Exception()

/** No timers or Android callbacks here. Each worker owns a single journal and source.
 * Pull, push confirmation, and decisions are serialized. Every network operation is
 * cancellable and a returned row is checked against the original grant again. */
internal class SyncEngine(
    private val account: SyncAccount,
    private val source: SyncSource,
    private val db: SyncJournal,
    private val relay: SyncRelay = account.relay(),
) {
    private val box = SyncCipher(account.secret)
    private val vault = account.vault

    private inner class Stream(val kind: String, val scope: String) {
        // Pairing again after a server restore must never reuse an old revision.
        val space = box.namespace(vault, kind, account.device + "\n" + scope)
        lateinit var local: Map<String, SyncItem>
        val oversize = mutableSetOf<String>()
        val historicalRemovals = mutableSetOf<String>()

        suspend fun guard() {
            currentCoroutineContext().ensureActive()
            if (!account.running || !account.allowsServer(kind) ||
                account.grants[kind] != scope || source.scope(kind) != scope
            )
                throw SyncScopeChanged(kind)
        }

        suspend fun capture() {
            guard()
            val list = source.scan(kind, scope)
            guard()
            val previous = db.states(space)
            val visible = mutableMapOf<String, SyncItem>()
            val task = currentCoroutineContext()
            oversize.clear()
            historicalRemovals.clear()
            db.transaction {
                for (item in list) {
                    task.ensureActive()
                    require(source.accepts(kind, scope, item))
                    val key = box.key(kind, item.id)
                    val old = previous[key] ?: SyncJournal.State()
                    require(visible.put(key, item) == null)
                    if (item.value == null && old.base == 0L && old.stamp == null && old.pending == null) {
                        historicalRemovals += key
                        continue
                    }
                    val stamp = box.stamp(item)
                    if (stamp == (old.pending ?: old.stamp)) continue
                    try {
                        db.stage(space, key, stamp, box.seal(vault, kind, old.base, item))
                    } catch (_: SyncCipher.Oversize) {
                        oversize += key
                        db.abandon(space, key)
                    }
                }
                // A private, detached, or missing item can never leave the phone on retry.
                for ((key, state) in previous) {
                    if (state.pending != null && key !in visible) db.abandon(space, key)
                }
            }
            local = visible
        }

        suspend fun pull(): Boolean {
            guard()
            val after = db.cursor(space)
            val page = relay.post("pull", JSONObject().put("kind", kind).put("after", after).put("wait", 0))
            guard()
            val rows = page.getJSONArray("rows")
            val cursor = page.number("cursor")
            val more = page.get("more") as Boolean
            require(rows.length() <= 16 && (!more || rows.length() > 0))
            var last = after
            val durable = mutableListOf<JSONObject>()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val rev = row.number("rev")
                require(rev > last && rev > row.number("base"))
                val item = box.open(vault, kind, row)
                if (source.accepts(kind, scope, item)) durable += row
                last = rev
            }
            require(cursor == last)
            if (cursor > after) db.receive(space, durable, cursor)
            return more
        }

        suspend fun apply(key: String, rev: Long, item: SyncItem, expected: SyncItem?): Boolean {
            guard()
            if (!source.apply(kind, scope, item, expected)) return false
            val projection = source.appliedProjection(kind, item)
            check(projection.id == item.id)
            guard()
            db.accept(space, key, rev, box.stamp(projection))
            return true
        }

        suspend fun reconcile(report: SyncReport) {
            guard()
            var after = 0L
            val feed = kind == "read" || kind == "star"
            val now = System.currentTimeMillis()
            while (true) {
                val page = db.incoming(space, after, if (feed) now else null)
                if (page.isEmpty()) break
                val deferred = mutableListOf<String>()
                for (entry in page) {
                    currentCoroutineContext().ensureActive()
                    val row = entry.row
                    val pending = entry.pending
                    val remote = box.open(vault, kind, row)
                    val key = row.getString("key")
                    val rev = row.number("rev")
                    after = rev
                    val here = local[key]
                    val stamp = box.stamp(remote)
                    if (here != null && stamp == box.stamp(here)) {
                        // Includes an accepted push whose HTTP response was lost.
                        db.accept(space, key, rev, stamp)
                        continue
                    }
                    if (key in oversize) continue
                    if (pending != null || kind == "queue" || key in historicalRemovals) {
                        report.blocked++
                        if (report.issues.size < 24)
                            report.issues += SyncIssue(kind, space, key, rev, here, remote, pending)
                    } else if (!apply(key, rev, remote, here)) {
                        // Missing original, ambiguous recording, uncached article or a raced local edit.
                        if (feed) deferred += key else report.held++
                        if (kind == "book" && report.books.size < 48) report.books += remote
                    }
                }
                if (deferred.isNotEmpty()) db.defer(space, deferred, now)
            }
            if (feed) report.held += db.deferredCount(space)
        }

        suspend fun send(limit: Int): Int {
            if (limit == 0 || db.outstanding(space) == 0) return 0
            // Network waits and applying another category may have changed visibility or content.
            capture()
            val rows = db.outgoing(space, limit)
            for (row in rows) {
                guard()
                val key = row.getString("key")
                val item = box.open(vault, kind, row)
                val here = local[key] ?: continue
                val stamp = box.stamp(item)
                check(stamp == box.stamp(here))
                if (!source.canSend(kind, scope, item)) {
                    db.abandon(space, key)
                    continue
                }
                val response = relay.post("push", row)
                guard()
                val base = row.number("base")
                if (response.has("current")) {
                    val current = response.getJSONObject("current")
                    val rev = current.number("rev")
                    if (rev <= base) throw syncRollback()
                    require(rev > current.number("base") && current.get("key") == key)
                    val remote = box.open(vault, kind, current)
                    require(source.accepts(kind, scope, remote))
                    db.receive(space, listOf(current))
                } else {
                    val rev = response.number("rev")
                    if (rev <= base) throw syncRollback()
                    db.accept(space, key, rev, stamp)
                }
            }
            return rows.size
        }
    }

    private suspend fun active(): List<Stream> {
        if (!account.running) return emptyList()
        // A grant that disappeared between rounds must be revoked, even when
        // there is no local edit and the only operation would be a long poll.
        return account.grants.map { (kind, scope) ->
            Stream(kind, scope).also { it.guard() }
        }
    }

    suspend fun step(pull: Boolean = true, staged: (Int) -> Unit = {}): SyncReport {
        val report = SyncReport()
        val streams = active()
        // Enqueue every category before the first connection, including while offline.
        for (stream in streams) stream.capture()
        staged(streams.sumOf { db.outstanding(it.space) })
        var budget = 16
        for ((index, stream) in streams.withIndex()) {
            if (pull && stream.pull()) report.more = true
            stream.reconcile(report)
            // Don't let a large first-time import starve progress or a playback handoff.
            val remaining = streams.size - index
            val sent = stream.send((budget + remaining - 1) / remaining)
            budget -= sent
            if (sent > 0) report.more = true
            report.oversized += stream.oversize.size
            report.queued += db.outstanding(stream.space)
        }
        return report
    }

    suspend fun waitForChanges(): Boolean {
        val cursors = JSONObject()
        for (stream in active()) cursors.put(stream.kind, db.cursor(stream.space))
        if (cursors.length() == 0) {
            kotlinx.coroutines.delay(4_000)
            return true
        }
        val body = JSONObject().put("cursors", cursors).put("wait", 4)
        return relay.post("wait", body).get("changed") as Boolean
    }

    suspend fun choose(issue: SyncIssue, localWins: Boolean) {
        val scope = account.grants[issue.kind] ?: throw SyncScopeChanged()
        val stream = Stream(issue.kind, scope)
        if (stream.space != issue.space) throw SyncScopeChanged()
        stream.capture()
        val current = db.incoming(stream.space, issue.rev - 1).firstOrNull()
        if (current == null || current.row.number("rev") != issue.rev ||
            current.row.get("key") != issue.key || current.pending != issue.pending ||
            issue.key in stream.oversize) throw SyncScopeChanged()
        val here = stream.local[issue.key]
        if (here?.let(box::stamp) != issue.here?.let(box::stamp)) throw SyncScopeChanged()
        val remote = box.open(vault, issue.kind, current.row)
        stream.guard()
        if (localWins && issue.kind == "queue" && here == null) {
            // A phone without a player queue can dismiss this one offer without publishing an empty queue.
            db.accept(stream.space, issue.key, issue.rev, box.stamp(remote))
        } else if (localWins) {
            require(here != null)
            db.stage(stream.space, issue.key, box.stamp(here),
                box.seal(vault, issue.kind, issue.rev, here), replace = issue.rev)
        } else if (!stream.apply(issue.key, issue.rev, remote, here)) {
            throw SyncFault("暂不能接收，请检查本地书籍、曲目授权或文章是否已就绪。")
        }
    }
}
