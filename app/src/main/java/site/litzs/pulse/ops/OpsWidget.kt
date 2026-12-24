package site.litzs.pulse.ops

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.widget.RefreshNotice
import site.litzs.pulse.widget.RefreshPhase
import site.litzs.pulse.widget.WidgetListChanges
import site.litzs.pulse.widget.WidgetRefresh
import site.litzs.pulse.widget.WidgetSizing
import site.litzs.pulse.widget.sizedLayouts

internal const val OPS_WIDGET_COMPACT = 0
internal const val OPS_WIDGET_STANDARD = 1
internal const val OPS_WIDGET_LARGE = 2
internal const val OPS_ACTION_OTHER = 0
internal const val OPS_ACTION_REDRAW = 1
internal const val OPS_ACTION_REFRESH = 2
private const val OPS_REDRAW_VALUE = "site.litzs.pulse.OPS_REDRAW"
private const val OPS_REFRESH_VALUE = "site.litzs.pulse.OPS_REFRESH"

/** Chooses a layout from real launcher dp size and system font scale. */
internal fun opsWidgetLayoutKind(width: Float, height: Float, fontScale: Float): Int = when {
    !width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f -> OPS_WIDGET_COMPACT
    width < 170f || height < 80f -> OPS_WIDGET_COMPACT
    fontScale >= 1.35f && height < 105f -> OPS_WIDGET_COMPACT
    width >= 280f && height >= 125f && fontScale < 1.5f -> OPS_WIDGET_LARGE
    else -> OPS_WIDGET_STANDARD
}

internal fun opsWidgetActionKind(action: String?): Int = when (action) {
    OPS_REDRAW_VALUE -> OPS_ACTION_REDRAW
    OPS_REFRESH_VALUE -> OPS_ACTION_REFRESH
    else -> OPS_ACTION_OTHER
}

internal fun opsWidgetRefreshVisible(active: Boolean): Boolean = active

/** Standard cards prioritize real capacity and backup lines instead of truncating them. */
internal fun opsWidgetEssentialDetail(detail: String): String {
    val parts = detail.split("  ·  ").filter { it.isNotBlank() }
    val picked =
        listOfNotNull(
            parts.firstOrNull { it.startsWith("原因") },
            parts.firstOrNull { it.startsWith("NAS 容量") },
            parts.firstOrNull { it.startsWith("活动事件") },
            parts.firstOrNull { it.startsWith("备份失败") },
        )
    val concise = if (picked.isNotEmpty()) picked else parts.filter { it.startsWith("空书库") }
    return if (concise.isNotEmpty()) concise.joinToString(" · ") else detail
}

internal fun opsWidgetDetailText(detail: String, kind: Int): String {
    if (kind == OPS_WIDGET_STANDARD) return opsWidgetEssentialDetail(detail)
    if (kind != OPS_WIDGET_LARGE) return detail
    val parts = detail.split("  ·  ").filter { it.isNotBlank() }
    val priority =
        parts.filter {
            it.startsWith("NAS 容量") || it.startsWith("备份失败") || it.startsWith("空书库")
        }
    if (priority.isEmpty()) return detail
    val rest = parts.filterNot { it in priority }
    return (priority + rest).joinToString("  ·  ")
}

internal fun opsWidgetCompactState(
    active: Boolean,
    refreshing: Boolean,
    phase: RefreshPhase,
    previous: String,
): String = when {
    !active -> "巡检已关闭"
    refreshing -> "更新中\n" + previous
    phase == RefreshPhase.FAILED -> "刷新失败\n" + previous
    phase == RefreshPhase.STALE || phase == RefreshPhase.MISSING -> "待更新\n" + previous
    else -> previous
}

/**
 * Home-screen summary only. OPS_REDRAW and option changes redraw from the current
 * account's cached view; they never start a request. A standard widget update asks
 * OpsCenter to refresh once, and the explicit refresh action uses the same one-shot
 * path with feedback. OpsCenter's resulting OPS_REDRAW only redraws.
 */
class OpsWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        WidgetListChanges.invalidate()
        refreshAsync(context, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, id: Int, options: Bundle,
    ) {
        redrawAsync(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (opsWidgetActionKind(intent.action)) {
            OPS_ACTION_REDRAW -> {
                redrawAsync(context)
                return
            }
            OPS_ACTION_REFRESH -> {
                val current = OpsWidget.ids(context)
                if (current.isNotEmpty()) refreshAsync(context, current)
                return
            }
        }
        super.onReceive(context, intent)
    }

    override fun onEnabled(context: Context) {
        reconfigure(context)
    }

    override fun onDisabled(context: Context) {
        reconfigure(context)
        super.onDisabled(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        WidgetListChanges.invalidate()
    }

    private fun refreshAsync(context: Context, widgetIds: IntArray) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val targets = if (widgetIds.isNotEmpty()) widgetIds else OpsWidget.ids(context)
                if (targets.isEmpty()) return@launch
                val manager = AppWidgetManager.getInstance(context)
                val active = Part.DEVICES.enabled(context) && OpsPrefsStore.read(context).enabled
                if (active) {
                    val now = System.currentTimeMillis() / 1000
                    val began = WidgetRefresh.begin(context, "OPS", now)
                    val attempt = WidgetRefresh.currentAttempt(context, "OPS")
                    targets.forEach { runCatching { updateOne(context, manager, it) } }
                    if (began) {
                        // Broadcast receivers have a short deadline. Show the last available
                        // state even on a slow connection and let periodic work catch up.
                        val ok =
                            runCatching { withTimeout(5_000L) { OpsCenter.refresh(context) } }.isSuccess &&
                                runCatching {
                                    OpsCenter.current(context).let {
                                        it.summary != null && !it.loading && !it.cached && it.message == null
                                    }
                                }.getOrDefault(false)
                        WidgetRefresh.complete(
                            context, "OPS", ok, System.currentTimeMillis() / 1000, attempt,
                        )
                    }
                }
                targets.forEach { runCatching { updateOne(context, manager, it) } }
            } finally {
                pending.finish()
            }
        }
    }

    private fun redrawAsync(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                redraw(context)
            } finally {
                pending.finish()
            }
        }
    }

    private fun reconfigure(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // A concurrent settings change must not be overwritten by an old snapshot.
                OpsRuntime.onDevicePlanScheduled(context)
                redraw(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val REDRAW_ACTION = "site.litzs.pulse.OPS_REDRAW"
        const val REFRESH_ACTION = "site.litzs.pulse.OPS_REFRESH"
        private val lock = Mutex()

        fun component(context: Context) = ComponentName(context, OpsWidget::class.java)

        fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(component(context))

        fun count(context: Context): Int = ids(context).size

        fun pin(context: Context): Boolean {
            if (!Part.DEVICES.enabled(context)) return false
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported) return false
            return manager.requestPinAppWidget(component(context), null, null)
        }

        /** Redraw only from the current cached view; never calls refresh. */
        suspend fun redraw(context: Context) {
            withContext(Dispatchers.IO) {
                lock.withLock {
                    val manager = AppWidgetManager.getInstance(context)
                    ids(context).forEach { id ->
                        runCatching { updateOne(context, manager, id) }
                    }
                }
            }
        }

        internal fun updateOne(context: Context, manager: AppWidgetManager, id: Int) {
            val view = OpsCenter.current(context)
            val module = Part.DEVICES.enabled(context)
            val active = module && view.prefs.enabled
            val now = System.currentTimeMillis() / 1000
            val dataAt = view.summary?.latest?.checked ?: view.summary?.now ?: 0L
            val baseNotice =
                if (active) WidgetRefresh.notice(
                    context, "OPS", now, dataAt, staleAfter = 5400L,
                ) else RefreshNotice(RefreshPhase.IDLE, "")
            val notice =
                if (active && view.loading) RefreshNotice(RefreshPhase.REFRESHING, "更新中", dataAt)
                else baseNotice
            val refreshing = active && notice.phase == RefreshPhase.REFRESHING
            val previous = if (active) runCatching { opsWidgetHeadline(view) }.getOrDefault("等待首次巡检") else ""
            val headline =
                when {
                    !active -> "巡检已关闭"
                    refreshing -> "正在更新巡检…"
                    else -> previous
                }
            val compactState = opsWidgetCompactState(active, refreshing, notice.phase, previous)
            val detail =
                when {
                    !module -> "设备模块已停用"
                    !active -> "在设置或设备中开启巡检后显示摘要"
                    refreshing -> "保留上次结果：" + previous
                    notice.phase == RefreshPhase.FAILED -> "刷新失败 · 上次：" + previous
                    notice.phase == RefreshPhase.STALE -> "数据已过期 · " + previous
                    else ->
                        runCatching { opsWidgetDetail(view) }
                            .getOrDefault("尚未收到巡检报告")
                            .ifBlank { view.message?.takeIf { it.isNotBlank() } ?: "尚无巡检报告" }
                }
            val description = "巡检与备份，$headline，$detail，点按打开"
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val openIntent = Intent(context, MainActivity::class.java)
                .setAction(opsWidgetClickAction(active))
            val open = PendingIntent.getActivity(context, 0, openIntent, flags)
            val refresh = PendingIntent.getBroadcast(
                context,
                541,
                Intent(context, OpsWidget::class.java).setAction(REFRESH_ACTION),
                flags,
            )
            val fontScale = WidgetSizing.textScale(context.resources.configuration.fontScale)
            val layouts =
                sizedLayouts(context, manager.getAppWidgetOptions(id)) { size, _ ->
                    val kind = opsWidgetLayoutKind(size.width, size.height, fontScale)
                    val layout =
                        when (kind) {
                            OPS_WIDGET_COMPACT -> R.layout.ops_widget_compact
                            OPS_WIDGET_LARGE -> R.layout.ops_widget_large
                            else -> R.layout.ops_widget
                        }
                    RemoteViews(context.packageName, layout).apply {
                        setTextViewText(R.id.ops_widget_title, "巡检与备份")
                        setTextViewText(
                            R.id.ops_widget_state,
                            if (kind == OPS_WIDGET_COMPACT) compactState else headline,
                        )
                        setTextViewText(
                            R.id.ops_widget_detail,
                            opsWidgetDetailText(detail, kind),
                        )
                        val stateColor =
                            when {
                                !active -> 0xFF087865.toInt()
                                refreshing -> 0xFF617086.toInt()
                                notice.phase == RefreshPhase.FAILED -> 0xFFB45309.toInt()
                                notice.phase == RefreshPhase.STALE -> 0xFF8A6A2F.toInt()
                                else -> 0xFF087865.toInt()
                            }
                        setTextColor(R.id.ops_widget_state, stateColor)
                        val detailColor =
                            when {
                                active && notice.phase == RefreshPhase.FAILED -> 0xFFB45309.toInt()
                                active && notice.phase == RefreshPhase.STALE -> 0xFF8A6A2F.toInt()
                                else -> 0xFF617086.toInt()
                            }
                        setTextColor(R.id.ops_widget_detail, detailColor)
                        setViewVisibility(
                            R.id.ops_widget_title,
                            if (kind == OPS_WIDGET_COMPACT) View.GONE else View.VISIBLE,
                        )
                        setViewVisibility(
                            R.id.ops_widget_detail,
                            if (kind == OPS_WIDGET_COMPACT) View.GONE else View.VISIBLE,
                        )
                        val showRefresh = opsWidgetRefreshVisible(active)
                        setViewVisibility(
                            R.id.ops_widget_refresh,
                            if (showRefresh) View.VISIBLE else View.GONE,
                        )
                        if (showRefresh) {
                            setContentDescription(R.id.ops_widget_refresh, "刷新巡检")
                            setOnClickPendingIntent(R.id.ops_widget_refresh, refresh)
                        }
                        setContentDescription(R.id.ops_widget_root, description)
                        setOnClickPendingIntent(R.id.ops_widget_root, open)
                    }
                }
            try {
                manager.updateAppWidget(id, layouts)
            } catch (_: IllegalArgumentException) {
                // Launchers may remove a widget while its update is being delivered.
            }
        }
    }
}
