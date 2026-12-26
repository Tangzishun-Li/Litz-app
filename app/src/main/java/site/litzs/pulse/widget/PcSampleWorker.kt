package site.litzs.pulse.widget

import android.content.Context
import androidx.glance.appwidget.updateAll
import androidx.work.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.*

internal const val PC_SAMPLE_PENDING = "已请求 · 等待电脑采样"

internal suspend fun pcSampleCommitAllowed(
    context: Context,
    repository: SettingsRepository,
    profile: Pairing,
    scope: QuotaScope,
    requestRevision: Int,
    attempt: Long?,
): Boolean =
    repository.fleetCommitAllowed(profile, scope, requestRevision, attempt) &&
        site.litzs.pulse.data.Part.TOOLS.enabled(context)

/**
 * Stored pending text expires with its coordinator run; an old screenshot of
 * the waiting note must not outlive the request deadline.
 */
internal fun pcSampleNote(
    context: Context,
    settings: SettingsState,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val note = settings.sampleNote
    if (note != PC_SAMPLE_PENDING) return note
    val profile = settings.pairing ?: return ""
    val key = PcSampleCoordinator.profileKey(profile)
    return if (PcSampleCoordinator.isLiveRun(context, key, nowMs)) note else ""
}

/**
 * Finalizes a tracked worker run. Validation is supplied as a live condition
 * and the coordinator reads the current waiter under its lock; a widget click
 * attaching between worker checks must not be rejected by a stale snapshot.
 */
internal suspend fun finishTrackedPcSample(
    context: Context,
    repository: SettingsRepository,
    profile: Pairing,
    scope: QuotaScope,
    inputProfileKey: String,
    sessionId: Long,
    requestRevision: Int,
    requestAttempt: Long?,
    ok: Boolean,
    identityAllowed: Boolean = true,
    beforeFinish: suspend () -> Unit = {},
): PcSampleRunFinish? {
    val baseAllowed =
        identityAllowed &&
            Part.DEVICES.enabled(context) &&
            Part.TOOLS.enabled(context) &&
            Part.revision.value == requestRevision &&
            pcSampleCommitAllowed(
                context,
                repository,
                profile,
                scope,
                requestRevision,
                requestAttempt,
            )
    beforeFinish()
    val nowMs = System.currentTimeMillis()
    return PcSampleCoordinator.finish(
        context,
        inputProfileKey,
        sessionId,
        ok && baseAllowed,
        nowMs,
    ) { _ -> baseAllowed }
}

class PcSampleWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    companion object {
        internal fun workName(key: String) = "pc-sample-$key"

        internal fun profileKey(profile: Pairing): String =
            PcSampleCoordinator.profileKey(profile)

        private fun workRequest(run: PcSampleRun): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<PcSampleWorker>()
                .setInputData(
                    workDataOf(
                        "profile" to run.profileKey,
                        "created" to run.createdAt,
                        "attempt" to (run.inputAttempt ?: -1L),
                        "session" to run.sessionId,
                    )
                )
                .build()

        // Both entry points use this final, synchronous handoff. Only the call
        // to enqueueUniqueWork belongs inside the coordinator's session check.
        internal fun <T : Any> submitWork(
            app: Context,
            name: String,
            run: PcSampleRun,
            enqueue: (String, ExistingWorkPolicy, OneTimeWorkRequest) -> T,
        ): Pair<OneTimeWorkRequest, T>? {
            val request = workRequest(run)
            val operation = PcSampleCoordinator.submitIfCurrent(app, run) {
                enqueue(name, ExistingWorkPolicy.REPLACE, request)
            } ?: return null
            return request to operation
        }

        private suspend fun enqueueVerified(
            context: Context,
            name: String,
            run: PcSampleRun,
        ): Boolean =
            withContext(Dispatchers.IO) {
                runCatching {
                    val app = context.applicationContext
                    val wm = WorkManager.getInstance(app)
                    val (request, operation) =
                        submitWork(app, name, run, wm::enqueueUniqueWork) ?: return@runCatching false
                    operation.result.get(2, TimeUnit.SECONDS)
                    val infos =
                        wm.getWorkInfosForUniqueWork(name)
                            .get(2, TimeUnit.SECONDS)
                    infos.any { it.id == request.id }
                }.getOrDefault(false)
            }

