package site.litzs.pulse.rss

import android.content.Context
import androidx.core.content.edit
import androidx.work.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.RefreshPlan
import site.litzs.pulse.widget.SourceSchedule

internal data class ReaderPlan(
    val minutes: Int = 0, val wifi: Boolean = true, val charging: Boolean = false,
    val notify: Boolean = false, val pages: Int = 3, val onStart: Boolean = false, val archive: Int = 0,
    // Missing means inherit. Zero is a deliberate manual-only exception, even on app open.
    val intervals: Map<Long, Int> = emptyMap(),
) {
    init {
        require(valid(minutes) && pages in 1..10)
        require(intervals.all { (id, interval) -> id > 0 && valid(interval) })
        require(archive in listOf(0, 1, 2, 3, 7, 14, 30))
    }

    val periods: List<Int> = (listOf(minutes) + intervals.values).filter { it > 0 }.distinct().sorted()
    val automatic get() = periods.isNotEmpty()

    fun withInterval(id: Long, interval: Int?) =
        copy(intervals = if (interval == null) intervals - id else intervals + (id to interval))

    fun encoded() = intervals.mapTo(mutableSetOf()) { (id, interval) -> "$id|$interval" }

    override fun toString() = "ReaderPlan(private)"

    companion object {
        const val REMOTE_DEFAULT = 30
        const val MIN = 15
        const val MAX = 365 * 24 * 60
        // These are the exact positive values understood by older releases.
        val presets = listOf(15, 30, 60, 120, 180, 360, 720, 1440)
        fun valid(minutes: Int) = minutes == 0 || minutes in MIN..MAX
        fun decoded(values: Set<String>): Map<Long, Int> = buildMap {
            for (entry in values) {
                val id = entry.substringBefore('|').toLongOrNull() ?: continue
                if (id > 0) put(id, entry.substringAfter('|', "").toIntOrNull()?.takeIf(::valid) ?: 0)
            }
        }
    }
}

/** A null period is the separate opt-in on-open sync. Manual refresh uses no scope. */
internal class ReaderSyncScope(val plan: ReaderPlan, val period: Int? = null) {
    init { require(if (period == null) plan.onStart else period in plan.periods) }

    fun includes(feed: Feed): Boolean {
        if (feed.disabled) return false
        val interval = plan.intervals[feed.id]
        return if (period == null) interval != 0 else (interval ?: plan.minutes) == period
    }
}

// Jobs hold only a random revision and interval. Never enqueue a URL, feed ID, user identity or login.
// This periodic read is separate from the maintenance schedule. It never initiates
// a gateway refresh, retries pending writes, loads a full web page or calls a brief service.
internal object ReaderSchedule {
    private const val NAME = "rss-reader-periodic"
    private const val EXTRA = "rss-reader-cadence"
    internal const val WIDGET_REFRESH_WORK = "rss-reader-widget-refresh"
    private const val MANUAL_REVISION = "manualRevision"
    private const val MANUAL_OWNER = "manualOwner"
    private const val MANUAL_ACTIVE = "manualActive"
    private const val FOLLOWED_MINUTES = "followedMinutes."
    private val planOptions = listOf("period.", "open.", "resume.", "intervals.", "notify.", "wifi.",
        "charging.", "pages.", "days.")
    internal const val WIDGET_REFRESH_TIMEOUT_MS = 420_000L
    /** Test seam: receives the exact WorkRequest delivered to WorkManager and its input Data. */
    @Volatile internal var widgetRefreshObserver: ((WorkRequest, Data) -> Unit)? = null
    private val workers = Mutex()
    private fun prefs(c: Context) = c.getSharedPreferences("rss-reader-clock", 0)
    private var running: Job? = null
    private val accounts = MutableStateFlow(0L)
    val accountsChanged: StateFlow<Long> = accounts.asStateFlow()
    @Volatile var epoch = 0L
        private set

    fun owner(c: Context): String? {
        prefs(c).getString("selected", null)?.let { return it }
        val route = SourceSchedule.scope().ifEmpty { return null }
        return SourceSchedule.account(c)?.let { readerScope("gateway", route, it) }
    }

