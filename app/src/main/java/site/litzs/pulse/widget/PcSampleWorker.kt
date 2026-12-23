package site.litzs.pulse.widget

import android.content.Context
import androidx.glance.appwidget.updateAll
import androidx.work.*
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import site.litzs.pulse.data.*

internal const val PC_SAMPLE_PENDING = "已请求 · 等待电脑采样"

class PcSampleWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    companion object {
        private fun identity(profile: Pairing): String =
            MessageDigest.getInstance("SHA-256")
                .digest(profile.encoded().toByteArray())
                .joinToString("") { "%02x".format(it) }

        fun stop(context: Context, profile: Pairing) {
            WorkManager.getInstance(context).cancelUniqueWork("pc-sample-" + identity(profile))
        }

        fun enqueue(context: Context, profile: Pairing, attempt: Long? = null) {
            if (
                !site.litzs.pulse.data.Part.TOOLS.enabled(context) ||
                    !site.litzs.pulse.data.Part.DEVICES.enabled(context)
            )
                return
            val key = identity(profile)
            val request =
                OneTimeWorkRequestBuilder<PcSampleWorker>()
                    .setInputData(
                        workDataOf(
                            "profile" to key,
                            "created" to System.currentTimeMillis(),
                            "attempt" to (attempt ?: -1L),
                        )
                    )
                    .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("pc-sample-" + key, ExistingWorkPolicy.KEEP, request)
        }
    }

    private suspend fun <T> retryRead(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: PulseServiceError) {
            throw e
        } catch (_: IOException) {
            delay(650)
            block()
        }
    }

    override suspend fun doWork(): Result {
        val attempt = inputData.getLong("attempt", -1L)
        suspend fun finishWidget(ok: Boolean) {
            if (attempt >= 0L) {
                WidgetRefresh.complete(
                    applicationContext,
                    "DEVICES",
                    ok,
                    System.currentTimeMillis() / 1000,
                    attempt,
                )
                runCatching { RemoteWidget().updateAll(applicationContext) }
            }
        }
        if (
            !site.litzs.pulse.data.Part.TOOLS.enabled(applicationContext) ||
                !site.litzs.pulse.data.Part.DEVICES.enabled(applicationContext)
        ) {
            finishWidget(false)
            return Result.success()
        }
        val repo = SettingsRepository(applicationContext)
        val settings = repo.current()
        val profile =
            settings.pairing
                ?: run {
                    finishWidget(false)
                    return Result.success()
                }
        if (identity(profile) != inputData.getString("profile")) {
            finishWidget(false)
            return Result.success()
        }
        val widget = RemoteWidget()
        val deadline = inputData.getLong("created", 0L) + 112_000
        suspend fun note(message: String) {
            repo.sampleNote(profile, message)
            widget.updateAll(applicationContext)
        }
        try {
            if (System.currentTimeMillis() >= deadline) {
                note("上次请求已超时")
                finishWidget(false)
                return Result.success()
            }
            val fleet = retryRead { PulseService.nodes(profile) }
            repo.saveFleet(profile, fleet)
            val device = Fleet.parse(fleet).desktop?.id.orEmpty().ifEmpty { profile.rustdesk }
            val job = retryRead { PulseService.requestSample(profile, device) }
            note(PC_SAMPLE_PENDING)
            var reachable = true
            while (System.currentTimeMillis() < deadline) {
                delay(3500)
                if (repo.current().pairing != profile) {
                    finishWidget(false)
                    return Result.success()
                }
                val status =
                    try {
                        PulseService.sampleStatus(profile, job).also { reachable = true }
                    } catch (e: PulseServiceError) {
                        throw e
                    } catch (_: IOException) {
                        reachable = false
                        continue
                    }
                when (status) {
                    "complete" -> {
                        val raw = retryRead { PulseService.nodes(profile) }
                        require(Fleet.parse(raw).pcMetrics?.id == device) { "未收到电脑读数" }
                        repo.saveFleet(profile, raw)
                        note("")
                        finishWidget(true)
                        return Result.success()
                    }
                    "queued",
                    "dispatched" -> Unit
                    "expired" -> break
                    else -> {
                        note("电脑采样失败")
                        finishWidget(false)
                        return Result.success()
                    }
                }
            }
            note(if (reachable) "电脑未响应 · 保留上次读数" else "网络未连通 · 保留上次读数")
            finishWidget(false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            note(
                when (e) {
                    is PulseServiceError,
                    is IllegalArgumentException -> e.localizedMessage ?: "采样请求未完成"
                    else -> "监控服务暂未连通"
                }
            )
            finishWidget(false)
        }
        return Result.success()
    }
}
