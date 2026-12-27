package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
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
import androidx.glance.unit.ColorProvider
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import android.os.SystemClock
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
                    .orEmpty()
                    .mapNotNull { size ->
                        WidgetSizing.normalize(size.width, size.height)
                    }
                    .distinct()
                    .size
                    .coerceIn(1, WidgetSizing.MAX_VARIANTS)
            else 2
        val pixelBudget = widgetPixels(context, variants)
        val initialOptions = widgetPreferences(context, id, widgetId)
        provideContent {
            val settings by repo.settings.collectAsState(initial)
            val changes by Part.deviceRevision.collectAsState()
            val on =
                remember(changes, settings.pairing) {
                    Part.DEVICES.enabled(context) && settings.pairing != null
                }
            val options =
                currentState<Preferences>().takeIf { it[faceKey] != null } ?: initialOptions
            val face = faceOf(options)
            val devices = devicesOf(options, settings)
            val sample = settings.fleet
            val failed by FleetWrites.failedReceipt.collectAsState()
            var elapsed by remember(on, sample, changes, failed) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(on, sample, settings.fleetAuthEpoch, settings.fleetRevision, changes, failed) {
                if (!on || sample == null || settings.monitorClock(elapsed, failed, changes).expired) {
                    FleetRedrawWorker.cancel(context)
                    return@LaunchedEffect
                }
                // Glance sessions may finish before the boundary. The one-shot
                // local worker also updates a pinned card after the session ends.
                while (Part.DEVICES.enabled(context)) {
                    elapsed = SystemClock.elapsedRealtime()
                    val wait = sample.nextStatusDelayMillis(elapsed)
                    if (wait == null) {
                        FleetRedrawWorker.cancel(context)
                        break
                    }
                    FleetRedrawWorker.schedule(context, wait)
                    delay(wait)
                }
            }
            val clock = settings.monitorClock(elapsed, failed, changes)
            val rows = widgetReadings(settings, devices, clock)
            val style = PlateStyle.read(options)
            val size = LocalSize.current
            // Only local click feedback uses wall time. Sample ages use the fleet clock.
            val clickNow = System.currentTimeMillis() / 1000
            val dataAt = rows.mapNotNull { it.at }.maxOrNull() ?: 0L
            val dataToken = deviceDataToken(settings, devices)
            val notice =
                if (on) WidgetRefresh.notice(
                    context, "DEVICES", clickNow, dataAt, staleAfter = Long.MAX_VALUE,
                    dataToken = dataToken, failed = clock.failure != null,
                ) else RefreshNotice(RefreshPhase.IDLE, "")
            val bitmap =
                remember(face, rows, style, size, pixelBudget, on, notice) {
                    if (on)
                        WidgetPlate.render(
                            context,
                            face,
                            rows,
                            size.width.value,
                            size.height.value,
                            clock.reference,
                            style,
                            pixelBudget,
                            notice = notice,
                            actionHeader = true,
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
                    if (on && rows.isEmpty()) "设备监控，请选择显示的设备"
                    else if (on) deviceDescription(rows) +
                        (if (notice.visible) "，" + notice.short else "")
                    else "设备监控已关闭",
                    GlanceModifier.fillMaxSize().clickable(open),
                    contentScale = ContentScale.FillBounds,
                )
                if (on) {
                    Row(GlanceModifier.fillMaxWidth().height(DEVICE_ACTION_TOUCH.dp)) {
                        Spacer(GlanceModifier.width(4.dp))
                        Text(
                            "编辑",
                            style = TextStyle(
                                color = ColorProvider(Color.Transparent),
                                fontSize = 12.sp,
                            ),
                            modifier =
                                GlanceModifier.width(DEVICE_ACTION_WIDTH.dp)
                                    .height(DEVICE_ACTION_TOUCH.dp)
                                    .clickable(edit),
                        )
                        Spacer(GlanceModifier.defaultWeight().fillMaxHeight().clickable(open))
                        val singlePc =
                            rows.singleOrNull()?.device?.node == "pc" && Part.TOOLS.enabled(context)
                        Text(
                            if (singlePc) "采样" else "刷新",
                            style = TextStyle(
                                color = ColorProvider(Color.Transparent),
                                fontSize = 12.sp,
                            ),
                            modifier =
                                GlanceModifier.width(DEVICE_ACTION_WIDTH.dp)
                                    .height(DEVICE_ACTION_TOUCH.dp)
                                    .clickable(callback(if (singlePc) "sample" else "fleet")),
                        )
                        Spacer(GlanceModifier.width(4.dp))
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
