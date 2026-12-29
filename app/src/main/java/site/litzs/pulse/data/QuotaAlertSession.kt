package site.litzs.pulse.data

import android.content.Context
import java.util.UUID

/** A lost grant is terminal. A changing local snapshot is retried without claiming success. */
internal sealed interface QuotaBaseline {
    data object Retired : QuotaBaseline
    data object Ready : QuotaBaseline
    data object Retry : QuotaBaseline
    data object Rejected : QuotaBaseline
    class Read(val provider: AiProvider?) : QuotaBaseline
}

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
        val document = sub.source == QUOTA_DOCUMENT_SOURCE
        val refreshable = if (document) {
            settings.quotaDocument.isNotBlank() && settings.quotaDocumentRows?.contains(quotaDigest(sub.id)) != false
        } else sub.id == AiProvider.CODEX.id || connected.any { it.id == sub.id }
        val key = quotaWatchKey(
            account, sub.id, generation, settings.quotaDocument.takeIf { document }, settings.quotaDocumentEpoch,
        )
        val label = sub.name.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }
            .trim().take(48).ifBlank { "AI 账号" }
        val name = if ((names[sub.name] ?: 0) > 1) "$label · ${index + 1}" else label
        QuotaMeter(
            sub, key, name, generation,
            visible = sub.id !in settings.hiddenSubscriptions &&
                (sub.id !in disconnected || sub.source == QUOTA_DOCUMENT_SOURCE),
            failed = sub.id in settings.quotaFailures,
            now = now,
            minimum = store.minimum,
            canMonitor = refreshable,
        )
    }.associateBy { it.key }

    private val watches = store.read().toMutableMap()

    init {
        if (store.defaults.enabled) {
            watches.putAll(store.migrate(account, meters.values))
            QuotaNotice.cancelLegacy(app)
        }
        for ((key, saved) in watches.toMap()) {
            val watch = saved.onDay(dayStart)
            val meter = meters[key]
            if (meter == null || watch.empty) {
                cancel(key)
                watches.remove(key)
            } else if (!meter.visible || (!meter.canMonitor && (watch.task != null || watch.daily != null))) {
                if (!watch.paused) cancel(key)
                watches[key] = watch.pause(now)
            } else {
                if (saved.daily != watch.daily) QuotaNotice.cancel(app, key, QuotaNoticeKind.DAILY)
                watches[key] = watch.copy(paused = false)
            }
        }
    }

    fun persist(): Boolean = store.write(
        watches, watches.any { (key, watch) -> watch.active && !watch.paused && meters[key]?.visible == true },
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

    fun baseline(key: String, version: String, retry: Boolean): QuotaBaseline {
        val meter = meters[key]?.takeIf { it.visible && it.canMonitor } ?: return QuotaBaseline.Retired
        val watch = watches[key] ?: return QuotaBaseline.Retired
        if (version.isBlank() || version != watch.captureVersion || watch.paused) return QuotaBaseline.Retired
        if (watch.captureSince == 0L) return QuotaBaseline.Ready
        if (watch.captureFailed && !retry) return QuotaBaseline.Retired
        if ((meter.sample(watch)?.at ?: 0L) >= watch.captureSince) {
            evaluate(only = key)
            return QuotaBaseline.Ready
        }
        if (retry && (watch.captureFailed || now - watch.captureSince > QUOTA_CAPTURE_MAX_WAIT)) {
            watches[key] = watch.copy(captureSince = now, captureFailed = false)
        }
        if (meter.subscription.source == QUOTA_DOCUMENT_SOURCE) return QuotaBaseline.Read(null)
        val provider = AiProvider.entries.firstOrNull { it.id == meter.subscription.id }
        return if (provider == null) QuotaBaseline.Retired else QuotaBaseline.Read(provider)
    }

    fun evaluate(only: String? = null, pendingOnly: Boolean = false) {
        for ((key, watch) in watches.toMap()) {
            if (!current()) return
            if (only != null && only != key) continue
            val meter = meters[key]?.takeIf { it.visible && watch.active && !watch.paused } ?: continue
            // A permission retry never advances usage. The stored goal already belongs to
            // this grant, account and window, with yesterday's daily counter retired above.
            val sample = if (pendingOnly) null else meter.sample(watch)
            val captured = watch.captureSince > 0L && (sample?.at ?: 0L) >= watch.captureSince
            fun advance(tracker: QuotaUsage?, kind: QuotaNoticeKind): QuotaUsage? {
                if (tracker == null || (tracker.done && kind == QuotaNoticeKind.TASK)) return tracker
                val next = tracker.observe(sample)
                return if (next.pending) deliverUsage(meter, next, kind) else next
            }
            watches[key] = watch.copy(
                task = advance(watch.task, QuotaNoticeKind.TASK),
                daily = advance(watch.daily, QuotaNoticeKind.DAILY),
                lowState = if (pendingOnly && watch.lowState.low.isEmpty()) watch.lowState
                    else watch.low?.let { low(meter, it, watch.lowState) } ?: QuotaAlertState(),
                captureSince = if (captured) 0L else watch.captureSince,
                captureFailed = !captured && watch.captureFailed,
            )
        }
    }

    private fun deliverUsage(
        meter: QuotaMeter,
        next: QuotaUsage,
        kind: QuotaNoticeKind,
    ): QuotaUsage {
        val period = if (kind == QuotaNoticeKind.TASK) "本次" else "今天"
        val text = "设定 ${next.target}%，${period}已用 ${quotaPercent(next.used)}"
        val delivered = notify(meter, kind, kind.label, text, next.previous?.at ?: 0L)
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

    private fun notify(
        meter: QuotaMeter, kind: QuotaNoticeKind, title: String, text: String,
        dataTime: Long = meter.subscription.measuredAt ?: 0L,
    ): Boolean {
        if (!current()) return false
        val blocked = QuotaNotice.post(app, meter.key, kind, "${meter.name} · $title", text)
        if (!current()) {
            QuotaNotice.cancel(app, meter.key, kind)
            return false
        }
        record(meter, title, blocked?.outcome ?: AlertOutcome.SUBMITTED, blocked?.detail ?: text, dataTime)
        return blocked == null
    }

    /** Store the opaque key, resolving the label only while the same subscription is visible. */
    private fun record(
        meter: QuotaMeter, title: String, outcome: AlertOutcome, detail: String,
        dataTime: Long = meter.subscription.measuredAt ?: 0L,
    ) {
        AlertRecordStore.append(
            app, AlertKind.QUOTA, account, "${meter.key}/$title", outcome, detail,
            dataTime = dataTime, attemptTime = now,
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
