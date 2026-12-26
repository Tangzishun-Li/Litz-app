package site.litzs.pulse.ui

import android.app.Application
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicReference
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.RemoteWidget
import site.litzs.pulse.widget.SourceSchedule
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

data class PulseUi(
    val fleetError: String? = null,
    val feedError: String? = null,
    val index: FeedIndex? = null,
    val sending: Boolean = false,
    val submitted: String? = null,
    val fresh: Boolean = false,
    val checking: Boolean = false,
    val receipts: List<FeedReceipt> = emptyList(),
    val fleetReceivedElapsed: Long = 0L,
)

class PulseViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = SettingsRepository(app)
    private val state = MutableStateFlow(PulseUi(index = PulseService.cachedFeeds(app)))
    val ui = state.asStateFlow()
    private val loadingFleet = AtomicReference<QuotaScope?>(null)
    private val feedsLock = Mutex()

    private fun message(e: Exception) = connectionMessage(e)

    private val appContext get() = getApplication<Application>()

    fun useSavedFeeds() {
        val cached = PulseService.cachedFeeds(appContext)
        state.update { old ->
            when {
                old.sending || old.checking -> old
                cached?.account != old.index?.account || old.index?.belongsTo(appContext) == false ->
                    old.copy(index = cached, submitted = null,
                    feedError = null, receipts = emptyList())
                old.index == null || (cached?.syncedAt ?: 0) > old.index.syncedAt -> old.copy(index = cached)
                else -> old
            }
        }
    }

    private fun accept(index: FeedIndex) {
        state.update { old ->
            val switched = old.index?.account != index.account
            old.copy(index = index, feedError = null,
                submitted = if (switched || !index.busy) null else old.submitted,
                receipts = if (switched) emptyList() else old.receipts)
        }
    }

    internal suspend fun followScheduledFeeds() {
        SourceSchedule.updates.collect { (scope, index) ->
            if (scope != SourceSchedule.scope() || !Part.RSS.enabled(appContext)) return@collect
            if (!index.belongsTo(appContext)) return@collect
            if (!state.value.sending && !feedsLock.isLocked) accept(index)
        }
    }

    private suspend fun readIndex(profile: Pairing, ticket: Long): FeedIndex {
        if (!RssRequests.active(appContext, ticket) || repo.current().pairing != profile)
            throw CancellationException("RSS 连接已切换")
        val index = PulseService.feeds(profile, appContext, ticket)
        if (repo.current().pairing != profile || !index.belongsTo(appContext))
            throw CancellationException("RSS 已停用或账号已切换")
        Highlights.rss(appContext, index)
        accept(index)
        if (!RssRequests.active(appContext, ticket)) throw CancellationException("RSS 账号已切换")
        return index
    }

    private suspend fun followJob(profile: Pairing, ticket: Long, initial: FeedIndex): FeedIndex {
        var result = initial
        repeat(40) {
            if (!result.busy || result.feedUnavailable) return result
            // Stop following immediately on disable, even if the module is quickly re-enabled.
            withTimeoutOrNull(2400L) { RssRequests.generation.first { it != ticket } }
            result = readIndex(profile, ticket)
        }
        return result
    }

    fun reloadFeeds(profile: Pairing) {
        if (state.value.checking || state.value.sending) return
        viewModelScope.launch { loadFeeds(profile, follow = true) }
    }

    fun markCached() {
        state.update { it.copy(fresh = false) }
    }

    suspend fun loadNodes(profile: Pairing, manual: Boolean = false) {
        val revision = Part.revision.value
        if (!Part.DEVICES.enabled(appContext)) return
        // Capture the slot before suspension. A late scope lookup cannot evict
        // a request that started under a newer grant while we were waiting.
        val previous = loadingFleet.get()
        val scope = repo.quotaScope()
        if (scope.moduleRevision != revision || scope.pairing != profile || Part.revision.value != revision) return
        if (previous == scope || !loadingFleet.compareAndSet(previous, scope)) return
        fun active() = loadingFleet.get() === scope && Part.DEVICES.enabled(appContext) &&
            Part.revision.value == revision
        try {
            val raw = repo.readFleet(profile, scope, manual = manual, startedRevision = revision)
            if (!active()) return
            val fleet = Fleet.parse(raw)
            val saved = repo.saveFleet(profile, raw, scope, revision, manual = manual)
            if (!active()) return
            when (saved.receiptEffect(fleet.now)) {
                FleetReceiptEffect.RefreshFresh ->
                    state.update {
                        it.copy(
                            fleetError = null,
                            fresh = true,
                            fleetReceivedElapsed = android.os.SystemClock.elapsedRealtime(),
                        )
                    }
                FleetReceiptEffect.ClearFresh ->
                    state.update { it.copy(fleetError = null, fresh = false) }
                FleetReceiptEffect.Keep -> Unit
            }
            if (saved != FleetSaveResult.Rejected)
                RemoteWidget().updateAll(getApplication<Application>())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (active()) state.update { it.copy(fleetError = message(e), fresh = false) }
        } finally {
            loadingFleet.compareAndSet(scope, null)
        }
    }

    suspend fun loadFeeds(profile: Pairing, follow: Boolean = false) {
        if (!feedsLock.tryLock()) return
        val ticket = RssRequests.generation.value
        state.update { it.copy(checking = true) }
        try {
            val index = readIndex(profile, ticket)
            if (follow) followJob(profile, ticket, index)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (RssRequests.active(appContext, ticket))
                state.update { it.copy(feedError = rssMessage(e), submitted = null) }
        } finally {
            state.update { it.copy(checking = false) }
            feedsLock.unlock()
        }
    }

    fun refreshFeeds(profile: Pairing, feed: FeedAction) {
        val current = state.value
        val initial = current.index ?: return
        val actions = initial.commands(feed)
        if (!initial.belongsTo(appContext) || current.sending || current.checking ||
            current.feedError != null || actions.isEmpty() || !feedsLock.tryLock()) return
        val ticket = RssRequests.generation.value
        state.update { it.copy(sending = true, submitted = feed.label, receipts = emptyList()) }
        viewModelScope.launch {
            var index = initial
            val results = mutableListOf<FeedReceipt>()
            try {
                for ((i, action) in actions.withIndex()) {
                    if (!RssRequests.active(appContext, ticket) || repo.current().pairing != profile) break
                    val label = action.label
                    val n = if (actions.size > 1) (i + 1).toString() + "/" + actions.size + "  " else ""
                    state.update { it.copy(submitted = n + label) }
                    val stillFailed = index.feeds.any { it.id.toString() == action.path && it.errors > 0 }
                    if (!index.allows(action) || (feed.path == "selected" && !stillFailed)) {
                        results.add(FeedReceipt(action, "状态已变化，已跳过", FeedResult.SKIPPED))
                        continue
                    }
                    var sent = false
                    try {
                        PulseService.refresh(appContext, profile, index, action, ticket)
                        sent = true
                        state.update { it.copy(submitted = n + label + " · 正在核对结果") }
                        val next = followJob(profile, ticket, readIndex(profile, ticket))
                        val report = next.reportFor(action.path, index.report)
                        results.add(if (report == null) action.outcome(index, next) else {
                            val failed = report.error || report.duplicate || report.failed > 0
                            FeedReceipt(action, reportText(report, withTime = false),
                                if (failed) FeedResult.FAILED else FeedResult.CONFIRMED)
                        })
                        index = next
                        if (next.busy || next.feedUnavailable) break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!RssRequests.active(appContext, ticket)) break
                        val uncertain = e is java.io.IOException && (e !is PulseServiceError || e.transient)
                        val detail = when {
                            sent -> "已提交，核对失败 · " + rssMessage(e)
                            uncertain -> "提交结果未知，请先重新读取状态 · " + rssMessage(e)
                            else -> rssMessage(e)
                        }
                        results.add(FeedReceipt(action, detail, FeedResult.FAILED))
                        if (sent || uncertain) state.update { it.copy(feedError = rssMessage(e)) }
                        // Never replay an ambiguous write or continue a batch on a broken connection.
                        break
                    }
                }
                if (RssRequests.active(appContext, ticket)) {
                    actions.drop(results.size).forEach { results.add(FeedReceipt(it, "本轮未发送", FeedResult.SKIPPED)) }
                    state.update { it.copy(receipts = results.toList()) }
                }
            } finally {
                state.update { it.copy(sending = false, submitted = null) }
                feedsLock.unlock()
            }
        }
    }
}
