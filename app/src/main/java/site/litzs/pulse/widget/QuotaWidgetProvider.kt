package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

class QuotaWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        enqueue(context, ensurePeriodic = true).also { WidgetListChanges.invalidate() }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        options: Bundle,
    ) = enqueue(context)

    override fun onDisabled(context: Context) {
        WidgetListChanges.invalidate()
        QuotaRefreshWorker.stopPeriodic(context)
        QuotaRefreshWorker.scheduleRedraw(context, null)
    }

    private fun enqueue(context: Context, ensurePeriodic: Boolean = false) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                update(context)
                if (ensurePeriodic) QuotaRefreshWorker.ensurePeriodic(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val lock = Mutex()

        fun component(context: Context) = ComponentName(context, QuotaWidgetProvider::class.java)

        private fun linked(c: Context, state: SettingsState): Boolean {
            val ids = state.visibleSubscriptions.map { it.id }.toSet()
            return state.quotaDocument.isNotBlank() ||
                (state.pairing != null &&
                    (AiProvider.CODEX.id in ids ||
                        QuotaService(c).configured().any { it.id in ids }))
        }

        fun pin(context: Context, state: SettingsState): Boolean {
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported || !Part.AI.enabled(context)) return false
            val preview =
                RemoteViews(context.packageName, R.layout.widget_pin_preview).apply {
                    setImageViewBitmap(
                        R.id.pin_art,
                        Board.render(context, 320f, 148f, 310000) {
                            quota(state.visibleSubscriptions, linked(context, state), failures = state.quotaFailures)
                        },
                    )
                }
            return manager.requestPinAppWidget(
                component(context),
                Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview) },
                null,
            )
        }

        suspend fun update(context: Context) = update(context, afterReset = false)

        internal suspend fun update(context: Context, afterReset: Boolean, schedule: Boolean = true) =
            withContext(Dispatchers.IO) {
                lock.withLock {
                    val manager = AppWidgetManager.getInstance(context)
                    val ids = manager.getAppWidgetIds(component(context))
                    if (ids.isEmpty()) return@withLock
                    val state = SettingsRepository(context).current()
                    val active = Part.AI.enabled(context) && state.pairing != null
                    val canUpdate = active && linked(context, state)
                    val rows = state.visibleSubscriptions
                    val now = System.currentTimeMillis() / 1000
                    val failures = state.quotaFailures
                    val newest = rows.mapNotNull { it.measuredAt }.maxOrNull() ?: 0L
                    val notice =
                        if (canUpdate) WidgetRefresh.notice(
                            context, "AI", now, newest, staleAfter = 6 * 3600L,
                        ) else RefreshNotice(RefreshPhase.IDLE, "")
                    val descBase =
                        if (!active) "AI 订阅不可用"
                        else quotaWidgetDescription(rows, now, failures)
                    val desc =
                        if (notice.visible) descBase + "，" + notice.short else descBase
                    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    val open =
                        PendingIntent.getActivity(
                            context,
                            538,
                            Intent(context, MainActivity::class.java)
                                .setAction(
                                    if (active) Destination.AI.action
                                    else Destination.SETTINGS.action
                                ),
                            flags,
                        )
                    val refresh =
                        PendingIntent.getBroadcast(
                            context,
                            539,
                            Intent(context, QuotaRefreshReceiver::class.java),
                            flags,
                        )
                    for (id in ids) {
                        val layouts =
                            sizedLayouts(context, manager.getAppWidgetOptions(id)) { size, budget ->
                                RemoteViews(context.packageName, R.layout.shelf_widget).apply {
                                    setImageViewBitmap(
                                        R.id.shelf_art,
                                        Board.render(
                                            context, size.width, size.height, budget,
                                            notice = notice, refreshEnabled = canUpdate,
                                        ) {
                                            if (active) quota(rows, canUpdate, now, failures)
                                            else
                                                dormant(
                                                    Part.AI,
                                                    if (state.pairing == null) "请先绑定手机" else "已关闭",
                                                )
                                        },
                                    )
                                    setContentDescription(R.id.shelf_art, desc)
                                    setOnClickPendingIntent(R.id.shelf_art, open)
                                    setViewVisibility(
                                        R.id.shelf_touch,
                                        if (canUpdate) View.VISIBLE else View.GONE,
                                    )
                                    if (canUpdate) {
                                        setContentDescription(
                                            R.id.shelf_touch,
                                            if (notice.visible) "刷新 AI 订阅，${notice.short}" else "刷新 AI 订阅",
                                        )
                                        setOnClickPendingIntent(R.id.shelf_touch, refresh)
                                    }
                                }
                            }
                        try {
                            manager.updateAppWidget(id, layouts)
                        } catch (_: IllegalArgumentException) {}
                    }
                    if (schedule) {
                        val redraw =
                            if (active) quotaRedrawSchedule(rows, now, afterReset)
                            else QuotaRedrawSchedule(null, false)
                        QuotaRefreshWorker.scheduleRedraw(
                            context,
                            redraw.at,
                            if (redraw.immediate) false else afterReset,
                        )
                    }
                }
            }
    }
}

internal data class QuotaRedrawSchedule(val at: Long?, val immediate: Boolean)

/**
 * Local redraw boundaries: the normal quota reset, or the first stale second
 * after Codex leaves its two-hour validity window. An expired Codex reading
 * triggers one immediate local redraw (never a fetch loop); the redraw worker
 * passes afterReset=true so it only appends the normal reset and cannot spin.
 */
internal fun quotaRedrawSchedule(
    rows: List<Subscription>,
    now: Long,
    afterReset: Boolean = false,
): QuotaRedrawSchedule {
    if (now <= 0L) return QuotaRedrawSchedule(null, false)
    var next = rows.nextQuotaReset(now)
    var expiredCodex = false
    for (row in rows) {
        if (row.id != AiProvider.CODEX.id) continue
        val measured = row.measuredAt ?: continue
        if (measured <= 0L || measured > now) continue
        val staleAt = measured + CODEX_QUOTA_MAX_AGE_SECONDS + 1L
        if (staleAt > now) {
            if (next == null || staleAt < next) next = staleAt
        } else {
            expiredCodex = true
        }
    }
    return if (expiredCodex && !afterReset) QuotaRedrawSchedule(now, true)
    else QuotaRedrawSchedule(next, false)
}

internal fun quotaWidgetDescription(rows: List<Subscription>, now: Long, failures: Set<String>): String =
    if (rows.isEmpty()) "添加 AI 订阅"
    else rows.joinToString("。") { row ->
        val failed = row.id in failures
        val reading = row.quotaReading(now, failed)
        val windows = reading.windows
        val fresh = reading.freshness == Freshness.Valid
        listOfNotNull(
            row.name,
            "最近同步失败".takeIf { failed },
            windows.joinToString("，") { window ->
                quotaPeriod(window.label) + (if (failed) " 上次剩余 " else " 剩余 ") + quotaPercent(window.remaining)
            },
            row.balance.takeIf { it.isNotBlank() }?.let {
                quotaBalancePrefix(failed, fresh) + " " + it + " " + row.currency
            },
            row.expireDate,
            "暂无有效读数".takeIf { windows.isEmpty() && row.balance.isBlank() && row.id != AiProvider.QWEN.id },
            row.measuredAt?.let { "采样于 " + quotaTime(it) },
        ).filter { it.isNotBlank() }.joinToString("，")
    }