    fun plan(c: Context, who: String): ReaderPlan {
        val store = prefs(c)
        val legacy = store.getInt("minutes." + who, 0)
        val onOpen = store.getBoolean("open." + who, false)
        val custom = legacy == 0 && !onOpen && store.contains("period." + who)
        val interval = if (custom) store.getInt("period." + who, 0) else legacy
        return ReaderPlan(interval.takeIf { ReaderPlan.valid(it) } ?: 0, store.getBoolean("wifi." + who, true),
            store.getBoolean("charging." + who, false), store.getBoolean("notify." + who, false),
            store.getInt("pages." + who, 3), if (custom) store.getBoolean("resume." + who, false) else onOpen,
            store.getInt("days." + who, 0),
            if (custom) ReaderPlan.decoded(store.getStringSet("intervals." + who, null).orEmpty()) else emptyMap())
    }

    fun onStart(c: Context, who: String): ReaderSyncScope? {
        if (who != owner(c) || !Part.READ_YOU.enabled(c)) return null
        val settings = plan(c, who)
        if (!settings.onStart) return null
        val network = c.getSystemService(android.net.ConnectivityManager::class.java)
        if (network.activeNetwork == null || settings.wifi && network.isActiveNetworkMetered) return null
        if (settings.charging && !c.getSystemService(android.os.BatteryManager::class.java).isCharging) return null
        return ReaderSyncScope(settings)
    }

    fun report(c: Context, who: String) = prefs(c).getString("report." + who, "").orEmpty()

    // Never infer permission to contact feeds from the selected account hash alone.
    // Both login and gateway checks are local and use the same lock as account changes.
    private fun verifiedRemote(c: Context, who: String): Boolean {
        if (who.isBlank() || !Part.READ_YOU.enabled(c) || owner(c) != who) return false
        val accounts = runCatching { ReaderAccounts.load(c) }.getOrNull() ?: return false
        if (accounts.selected != prefs(c).getString("selected", null)) return false
        accounts.login?.let { return it.id == who && it.service != ReaderService.Local }
        val index = PulseService.readerIndex(c) ?: return false
        return readerScope("gateway", index.route ?: return false, index.account ?: return false) == who
    }

    private fun inheritsDefault(c: Context, who: String): Boolean {
        val store = prefs(c)
        if (!store.contains("minutes." + who)) return false
        if (store.contains(FOLLOWED_MINUTES + who)) {
            // A downgrade may have changed the effective default without updating this marker.
            return store.getInt(FOLLOWED_MINUTES + who, -1) == plan(c, who).minutes
        }
        // Older initializePlan wrote ONLY minutes=30 for remote accounts. Even a
        // manually saved 30-minute plan has the extra keys and stays independent.
        return store.getInt("minutes." + who, 0) == ReaderPlan.REMOTE_DEFAULT &&
            planOptions.none { store.contains(it + who) }
    }

    /** Null hides the control for local accounts and unavailable or unverified sessions. */
    fun globalMode(c: Context, who: String): Boolean? = synchronized(RssRequests) {
        if (verifiedRemote(c, who)) inheritsDefault(c, who) else null
    }

    fun followsGlobal(c: Context, who: String): Boolean = globalMode(c, who) == true

    /** Invoked only when saving the phone plan, never on account selection or startup. */
    fun followGlobal(c: Context, minutes: Int, expectedOwner: String?): Boolean = synchronized(RssRequests) {
        val who = expectedOwner ?: return@synchronized false
        if (!ReaderPlan.valid(minutes) || RefreshPlan.globalMinutes(c) != minutes || !followsGlobal(c, who))
            return@synchronized false
        val current = plan(c, who)
        if (current.minutes != minutes) persist(c, who, current.copy(minutes = minutes), follows = true)
        true
    }

