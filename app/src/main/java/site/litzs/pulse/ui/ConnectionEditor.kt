package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun ServicePairing(known: Boolean, onDone: () -> Unit) {
    ServicePairingForm(known, remember { mutableStateOf(false) }, onDone)
}

@Composable
private fun ServicePairingForm(known: Boolean, submitting: MutableState<Boolean>, onDone: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val repo = remember { SettingsRepository(ctx) }
    val scope = rememberCoroutineScope()
    val fixed = known && ServiceProfile.routes.ready
    var base by remember { mutableStateOf("") }
    var extra by remember { mutableStateOf("") }
    var split by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var sending by submitting
    var note by remember { mutableStateOf("") }
    if (fixed) Text("已保存服务地址。换机请使用新令牌。", color = MaterialTheme.colorScheme.onSurfaceVariant)
    else {
        Text("填写 Litz 服务端提供的 HTTPS 地址与一次性令牌。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(base, {base = it.take(1024)}, Modifier.fillMaxWidth(), singleLine = true, enabled = !sending,
            label = { Text(if (split) "监控地址（含路径）" else "服务器地址") },
            placeholder = {Text(if (split) "https://cloud.example.org/pulse" else "https://cloud.example.org")},
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        TextButton(onClick = {split = !split}, enabled = !sending) {Text(if (split) "使用同一服务器" else "分开设置监控与服务地址")}
        if(split) OutlinedTextField(extra,{extra=it.take(1024)},Modifier.fillMaxWidth(),singleLine=true, enabled = !sending,
            label={Text("服务地址（含路径）")},placeholder={Text("https://cloud.example.org/pulse-edge")})
    }
    OutlinedTextField(token, { token=it.take(48) }, Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp), singleLine = true, enabled = !sending,
        label = { Text("一次性令牌") }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
    Text("只连接你信任的服务器。验证后用设备密钥签名。账号密钥和订阅链接仅在你启用相应的服务器代查时发送。",
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 21.sp)
    if (note.isNotEmpty()) Text(note, color = MaterialTheme.colorScheme.error)
    Button(onClick={
        if (sending) return@Button
        note=""
        val target = try {
            if (fixed) ServiceProfile.routes else ServiceRoutes.from(base, if (split) extra else "")
        } catch(e: IllegalArgumentException) {
            note = e.message ?: "请检查服务器地址"
            return@Button
        }
        sending=true
        val code = token
        token=""
        scope.launch {
            try {
                if(PhoneIdentity.activate(repo,code,target)) onDone()
                else note="未能绑定，请检查令牌、已绑定手机及系统时间。"
            } catch(e: CancellationException){throw e}
            catch(_: Exception){note="无法连接。请检查 HTTPS 证书、服务地址和网络。"}
            finally{sending=false}
        }
    }, enabled=!sending&&token.isNotBlank()&&(fixed||base.isNotBlank()&&(!split||extra.isNotBlank())), modifier=Modifier.fillMaxWidth()){
        Text(if(sending)"正在连接…" else "验证并绑定")
    }
}

@Composable
internal fun ConnectionEditor(settings: SettingsState, ui: PulseUi) {
    val bound = settings.pairing != null && settings.servicesReady
    val pending = settings.pairing != null && !bound
    val colors = MaterialTheme.colorScheme
    val ctx = LocalContext.current.applicationContext
    var requestedRecovery by remember(settings.fleetAuthEpoch) { mutableStateOf(false) }
    // Dispose any in-flight check and its results when the phone changes identity.
    key(settings.fleetAuthEpoch, bound, pending) {
        val scope = rememberCoroutineScope()
        var measuring by remember { mutableStateOf(false) }
        var results by remember { mutableStateOf(emptyList<String>()) }
        val test: @Composable () -> Unit = {
            TextButton(enabled = !measuring, onClick = {
                if (measuring) return@TextButton
                requestedRecovery = false
                measuring = true
                results = emptyList()
                scope.launch {
                    try {
                        results = PhoneIdentity.diagnostics()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        results = listOf("连接暂不可用，请稍后重试")
                    } finally {
                        measuring = false
                    }
                }
            }) { Text(if (measuring) "正在测试…" else "测试连接") }
        }
        val status = when {
            bound -> "已绑定这台手机"
            pending -> "保留了这台手机的绑定"
            settings.localOnly -> "仅本机使用"
            else -> "需要补全服务器地址"
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < with(LocalDensity.current) { 250.sp.toDp() }
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Badge(Mark.DEVICE, colors.onSecondaryContainer, colors.secondaryContainer, 40.dp)
                    Text(status, Modifier.weight(1f), color = colors.onSurface,
                        fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
                    if (bound && !compact) test()
                }
                if (bound && compact) test()
            }
        }
        if (bound && requestedRecovery) Text("已恢复原来的连接", color = colors.secondary)
        results.forEach { result ->
            Text(result, Modifier.padding(top = 6.dp),
                color = if ("签名通过" in result) colors.secondary else colors.error,
                fontSize = 15.sp, lineHeight = 22.sp)
        }
        if (pending) {
            val busy by ConnectionRecovery.busy.collectAsState()
            var message by remember { mutableStateOf("") }
            TextButton(enabled = !busy, onClick = {
                requestedRecovery = true
                message = ""
                scope.launch {
                    if (!ConnectionRecovery.restore(SettingsRepository(ctx), manual = true))
                        message = "暂未取得配置，请检查网络和系统时间。已保留本机资料。"
                }
            }) { Text(if (busy) "正在恢复连接…" else "重新读取原服务配置") }
            if (message.isNotBlank()) Text(message, color = colors.error)
        }
    }
}