        fun stop(context: Context, profile: Pairing) {
            val app = context.applicationContext
            val key = profileKey(profile)
            val wm = runCatching { WorkManager.getInstance(app) }.getOrNull()
            PcSampleCoordinator.cancel(app, key) {
                runCatching { wm?.cancelUniqueWork(workName(key)) }
            }
        }

        fun cancelAll(context: Context) {
            val app = context.applicationContext
            val wm = runCatching { WorkManager.getInstance(app) }.getOrNull()
            PcSampleCoordinator.cancelAll(app) { key ->
                runCatching { wm?.cancelUniqueWork(workName(key)) }
            }
        }

        fun onAuthorizationChanged(context: Context) {
            cancelAll(context)
        }

        /**
         * Synchronous compatibility entry used by older callers. New UI calls
         * [enqueueOrAttach] so enqueue acceptance is verified and waiters attach
         * to a live request instead of relying on KEEP.
         */
        @Deprecated("Use enqueueOrAttach so enqueue acceptance and waiters are verified")
        internal fun enqueue(
            context: Context,
            profile: Pairing,
            attempt: Long? = null,
        ): PcSampleEnqueueResult {
            val app = context.applicationContext
            if (!Part.TOOLS.enabled(app) || !Part.DEVICES.enabled(app))
                return PcSampleEnqueueResult(PcSampleEnqueueOutcome.REJECTED)
            val key = profileKey(profile)
            val now = System.currentTimeMillis()
            val decision =
                PcSampleCoordinator.request(
                    app,
                    key,
                    inputAttempt = attempt,
                    waiterAttempt = attempt,
                    requestedAtMs = now,
                    nowMs = now,
                )
            if (decision.outcome != PcSampleEnqueueOutcome.STARTED) return decision
            val run =
                PcSampleCoordinator.current(app, key)?.takeIf {
                    it.sessionId == decision.sessionId &&
                        it.status == PcSampleRunStatus.RUNNING
                } ?: return PcSampleEnqueueResult(PcSampleEnqueueOutcome.FAILED)
            val ok = runCatching {
                val wm = WorkManager.getInstance(app)
                submitWork(app, workName(key), run, wm::enqueueUniqueWork) != null
            }.getOrDefault(false)
            if (!ok) {
                PcSampleCoordinator.abortStart(app, key, decision.sessionId)
                return PcSampleEnqueueResult(PcSampleEnqueueOutcome.FAILED)
            }
            return PcSampleEnqueueResult(PcSampleEnqueueOutcome.STARTED, decision.sessionId)
        }