    /** A null choice leaves the default alone on source-only and reminder edits. */
    fun save(
        c: Context, who: String, value: ReaderPlan,
        follow: Boolean? = null, expectedAccountRevision: Long? = null,
    ) = synchronized(RssRequests) {
        check(Part.READ_YOU.enabled(c) && owner(c) == who)
        check(expectedAccountRevision == null || expectedAccountRevision == accounts.value)
        val follows = when (follow) {
            true -> {
                check(RefreshPlan.globalMinutes(c) == value.minutes && verifiedRemote(c, who))
                true
            }
            false -> false
            null -> value.minutes == plan(c, who).minutes && inheritsDefault(c, who)
        }
        persist(c, who, value, follows)
    }

    private fun storePlan(c: Context, who: String, value: ReaderPlan, follows: Boolean) {
        // A rollback must not crash the older strict preset parser or activate manual-only
        // sources. A plan old clients cannot represent appears manual on those clients.
        val custom = value.intervals.isNotEmpty() || value.minutes != 0 && value.minutes !in ReaderPlan.presets
        val edit = prefs(c).edit()
        if (follows) edit.putInt(FOLLOWED_MINUTES + who, value.minutes)
        else edit.remove(FOLLOWED_MINUTES + who)
        if (custom) edit.putInt("period." + who, value.minutes).putBoolean("resume." + who, value.onStart)
            .putStringSet("intervals." + who, value.encoded())
        else edit.remove("period." + who).remove("resume." + who).remove("intervals." + who)
        edit.putInt("minutes." + who, if (custom) 0 else value.minutes).putInt("pages." + who, value.pages)
            .putBoolean("open." + who, !custom && value.onStart).putInt("days." + who, value.archive)
            .putBoolean("wifi." + who, value.wifi).putBoolean("charging." + who, value.charging)
            .putBoolean("notify." + who, value.notify).putString("revision", UUID.randomUUID().toString())
            .remove("report." + who).apply()
    }

    private fun persist(c: Context, who: String, value: ReaderPlan, follows: Boolean) {
        storePlan(c, who, value, follows)
        interrupt()
        reconcile(c, true)
        // Refresh only the card header's cadence/manual label without rebuilding its collection.
        ReaderCards.updateSync(c)
    }

    fun changed(c: Context, selected: String?) = synchronized(RssRequests) {
        epoch++
        interrupt()
        ReaderReminders.clear(c)
        prefs(c).edit().putString("selected", selected).putString("revision", UUID.randomUUID().toString())
            .remove(MANUAL_REVISION).remove(MANUAL_OWNER).remove(MANUAL_ACTIVE).apply()
        ReaderCards.resetRefreshThrottle(c)
        WorkManager.getInstance(c).cancelUniqueWork(WIDGET_REFRESH_WORK)
        accounts.value = accounts.value + 1
        ReaderCards.clear(c)
        reconcile(c, true)
    }

    fun gatewayChanged(c: Context) {
        if (prefs(c).getString("selected", null) == null) {
            RssIntegration.stopReading()
            changed(c, null)
        }
    }

    fun interrupt() = synchronized(RssRequests) {
        running?.cancel()
        running = null
    }

    // A saved zero is intentional. Never infer a remote account from a bare account hash:
    // a device-only reader would otherwise start contacting arbitrary sites in the background.
    private fun initializePlan(c: Context, who: String): Boolean {
        val store = prefs(c)
        val global = RefreshPlan.globalMinutes(c)
        if (store.contains("minutes." + who) || store.contains(FOLLOWED_MINUTES + who) ||
            planOptions.any { store.contains(it + who) }) {
            // Returning to a previously inactive account must honour the current
            // phone plan without turning a saved manual choice into a new job.
            if (global == null || !inheritsDefault(c, who)) return false
            val previous = plan(c, who)
            if (previous.minutes == global || !verifiedRemote(c, who)) return false
            storePlan(c, who, previous.copy(minutes = global), follows = true)
            interrupt()
            return true
        }
        val minutes = if (store.getString("selected", null) != null) {
            val login = runCatching { ReaderAccounts.load(c).login }.getOrNull() ?: return false
            if (login.id != who) return false
            if (login.service == ReaderService.Local) 0 else ReaderPlan.REMOTE_DEFAULT
        } else {
            // Verifies the route, account, module and inbox capability together.
            PulseService.readerIndex(c) ?: return false
            ReaderPlan.REMOTE_DEFAULT
        }
        if (minutes > 0 && global != null) {
            // Never silently fall back to automatic reads on an unverified identity.
            if (!verifiedRemote(c, who)) return false
            storePlan(c, who, ReaderPlan(minutes = global), follows = true)
            return true
        }
        store.edit { putInt("minutes." + who, minutes) }
        return minutes > 0
    }

