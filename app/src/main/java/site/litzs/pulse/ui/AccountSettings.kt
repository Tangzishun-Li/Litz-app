package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.desktop.PcActions
import site.litzs.pulse.desktop.PcMode

@Composable
internal fun AccountGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.padding(start = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
        PanelBox(color = MaterialTheme.colorScheme.surfaceContainer, pad = 4, content = content)
    }
}

@Composable
internal fun AccountDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun AccountRow(title: String, value: String = "", open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .clickable(role = Role.Button, onClick = open)
        .heightIn(min = 58.dp).padding(horizontal = 14.dp, vertical = 12.dp)) {
        val stacked = maxWidth < with(LocalDensity.current) { 245.sp.toDp() }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, color = colors.onSurface, fontSize = 16.sp, lineHeight = 23.sp,
                    fontWeight = FontWeight.Medium)
                if (stacked && value.isNotBlank())
                    Text(value, color = colors.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp)
            }
            if (!stacked && value.isNotBlank())
                Text(value, color = colors.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp)
            Glyph(Mark.NEXT, colors.onSurfaceVariant, 16.dp)
        }
    }
}

@Composable
internal fun AccountSwitch(title: String, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium)
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

// Keep credentials and connection details out of the overview and the system recent-apps preview.
@Composable
internal fun AccountEditor(
    title: String, close: () -> Unit, busy: State<Boolean>? = null, content: @Composable ColumnScope.() -> Unit,
) {
    val dismiss: () -> Unit = { if (busy?.value != true) close() }
    ReturnDialog(dismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        val colors = MaterialTheme.colorScheme
        PanelSystemBars(lightTop = colors.background.luminance() > .5f)
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = 660.dp).fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                IconButton(dismiss, enabled = busy?.value != true) {
                    Glyph(Mark.BACK, colors.onSurface, 22.dp, "返回账号设置")
                }
                Text(title, Modifier.weight(1f), color = colors.onSurface,
                    fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
            }
            if (busy?.value == true) LinearProgressIndicator(Modifier.widthIn(max = 660.dp).fillMaxWidth())
            Column(Modifier.widthIn(max = 660.dp).fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState()).padding(screenPadding)) {
                PanelBox(color = colors.surfaceContainer, pad = 16) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = content)
                }
            }
        }
    }
}

@Composable
internal fun AccountComputerEntry(settings: SettingsState) {
    val console = PcActions.get(LocalContext.current)
    val state by console.state.collectAsState()
    var open by remember(settings.fleetAuthEpoch) { mutableStateOf(false) }
    val detail = when {
        !state.paired -> "未配对"
        state.mode == PcMode.RELAY -> "服务端转发"
        else -> "直连"
    }
    AccountRow("电脑快捷操作", detail) { open = true }
    if (open) ComputerActionsDialog(console, settings.rustEnabled, { open = false })
}

@Composable
internal fun LegacyToolsEntry(
    ui: AppUiState, settings: SettingsState, onLegacy: (Boolean) -> Unit,
    onSave: (String, String, String) -> Unit, onTest: (String, String, String) -> Unit,
    onSaveCommand: (String) -> Unit,
) {
    var open by remember(settings.fleetAuthEpoch) { mutableStateOf(false) }
    AccountRow("旧版工具", if (settings.legacyEnabled) "已开启" else "已关闭") { open = true }
    if (open) AccountEditor("旧版工具", { open = false }) {
        AccountSwitch("启用旧版 WebSocket 工具", settings.legacyEnabled, change = onLegacy)
        if (!settings.legacyEnabled) {
            Text("仅在电脑运行旧版 Agent 时开启。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            var serverUrl by remember { mutableStateOf(settings.serverUrl) }
            var token by remember { mutableStateOf(settings.token) }
            var deviceId by remember { mutableStateOf(settings.deviceId) }
            var command by remember { mutableStateOf(settings.defaultCommand) }
            OutlinedTextField(serverUrl, { serverUrl = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("服务器地址") }, placeholder = { Text("wss://relay.example.org/ws") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Token") }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
            OutlinedTextField(deviceId, { deviceId = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("目标设备 ID") }, placeholder = { Text("Agent 的 device_id") })
            Button({ onSave(serverUrl, token, deviceId) }, Modifier.fillMaxWidth()) { Text("保存连接") }
            OutlinedButton({ onTest(serverUrl, token, deviceId) }, Modifier.fillMaxWidth(), enabled = !ui.testRunning) {
                Text(if (ui.testRunning) "测试中…" else "测试旧版连接")
            }
            ui.testResult?.let { Text(it, color = MaterialTheme.colorScheme.onSurface) }
            HorizontalDivider()
            OutlinedTextField(command, { command = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("默认快捷命令名") }, placeholder = { Text("电脑端预设名称") })
            FilledTonalButton({ onSaveCommand(command) }, Modifier.fillMaxWidth(), enabled = command.isNotBlank()) {
                Text("保存默认命令")
            }
            if (ui.message.isNotBlank()) Text(ui.message, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
