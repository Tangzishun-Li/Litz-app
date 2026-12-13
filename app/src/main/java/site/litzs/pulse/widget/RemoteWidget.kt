package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.*
import androidx.glance.action.*
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.layout.*
import androidx.glance.text.*
import kotlinx.coroutines.coroutineScope
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.*

class RemoteWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId): Unit = coroutineScope {
        val repo = SettingsRepository(context)
        val initial = repo.current()
        val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val sizeOptions = AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId)
        @Suppress("DEPRECATION")
        val variants =
            if (android.os.Build.VERSION.SDK_INT >= 31)
                sizeOptions
                    .getParcelableArrayList<android.util.SizeF>(
                        AppWidgetManager.OPTION_APPWIDGET_SIZES
                    )
                    ?.distinct()
                    ?.size
                    ?.takeIf { it > 0 } ?: 2
            else 2
        val pixelBudget = widgetPixels(context, variants)
        val initialOptions = widgetPreferences(context, id, widgetId)
        provideContent {
            val settings by repo.settings.collectAsState(initial)
            val changes by Part.revision.collectAsState(0)
            val on =
                remember(changes, settings.pairing) {
                    Part.DEVICES.enabled(context) && settings.pairing != null
                }
            val options =
                currentState<Preferences>().takeIf { it[faceKey] != null } ?: initialOptions
            val face = faceOf(options)
            val rows = widgetReadings(settings, devicesOf(options, settings))
            val style = PlateStyle.read(options)
            val size = LocalSize.current
            val now = System.currentTimeMillis() / 1000
            val bitmap =
                remember(face, rows, style, size, pixelBudget, now / 60, on) {
                    if (on)
                        WidgetPlate.render(
                            context,
                            face,
                            rows,
                            size.width.value,
                            size.height.value,
                            now,
                            style,
                            pixelBudget,
                        )
                    else
                        Board.render(context, size.width.value, size.height.value, pixelBudget) {
                            dormant(Part.DEVICES, if (settings.pairing == null) "请先绑定手机" else "已关闭")
                        }
                }
            val open =
                actionStartActivity(
                    Intent(context, MainActivity::class.java)
                        .setAction(
                            if (on) site.litzs.pulse.ui.Destination.DEVICES.action
                            else site.litzs.pulse.ui.Destination.SETTINGS.action
                        )
                )
            val edit =
                actionStartActivity(
                    Intent(context, MainActivity::class.java)
                        .setAction(site.litzs.pulse.ui.Destination.CARD.action)
                        .setData(Uri.parse("pulse-widget://options/$widgetId"))
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                )
            Box(GlanceModifier.fillMaxSize().cornerRadius(22.dp)) {
                Image(
                    ImageProvider(bitmap),
                    if (on) deviceDescription(rows) else "设备监控已关闭",
                    GlanceModifier.fillMaxSize().clickable(open),
                    contentScale = ContentScale.FillBounds,
                )
                if (on) {
                    Row(GlanceModifier.fillMaxWidth().height(40.dp)) {
                        Text(
                            " ",
                            modifier =
                                GlanceModifier.defaultWeight().fillMaxHeight().clickable(edit),
                        )
                        val singlePc =
                            rows.singleOrNull()?.device?.node == "pc" && Part.TOOLS.enabled(context)
                        Text(
                            " ",
                            modifier =
                                GlanceModifier.width(76.dp)
                                    .fillMaxHeight()
                                    .clickable(callback(if (singlePc) "sample" else "fleet")),
                        )
                    }
                }
            }
        }
    }

    private fun callback(name: String) =
        actionRunCallback<RemoteWidgetActions>(
            actionParametersOf(RemoteWidgetActions.ACTION_KEY to name)
        )
}
