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
import site.litzs.pulse.data.AlertKind
import site.litzs.pulse.data.AlertOutcome
import site.litzs.pulse.data.AlertRecordStore
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.data.alertFieldDecode
import site.litzs.pulse.data.alertFieldEncode

/** One pending alarm for all subscriptions. Only already-synced items can enter the queue.
 * The clock stores local times and account-bound digests, never articles, feeds or login data. */
internal object ReaderReminders {
    private const val NAME = "rss-due-reminders"
    private const val ITEMS = "due"
    private const val META = "due_meta"
    private data class QueueMeta(
        val source: String,
        val eventAt: Long,
        val feed: Long,
        val articleId: String,
        val scheduled: Long,
    )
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
    private fun meta(c: Context): Map<String, QueueMeta> = buildMap {
        for (s in prefs(c).getStringSet(META, null).orEmpty()) {
            val parts = s.split('|')
            if (parts.size != 6 || parts[0].length != 64) continue
            val source = alertFieldDecode(parts[1]) ?: continue
            val eventAt = parts[2].toLongOrNull() ?: 0L
            val feed = parts[3].toLongOrNull() ?: continue
            val articleId = alertFieldDecode(parts[4]) ?: continue
            val scheduled = parts[5].toLongOrNull() ?: 0L
            put(parts[0], QueueMeta(source, eventAt, feed, articleId, scheduled))
        }
    }
    private fun store(
        c: Context,
        queue: Map<String, LocalDateTime>,
        details: Map<String, QueueMeta>,
    ) {
        val kept = details.filterKeys { it in queue }.mapTo(mutableSetOf()) {
            "${it.key}|${alertFieldEncode(it.value.source)}|${it.value.eventAt}|${it.value.feed}|" +
                "${alertFieldEncode(it.value.articleId)}|${it.value.scheduled}"
        }
        val edit = prefs(c).edit().putStringSet(
            ITEMS,
            queue.mapTo(mutableSetOf()) { "${it.key}|${it.value}" },
        )
        if (kept.isEmpty()) edit.remove(META) else edit.putStringSet(META, kept)
        edit.apply()
    }
    private fun allowed(c: Context, who: String): Boolean {
        if (!Part.READ_YOU.enabled(c) || who != ReaderSchedule.owner(c)) return false
        val plan = ReaderSchedule.plan(c, who)
        return plan.notify && plan.automatic
    }

    fun precise(c: Context) = Build.VERSION.SDK_INT < 31 ||
        c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun firstSyncBaseline(c: Context, who: String, count: Int, dataTime: Long) {
        if (count <= 0 || !Part.READ_YOU.enabled(c) || who != ReaderSchedule.owner(c)) return
        AlertRecordStore.append(
            c, AlertKind.RSS, who, "RSS 阅读 · 首次同步",
            AlertOutcome.SKIPPED_FIRST_SYNC,
            "发现 $count 篇已有未读；首次同步仅建立基准，不补发提醒",
            dataTime = dataTime, attemptTime = AlertRecordStore.nowSeconds(),
            active = { Part.READ_YOU.enabled(c) && who == ReaderSchedule.owner(c) },
        )
    }

    // All queue mutations are serialized with sign-out and module shutdown.
    fun accept(c: Context, who: String, additions: List<ReaderNotice>, now: LocalDateTime = LocalDateTime.now()) {
        if (!Part.READ_YOU.enabled(c) || who != ReaderSchedule.owner(c)) return
        val plan = ReaderSchedule.plan(c, who)
        if (!plan.notify || !plan.automatic) {
            additions.forEach {
                ReaderDelivery.record(c, who, it, AlertOutcome.SKIPPED_DISABLED, "同步提醒或自动同步未开启")
            }
            return
        }
        if (additions.isEmpty()) return
        val gate = ReaderDelivery.block(c)
        if (gate != null) {
            additions.forEach { ReaderDelivery.record(c, who, it, gate.outcome, gate.detail) }
            return
        }
        val (immediate, timed) = additions.partition { it.rule.reminders.isEmpty() }
        ReaderDelivery.post(c, who, immediate)
        if (timed.isEmpty()) return
        val queue = entries(c).toMutableMap()
        val details = meta(c).toMutableMap()
        val attempt = AlertRecordStore.nowSeconds()
        for (item in timed) {
            val next = nextReminder(item.rule.reminders, now) ?: continue
            val key = item.key(who)
            val scheduled = next.atZone(ZoneId.systemDefault()).toEpochSecond()
            queue.putIfAbsent(key, next)
            details[key] = QueueMeta(item.source, item.eventAt, item.feed, item.id, scheduled)
            ReaderDelivery.record(
                c, who, item, AlertOutcome.QUEUED,
                "等待本地计划时刻；是否投递仍取决于系统调度、省电与通知权限",
                scheduledTime = scheduled, attemptTime = attempt,
            )
        }
        val trimmed = queue.entries.sortedBy { it.value }.take(4096).associate { it.toPair() }
        store(c, trimmed, details.filterKeys { it in trimmed })
        arm(c)
    }

    private fun disarm(c: Context) {
        c.getSystemService(AlarmManager::class.java).cancel(alarm(c))
        WorkManager.getInstance(c).cancelUniqueWork(NAME)
    }

