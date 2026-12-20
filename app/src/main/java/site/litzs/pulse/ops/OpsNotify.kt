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
import site.litzs.pulse.data.Part

/**
 * One generic, non-sensitive ops notification. No host data, account value or server text is
 * placed in the title/body; details stay behind the app's OPEN_OPS entry.
 */
internal object OpsNotify {
    const val CHANNEL = "ops"
    const val OPEN_ACTION = "site.litzs.pulse.OPEN_OPS"
    const val REDRAW_ACTION = "site.litzs.pulse.OPS_REDRAW"
    const val WIDGET_CLASS = "site.litzs.pulse.ops.OpsWidget"
    private const val TAG = "ops-events"
    private const val NOTICE_ID = 9001
    private const val REQUEST_CODE = 605

    fun allowed(context: Context): Boolean {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(CHANNEL)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun postOpen(context: Context): Boolean =
        post(context, "服务器巡检发现异常", "有未恢复的巡检项目，点按查看详情")

    fun postRecovery(context: Context): Boolean =
        post(context, "服务器巡检状态已恢复", "最近的巡检异常已恢复，点按查看最新状态")

    private fun post(context: Context, title: String, text: String): Boolean {
        if (!Part.DEVICES.enabled(context) || !allowed(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "服务器巡检", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                Intent(context, MainActivity::class.java).setAction(OPEN_ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val note = Notification.Builder(context, CHANNEL)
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