        internal suspend fun enqueueOrAttach(
            context: Context,
            profile: Pairing,
            waiterAttempt: Long? = null,
            requestedAtMs: Long = System.currentTimeMillis(),
            nowMs: Long = System.currentTimeMillis(),
            enqueue: suspend (String, PcSampleRun) -> Boolean = { name, run ->
                enqueueVerified(context, name, run)
            },
        ): PcSampleEnqueueResult {
            val app = context.applicationContext
            if (!Part.TOOLS.enabled(app) || !Part.DEVICES.enabled(app))
                return PcSampleEnqueueResult(PcSampleEnqueueOutcome.REJECTED)
            val key = profileKey(profile)
            val decision =
                PcSampleCoordinator.request(
                    app,
                    key,
                    inputAttempt = waiterAttempt,
                    waiterAttempt = waiterAttempt,
                    requestedAtMs = requestedAtMs,
                    nowMs = nowMs,
                )
            if (decision.outcome != PcSampleEnqueueOutcome.STARTED) return decision
            val run =
                PcSampleCoordinator.current(app, key)?.takeIf {
                    it.sessionId == decision.sessionId &&
                        it.status == PcSampleRunStatus.RUNNING
                } ?: return PcSampleEnqueueResult(PcSampleEnqueueOutcome.FAILED)
            val ok = runCatching { enqueue(workName(key), run) }.getOrDefault(false)
            // An operation can acknowledge A after cancellation or after B has
            // taken the same work name. Only the matching session owns the reply.
            val after = PcSampleCoordinator.current(app, key)?.takeIf {
                it.sessionId == decision.sessionId
            } ?: return PcSampleEnqueueResult(PcSampleEnqueueOutcome.REJECTED)
            if (!ok) {
                val removedWaiter =
                    PcSampleCoordinator.abortStart(app, key, decision.sessionId)
                if (removedWaiter != null) {
                    runCatching { RemoteWidget().updateAll(app) }
                }
                return PcSampleEnqueueResult(PcSampleEnqueueOutcome.FAILED)
            }
            if (after.status != PcSampleRunStatus.RUNNING) {
                return PcSampleEnqueueResult(
                    PcSampleEnqueueOutcome.COMPLETED,
                    decision.sessionId,
                    after.resultOk,
                )
            }
            return PcSampleEnqueueResult(PcSampleEnqueueOutcome.STARTED, decision.sessionId)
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
        val submittedAttempt = inputData.getLong("attempt", -1L)
        val sessionId = inputData.getLong("session", -1L)
        val inputProfileKey = inputData.getString("profile").orEmpty()
        val tracked = sessionId > 0L
        val app = applicationContext
        val requestRevision = Part.revision.value
        val requestAttempt = submittedAttempt.takeIf { it >= 0L }
        val repo = SettingsRepository(app)
        val widget = RemoteWidget()

        fun sessionLive(): Boolean =
            !tracked ||
                PcSampleCoordinator.isLiveSession(
                    app,
                    inputProfileKey,
                    sessionId,
                    System.currentTimeMillis(),
                )

        fun sessionOwned(): Boolean =
            !tracked || PcSampleCoordinator.owns(app, inputProfileKey, sessionId)

        suspend fun cancelWidget() {
            if (tracked) {
                PcSampleCoordinator.cancel(app, inputProfileKey, sessionId)
            } else if (submittedAttempt >= 0L) {
                WidgetRefresh.abandon(app, "DEVICES", submittedAttempt)
            }
            runCatching { widget.updateAll(app) }
        }

        suspend fun finishEarlyFailure(identityAllowed: Boolean = true) {
            if (tracked) {
                PcSampleCoordinator.finish(
                    app,
                    inputProfileKey,
                    sessionId,
                    false,
                    System.currentTimeMillis(),
                ) { false }
                runCatching { widget.updateAll(app) }
            } else if (submittedAttempt >= 0L) {
                if (
                    !identityAllowed ||
                        !Part.DEVICES.enabled(app) ||
                        !Part.TOOLS.enabled(app) ||
                        Part.revision.value != requestRevision ||
                        !WidgetRefresh.active(app, "DEVICES", submittedAttempt)
                ) {
                    WidgetRefresh.abandon(app, "DEVICES", submittedAttempt)
                } else {
                    WidgetRefresh.complete(
                        app,
                        "DEVICES",
                        false,
                        System.currentTimeMillis() / 1000,
                        submittedAttempt,
                    )
                }
                runCatching { widget.updateAll(app) }
            }
        }

        if (!Part.TOOLS.enabled(app) || !Part.DEVICES.enabled(app)) {
            finishEarlyFailure()
            return Result.success()
        }
        val scope = repo.quotaScope()
        val settings = repo.current()
        val profile =
            settings.pairing
                ?: run {
                    finishEarlyFailure()
                    return Result.success()
                }
        val expectedProfileKey = profileKey(profile)

        suspend fun finishWidget(ok: Boolean, identityAllowed: Boolean = true) {
            if (tracked) {
                val finished =
                    finishTrackedPcSample(
                        context = app,
                        repository = repo,
                        profile = profile,
                        scope = scope,
                        inputProfileKey = inputProfileKey,
                        sessionId = sessionId,
                        requestRevision = requestRevision,
                        requestAttempt = requestAttempt,
                        ok = ok,
                        identityAllowed = identityAllowed,
                    )
                if (finished != null) runCatching { widget.updateAll(app) }
                return
            }
            if (submittedAttempt < 0L) return
            if (
                !Part.DEVICES.enabled(app) ||
                    !Part.TOOLS.enabled(app) ||
                    Part.revision.value != requestRevision ||
                    !identityAllowed ||
                    !WidgetRefresh.active(app, "DEVICES", submittedAttempt)
            ) {
                WidgetRefresh.abandon(app, "DEVICES", submittedAttempt)
                runCatching { widget.updateAll(app) }
                return
            }
            WidgetRefresh.complete(
                app,
                "DEVICES",
                ok,
                System.currentTimeMillis() / 1000,
                submittedAttempt,
            )
            runCatching { widget.updateAll(app) }
        }

        if (expectedProfileKey != inputProfileKey) {
            finishWidget(false, identityAllowed = false)
            return Result.success()
        }

        val deadline = inputData.getLong("created", 0L) + PcSampleCoordinator.DEADLINE_MS
        suspend fun commitAllowed(): Boolean =
            sessionLive() &&
                pcSampleCommitAllowed(
                    app,
                    repo,
                    profile,
                    scope,
                    requestRevision,
                    requestAttempt,
                )
        suspend fun note(message: String): Boolean {
            if (!sessionOwned()) return false
            val written =
                repo.sampleNote(
                    profile,
                    message,
                    scope,
                    requestRevision,
                    requestAttempt,
                )
            if (written) runCatching { widget.updateAll(app) }
            return written
        }
        suspend fun requestSampleGuarded(device: String): String? {
            if (!commitAllowed()) {
                cancelWidget()
                return null
            }
            return try {
                PulseService.requestSample(profile, device)
            } catch (e: PulseServiceError) {
                throw e
            } catch (_: IOException) {
                if (!commitAllowed()) {
                    cancelWidget()
                    return null
                }
                delay(650)
                if (!commitAllowed()) {
                    cancelWidget()
                    return null
                }
                PulseService.requestSample(profile, device)
            }
        }
        try {
            if (System.currentTimeMillis() >= deadline) {
                note("上次请求已超时")
                finishWidget(false, commitAllowed())
                return Result.success()
            }
            if (!commitAllowed()) {
                cancelWidget()
                return Result.success()
            }
            val fleet = retryRead { repo.readFleet(profile, scope, startedRevision = requestRevision, attempt = requestAttempt) }
            if (!commitAllowed()) {
                cancelWidget()
                return Result.success()
            }
            val savedFleet =
                repo.saveFleet(
                    profile,
                    fleet,
                    scope,
                    requestRevision,
                    requestAttempt,
                )
            if (!savedFleet.applied) {
                if (!commitAllowed()) {
                    cancelWidget()
                } else {
                    note("监控数据未更新")
                    finishWidget(false, commitAllowed())
                }
                return Result.success()
            }
            val device =
                Fleet.parse(fleet).desktop?.id.orEmpty().ifEmpty { profile.rustdesk }
            val job = requestSampleGuarded(device) ?: return Result.success()
            if (!note(PC_SAMPLE_PENDING)) {
                cancelWidget()
                return Result.success()
            }
            var reachable = true
            while (System.currentTimeMillis() < deadline) {
                delay(3500)
                if (!commitAllowed()) {
                    cancelWidget()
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
                        val raw = retryRead { repo.readFleet(profile, scope, startedRevision = requestRevision, attempt = requestAttempt) }
                        require(Fleet.parse(raw).pcMetrics?.id == device) {
                            "未收到电脑读数"
                        }
                        if (!commitAllowed()) {
                            cancelWidget()
                            return Result.success()
                        }
                        val saved =
                            repo.saveFleet(
                                profile,
                                raw,
                                scope,
                                requestRevision,
                                requestAttempt,
                            )
                        if (saved != FleetSaveResult.Advanced) {
                            if (!commitAllowed()) {
                                cancelWidget()
                            } else {
                                note("监控数据未更新")
                                finishWidget(false, commitAllowed())
                            }
                            return Result.success()
                        }
                        if (!commitAllowed()) {
                            cancelWidget()
                            return Result.success()
                        }
                        if (!note("")) {
                            cancelWidget()
                            return Result.success()
                        }
                        finishWidget(true, commitAllowed())
                        return Result.success()
                    }
                    "queued",
                    "dispatched" -> Unit
                    "expired" -> break
                    else -> {
                        note("电脑采样失败")
                        finishWidget(false, commitAllowed())
                        return Result.success()
                    }
                }
            }
            note(if (reachable) "电脑未响应 · 保留上次读数" else "网络未连通 · 保留上次读数")
            finishWidget(false, commitAllowed())
        } catch (e: CancellationException) {
            withContext(NonCancellable) { cancelWidget() }
            throw e
        } catch (e: Exception) {
            if (!commitAllowed()) {
                cancelWidget()
            } else {
                note(
                    when (e) {
                        is PulseServiceError,
                        is IllegalArgumentException ->
                            e.localizedMessage ?: "采样请求未完成"
                        else -> "监控服务暂未连通"
                    }
                )
                finishWidget(false, commitAllowed())
            }
        }
        return Result.success()
    }
}