    fun reconcile(c: Context, replace: Boolean = false): Unit = synchronized(RssRequests) {
        val store = prefs(c)
        val manager = WorkManager.getInstance(c)
        val who = if (Part.READ_YOU.enabled(c)) owner(c) else null
        val initialized = who != null && initializePlan(c, who)
        val settings = who?.let { plan(c, it) }
        val previous = store.getString("revision", null)?.takeIf { it.isNotBlank() }
        if (settings == null || !settings.automatic) {
            if (settings == null) {
                store.edit().remove(MANUAL_REVISION).remove(MANUAL_OWNER).remove(MANUAL_ACTIVE).apply()
                ReaderCards.resetRefreshThrottle(c)
                manager.cancelUniqueWork(WIDGET_REFRESH_WORK)
            }
            if (previous != null && settings == null)
                store.edit().putString("revision", UUID.randomUUID().toString()).apply()
            manager.cancelUniqueWork(NAME)
            manager.cancelAllWorkByTag(EXTRA)
            ReaderReminders.clear(c)
            return@synchronized
        }
        if (settings.notify) ReaderReminders.arm(c) else ReaderReminders.clear(c)
        // A restored schedule can lack its transient work revision. Re-arm it once,
        // then KEEP on later launches so opening the app cannot postpone the next tick.
        val migrate = !store.getBoolean("independent", false) || previous == null || initialized
        val revision = if (migrate) UUID.randomUUID().toString() else checkNotNull(previous)
        if (migrate) store.edit().putString("revision", revision).apply()
        val network = if (settings.wifi) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder().setRequiredNetworkType(network)
            .setRequiresCharging(settings.charging).build()
        // Group equal intervals. A 31-minute source must not wait for two 30-minute ticks.
        val reset = replace || migrate
        if (reset) manager.cancelAllWorkByTag(EXTRA)
        settings.periods.forEachIndexed { index, minutes ->
            val work = PeriodicWorkRequestBuilder<ReaderWorker>(minutes.toLong(), TimeUnit.MINUTES)
                .addTag("part-" + Part.READ_YOU.name).setConstraints(constraints)
                .apply { if (index != 0) addTag(EXTRA) }
                .setInitialDelay(minutes.toLong(), TimeUnit.MINUTES)
                .setInputData(workDataOf("revision" to revision, "minutes" to minutes)).build()
            manager.enqueueUniquePeriodicWork(if (index == 0) NAME else "$NAME-$minutes",
                if (reset) ExistingPeriodicWorkPolicy.REPLACE else ExistingPeriodicWorkPolicy.KEEP, work)
        }
        if (migrate) store.edit().putBoolean("independent", true).apply()
    }

    fun increases(before: ReaderShelf, after: ReaderShelf): Int = changes(before, after).size

    internal fun newRows(before: ReaderShelf, after: ReaderShelf): List<ReaderNotice> {
        if (before.directory.fetchedAt == 0L) return emptyList()
        val ids = before.rows.mapTo(hashSetOf()) { it.entry.id }
        val active = after.directory.feeds.filterNot { it.disabled }.mapTo(hashSetOf()) { it.id }
        return after.rows.mapNotNull { row ->
            val rule = after.rules[row.entry.feed]
            if (row.entry.unread && row.entry.id !in ids && row.entry.feed in active &&
                rule?.notify == true && rule.priority != ReaderPriority.Off)
                ReaderNotice(row.entry.id, row.entry.feed, row.source, rule, row.entry.published) else null
        }
    }

