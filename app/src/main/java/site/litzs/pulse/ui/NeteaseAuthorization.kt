package site.litzs.pulse.ui

import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*

/** Only the button handler accesses the clipboard. No text field, IME, saved state or clip history. */
@Composable
internal fun NeteaseAuthorization(
    link: NeteaseLink, close: () -> Unit, changed: (Boolean) -> Unit,
    paste: (() -> CharSequence?)? = null,
    changing: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var ticket by remember(link) { mutableStateOf<NeteaseStatus?>(null) }
    var input by remember(link) { mutableStateOf<NeteaseInput?>(null) }
    var remove by remember(link) { mutableStateOf(false) }
    var error by remember(link) { mutableStateOf("") }
    var refresh by remember(link) { mutableIntStateOf(0) }
    var loading by remember(link) { mutableStateOf(true) }
    var writing by remember(link) { mutableStateOf(false) }

    fun clear() {
        input?.clear()
        input = null
        remove = false
    }
    fun leave() {
        if (!writing) {
            clear()
            close()
        }
    }
    DisposableEffect(link, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) clear()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            clear()
        }
    }
    LaunchedEffect(link, refresh) {
        error = ""
        loading = true
        try {
            ticket = link.status()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = (e as? NeteaseProblem)?.hint ?: "暂时无法检查音乐服务，请稍后重试"
        } finally {
            loading = false
        }
    }
    fun readClip() {
        clear()
        val clip = runCatching {
            if (paste != null) paste()
            else context.getSystemService(ClipboardManager::class.java)?.primaryClip
                ?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text
        }.getOrNull()
        input = NeteaseInput.parse(clip)
        error = if (input == null) "未识别有效的网易云 Cookie，请检查是否包含 MUSIC_U。" else ""
    }
    fun commit() {
        val status = ticket ?: return
        val next = input
        if (writing || (next == null && !remove)) return
        writing = true
        changing()
        input = null
        remove = false
        error = ""
        scope.launch {
            try {
                link.change(status, next)
                changed(next != null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ticket = null
                error = (e as? NeteaseProblem)?.hint ?: "未能确认操作结果，请重新检查授权状态"
            } finally {
                next?.clear()
                writing = false
            }
        }
    }
    val status = ticket
    val candidate = input
    AlertDialog(
        onDismissRequest = ::leave,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false),
        title = { Strong(if (remove) "解除网易云授权" else "网易云账号", 21) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Small("已配对的服务", Tide)
                Text(link.destination)
                when {
                    writing -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在核对音乐服务，请稍候")
                    }
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    remove -> Text("将移除此服务的网易云登录，停用旧歌单同步。已入库的文件和本地歌单会保留。平台侧登录需在网易云单独退出。")
                    status != null -> {
                        if (status.review) Text("上次变更待核验。请先核对服务，再重新绑定或确认解除。", color = Copper)
                        else if (status.linked) Strong("服务已保存授权", 17, Tide)
                        Text("仅操作你自己的单人服务。确认后，登录字段会通过加密连接交给该服务的网易云后端。手机不保存 Cookie。")
                        if (candidate == null) {
                            Small("支持 Cookie 请求头、多行字段或网易云 Cookie 数组。仅在点下粘贴时读取，请自行清理系统剪贴板。", lines = 5)
                            FilledTonalButton(::readClip, Modifier.fillMaxWidth()) {
                                Text(if (status.linked) "粘贴新 Cookie" else "粘贴 Cookie")
                            }
                            if (status.linked || status.review) TextButton({ error = ""; remove = true }) { Text("解除授权") }
                        } else {
                            Strong("••••••••　已识别 " + candidate.fields + " 个字段", 16, Tide, lines = 2)
                            if (status.linked) Text("绑定成功会替换原授权，旧歌单同步需重新确认。")
                            TextButton({ clear(); error = "" }) { Text("清除并重选") }
                        }
                    }
                    else -> Small("旧服务仍可在服务器本机扫码登录，公开歌单和本机收藏可继续使用。", lines = 4)
                }
                if (error.isNotEmpty()) Text(error, color = Copper)
            }
        },
        confirmButton = {
            if (!writing && !loading) when {
                candidate != null || remove -> Button(::commit) { Text(if (remove) "确认解除" else "确认绑定到此服务") }
                status == null -> TextButton({ refresh++ }) { Text("重新检查") }
                else -> Unit
            }
        },
        dismissButton = { TextButton(::leave, enabled = !writing) { Text("取消") } },
    )
}
