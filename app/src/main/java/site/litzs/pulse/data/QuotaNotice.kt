package site.litzs.pulse.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.ui.Destination

internal enum class QuotaNoticeKind(val label: String) {
    TASK("本次用量"), DAILY("今日用量"), LOW("低余量"),
}

internal object QuotaNotice {
    data class Block(val outcome: AlertOutcome, val detail: String)

    private const val TAG = "quota-alerts"
    private const val NOTICE_ID = 9002
    private const val REQUEST_CODE = 606

    fun blocked(context: Context): Block? {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) return Block(AlertOutcome.SKIPPED_PERMISSION, "未授予 Litz 通知权限")
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return Block(AlertOutcome.FAILED, "系统通知服务不可用")
        if (!manager.areNotificationsEnabled()) {
            return Block(AlertOutcome.SKIPPED_NOTIFICATIONS, "Litz 应用通知已关闭")
        }
        val channel = manager.getNotificationChannel(QUOTA_ALERT_CHANNEL)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return Block(AlertOutcome.SKIPPED_CHANNEL, "AI 额度提醒渠道已关闭")
        }
        return null
    }

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(QUOTA_ALERT_CHANNEL, "AI 额度提醒", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun tag(key: String, kind: QuotaNoticeKind) = "$TAG/$key/${kind.name}"

    /** Each account and rule has its own slot. A recovery replaces only its matching low notice. */
    fun post(
        context: Context,
        key: String,
        kind: QuotaNoticeKind,
        title: String,
        text: String,
    ): Block? {
        if (!Part.AI.enabled(context)) return Block(AlertOutcome.SKIPPED_DISABLED, "AI 订阅已关闭")
        return try {
            ensureChannel(context)
            blocked(context)?.let { return it }
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return Block(AlertOutcome.FAILED, "系统通知服务不可用")
            val open = PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                Intent(context, MainActivity::class.java).setAction(Destination.AI.action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val publicNote = Notification.Builder(context, QUOTA_ALERT_CHANNEL)
                .setSmallIcon(R.drawable.ic_notice).setContentTitle("AI 额度提醒").build()
            val note = Notification.Builder(context, QUOTA_ALERT_CHANNEL)
                .setSmallIcon(R.drawable.ic_notice)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNote)
                .setAutoCancel(true)
                .build()
            manager.notify(tag(key, kind), NOTICE_ID, note)
            null
        } catch (_: SecurityException) {
            Block(AlertOutcome.SKIPPED_PERMISSION, "系统拒绝通知权限")
        } catch (_: Exception) {
            Block(AlertOutcome.FAILED, "系统通知调用失败")
        }
    }

    fun cancel(context: Context, key: String, kind: QuotaNoticeKind) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(tag(key, kind), NOTICE_ID)
        }
    }

    fun cancelLegacy(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(TAG, NOTICE_ID) }
    }
}