    private fun changes(before: ReaderShelf, after: ReaderShelf): List<ReaderPriority> =
        newRows(before, after).map { it.rule.priority }

    suspend fun run(c: Context, revision: String, period: Int? = null) {
        workers.withLock {
            // Cancelling a tick on plan changes must not stop the foreground reader or its caller.
            coroutineScope { launch { runPeriod(c, revision, period) } }
        }
    }

    /** Explicit widget refresh reuses the same verified session/download path and lock.
     * It never schedules work or changes the user's periodic/manual plan. */
    suspend fun refreshNow(c: Context): String = workers.withLock { refreshLocked(c.applicationContext) }

    /**
     * Queue one controlled background refresh instead of keeping the widget broadcast open.
     * Only a random revision is placed in WorkManager; the account binding stays local,
     * and account changes or disabling the module invalidate it before any sync begins.
     */
    internal fun requestWidgetRefresh(c: Context, timeoutMs: Long? = null): Boolean = synchronized(RssRequests) {
        val app = c.applicationContext
        if (!Part.READ_YOU.enabled(app)) return@synchronized false
        val who = owner(app) ?: return@synchronized false
        val store = prefs(app)
        val activeRevision = store.getString(MANUAL_REVISION, null)
        val active = store.getBoolean(MANUAL_ACTIVE, false) &&
            !activeRevision.isNullOrBlank() && store.getString(MANUAL_OWNER, null) == who
        val revision: String
        val policy: ExistingWorkPolicy
        if (active) {
            revision = activeRevision!!
            policy = ExistingWorkPolicy.KEEP
        } else {
            revision = UUID.randomUUID().toString()
            store.edit()
                .putString(MANUAL_REVISION, revision)
                .putString(MANUAL_OWNER, who)
                .putBoolean(MANUAL_ACTIVE, true)
                .apply()
            policy = ExistingWorkPolicy.APPEND_OR_REPLACE
        }
        val input = if (timeoutMs != null && timeoutMs > 0L) {
            workDataOf("revision" to revision, "timeoutMs" to timeoutMs)
        } else {
            workDataOf("revision" to revision)
        }
        val request = OneTimeWorkRequestBuilder<ReaderWidgetRefreshWorker>()
            .setInputData(input)
            .addTag("part-" + Part.READ_YOU.name)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            WIDGET_REFRESH_WORK,
            policy,
            request,
        )
        widgetRefreshObserver?.invoke(request, input)
        true
    }

    internal fun manualRefreshSucceeded(result: String): Boolean =
        Regex("手动刷新完成 · \\d+ 篇").matches(result)

    private fun widgetRefreshCurrent(c: Context, revision: String): Boolean {
        if (!Part.READ_YOU.enabled(c)) return false
        val store = prefs(c)
        if (!store.getBoolean(MANUAL_ACTIVE, false)) return false
        val who = owner(c) ?: return false
        return store.getString(MANUAL_REVISION, null) == revision &&
            store.getString(MANUAL_OWNER, null) == who
    }

    internal suspend fun runWidgetRefresh(
        c: Context,
        revision: String,
        timeoutMs: Long = WIDGET_REFRESH_TIMEOUT_MS,
    ): String = workers.withLock {
        val app = c.applicationContext
        if (!widgetRefreshCurrent(app, revision)) return@withLock ""
        owner(app) ?: return@withLock ""
        val result = refreshLocked(app, timeoutMs)
        if (result.isNotEmpty() && !widgetRefreshCurrent(app, revision)) return@withLock ""
        result
    }

    internal fun finishWidgetRefresh(c: Context, revision: String) = synchronized(RssRequests) {
        val store = prefs(c)
        if (store.getString(MANUAL_REVISION, null) == revision) {
            store.edit().remove(MANUAL_REVISION).remove(MANUAL_OWNER).remove(MANUAL_ACTIVE).apply()
        }
    }

    private suspend fun refreshLocked(app: Context, timeoutMs: Long = WIDGET_REFRESH_TIMEOUT_MS): String {
        val who = owner(app) ?: return ""
        if (!Part.READ_YOU.enabled(app)) return ""
        val ticket = RssRequests.reading.generation.value
        if (!RssRequests.reading.active(app, ticket)) return ""
        val settings = plan(app, who)
        val live = RssIntegration.installed(app)
        if (live != null) {
            val session = live as? ReaderSession ?: return ""
            if (session.account != who) return ""
            var previousPersisted = 0L
            var captured = false
            val tracker = ReaderSyncWriteTracker()
            return try {
                previousPersisted = session.persistedSyncTime()
                session.open()
                captured = true
                val downloaded = withTimeoutOrNull(timeoutMs) {
                    withContext(tracker) {
                        session.downloadResult(RssQuery(limit = 12), settings.pages, null)
                    }
                }
                when {
                    downloaded == null -> {
                        restorePersistedSync(session, previousPersisted, tracker)
                        "手动刷新超时"
                    }
                    downloaded.warning != null -> {
                        restorePersistedSync(session, previousPersisted, tracker)
                        "部分来源读取失败"
                    }
                    else -> "手动刷新完成 · " + downloaded.batch.items.size + " 篇"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (captured) restorePersistedSync(session, previousPersisted, tracker)
                "手动刷新失败"
            }
        }
        var session: ReaderSession? = null
        var previousPersisted = 0L
        var captured = false
        val tracker = ReaderSyncWriteTracker()
        return try {
            val login = ReaderAccounts.load(app).login
            val remote = if (login != null) DirectReader.open(app, login, ticket) else {
                val pair = SettingsRepository(app).networkPairing() ?: return ""
                val index = PulseService.readerIndex(app) ?: return ""
                GatewayReader(app, pair, index)
            }
            if (remote.account != who) return ""
            val reader = ReaderSession(app, remote).also { session = it }
            previousPersisted = reader.persistedSyncTime()
            reader.open()
            captured = true
            val downloaded = withTimeoutOrNull(timeoutMs) {
                withContext(tracker) {
                    reader.downloadResult(RssQuery(limit = 12), settings.pages, null)
                }
            }
            when {
                downloaded == null -> {
                    restorePersistedSync(reader, previousPersisted, tracker)
                    "手动刷新超时"
                }
                downloaded.warning != null -> {
                    restorePersistedSync(reader, previousPersisted, tracker)
                    "部分来源读取失败"
                }
                else -> "手动刷新完成 · " + downloaded.batch.items.size + " 篇"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (captured) session?.let { restorePersistedSync(it, previousPersisted, tracker) }
            "手动刷新失败"
        } finally {
            session?.stop()
        }
    }

    private suspend fun restorePersistedSync(
        session: ReaderSession,
        previous: Long,
        tracker: ReaderSyncWriteTracker,
    ) {
        val (owner, generation, preserved) = tracker.snapshot()
        try {
            session.restorePersistedSyncTime(previous, owner, generation, preserved)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort: keep the failed refresh result even if rollback fails.
        }
    }

    private suspend fun runPeriod(c: Context, revision: String, period: Int?) {
        val who = owner(c) ?: return
        val ticket = RssRequests.reading.generation.value
        val settings = plan(c, who)
        val minutes = period ?: settings.minutes // legacy work requests have no explicit period
        val attached = RssIntegration.installed(c)
        val live = attached as? ReaderSession
        if (attached != null && live?.account != who) return
        fun current() = RssRequests.reading.active(c, ticket) && minutes in settings.periods &&
            prefs(c).getString("revision", null) == revision && who == owner(c) && RssIntegration.installed(c) === attached
        val job = currentCoroutineContext().job
        synchronized(RssRequests) {
            if (!current() || running != null) return
            running = job
        }
        var owned: ReaderSession? = null
        var result = ""
        try {
            // An activity left on the reading tab can remain installed for hours while
            // the phone is locked. Borrow its serialized session instead of dropping every tick.
            val reader = live ?: run {
                val login = ReaderAccounts.load(c).login
                val remote = if (login != null) DirectReader.open(c, login, ticket) else {
                    val pair = SettingsRepository(c).networkPairing() ?: throw PulseServiceError("请检查设备绑定")
                    val index = PulseService.readerIndex(c)
                        ?: throw PulseServiceError("请先重新读取订阅状态")
                    GatewayReader(c, pair, index)
                }
                if (remote.account != who) return
                synchronized(RssRequests) {
                    if (!current() || running !== job) return
                    ReaderSession(c, remote).also { owned = it }
                }
            }
            reader.open()
            val scope = ReaderSyncScope(settings, minutes)
            var previous = reader.shelf.value
            val downloaded = withTimeoutOrNull(420_000L) {
                reader.downloadResult(RssQuery(limit = 12), settings.pages, scope,
                    beforeRead = { previous = it })
            }
            synchronized(RssRequests) {
                if (!current() || running !== job || !job.isActive) return
                val after = reader.shelf.value
                if (settings.notify) {
                    val eligible = after.directory.feeds.filter(scope::includes).mapTo(hashSetOf()) { it.id }
                    ReaderReminders.accept(c, who, newRows(previous, after).filter { it.feed in eligible })
                    if (previous.directory.fetchedAt == 0L && after.directory.fetchedAt > 0L) {
                        val existingUnread = after.rows.count { row ->
                            val rule = after.rules[row.entry.feed]
                            row.entry.feed in eligible && row.entry.unread &&
                                rule?.notify == true && rule.priority != ReaderPriority.Off
                        }
                        ReaderReminders.firstSyncBaseline(c, who, existingUnread, after.directory.fetchedAt)
                    }
                }
                result = when {
                    downloaded == null -> "本次超时，已完成的来源保留"
                    downloaded.warning != null -> "部分来源读取失败，请在最新文章重试"
                    else -> "同步完成 · " + downloaded.batch.items.size + " 篇"
                }
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (e: Exception) {
            result = when (e) {
                is java.net.UnknownHostException -> "无法连接来源，请检查网络"
                is java.net.SocketTimeoutException -> "连接超时，稍后会按计划重试"
                is android.database.sqlite.SQLiteException -> "本机文章库不可用，请检查存储"
                is PulseServiceError -> "来源或账号暂时不可用，请在前台重试"
                else -> "未能同步，请在最新文章手动重试"
            }
        } finally {
            synchronized(RssRequests) {
                if (current() && result.isNotBlank() && running === job && job.isActive) {
                    prefs(c).edit().putString("report." + who,
                        (System.currentTimeMillis() / 1000).toString() + "|" + result).apply()
                }
                if (running === job) running = null
                owned?.stop()
            }
        }
    }
}

class ReaderWorker(c: Context, params: WorkerParameters) : CoroutineWorker(c, params) {
    override suspend fun doWork(): Result {
        val revision = inputData.getString("revision") ?: return Result.failure()
        val minutes = inputData.getInt("minutes", 0).takeIf { it > 0 }
        withContext(Dispatchers.IO) { ReaderSchedule.run(applicationContext, revision, minutes) }
        return Result.success()
    }
}

/** Runs one queued widget refresh with WorkManager cancellation/backoff semantics. */
class ReaderWidgetRefreshWorker(c: Context, params: WorkerParameters) : CoroutineWorker(c, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val revision = inputData.getString("revision") ?: return Result.failure()
        return try {
            val timeoutMs = inputData.getLong("timeoutMs", ReaderSchedule.WIDGET_REFRESH_TIMEOUT_MS)
                .takeIf { it > 0L } ?: ReaderSchedule.WIDGET_REFRESH_TIMEOUT_MS
            val result = withContext(Dispatchers.IO) {
                ReaderSchedule.runWidgetRefresh(app, revision, timeoutMs)
            }
            if (ReaderSchedule.manualRefreshSucceeded(result)) Result.success() else Result.failure()
        } finally {
            ReaderSchedule.finishWidgetRefresh(app, revision)
            runCatching { ReaderCards.redraw(app) }
        }
    }
}
