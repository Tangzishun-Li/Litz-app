package site.litzs.pulse.widget

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.*
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

internal fun Schedule.constraints(): Constraints = Constraints.Builder()
    .setRequiredNetworkType(if (priority == Priority.SAVER) NetworkType.UNMETERED else NetworkType.CONNECTED)
    .setRequiresBatteryNotLow(priority == Priority.SAVER)
    .build()

internal fun Schedule.canPoll(c: Context): Boolean {
    if (priority != Priority.SAVER) return true
    val meter = c.getSystemService(android.net.ConnectivityManager::class.java)
    val level = c.getSystemService(android.os.BatteryManager::class.java)
        .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    return !meter.isActiveNetworkMetered && level !in 0..15
}

internal data class SourceRule(
    val id: Long, val clock: Schedule, val grab: Boolean, val notify: Boolean, val next: Long,
) {
    val saver get() = clock.priority == Priority.SAVER
    fun encode() = listOf(clock.encode(), grab, notify, next).joinToString("|")

    companion object {
        fun read(id: Long, value: String?): SourceRule? = runCatching {
            require(id in 1..9_999_999_999_999L)
            val fields = value?.split('|') ?: return null
            require(fields.size == 4)
            val clock = Schedule.parse(fields.first()) ?: return null
            val next = fields[3].toLong()
            require(next in 0..253402300799L)
            SourceRule(id, clock, fields[1].toBooleanStrict() && !clock.manual,
                fields[2].toBooleanStrict() && !clock.manual, next)
        }.getOrNull()
    }
}

/** Only a digest of the active endpoint pair, numeric feed IDs, clock and counts live here.
 * Fold all due feeds into one status read per network policy, even with a large subscription list.
 * No API key, subscription address or title is passed to WorkManager. */
