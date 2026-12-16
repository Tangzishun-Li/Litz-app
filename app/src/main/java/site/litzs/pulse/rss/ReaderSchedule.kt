package site.litzs.pulse.rss

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.SourceSchedule

internal data class ReaderPlan(
    val minutes: Int = 0, val wifi: Boolean = true, val charging: Boolean = false,
    val notify: Boolean = false, val pages: Int = 3, val onStart: Boolean = false, val archive: Int = 0,
) {
    init {
        require(minutes in listOf(0, 15, 30, 60, 120, 180, 360, 720, 1440) && pages in 1..10)
        require(archive in listOf(0, 1, 2, 3, 7, 14, 30))
    }
}

// The job holds only a random revision. Never enqueue a URL, a user identity or a login.
// This periodic read is separate from the maintenance schedule. It never initiates
// a gateway refresh, retries pending writes, loads a full web page or calls a brief service.
internal object ReaderSchedule {
    private const val NAME = "rss-reader-periodic"
    private const val NOTICE = 2718
    private fun prefs(c: Context) = c.getSharedPreferences("rss-reader-clock", 0)
    private var running: ReaderSession? = null
    @Volatile var epoch = 0L
        private set

    fun owner(c: Context): String? {
        prefs(c).getString("selected", null)?.let { return it }
        val route = SourceSchedule.scope().ifEmpty { return null }
        return SourceSchedule.account(c)?.let { readerScope("gateway", route, it) }
    }

    fun plan(c: Context, who: String): ReaderPlan {
        val store = prefs(c)
        return ReaderPlan(store.getInt("minutes." + who, 0), store.getBoolean("wifi." + who, true),
            store.getBoolean("charging." + who, false), store.getBoolean("notify." + who, false),
            store.getInt("pages." + who, 3), store.getBoolean("open." + who, false), store.getInt("days." + who, 0))
    }

    fun onStart(c: Context, who: String): Int {
        if (who != owner(c) || !Part.READ_YOU.enabled(c)) return 0
        val settings = plan(c, who)
        if (!settings.onStart) return 0
        val network = c.getSystemService(android.net.ConnectivityManager::class.java)
        if (network.activeNetwork == null || settings.wifi && network.isActiveNetworkMetered) return 0
        if (settings.charging && !c.getSystemService(android.os.BatteryManager::class.java).isCharging) return 0
        return settings.pages
    }

    fun report(c: Context, who: String) = prefs(c).getString("report." + who, "").orEmpty()

    fun save(c: Context, who: String, value: ReaderPlan) = synchronized(RssRequests) {
        check(Part.READ_YOU.enabled(c) && owner(c) == who)
        prefs(c).edit().putInt("minutes." + who, value.minutes).putInt("pages." + who, value.pages)
            .putBoolean("open." + who, value.onStart).putInt("days." + who, value.archive)
            .putBoolean("wifi." + who, value.wifi).putBoolean("charging." + who, value.charging)
            .putBoolean("notify." + who, value.notify).putString("revision", UUID.randomUUID().toString())
            .remove("report." + who).apply()
        interrupt()
        if (value.minutes == 0 || !value.notify)
            c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        reconcile(c, true)
    }

    fun changed(c: Context, selected: String?) = synchronized(RssRequests) {
        epoch++
        interrupt()
        c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        prefs(c).edit().putString("selected", selected).putString("revision", UUID.randomUUID().toString()).apply()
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
        if (settings == null || settings.minutes == 0 || previous == null) {
            if (previous != null && settings == null)
                store.edit().putString("revision", UUID.randomUUID().toString()).apply()
            manager.cancelUniqueWork(NAME)
            c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
            return@synchronized
        }
        // Replace the legacy part-RSS work once, without creating a plan or changing constraints.
        val migrate = !store.getBoolean("independent", false)
        val revision = if (migrate) UUID.randomUUID().toString() else previous
        if (migrate) store.edit().putString("revision", revision).apply()
        val network = if (settings.wifi) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder().setRequiredNetworkType(network)
            .setRequiresCharging(settings.charging).build()
        val work = PeriodicWorkRequestBuilder<ReaderWorker>(settings.minutes.toLong(), TimeUnit.MINUTES)
            .addTag("part-" + Part.READ_YOU.name).setConstraints(constraints)
            .setInitialDelay(settings.minutes.toLong(), TimeUnit.MINUTES)
            .setInputData(workDataOf("revision" to revision)).build()
        manager.enqueueUniquePeriodicWork(NAME,
            if (replace || migrate) ExistingPeriodicWorkPolicy.REPLACE else ExistingPeriodicWorkPolicy.KEEP, work)
        if (migrate) store.edit().putBoolean("independent", true).apply()
    }

    fun increases(before: ReaderShelf, after: ReaderShelf): Int = changes(before, after).size

    private fun changes(before: ReaderShelf, after: ReaderShelf): List<ReaderPriority> {
        if (before.directory.fetchedAt == 0L) return emptyList()
        val ids = before.rows.mapTo(hashSetOf()) { it.entry.id }
        val active = after.directory.feeds.filterNot { it.disabled }.mapTo(hashSetOf()) { it.id }
        return after.rows.mapNotNull { row ->
            val rule = after.rules[row.entry.feed]
            if (row.entry.unread && row.entry.id !in ids && row.entry.feed in active &&
                rule?.notify == true && rule.priority != ReaderPriority.Off) rule.priority else null
        }
    }

    private fun announce(c: Context, changes: List<ReaderPriority>) {
        val top = changes.minByOrNull { it.ordinal } ?: return
        if (!SourceSchedule.canNotify(c)) return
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
            manager.notify(NOTICE, Notification.Builder(c, channel).setSmallIcon(R.drawable.ic_notice)
                .setContentTitle("最新文章").setContentText("关注的来源新增 " + changes.size + " 篇未读文章")
                .setContentIntent(ReaderCards.open(c)).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true).build())
        } catch (_: SecurityException) { /* Notification permission may have changed. */ }
    }

    suspend fun run(c: Context, revision: String) {
        val who = owner(c) ?: return
        val ticket = RssRequests.reading.generation.value
        val settings = plan(c, who)
        fun current() = RssRequests.reading.active(c, ticket) && settings.minutes > 0 &&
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
                reader.download(RssQuery(limit = 12), settings.pages, background = true)
            }
            synchronized(RssRequests) {
                if (!current() || running !== reader) return
                val after = reader.shelf.value
                if (settings.notify) announce(c, changes(previous, after))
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
        withContext(Dispatchers.IO) { ReaderSchedule.run(applicationContext, revision) }
        return Result.success()
    }
}
