package site.litzs.pulse.widget

import android.content.Context
import java.security.MessageDigest
import org.json.JSONObject
import site.litzs.pulse.data.Pairing

internal enum class PcSampleRunStatus { RUNNING, DONE, FAILED }

internal data class PcSampleRun(
    val sessionId: Long,
    val profileKey: String,
    val createdAt: Long,
    val deadlineAt: Long,
    val status: PcSampleRunStatus = PcSampleRunStatus.RUNNING,
    val inputAttempt: Long? = null,
    val waiterAttempt: Long? = null,
    val finishedAt: Long = 0L,
    val resultOk: Boolean? = null,
)

internal enum class PcSampleEnqueueOutcome {
    STARTED,
    ATTACHED,
    ALREADY_RUNNING,
    COMPLETED,
    FAILED,
    REJECTED,
}

internal data class PcSampleEnqueueResult(
    val outcome: PcSampleEnqueueOutcome,
    val sessionId: Long = 0L,
    val resultOk: Boolean? = null,
)

internal data class PcSampleRunFinish(
    val resultOk: Boolean,
    val waiterAttempt: Long?,
    val waiterCompleted: Boolean,
)

/**
 * One physical PC sample request per profile identity with attached waiters.
 * A widget waiter can join an App-started run, and a stale timed-out run is
 * replaced by a new session instead of being silently kept by WorkManager.
 */
internal object PcSampleCoordinator {
    internal const val DEADLINE_MS = 112_000L
    private const val PREFS = "pc_sample_runs"
    private const val RUN_PREFIX = "run:"
    private const val NEXT_ID = "next_id"
    private val lock = Any()

