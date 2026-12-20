package site.litzs.pulse.ops

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.SettingsRepository

/** Runs only a safe background refresh; rechecks every current gate before touching EDGE. */
class OpsWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        try {
            if (!Part.DEVICES.enabled(app)) return Result.success()
            val prefs = OpsPrefsStore.read(app)
            if (!prefs.enabled || !OpsScheduler.backgroundNeeded(app, prefs)) {
                OpsScheduler.cancel(app)
                return Result.success()
            }
            val settings = SettingsRepository(app).current()
            if (!OpsRuntime.isAuthorized(settings)) {
                OpsScheduler.cancel(app)
                return Result.success()
            }
            OpsRuntime.refresh(app)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
        return Result.success()
    }
}
