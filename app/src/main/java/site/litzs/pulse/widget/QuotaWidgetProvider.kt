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
                (Seoul.supports(state.pairing) &&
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
                            quota(state.visibleSubscriptions, linked(context, state))
                        },
                    )
                }
            return manager.requestPinAppWidget(
                component(context),
                Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview) },
                null,
            )
        }

        suspend fun update(context: Context) =
            withContext(Dispatchers.IO) {
                lock.withLock {
                    val manager = AppWidgetManager.getInstance(context)
                    val ids = manager.getAppWidgetIds(component(context))
                    if (ids.isEmpty()) return@withLock
                    val state = SettingsRepository(context).current()
                    val active = Part.AI.enabled(context) && state.pairing != null
                    val canUpdate = active && linked(context, state)
                    val rows = state.visibleSubscriptions
                    val desc =
                        if (!active) "AI 订阅不可用"
                        else if (rows.isEmpty()) "添加 AI 订阅"
                        else
                            rows.joinToString("。") { row ->
                                listOf(
                                        row.name,
                                        row.windows.joinToString("，") { w ->
                                            quotaPeriod(w.label) +
                                                " 剩余 " +
                                                quotaPercent(w.remaining)
                                        },
                                        row.balance + " " + row.currency,
                                        row.expireDate,
                                    )
                                    .filter { it.isNotBlank() }
                                    .joinToString("，")
                            }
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
                                        Board.render(context, size.width, size.height, budget) {
                                            if (active) quota(rows, canUpdate)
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
                                    if (canUpdate)
                                        setOnClickPendingIntent(R.id.shelf_touch, refresh)
                                }
                            }
                        try {
                            manager.updateAppWidget(id, layouts)
                        } catch (_: IllegalArgumentException) {}
                    }
                }
            }
    }
}
