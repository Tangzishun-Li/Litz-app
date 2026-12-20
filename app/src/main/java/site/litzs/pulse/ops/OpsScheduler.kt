package site.litzs.pulse.ops

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ServiceProfile

/** Background work exists only with patrol enabled and notification or widget demand. */
internal object OpsScheduler {
    const val WORK = "ops_refresh_periodic"
    private const val TAG = "ops"
    private const val PART_TAG = "part-DEVICES"

    fun widgetInstalled(context: Context): Boolean =
        try {
            val component = ComponentName(context.packageName, OpsNotify.WIDGET_CLASS)
            AppWidgetManager.getInstance(context).getAppWidgetIds(component).isNotEmpty()
        } catch (_: Exception) {
            false
        }

    fun backgroundNeeded(context: Context, prefs: OpsPrefs): Boolean =
        prefs.notify || widgetInstalled(context)

    fun cancel(context: Context) {
        try {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK)
        } catch (_: Exception) {}
    }

    fun reconcile(context: Context, prefs: OpsPrefs, replace: Boolean = false) {
        val app = context.applicationContext
        try {
            if (
                !prefs.enabled ||
                    !Part.DEVICES.enabled(app) ||
                    !ServiceProfile.routes.ready ||
                    !backgroundNeeded(app, prefs)
            ) {
                cancel(app)
                return
            }
            val interval = prefs.intervalMin.coerceIn(15, 1440).toLong()
            val request =
                PeriodicWorkRequestBuilder<OpsWorker>(interval, TimeUnit.MINUTES)
                    .addTag(TAG)
                    .addTag(PART_TAG)
                    .setInitialDelay(interval, TimeUnit.MINUTES)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                    )
                    .build()
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                WORK,
                if (replace) ExistingPeriodicWorkPolicy.REPLACE else ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        } catch (_: Exception) {}
    }
}
