package site.litzs.pulse.rss

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.R
import site.litzs.pulse.data.*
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
    private const val NOTICE = 2718
    private val workers = Mutex()
    private fun prefs(c: Context) = c.getSharedPreferences("rss-reader-clock", 0)
    private var running: ReaderSession? = null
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

    fun save(c: Context, who: String, value: ReaderPlan) = synchronized(RssRequests) {
        check(Part.READ_YOU.enabled(c) && owner(c) == who)
        // A rollback must not crash the older strict preset parser or activate manual-only
        // sources. A plan old clients cannot represent appears manual on those clients.
        val custom = value.intervals.isNotEmpty() || value.minutes != 0 && value.minutes !in ReaderPlan.presets
        val edit = prefs(c).edit()
        if (custom) edit.putInt("period." + who, value.minutes).putBoolean("resume." + who, value.onStart)
            .putStringSet("intervals." + who, value.encoded())
        else edit.remove("period." + who).remove("resume." + who).remove("intervals." + who)
        edit.putInt("minutes." + who, if (custom) 0 else value.minutes).putInt("pages." + who, value.pages)
            .putBoolean("open." + who, !custom && value.onStart).putInt("days." + who, value.archive)
            .putBoolean("wifi." + who, value.wifi).putBoolean("charging." + who, value.charging)
            .putBoolean("notify." + who, value.notify).putString("revision", UUID.randomUUID().toString())
            .remove("report." + who).apply()
        interrupt()
        if (!value.automatic || !value.notify) {
            c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
            BriefNotices.clear(c)
        }
        reconcile(c, true)
    }

    fun changed(c: Context, selected: String?) = synchronized(RssRequests) {
        epoch++
        interrupt()
        c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        BriefNotices.clear(c)
        prefs(c).edit().putString("selected", selected).putString("revision", UUID.randomUUID().toString()).apply()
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
        running?.stop()
        running = null
    }

    fun reconcile(c: Context, replace: Boolean = false): Unit = synchronized(RssRequests) {
        val store = prefs(c)
        val manager = WorkManager.getInstance(c)
        val settings = if (Part.READ_YOU.enabled(c)) owner(c)?.let { plan(c, it) } else null
        val previous = store.getString("revision", null)
        if (settings == null || !settings.automatic || previous == null) {
            if (previous != null && settings == null)
                store.edit().putString("revision", UUID.randomUUID().toString()).apply()
            manager.cancelUniqueWork(NAME)
            manager.cancelAllWorkByTag(EXTRA)
            c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
            BriefNotices.clear(c)
            return@synchronized
        }
        // Replace the legacy part-RSS work once, without creating a plan or changing constraints.
        val migrate = !store.getBoolean("independent", false)
        val revision = if (migrate) UUID.randomUUID().toString() else previous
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

    private data class ReaderIncrease(val priority: ReaderPriority, val row: Story)

    private fun newRows(before: ReaderShelf, after: ReaderShelf): List<ReaderIncrease> {
        if (before.directory.fetchedAt == 0L) return emptyList()
        val ids = before.rows.mapTo(hashSetOf()) { it.entry.id }
        val active = after.directory.feeds.filterNot { it.disabled }.mapTo(hashSetOf()) { it.id }
        return after.rows.mapNotNull { row ->
            val rule = after.rules[row.entry.feed]
            if (row.entry.unread && row.entry.id !in ids && row.entry.feed in active &&
                rule?.notify == true && rule.priority != ReaderPriority.Off) ReaderIncrease(rule.priority, row) else null
        }
    }

    private fun changes(before: ReaderShelf, after: ReaderShelf): List<ReaderPriority> =
        newRows(before, after).map { it.priority }

    private fun announce(c: Context, additions: List<ReaderIncrease>) {
        val top = additions.minByOrNull { it.priority.ordinal }?.priority ?: return
        if (top == ReaderPriority.Off || !SourceSchedule.canNotify(c)) {
            BriefNotices.clear(c)
            return
        }
        try {
            val manager = c.getSystemService(NotificationManager::class.java)
            val channel = "rss-reader-" + top.code
            val importance = when (top) {
                ReaderPriority.Urgent -> NotificationManager.IMPORTANCE_HIGH
                ReaderPriority.Normal -> NotificationManager.IMPORTANCE_DEFAULT
                ReaderPriority.Quiet -> NotificationManager.IMPORTANCE_LOW
                ReaderPriority.Off -> return
            }
            manager.createNotificationChannel(NotificationChannel(channel, "阅读 · " + top.label, importance))
            val now = System.currentTimeMillis()
            val account = ReaderSchedule.owner(c)
            val direct = if (account != null) additions.firstNotNullOfOrNull { increase ->
                if (!BriefSource.isBriefFeed(increase.row.source)) null
                else BriefNotices.directIntent(c, account, increase.row.entry.feed, increase.row.entry.id, now)
            } else null
            val contentIntent = direct ?: run {
                BriefNotices.clear(c)
                ReaderCards.open(c)
            }
            manager.notify(NOTICE, Notification.Builder(c, channel).setSmallIcon(R.drawable.ic_notice)
                .setContentTitle("最新文章").setContentText("关注的来源新增 " + additions.size + " 篇未读文章")
                .setContentIntent(contentIntent).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true).build())
        } catch (_: SecurityException) {
            /* Notification permission may have changed; never keep an undelivered token. */
            BriefNotices.clear(c)
        }
    }

    suspend fun run(c: Context, revision: String, period: Int? = null) {
        workers.withLock { runPeriod(c, revision, period) }
    }

    private suspend fun runPeriod(c: Context, revision: String, period: Int?) {
        val who = owner(c) ?: return
        val ticket = RssRequests.reading.generation.value
        val settings = plan(c, who)
        val minutes = period ?: settings.minutes // legacy work requests have no explicit period
        fun current() = RssRequests.reading.active(c, ticket) && minutes in settings.periods &&
            prefs(c).getString("revision", null) == revision && who == owner(c) && RssIntegration.installed(c) == null
        if (!current()) return
        var session: ReaderSession? = null
        var result = ""
        try {
            val login = ReaderAccounts.load(c).login
            val remote = if (login != null) DirectReader.open(c, login, ticket) else {
                val pair = SettingsRepository(c).networkPairing() ?: throw PulseServiceError("请检查设备绑定")
                val index = PulseService.readerIndex(c)
                    ?: throw PulseServiceError("请先重新读取订阅状态")
                GatewayReader(c, pair, index)
            }
            if (remote.account != who) return
            val reader = synchronized(RssRequests) {
                if (!current() || running != null) return
                ReaderSession(c, remote).also { session = it; running = it }
            }
            reader.open()
            val previous = reader.shelf.value
            val page = withTimeoutOrNull(420_000L) {
                reader.download(RssQuery(limit = 12), settings.pages, ReaderSyncScope(settings, minutes))
            }
            synchronized(RssRequests) {
                if (!current() || running !== reader) return
                val after = reader.shelf.value
                if (settings.notify) announce(c, newRows(previous, after))
                result = when {
                    page == null -> "本次超时，已完成的来源保留"
                    reader.warning != null -> "部分来源读取失败，请在最新文章重试"
                    else -> "同步完成 · " + page.items.size + " 篇"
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
                if (current() && result.isNotBlank() && running === session) {
                    prefs(c).edit().putString("report." + who,
                        (System.currentTimeMillis() / 1000).toString() + "|" + result).apply()
                }
                if (running === session) running = null
                session?.stop()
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
