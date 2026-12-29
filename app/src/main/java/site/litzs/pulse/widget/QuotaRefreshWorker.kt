package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.PulseServiceError
import site.litzs.pulse.data.QuotaAlerts
import site.litzs.pulse.data.QuotaBaseline
import site.litzs.pulse.data.QuotaDocument
import site.litzs.pulse.data.QuotaService

class QuotaRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Part.AI.enabled(context)) return
        if (!WidgetRefresh.begin(context, "AI", System.currentTimeMillis() / 1000)) return
        QuotaRefreshWorker.enqueue(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                QuotaWidgetProvider.update(
                    context.applicationContext, afterReset = false, schedule = false,
                )
            } catch (_: Exception) {
                // The worker still redraws the final state.
            } finally {
                pending.finish()
            }
        }
    }
}

class QuotaRefreshWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!Part.AI.enabled(context)) {
            QuotaAlerts.onModuleChanged(context, false)
            return Result.success()
        }
        inputData.getString(BASELINE_KEY)?.let { key ->
            val version = inputData.getString(BASELINE_VERSION) ?: return Result.failure()
            val startedAt = inputData.getLong(BASELINE_START, 0L)
            val elapsed = System.currentTimeMillis() / 1000L - startedAt
            // A late worker must not unexpectedly query a manual-plan account much later.
            val result = if (elapsed !in 0L..120L || runAttemptCount > 0) QuotaBaseline.Rejected
                else sample(context, key, version, explicitStart = false)
            return when (result) {
                QuotaBaseline.Ready -> if (redraw(context)) Result.success() else Result.failure()
                QuotaBaseline.Retired -> Result.success()
                else -> {
                    QuotaAlerts.baselineFailed(context, key, version)
                    Result.failure()
                }
            }
        }
        var quotaAttempt: Long? = null
        return try {
            if (inputData.getBoolean("redraw", false)) {
                // A reset redraw has no fresh reading, even with alerts enabled.
                return if (redraw(context, afterReset = true)) Result.success() else Result.failure()
            }
            val shouldRefresh = if (inputData.getString("schedule") != null) {
                RefreshPlan.QUOTA.accept(context, inputData)
            } else {
                AppWidgetManager.getInstance(context)
                    .getAppWidgetIds(QuotaWidgetProvider.component(context)).isNotEmpty() ||
                    QuotaAlerts.enabled(context)
            }
            if (!shouldRefresh) return Result.success()
            WidgetRefresh.begin(context, "AI", System.currentTimeMillis() / 1000)
            quotaAttempt = WidgetRefresh.currentAttempt(context, "AI")
            redraw(context, schedule = false)
            val failed = QuotaService(context).refreshVisible()
            val fileOk = try {
                QuotaDocument(context).refresh()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            val ok = failed.isEmpty() && fileOk
            WidgetRefresh.complete(
                context, "AI", ok, System.currentTimeMillis() / 1000, quotaAttempt,
            )
            if (QuotaAlerts.enabled(context)) QuotaAlerts.evaluate(context)
            val drawn = redraw(context)
            if (ok && drawn) Result.success() else Result.failure()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WidgetRefresh.complete(
                context, "AI", false, System.currentTimeMillis() / 1000, quotaAttempt,
            )
            redraw(context)
            Result.failure()
        }
    }

    companion object {
        private const val REDRAW_WORK = "quota_widget_redraw"
        private const val BASELINE_KEY = "baseline-key"
        private const val BASELINE_VERSION = "baseline-version"
        private const val BASELINE_START = "baseline-start"

        private val starts = mutableMapOf<String, Pair<String, Job>>()

        private suspend fun redraw(
            context: Context, afterReset: Boolean = false, schedule: Boolean = true,
        ): Boolean = try {
            QuotaWidgetProvider.update(context, afterReset, schedule)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

        private suspend fun sample(
            context: Context, key: String, version: String, explicitStart: Boolean,
        ): QuotaBaseline = try {
            withTimeoutOrNull(12_000L) {
                QuotaAlerts.refreshBaseline(context, key, version, explicitStart)
            } ?: QuotaBaseline.Retry
        } catch (e: CancellationException) {
            throw e
        } catch (e: PulseServiceError) {
            if (e.transient) QuotaBaseline.Retry else QuotaBaseline.Rejected
        } catch (_: SecurityException) {
            QuotaBaseline.Rejected
        } catch (_: Exception) {
            QuotaBaseline.Retry
        }

        fun stopBaselines() {
            val jobs = synchronized(starts) { starts.values.map { it.second }.also { starts.clear() } }
            jobs.forEach { it.cancel() }
        }

        /** Start now on IO. A single delayed, version-checked worker covers failures or process exit. */
        fun startBaseline(context: Context, key: String, version: String) {
            val app = context.applicationContext
            if (!Part.AI.enabled(app) || key.isBlank() || version.isBlank()) return
            val request = OneTimeWorkRequestBuilder<QuotaRefreshWorker>()
                .setInputData(workDataOf(
                    BASELINE_KEY to key,
                    BASELINE_VERSION to version,
                    BASELINE_START to System.currentTimeMillis() / 1000L,
                ))
                .setInitialDelay(15L, TimeUnit.SECONDS)
                .addTag("part-" + Part.AI.name)
                .build()
            synchronized(starts) {
                val previous = starts[key]
                if (previous != null && previous.first == version && previous.second.isActive) return
                previous?.second?.cancel()
                val scheduled = runCatching {
                    WorkManager.getInstance(app).also {
                        it.enqueueUniqueWork("quota_alert_baseline_$key", ExistingWorkPolicy.REPLACE, request)
                    }
                }
                val job = CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val result = sample(app, key, version, explicitStart = true)
                        if (result == QuotaBaseline.Retry && scheduled.isSuccess) return@launch
                        if (result == QuotaBaseline.Rejected || result == QuotaBaseline.Retry) {
                            QuotaAlerts.baselineFailed(app, key, version)
                        }
                        scheduled.getOrNull()?.cancelWorkById(request.id)
                        if (result == QuotaBaseline.Ready) redraw(app)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The pending worker rechecks the stored version and failure state.
                    }
                }
                starts[key] = version to job
                job.invokeOnCompletion {
                    synchronized(starts) { if (starts[key]?.second === job) starts.remove(key) }
                }
                scheduled.getOrThrow()
            }
        }

        fun ensurePeriodic(context: Context) = RefreshPlan.QUOTA.schedule(context)

        fun stopPeriodic(context: Context) {
            RefreshPlan.QUOTA.schedule(context)
        }

        fun enqueue(context: Context) {
            if (!Part.AI.enabled(context)) return
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    "quota_document_refresh",
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<QuotaRefreshWorker>()
                        .addTag("part-" + Part.AI.name)
                        .build(),
                )
        }

        internal fun scheduleRedraw(context: Context, resetAt: Long?, afterReset: Boolean = false) {
            val wm = WorkManager.getInstance(context)
            if (!Part.AI.enabled(context)) {
                wm.cancelUniqueWork(REDRAW_WORK)
                return
            }
            if (resetAt == null) {
                if (!afterReset) wm.cancelUniqueWork(REDRAW_WORK)
                return
            }
            if (resetAt !in 1..Long.MAX_VALUE / 1000L) return
            val delay = (resetAt * 1000 - System.currentTimeMillis()).coerceAtLeast(0L)
            val request = OneTimeWorkRequestBuilder<QuotaRefreshWorker>()
                .setInputData(workDataOf("redraw" to true))
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .addTag("part-" + Part.AI.name)
                .build()
            // A reset redraw appends the next boundary without cancelling its own work.
            val policy = if (afterReset) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            wm.enqueueUniqueWork(REDRAW_WORK, policy, request)
        }
    }
}
