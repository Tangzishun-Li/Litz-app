package site.litzs.pulse.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.QUOTA_ALERT_CHANNEL
import site.litzs.pulse.data.QuotaAlerts

/** Android owns channel sound and heads-up policy. Never infer a banner from app permission. */
@Composable
internal fun SystemNotificationRow(channelId: String, channelName: String, onEnabled: () -> Unit = {}) {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) }
    val revision = rememberAlertRevision()
    var denied by rememberSaveable(channelId) { mutableStateOf(false) }
    var response by remember { mutableIntStateOf(0) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        denied = !it
        response++
        if (it) onEnabled()
    }
    val permission = remember(context, revision, response) {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val enabled = remember(context, revision, response, channelId) {
        permission && manager != null && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(channelId)?.importance != NotificationManager.IMPORTANCE_NONE
    }
    val status = when {
        !permission && !denied -> "允许通知"
        !enabled -> "已关闭"
        else -> "横幅与声音"
    }
    fun open() {
        if (Build.VERSION.SDK_INT >= 33 && !permission && !denied) {
            request.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val channel = permission && manager != null && manager.areNotificationsEnabled() && runCatching {
            if (channelId == QUOTA_ALERT_CHANNEL) QuotaAlerts.ensureChannel(context)
            else if (manager.getNotificationChannel(channelId) == null)
                manager.createNotificationChannel(NotificationChannel(channelId, channelName,
                    NotificationManager.IMPORTANCE_DEFAULT))
            manager.getNotificationChannel(channelId) != null
        }.getOrDefault(false)
        val intent = if (channel) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
        else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        context.openAlertSettings(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }
    Row(Modifier.fillMaxWidth().testTag("notification-channel-$channelId")
        .clip(RoundedCornerShape(15.dp)).clickable(role = Role.Button, onClick = ::open)
        .heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Glyph(Mark.ALERT, if (enabled) Tide else Copper, 19.dp)
        Strong(if (enabled) "系统通知已开启" else "系统通知", 15,
            modifier = Modifier.weight(1f), lines = Int.MAX_VALUE)
        Strong(status, 14, if (enabled) Tide else Copper, lines = 2)
        Glyph(Mark.NEXT, Quiet, 15.dp)
    }
}
