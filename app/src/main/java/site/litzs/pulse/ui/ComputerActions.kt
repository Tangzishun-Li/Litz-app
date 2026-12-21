package site.litzs.pulse.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part
import site.litzs.pulse.desktop.*

@Composable
internal fun ComputerActionsEntry(rustEnabled: Boolean, console: PcActions = PcActions.get(LocalContext.current)) {
    if (Part.TOOLS !in LocalParts.current) return
    val state by console.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    Shortcut(Mark.PC, "电脑快捷操作",
        when {
            !state.paired -> "配对 Litz 电脑助手，可直连或通过服务端连接"
            state.mode == PcMode.RELAY -> "服务端转发  ·  启动 RustDesk、切换 Bettbox 和添加磁贴"
            else -> "直连电脑  ·  启动 RustDesk、切换 Bettbox 和添加磁贴"
        },
        Plum, SoftPlum) { open = true }
    if (open) ComputerActionsDialog(console, rustEnabled, { open = false })
}

@Composable
internal fun ComputerActionsDialog(
    console: PcActions,
    rustEnabled: Boolean,
    close: () -> Unit,
    addTile: ((PcTile, (String) -> Unit) -> Unit)? = null,
) {
    Dialog(onDismissRequest = close, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
    )) {
        ComputerActionsPanel(console, rustEnabled, close, addTile)
    }
}

@Composable
internal fun ComputerActionsPanel(
    console: PcActions,
    rustEnabled: Boolean,
    close: () -> Unit,
    addTile: ((PcTile, (String) -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val view by console.state.collectAsState()
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    LaunchedEffect(view.last, view.active) { scroll.scrollTo(0) }
    val active = view.active
    val busy = active != null
    var confirm by remember(view.paired) { mutableStateOf(false) }
    var tileNote by remember { mutableStateOf("") }
    fun send(action: PcAction, code: String = "", relay: Boolean = false) {
        tileNote = ""
        confirm = false
        scope.launch {
            val result = console.perform(action, code, relay)
            if (result.issue == PcIssue.BUSY) Toast.makeText(context, result.title, Toast.LENGTH_SHORT).show()
        }
    }
    fun setRelay(enabled: Boolean) {
        tileNote = ""
        confirm = false
        scope.launch {
            val result = console.setRelay(enabled)
            if (result.issue == PcIssue.BUSY) Toast.makeText(context, result.title, Toast.LENGTH_SHORT).show()
        }
    }
    Surface(Modifier.padding(16.dp).widthIn(max = 460.dp).fillMaxWidth(),
        color = Panel, shape = RoundedCornerShape(28.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Strong("电脑快捷操作", 20, lines = 2)
                    Small(
                        when {
                            !view.paired -> "电脑助手  ·  未配对"
                            view.mode == PcMode.RELAY -> "服务端转发  ·  已配对"
                            else -> "Tailscale 直连  ·  已配对"
                        },
                        Tide,
                    )
                }
                IconButton(close) { Glyph(Mark.CLOSE, Quiet, 23.dp, "关闭电脑快捷操作") }
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                val result = view.last
                if (active != null) {
                    Small(active.pending, Tide)
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Tide)
                } else if (result != null) {
                    val issue = result.issue
                    PanelBox(color = if (issue == null) SoftSea else SoftOrange, pad = 12) {
                        Strong(result.title, 15, if (issue == null) Tide else Copper, lines = 2)
                        if (issue == null) result.status?.let { status ->
                            Small("上次查询  ·  RustDesk " + status.deskText + "  ·  Bettbox " + status.modeText,
                                Tide, lines = 4)
                        }
                        result.guidance(rustEnabled)?.let { Small(it, if (issue == null) Tide else Copper, lines = 4) }
                    }
                }
                if (confirm) {
                    Text("仅忘记这台电脑的快捷操作凭据。原有手机配对、远程桌面和电脑设置均会保留。", color = Print)
                    Button({ send(PcAction.FORGET) }, Modifier.fillMaxWidth(), enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Copper)) { Text("确认断开") }
                    TextButton({ confirm = false }, Modifier.fillMaxWidth()) { Text("保留配对") }
                } else {
                    if (!view.paired) {
                        PairComputer(busy) { code, relay -> send(PcAction.PAIR, code, relay) }
                    } else {
                        RelayModeRow(
                            checked = view.mode == PcMode.RELAY,
                            enabled = !busy,
                            onChange = { setRelay(it) },
                            tag = "pc-relay-mode",
                            pairing = false,
                        )
                        AppCommands(rustEnabled, !busy) { send(it) }
                    }
                    HorizontalDivider(color = Line)
                    Strong("下拉快捷设置", 16)
                    PcTile.entries.forEach { tile ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Strong(tile.label, 15, lines = 2)
                                Small(if (tile == PcTile.RUST) "仅启动已有服务" else "在两种模式间切换", lines = 3)
                            }
                            TextButton(onClick = {
                                val report: (String) -> Unit = {
                                    tileNote = it
                                    Toast.makeText(context, it, Toast.LENGTH_LONG).show()
                                }
                                if (addTile != null) addTile(tile, report) else tile.add(context, report)
                            }, enabled = !busy, modifier = Modifier.testTag("pc-add-" + tile.name)) {
                                Glyph(Mark.ADD, Tide, 18.dp, null)
                                Text("添加", color = Tide)
                            }
                        }
                    }
                    if (tileNote.isNotEmpty()) Text(tileNote, color = Quiet)
                    if (view.paired) TextButton({ confirm = true }, Modifier.fillMaxWidth(), enabled = !busy) {
                        Text("断开并忘记电脑", color = Copper)
                    }
                }
            }
        }
    }
}

