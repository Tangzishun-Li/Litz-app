package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.RemoteViews
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import site.litzs.pulse.R

internal val manuallyConfigured = booleanPreferencesKey("face_confirmed")

private const val MANUAL = "next_manual_card"

internal fun manualCard(
    context: Context,
    face: Face,
    rows: List<DeviceReading>,
    style: PlateStyle,
): String {
    val ids =
        AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, RemoteWidgetReceiver::class.java))
    context
        .getSharedPreferences(MANUAL, 0)
        .edit()
        .clear()
        .putStringSet("existing", ids.map { it.toString() }.toSet())
        .putLong("until", System.currentTimeMillis() + 15 * 60_000L)
        .putString("face", face.name)
        .putStringSet("devices", rows.map { it.device.name }.toSet())
        .putBoolean("title", style.showTitle)
        .putBoolean("art", style.showArt)
        .putString("caption", style.caption)
        .apply()
    return "已保留这套样式 15 分钟。长按桌面空白处，在「小组件 → Litz」拖出一张设备卡，原卡片保持不变。"
}

@Synchronized
private fun takeDraft(context: Context, widgetId: Int): Triple<Face, Set<String>, PlateStyle>? {
    val prefs = context.getSharedPreferences(MANUAL, 0)
    if (
        System.currentTimeMillis() >= prefs.getLong("until", 0) ||
            widgetId.toString() in prefs.getStringSet("existing", emptySet()).orEmpty()
    )
        return null
    val face = Face.entries.find { it.name == prefs.getString("face", "") } ?: return null
    val devices = prefs.getStringSet("devices", emptySet()).orEmpty().toSet()
    val style =
        PlateStyle(
            prefs.getBoolean("title", true),
            prefs.getString("caption", "").orEmpty(),
            prefs.getBoolean("art", true),
        )
    prefs.edit().clear().apply()
    return Triple(face, devices, style)
}

internal suspend fun widgetPreferences(context: Context, id: GlanceId, widgetId: Int): Preferences {
    val saved = getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
    if (saved[faceKey] != null) return saved
    val system = AppWidgetManager.getInstance(context)
    val ids =
        system.getAppWidgetIds(ComponentName(context, RemoteWidgetReceiver::class.java)).sorted()
    val face = Face.entries[ids.indexOf(widgetId).coerceAtLeast(0) % Face.entries.size]
    updateAppWidgetState(context, id) { p ->
        if (p[faceKey] == null) {
            val draft = takeDraft(context, widgetId)
            p[faceKey] = (draft?.first ?: face).name
            if (draft != null) {
                p[devicesKey] = draft.second
                draft.third.save(p)
            }
        }
    }
    return getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
}

internal fun addToDesktop(
    context: Context,
    face: Face,
    rows: List<DeviceReading>,
    style: PlateStyle,
): Boolean {
    val host = AppWidgetManager.getInstance(context)
    if (!host.isRequestPinAppWidgetSupported) return false
    val receipt =
        Intent(context, PinnedFaceReceiver::class.java)
            .setData(
                Uri.parse(
                    "pulse-widget://pin/" +
                        face.name +
                        "/" +
                        rows.joinToString(",") { it.device.name } +
                        "/" +
                        java.util.UUID.randomUUID()
                )
            )
    style.attach(receipt)
    // The launcher fills in the ID of the newly allocated widget.
    val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
    val callback =
        PendingIntent.getBroadcast(context, 0, receipt, PendingIntent.FLAG_ONE_SHOT or mutable)
    val preview =
        RemoteViews(context.packageName, R.layout.widget_pin_preview).apply {
            setImageViewBitmap(
                R.id.pin_art,
                WidgetPlate.render(
                    context, face, rows, 320f, 155f, style = style, budget = 230_000,
                    actionHeader = true,
                ),
            )
            setContentDescription(
                R.id.pin_art,
                style.title(face).let { if (it.isEmpty()) "" else "$it。" } + deviceDescription(rows),
            )
        }
    val extras = Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview) }
    return host.requestPinAppWidget(
        ComponentName(context, RemoteWidgetReceiver::class.java),
        extras,
        callback,
    )
}

class PinnedFaceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val name = intent.data?.pathSegments?.firstOrNull() ?: return
        val face = Face.entries.firstOrNull { it.name == name } ?: return
        val widgetId =
            intent.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID,
            )
        val provider = ComponentName(context, RemoteWidgetReceiver::class.java)
        if (AppWidgetManager.getInstance(context).getAppWidgetInfo(widgetId)?.provider != provider)
            return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val id = GlanceAppWidgetManager(context).getGlanceIdBy(widgetId)
                updateAppWidgetState(context, id) {
                    if (it[manuallyConfigured] != true) {
                        PlateStyle.read(intent).save(it)
                        it[faceKey] = face.name
                        val requested =
                            intent.data?.pathSegments?.getOrNull(1)?.split(",").orEmpty()
                        val valid =
                            requested
                                .filter {
                                    it in Device.entries.map { d -> d.name } ||
                                        it.matches(Regex("n[a-f0-9]{16}"))
                                }
                                .take(6)
                                .toSet()
                        if (valid.isNotEmpty()) it[devicesKey] = valid
                    }
                }
                RemoteWidget().update(context, id)
                WidgetListChanges.invalidate()
            } catch (_: IllegalArgumentException) {
                // The user can remove the widget immediately after adding it.
            } finally {
                pending.finish()
            }
        }
    }
}

@Composable
internal fun PlatePreview(
    face: Face,
    rows: List<DeviceReading>,
    modifier: Modifier,
    style: PlateStyle,
) {
    val context = LocalContext.current
    BoxWithConstraints(modifier) {
        if (rows.isNotEmpty() && maxWidth.value > 0f && maxHeight.value > 0f) {
            val width = maxWidth.value
            val height = maxHeight.value
            val image =
                remember(face, rows, width, height, style) {
                    WidgetPlate.render(
                        context, face, rows, width, height,
                        style = style, actionHeader = true,
                    ).asImageBitmap()
                }
            Image(
                image,
                deviceDescription(rows),
                Modifier.fillMaxSize(),
                contentScale = ContentScale.FillBounds,
            )
        }
    }
}
