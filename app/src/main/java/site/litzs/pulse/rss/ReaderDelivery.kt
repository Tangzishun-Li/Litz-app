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
import site.litzs.pulse.data.AlertKind
import site.litzs.pulse.data.AlertOutcome
import site.litzs.pulse.data.AlertRecordStore
import site.litzs.pulse.data.Part

internal class ReaderNotice(
    val id: String,
    val feed: Long,
    val source: String,
    val rule: SourceRule,
    val eventAt: Long = 0L,
) {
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
    private const val DELAYED_SECONDS = 60L

    internal data class Block(val outcome: AlertOutcome, val detail: String)

    fun block(c: Context): Block? {
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return Block(AlertOutcome.SKIPPED_PERMISSION, "未授予 Litz 系统通知权限")
        val manager = c.getSystemService(NotificationManager::class.java)
            ?: return Block(AlertOutcome.FAILED, "系统通知服务不可用")
        if (!manager.areNotificationsEnabled()) {
            return Block(AlertOutcome.SKIPPED_NOTIFICATIONS, "系统设置中关闭了 Litz 的应用通知")
        }
        return null
    }

    fun enabled(c: Context): Boolean = block(c) == null

    private fun channelId(priority: ReaderPriority) = "rss-reader-" + priority.code

    fun channelBlocked(c: Context, priority: ReaderPriority): Boolean =
        c.getSystemService(NotificationManager::class.java)?.getNotificationChannel(channelId(priority))
            ?.importance == NotificationManager.IMPORTANCE_NONE

    fun channel(c: Context, priority: ReaderPriority): String {
        val id = channelId(priority)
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

    internal fun record(
        c: Context,
        owner: String,
        notice: ReaderNotice,
        outcome: AlertOutcome,
        detail: String = "",
        scheduledTime: Long = 0L,
        attemptTime: Long = AlertRecordStore.nowSeconds(),
    ) {
        AlertRecordStore.append(
            c,
            AlertKind.RSS,
            owner,
            notice.source.ifBlank { "RSS 来源" },
            outcome,
            detail,
            dataTime = notice.eventAt,
            scheduledTime = scheduledTime,
            attemptTime = attemptTime,
            active = { Part.READ_YOU.enabled(c) && owner == ReaderSchedule.owner(c) },
        )
    }

    private fun recordGroup(
        c: Context,
        owner: String,
        rows: List<ReaderNotice>,
        outcome: AlertOutcome,
        detail: String,
        scheduled: Map<String, Long>,
        now: Long,
    ) {
        for ((source, items) in rows.groupBy { it.source.ifBlank { "RSS 来源" } }) {
            val dataTime = items.mapNotNull { it.eventAt.takeIf { at -> at > 0L } }.maxOrNull() ?: 0L
            val due = items.mapNotNull { scheduled[it.key(owner)] }.minOrNull() ?: 0L
            val text = buildString {
                append(items.size).append(" 篇未读")
                if (detail.isNotBlank()) append("；").append(detail)
            }
            AlertRecordStore.append(
                c, AlertKind.RSS, owner, source, outcome, text,
                dataTime = dataTime, scheduledTime = due, attemptTime = now,
            )
        }
    }

    fun post(
        c: Context,
        owner: String,
        additions: List<ReaderNotice>,
        scheduled: Map<String, Long> = emptyMap(),
    ) {
        if (additions.isEmpty() || owner != ReaderSchedule.owner(c)) return
        val gate = block(c)
        val now = AlertRecordStore.nowSeconds()
        if (gate != null) {
            recordGroup(c, owner, additions, gate.outcome, gate.detail, scheduled, now)
            return
        }
        val manager = c.getSystemService(NotificationManager::class.java)
        // Independent IDs keep a later quiet feed from replacing a priority alert.
        for ((priority, rows) in additions.groupBy { it.rule.priority }) {
            if (priority == ReaderPriority.Off) continue
            try {
                val id = channel(c, priority)
                if (manager.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE) {
                    recordGroup(
                        c, owner, rows, AlertOutcome.SKIPPED_CHANNEL,
                        priority.label + " 通知渠道已关闭", scheduled, now,
                    )
                    continue
                }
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
                val due = rows.mapNotNull { scheduled[it.key(owner)] }.minOrNull() ?: 0L
                val delayed = due > 0L && now - due >= DELAYED_SECONDS
                recordGroup(
                    c,
                    owner,
                    rows,
                    if (delayed) AlertOutcome.SUBMITTED_DELAYED else AlertOutcome.SUBMITTED,
                    priority.label + " 通知已交给系统",
                    scheduled,
                    now,
                )
            } catch (_: SecurityException) {
                BriefNotices.clear(c, priority)
                recordGroup(
                    c, owner, rows, AlertOutcome.SKIPPED_PERMISSION,
                    "发送时被系统拒绝（权限可能已变更）", scheduled, now,
                )
            }
        }
    }
}
