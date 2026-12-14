package site.litzs.pulse.data

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.widget.advanceAt

internal fun dismissChannel(c: Context, channel: String) {
    val manager = c.getSystemService(NotificationManager::class.java)
    manager.activeNotifications
        .filter { it.notification.channelId == channel }
        .forEach { manager.cancel(it.tag, it.id) }
}

internal object TrafficAlerts {
    const val CHANNEL = "subscription_renewal"

    fun minute(c: Context) = c.getSharedPreferences("refresh",0).getInt("alert_time",-1).coerceIn(-1,1439)

    fun setMinute(c: Context, value: Int) {
        require(value in -1..1439)
        if (value == minute(c)) return
        c.getSharedPreferences("refresh",0).edit().putInt("alert_time", value).apply()
        // A durable local task keeps the change effective even if the editor is closed.
        WorkManager.getInstance(c).enqueueUniqueWork("traffic-notice-clock",
            ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<ReminderClockWorker>().addTag("part-TRAFFIC").build())
    }

    suspend fun rearm(c: Context) {
        if (!Part.TRAFFIC.enabled(c) || !TrafficStore.installed(c)) return
        TrafficStore.rescheduleAlerts(c)
    }

    fun allowed(c: Context): Boolean {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        )
            return false
        val manager = c.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance !=
                NotificationManager.IMPORTANCE_NONE
    }

    private fun tag(id: String) = "traffic-reminder-" + id

    private fun history(c: Context) = c.getSharedPreferences("traffic-notices", 0)

    fun clear(c: Context, id: String) {
        WorkManager.getInstance(c).cancelAllWorkByTag(tag(id))
        c.getSystemService(NotificationManager::class.java).cancel(tag(id), 5)
        history(c).edit().remove(id).apply()
    }

    fun arm(c: Context, line: TrafficLine) {
        val expiry = line.expires ?: return
        if (expiry <= 0L || line.leadDays == 0 || !Part.TRAFFIC.enabled(c) || !allowed(c)) return
        val now = System.currentTimeMillis() / 1000
        val last = history(c).getString(line.id, null)
        val minute = minute(c)
        val early = advanceAt(expiry, line.leadDays, minute)
        val targets = if (expiry <= now) listOf(expiry) else listOf(early.coerceAtLeast(now), expiry)
        for (trigger in targets) {
            val mark = if (trigger == expiry) "expired" else "soon"
            if (last == expiry.toString() + "-" + mark || last == expiry.toString() + "-expired")
                continue
            val req =
                OneTimeWorkRequestBuilder<TrafficNoticeWorker>()
                    .addTag("part-" + Part.TRAFFIC.name)
                    .addTag(tag(line.id))
                    .setInputData(
                        workDataOf(
                            "id" to line.id,
                            "expires" to expiry,
                            "lead" to line.leadDays,
                            "mark" to mark,
                        "minute" to minute,
                        )
                    )
                    .setInitialDelay((trigger - now).coerceAtLeast(0), TimeUnit.SECONDS)
                    .build()
            val key = tag(line.id) + "-" + expiry + "-" + line.leadDays + "-" + mark + "-" + minute
            WorkManager.getInstance(c).enqueueUniqueWork(key, ExistingWorkPolicy.KEEP, req)
        }
    }

    @Synchronized
    fun show(c: Context, row: TrafficLine, mark: String) {
        val expiry = row.expires ?: return
        if (row.leadDays == 0 || !Part.TRAFFIC.enabled(c) || !allowed(c)) return
        val now = System.currentTimeMillis() / 1000
        if (mark == "soon" && now >= expiry) return
        val key = expiry.toString() + "-" + mark
        val prefs = history(c)
        if (prefs.getString(row.id, null) == key) return
        val manager = c.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "节点订阅到期", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val action = Intent(c, MainActivity::class.java).setAction(Destination.TRAFFIC.action)
        val open =
            PendingIntent.getActivity(
                c,
                601,
                action,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val note =
            Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_notice)
                .setContentTitle(row.label + "  ·  " + if (now >= expiry) "订阅已到期" else "订阅即将到期")
                .setContentText("按上次查询，套餐到期时间为 " + expiryDate(expiry))
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()
        try {
            manager.notify(tag(row.id), 5, note)
            prefs.edit().putString(row.id, key).apply()
        } catch (_: SecurityException) {}
    }
}

class ReminderClockWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = try {
        TrafficAlerts.rearm(applicationContext)
        Result.success()
    } catch (e: CancellationException) { throw e }
      catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.failure() }
}

class TrafficNoticeWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (!Part.TRAFFIC.enabled(c) || !TrafficAlerts.allowed(c)) return Result.success()
        val id = inputData.getString("id") ?: return Result.failure()
        val expiry = inputData.getLong("expires", 0)
        val lead = inputData.getInt("lead", 0)
        val mark = inputData.getString("mark") ?: return Result.failure()
        return try {
            val row = TrafficStore.forAlert(c, id) ?: return Result.success()
            if (row.expires != expiry || row.leadDays != lead || lead == 0)
                return Result.success()
            val minute = inputData.getInt("minute", -1)
            if (minute != TrafficAlerts.minute(c)) return Result.success()
            val target = if (mark == "expired") expiry else advanceAt(expiry, lead, minute)
            if (System.currentTimeMillis() / 1000 < target) return Result.retry()
            TrafficAlerts.show(c, row, mark)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }
}
