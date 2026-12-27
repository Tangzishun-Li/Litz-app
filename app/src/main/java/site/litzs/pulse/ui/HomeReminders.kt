package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.Device
import site.litzs.pulse.ops.opsGlobalHealth
import site.litzs.pulse.ops.rememberOpsElapsed
import site.litzs.pulse.ops.rememberOpsView

@Composable
internal fun HomeLink(mark: Mark, title: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(Corners).background(Panel)
        .clickable(role = Role.Button, onClick = open)
        .heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Glyph(mark, Tide, 22.dp)
        Strong(title, modifier = Modifier.weight(1f))
        Glyph(Mark.NEXT, Quiet, 15.dp)
    }
}

@Composable
internal fun HomeUtilities(settings: SettingsState, ai: Boolean, reminders: Boolean, open: (Destination) -> Unit) {
    val subscriptions = if (ai) settings.visibleSubscriptions else emptyList()
    val now = if (subscriptions.isEmpty()) 0L else quotaDisplayTime(subscriptions)
    val failed = subscriptions.any { it.id in settings.quotaFailures }
    val single = subscriptions.singleOrNull()
    val reading = single?.quotaReading(now, failed = failed)
    val window = reading?.windows?.firstOrNull()
    val caption = when {
        failed -> "同步失败"
        window != null && reading?.freshness == Freshness.Valid ->
            when (window.label) {
                "7d" -> "7 天剩余 "
                "5h" -> "5 小时剩余 "
                "月度" -> "每月剩余 "
                "周期" -> "本期剩余 "
                else -> "剩余 "
            } + quotaPercent(window.remaining)
        reading?.freshness == Freshness.Stale -> "采样已过期"
        else -> subscriptions.joinToString(" · ") { it.name }
    }
    val first = if (reminders) settings.reminders.minByOrNull { it.time } else null
    var detail by rememberSaveable { mutableStateOf("") }
    @Composable fun Tile(
        modifier: Modifier, tag: String, title: String, subtitle: String, icon: Mark,
        expandable: Boolean, destination: Destination,
    ) {
        Row(modifier.testTag(tag).clip(RoundedCornerShape(18.dp)).background(Panel),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable(role = Role.Button) { open(destination) }
                .heightIn(min = 60.dp).padding(start = 12.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.Center) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Glyph(icon, if (icon == Mark.QUOTA) Plum else Copper, 17.dp)
                    Strong(title, 14, lines = 2)
                }
                if (subtitle.isNotEmpty()) Small(subtitle,
                    if (destination == Destination.AI && failed) Copper else Quiet, lines = 1)
            }
            if (expandable) {
                val label = (if (detail == tag) "收起" else "展开") + title
                Box(Modifier.testTag("$tag-details").clip(Corners)
                    .clickable(role = Role.Button) { detail = if (detail == tag) "" else tag }
                    .size(48.dp), contentAlignment = Alignment.Center) {
                    Glyph(Mark.DOWN, Quiet, 17.dp, label, Modifier.rotate(if (detail == tag) 180f else 0f))
                }
            }
        }
    }
    @Composable fun Tiles(modifier: Modifier, compact: Boolean = false) {
        val summary = if (compact && !failed && window != null && reading?.freshness == Freshness.Valid)
            "剩余 " + quotaPercent(window.remaining) else caption
        if (ai) Tile(modifier, "home-quota", "AI 订阅", summary, Mark.QUOTA,
            subscriptions.isNotEmpty(), Destination.AI)
        if (first != null) Tile(modifier, "home-reminders", "今日提醒",
            first.time + " " + first.title, Mark.CLOCK, true, Destination.TOOLS)
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val usable = maxWidth / LocalDensity.current.fontScale
            if (usable < 304.dp && ai && reminders) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) { Tiles(Modifier.fillMaxWidth()) }
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tiles(Modifier.weight(1f), compact = usable < 360.dp && ai && first != null)
            }
        }
        if (detail == "home-quota" && subscriptions.isNotEmpty()) {
            QuotaDetail(settings, now) { open(Destination.AI) }
        } else if (detail == "home-reminders" && first != null) {
            HomeReminders(settings.reminders) { open(Destination.TOOLS) }
        }
    }
}

@Composable
private fun HomeReminders(reminders: List<Reminder>, open: () -> Unit) {
    PanelBox(Modifier.testTag("home-reminder-list"), pad = 12, click = open) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(Mark.CLOCK, Tide, 21.dp)
            Strong("今日提醒", modifier = Modifier.weight(1f))
            Glyph(Mark.NEXT, Quiet, 15.dp)
        }
        for (reminder in remember(reminders) { reminders.sortedBy { it.time }.take(3) }) {
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Strong(reminder.time, 15, Tide)
                Strong(reminder.title, 15, lines = 2)
            }
        }
    }
}

internal data class HomeAlert(val destination: Destination, val text: String)

/** Use the same server clock and per-device thresholds as the full monitor. */
@Composable
internal fun homeDeviceAlerts(settings: SettingsState): List<HomeAlert> {
    val fleet = settings.fleet
    val clock = rememberFleetClock(settings)
    val alerts = mutableListOf<HomeAlert>()
    if (!clock.expired && fleet != null) {
        for (device in Device.visible(settings)) {
            if (device.node == "pc" || fleet.linked[device.node]?.pending == true) continue
            val host = settings.monitorHost(device, clock)
            if (host.warnings.isNotEmpty()) {
                alerts += HomeAlert(Destination.DEVICES, device.title + "   " + host.warnings.joinToString("   "))
            }
        }
    }
    val ops = rememberOpsView()
    if (ops.prefs.card && ops.prefs.enabled && !ops.cached && ops.summary?.latest != null) {
        val health = opsGlobalHealth(ops, rememberOpsElapsed(ops))
        if (health.realtime && health.level == "issue") {
            alerts += HomeAlert(Destination.OPS, health.reasons.firstOrNull() ?: "巡检异常")
        }
    }
    return alerts
}

@Composable
internal fun DeviceAlerts(alerts: List<HomeAlert>, open: (Destination) -> Unit) {
    PanelBox(pad = 0) {
        for (item in alerts) {
            val host = item.destination == Destination.DEVICES
            Row(Modifier.fillMaxWidth().testTag(if (host) "home-load-alert" else "home-ops-alert")
                .clickable(role = Role.Button) { open(item.destination) }
                .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Glyph(if (host) Mark.SERVER else Mark.CLOUD, Copper, 20.dp)
                Strong(item.text, 15, Print, Modifier.weight(1f), lines = 2)
                Glyph(Mark.NEXT, Quiet, 15.dp)
            }
        }
    }
}
