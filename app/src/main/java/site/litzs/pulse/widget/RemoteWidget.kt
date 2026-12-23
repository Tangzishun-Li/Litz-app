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
import androidx.glance.background
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import kotlinx.coroutines.coroutineScope
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.*

internal const val REMOTE_ACTION_BAR_DP = 48f

/** The action bar gets its own row; the bitmap never renders underneath it. */
internal fun remoteContentHeight(height: Float, hasActions: Boolean): Float =
    if (hasActions) (height - REMOTE_ACTION_BAR_DP).coerceAtLeast(40f) else height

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
            val dataAt = rows.mapNotNull { it.at }.maxOrNull() ?: 0L
            val dataToken = deviceDataToken(settings)
            val notice =
                if (on) WidgetRefresh.notice(
                    context, "DEVICES", now, dataAt, staleAfter = 6 * 3600L,
                    dataToken = dataToken,
                ) else RefreshNotice(RefreshPhase.IDLE, "")
            val contentHeight = remoteContentHeight(size.height.value, on)
            val bitmap =
                remember(face, rows, style, size, pixelBudget, now / 60, on, notice, contentHeight) {
                    if (on)
                        WidgetPlate.render(
                            context,
                            face,
                            rows,
                            size.width.value,
                            contentHeight,
                            now,
                            style,
                            pixelBudget,
                            notice = notice,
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
            Column(GlanceModifier.fillMaxSize().cornerRadius(22.dp)) {
                Image(
                    ImageProvider(bitmap),
                    if (on && rows.isEmpty()) "设备监控，请选择显示的设备"
                    else if (on) deviceDescription(rows) +
                        (if (notice.visible) "，" + notice.short else "")
                    else "设备监控已关闭",
                    if (on) GlanceModifier.fillMaxWidth().defaultWeight().clickable(open)
                    else GlanceModifier.fillMaxSize().clickable(open),
                    contentScale = ContentScale.FillBounds,
                )
                if (on) {
                    Row(
                        GlanceModifier.fillMaxWidth().height(48.dp)
                            .background(ColorProvider(Color(0xFF17283E)))
                            .cornerRadius(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "编辑",
                            style = TextStyle(
                                color = ColorProvider(Color.White),
                                fontSize = 12.sp,
                            ),
                            modifier =
                                GlanceModifier.width(64.dp).fillMaxHeight()
                                    .background(ColorProvider(Color(0xFF24384F)))
                                    .cornerRadius(12.dp).clickable(edit),
                        )
                        Spacer(GlanceModifier.defaultWeight().fillMaxHeight().clickable(edit))
                        val singlePc =
                            rows.singleOrNull()?.device?.node == "pc" && Part.TOOLS.enabled(context)
                        Text(
                            if (singlePc) "采样" else "刷新",
                            style = TextStyle(
                                color = ColorProvider(Color.White),
                                fontSize = 12.sp,
                            ),
                            modifier =
                                GlanceModifier.width(72.dp)
                                    .fillMaxHeight()
                                    .background(ColorProvider(Color(0xFF24384F)))
                                    .cornerRadius(12.dp)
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