@Composable
internal fun ServerSettingsEntry(settings: SettingsState) {
    val bound = settings.pairing != null && settings.servicesReady
    var open by remember(settings.fleetAuthEpoch, bound) { mutableStateOf(false) }
    val title = if (bound) "服务地址与绑定" else "连接自己的服务器"
    AccountRow(title) { open = true }
    if (!open) return
    val submitting = remember { mutableStateOf(false) }
    AccountEditor(title, { open = false }, submitting) {
        var show by remember { mutableStateOf(false) }
        var rebind by remember { mutableStateOf(false) }
        if (bound) {
            OutlinedButton({ show = !show }, Modifier.fillMaxWidth()) {
                Text(if (show) "隐藏地址" else "查看服务地址")
            }
            if (show) {
                Text("监控　" + ServiceProfile.routes.hub)
                Text("服务　" + ServiceProfile.routes.edge)
            }
            FilledTonalButton({ if (!submitting.value) rebind = !rebind }, Modifier.fillMaxWidth(), enabled = !submitting.value) {
                Text(if (rebind) "收起绑定" else "使用新令牌重新绑定")
            }
        }
        if (!bound || rebind) ServicePairingForm(bound, submitting) { open = false }
    }
}

@Composable
internal fun RustDeskOptions(s: SettingsState) {
    var open by remember(s.fleetAuthEpoch) { mutableStateOf(false) }
    val status = when {
        !s.rustEnabled -> "已关闭"
        s.desktopRoute == null -> "待配置"
        else -> "已开启"
    }
    AccountRow("RustDesk 电脑通道", status) { open = true }
    if (open) RustDeskEditor(s) { open = false }
}

@Composable
private fun RustDeskEditor(s: SettingsState, close: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val repo = remember(ctx) { SettingsRepository(ctx) }
    val scope = rememberCoroutineScope()
    val p = s.pairing
    val local = s.localDesktop
    val initial = p?.rustdesk ?: local?.id.orEmpty()
    var manual by remember(p, local) {
        mutableStateOf(p == null || initial.isNotEmpty() || p.rustdeskServer.isNotEmpty())
    }
    var id by remember(p, local) { mutableStateOf(initial) }
    var host by remember(p, local) { mutableStateOf(p?.rustdeskServer ?: local?.server.orEmpty()) }
    var key by remember(p, local) { mutableStateOf(p?.rustdeskKey ?: local?.key.orEmpty()) }
    var expanded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    val saving = remember { mutableStateOf(false) }
    // The next switch can be tapped before the new SettingsState reaches this screen.
    var rustEnabled by remember(s.rustEnabled) { mutableStateOf(s.rustEnabled) }
    var forceRelay by remember(s.forceRelay) { mutableStateOf(s.forceRelay) }
    var allowFiles by remember(s.allowFiles) { mutableStateOf(s.allowFiles) }
    fun save(enabled: Boolean = rustEnabled, relay: Boolean = forceRelay,
             files: Boolean = allowFiles, update: Boolean = false) {
        if (saving.value) return
        saving.value = true
        message = ""
        scope.launch {
            error = false
            try {
                repo.desktop(enabled, relay, files, if (!update) null else if (manual) id else "",
                    if (manual) host else "", if (manual) key else "")
                rustEnabled = enabled
                forceRelay = relay
                allowFiles = files
                if (update) message = "电脑通道已保存"
            } catch (e: IllegalArgumentException) {
                error = true
                message = e.message ?: "请检查设置"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
                message = "未能保存电脑通道"
            } finally {
                saving.value = false
            }
        }
    }
    AccountEditor("RustDesk 电脑通道", close, saving) {
        val editable = !saving.value
        AccountSwitch("启用 RustDesk", rustEnabled, editable) { save(enabled = it) }
        if (rustEnabled) {
            HorizontalDivider()
            AccountSwitch("优先使用中继", forceRelay, editable) { save(relay = it) }
            AccountSwitch("显示文件传输", allowFiles, editable) { save(files = it) }
            val route = s.desktopRoute
            Text(if (route == null) "尚无远程桌面配置" else "ID 末四位 " + route.id.takeLast(4),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton({ expanded = !expanded }, Modifier.fillMaxWidth(), enabled = editable) {
                Text(if (expanded) "收起连接参数" else "配置远程桌面")
            }
            if (expanded) {
                if (p != null) AccountSwitch("手动填写", manual, editable) { manual = it }
                if (manual) {
                    Text(if (p == null || s.fleet?.desktop == null) "仅填 ID 时使用 RustDesk 客户端的服务器配置。"
                        else "地址与公钥留空时沿用监控服务器的连接参数。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(id, { id = it.take(18) }, Modifier.fillMaxWidth(), singleLine = true,
                        enabled = editable, label = { Text("RustDesk ID") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(host, { host = it.take(260) }, Modifier.fillMaxWidth(), singleLine = true,
                        enabled = editable, label = { Text("ID 服务器或域名（可选）") })
                    OutlinedTextField(key, { key = it.take(90) }, Modifier.fillMaxWidth(), enabled = editable,
                        label = { Text("服务器公钥（与地址一起填写）") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                }
                Button({ save(update = true) }, Modifier.fillMaxWidth(), enabled = editable) {
                    Text(if (manual) "保存连接参数" else "恢复服务器配置")
                }
            }
        }
        if (message.isNotBlank())
            Text(message, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
    }
}
