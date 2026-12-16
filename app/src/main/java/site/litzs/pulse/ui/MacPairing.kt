package site.litzs.pulse.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import site.litzs.pulse.data.*

@Composable
internal fun MacPairingEntry(settings: SettingsState) {
    val revision by ServiceProfile.revision.collectAsState()
    val routes = remember(revision) { ServiceProfile.routes }
    val link = remember(settings.pairing, settings.servicesReady, routes) { MacLink.from(settings) }
    var open by remember(link) { mutableStateOf(false) }
    Shortcut(
        Mark.PC, "连接 Mac",
        if (link == null) "先在上方完成手机配对" else "生成一次性配对码，管理桌面端只读访问",
        Tide, SoftSea,
    ) { open = true }
    if (open) MacPairingDialog(link, { open = false })
}

internal fun macClip(edge: String, code: String): ClipData {
    val payload = edge + "\n" + code.chunked(4).joinToString("-")
    return ClipData.newPlainText("Litz Mac", payload).apply {
        description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
}

@Composable
internal fun MacPairingDialog(
    link: MacLink?,
    close: () -> Unit,
    copy: ((ClipData) -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(link) { mutableStateOf<MacStatus?>(null) }
    var action by remember(link) { mutableStateOf<MacAction?>(if (link == null) null else MacAction.STATUS) }
    var warning by remember(link) { mutableStateOf("") }
    var hint by remember(link) { mutableStateOf("") }
    var confirm by remember(link) { mutableStateOf(false) }
    var now by remember(link) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    val leave by rememberUpdatedState(close)
    DisposableEffect(link, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                status = null
                leave()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // A dropped response must never cause a second issue, cancel or revoke.
    // A later, explicit status query recovers the truth without replaying a write.
    LaunchedEffect(link, action) {
        val op = action ?: return@LaunchedEffect
        if (link == null) return@LaunchedEffect
        hint = ""
        warning = ""
        confirm = false
        try {
            status = link.request(op)
            now = System.currentTimeMillis() / 1000L
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = null
            warning = (e as? MacLinkFailure)?.hint ?: "未能确认当前状态，请检查网络后重新查询。"
        } finally {
            action = null
        }
    }

    // Poll only while this secure dialog holds a pending code, not on startup,
    // in the background, or on each return to the Connection screen.
    LaunchedEffect(status) {
        val ends = status?.expiresAt ?: return@LaunchedEffect
        while (now < ends) {
            delay(1000L)
            now = System.currentTimeMillis() / 1000L
        }
    }
    LaunchedEffect(link, action, status) {
        val issued = status ?: return@LaunchedEffect
        if (link == null || action != null || issued.expiresAt == 0L) return@LaunchedEffect
        while (now < issued.expiresAt) {
            delay((issued.expiresAt - now).coerceIn(1L, 8L) * 1000L)
            if (now < issued.expiresAt) {
                try {
                    val latest = link.request(MacAction.STATUS)
                    if (latest.expiresAt != issued.expiresAt || latest.enabled != issued.enabled) {
                        status = latest
                        warning = ""
                        hint = when {
                            latest.expiresAt != 0L -> "配对码已更新。"
                            latest.enabled && !issued.enabled -> "Mac 已连接，可在桌面查看数据。"
                            latest.enabled -> "配对码已失效，当前有一台 Mac 获得授权。"
                            else -> "配对码已失效。"
                        }
                        return@LaunchedEffect
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep the clock running even if a status check times out.
                }
            }
        }
        if (issued.code != null) {
            status = MacStatus(issued.enabled, 0)
            hint = "配对码已过期，请重新生成。"
        }
    }

    val current = status
    val busy = action != null
    val pending = current != null && current.expiresAt > now
    val code = current?.code?.takeIf { pending }
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(28.dp), color = Panel) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Mark.PC, Tide, SoftSea)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Strong("连接 Mac", 20)
                        Small(if (current?.enabled == true) "已授权一台 Mac" else "桌面端只读", Tide)
                    }
                    TextButton(onClick = close) { Text("完成") }
                }
                if (link == null) {
                    Text("先在连接设置中配对这部手机，再为 Mac 生成一次性配对码。", color = Print)
                } else if (confirm) {
                    Strong("撤销 Mac 的访问权限？", 17, lines = 2)
                    Text("桌面端将无法再刷新数据，待用的配对码也会失效。手机保持连接。", color = Quiet)
                    Button({ action = MacAction.REVOKE }, Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Copper)) { Text("确认撤销") }
                    TextButton({ confirm = false }, Modifier.fillMaxWidth()) { Text("保留连接") }
                } else {
                    Text("Mac 可查看服务器状态、AI 额度和 RSS 未读数，不能发起管理操作。", color = Quiet)
                    if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    if (warning.isNotBlank()) {
                        Text(warning, color = Copper)
                        OutlinedButton({ action = MacAction.STATUS }, Modifier.fillMaxWidth()) { Text("重新查询") }
                    }
                    if (current != null) {
                        if (current.enabled) {
                            Small("配对另一台 Mac 后，原来的 Mac 将失去访问权限。手机绑定不受影响。", lines = 4)
                        }
                        if (pending) {
                            val seconds = current.expiresAt - now
                            Surface(color = SoftSea, shape = RoundedCornerShape(18.dp)) {
                                Column(Modifier.fillMaxWidth().padding(14.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Small("配对码剩余 " + (seconds / 60) + " 分 " + (seconds % 60) + " 秒", Tide)
                                    if (code != null) {
                                        Text(code.chunked(4).joinToString(" "), color = Print,
                                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                                            fontSize = 20.sp, lineHeight = 28.sp, textAlign = TextAlign.Center)
                                        Text(link.edge, color = Quiet, fontSize = 14.sp, textAlign = TextAlign.Center)
                                    } else {
                                        Text("配对码只展示一次。若未保存，可重新生成。", color = Print)
                                    }
                                }
                            }
                        }
                        if (code != null) {
                            Small("在 Mac 的「服务器连接 → 手机配对」中填写地址和配对码。请勿转发给他人。", lines = 4)
                            Button({
                                hint = try {
                                    val clip = macClip(link.edge, code)
                                    if (copy != null) copy(clip)
                                    else checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                                    "地址和配对码已复制"
                                } catch (_: Exception) {
                                    "无法复制，请在 Mac 手动输入。"
                                }
                            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("复制地址和配对码") }
                        } else if (!link.canIssue) {
                            Text("Mac 当前只支持 /pulse-edge 地址。请先确认服务器路径，已有授权仍可撤销。", color = Copper)
                        } else {
                            Button({ action = MacAction.ISSUE }, Modifier.fillMaxWidth(), enabled = !busy) {
                                Text(if (pending) "重新生成配对码" else "生成配对码")
                            }
                            Small("15 分钟内有效，仅可使用一次。重新生成会让上一个配对码失效。", lines = 4)
                        }
                        if (hint.isNotBlank()) Text(hint, color = Tide)
                        if (pending) {
                            OutlinedButton({ action = MacAction.CANCEL }, Modifier.fillMaxWidth(), enabled = !busy) {
                                Text("作废配对码")
                            }
                        }
                        if (current.enabled) {
                            TextButton({ confirm = true }, Modifier.fillMaxWidth(), enabled = !busy) {
                                Text("撤销 Mac 授权", color = Copper)
                            }
                        }
                    }
                }
            }
        }
    }
}
