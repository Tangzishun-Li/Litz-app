package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.*
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.data.QuotaDocument

class QuotaRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        QuotaRefreshWorker.enqueue(context)
    }
}

class QuotaRefreshWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        try {
            if (
                !site.litzs.pulse.data.Part.AI.enabled(applicationContext) ||
                    if (inputData.getString("schedule") != null)
                        !RefreshPlan.QUOTA.accept(applicationContext, inputData)
                    else AppWidgetManager.getInstance(applicationContext)
                        .getAppWidgetIds(QuotaWidgetProvider.component(applicationContext)).isEmpty()
            ) {
                Result.success()
            } else {
                val failed = site.litzs.pulse.data.QuotaService(applicationContext).refreshVisible()
                val fileOk =
                    try {
                        QuotaDocument(applicationContext).refresh()
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                QuotaWidgetProvider.update(applicationContext)
                if (failed.isEmpty() && fileOk) Result.success() else Result.failure()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure()
        }

    companion object {
        private const val PERIODIC_NAME = "quota_widget_periodic_refresh"

        fun ensurePeriodic(context: Context) = RefreshPlan.QUOTA.schedule(context)

        fun stopPeriodic(context: Context) {
            RefreshPlan.QUOTA.schedule(context)
        }

        fun enqueue(context: Context) {
            if (!site.litzs.pulse.data.Part.AI.enabled(context)) return
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    "quota_document_refresh",
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<QuotaRefreshWorker>().build(),
                )
        }
    }
}
