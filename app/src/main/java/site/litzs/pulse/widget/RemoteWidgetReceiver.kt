package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

class RemoteWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = RemoteWidget()

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        RefreshPlan.DEVICES.schedule(context)
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        WidgetListChanges.invalidate()
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        FleetRedrawWorker.cancel(context)
        RefreshPlan.DEVICES.schedule(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        WidgetListChanges.invalidate()
    }
}
