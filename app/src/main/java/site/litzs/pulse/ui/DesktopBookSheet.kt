package site.litzs.pulse.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import site.litzs.pulse.data.*

@Composable
internal fun rememberDesktopBookOwner(): DesktopBookOwner? {
    val c = LocalContext.current.applicationContext
    val modules by Part.revision.collectAsState()
    val bookOwner by produceState<DesktopBookOwner?>(null, modules) {
        DesktopBookOwner.observe(c).collect { next ->
            if (value?.matches(next) != true) value = next
        }
    }
    return bookOwner
}

@Composable
internal fun DesktopBookSheet(owner: DesktopBookOwner, close: () -> Unit) {
    val c = LocalContext.current.applicationContext
    val profile by ServiceProfile.revision.collectAsState()
    val modules by Part.revision.collectAsState()
    val service = owner.service
    LaunchedEffect(profile, modules) {
        if (ServiceProfile.routes !== service || !Part.READER.enabled(c)) close()
    }
    val access = remember(owner) { DesktopBookAccess.bound(c, owner) }
    val api = remember(access) { DesktopBooks(c, access) }
    suspend fun <T> checked(work: suspend () -> T): T {
        val value = withContext(Dispatchers.IO) { work() }
        access.checkOwner()
        return value
    }
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var requests by remember { mutableStateOf(emptyList<BookRequest>()) }
    var books by remember { mutableStateOf(emptyList<DesktopOriginal>()) }
    var selected by remember { mutableStateOf<DesktopOriginal?>(null) }
    var target by remember { mutableStateOf<BookRequest?>(null) }
    var consent by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var running by remember { mutableStateOf<Job?>(null) }
    val busy = running != null
    val tickMs by produceState(SystemClock.elapsedRealtime(), requests) {
        val latest = requests.maxOfOrNull { it.deadlineMs } ?: return@produceState
        do {
            value = SystemClock.elapsedRealtime()
            if (value >= latest) break
            delay(minOf(1000L, latest - value))
        } while (isActive)
    }
    val elapsedMs = maxOf(tickMs, SystemClock.elapsedRealtime())
    fun size(n: Long) = android.text.format.Formatter.formatShortFileSize(c, n)
    fun reset() {
        consent = false
        selected = null
        target = null
        books = emptyList()
        password = ""
    }
    fun perform(label: String, work: suspend () -> String) {
        if (running != null) return
        message = label
        running = scope.launch {
            try {
                val result = work()
                access.checkOwner()
                message = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reset()
                requests = emptyList()
                try {
                    access.checkOwner()
                    message = libraryError(e) + "。如已提交，请刷新核对结果。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    close()
                }
            } finally {
                running = null
            }
        }
    }
    fun refresh() {
        reset()
        perform("核对已配对电脑的申请") {
            requests = checked { api.requests() }
            if (requests.isEmpty()) "暂无申请。请先在电脑书房点「接收手机原书」。" else ""
        }
    }
    fun remove(row: BookRequest) {
        val rejecting = row.file == null
        reset()
        perform(if (rejecting) "正在拒绝这次申请" else "正在撤销这本原书") {
            requests = checked {
                api.revoke(row)
                api.requests()
            }
            if (rejecting) "已拒绝这次申请，电脑配对仍保留。"
            else "已撤权。已导出的本机副本不会被删除。"
        }
    }
    LaunchedEffect(api) {
        if (Part.READER.enabled(c) && service === ServiceProfile.routes) refresh()
    }
    val device = target
    val book = selected
    val expired = device != null && !device.pending(elapsedMs)
    LaunchedEffect(expired, busy) {
        if (expired && !busy) {
            reset()
            message = "本次申请预计已到期，请刷新核对。"
        }
    }
    LibrarySheet("单本原书授权", close, "仅限已批准的电脑", initiallyFull = true) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Small("申请有效期 30 分钟。撤权会停止后续下载，已导出到电脑的本机副本不会被删除。书目和阅读进度仍按原同步设置处理。", lines = 6)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Notice(message)
                TextButton({ refresh() }, enabled = !busy) { Text("刷新申请和授权") }
            }
            items(requests, key = { it.session }) { row ->
                PanelBox(pad = 12) {
                    Strong("电脑 " + row.device, 15, lines = 2)
                    val seconds = (row.deadlineMs - elapsedMs + 999L).coerceAtLeast(0) / 1000L
                    val time = if (seconds > 0) "剩余 ${seconds / 60} 分 ${seconds % 60} 秒"
                        else "预计已到期，请刷新核对"
                    Small("核对码 " + row.fingerprint + "  ·  " + time, lines = 3)
                    val granted = row.file
                    if (granted != null) {
                        Small("已批准原件 " + granted.id.take(12) + "  ·  " + size(granted.size) +
                            "  ·  书库版本 " + row.head.orEmpty().take(12), lines = 3)
                        // Keep revocation available even if our conservative
                        // countdown reached zero while the reply was in flight.
                        OutlinedButton({ remove(row) }, enabled = !busy) { Text("撤销这本原书") }
                    } else {
                        FilterChip(device == row, {
                            reset()
                            target = row
                        }, { Text(if (device == row) "已选择此电脑" else "选择此电脑") },
                            enabled = !busy && row.pending(elapsedMs))
                        if (row.publication == null) Small("请先上传原书，再刷新申请。", lines = 2)
                        OutlinedButton({ remove(row) }, enabled = !busy) { Text("拒绝这次申请") }
                    }
                }
            }
            if (device != null && !expired) {
                item {
                    PasswordField(password, "书库口令，仅用于本机核对", !busy) {
                        password = it.take(256)
                        selected = null
                        consent = false
                        books = emptyList()
                    }
                    Button({
                        val pass = password
                        selected = null
                        consent = false
                        perform("正在读取加密目录") {
                            books = checked { api.books(pass) }
                            if (books.isEmpty()) "没有可选原件，请先上传电脑可读的公开书籍。" else "只选一本已上传的书"
                        }
                    }, enabled = !busy && password.length in 10..256) { Text("读取最新版本") }
                }
                if (book == null) {
                    items(books, key = { it.id }) { entry ->
                        OutlinedButton({
                            consent = false
                            selected = entry
                        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(entry.title + " · " + entry.ext.uppercase() + " · " + size(entry.length))
                        }
                    }
                } else {
                    item {
                        Strong(book.title, 17, lines = 4)
                        Small("书库版本 " + book.head.take(12) + "  ·  原件 " + book.file.id.take(12) +
                            "\n本机 " + size(book.length) + "  ·  加密传输 " + size(book.file.size), lines = 4)
                        Small("电脑 " + device.device + "\n核对码 " + device.fingerprint, lines = 4)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(consent, { consent = it }, enabled = !busy)
                            Text("我已核对电脑上的核对码，只允许这台电脑接收这一本原书。")
                        }
                        Button({
                            val pass = password
                            val confirmed = consent
                            consent = false
                            perform("正在本机解密并核对正文、大小和版本，请保持页面打开") {
                                requests = checked {
                                    api.allow(device, book, pass, confirmed)
                                    api.requests()
                                }
                                reset()
                                "已批准。请在电脑书房刷新并接收。"
                            }
                        }, enabled = consent && !busy) { Text("批准本次接收") }
                        TextButton({ selected = null; consent = false }, enabled = !busy) { Text("重新选书") }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
