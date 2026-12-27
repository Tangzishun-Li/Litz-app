package site.litzs.pulse.ui

import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import site.litzs.pulse.data.AlertKind
import site.litzs.pulse.data.AlertRecordStore
import site.litzs.pulse.data.Part
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.rss.ReaderDelivery
import site.litzs.pulse.rss.ReaderReminders
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.rss.SourceRule

internal fun Context.openAlertSettings(intent: Intent) {
    if (runCatching { startActivity(intent) }.isFailure) {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
    }
}

@Composable
internal fun rememberAlertRevision(): Int {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) revision++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return revision
}

@Composable
internal fun ReaderAlertTimes(rule: SourceRule, enabled: Boolean, update: (SourceRule) -> Unit) {
    val context = LocalContext.current
    val times = rule.reminders
    var edit by remember { mutableStateOf<Int?>(null) }
    val revision = rememberAlertRevision()
    val precise = remember(revision) { ReaderReminders.precise(context) }
    val channel = remember(rule.priority) { ReaderDelivery.channel(context, rule.priority) }
    val blocked = remember(channel, revision) {
        ReaderDelivery.block(context)?.detail ?: if (ReaderDelivery.channelBlocked(context, rule.priority))
            "系统已关闭「阅读 · " + rule.priority.label + "」通知" else null
    }
    ReaderSegments(listOf("同步后立即", "每天定时"), if (times.isEmpty()) 0 else 1) {
        if (it == 0) update(rule.copy(reminders = emptySet())) else if (times.isEmpty()) edit = -1
    }
    if (times.isNotEmpty()) {
        times.sorted().forEach { minute ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val time = java.time.LocalTime.of(minute / 60, minute % 60).toString()
                ReaderIntervalRow("每天", time, Modifier.weight(1f)) { edit = minute }
                TextButton({ update(rule.copy(reminders = times - minute)) }) { Text("移除") }
            }
        }
        if (times.size < 6) TextButton({ edit = -1 }) { Text("添加提醒时刻") }
        if (!precise && Build.VERSION.SDK_INT >= 31) {
            Small("系统可能推迟息屏通知。允许「闹钟和提醒」后可更准时，联网同步仍受省电设置影响。", lines = 4)
            TextButton({
                context.openAlertSettings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + context.packageName)))
            }) { Text("允许准时提醒") }
        }
    }
    if (!enabled) Notice("请开启「同步与提醒」中的新文章提醒，并为此来源设置后台间隔。", true)
    if (blocked != null) Notice(blocked, true)
    TextButton({
        context.openAlertSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, channel))
    }) { Text("系统设置 · " + rule.priority.label + "提醒") }
    val accountRevision by ReaderSchedule.accountsChanged.collectAsState()
    val partRevision by Part.revision.collectAsState()
    val owner = remember(context, accountRevision, partRevision) { ReaderSchedule.owner(context) }
    AlertRecordsPanel(
        records = remember(owner, partRevision) {
            owner?.let {
                AlertRecordStore.read(context, AlertKind.RSS, it, Part.READ_YOU.enabled(context))
            }.orEmpty().map { it.copy(source = BriefSource.displayTitle(it.source)) }
        },
        title = "RSS 提醒记录",
        testTag = "reader-source-alert-records",
        showExplanations = false,
    )
    edit?.let { minute ->
        DisposableEffect(minute) {
            val initial = if (minute >= 0) minute else if (480 in times) 1200 else 480
            val dialog = TimePickerDialog(context, { _, h, m ->
                update(rule.copy(reminders = times - minute + (h * 60 + m)))
            }, initial / 60, initial % 60, true)
            dialog.setOnDismissListener { edit = null }
            dialog.show()
            onDispose { dialog.setOnDismissListener(null); dialog.dismiss() }
        }
    }
}

@Composable
internal fun ScreenOffHelp() {
    val c = LocalContext.current
    var show by remember { mutableStateOf(false) }
    TextButton({ show = !show }) { Text("息屏收不到提醒？") }
    if (show) {
        Small("ColorOS 请在 Litz 应用信息里检查通知、锁屏显示、允许后台活动和自启动。部分机型还需在息屏显示里开启通知图标。", lines = 5)
        Small("定时只负责投递已同步的文章。仅充电或仅不计流量时同步，也会影响能否及时收到新内容。", lines = 4)
        TextButton({
            c.openAlertSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.packageName)))
        }) { Text("打开 Litz 应用信息") }
    }
}