@Composable
private fun PairComputer(busy: Boolean, pair: (String, Boolean) -> Unit) {
    val focus = LocalFocusManager.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var code by remember { mutableStateOf("") }
    var scan by remember { mutableStateOf(false) }
    var relay by remember { mutableStateOf(false) }
    val candidate = remember(code) { PcKey.parse(code) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) code = ""
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Text("在 Litz 电脑助手中为这部手机生成连接串。请保持电脑端 Tailscale 在线。", color = Quiet)
    RelayModeRow(
        checked = relay,
        enabled = !busy,
        onChange = { relay = it },
        tag = "pc-pair-relay",
        pairing = true,
    )
    FilledTonalButton({ scan = true }, Modifier.fillMaxWidth(), enabled = !busy) {
        Glyph(Mark.SCAN, Tide, 21.dp, null)
        Spacer(Modifier.width(8.dp))
        Text("扫描电脑二维码", color = Tide)
    }
    OutlinedTextField(value = code, onValueChange = { code = it.take(161) }, singleLine = true,
        enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("pc-pair-code"),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        label = { Text("或手动粘贴连接串") })
    if (candidate != null) Small("请核对电脑地址  " + candidate.address, Tide, lines = 3)
    else if (code.isNotEmpty()) Small(PcIssue.BAD_CODE.detail, Copper, lines = 3)
    Button({
        focus.clearFocus()
        pair(code, relay)
    }, Modifier.fillMaxWidth(), enabled = candidate != null && !busy) { Text("验证并配对") }
    if (scan) CodeCamera("扫描电脑二维码", "对准 Litz 电脑助手中的专属二维码。",
        PcIssue.BAD_CODE.detail, { scan = false }) { raw ->
        if (PcKey.parse(raw) == null) false else {
            code = raw
            scan = false
            true
        }
    }
}

@Composable
private fun RelayModeRow(
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    tag: String,
    pairing: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onChange,
        ).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Strong("通过服务端连接", 15)
            Small(
                when {
                    pairing && checked -> "手机无需开启 Tailscale。首次核验和后续操作都经已绑定的服务端转发。"
                    pairing -> "直连时，手机和电脑需在同一个 Tailscale 网络。已开通转发可打开此开关。"
                    checked -> "手机无需开启 Tailscale。操作经已绑定的服务端转发，失败时不会自动切回直连。"
                    else -> "手机通过 Tailscale 直连。开启后改由服务端转发，电脑地址和连接串留在本机。"
                },
                lines = 4,
            )
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun AppCommands(rustEnabled: Boolean, enabled: Boolean, perform: (PcAction) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Strong("Litz 电脑助手", 16, modifier = Modifier.weight(1f), lines = 2)
        TextButton({ perform(PcAction.CHECK) }, enabled = enabled) { Text("查询状态") }
    }
    Button({ perform(PcAction.START) }, Modifier.fillMaxWidth(), enabled = enabled && rustEnabled,
        colors = ButtonDefaults.buttonColors(containerColor = Navy, contentColor = Color.White)) {
        Text("启动 RustDesk 服务")
    }
    if (!rustEnabled) Small(PcIssue.RUST_OFF.detail, Copper, lines = 3)
    Strong("Bettbox 模式", 16)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ perform(PcAction.SYSTEM) }, Modifier.weight(1f), enabled = enabled,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) { Text("系统代理") }
        OutlinedButton({ perform(PcAction.TUN) }, Modifier.weight(1f), enabled = enabled,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) { Text("虚拟网卡") }
    }
}
