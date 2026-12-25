package site.litzs.pulse.beecount

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.Destination
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/** A single journal-specific schedule. No network constraint, no account names or amounts in alerts. */
internal object BeeLocalSchedule {
    private const val WORK = "bee-local-periods"
    private const val CHANNEL = "bee-local-notices"
    private const val BUDGET = 6154
    private const val REMIND = 6155

    fun update(context: Context, data: BeeLibrary) {
        val needed = data.reminder.isNotEmpty() || data.budgetNotices ||
            data.books.any { book -> book.schedules.any { it.active } }
        context.getSharedPreferences(WORK, 0).edit().putBoolean("needed", needed).apply()
        change(context, Part.BEECOUNT.enabled(context))
        val manager = context.getSystemService(NotificationManager::class.java)
        if (data.reminder.isEmpty()) manager.cancel(REMIND)
        if (!data.budgetNotices) manager.cancel(BUDGET)
    }

    fun change(context: Context, enabled: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!enabled || !context.getSharedPreferences(WORK, 0).getBoolean("needed", false)) {
            wm.cancelUniqueWork(WORK)
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(REMIND)
            manager.cancel(BUDGET)
        } else {
            val request = PeriodicWorkRequestBuilder<BeeLocalWorker>(30, TimeUnit.MINUTES)
                .addTag("part-BEECOUNT").build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun show(context: Context, id: Int, title: String) = synchronized(BeeSessions) {
        if (!Part.BEECOUNT.enabled(context) || !allowed(context)) return@synchronized
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "本机记账提醒", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).setAction(Destination.BEECOUNT.action)
        val tap = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(title).setContentText("点此打开蜜蜂记账").setContentIntent(tap)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build()
        try { manager.notify(id, notice) } catch (_: SecurityException) { }
    }

    suspend fun tick(context: Context) {
        val current = BeeLocalVault.read(context) ?: return
        val now = LocalDateTime.now()
        val day = now.toLocalDate()
        val ready = allowed(context)
        val books = current.books.map { it.settle(now) }
        val remind = ready && current.reminder.isNotEmpty() && current.remindedOn != day.toString() &&
            now.toLocalTime() >= LocalTime.parse(current.reminder)
        val exceeded = if (!current.budgetNotices || !ready) emptySet() else
            books.filter { it.overBudget(day) }.map { it.id.take(100) + "/" + it.period(day).from }.toSet()
        val notify = exceeded.any { it !in current.notified }
        val next = current.copy(
            books = books,
            remindedOn = if (remind) day.toString() else current.remindedOn,
            notified = if (ready) exceeded else current.notified,
        )
        if (next != current) BeeLocalVault.save(context, next)
        if (remind) show(context, REMIND, "今天还有要记的账吗？")
        if (notify) show(context, BUDGET, "本期支出已达到预算")
    }
}

internal fun BeeBookData.budgetUsage(range: BeeDates): Map<String, Long> {
    val rows = entries.filter { it.day in range && it.budgeted }
    val result = mutableMapOf("" to rows.sumOf { it.baseAmount })
    val parents = categories.filter { it.kind == "expense" }.associate { it.name to it.parent }
    rows.forEach { row ->
        if (row.category.isBlank()) return@forEach
        result[row.category] = (result[row.category] ?: 0L) + row.baseAmount
        val parent = parents[row.category].orEmpty()
        if (parent.isNotBlank()) result[parent] = (result[parent] ?: 0L) + row.baseAmount
    }
    return result
}

internal fun BeeBookData.overBudget(today: LocalDate): Boolean {
    val usage = budgetUsage(period(today))
    return budget > 0 && usage.getValue("") >= budget ||
        categories.any { it.budget > 0 && (usage[it.name] ?: 0L) >= it.budget }
}

class BeeLocalWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (Part.BEECOUNT.enabled(applicationContext)) BeeLocalSchedule.tick(applicationContext)
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        if (runAttemptCount < 2) Result.retry() else Result.failure()
    }
}
