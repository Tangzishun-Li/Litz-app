package site.litzs.pulse.rss

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.Jsoup
import site.litzs.pulse.data.*

/** Tracks only sync-time writes made by the current widget refresh coroutine. */
internal class ReaderSyncWriteTracker : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReaderSyncWriteTracker>
    val owner: String = UUID.randomUUID().toString()
    private var generation = 0L
    private var preserved = 0L

    @Synchronized fun record(
        writtenAt: Long, generation: Long, owner: String,
        before: Long, beforeOwner: String,
    ) {
        if (writtenAt <= 0L || generation <= 0L || owner != this.owner) return
        if (beforeOwner != owner && before > preserved) preserved = before
        if (generation > this.generation) this.generation = generation
    }

    @Synchronized fun snapshot(): Triple<String, Long, Long> = Triple(owner, generation, preserved)
}

/** Defers meta(synced) commits until an entire multi-page/multi-feed download succeeds. */
internal class ReaderSyncDefer : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReaderSyncDefer>
}

internal data class ReaderDownloadResult(
    val batch: RssBatch,
    val warning: String? = null,
    /** Successful source fetch responses completed by this download; 0 means nothing was fetched. */
    val requests: Int = 0,
)

/** A foreground session owns one directory and one outbox. Closing the UI cancels
 * that session's network operations without cancelling the maintenance screen.
 */
