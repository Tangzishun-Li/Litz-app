package site.litzs.pulse.rss

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.time.LocalDateTime
import site.litzs.pulse.R

internal class ReaderNotice(val id: String, val feed: Long, val source: String, val rule: SourceRule) {
    fun key(owner: String) = readerScope("alert-$feed", owner, id)
}

internal fun nextReminder(times: Set<Int>, now: LocalDateTime): LocalDateTime? {
    val start = now.toLocalDate().atStartOfDay()
    return times.filter { it in 0..1439 }.minOfOrNull {
        val today = start.plusMinutes(it.toLong())
        if (today.isAfter(now)) today else today.plusDays(1)
    }
}

internal object ReaderDelivery {
    private const val BASE = 2718

    fun enabled(c: Context): Boolean =
        (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) && c.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    fun channel(c: Context, priority: ReaderPriority): String {
        val id = "rss-reader-" + priority.code
        val importance = when (priority) {
            ReaderPriority.Urgent -> NotificationManager.IMPORTANCE_HIGH
            ReaderPriority.Normal -> NotificationManager.IMPORTANCE_DEFAULT
            ReaderPriority.Quiet -> NotificationManager.IMPORTANCE_LOW
            ReaderPriority.Off -> error("No notification channel")
        }
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(id, "阅读 · " + priority.label, importance))
        return id
    }

    fun cancel(c: Context) {
        val manager = c.getSystemService(NotificationManager::class.java)
        ReaderPriority.entries.filterNot { it == ReaderPriority.Off }.forEach { manager.cancel(BASE + it.ordinal) }
        BriefNotices.clear(c)
    }

    fun post(c: Context, owner: String, additions: List<ReaderNotice>) {
        if (additions.isEmpty() || owner != ReaderSchedule.owner(c) || !enabled(c)) return
        val manager = c.getSystemService(NotificationManager::class.java)
        // Independent IDs keep a later quiet feed from replacing a priority alert.
        for ((priority, rows) in additions.groupBy { it.rule.priority }) {
            if (priority == ReaderPriority.Off) continue
            try {
                val id = channel(c, priority)
                if (manager.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE) continue
                BriefNotices.clear(c, priority)
                val direct = rows.firstNotNullOfOrNull {
                    if (BriefSource.isBriefFeed(it.source)) BriefNotices.directIntent(c, owner, it.feed, it.id, priority = priority) else null
                }
                val summary = "关注的来源新增 " + rows.size + " 篇未读文章"
                val public = Notification.Builder(c, id).setSmallIcon(R.drawable.ic_notice)
                    .setContentTitle("Litz 阅读").setContentText("有新文章").build()
                val note = Notification.Builder(c, id).setSmallIcon(R.drawable.ic_notice)
                    .setContentTitle(if (priority == ReaderPriority.Urgent) "重要订阅有更新" else "最新文章")
                    .setContentText(summary).setCategory(Notification.CATEGORY_RECOMMENDATION)
                    .setContentIntent(direct ?: ReaderCards.open(c)).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(public).setAutoCancel(true).build()
                manager.notify(BASE + priority.ordinal, note)
            } catch (_: SecurityException) {
                BriefNotices.clear(c, priority)
            }
        }
    }
}
