package site.litzs.pulse.ui

import android.net.Uri
import android.provider.OpenableColumns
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
internal fun ReceiveBook(uri: Uri, close: () -> Unit, open: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    LaunchedEffect(uri) {
        name =
            withContext(Dispatchers.IO) {
                runCatching {
                        val display =
                            c.contentResolver
                                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else "" }
                                .orEmpty()
                        if (display.substringAfterLast('.', "").lowercase() in BookFiles.formats)
                            display
                        else
                            display.ifEmpty { "收到的书籍" } +
                                when (c.contentResolver.getType(uri)) {
                                    "application/epub+zip" -> ".epub"
                                    "application/pdf" -> ".pdf"
                                    "text/markdown" -> ".md"
                                    "text/html" -> ".html"
                                    "text/plain" -> ".txt"
                                    "application/vnd.amazon.ebook",
                                    "application/x-mobipocket-ebook" -> ".mobi"
                                    "application/x-fictionbook+xml" -> ".fb2"
                                    "application/x-cbz",
                                    "application/vnd.comicbook+zip" -> ".cbz"
                                    else -> ""
                                }
                    }
                    .getOrElse { "" }
            }
        if (name.isEmpty()) msg = "没有获得文件读取权限，请从书房导入。"
    }
    AlertDialog(
        onDismissRequest = close,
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
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}