internal class ReaderSession(
    context: Context, private val remote: ReaderRemote, private val resources: okhttp3.Call.Factory? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : RssReaderPort {
    val account = remote.account
    val writable get() = remote.writable
    val localOnly get() = remote.localOnly
    val canListSources get() = remote is ReaderSubscriptions
    val editable get() = (remote as? ReaderSubscriptions)?.editable == true
    val gateway get() = remote is GatewayReader
    val fever get() = remote is FeverReader
    val hasCompanion get() = (remote as? DirectReader)?.companionApi != null
    suspend fun <T> assistant(action: suspend ReaderCompanion.() -> T): T = perform {
        val api = checkNotNull((remote as? DirectReader)?.companionApi)
        network.withLock { checkSession(account); api.action() }
    }
    private val c = context.applicationContext
    private val ticket = RssRequests.reading.generation.value
    private val epoch = ReaderSchedule.epoch
    private val file = readerDatabase(c, account)
    private val pictures = ReaderImageCache(c.cacheDir, account)
    private val lifetime = Job()
    private val disk = ReaderIntents.lock(account)
    private val network = Mutex()
    private val sessionSyncOwner = UUID.randomUUID().toString()
    private val state = MutableStateFlow(ReaderShelf())
    val shelf = state.asStateFlow()
    private val visited = mutableMapOf<String, MutableSet<String>>()

    internal val intentTicket: Long get() = ticket

    internal fun durableValid(epoch: Long, ticket: Long): Boolean =
        Part.READ_YOU.enabled(c) && ReaderSchedule.epoch == epoch &&
            RssRequests.reading.active(c, ticket) && remote.current()

    internal fun liveValid(epoch: Long, ticket: Long): Boolean =
        lifetime.isActive && this.ticket == ticket && durableValid(epoch, ticket)

    private fun checkSession(owner: String) {
        require(owner == account)
        if (!lifetime.isActive || epoch != ReaderSchedule.epoch || !RssRequests.reading.active(c, ticket) || !remote.current())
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

    private suspend fun <T> local(
        publish: Boolean = false,
        authoritativeSync: Boolean = false,
        block: ReaderStore.() -> T,
    ): T = perform {
        val tracker = currentCoroutineContext()[ReaderSyncWriteTracker]
        val deferSynced = currentCoroutineContext()[ReaderSyncDefer] != null
        disk.withLock {
            checkSession(account)
            val job = currentCoroutineContext().job
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.beginTransaction()
                try {
                    val store = ReaderStore(db, account, gateway)
                    store.syncOwner = tracker?.owner ?: sessionSyncOwner
                    store.deferSynced = deferSynced
                    val result = store.block()
                    val next = if (publish) store.shelf(System.currentTimeMillis()) else null
                    synchronized(RssRequests) {
                        job.ensureActive()
                        checkSession(account)
                        db.setTransactionSuccessful()
                        db.endTransaction()
                        if (tracker != null && store.lastSyncedGeneration > 0L) {
                            tracker.record(
                                store.lastSyncedWrite,
                                store.lastSyncedGeneration,
                                store.lastSyncedOwner,
                                store.syncedBeforeWrite,
                                store.syncedBeforeOwner,
                            )
                        }
                        if (next != null) {
                            state.value = next
                            ReaderCards.publish(c, account, next, authoritativeSync)
                        }
                    }
                    result
                } finally {
                    if (db.inTransaction()) db.endTransaction()
                }
            }
        }
    }

    /**
     * Persist a local intent off the UI thread through the account-scoped disk lock. Unlike [local],
     * page teardown does not cancel it; account switch, logout or module disable invalidates it before commit.
     */
    internal suspend fun commitIntent(epoch: Long, ticket: Long, block: ReaderStore.() -> Unit): ReaderShelf? =
        withContext(Dispatchers.IO) {
            if (!durableValid(epoch, ticket)) return@withContext null
            val started = System.currentTimeMillis()
            var result: ReaderShelf? = null
            var finished = false
            while (!finished) {
                if (!durableValid(epoch, ticket)) {
                    finished = true
                    break
                }
                if (!disk.tryLock()) {
                    if (System.currentTimeMillis() - started > 60_000L)
                        throw PulseServiceError("文章库正忙，请稍后重试")
                    delay(50)
                    continue
                }
                var retry = false
                try {
                    if (durableValid(epoch, ticket))
                        result = commitIntentLocked(epoch, ticket, block)
                } catch (e: android.database.sqlite.SQLiteException) {
                    val message = e.message.orEmpty()
                    val busy = message.contains("locked", true) || message.contains("busy", true)
                    if (!busy || System.currentTimeMillis() - started > 30_000L) throw e
                    retry = true
                } finally {
                    disk.unlock()
                }
                if (retry && durableValid(epoch, ticket)) {
                    delay(50)
                } else {
                    finished = true
                }
            }
            result
        }

    private fun commitIntentLocked(
        epoch: Long, ticket: Long, block: ReaderStore.() -> Unit,
    ): ReaderShelf? = SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
        var committed: ReaderShelf? = null
        db.beginTransaction()
        try {
            if (durableValid(epoch, ticket)) {
                val store = ReaderStore(db, account, gateway)
                store.syncOwner = sessionSyncOwner
                store.block()
                val next = store.shelf(System.currentTimeMillis())
                synchronized(RssRequests) {
                    if (durableValid(epoch, ticket)) {
                        db.setTransactionSuccessful()
                        db.endTransaction()
                        if (lifetime.isActive && this@ReaderSession.ticket == ticket) state.value = next
                        ReaderCards.publish(c, account, next)
                        committed = next
                    }
                }
            }
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
        committed
    }

    suspend fun open() = local(true) { Unit }

    /** Failed/partial manual refresh restores persisted success time for later reopen. */
    internal suspend fun restorePersistedSyncTime(
        previous: Long,
        owner: String = "",
        generation: Long = 0L,
        preserved: Long = 0L,
    ) {
        local(publish = true, authoritativeSync = true) {
            restoreSyncedAt(previous, owner, generation, preserved)
        }
    }

    internal suspend fun persistedSyncTime(): Long = local { syncedAt() }

    // Reuse the foreground session's account fence, disk mutex and publication
    // path, including widget privacy. No network or provider outbox is involved.
    internal suspend fun <T> relayTransaction(publish: Boolean, block: ReaderStore.() -> T) =
        local(publish = publish, block = block)
    suspend fun article(id: String) = local { this.article(id) }
    suspend fun openArticle(id: String) = local { this.openArticle(id) }
    /** Record the article as opened and publish the shelf, matching normal article navigation. */
    suspend fun visit(id: String) = local(true) { this.openArticle(id) }
    suspend fun page(id: String) = local { this.page(id) }
    suspend fun position(id: String, offset: Int) = local { this.position(id, offset) }
    suspend fun style(value: ReadingStyle) = local(true) { this.style(value) }
    suspend fun mark(id: String, marker: Marker?) = local(true) { this.mark(id, marker) }
    suspend fun section(id: String, kind: Kind?) = local(true) { this.section(id, kind) }
    suspend fun assign(feed: Long, kind: Kind?) = local(true) { this.assign(feed, kind) }
    suspend fun saveRule(feed: Long, kind: Kind?, option: SourceRule) = local(true) {
        this.assign(feed, kind)
        rule(feed, option)
    }
    // Apply all channel drafts in one local transaction. Source assignment, article display
    // preferences and remote companion settings do not belong to the reminders editor.
    suspend fun saveReminderSettings(days: Int, drafts: Map<Long, SourceRule>) = local(drafts.isNotEmpty()) {
        this.retention(days)
        val shelf = state.value
        for ((id, draft) in drafts) {
            val feed = shelf.directory.feeds.firstOrNull { it.id == id } ?: continue
            val old = shelf.rules[id] ?: SourceRule()
            rule(id, old.copy(priority = draft.priority, reminders = draft.reminders,
                notify = draft.notify && draft.priority != ReaderPriority.Off && (!feed.disabled || old.notify)))
        }
    }

    suspend fun receiveRules(settings: ReaderTopics): Int = local(true) {
        check(hasCompanion)
        val shelf = state.value
        var applied = 0
        for (feed in shelf.directory.feeds) {
            val (kind, priority) = settings.rules[feed.id] ?: continue
            val current = shelf.rules[feed.id] ?: SourceRule()
            assign(feed.id, kind)
            rule(feed.id, current.copy(priority = priority,
                notify = current.notify && priority != ReaderPriority.Off))
            applied++
        }
        applied
    }
    suspend fun forget(id: String) = local(true) { this.forget(id) }
    suspend fun clearVotes() = local(true) { this.clearVotes() }
    suspend fun retention(days: Int) = local { this.retention(days) }
    suspend fun clearRead() = local(true) { this.clearRead(localOnly) }
    suspend fun profile(value: ReaderProfile) = local(true) { this.profile(value) }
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
        local(true) { applyReaderChanges(changes, localOnly) }
        return changes.mapTo(linkedSetOf()) { it.entryId }
    }

    /** Flip based on the persisted effective state so rapid taps and stale rows cannot repeat a value. */
    suspend fun flip(id: String, field: Flag): RssMutation {
        checkSession(account)
        require(writable)
        return local(true) { flipChange(id, field, localOnly) }
    }

    /** Mark an opened article read only when it is still unread; returns the undo mutation. */
    suspend fun markRead(id: String): RssMutation? {
        checkSession(account)
        require(writable)
        return local(true) { markReadChange(id, localOnly) }
    }

    suspend fun discard(id: String) = network.withLock { local(true) { this.discard(id) } }

    private fun manager() = checkNotNull(remote as? ReaderSubscriptions)
    suspend fun sources(): List<ReaderSource> = perform { network.withLock { manager().sources() } }

    suspend fun exportSources() = sources().map { row ->
        val rule = shelf.value.rules[row.id]
        if (rule == null) row else row.copy(notify = rule.notify, fullContent = rule.fullContent, browser = rule.browser)
    }

    suspend fun subscribe(rows: List<ReaderSource>): Int = perform {
        require(editable && rows.isNotEmpty())
        network.withLock {
            val existing = manager().sources().mapTo(hashSetOf()) { it.address }
            val additions = rows.filter { it.address.isNotEmpty() && existing.add(it.address) }
            if (additions.isNotEmpty()) manager().subscribe(additions)
            val current = remote.directory()
            local(true) {
                saveSources(current)
                if (localOnly) for (row in additions) rule(sourceId(account, row.address),
                    SourceRule(notify = row.notify, fullContent = row.fullContent, browser = row.browser))
            }
            additions.size
        }
    }

    suspend fun edit(before: ReaderSource, after: ReaderSource?) = perform {
        require(editable && (after == null || after.title.isNotBlank()))
        network.withLock {
            manager().edit(before, after)
            val current = remote.directory()
            local(true) { saveSources(current) }
        }
    }

    // Only user-selected subscriptions and discovery use this unsigned path.
    // Never pass the direct login, gateway signature or cookies to a publisher.
    suspend fun publisher(address: String): String = perform {
        val url = httpsSource(address)
        if (url.isBlank()) throw PulseServiceError("请填写不含登录凭据的 HTTPS 地址")
        RssRequests.publisher(c, ticket, url).toString(Charsets.UTF_8)
    }

    suspend fun image(url: String, edge: Int, automatic: Boolean, source: String? = null) =
        loadImage(url, ReaderImageSize.Edge(edge), automatic, source) {}

    suspend fun briefImage(url: String, size: ReaderImageSize.Brief, automatic: Boolean, checkBrief: () -> Unit) =
        loadImage(url, size, automatic, null, checkBrief)

    private suspend fun loadImage(
        url: String, size: ReaderImageSize, automatic: Boolean, source: String?, checkBrief: () -> Unit,
    ) = perform {
        val target = GatewayImages.image(url, gateway) ?: throw PulseServiceError("图片地址无效")
        val job = currentCoroutineContext().job
        fun checkImage() {
            job.ensureActive()
            checkSession(account)
            checkBrief()
            val style = state.value.style
            if (!style.showImage || automatic && !style.autoImages) throw CancellationException("自动图片已关闭")
        }
        checkImage()
        pictures.get(target, size, automatic, {
            checkImage()
            if (GatewayImages.id(target) != null) {
                check(remote is GatewayReader)
                remote.image(target, ::checkImage)
            } else RssRequests.articleResource(c, ticket, target, true, resources, source)
        }) { commit ->
            synchronized(RssRequests) {
                checkImage()
                commit()
            }
        }.also { checkImage() }
    }

    suspend fun fullText(id: String) = local { this.fullText(id) }
    suspend fun clearText(id: String) = local(true) { this.clearText(id) }

    suspend fun fetchText(id: String, expectedLink: String, automatic: Boolean): ReaderContent? = perform {
        val current = local { page(id, opened = false) }
        val entry = current.entry
        val link = entry.link
        if (expectedLink != link) throw CancellationException("原文地址已变化")
        if (automatic && (!state.value.style.autoFull || current.saved != null || current.dismissed ||
                !needsArticleText(entry))) return@perform null
        val raw = RssRequests.articleResource(c, ticket, link, false, resources).toString(Charsets.UTF_8)
        val content = readerContent(raw, link, fullPage = true)
        if (automatic && !improvesArticle(entry, content)) return@perform null
        if (content.summary.isBlank() && content.images.isEmpty())
            throw PulseServiceError("未找到可读正文，可尝试在浏览器打开原文")
        local(true) {
            val latest = page(id, opened = false)
            if (latest.entry.link != link || automatic && (!state.value.style.autoFull || latest.saved != null ||
                    latest.dismissed || latest.entry.content != entry.content)) throw CancellationException("文章已更新")
            cacheText(id, link, content, automatic)
        }
        content
    }

    suspend fun discover(address: String): List<ReaderSource> = perform {
        val url = httpsSource(address)
        val raw = publisher(url)
        val fixture = ReaderSource("订阅源", url, id = sourceId(account, url))
        val parsed = try { FeedDocument.parse(raw, fixture) } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null }
        if (parsed != null) listOf(fixture.copy(title = parsed.name.ifBlank { "订阅源" }, id = 0))
        else discoverFeeds(raw, url).ifEmpty { throw PulseServiceError("未在此页面发现 RSS 或 Atom 链接") }
    }

    private suspend fun downloadDevice(query: RssQuery, directory: RssSnapshot, candidates: List<Feed>,
                                       automatic: ReaderSyncScope?): ReaderDownloadResult {
        val background = automatic?.period != null
        if (candidates.isEmpty() && automatic == null) throw PulseServiceError("请先添加或导入订阅")
        val chosen = if (background) {
            val last = local { polls() }
            val rules = state.value.rules
            val now = System.currentTimeMillis() / 1000
            fun due(feed: Feed): Long {
                // Preserve the old local priority throttle only for inherited intervals.
                val priority = rules[feed.id]?.priority?.takeUnless { automatic?.plan?.intervals?.containsKey(feed.id) == true }
                val interval = priority?.minutes ?: 0
                return last.getOrDefault(feed.id, 0L).coerceAtMost(now) + interval * 60L
            }
            candidates.filter { due(it) <= now }.sortedBy { due(it) }.take(18)
        } else candidates
        val items = mutableListOf<RssEntry>()
        val failed = mutableListOf<String>()
        var requests = 0
        local { saveSources(directory) }
        for (feed in chosen) {
            checkSession(account)
            if (background) local { polled(feed.id, System.currentTimeMillis() / 1000) }
            val page = try {
                remote.fetch(RssQuery(feed = feed.id, limit = 200), directory)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (chosen.size == 1) throw e
                failed.add(feed.title)
                continue
            }
            requests++
            check(page.items.all { it.id.validId() && it.feed == feed.id })
            local { accept(query, page, clockMs(), keepFlags = true) }
            items.addAll(page.items.take((1200 - items.size).coerceAtLeast(0)).map { it.copy(content = null) })
        }
        open()
        val warning =
            if (failed.isNotEmpty()) "已读取 " + (chosen.size - failed.size) + " 个源，" +
                failed.size + " 个失败（" + failed.take(2).joinToString("、") + "）。可选择单源重试。"
            else null
        return ReaderDownloadResult(RssBatch(items, null), warning, requests)
    }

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

    suspend fun refreshBodies(feed: Long): Int = perform {
        network.withLock {
            val directory = remote.directory()
            require(directory.feeds.any { it.id == feed })
            val wanted = state.value.rows.filter { it.entry.feed == feed }.take(100)
                .map { ArticleTarget(it.entry.id, feed) }
            if (wanted.isEmpty()) return@withLock 0
            val ids = wanted.mapTo(hashSetOf()) { it.id }
            val fresh = mutableListOf<RssEntry>()
            if (remote is DirectReader) {
                for (chunk in wanted.chunked(12)) fresh += remote.bodies(chunk)
            } else {
                val used = hashSetOf<String>()
                var cursor: String? = null
                for (page in 1..9) {
                    val result = remote.fetch(RssQuery(feed = feed, cursor = cursor,
                        limit = if (localOnly) 200 else 12), directory)
                    check(result.items.all { it.feed == feed })
                    fresh += result.items.filter { it.id in ids }
                    cursor = result.next?.takeIf { remote.validCursor(it) && used.add(it) } ?: break
                }
            }
            local(true) { fresh.distinctBy { it.id }.count { replaceBody(it) } }
        }
    }

    internal suspend fun downloadResult(
        query: RssQuery,
        pages: Int = 1,
        automatic: ReaderSyncScope? = null,
        beforeRead: ((ReaderShelf) -> Unit)? = null,
    ): ReaderDownloadResult =
        withContext(ReaderSyncDefer()) {
            perform {
                require(query.limit <= 12 && query.category == null && query.search.isBlank())
                require(!(query.unreadOnly && query.starredOnly) && pages in 1..10)
                require(query.cursor == null || remote.validCursor(query.cursor))
                var eligible = false
                val result = network.withLock {
                    beforeRead?.invoke(state.value)
                    val directory = remote.directory()
                    require(query.feed == null || directory.feeds.any { it.id == query.feed })
                    val feeds = directory.feeds.filter { feed ->
                        (query.feed == null || query.feed == feed.id) && automatic?.includes(feed) != false
                    }
                    eligible = feeds.isNotEmpty()
                    if (localOnly) return@withLock downloadDevice(query, directory, feeds, automatic)
                    val budget = pages * query.limit
                    if (automatic == null || (automatic.period == null && feeds.size == directory.feeds.size))
                        return@withLock stream(query, directory, budget)

                    // Periodic reads can share a foreground session. Preserve its inbox and
                    // source cursors even when every subscription is due in the same tick.
                    local { saveSources(directory) }
                    val selected = when {
                        feeds.isEmpty() -> ReaderDownloadResult(RssBatch(emptyList(), null))
                        // Keep a single merged request for a full interval or a Fever account.
                        feeds.size == directory.feeds.size || remote is FeverReader ->
                            stream(query, directory, budget, feeds.mapTo(hashSetOf()) { it.id })
                        else -> selectedStreams(query, directory, feeds, budget)
                    }
                    open()
                    selected
                }
                if (result.warning == null && result.requests > 0 && eligible) {
                    local(publish = true, authoritativeSync = true) {
                        commitSyncedAt(clockMs() / 1000)
                    }
                }
                result
            }
        }

    suspend fun download(query: RssQuery, pages: Int = 1, automatic: ReaderSyncScope? = null): RssBatch =
        downloadResult(query, pages, automatic).batch

    /** Use the same authenticated, single-source path as a manual refresh. Limit
     * the total item budget and rotate older sources first, including failed attempts. */
    private suspend fun selectedStreams(query: RssQuery, directory: RssSnapshot, feeds: List<Feed>,
                                        budget: Int): ReaderDownloadResult {
        val last = local { polls() }
        val chosen = feeds.sortedBy { last[it.id] ?: 0L }.take(minOf(budget, 18))
        val items = mutableListOf<RssEntry>()
        var failures = 0
        var requests = 0
        for ((i, feed) in chosen.withIndex()) {
            local { polled(feed.id, System.currentTimeMillis() / 1000) }
            val quota = budget / chosen.size + if (i < budget % chosen.size) 1 else 0
            try {
                val streamed = stream(query.copy(feed = feed.id), directory, quota, setOf(feed.id))
                requests += streamed.requests
                items += streamed.batch.items
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (chosen.size == 1 || e is android.database.sqlite.SQLiteException) throw e
                failures++
            }
        }
        val warning = if (failures > 0) "有 " + failures + " 个来源读取失败，可选择单源重试。" else null
        return ReaderDownloadResult(RssBatch(items, null), warning, requests)
    }

    private suspend fun stream(query: RssQuery, directory: RssSnapshot, budget: Int,
                               subset: Set<Long>? = null): ReaderDownloadResult {
        val allowed = directory.feeds.mapTo(hashSetOf()) { it.id }
        val cursors = if (subset == null) visited.getOrPut(query.pageKey) { hashSetOf() } else hashSetOf<String>()
        if (query.cursor == null) cursors.clear()
        var cursor = query.cursor
        val items = linkedMapOf<String, RssEntry>()
        var remaining = budget
        var requests = 0
        while (remaining > 0) {
            currentCoroutineContext().ensureActive()
            checkSession(account)
            val q = query.copy(cursor = cursor, limit = minOf(remaining, query.limit))
            val requestedAt = System.currentTimeMillis()
            val result = remote.fetch(q, directory)
            requests++
            check(result.items.size <= q.limit && result.items.all {
                it.id.validId() && it.feed in allowed && (q.feed == null || q.feed == it.feed) &&
                    (!q.unreadOnly || it.unread) && (!q.starredOnly || it.starred)
            })
            check(result.items.distinctBy { it.id }.size == result.items.size)
            val page = if (subset == null) result.items else result.items.filter { it.feed in subset }
            val next = result.next?.takeIf {
                it != cursor && it !in cursors && remote.validCursor(it)
            }
            local(publish = subset == null) {
                if (remaining == budget && subset == null) saveSources(directory)
                accept(q, RssBatch(page, next), clockMs(), rememberPage = subset == null,
                    observedAt = requestedAt)
            }
            cursor?.let { cursors.add(it) }
            for (row in page) items[row.id] = row.copy(content = null)
            remaining -= q.limit
            cursor = next
            if (cursor == null) break
        }
        return ReaderDownloadResult(RssBatch(items.values.toList(), cursor), requests = requests)
    }

    override fun stop() {
        lifetime.cancel()
        pictures.close()
        state.value = ReaderShelf()
    }
}

internal fun ReaderStore.applyReaderChanges(changes: List<RssMutation>, localOnly: Boolean) {
    enqueue(changes)
    if (localOnly) pending(changes.mapTo(hashSetOf()) { it.entryId }).forEach { acknowledge(it) }
}

internal fun ReaderStore.markReadChange(id: String, localOnly: Boolean): RssMutation? {
    if (!article(id).entry.unread) return null
    enqueue(listOf(RssMutation(id, read = true)))
    if (localOnly) pending(setOf(id)).forEach { acknowledge(it) }
    return RssMutation(id, read = false)
}

/** Flip based on the persisted effective state so rapid taps and stale rows cannot repeat a value. */
internal fun ReaderStore.flipChange(id: String, field: Flag, localOnly: Boolean): RssMutation {
    val entry = article(id).entry
    val value = if (field == Flag.Read) entry.unread else !entry.starred
    val change = if (field == Flag.Read) RssMutation(id, read = value)
        else RssMutation(id, starred = value)
    val reverse = if (field == Flag.Read) RssMutation(id, read = !value)
        else RssMutation(id, starred = !value)
    enqueue(listOf(change))
    if (localOnly) pending(setOf(id)).forEach { acknowledge(it) }
    return reverse
}
