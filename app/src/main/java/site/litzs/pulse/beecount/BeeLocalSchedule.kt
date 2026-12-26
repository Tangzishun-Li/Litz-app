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
    private const val CREDIT = 6156

    // Report the persisted pause on the next visit even when the worker ran
    // without notification permission. No amounts or book names leave the app.
    fun conflictNotice(data: BeeLibrary, previous: BeeLibrary? = null): String? {
        val affected = data.books.any { book ->
            book.schedules.any { rule ->
                rule.conflict && previous?.books?.firstOrNull { it.id == book.id }
                    ?.schedules?.none { it.id == rule.id && it.conflict } != false
            }
        }
        return if (affected) "已有同一期流水但内容不同或存在多份。仅暂停相关计划，请到对应账本的「周期」核对。" else null
    }

    fun update(context: Context, data: BeeLibrary) {
        val needed = data.reminder.isNotEmpty() || data.budgetNotices || data.cardLead >= 0 ||
            data.books.any { book -> book.schedules.any { it.active } }
        context.getSharedPreferences(WORK, 0).edit().putBoolean("needed", needed).apply()
        change(context, Part.BEECOUNT.enabled(context))
        val manager = context.getSystemService(NotificationManager::class.java)
        if (data.reminder.isEmpty()) manager.cancel(REMIND)
        if (!data.budgetNotices) manager.cancel(BUDGET)
        if (data.cardLead < 0 || data.hidden) manager.cancel(CREDIT)
    }

    fun change(context: Context, enabled: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!enabled || !context.getSharedPreferences(WORK, 0).getBoolean("needed", false)) {
            wm.cancelUniqueWork(WORK)
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(REMIND)
            manager.cancel(BUDGET)
            manager.cancel(CREDIT)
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
        val intent = Intent(context, MainActivity::class.java).setAction(site.litzs.pulse.widget.BeeWidget.OPEN)
        if (id == CREDIT) intent.putExtra(site.litzs.pulse.widget.BeeWidget.TARGET, 10)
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
        val books = current.settleAll(now).books
        val remind = ready && current.reminder.isNotEmpty() && current.remindedOn != day.toString() &&
            now.toLocalTime() >= LocalTime.parse(current.reminder)
        val exceeded = if (!current.budgetNotices || !ready) emptySet() else
            books.filter { it.overBudget(day) }.map { it.id.take(100) + "/" + it.period(day).from }.toSet()
        val notify = exceeded.any { it !in current.notified }
        val credit = ready && !current.hidden && now.hour >= 9 && current.cardLead >= 0 &&
            current.cardNotifiedOn != day.toString() && books.any { it.cardPayments(day, current.cardLead).isNotEmpty() }
        val next = current.copy(
            books = books,
            remindedOn = if (remind) day.toString() else current.remindedOn,
            notified = if (ready) exceeded else current.notified,
            cardNotifiedOn = if (credit) day.toString() else current.cardNotifiedOn,
        )
        if (next != current) BeeLocalVault.save(context, next)
        if (remind) show(context, REMIND, "今天还有要记的账吗？")
        if (notify) show(context, BUDGET, "本期支出已达到预算")
        if (credit) show(context, CREDIT, "有信用卡临近还款日，请核对账单")
    }
}

internal fun BeeBookData.cardPayments(today: LocalDate, lead: Int): List<Pair<BeeWallet, LocalDate>> {
    val balances by lazy { balances(today) }
    return accounts.mapNotNull { wallet ->
        if (wallet.type != "信用卡" || wallet.hidden || lead < 0) return@mapNotNull null
        val day = beeNextCardDate(wallet.paymentDueDay, today) ?: return@mapNotNull null
        if (day <= today.plusDays(lead.toLong()) && balances.getValue(wallet.name) < 0L) wallet to day else null
    }.sortedBy { it.second }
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
