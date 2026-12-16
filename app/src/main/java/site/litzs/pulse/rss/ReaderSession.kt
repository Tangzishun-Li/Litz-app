package site.litzs.pulse.rss

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.Jsoup
import site.litzs.pulse.data.*

/** A foreground session owns one directory and one outbox. Closing the UI cancels
 * that session's network operations without cancelling the maintenance screen.
 */
internal class ReaderSession(context: Context, private val remote: ReaderRemote) : RssReaderPort {
    val account = remote.account
    val writable get() = remote.writable
    private val c = context.applicationContext
    private val ticket = RssRequests.generation.value
    private val file = readerDatabase(c, account)
    private val lifetime = Job()
    private val disk = Mutex()
    private val network = Mutex()
    private val state = MutableStateFlow(ReaderShelf())
    val shelf = state.asStateFlow()
    private val visited = mutableMapOf<String, MutableSet<String>>()

    private fun checkSession(owner: String) {
        require(owner == account)
        if (!lifetime.isActive || !RssRequests.active(c, ticket) || !remote.current())
            throw CancellationException("阅读账号已变化")
    }

    private suspend fun <T> perform(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext().job
        val cancellation = lifetime.invokeOnCompletion { job.cancel() }
        try {
            checkSession(account)
            block().also { currentCoroutineContext().ensureActive(); checkSession(account) }
        } finally {
            cancellation.dispose()
        }
    }

    private suspend fun <T> local(publish: Boolean = false, block: ReaderStore.() -> T): T = perform {
        disk.withLock {
            checkSession(account)
            val job = currentCoroutineContext().job
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.beginTransaction()
                try {
                    val store = ReaderStore(db, account)
                    val result = store.block()
                    val next = if (publish) store.shelf(System.currentTimeMillis()) else null
                    synchronized(RssRequests) {
                        job.ensureActive()
                        checkSession(account)
                        db.setTransactionSuccessful()
                        db.endTransaction()
                        if (next != null) state.value = next
                    }
                    result
                } finally {
                    if (db.inTransaction()) db.endTransaction()
                }
            }
        }
    }

    suspend fun open() = local(true) { Unit }
    suspend fun article(id: String) = local { this.article(id) }
    suspend fun position(id: String, offset: Int) = local { this.position(id, offset) }
    suspend fun style(value: ReadingStyle) = local(true) { this.style(value) }
    suspend fun mark(id: String, marker: Marker?) = local(true) { this.mark(id, marker) }
    suspend fun section(id: String, kind: Kind?) = local(true) { this.section(id, kind) }
    suspend fun assign(feed: Long, kind: Kind?) = local(true) { this.assign(feed, kind) }
    suspend fun forget(id: String) = local(true) { this.forget(id) }
    suspend fun vote(id: String, note: String, positive: Boolean, days: Int) = local(true) {
        val row = article(id)
        val text = Jsoup.parseBodyFragment(row.entry.content.orEmpty()).text()
        this.vote(InterestEngine.vote(account, row.entry, text, note, positive, days, System.currentTimeMillis()))
    }

    override fun observe(account: String): Flow<RssSnapshot> {
        checkSession(account)
        return shelf.map { checkSession(account); it.directory }
    }

    override suspend fun entries(account: String, query: RssQuery): RssBatch {
        checkSession(account)
        return local { this.query(query) }
    }

    override suspend fun update(account: String, changes: List<RssMutation>): Set<String> {
        checkSession(account)
        require(writable && changes.isNotEmpty())
        local(true) { enqueue(changes) }
        return changes.mapTo(linkedSetOf()) { it.entryId }
    }

    suspend fun discard(id: String) = network.withLock { local(true) { discard(id) } }

    /** Flush only the user's selected items. Ack each successful batch immediately,
     * so an interruption on a later page never discards the remaining operations.
     */
    suspend fun retry(ids: Set<String>? = null): Int = perform {
        check(writable)
        network.withLock {
            val batches = local { pending(ids) }
            var count = 0
            for (group in batches) {
                currentCoroutineContext().ensureActive()
                checkSession(account)
                val stillWanted = local { pending(group.ids) }.singleOrNull {
                    it.field == group.field && it.value == group.value
                } ?: continue
                val result = remote.submit(stillWanted)
                check(result == stillWanted.ids)
                local(true) { acknowledge(stillWanted) }
                count += result.size
            }
            count
        }
    }

    override suspend fun sync(account: String, since: String?): String? {
        checkSession(account)
        return download(RssQuery(cursor = since, limit = 12)).next
    }

    suspend fun download(query: RssQuery, pages: Int = 1): RssBatch = perform {
        require(query.limit <= 12 && query.category == null && query.search.isBlank())
        require(!(query.unreadOnly && query.starredOnly) && pages in 1..10)
        require(query.cursor == null || query.cursor.matches(Regex("[0-9]{1,64}")))
        network.withLock {
            val directory = remote.directory()
            val allowed = directory.feeds.mapTo(hashSetOf()) { it.id }
            require(query.feed == null || query.feed in allowed)
            val cursors = visited.getOrPut(query.pageKey) { hashSetOf() }
            if (query.cursor == null) cursors.clear()
            var cursor = query.cursor
            val items = linkedMapOf<String, RssEntry>()
            for (i in 0 until pages) {
                currentCoroutineContext().ensureActive()
                checkSession(account)
                val q = query.copy(cursor = cursor)
                val result = remote.fetch(q, directory)
                check(result.items.size <= q.limit && result.items.all {
                    it.id.validId() && it.feed in allowed && (q.feed == null || q.feed == it.feed) &&
                        (!q.unreadOnly || it.unread) && (!q.starredOnly || it.starred)
                })
                val page = result.items.distinctBy { it.id }
                check(page.size == result.items.size)
                val next = result.next?.takeIf {
                    it != cursor && it !in cursors && it.matches(Regex("[0-9]{1,64}"))
                }
                local(true) {
                    if (i == 0) saveSources(directory)
                    accept(q, RssBatch(page, next), System.currentTimeMillis())
                }
                cursor?.let { cursors.add(it) }
                for (row in page) items[row.id] = row.copy(content = null)
                cursor = next
                if (cursor == null) break
            }
            RssBatch(items.values.toList(), cursor)
        }
    }

    override fun stop() {
        lifetime.cancel()
        state.value = ReaderShelf()
    }
}
