package site.litzs.pulse.ui

import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

@Composable
internal fun ReceiveBook(uri: Uri, mime: String?, close: () -> Unit, open: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    LaunchedEffect(uri, mime) {
        name = withContext(Dispatchers.IO) {
            IncomingBook.resolve(c.contentResolver, uri, mime).orEmpty()
        }
        if (name.isBlank()) msg = "未能识别书籍类型，请先保存文件，再从书房导入。"
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("加入书架并阅读？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (name.isNotEmpty()) Strong(name, 17, lines = 3)
                Small("书籍会复制到应用内。同一本书再次打开会从上次位置继续。", lines = 4)
                if (msg.isNotEmpty()) Small(msg, Copper)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        try {
                            ReaderStore.importBook(c, uri, name, true)
                            open()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: SecurityException) {
                            msg = "发送方没有授予读取权限，请用「打开方式」选择 Litz，或先保存文件再从书房导入。"
                        } catch (_: java.io.FileNotFoundException) {
                            msg = "分享的文件已失效或不可读，请重新分享，或从书房导入已保存的文件。"
                        } catch (e: Exception) {
                            msg = sourceError(e)
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && name.isNotEmpty(),
            ) {
                Text("打开")
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("取消") } },
    )
}
