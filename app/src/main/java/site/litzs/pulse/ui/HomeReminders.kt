package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.Reminder
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.ops.opsGlobalHealth
import site.litzs.pulse.ops.rememberOpsElapsed
import site.litzs.pulse.ops.rememberOpsView
import site.litzs.pulse.widget.Device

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
internal fun HomeReminders(reminders: List<Reminder>, open: () -> Unit) {
    PanelBox(Modifier.testTag("home-reminders"), pad = 15, click = open) {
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
internal fun homeDeviceAlerts(settings: SettingsState, status: PulseUi): List<HomeAlert> {
    val fleet = settings.fleet
    val clock = rememberFleetClock(fleet, status)
    val alerts = mutableListOf<HomeAlert>()
    if (status.fresh && status.fleetError == null && !clock.expired && fleet != null) {
        for (device in Device.visible(settings)) {
            if (device.node == "pc" || fleet.linked[device.node]?.pending == true) continue
            val host = HostView(device, settings, clock.reference)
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
