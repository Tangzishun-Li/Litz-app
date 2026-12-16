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
internal class ReaderSession(
    context: Context, private val remote: ReaderRemote, private val resources: okhttp3.Call.Factory? = null,
) : RssReaderPort {
    val account = remote.account
    val writable get() = remote.writable
    val localOnly get() = remote.localOnly
    val canListSources get() = remote is ReaderSubscriptions
    val editable get() = (remote as? ReaderSubscriptions)?.editable == true
    val gateway get() = remote is GatewayReader
    val hasCompanion get() = (remote as? DirectReader)?.companionApi != null
    suspend fun <T> assistant(action: suspend ReaderCompanion.() -> T): T = perform {
        val api = checkNotNull((remote as? DirectReader)?.companionApi)
        network.withLock { checkSession(account); api.action() }
    }
    var warning: String? = null
        private set
    private val c = context.applicationContext
    private val ticket = RssRequests.reading.generation.value
    private val epoch = ReaderSchedule.epoch
    private val file = readerDatabase(c, account)
    private val pictures = ReaderImageCache(c.cacheDir, account)
    private val lifetime = Job()
    private val disk = Mutex()
    private val network = Mutex()
    private val state = MutableStateFlow(ReaderShelf())
    val shelf = state.asStateFlow()
    private val visited = mutableMapOf<String, MutableSet<String>>()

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

    private suspend fun <T> local(publish: Boolean = false, block: ReaderStore.() -> T): T = perform {
        disk.withLock {
            checkSession(account)
            val job = currentCoroutineContext().job
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.beginTransaction()
                try {
                    val store = ReaderStore(db, account, gateway)
                    val result = store.block()
                    val next = if (publish) store.shelf(System.currentTimeMillis()) else null
                    synchronized(RssRequests) {
                        job.ensureActive()
                        checkSession(account)
                        db.setTransactionSuccessful()
                        db.endTransaction()
                        if (next != null) {
                            state.value = next
                            ReaderCards.publish(c, account, next)
                        }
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
    suspend fun openArticle(id: String) = local { this.openArticle(id) }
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
        local(true) {
            enqueue(changes)
            if (localOnly) pending(changes.mapTo(hashSetOf()) { it.entryId }).forEach { acknowledge(it) }
        }
        return changes.mapTo(linkedSetOf()) { it.entryId }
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

    suspend fun image(url: String, edge: Int, automatic: Boolean) = perform {
        val target = GatewayImages.image(url, gateway) ?: throw PulseServiceError("图片地址无效")
        val job = currentCoroutineContext().job
        fun checkImage() {
            job.ensureActive()
            checkSession(account)
            val style = state.value.style
            if (!style.showImage || automatic && !style.autoImages) throw CancellationException("自动图片已关闭")
        }
        checkImage()
        pictures.get(target, edge, automatic, {
            checkImage()
            if (GatewayImages.id(target) != null) {
                check(remote is GatewayReader)
                remote.image(target, ::checkImage)
            } else RssRequests.articleResource(c, ticket, target, true, resources)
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

    private suspend fun downloadDevice(query: RssQuery, directory: RssSnapshot, background: Boolean): RssBatch {
        val candidates = directory.feeds.filter { query.feed == null || query.feed == it.id }
        if (candidates.isEmpty()) throw PulseServiceError("请先添加或导入订阅")
        val chosen = if (background) {
            val last = local { polls() }
            val rules = state.value.rules
            val now = System.currentTimeMillis() / 1000
            fun due(feed: Feed): Long {
                val priority = rules[feed.id]?.priority
                val interval = priority?.minutes ?: 0
                return last.getOrDefault(feed.id, 0L).coerceAtMost(now) + interval * 60L
            }
            candidates.filter { due(it) <= now }.sortedBy { due(it) }.take(18)
        } else candidates
        val items = mutableListOf<RssEntry>()
        val failed = mutableListOf<String>()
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
            check(page.items.all { it.id.validId() && it.feed == feed.id })
            local { accept(query, page, System.currentTimeMillis(), keepFlags = true) }
            items.addAll(page.items.take((1200 - items.size).coerceAtLeast(0)).map { it.copy(content = null) })
        }
        open()
        if (failed.isNotEmpty()) warning = "已读取 " + (chosen.size - failed.size) + " 个源，" +
            failed.size + " 个失败（" + failed.take(2).joinToString("、") + "）。可选择单源重试。"
        return RssBatch(items, null)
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

    suspend fun download(query: RssQuery, pages: Int = 1, background: Boolean = false): RssBatch = perform {
        require(query.limit <= 12 && query.category == null && query.search.isBlank())
        require(!(query.unreadOnly && query.starredOnly) && pages in 1..10)
        require(query.cursor == null || remote.validCursor(query.cursor))
        network.withLock {
            warning = null
            val directory = remote.directory()
            val allowed = directory.feeds.mapTo(hashSetOf()) { it.id }
            require(query.feed == null || query.feed in allowed)
            if (localOnly) return@withLock downloadDevice(query, directory, background)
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
                        (localOnly || (!q.unreadOnly || it.unread) && (!q.starredOnly || it.starred))
                })
                val page = result.items.distinctBy { it.id }
                check(page.size == result.items.size)
                val next = result.next?.takeIf {
                    it != cursor && it !in cursors && remote.validCursor(it)
                }
                local(true) {
                    if (i == 0) saveSources(directory)
                    accept(q, RssBatch(page, next), System.currentTimeMillis(), localOnly)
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
        pictures.close()
        state.value = ReaderShelf()
    }
}