internal object SourceSchedule {
    const val CHANNEL = "feed-changes"
    private const val PART = "part-RSS"
    private val network = Mutex()
    // While the RSS page is open, reuse a worker's accepted response without polling or
    // retaining any user's feed list after the collector is gone. The disk cache covers resume.
    private val received = MutableSharedFlow<Pair<String,FeedIndex>>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val updates = received.asSharedFlow()
    fun deliver(expected: String, index: FeedIndex) {
        if (expected.isNotEmpty() && expected == scope()) received.tryEmit(expected to index)
    }
    private fun prefs(c: Context) = c.getSharedPreferences("feed-clocks-v1", 0)
    private fun now() = System.currentTimeMillis() / 1000
    fun scope(routes: ServiceRoutes = ServiceProfile.routes): String {
        if (!routes.ready) return ""
        val value = routes.hub + "\n" + routes.edge
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } + "."
    }
    private fun slot(saver: Boolean) = if (saver) "sources-saver" else "sources-standard"
    fun account(c: Context): String? = prefs(c).getString("owner." + scope(), null)
    private val bindings = MutableStateFlow(0L)
    val bindingRevision = bindings.asStateFlow()

    // Capture the identity when a sheet opens or a worker queues, including the first account bind.
    // The generation rejects old callbacks even if the user has switched from A to B and back to A.
    fun sessionKey(c: Context): String {
        val route = scope()
        val owner = prefs(c).getString("owner." + route, null).orEmpty()
        return route + "|" + owner + "|" + RssRequests.generation.value
    }

    private fun isCurrent(c: Context, expected: String) = Part.RSS.enabled(c) && expected == sessionKey(c)

    // Hold the same lock as account binding and request invalidation through the actual write.
    fun edit(c: Context, expected: String, write: () -> Unit) {
        synchronized(RssRequests) {
            if (isCurrent(c, expected)) write()
        }
    }

    // Keep the existing endpoint prefix for the first known account after upgrade.
    // A second account at the same endpoint must not inherit any per-source authorizations.
    private fun namespace(c: Context): String {
        val route = scope()
        val current = account(c) ?: return route
        return if (current == prefs(c).getString("initial." + route, null)) route else route + current + "."
    }

    fun bind(c: Context, owner: String) = synchronized(RssRequests) { bindAccount(c, owner) }

    @Synchronized private fun bindAccount(c: Context, owner: String) {
        val route = scope()
        require(owner.matches(Regex("[a-f0-9]{64}")))
        val previous = account(c)
        if (route.isEmpty() || previous == owner) return
        val edit = prefs(c).edit().putString("owner." + route, owner)
        if (previous == null) edit.putString("initial." + route, owner)
        edit.apply()
        if (previous != null) {
            RssIntegration.accountChanged(c)
            reconcile(c, replace = true)
            RefreshPlan.changed.update { it + 1 }
        }
        bindings.update { it + 1 }
    }

    // Local encrypted restore points may restore POST authorization only for the
    // verified original account at the original endpoint, never an unknown owner.
    fun backupScope(c: Context): String? {
        val route = scope().takeIf { it.isNotEmpty() } ?: return null
        return account(c)?.let { route + it }
    }

    private fun key(c: Context, id: Long) = namespace(c) + id
    fun find(c: Context, id: Long) = SourceRule.read(id, prefs(c).getString(key(c, id), null))
    fun all(c: Context): List<SourceRule> {
        val prefix = namespace(c).ifBlank { return emptyList() }
        return prefs(c).all.mapNotNull { (k,v) ->
            if (!k.startsWith(prefix)) return@mapNotNull null
            val id = k.removePrefix(prefix).toLongOrNull() ?: return@mapNotNull null
            SourceRule.read(id, v as? String)
        }
    }

    @Synchronized fun save(c: Context, feed: Feed, clock: Schedule?, grab: Boolean, notify: Boolean) {
        if (!ServiceProfile.routes.ready || !Part.RSS.enabled(c) || feed.id !in 1..9_999_999_999_999L) return
        val k = key(c, feed.id)
        val edit = prefs(c).edit().remove(k).remove("seen." + k).remove("noted." + k)
        if (clock != null) {
            val rule = SourceRule(feed.id, clock, !clock.manual && grab, !clock.manual && notify,
                clock.next(now()) ?: 0)
            edit.putString(k, rule.encode())
            if (rule.notify && feed.unread != null) edit.putInt("seen." + k, feed.unread)
        }
        edit.apply()
        c.getSystemService(NotificationManager::class.java).cancel("rss." + k, 17)
        reconcile(c, replace = true)
        RefreshPlan.changed.update { it + 1 }
    }

    @Synchronized fun reconcile(c: Context, replace: Boolean = false, resetDates: Boolean = false) {
        val wm = WorkManager.getInstance(c)
        val active = Part.RSS.enabled(c)
        val time = now()
        val edit = prefs(c).edit()
        val rules = if (!active) emptyList() else all(c).filterNot { it.clock.manual }.map {
            if (resetDates || it.next > time + 8 * 86400L) {
                val revised = it.copy(next = it.clock.next(time) ?: 0)
                edit.putString(key(c, it.id), revised.encode())
                revised
            } else it
        }
        edit.apply()
        for (saver in listOf(false, true)) {
            val name = slot(saver)
            val first = rules.filter { it.saver == saver }.minByOrNull { it.next }
            if (replace || first == null) wm.cancelAllWorkByTag(name)
            if (first == null) continue
            val request = OneTimeWorkRequestBuilder<SourceClockWorker>()
                .addTag(PART).addTag(name)
                .setInputData(workDataOf("scope" to namespace(c), "saver" to saver))
                .setConstraints(first.clock.constraints())
                .setInitialDelay((first.next - time).coerceAtLeast(0), TimeUnit.SECONDS)
                .build()
            wm.enqueueUniqueWork(name + "-" + namespace(c) + first.next, ExistingWorkPolicy.KEEP, request)
        }
    }

    @Synchronized fun take(c: Context, expected: String, saver: Boolean, time: Long): List<SourceRule> {
        if (expected.isBlank() || expected != namespace(c) || !Part.RSS.enabled(c)) return emptyList()
        val rules = all(c).filter { !it.clock.manual && it.saver == saver && it.next <= time }.sortedBy { it.next }
        val edit = prefs(c).edit()
        var writes = 0
        val picked = rules.filter { !it.grab || ++writes <= 8 }
        val ids = picked.map { it.id }.toHashSet()
        for (item in rules) {
            // A large burst is spread out so a single worker never monopolizes the feed server.
            val next = if (item.grab && item.id !in ids) time + 90 else item.clock.next(time) ?: 0
            edit.putString(expected + item.id, item.copy(next = next).encode())
        }
        edit.apply()
        reconcile(c)
        return picked
    }

    fun foregroundSeconds(c: Context, main: Schedule, sources: List<SourceRule>): Int {
        val rules = listOf(main) + sources.map { it.clock }
        return rules.filter { it.periodSeconds > 0 && it.canPoll(c) }.minOfOrNull { it.periodSeconds } ?: 0
    }

    // One explicit full-refresh permission and a separate, per-ID permission. Reads never
    // silently turn into writes. An unavailable or paused feed cannot trigger a POST.
    fun targets(
        index: FeedIndex, full: Boolean, due: List<SourceRule>, excluded: Set<Long> = emptySet(),
    ): List<String> {
        if (index.busy || index.feedUnavailable || index.cached) return emptyList()
        val enabled = index.feeds.filterNot { it.disabled }.map { it.id }.toSet()
        if (full) {
            if (!index.supports("refresh") || enabled.isEmpty()) return emptyList()
            if (excluded.isEmpty()) return listOf("all")
            // Full refresh cannot carry exclusions. Never fall back to "all" on
            // an older gateway or silently include an independent manual source.
            if (!index.supports("single")) return emptyList()
            return enabled.filterNot { it in excluded }.sorted().map { it.toString() }
        }
        if (!index.supports("single")) return emptyList()
        return due.filter { it.grab && !it.clock.manual && it.id in enabled }.map { it.id.toString() }.distinct()
    }

    // Check after acquiring the mutex. A queued worker must never adopt a new account's ticket.
    suspend fun withNetworkSession(c: Context, origin: String, run: suspend (Long) -> Unit) {
        network.withLock {
            val ticket = RssRequests.generation.value
            if (isCurrent(c, origin)) run(ticket)
        }
    }

    suspend fun update(
        c: Context, pair: Pairing, full: Boolean, due: List<SourceRule> = emptyList(),
        origin: String = sessionKey(c),
    ) = withNetworkSession(c, origin) { ticket ->
        val expected = scope()
        val repo = SettingsRepository(c)
        suspend fun connected() = RssRequests.active(c, ticket) && expected == scope() && repo.current().pairing == pair
        if (!connected()) return@withNetworkSession
        var index = PulseService.feeds(pair, c, ticket)
        if (!connected()) return@withNetworkSession
        Highlights.rss(c, index)
        deliver(expected, index)
        val excluded = if (full) all(c).mapTo(mutableSetOf()) { it.id } else emptySet()
        val available = targets(index, full, due, excluded)
        if (available.isEmpty()) return@withNetworkSession
        val split = full && excluded.isNotEmpty()
        val cursor = "rotation." + namespace(c)
        val start = if (split) prefs(c).getInt(cursor, 0).coerceAtLeast(0) % available.size else 0
        // Bound writes like take() and rotate across periods when a server
        // only accepts one ID per request. A busy gateway can stop us early.
        for (offset in 0 until minOf(8, available.size)) {
            if (!connected() || !isCurrent(c, origin) || index.busy || index.feedUnavailable) break
            val position = (start + offset) % available.size
            val target = available[position]
            val id = target.toLongOrNull()
            if (full) {
                if (!RefreshPlan.RSS.rssOption(c, "grab") || RefreshPlan.RSS.clock(c).manual) break
                if (id == null && all(c).isNotEmpty()) break
                if (id != null && find(c, id) != null) continue
            } else if (id == null || find(c, id)?.grab != true) continue
            val action = FeedAction(target, "计划抓取")
            if (!index.allows(action)) continue
            // Advance before the POST so a single permanently failing source
            // cannot starve the rest. Propagate its error to the worker.
            if (split) prefs(c).edit().putInt(cursor, position + 1).apply()
            PulseService.refresh(c, pair, index, action, ticket)
            for (i in 1..6) {
                delay(2400L)
                if (!connected()) return@withNetworkSession
                index = PulseService.feeds(pair, c, ticket)
                if (!index.busy && i >= 2) break
            }
            if (connected()) {
                Highlights.rss(c, index)
                deliver(expected, index)
            }
        }
    }

    fun canNotify(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return false
        val manager = c.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @Synchronized fun observe(c: Context, index: FeedIndex) {
        if (index.feedUnavailable || !index.belongsTo(c) || !ServiceProfile.routes.ready) return
        val rules = all(c).filter { it.notify }
        if (rules.isEmpty()) return
        val entries = index.feeds.associateBy { it.id }
        val prefs = prefs(c)
        val edit = prefs.edit()
        val time = now()
        val prefix = namespace(c)
        for (rule in rules) {
            val item = entries[rule.id]?.takeUnless { it.disabled } ?: continue
            val count = item.unread ?: continue
            val k = prefix + rule.id
            val last = prefs.getInt("seen." + k, -1)
            if (count == last) continue
            edit.putInt("seen." + k, count)
            if (last == -1 || count <= last || !canNotify(c)) continue
            val elapsed = time - prefs.getLong("noted." + k, 0)
            if (elapsed in 0 until (if (rule.clock.live) 60L else 900L)) continue
            try {
                val manager = c.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "订阅未读变化", NotificationManager.IMPORTANCE_DEFAULT))
                val intent = Intent(c, MainActivity::class.java).setAction(Destination.RSS.action)
                val tap = PendingIntent.getActivity(c, 715, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                manager.notify("rss." + k, 17, Notification.Builder(c, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notice).setContentIntent(tap).setAutoCancel(true)
                    .setContentTitle(item.title.take(90)).setContentText("未读增加 " + (count - last) + " 条，当前 " + count + " 条")
                    .setVisibility(Notification.VISIBILITY_PRIVATE).build())
                edit.putLong("noted." + k, time)
            } catch (_: SecurityException) { /* Permission changed after the check. */ }
        }
        edit.apply()
    }

    fun matches(c: Context, expected: String) = expected == namespace(c)
}

class SourceClockWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c,p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (!Part.RSS.enabled(c)) return Result.success()
        val expected = inputData.getString("scope") ?: return Result.failure()
        val origin = SourceSchedule.sessionKey(c)
        val due = SourceSchedule.take(c, expected, inputData.getBoolean("saver", false),
            System.currentTimeMillis() / 1000)
        if (due.isEmpty()) return Result.success()
        return try {
            val pair = SettingsRepository(c).networkPairing() ?: return Result.success()
            if (SourceSchedule.matches(c, expected)) SourceSchedule.update(c, pair, false, due, origin)
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.failure() }
    }
}

class ClockChanged : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        val pending = goAsync()
        val app = c.applicationContext
        kotlin.concurrent.thread(name = "LitzClockChange") {
            try {
                for (plan in RefreshPlan.entries) if (plan.clock(app).fixed) plan.schedule(app, true)
                SourceSchedule.reconcile(app, replace = true, resetDates = true)
                if (Part.TRAFFIC.enabled(app)) kotlinx.coroutines.runBlocking { TrafficAlerts.rearm(app) }
            } finally { pending.finish() }
        }
    }
}
