package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.work.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

private const val PIN = "site.litzs.pulse.OWNED_TRAFFIC_PIN"
private const val EXPIRY = "owned-traffic-expiry"

class OwnedTrafficCard : AppWidgetProvider() {
    private fun update(c: Context, action: suspend () -> Unit = {}) {
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                action()
                OwnedCards.redraw(c)
            } finally {
                result?.finish()
            }
        }
    }

    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action != PIN) return super.onReceive(c, intent)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
        val owner = intent.getStringExtra("scope") ?: return
        val selected = intent.getStringArrayExtra("nodes")?.toList() ?: return
        update(c) { OwnedCards.configure(c, id, owner, selected) }
    }

    override fun onUpdate(c: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetListChanges.invalidate()
        update(c)
    }

    override fun onAppWidgetOptionsChanged(c: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        update(c)
    }

    override fun onDeleted(c: Context, ids: IntArray) {
        OwnedCards.forget(c, ids)
    }

    override fun onDisabled(c: Context) {
        WorkManager.getInstance(c).cancelAllWorkByTag(EXPIRY)
        WidgetListChanges.invalidate()
    }
}

/** Expiring a sample never starts a network request, including in manual-only mode. */
class OwnedExpiry(c: Context, params: WorkerParameters) : CoroutineWorker(c, params) {
    override suspend fun doWork(): Result {
        OwnedCards.redraw(applicationContext)
        return Result.success()
    }
}

internal object OwnedCards {
    private val drawing = Mutex()
    private fun component(c: Context) = ComponentName(c, OwnedTrafficCard::class.java)
    private fun settings(c: Context) = c.getSharedPreferences("owned-traffic-cards", 0)

    fun ids(c: Context): IntArray = AppWidgetManager.getInstance(c).getAppWidgetIds(component(c))

    fun forget(c: Context, ids: IntArray) {
        val edit = settings(c).edit()
        ids.forEach { edit.remove(it.toString()) }
        edit.apply()
        WidgetListChanges.invalidate()
    }

    // null requires configuration. An explicitly saved empty list follows the first two nodes.
    fun selection(c: Context, id: Int, owner: String): List<String>? {
        if (owner.isBlank()) return null
        val value = settings(c).getString(id.toString(), null) ?: return null
        if (!value.startsWith(owner + ":")) return null
        val selected = value.substringAfter(':')
        return if (selected.isEmpty()) emptyList() else selected.split(',').takeIf(::validOwnedIds)
    }

    suspend fun configure(c: Context, id: Int, owner: String, selected: List<String>): Boolean {
        if (owner.isBlank() || !validOwnedIds(selected)) return false
        val snapshot = OwnedTraffic.load(c)
        if (snapshot.owner != owner || !Part.TRAFFIC.enabled(c) ||
            AppWidgetManager.getInstance(c).getAppWidgetInfo(id)?.provider != component(c)) return false
        if (selected.any { key -> snapshot.nodes.none { it.id == key } }) return false
        settings(c).edit().putString(id.toString(), owner + ":" + selected.joinToString(",")).apply()
        WidgetListChanges.invalidate()
        return true
    }

    fun face(data: OwnedSnapshot, selected: List<String>?, now: Long, enabled: Boolean = true): OwnedFace {
        val message = when {
            !enabled -> "已关闭"
            data.owner.isBlank() -> "等待手机绑定"
            selected == null -> "请在节点管理中选择节点"
            data.nodes.isEmpty() -> "暂无采样"
            else -> ""
        }
        val rows = if (message.isEmpty()) ownedRows(data.nodes, selected.orEmpty()) else emptyList()
        return OwnedFace(rows, now, data.failed, message)
    }

    fun pin(c: Context, owner: String, selected: List<String>): Boolean {
        val m = AppWidgetManager.getInstance(c)
        val data = OwnedTraffic.state.value
        if (!Part.TRAFFIC.enabled(c) || !m.isRequestPinAppWidgetSupported || owner.isEmpty() ||
            data.owner != owner || !validOwnedIds(selected) || selected.any { key -> data.nodes.none { it.id == key } }) return false
        val face = face(data, selected, System.currentTimeMillis() / 1000)
        val preview = RemoteViews(c.packageName, R.layout.widget_pin_preview).apply {
            setImageViewBitmap(R.id.pin_art, Board.render(c, 320f, 144f, 300000) { owned(face) })
        }
        val intent = Intent(c, OwnedTrafficCard::class.java).apply {
            action = PIN
            this.data = Uri.parse("pulse-widget://owned-pin/" + UUID.randomUUID())
            putExtra("scope", owner)
            putExtra("nodes", selected.toTypedArray())
        }
        // Only the launcher-supplied widget ID is missing from this explicit one-shot intent.
        val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return m.requestPinAppWidget(
            component(c),
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview) },
            PendingIntent.getBroadcast(c, 0, intent, flags),
        )
    }

    fun open(c: Context, enabled: Boolean) = Intent(c, MainActivity::class.java)
        .setAction(if (enabled) Destination.TRAFFIC.action else Destination.SETTINGS.action)

    suspend fun redraw(c: Context): Unit = withContext(Dispatchers.IO) {
        drawing.withLock {
            val ids = ids(c)
            if (ids.isEmpty()) return@withLock
            val manager = AppWidgetManager.getInstance(c)
            val data = OwnedTraffic.load(c)
            val now = System.currentTimeMillis() / 1000
            val dataAt = data.nodes.maxOfOrNull { it.at } ?: data.checked
            val notice = WidgetRefresh.notice(
                c, "OWNED", now, dataAt, failed = data.failed, staleAfter = 6 * 3600L,
            )
            var expires = Long.MAX_VALUE
            for (id in ids) {
                val enabled = Part.TRAFFIC.enabled(c)
                val selected = selection(c, id, data.owner)
                val face = face(data, selected, now, enabled)
                val description = face.description +
                    (if (notice.visible && enabled) "，" + notice.short else "")
                face.rows.filterNotNull().filter(face::current).forEach { expires = minOf(expires, it.expires) }
                val views = sizedLayouts(c, manager.getAppWidgetOptions(id)) { size, budget ->
                    RemoteViews(c.packageName, R.layout.shelf_widget).apply {
                        setImageViewBitmap(
                            R.id.shelf_art,
                            Board.render(
                                c, size.width, size.height, budget,
                                notice = notice, refreshEnabled = false,
                            ) { owned(face) },
                        )
                        setContentDescription(R.id.shelf_art, description)
                        setViewVisibility(R.id.shelf_touch, View.GONE)
                        setOnClickPendingIntent(R.id.shelf_art, PendingIntent.getActivity(
                            c, id, open(c, enabled), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ))
                    }
                }
                if (enabled == Part.TRAFFIC.enabled(c) && data.owner == OwnedTraffic.state.value.owner) {
                    try {
                        manager.updateAppWidget(id, views)
                    } catch (_: IllegalArgumentException) {
                        // A launcher can remove this instance while it is being drawn.
                    }
                }
            }
            if (expires != Long.MAX_VALUE && Part.TRAFFIC.enabled(c)) {
                val request = OneTimeWorkRequestBuilder<OwnedExpiry>()
                    .addTag(EXPIRY).addTag("part-" + Part.TRAFFIC.name)
                    .setInitialDelay((expires * 1000 - System.currentTimeMillis()).coerceAtLeast(0) + 250, TimeUnit.MILLISECONDS)
                    .build()
                WorkManager.getInstance(c).enqueueUniqueWork(EXPIRY + "-" + expires, ExistingWorkPolicy.KEEP, request)
            }
        }
    }
}
