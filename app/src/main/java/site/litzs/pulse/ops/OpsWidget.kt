package site.litzs.pulse.ops

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.widget.WidgetListChanges

/**
 * Home-screen summary only. OPS_REDRAW and option changes redraw from the current
 * account's cached view; they never start a request. A standard widget update asks
 * OpsCenter to refresh once, and OpsCenter's resulting OPS_REDRAW only redraws.
 */
class OpsWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetListChanges.invalidate()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val active = Part.DEVICES.enabled(context) && OpsPrefsStore.read(context).enabled
                if (active) {
                    // Broadcast receivers have a short deadline. Show the last available
                    // state even on a slow connection and let periodic work catch up.
                    runCatching { withTimeout(5_000L) { OpsCenter.refresh(context) } }
                }
                ids.forEach { updateOne(context, manager, it) }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, id: Int, options: Bundle,
    ) {
        redrawAsync(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == REDRAW_ACTION) {
            redrawAsync(context)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onEnabled(context: Context) {
        reconfigure(context)
    }

    override fun onDisabled(context: Context) {
        reconfigure(context)
        super.onDisabled(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        WidgetListChanges.invalidate()
    }

    private fun redrawAsync(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                redraw(context)
            } finally {
                pending.finish()
            }
        }
    }

    private fun reconfigure(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // A concurrent settings change must not be overwritten by an old snapshot.
                OpsRuntime.onDevicePlanScheduled(context)
                redraw(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val REDRAW_ACTION = "site.litzs.pulse.OPS_REDRAW"
        private val lock = Mutex()

        fun component(context: Context) = ComponentName(context, OpsWidget::class.java)

        fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(component(context))

        fun count(context: Context): Int = ids(context).size

        fun pin(context: Context): Boolean {
            if (!Part.DEVICES.enabled(context)) return false
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported) return false
            return manager.requestPinAppWidget(component(context), null, null)
        }

        /** Redraw only from the current cached view; never calls refresh. */
        suspend fun redraw(context: Context) {
            withContext(Dispatchers.IO) {
                lock.withLock {
                    val manager = AppWidgetManager.getInstance(context)
                    ids(context).forEach { id ->
                        runCatching { updateOne(context, manager, id) }
                    }
                }
            }
        }

        internal fun updateOne(context: Context, manager: AppWidgetManager, id: Int) {
            val view = OpsCenter.current(context)
            val module = Part.DEVICES.enabled(context)
            val active = module && view.prefs.enabled
            val views = RemoteViews(context.packageName, R.layout.ops_widget)
            val headline = if (active) opsWidgetHeadline(view) else "巡检已关闭"
            val detail = if (!module) {
                "设备模块已停用"
            } else if (!active) {
                "在设置或设备中开启巡检后显示摘要"
            } else {
                runCatching { opsWidgetDetail(view) }.getOrDefault("尚未收到巡检报告")
                    .ifBlank { view.message?.takeIf { it.isNotBlank() } ?: "尚无巡检报告" }
            }
            views.setTextViewText(R.id.ops_widget_title, "巡检与备份")
            views.setTextViewText(R.id.ops_widget_state, headline)
            views.setTextViewText(R.id.ops_widget_detail, detail)
            views.setContentDescription(
                R.id.ops_widget_root,
                "巡检与备份，$headline，$detail，点按打开",
            )
            val action = opsWidgetClickAction(active)
            val intent = Intent(context, MainActivity::class.java).setAction(action)
            val pending = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.ops_widget_root, pending)
            try {
                manager.updateAppWidget(id, views)
            } catch (_: IllegalArgumentException) {
                // Launchers may remove a widget while its update is being delivered.
            }
        }
    }
}
