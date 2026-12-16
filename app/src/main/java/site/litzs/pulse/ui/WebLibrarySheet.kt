package site.litzs.pulse.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.reader.cast.WebLibrary
import site.litzs.pulse.reader.cast.readingLinks

@Composable
internal fun WebAddress(url: String) {
    val c = LocalContext.current
    TextButton(onClick = {
        val clipboard = c.getSystemService(ClipboardManager::class.java) ?: return@TextButton
        clipboard.setPrimaryClip(ClipData.newPlainText("Litz", url))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(c, "网址已复制", Toast.LENGTH_SHORT).show()
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(url, Modifier.weight(1f, fill = false), color = Tide, fontSize = 18.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.width(8.dp))
        Glyph(Mark.COPY, Tide, 18.dp, "复制网址")
    }
}

@Composable
internal fun WebLibrarySheet(close: () -> Unit) {
    val c = LocalContext.current
    val status by WebLibrary.status.collectAsState()
    val network by remember(c) { readingLinks(c.applicationContext) }.collectAsState(null)
    var input by rememberSaveable { mutableStateOf(WebLibrary.preferred(c).toString()) }
    val port = input.toIntOrNull()?.takeIf { WebLibrary.validPort(it) }
    var changing by remember { mutableStateOf(false) }
    var alerts by remember { mutableStateOf(NotificationManagerCompat.from(c).areNotificationsEnabled()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { alerts = it }
    fun start(selection: Int) {
        network?.let { WebLibrary.start(c, it, selection) }
    }
    LibrarySheet("网页书架", close, when {
        status.paired -> "已连接 · 可在其他浏览器接续"
        status.running -> "等待连接 · 仅限本局域网"
        else -> "电脑与电纸书都能用"
    }, initiallyFull = true) {
        key(status.running) {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(15.dp)) {
                if (!status.running) {
                    PanelBox(color = SoftSea) {
                        Glyph(Mark.LIBRARY, Tide, 32.dp)
                        Spacer(Modifier.height(10.dp))
                        Strong("把书房带到大屏上", 21, Tide)
                        Spacer(Modifier.height(6.dp))
                        Text("在同一网络的浏览器里搜索、选书、调排版。手机锁屏后仍可阅读，翻页时进度会写回手机。", color = Tide)
                    }
                    Text("分享普通书架和本机已有的正文，不含私密、已下架和隐藏阅读记录的书。网页使用明文 HTTP，只在可信网络开启。", color = Print)
                    OutlinedTextField(value = input, onValueChange = { value ->
                        if (value.length <= 5 && value.all { it in '0'..'9' }) input = value
                    }, enabled = !status.opening, label = { Text("固定端口") },
                        singleLine = true, isError = port == null, modifier = Modifier.fillMaxWidth().testTag("shelf-port"),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            TextButton({ input = WebLibrary.DEFAULT_PORT.toString() }) { Text("恢复默认") }
                        })
                    Text(if (port == null) "请填写浏览器可用的端口，范围 1024 到 65535。"
                        else "成功后会记住这个端口。默认端口被占用时，本次会临时换一个。", color = if (port == null) Copper else Quiet)
                    if (network == null) Notice("先连接可信的 Wi-Fi 或有线网络，确保两台设备能互相访问。")
                    if (status.message.isNotEmpty()) Notice(status.message, true)
                    Button({ port?.let { start(it) } }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        enabled = network != null && !status.opening && port != null) {
                        Text(if (status.opening) "正在开启…" else "开启网页书架")
                    }
                    OutlinedButton({ start(0) }, Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        enabled = network != null && !status.opening) { Text("本次使用随机端口") }
                } else {
                    val code = status.code
                    PanelBox(color = SoftSea) {
                        Text(if (status.temporary) "默认端口已占用，点按复制本次临时网址" else "点按复制网址 · 不含连接码", color = Tide)
                        WebAddress(status.url)
                        if (code != null) Text(code.chunked(4).joinToString(" "),
                            Modifier.align(Alignment.CenterHorizontally).testTag("web-library-code"),
                            fontSize = 30.sp, letterSpacing = 2.sp, color = Navy)
                    }
                    if (code != null) {
                        val qr by produceState<Bitmap?>(null, status.url, code) {
                            value = withContext(Dispatchers.Default) { BookCode.encode(status.url + "#" + code) }
                        }
                        qr?.let { Image(it.asImageBitmap(), "扫码打开网页书架",
                            Modifier.size(196.dp).align(Alignment.CenterHorizontally)) }
                        Text("在浏览器输入连接码，或直接扫码。连接码仅用一次，3 分钟内有效，请勿转发。", color = Quiet)
                        if (status.paired) {
                            Text("新设备接入后，原浏览器会断开。", color = Print)
                            OutlinedButton({ WebLibrary.cancelHandoff() }, Modifier.fillMaxWidth()) { Text("取消接续") }
                        }
                    } else if (status.paired) {
                        Text("可以关闭这个面板或锁屏。想从电纸书换到电脑时，在这里或网页上取一个新的连接码。", color = Print)
                        Button({ WebLibrary.handoff() }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text("换设备接着读")
                        }
                    }
                    Text("最长开放 4 小时。切换网络、停用阅读模块或从最近任务移除应用时关闭。", color = Quiet)
                    OutlinedButton({ WebLibrary.stop(c) }, Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                        Text("关闭网页书架", color = Copper)
                    }
                    TextButton({ changing = true }, Modifier.fillMaxWidth(), enabled = network != null) {
                        Text("刷新随机端口")
                    }
                }
                if (!alerts && Build.VERSION.SDK_INT >= 33) {
                    TextButton({ ask.launch(android.Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text("允许通知，便于在锁屏时关闭书架")
                    }
                }
            }
        }
    }
    if (changing && status.running) AlertDialog(onDismissRequest = { changing = false },
        title = { Text("本次改用随机端口？") },
        text = { Text("当前浏览器会断开，请用新网址和连接码重新进入。已保存的阅读进度和常用端口保持不变。") },
        confirmButton = { TextButton({
            changing = false
            WebLibrary.stop(c)
            start(0)
        }, enabled = network != null) { Text("更换端口") } },
        dismissButton = { TextButton({ changing = false }) { Text("取消") } })
}