    fun clear(c: Context) {
        if (prefs(c).contains(ITEMS) || prefs(c).contains(META)) {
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

    suspend fun deliver(
        c: Context, changed: Long? = null, now: LocalDateTime = LocalDateTime.now(),
        changedFeeds: Set<Long> = emptySet(), account: String? = null,
    ) {
        val epoch = ReaderSchedule.epoch
        val who = ReaderSchedule.owner(c) ?: return
        if (account != null && account != who) return
        if (!allowed(c, who) || entries(c).isEmpty()) return
        val nowEpoch = now.atZone(ZoneId.systemDefault()).toEpochSecond()
        ReaderIntents.lock(who).withLock {
            val file = readerDatabase(c, who)
            val pending = entries(c)
            val details = meta(c)
            var candidates: List<ReaderNotice> = emptyList()
            var skipped: Map<String, Pair<AlertOutcome, String>> = emptyMap()
            if (!file.isFile) {
                skipped = pending.keys.associateWith {
                    AlertOutcome.SKIPPED_UNAVAILABLE to "本机文章库不存在，未投递"
                }
            } else {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    // Preserve pending alarms during schema migration.
                    if (db.version != 4) return
                    val store = ReaderStore(db, who)
                    candidates = store.waitingNotices()
                    val keys = candidates.mapTo(HashSet()) { it.key(who) }
                    skipped = pending.keys.filter { it !in keys }.associateWith { key ->
                        val info = details[key]
                        when {
                            info == null -> AlertOutcome.SKIPPED_UNAVAILABLE to
                                "到期时不再满足提醒条件；旧版排队未保存文章信息，无法确认是否已读"
                            store.noticeRead(info.feed, info.articleId) == true ->
                                AlertOutcome.SKIPPED_READ to "定时前已读，不再提醒"
                            store.noticeSourceActive(info.feed) == false ->
                                AlertOutcome.SKIPPED_DISABLED to "来源已暂停或取消订阅"
                            store.noticeRead(info.feed, info.articleId) == null ->
                                AlertOutcome.SKIPPED_UNAVAILABLE to "文章已不在本机缓存"
                            else -> AlertOutcome.SKIPPED_DISABLED to "到期时提醒开关、时刻或来源状态已变化"
                        }
                    }
                }
            }
            synchronized(RssRequests) {
                if (epoch != ReaderSchedule.epoch || !allowed(c, who)) return
                val plan = ReaderSchedule.plan(c, who)
                val pendingNow = entries(c)
                val next = mutableMapOf<String, LocalDateTime>()
                val nextMeta = mutableMapOf<String, QueueMeta>()
                val batch = mutableListOf<ReaderNotice>()
                val scheduled = mutableMapOf<String, Long>()
                for (item in candidates) {
                    val key = item.key(who)
                    val due = pendingNow[key] ?: continue
                    val dueEpoch = due.atZone(ZoneId.systemDefault()).toEpochSecond()
                    val info = details[key]
                    when {
                        (plan.intervals[item.feed] ?: plan.minutes) == 0 -> {
                            ReaderDelivery.record(
                                c, who, item, AlertOutcome.SKIPPED_DISABLED,
                                "来源已改为仅手动，不排队提醒",
                                scheduledTime = dueEpoch, attemptTime = nowEpoch,
                            )
                        }
                        item.feed == changed || item.feed in changedFeeds || due.hour * 60 + due.minute !in item.rule.reminders -> {
                            nextReminder(item.rule.reminders, now)?.let {
                                next[key] = it
                                nextMeta[key] = (info ?: QueueMeta(
                                    item.source, item.eventAt, item.feed, item.id, 0L,
                                )).copy(scheduled = it.atZone(ZoneId.systemDefault()).toEpochSecond())
                            }
                        }
                        due.isAfter(now) -> {
                            next[key] = due
                            if (info != null) nextMeta[key] = info
                        }
                        due.isAfter(now.minusDays(1)) -> {
                            batch += item
                            scheduled[key] = dueEpoch
                        }
                        else -> {
                            ReaderDelivery.record(
                                c, who, item, AlertOutcome.DROPPED_EXPIRED,
                                "计划时间已超过 24 小时仍未处理，已丢弃定时提醒",
                                scheduledTime = dueEpoch, attemptTime = nowEpoch,
                            )
                        }
                    }
                }
                for ((key, reason) in skipped) {
                    val info = details[key]
                    AlertRecordStore.append(
                        c, AlertKind.RSS, who,
                        info?.source?.ifBlank { "RSS 来源" } ?: "RSS 来源",
                        reason.first, reason.second,
                        dataTime = info?.eventAt ?: 0L,
                        scheduledTime = pendingNow[key]?.atZone(ZoneId.systemDefault())?.toEpochSecond()
                            ?: info?.scheduled ?: 0L,
                        attemptTime = nowEpoch,
                        active = { Part.READ_YOU.enabled(c) && who == ReaderSchedule.owner(c) },
                    )
                }
                // Leave the persisted queue intact if the system service fails unexpectedly.
                ReaderDelivery.post(c, who, batch, scheduled)
                if (next.isEmpty()) {
                    prefs(c).edit().clear().apply()
                    disarm(c)
                } else {
                    store(c, next, nextMeta)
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
