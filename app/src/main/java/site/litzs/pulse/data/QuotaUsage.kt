package site.litzs.pulse.data

import java.time.Instant
import java.time.ZoneId

/** Only this projection leaves the notification layer. Keys are scoped to the current phone grant. */
internal data class QuotaAlertAccount(
    val key: String,
    val name: String,
    val windows: List<String>,
    val window: String,
    val fresh: Boolean,
    val task: Int?,
    val daily: Int?,
    val low: Int?,
    val taskUsed: Double?,
    val dailyUsed: Double?,
    val taskDone: Boolean,
    val dailyDone: Boolean,
    internal val editVersion: String = "",
    val canMonitor: Boolean = true,
    val capturing: Boolean = false,
    val captureExpiresAt: Long = 0L,
    val captureFailed: Boolean = false,
    val captureVersion: String = "",
)

internal data class QuotaSample(val at: Long, val remaining: Double, val reset: Long?)

internal const val QUOTA_CAPTURE_MAX_WAIT = 135L

/**
 * Consecutive samples of a single percentage window. Never add a weekly and a five-hour
 * percentage together. A reset is not proof that a new window started at exactly 100%.
 */
internal data class QuotaUsage(
    val target: Int,
    val since: Long,
    val previous: QuotaSample? = null,
    val used: Double = 0.0,
    val done: Boolean = false,
) {
    val progress: Double? get() = used.takeIf { previous != null || it > 0.0 }
    val pending: Boolean get() = !done && used + 1e-9 >= target

    fun observe(sample: QuotaSample?): QuotaUsage {
        if (sample == null || sample.at < since || sample.at <= (previous?.at ?: 0L) ||
            sample.remaining !in 0.0..100.0 ||
            (sample.reset != null && sample.reset <= sample.at)) return this
        val drop = when {
            previous == null -> 0.0
            previous.reset != null && previous.reset <= sample.at -> 0.0
            else -> (previous.remaining - sample.remaining).coerceAtLeast(0.0)
        }
        return copy(previous = sample, used = used + drop)
    }

    fun onDay(dayStart: Long): QuotaUsage =
        if (since < dayStart) QuotaUsage(target, dayStart) else this

    fun rebase(now: Long): QuotaUsage = copy(previous = null, since = now)
}