    internal fun profileKey(profile: Pairing): String =
        MessageDigest.getInstance("SHA-256")
            .digest(profile.encoded().toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun encode(run: PcSampleRun): String =
        JSONObject()
            .put("session", run.sessionId)
            .put("profile", run.profileKey)
            .put("created", run.createdAt)
            .put("deadline", run.deadlineAt)
            .put("status", run.status.name)
            .put("inputAttempt", run.inputAttempt ?: -1L)
            .put("waiterAttempt", run.waiterAttempt ?: -1L)
            .put("finished", run.finishedAt)
            .put("resultOk", run.resultOk?.toString().orEmpty())
            .toString()

    private fun decode(raw: String): PcSampleRun? =
        runCatching {
            val obj = JSONObject(raw)
            val resultRaw = obj.optString("resultOk", "")
            PcSampleRun(
                sessionId = obj.getLong("session"),
                profileKey = obj.getString("profile"),
                createdAt = obj.getLong("created"),
                deadlineAt = obj.getLong("deadline"),
                status = PcSampleRunStatus.valueOf(obj.getString("status")),
                inputAttempt = obj.optLong("inputAttempt", -1L).takeIf { it >= 0L },
                waiterAttempt = obj.optLong("waiterAttempt", -1L).takeIf { it >= 0L },
                finishedAt = obj.optLong("finished", 0L),
                resultOk =
                    when (resultRaw) {
                        "true" -> true
                        "false" -> false
                        else -> null
                    },
            )
        }.getOrNull()

    private fun read(context: Context, key: String): PcSampleRun? =
        prefs(context).getString(RUN_PREFIX + key, null)?.let(::decode)

    private fun write(context: Context, key: String, run: PcSampleRun?) {
        val edit = prefs(context).edit()
        if (run == null) edit.remove(RUN_PREFIX + key)
        else edit.putString(RUN_PREFIX + key, encode(run))
        edit.apply()
    }

    private fun abandonWaiter(context: Context, attempt: Long?) {
        if (attempt != null) WidgetRefresh.abandon(context, "DEVICES", attempt)
    }

    internal fun current(context: Context, key: String): PcSampleRun? =
        synchronized(lock) { read(context, key) }

    internal fun waiter(context: Context, key: String, sessionId: Long): Long? =
        synchronized(lock) {
            read(context, key)?.takeIf {
                it.sessionId == sessionId && it.status == PcSampleRunStatus.RUNNING
            }?.waiterAttempt
        }

    internal fun owns(context: Context, key: String, sessionId: Long): Boolean =
        synchronized(lock) {
            read(context, key)?.let {
                it.sessionId == sessionId && it.status == PcSampleRunStatus.RUNNING
            } == true
        }

    internal fun isLiveSession(context: Context, key: String, sessionId: Long, nowMs: Long): Boolean =
        synchronized(lock) {
            read(context, key)?.let {
                it.sessionId == sessionId &&
                    it.status == PcSampleRunStatus.RUNNING &&
                    nowMs <= it.deadlineAt
            } == true
        }

    internal fun isLiveRun(context: Context, key: String, nowMs: Long): Boolean =
        synchronized(lock) {
            read(context, key)?.let {
                it.status == PcSampleRunStatus.RUNNING && nowMs <= it.deadlineAt
            } == true
        }

    // REPLACE is by profile, not session. Order the actual submission with
    // request/cancel. The caller prepares the request and awaits its result outside.
    internal fun <T : Any> submitIfCurrent(
        context: Context,
        run: PcSampleRun,
        submit: () -> T,
    ): T? = synchronized(lock) {
        val current = read(context, run.profileKey) ?: return@synchronized null
        // Attaching a waiter may change the record without replacing the session.
        if (current.sessionId != run.sessionId || current.status != PcSampleRunStatus.RUNNING ||
            System.currentTimeMillis() > current.deadlineAt
        ) return@synchronized null
        submit()
    }

    internal fun request(
        context: Context,
        key: String,
        inputAttempt: Long?,
        waiterAttempt: Long?,
        requestedAtMs: Long,
        nowMs: Long,
    ): PcSampleEnqueueResult =
        synchronized(lock) {
            val app = context.applicationContext
            val p = prefs(app)
            val existing = read(app, key)
            var decision: PcSampleEnqueueResult? = null
            if (existing != null) {
                when (existing.status) {
                    PcSampleRunStatus.RUNNING -> {
                        if (nowMs <= existing.deadlineAt) {
                            if (waiterAttempt == null) {
                                decision =
                                    PcSampleEnqueueResult(
                                        PcSampleEnqueueOutcome.ALREADY_RUNNING,
                                        existing.sessionId,
                                    )
                            } else if (existing.waiterAttempt == null) {
                                write(app, key, existing.copy(waiterAttempt = waiterAttempt))
                                decision =
                                    PcSampleEnqueueResult(
                                        PcSampleEnqueueOutcome.ATTACHED,
                                        existing.sessionId,
                                    )
                            } else if (existing.waiterAttempt == waiterAttempt) {
                                decision =
                                    PcSampleEnqueueResult(
                                        PcSampleEnqueueOutcome.ATTACHED,
                                        existing.sessionId,
                                    )
                            } else {
                                abandonWaiter(app, existing.waiterAttempt)
                            }
                        } else if (existing.waiterAttempt != waiterAttempt) {
                            abandonWaiter(app, existing.waiterAttempt)
                        }
                    }
                    PcSampleRunStatus.DONE,
                    PcSampleRunStatus.FAILED -> {
                        if (waiterAttempt != null && existing.finishedAt >= requestedAtMs) {
                            decision =
                                PcSampleEnqueueResult(
                                    PcSampleEnqueueOutcome.COMPLETED,
                                    existing.sessionId,
                                    existing.resultOk,
                                )
                        }
                    }
                }
            }
            if (decision != null) {
                decision!!
            } else {
                val nextId = p.getLong(NEXT_ID, 0L) + 1L
                p.edit().putLong(NEXT_ID, nextId).apply()
                val run =
                    PcSampleRun(
                        sessionId = nextId,
                        profileKey = key,
                        createdAt = nowMs,
                        deadlineAt = nowMs + DEADLINE_MS,
                        status = PcSampleRunStatus.RUNNING,
                        inputAttempt = inputAttempt ?: waiterAttempt,
                        waiterAttempt = waiterAttempt,
                    )
                write(app, key, run)
                PcSampleEnqueueResult(PcSampleEnqueueOutcome.STARTED, nextId)
            }
        }

    internal fun invalidateRunning(context: Context, key: String, sessionId: Long): Boolean =
        synchronized(lock) {
            val run = read(context, key)
            if (run != null && run.sessionId == sessionId && run.status == PcSampleRunStatus.RUNNING) {
                write(context, key, null)
                true
            } else false
        }

    internal fun abortStart(context: Context, key: String, sessionId: Long): Long? =
        synchronized(lock) {
            val run = read(context, key)
            if (run != null && run.sessionId == sessionId && run.status == PcSampleRunStatus.RUNNING) {
                write(context, key, null)
                abandonWaiter(context, run.waiterAttempt)
                run.waiterAttempt
            } else null
        }

    internal fun cancel(
        context: Context,
        key: String,
        sessionId: Long? = null,
        cancelWork: () -> Unit = {},
    ): Boolean =
        synchronized(lock) {
            val run = read(context, key)
            if (sessionId != null && run?.sessionId != sessionId) return@synchronized false
            if (run?.status == PcSampleRunStatus.RUNNING) {
                abandonWaiter(context, run.waiterAttempt)
            }
            if (run != null) write(context, key, null)
            // Explicit stop must also cancel legacy work without a saved run.
            cancelWork()
            run != null
        }

    internal fun cancelAll(context: Context, cancelWork: (String) -> Unit = {}): Set<String> =
        synchronized(lock) {
            val app = context.applicationContext
            val p = prefs(app)
            val keys =
                p.all.keys
                    .filter { it.startsWith(RUN_PREFIX) }
                    .map { it.removePrefix(RUN_PREFIX) }
            val edit = p.edit()
            for (key in keys) {
                val run = read(app, key)
                if (run?.status == PcSampleRunStatus.RUNNING) {
                    abandonWaiter(app, run.waiterAttempt)
                }
                edit.remove(RUN_PREFIX + key)
            }
            edit.apply()
            // A new session must not submit under this name before its old
            // cancellation has been dispatched. Never wait for cancellation here.
            keys.forEach(cancelWork)
            keys.toSet()
        }

    internal fun finish(
        context: Context,
        key: String,
        sessionId: Long,
        ok: Boolean,
        nowMs: Long,
        waiterAllowed: (Long) -> Boolean,
    ): PcSampleRunFinish? =
        synchronized(lock) {
            val app = context.applicationContext
            val run = read(app, key)
            if (run == null || run.sessionId != sessionId || run.status != PcSampleRunStatus.RUNNING) {
                null
            } else {
                val resultOk = ok && nowMs <= run.deadlineAt
                val waiter = run.waiterAttempt
                var waiterCompleted = false
                if (waiter != null) {
                    val nowSec = nowMs / 1000L
                    val allowed =
                        waiterAllowed(waiter) &&
                            WidgetRefresh.active(app, "DEVICES", waiter, nowSec)
                    if (allowed) {
                        WidgetRefresh.complete(app, "DEVICES", resultOk, nowSec, waiter)
                        waiterCompleted = true
                    } else {
                        abandonWaiter(app, waiter)
                    }
                }
                write(
                    app,
                    key,
                    run.copy(
                        status =
                            if (resultOk) PcSampleRunStatus.DONE else PcSampleRunStatus.FAILED,
                        waiterAttempt = null,
                        finishedAt = nowMs,
                        resultOk = resultOk,
                    ),
                )
                PcSampleRunFinish(resultOk, waiter, waiterCompleted)
            }
        }
}
