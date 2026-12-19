package site.litzs.pulse.ui

import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.ConnectionState
import site.litzs.pulse.data.Reminder
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.data.SystemStatus

// ===================== 面板 =====================

@Composable
fun DashboardScreen(
    ui: AppUiState,
    settings: SettingsState,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit,
    onSubscriptions: () -> Unit,
    onAddReminder: (String, String) -> Unit,
    onRemoveReminder: (String) -> Unit,
    onSyncWidget: () -> Unit,
    cloudPanel: (@Composable () -> Unit)? = null,
) {
    var showReminderDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (cloudPanel != null) {
            cloudPanel()
        } else {
            ComputerActionsEntry(settings.rustEnabled)
            ConnectionCard(ui = ui, onRefresh = onRefresh, onReconnect = onReconnect)
            SystemCard(status = ui.lastStatus)
        }
        OutlinedButton(onClick = onSubscriptions) { Text("管理 AI 订阅") }
        ReminderCard(
            reminders = settings.reminders,
            onAdd = { showReminderDialog = true },
            onRemove = onRemoveReminder,
        )
        OutlinedButton(onClick = onSyncWidget, modifier = Modifier.fillMaxWidth()) {
            Text(if (cloudPanel != null) "同步订阅与提醒到桌面" else "同步数据到桌面小组件")
        }
        if (cloudPanel == null && ui.message.isNotBlank()) {
            Text(ui.message, style = MaterialTheme.typography.bodySmall)
        }
        if (cloudPanel == null)
            ui.lastError?.let {
                Text(
                    "错误：" + it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
    }

    if (showReminderDialog) {
        AddReminderDialog(
            onDismiss = { showReminderDialog = false },
            onConfirm = { title, time ->
                onAddReminder(title, time)
                showReminderDialog = false
            },
        )
    }
}

@Composable
private fun ConnectionCard(ui: AppUiState, onRefresh: () -> Unit, onReconnect: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("连接状态", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.width(8.dp))
                val online = ui.connection == ConnectionState.CONNECTED && ui.peerOnline == true
                Text(
                    text =
                        if (online) "● 电脑在线"
                        else if (ui.connection != ConnectionState.CONNECTED) "中转未连接"
                        else if (ui.peerOnline == false) "电脑离线" else "等待心跳",
                    color = if (online) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onRefresh) { Text("刷新") }
                TextButton(onClick = onReconnect) { Text("重连") }
            }
            Text(
                "最后连接时间：" + formatClock(ui.connectedAt),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "最后状态时间：" + formatClock(ui.lastStatusAt),
                style = MaterialTheme.typography.bodySmall,
            )
            ui.lastStatus
                ?.hostname
                ?.takeIf { it.isNotBlank() }
                ?.let { Text("主机：" + it, style = MaterialTheme.typography.bodySmall) }
            if (ui.helloInfo.isNotBlank()) {
                Text(ui.helloInfo, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SystemCard(status: SystemStatus?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("系统状态", style = MaterialTheme.typography.titleMedium)
            if (status == null) {
                Text("暂无数据，点“刷新”获取 system_info", style = MaterialTheme.typography.bodySmall)
            } else {
                MetricRow(
                    label = "CPU",
                    percent = status.cpuPercent,
                    detail = if (status.cpuCount > 0) status.cpuCount.toString() + " 核" else "",
                )
                MetricRow(
                    label = "内存",
                    percent = status.memoryPercent,
                    detail =
                        formatGb(status.memoryUsedGb) +
                            " / " +
                            formatGb(status.memoryTotalGb) +
                            " GB",
                )
                MetricRow(
                    label = "磁盘",
                    percent = status.diskPercent,
                    detail =
                        formatGb(status.diskUsedGb) + " / " + formatGb(status.diskTotalGb) + " GB",
                )
                Text(
                    "运行时间：" + formatUptime(status.uptimeSec) + " · " + status.platform,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun MetricRow(label: String, percent: Float, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Spacer(modifier = Modifier.weight(1f))
            Text(percent.toInt().toString() + "%", style = MaterialTheme.typography.bodyMedium)
            if (detail.isNotBlank()) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
        }
        LinearProgressIndicator(
            progress = { (percent / 100f).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ReminderCard(reminders: List<Reminder>, onAdd: () -> Unit, onRemove: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("今日提醒", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onAdd) { Icon(Icons.Filled.Add, contentDescription = "添加提醒") }
            }
            if (reminders.isEmpty()) {
                Text("今天还没有提醒", style = MaterialTheme.typography.bodySmall)
            } else {
                val sorted = reminders.sortedBy { it.time }
                sorted.take(3).forEach { reminder ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            reminder.time,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            reminder.title,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onRemove(reminder.id) }) {
                            Icon(Icons.Filled.Delete, contentDescription = "删除提醒")
                        }
                    }
                }
                if (sorted.size > 3) {
                    Text(
                        "共 " + sorted.size + " 条，这里只显示最近 3 条",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun AddReminderDialog(onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var title by remember { mutableStateOf("") }
    var time by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加今日提醒") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("标题") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = time,
                    onValueChange = { time = it },
                    label = { Text("时间 HH:mm") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(title, time) },
                enabled = title.isNotBlank() && time.isNotBlank(),
            ) {
                Text("添加")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ===================== 截图 =====================

@Composable
fun ScreenshotScreen(ui: AppUiState, onCapture: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle("远程截图")
        Text("截取电脑当前画面，图片会显示在这里。", style = MaterialTheme.typography.bodySmall)
        Button(onClick = onCapture, enabled = !ui.screenshotLoading) {
            Text(if (ui.screenshotLoading) "截图中…" else "请求截图")
        }
        if (ui.screenshotLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        ui.screenshotError?.let { Text("截图失败：" + it, color = MaterialTheme.colorScheme.error) }
        // base64 解码放到后台线程：大截图（2560x1440 JPEG）在 composition 主线程解码会卡帧。
        val base64 = ui.screenshotBase64
        val decodeState by
            produceState<Pair<ByteArray?, Boolean>?>(initialValue = null, base64) {
                value =
                    if (base64.isNullOrBlank()) {
                        null to false
                    } else {
                        val bytes =
                            withContext(Dispatchers.Default) {
                                try {
                                    Base64.decode(base64, Base64.DEFAULT)
                                } catch (e: Exception) {
                                    null
                                }
                            }
                        bytes to true
                    }
            }
        val imageBytes = decodeState?.first
        val decodeFailed = decodeState?.second == true && imageBytes == null
        if (imageBytes != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                AsyncImage(
                    // Coil 2.x 支持 ByteArray/Bitmap 数据源；data URI 是 Coil 3 才支持，这里先解 base64。
                    model = imageBytes,
                    contentDescription = "远程截图",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else if (decodeFailed) {
            Text("截图解码失败", color = MaterialTheme.colorScheme.error)
        } else if (!ui.screenshotLoading && ui.screenshotError == null) {
            Text("还没有截图", style = MaterialTheme.typography.bodySmall)
        }
    }
}

// ===================== 文件 =====================

@Composable
fun FilesScreen(ui: AppUiState, onUpload: (Uri) -> Unit) {
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) onUpload(uri)
        }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle("传送文件")
        Text("发送到电脑的下载目录，单个文件最大 200 MB。", style = MaterialTheme.typography.bodySmall)
        Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !ui.uploading) {
            Text(if (ui.uploading) "上传中…" else "选择文件并上传")
        }
        if (ui.uploading) {
            Text(ui.uploadName, style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(
                progress = { (ui.uploadProgress / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(ui.uploadProgress.toString() + "%", style = MaterialTheme.typography.bodySmall)
        }
        ui.uploadResult?.let { Text(it, color = Color(0xFF2E7D32)) }
        ui.uploadError?.let { Text("上传失败：" + it, color = MaterialTheme.colorScheme.error) }
        ui.lastError?.let { Text("连接错误：" + it, style = MaterialTheme.typography.bodySmall) }
    }
}

// ===================== 剪贴板 =====================

@Composable
fun ClipboardScreen(ui: AppUiState, onFetch: () -> Unit, onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle("剪贴板")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onFetch) { Text("拉取电脑剪贴板") }
        }
        if (ui.clipboardError != null) {
            Text("错误：" + ui.clipboardError, color = MaterialTheme.colorScheme.error)
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("电脑剪贴板内容", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    if (ui.clipboardRemote.isBlank()) "（尚未拉取或内容为空）" else ui.clipboardRemote,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("要发送到电脑的文本") },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onSend(text) }, enabled = text.isNotBlank() && !ui.clipboardSending) {
            Text(if (ui.clipboardSending) "发送中…" else "发送到电脑")
        }
    }
}

// ===================== 设置 =====================

@Composable
fun SettingsScreen(
    ui: AppUiState,
    settings: SettingsState,
    onSave: (String, String, String) -> Unit,
    onSaveCommand: (String) -> Unit,
    onTest: (String, String, String) -> Unit,
    pulse: PulseUi,
    onLegacy: (Boolean) -> Unit,
) {
    var serverUrl by remember(settings.loaded) { mutableStateOf(settings.serverUrl) }
    var token by remember(settings.loaded) { mutableStateOf(settings.token) }
    var deviceId by remember(settings.loaded) { mutableStateOf(settings.deviceId) }
    var command by remember(settings.loaded) { mutableStateOf(settings.defaultCommand) }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Heading("连接设置", "手机授权与可选电脑通道")
        ConnectionEditor(settings, pulse)
        MacPairingEntry(settings)
        site.litzs.pulse.sync.RealtimeSyncEntry()
        ComputerActionsEntry(settings.rustEnabled)
        if (site.litzs.pulse.data.Part.TOOLS in site.litzs.pulse.data.LocalParts.current) RustDeskOptions(settings)
        if (site.litzs.pulse.data.Part.TOOLS in site.litzs.pulse.data.LocalParts.current) {
            Card(
                Modifier.fillMaxWidth(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("旧版工具", style = MaterialTheme.typography.titleMedium)
                    Text("独立于 RustDesk 和服务器监控。没有运行旧版程序时保持关闭。", color = Fog)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("启用旧版 WebSocket 工具")
                            Text(
                                "仅在电脑运行旧版 Agent 时打开",
                                color = Fog,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        androidx.compose.material3.Switch(
                            checked = settings.legacyEnabled,
                            onCheckedChange = onLegacy,
                        )
                    }
                    if (settings.legacyEnabled) {
                        OutlinedTextField(
                            value = serverUrl,
                            onValueChange = { serverUrl = it },
                            label = { Text("服务器地址") },
                            supportingText = { Text("例：wss://relay.example.org/ws") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = token,
                            onValueChange = { token = it },
                            label = { Text("Token") },
                            visualTransformation =
                                androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = deviceId,
                            onValueChange = { deviceId = it },
                            label = { Text("目标设备 ID（agent 的 device_id）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onSave(serverUrl, token, deviceId) }) { Text("保存") }
                            OutlinedButton(
                                onClick = { onTest(serverUrl, token, deviceId) },
                                enabled = !ui.testRunning,
                            ) {
                                Text(if (ui.testRunning) "测试中…" else "测试连接")
                            }
                        }
                        ui.testResult?.let { result ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text("测试结果", style = MaterialTheme.typography.labelMedium)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(result, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (
            settings.legacyEnabled &&
                site.litzs.pulse.data.Part.TOOLS in site.litzs.pulse.data.LocalParts.current
        ) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                label = { Text("默认快捷命令名") },
                supportingText = { Text("填写电脑端已配置的预设名称。展开桌面小组件后可以运行。") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { onSaveCommand(command) }, enabled = command.isNotBlank()) {
                Text("保存默认命令")
            }
        }
        if (settings.legacyEnabled && ui.message.isNotBlank()) {
            Text(ui.message, style = MaterialTheme.typography.bodySmall)
        }
    }
}

// ===================== 工具函数 =====================

private fun formatClock(ts: Long): String {
    if (ts <= 0L) return "—"
    return try {
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))
    } catch (e: Exception) {
        "—"
    }
}

private fun formatGb(value: Double): String = String.format(Locale.US, "%.1f", value)

private fun formatUptime(seconds: Long): String {
    if (seconds <= 0L) return "—"
    val days = seconds / 86_400L
    val hours = (seconds % 86_400L) / 3_600L
    val minutes = (seconds % 3_600L) / 60L
    return when {
        days > 0 -> days.toString() + " 天 " + hours + " 小时"
        hours > 0 -> hours.toString() + " 小时 " + minutes + " 分"
        else -> minutes.toString() + " 分钟"
    }
}