internal fun quotaDayStart(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
    Instant.ofEpochSecond(now).atZone(zone).toLocalDate().atStartOfDay(zone).toEpochSecond()

internal data class QuotaWatch(
    val version: String = "",
    val windowHash: String = "",
    val task: QuotaUsage? = null,
    val daily: QuotaUsage? = null,
    val low: Int? = null,
    val lowState: QuotaAlertState = QuotaAlertState(),
    val paused: Boolean = false,
    val captureVersion: String = "",
    val captureSince: Long = 0L,
    val captureFailed: Boolean = false,
    // An explicit stop discards the goal and samples, but must not grant another notice today.
    val disabledDailySentOn: Long? = null,
) {
    val empty: Boolean get() = task == null && daily == null && low == null && disabledDailySentOn == null
    val active: Boolean get() = task?.done == false || daily != null || low != null

    fun onDay(dayStart: Long) = copy(
        daily = daily?.onDay(dayStart),
        disabledDailySentOn = disabledDailySentOn?.takeIf { it == dayStart },
    )

    fun pause(now: Long) = if (paused) this else copy(
        task = task?.let { if (it.done) it else it.rebase(now) },
        daily = daily?.onDay(quotaDayStart(now))?.rebase(now),
        lowState = QuotaAlertState(),
        paused = true,
        captureVersion = "",
        captureSince = 0L,
        captureFailed = false,
    )
}

/** A label may have disappeared temporarily. Never silently switch an active goal to another unit. */
internal class QuotaMeter(
    val subscription: Subscription,
    val key: String,
    val name: String,
    val generation: Long,
    val visible: Boolean,
    val failed: Boolean,
    private val now: Long,
    minimum: Long,
    val canMonitor: Boolean = true,
) {
    private val current = subscription.quotaReading(now, failed).windows.takeIf {
        visible && !failed && (subscription.measuredAt ?: 0L) >= minimum
    }.orEmpty()
    private val labels = subscription.windows.groupingBy { it.label }.eachCount()
        .filterValues { it == 1 }.keys.toList()

    private val hashedLabels by lazy { labels.associateBy(::quotaDigest) }

    private fun selected(watch: QuotaWatch): String =
        if (watch.windowHash.isNotEmpty()) {
            hashedLabels[watch.windowHash].orEmpty()
        } else {
            val available = current.map { it.label }.filter { it in labels }.ifEmpty { labels }
            available.firstOrNull { it == "5h" } ?: available.firstOrNull().orEmpty()
        }

    private fun sample(label: String): QuotaSample? {
        val at = subscription.measuredAt ?: return null
        val window = current.singleOrNull { it.label == label } ?: return null
        return QuotaSample(at, window.remaining, window.resetsAt)
    }

    fun sample(watch: QuotaWatch): QuotaSample? = sample(selected(watch))

    fun project(watch: QuotaWatch, dayStart: Long): QuotaAlertAccount {
        val daily = watch.daily?.onDay(dayStart)
        // A killed process or a delayed scheduler must never leave an unbounded spinner.
        val expired = watch.captureSince > 0L && now - watch.captureSince > QUOTA_CAPTURE_MAX_WAIT
        val capturing = watch.captureSince > 0L && !watch.captureFailed && !expired
        return QuotaAlertAccount(
            key, name, labels, selected(watch), sample(watch) != null,
            watch.task?.target, daily?.target, watch.low,
            watch.task?.progress, daily?.progress,
            watch.task?.done == true, daily?.done == true, watch.version,
            canMonitor = canMonitor,
            capturing = capturing,
            captureExpiresAt = if (capturing) watch.captureSince + QUOTA_CAPTURE_MAX_WAIT + 1L else 0L,
            captureFailed = watch.captureFailed || expired,
            captureVersion = watch.captureVersion,
        )
    }

    fun edit(
        prior: QuotaWatch,
        next: QuotaAlertAccount,
        restartTask: Boolean,
        now: Long,
        dayStart: Long,
        version: String,
    ): QuotaWatch {
        check(visible && next.key == key && prior.version == next.editVersion) { "提醒设置已改变，请重新打开" }
        require(listOfNotNull(next.task, next.daily, next.low).all { it in 1..100 }) {
            "请输入 1 到 100 的百分比"
        }
        val usesWindow = next.task != null || next.daily != null
        val chosen = next.window.takeIf { it in labels }
        val hash = if (usesWindow) chosen?.let(::quotaDigest) ?: prior.windowHash else ""
        val switched = hash != prior.windowHash
        val startTask = restartTask || switched || next.task != prior.task?.target
        val startDaily = switched || prior.daily == null
        val capture = (next.task != null && startTask) || (next.daily != null && startDaily)
        if (capture) {
            require(canMonitor) { "请先关联可刷新的用量来源" }
            require(chosen != null) { "请选择可用的额度周期" }
        }
        require(next.low == null || next.low == prior.low || labels.isNotEmpty()) {
            "当前账号没有百分比额度"
        }
        val reading = chosen?.let { sample(it) }
        val task = next.task?.let { target ->
            if (!startTask) prior.task
            else QuotaUsage(target, now).observe(reading)
        }
        val today = prior.daily?.onDay(dayStart)
        val deliveredToday = today?.done == true || prior.disabledDailySentOn == dayStart
        val daily = next.daily?.let { target ->
            val usage = if (startDaily) QuotaUsage(target, dayStart, done = deliveredToday)
                else checkNotNull(today).copy(target = target)
            usage.observe(reading)
        }
        return QuotaWatch(
            version, hash, task, daily, next.low,
            if (prior.low == next.low) prior.lowState else QuotaAlertState(),
            captureVersion = when {
                !usesWindow -> ""
                capture -> version
                else -> prior.captureVersion
            },
            captureSince = when {
                !usesWindow -> 0L
                capture -> now
                else -> prior.captureSince
            },
            captureFailed = usesWindow && !capture && prior.captureFailed,
            disabledDailySentOn = dayStart.takeIf { daily == null && deliveredToday },
        )
    }
}
