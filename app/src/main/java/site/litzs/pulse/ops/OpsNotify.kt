package site.litzs.pulse.ops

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
import site.litzs.pulse.data.AlertOutcome
import site.litzs.pulse.data.Part

/**
 * One generic, non-sensitive ops notification. No host data, account value or server text is
 * placed in the title/body; details stay behind the app's OPEN_OPS entry.
 */
internal object OpsNotify {
    const val CHANNEL = "ops"
    const val FAULT_CHANNEL = "ops_fault"
    const val OPEN_ACTION = "site.litzs.pulse.OPEN_OPS"
    const val REDRAW_ACTION = "site.litzs.pulse.OPS_REDRAW"
    const val WIDGET_CLASS = "site.litzs.pulse.ops.OpsWidget"
    private const val TAG = "ops-events"
    private const val NOTICE_ID = 9001
    private const val REQUEST_CODE = 605

    internal data class Block(val outcome: AlertOutcome, val detail: String)

    fun block(context: Context, highPriority: Boolean = false): Block? {
        if (!permissionGranted(context)) {
            return Block(AlertOutcome.SKIPPED_PERMISSION, "未授予 Litz 系统通知权限")
        }
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return Block(AlertOutcome.FAILED, "系统通知服务不可用")
        if (!manager.areNotificationsEnabled()) {
            return Block(AlertOutcome.SKIPPED_NOTIFICATIONS, "系统设置中关闭了 Litz 的应用通知")
        }
        if (!channelAllowed(manager, CHANNEL)) {
            return Block(AlertOutcome.SKIPPED_CHANNEL, "服务器巡检通知渠道已关闭")
        }
        if (highPriority && !channelAllowed(manager, FAULT_CHANNEL)) {
            return Block(AlertOutcome.SKIPPED_CHANNEL, "重要故障通知渠道已关闭")
        }
        return null
    }

    fun allowed(context: Context, highPriority: Boolean = false): Boolean = block(context, highPriority) == null

    fun postOpen(context: Context, highPriority: Boolean = false): Boolean =
        post(context, "服务器巡检发现异常", "有未恢复的巡检项目，点按查看详情", highPriority)

    fun postRecovery(context: Context): Boolean =
        post(context, "服务器巡检状态已恢复", "最近的巡检异常已恢复，点按查看最新状态", false)

    private fun permissionGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    private fun channelAllowed(manager: NotificationManager, channel: String): Boolean =
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun post(context: Context, title: String, text: String, highPriority: Boolean): Boolean {
        if (!Part.DEVICES.enabled(context) || !permissionGranted(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel =
            OpsPolicy.notifyChannel(
                highPriority = highPriority,
                legacyAllowed = channelAllowed(manager, CHANNEL),
                highAllowed = channelAllowed(manager, FAULT_CHANNEL),
            ) ?: return false
        return try {
            if (channel == FAULT_CHANNEL) {
                if (manager.getNotificationChannel(FAULT_CHANNEL) == null) {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            FAULT_CHANNEL,
                            "服务器巡检故障",
                            NotificationManager.IMPORTANCE_HIGH,
                        ).apply {
                            description = "巡检故障提醒，可在系统设置中单独关闭。"
                        }
                    )
                }
            } else {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "服务器巡检", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val open = PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                Intent(context, MainActivity::class.java).setAction(OPEN_ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val note = Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notice)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()
            manager.notify(TAG, NOTICE_ID, note)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun cancel(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(TAG, NOTICE_ID)
        } catch (_: Exception) {}
    }

    /** Redraws the placed card only; the widget receiver must never start a network request. */
    fun redraw(context: Context) {
        try {
            val app = context.applicationContext
            app.sendBroadcast(Intent(REDRAW_ACTION).setClassName(app, WIDGET_CLASS))
        } catch (_: Exception) {}
    }
}
