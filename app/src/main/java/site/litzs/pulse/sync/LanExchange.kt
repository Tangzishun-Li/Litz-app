package site.litzs.pulse.sync

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import site.litzs.pulse.reader.cast.readingLinks
import site.litzs.pulse.ui.CodeCamera

/** Independent from the relay. No connection until the user picks a file or accepts receipt. */
@Composable
internal fun LanExchange(onSaving: (Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    val peer = remember(code) { LanPeer.parse(code.trim()) }
    var task by remember { mutableStateOf<LanTransfer?>(null) }
    var active by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<LanPeer?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    fun stop() {
        task?.close()
        task = null
        picked = null
        active = false
        ready = false
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && active && !ready) {
                stop()
                status = "已停止传输，请保持页面在前台。"
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); task?.close() }
    }
    TextButton(enabled = !(active && ready), onClick = {
        expanded = !expanded
        if (!expanded) { stop(); code = ""; status = "" }
    }) { Text(if (expanded) "收起并结束互传" else "局域网互传") }
    if (!expanded) return
    val network by remember(app) { readingLinks(app) }.collectAsState(initial = null)
    LaunchedEffect(network) {
        if (active && !ready) { stop(); status = "网络已变化，请重新配对。" }
    }
    LaunchedEffect(active, ready) {
        var before = -1L
        var last = android.os.SystemClock.elapsedRealtime()
        while (active && !ready) {
            val amount = task?.bytes ?: 0L
            if (amount != before) {
                before = amount
                last = android.os.SystemClock.elapsedRealtime()
            } else if (android.os.SystemClock.elapsedRealtime() - last > 45000L) {
                stop()
                status = "互传超时，请重新配对。"
                break
            }
            status = "传输中 · ${(task?.bytes ?: 0L) / 1024} KiB"
            delay(350)
        }
    }

    fun transfer(target: LanPeer, source: Uri?) {
        val address = network
        if (address == null || !target.accepts(address) || target !== peer || active) {
            status = "请核对配对串和同一 Wi-Fi 或有线网络。"
            return
        }
        val session = LanTransfer()
        task = session
        active = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { session.exchange(app, address, target, source) }
                if (session !== task) return@launch
                active = false
                ready = target.receiving
                status = if (ready) "文件校验完成，请在关闭前保存。" else "对方已校验并接收文件。"
                if (!ready) { stop(); code = "" }
            } catch (cancel: CancellationException) {
                session.close()
                throw cancel
            } catch (_: Exception) {
                session.close()
                if (task === session) {
                    stop()
                    status = "未能完成互传。请核对文件类型、空间、局域网权限和配对有效期。"
                }
            }
        }
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val expected = picked
        picked = null
        if (uri != null && expected != null) transfer(expected, uri)
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val session = task
        if (session != null && uri != null && ready && !active) {
            active = true
            onSaving(true)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { session.save(app, uri) }
                    if (session === task) {
                        stop()
                        code = ""
                        status = "已保存。可在书架或曲库导入文件。"
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (session === task) {
                        active = false
                        status = "保存失败。所选位置可能有不完整的文件，请检查后另选位置重试。"
                    }
                } finally {
                    onSaving(false)
                }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("无需中转账号。在电脑的同步页打开局域网互传，选择发送或接收。两端须在同一可信局域网的同一 /24 网段。每次一个文件，最大 4 GiB。")
        if (ready && active) Text("正在保存，请保持本页打开。")
        if (!active && !ready) {
            TextButton(onClick = { scanning = true }) { Text("扫描电脑配对码") }
            OutlinedTextField(
                value = code, onValueChange = { code = it.take(2048); status = "" },
                label = { Text("或粘贴临时配对串") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
            )
            if (peer != null) {
                Text("目标 ${peer.ip.hostAddress} · ${peer.ext.uppercase()}")
                val available = network?.let(peer::accepts) == true
                if (!available) Text("当前网络与电脑不在同一网段。")
                Button(onClick = {
                    if (peer.receiving) transfer(peer, null)
                    else { picked = peer; choose.launch(arrayOf("*/*")) }
                }, enabled = available) { Text(if (peer.receiving) "确认接收" else "选择同类型文件发送") }
            } else if (code.isNotBlank()) Text("配对串无效，请在电脑上重新生成。")
        }
        if (status.isNotEmpty()) Text(status)
        if (ready && !active && peer != null) {
            Button(onClick = { save.launch("Litz.${peer.ext}") }) { Text("保存到本机") }
        }
        if (!active && ready) TextButton(onClick = { stop(); code = ""; status = "已结束互传" }) {
            Text("丢弃临时文件")
        }
        if (active && !ready) TextButton(onClick = { stop(); code = ""; status = "已结束互传" }) {
            Text("停止传输")
        }
    }
    if (scanning) CodeCamera(
        title = "连接局域网电脑", help = "对准电脑同步页的二维码，核对后再传输。",
        invalid = "请扫描 Litz 局域网互传码", close = { scanning = false }
    ) { raw ->
        if (LanPeer.parse(raw) == null) false else {
            code = raw
            scanning = false
            status = ""
            true
        }
    }
}
