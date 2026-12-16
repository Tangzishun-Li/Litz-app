package site.litzs.pulse.ui

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderTransfer(style: ReadingStyle, session: ReaderSession, preferences: () -> Unit, close: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var payload by remember { mutableStateOf("") }
    var task by remember { mutableStateOf<Job?>(null) }
    var importing by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<SourceImport?>(null) }
    var groups by remember { mutableStateOf(ReaderGroup.entries.toSet()) }
    var confirm by remember { mutableStateOf<List<ReaderSource>>(emptyList()) }
    var clearRead by remember { mutableStateOf(false) }
    fun work(job: suspend () -> Unit) {
        if (task != null) return
        task = scope.launch {
            try {
                status = ""
                job()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = if (e is java.io.IOException) rssMessage(e)
                    else "操作未完成。请检查文件、来源和权限，重新读取后再试。"
            } finally { task = null }
        }
    }
    fun output(uri: Uri?) {
        val data = payload
        payload = ""
        if (uri == null || data.isEmpty()) return
        work {
            withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                requireNotNull(c.contentResolver.openOutputStream(uri, "wt")).use { it.write(data.toByteArray()) }
            }
            preview = null
            status = "已写入所选文件"
        }
    }
    val exportSettings = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json"), ::output)
    val exportFeeds = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml"), ::output)
    val diagnostics = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain"), ::output)
    val opml = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            importing = true
            val parsed = withContext(Dispatchers.IO) { ReaderOpml.read(readReaderFile(c, uri, 2_097_152)) }
            if (parsed.entries.isEmpty()) status = "没有找到可导入的 HTTPS 订阅，请检查 OPML 文件"
            else preview = parsed
        }
    }

    LibrarySheet("数据与隐私", close, "只处理你选中的文件和当前账号") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (task != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Notice(status)
            Strong("设置 JSON", 18)
            Small("导入先核对类别和数量。导出不含账号、头像、喜好、自动写回和阅读记录。", lines = 4)
            for (group in ReaderGroup.entries) PreferenceFlag(group.title, group in groups) {
                groups = if (it) groups + group else groups - group
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(preferences, Modifier.weight(1f)) { Text("去导入设置") }
                Button({
                    payload = portableStyle(JSONObject(style.encode()), groups).toString(2)
                    exportSettings.launch("ReadYou-settings.json")
                }, Modifier.weight(1f), enabled = groups.isNotEmpty() && task == null) { Text("导出设置") }
            }
            HorizontalDivider(color = Line)
            Strong("订阅 OPML", 18)
            Notice("文件含分组和完整网址，可能含私密令牌。请保存到可信位置。导入只接受 HTTPS，跳过内嵌登录凭据的地址。")
            if (!session.canListSources) {
                Small("设备网关不公开原始订阅地址。请使用本地或直连账号处理 OPML。", lines = 4)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (session.editable) OutlinedButton({
                        opml.launch(arrayOf("*/*"))
                    }, Modifier.weight(1f), enabled = task == null) { Text("导入订阅") }
                    Button({
                        work {
                            val sources = session.exportSources()
                            val rows = sources.filter { httpsSource(it.address).isNotBlank() }.distinctBy { it.address }
                            importing = false
                            if (rows.isEmpty()) status = "当前账号没有可导出的 HTTPS 订阅"
                            else preview = SourceImport(rows, sources.size - rows.size)
                        }
                    }, Modifier.weight(1f), enabled = task == null) { Text("选择导出") }
                }
                if (!session.localOnly) Small("导出列表从当前服务读取。导入会将所选订阅地址发送到此账号的服务。", lines = 3)
            }
            HorizontalDivider(color = Line)
            Strong("匿名诊断", 18)
            Small("只有应用版本和 Android API 级别，不含日志、设备型号、错误正文或订阅。", lines = 3)
            TextButton({
                val version = c.packageManager.getPackageInfo(c.packageName, 0).versionName.orEmpty()
                payload = "Litz " + version + "\nAndroid API " + Build.VERSION.SDK_INT + "\n"
                diagnostics.launch("Litz-diagnostics.txt")
            }) { Text("导出诊断 TXT") }
            HorizontalDivider(color = Line)
            TextButton({ clearRead = true }, enabled = task == null) { Text("清理本机已读缓存", color = Copper) }
        }
    }
    if (clearRead) AlertDialog({ clearRead = false }, title = { Text("清理当前账号的已读缓存？") },
        text = { Text("保留星标、分区、颜色、喜好、阅读进度、下载的全文及待同步文章。不会删除服务端内容。") },
        confirmButton = { TextButton({
            clearRead = false
            work { session.clearRead(); status = "已清理当前账号的普通已读缓存" }
        }) { Text("确认清理") } },
        dismissButton = { TextButton({ clearRead = false }) { Text("取消") } })
    preview?.let { file ->
        var checked by remember(file) { mutableStateOf(emptySet<String>()) }
        var include by remember(file) { mutableStateOf(false) }
        var query by remember(file) { mutableStateOf("") }
        val visible = file.entries.filter { it.title.contains(query, true) || it.folder.contains(query, true) }
        val selected = file.entries.filter { it.address in checked }
        LibrarySheet(if (importing) "选择导入的订阅" else "选择导出的订阅",
            { if (task == null) preview = null }, "已选 " + checked.size + " 个 · 跳过 " + file.skipped + " 个") {
            OutlinedTextField(query, { query = it.take(96) }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("查找名称或分组") })
            if (session.localOnly || !importing) PreferenceFlag("包含通知、全文和打开方式", include) { include = it }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ checked = checked + visible.map { it.address } }) { Text("选择所列") }
                TextButton({ checked = emptySet() }) { Text("取消全选") }
                Spacer(Modifier.weight(1f))
                Button({
                    if (importing) confirm = selected.map {
                        if (include) it else it.copy(notify = false, fullContent = false, browser = false)
                    } else {
                        payload = ReaderOpml.write(selected, include)
                        exportFeeds.launch("ReadYou-subscriptions.opml")
                    }
                }, enabled = selected.isNotEmpty() && task == null) { Text(if (importing) "下一步" else "保存文件") }
            }
            if (task != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Notice(status)
            LazyColumn(Modifier.weight(1f)) {
                items(visible, key = { it.address }) { item ->
                    val on = item.address in checked
                    fun toggle() { checked = if (on) checked - item.address else checked + item.address }
                    Row(Modifier.fillMaxWidth().clickable { toggle() }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(on, { toggle() })
                        Column {
                            Strong(item.title, lines = 2)
                            Small(item.folder.ifBlank { "未分类" } + " · " + item.address.substringAfter("://")
                                .substringBefore('/').substringBefore('?'))
                        }
                    }
                }
            }
        }
    }
    if (confirm.isNotEmpty()) AlertDialog({ confirm = emptyList() },
        title = { Text("导入 " + confirm.size + " 个订阅？") },
        text = { Text(if (session.localOnly) "只加入当前本地账号。同步时手机将访问这些地址。"
            else "会将所选完整网址和分组提交给当前阅读服务。若中途失败，已经添加的来源仍然保留，重试会跳过重复地址。") },
        confirmButton = {
            TextButton({
                val chosen = confirm
                confirm = emptyList()
                work {
                    val count = session.subscribe(chosen)
                    preview = null
                    status = "新增 " + count + " 个来源，跳过 " + (chosen.size - count) + " 个已有来源"
                }
            }) { Text("确认导入") }
        }, dismissButton = { TextButton({ confirm = emptyList() }) { Text("取消") } })
}
