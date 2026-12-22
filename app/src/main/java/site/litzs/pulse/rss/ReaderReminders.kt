package site.litzs.pulse.rss

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.PowerManager
import androidx.work.*
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests

/** One pending alarm for all subscriptions. Only already-synced items can enter the queue.
 * The clock stores local times and account-bound digests, never articles, feeds or login data. */
internal object ReaderReminders {
    private const val NAME = "rss-due-reminders"
    private const val ITEMS = "due"
    private fun prefs(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun alarm(c: Context) = PendingIntent.getBroadcast(c, 3372,
        Intent(c, ReaderAlarm::class.java).setAction(NAME), PendingIntent.FLAG_IMMUTABLE)
    private fun entries(c: Context): Map<String, LocalDateTime> = buildMap {
        for (s in prefs(c).getStringSet(ITEMS, null).orEmpty()) {
            if (s.indexOf('|') != 64) continue
            val due = runCatching { LocalDateTime.parse(s.substring(65)) }.getOrNull() ?: continue
            put(s.substring(0, 64), due)
        }
    }
    private fun store(c: Context, queue: Map<String, LocalDateTime>) {
        prefs(c).edit().putStringSet(ITEMS, queue.mapTo(mutableSetOf()) { "${it.key}|${it.value}" }).apply()
    }
    private fun allowed(c: Context, who: String): Boolean {
        if (!Part.READ_YOU.enabled(c) || who != ReaderSchedule.owner(c)) return false
        val plan = ReaderSchedule.plan(c, who)
        return plan.notify && plan.automatic
    }

    fun precise(c: Context) = Build.VERSION.SDK_INT < 31 ||
        c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    // All queue mutations are serialized with sign-out and module shutdown.
    fun accept(c: Context, who: String, additions: List<ReaderNotice>, now: LocalDateTime = LocalDateTime.now()) {
        if (!allowed(c, who) || additions.isEmpty() || !ReaderDelivery.enabled(c)) return
        val (immediate, timed) = additions.partition { it.rule.reminders.isEmpty() }
        ReaderDelivery.post(c, who, immediate)
        if (timed.isEmpty()) return
        val queue = entries(c).toMutableMap()
        for (item in timed) nextReminder(item.rule.reminders, now)?.let { queue.putIfAbsent(item.key(who), it) }
        store(c, queue.entries.sortedBy { it.value }.take(4096).associate { it.toPair() })
        arm(c)
    }

    private fun disarm(c: Context) {
        c.getSystemService(AlarmManager::class.java).cancel(alarm(c))
        WorkManager.getInstance(c).cancelUniqueWork(NAME)
    }

    fun clear(c: Context) {
        if (prefs(c).contains(ITEMS)) {
            prefs(c).edit().clear().apply()
            disarm(c)
        }
        ReaderDelivery.cancel(c)
    }

    fun arm(c: Context) {
        val due = entries(c).values.minOrNull() ?: return
        val at = due.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val manager = c.getSystemService(AlarmManager::class.java)
        val intent = alarm(c)
        // A denied or revoked exact-alarm grant must not break background sync.
        val armed = runCatching {
            if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms())
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }.isSuccess
        val delay = (at - System.currentTimeMillis()).coerceAtLeast(0L) + if (armed) 900_000L else 0L
        val backup = OneTimeWorkRequestBuilder<ReaderReminderWorker>()
            .addTag("part-" + Part.READ_YOU.name).setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
        WorkManager.getInstance(c).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, backup)
    }

    suspend fun deliver(c: Context, changed: Long? = null, now: LocalDateTime = LocalDateTime.now()) {
        val who = ReaderSchedule.owner(c) ?: return
        val epoch = ReaderSchedule.epoch
        if (!allowed(c, who) || entries(c).isEmpty()) return
        ReaderIntents.lock(who).withLock {
            val file = readerDatabase(c, who)
            val candidates = if (!file.isFile) emptyList() else
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    // Preserve pending alarms during schema migration.
                    if (db.version != 4) return
                    ReaderStore(db, who).waitingNotices()
                }
            synchronized(RssRequests) {
                if (epoch != ReaderSchedule.epoch || !allowed(c, who)) return
                val plan = ReaderSchedule.plan(c, who)
                val pending = entries(c)
                val next = mutableMapOf<String, LocalDateTime>()
                val batch = mutableListOf<ReaderNotice>()
                for (item in candidates) {
                    if ((plan.intervals[item.feed] ?: plan.minutes) == 0) continue
                    val key = item.key(who)
                    val due = pending[key] ?: continue
                    when {
                        item.feed == changed || due.hour * 60 + due.minute !in item.rule.reminders ->
                            nextReminder(item.rule.reminders, now)?.let { next[key] = it }
                        due.isAfter(now) -> next[key] = due
                        due.isAfter(now.minusDays(1)) -> batch += item
                    }
                }
                // Leave the persisted queue intact if the system service fails unexpectedly.
                ReaderDelivery.post(c, who, batch)
                if (next.isEmpty()) {
                    prefs(c).edit().clear().apply()
                    disarm(c)
                } else {
                    store(c, next)
                    arm(c)
                }
            }
        }
    }
}

class ReaderAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val c = context.applicationContext
        val result = goAsync()
        val lock = runCatching {
            c.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Litz:RSSDelivery").apply { acquire(10_000L) }
        }.getOrNull()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeout(8_000L) { ReaderReminders.deliver(c) }
            } catch (_: Exception) {
                // Keep the pending batch for WorkManager if storage is temporarily unavailable.
            } finally {
                runCatching { lock?.release() }
                result.finish()
            }
        }
    }
}

class ReaderReminderWorker(c: Context, parameters: WorkerParameters) : CoroutineWorker(c, parameters) {
    override suspend fun doWork(): Result = try {
        withContext(Dispatchers.IO) { ReaderReminders.deliver(applicationContext) }
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        if (runAttemptCount < 3) Result.retry() else Result.failure()
    }
}
