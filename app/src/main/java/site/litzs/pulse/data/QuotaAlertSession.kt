package site.litzs.pulse.data

import android.content.Context
import java.util.UUID

/** One validated, serialized pass over the current subscriptions. Never retains credentials. */
internal class QuotaAlertSession(
    private val app: Context,
    private val account: String,
    settings: SettingsState,
    connected: Set<AiProvider>,
    private val store: QuotaWatchStore,
    private val now: Long,
    private val current: () -> Boolean,
) {
    private val dayStart = quotaDayStart(now)
    private val names = settings.visibleSubscriptions.groupingBy { it.name }.eachCount()
    private val disconnected = AiProvider.entries.filter { it.requiresKey && it !in connected }.map { it.id }
    private val meters = settings.subscriptions.mapIndexed { index, sub ->
        val generation = settings.quotaAlertGenerations[sub.id] ?: 0L
        val origin = if (sub.source == QUOTA_DOCUMENT_SOURCE) "file\n" + settings.quotaDocument else "app"
        val id = quotaAlertSubscriptionHash(sub.id, generation)
        val label = sub.name.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }
            .trim().take(48).ifBlank { "AI 账号" }
        val name = if ((names[sub.name] ?: 0) > 1) "$label · ${index + 1}" else label
        QuotaMeter(
            sub, quotaDigest("$account\n$id\n$origin"), name, generation,
            visible = sub.id !in settings.hiddenSubscriptions &&
                (sub.id !in disconnected || sub.source == QUOTA_DOCUMENT_SOURCE),
            failed = sub.id in settings.quotaFailures,
            now = now,
            minimum = store.minimum,
        )
    }.associateBy { it.key }

    private val watches = store.read().toMutableMap()

    init {
        if (store.defaults.enabled) {
            watches.putAll(store.migrate(account, meters.values))
            QuotaNotice.cancelLegacy(app)
        }
        for ((key, watch) in watches.toMap()) {
            val meter = meters[key]
            if (meter == null) {
                cancel(key)
                watches.remove(key)
            } else if (!meter.visible) {
                if (!watch.paused) cancel(key)
                watches[key] = watch.pause(now)
            } else {
                val today = watch.daily?.onDay(dayStart)
                if (today != watch.daily) QuotaNotice.cancel(app, key, QuotaNoticeKind.DAILY)
                watches[key] = watch.copy(daily = today, paused = false)
            }
        }
    }

    fun persist(): Boolean = store.write(
        watches, watches.any { (key, watch) -> watch.active && meters[key]?.visible == true },
    )

    private fun cancel(key: String) {
        QuotaNoticeKind.entries.forEach { QuotaNotice.cancel(app, key, it) }
    }

    fun accounts() = meters.values.filter { it.visible }.map { it.project(watches[it.key] ?: QuotaWatch(), dayStart) }

    fun save(next: QuotaAlertAccount, restartTask: Boolean): String {
        val meter = meters[next.key]?.takeIf { it.visible } ?: error("账号已改变，请重新选择")
        val prior = watches[meter.key] ?: QuotaWatch()
        val watch = meter.edit(prior, next, restartTask, now, dayStart, UUID.randomUUID().toString())
        if (prior.low != watch.low) QuotaNotice.cancel(app, meter.key, QuotaNoticeKind.LOW)
        if (prior.task != watch.task || restartTask) QuotaNotice.cancel(app, meter.key, QuotaNoticeKind.TASK)
        if (prior.daily != null && (watch.daily == null || prior.windowHash != watch.windowHash)) {
            QuotaNotice.cancel(app, meter.key, QuotaNoticeKind.DAILY)
        }
        if (watch.empty) watches.remove(meter.key) else watches[meter.key] = watch
        return watch.captureVersion
    }

    fun baseline(key: String, version: String, requestedAt: Long? = null): Subscription? {
        val meter = meters[key]?.takeIf { it.visible } ?: return null
        val watch = watches[key] ?: return null
        if ((watch.task?.done != false && watch.daily == null) ||
            version.isBlank() || version != watch.captureVersion) return null
        if (requestedAt != null && (meter.sample(watch)?.at ?: 0L) >= requestedAt) return null
        return meter.subscription
    }

    fun evaluate(only: String? = null) {
        for ((key, watch) in watches.toMap()) {
            if (!current()) return
            if (only != null && only != key) continue
            val meter = meters[key]?.takeIf { it.visible && watch.active } ?: continue
            val sample = meter.sample(watch)
            watches[key] = watch.copy(
                task = watch.task?.let { usage(meter, it, sample, QuotaNoticeKind.TASK) },
                daily = watch.daily?.let { usage(meter, it, sample, QuotaNoticeKind.DAILY) },
                lowState = watch.low?.let { low(meter, it, watch.lowState) } ?: QuotaAlertState(),
            )
        }
    }

    private fun usage(
        meter: QuotaMeter,
        previous: QuotaUsage,
        sample: QuotaSample?,
        kind: QuotaNoticeKind,
    ): QuotaUsage {
        if ((previous.done && kind == QuotaNoticeKind.TASK) || sample == null || sample.at < previous.since ||
            sample.at < (previous.previous?.at ?: 0L)) return previous
        val next = previous.observe(sample)
        if (next.done || next.used + 1e-9 < next.target) return next
        val period = if (kind == QuotaNoticeKind.TASK) "本次" else "今天"
        val text = "设定 ${next.target}%，${period}已用 ${quotaPercent(next.used)}"
        val delivered = notify(meter, kind, kind.label, text)
        return next.copy(done = delivered)
    }

    private fun low(meter: QuotaMeter, threshold: Int, previous: QuotaAlertState): QuotaAlertState {
        val sub = meter.subscription
        val scan = scanQuotaAlerts(
            listOf(sub), if (meter.failed) setOf(sub.id) else emptySet(),
            now, threshold, minMeasuredAt = store.minimum, generations = mapOf(sub.id to meter.generation),
        )
        val blocked = if (scan.low.isNotEmpty() || previous.low.isNotEmpty()) QuotaNotice.blocked(app) else null
        val plan = planQuotaAlert(previous, account, QuotaAlertPrefs(true, threshold), scan, blocked == null)
        return when (plan.action) {
            QuotaAlertAction.POST_LOW -> {
                val text = "剩余额度已低至 ${threshold}% 或以下"
                if (notify(meter, QuotaNoticeKind.LOW, "低余量", text)) plan.state
                else plan.state.copy(noticeState = "none")
            }
            QuotaAlertAction.POST_RECOVERY -> {
                if (notify(meter, QuotaNoticeKind.LOW, "额度恢复", "此前偏低的额度已恢复")) plan.state
                else previous
            }
            QuotaAlertAction.CLEAR -> {
                QuotaNotice.cancel(app, meter.key, QuotaNoticeKind.LOW)
                QuotaAlertState()
            }
            QuotaAlertAction.NONE -> {
                val recovery = previous.noticeState == "open" && scan.low.isEmpty() &&
                    previous.low.all { it.substringBeforeLast(':') in scan.measured }
                if (blocked != null && (recovery || (scan.low.isNotEmpty() && previous.noticeState != "open"))) {
                    record(meter, if (recovery) "额度恢复" else "低余量", blocked.outcome, blocked.detail)
                } else if (previous.noticeState == "open" && scan.unavailable.isNotEmpty()) {
                    record(meter, "低余量", AlertOutcome.SKIPPED_UNAVAILABLE, "暂无有效读数，保留上次状态")
                }
                plan.state
            }
        }
    }

    private fun notify(meter: QuotaMeter, kind: QuotaNoticeKind, title: String, text: String): Boolean {
        if (!current()) return false
        val blocked = QuotaNotice.post(app, meter.key, kind, "${meter.name} · $title", text)
        if (!current()) {
            QuotaNotice.cancel(app, meter.key, kind)
            return false
        }
        record(meter, title, blocked?.outcome ?: AlertOutcome.SUBMITTED, blocked?.detail ?: text)
        return blocked == null
    }

    /** Store the opaque key, resolving the label only while the same subscription is visible. */
    private fun record(meter: QuotaMeter, title: String, outcome: AlertOutcome, detail: String) {
        AlertRecordStore.append(
            app, AlertKind.QUOTA, account, "${meter.key}/$title", outcome, detail,
            dataTime = meter.subscription.measuredAt ?: 0L, attemptTime = now,
            active = { current() && watches[meter.key]?.active == true },
        )
    }

    fun records(): List<AlertRecord> {
        if (watches.none { (key, _) -> meters[key]?.visible == true }) return emptyList()
        return AlertRecordStore.read(app, AlertKind.QUOTA, account).mapNotNull { record ->
            if ('/' !in record.source) return@mapNotNull record
            val meter = meters[record.source.substringBefore('/')]?.takeIf { it.visible }
                ?: return@mapNotNull null
            record.copy(source = "${meter.name} · " + record.source.substringAfter('/'))
        }
    }
}
