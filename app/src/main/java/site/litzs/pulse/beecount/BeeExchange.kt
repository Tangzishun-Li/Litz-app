package site.litzs.pulse.beecount

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.Device
import java.security.SecureRandom
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal const val BEE_BACKUP = "LitzBeeAndroid1"
internal const val BEE_SYNC = "LitzBeeMirror1"

internal fun beeSeal(magic: String, content: ByteArray, password: String, open: Boolean): ByteArray {
    require(password.length in 12..256)
    val prefix = magic.toByteArray()
    val start = prefix.size
    val random = SecureRandom()
    if (open) require(content.size >= start + 44 && content.copyOfRange(0, start).contentEquals(prefix))
    val salt = if (open) content.copyOfRange(start, start + 16) else ByteArray(16).also(random::nextBytes)
    val nonce = if (open) content.copyOfRange(start + 16, start + 28) else ByteArray(12).also(random::nextBytes)
    val spec = PBEKeySpec(password.toCharArray(), salt, 600000, 256)
    val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(if (open) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(prefix)
        return if (open) cipher.doFinal(content, start + 28, content.size - start - 28)
            else prefix + salt + nonce + cipher.doFinal(content)
    } finally { key.fill(0) }
}

private data class Cost(val category: String, val label: String, val due: LocalDate?)
private suspend fun costs(context: Context): List<Cost> {
    val settings = SettingsRepository(context).current()
    val result = mutableListOf<Cost>()
    if (Part.AI.enabled(context)) settings.visibleSubscriptions.forEach {
        result.add(Cost("订阅", it.name, runCatching { LocalDate.parse(it.expireDate) }.getOrNull()))
    }
    if (Part.DEVICES.enabled(context)) Device.visible(settings).filter { it.node != "pc" }.forEach {
        result.add(Cost("设备", it.title, null))
    }
    if (Part.TRAFFIC.enabled(context)) {
        if (TrafficStore.rows.value == null) runCatching { TrafficStore.load(context) }
        TrafficStore.rows.value.orEmpty().forEach { item ->
            val date = item.expires?.takeIf { it > 0 }?.let {
                runCatching { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDate() }.getOrNull()
            }
            result.add(Cost("节点", item.label, date))
        }
    }
    return result.distinct().sortedBy { it.due ?: LocalDate.MAX }
}

@Composable
internal fun BeePassword(value: String, onChange: (String) -> Unit, label: String, limit: Int = 256) {
    OutlinedTextField(value, { if (it.length <= limit) onChange(it) }, Modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}

@Composable
internal fun BeeExchange(
    library: BeeLibrary,
    save: (BeeLibrary) -> Unit,
    pick: (category: String, note: String, due: LocalDate?) -> Unit,
) = key(library.activeId) {
    val book = library.active
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var repeatPassword by remember { mutableStateOf("") }
    var table by remember(library.revision) { mutableStateOf<BeeTable?>(null) }
    var preview by remember(library.revision) { mutableStateOf<BeeBatch?>(null) }
    var restore by remember(library.revision) { mutableStateOf<BeeBookData?>(null) }
    var showColumns by remember { mutableStateOf(false) }
    var confirmUndo by remember(library.revision) { mutableStateOf("") }
    var page by remember(preview) { mutableIntStateOf(0) }
    var showBackup by remember { mutableStateOf(false) }
    fun task(block: suspend () -> Unit) {
        if (working || !Part.BEECOUNT.enabled(ctx)) return
        working = true
        message = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                message = "未完成。请核对文件、密码、币种和字段。导入只读首张工作表，请先将公式转为数值。"
            } finally { working = false }
        }
    }
    fun read(uri: Uri, restoreBook: Boolean) = task {
        val data = withContext(Dispatchers.IO) {
            require(uri.scheme == "content")
            requireNotNull(ctx.contentResolver.openInputStream(uri)).use {
                it.beeRead(if (restoreBook) 34 * 1024 * 1024 else BEE_FILE_MAX)
            }
        }
        restore = null
        table = null
        preview = null
        if (restoreBook) {
            restore = withContext(Dispatchers.Default) {
                val json = beeSeal(BEE_BACKUP, data, password, true)
                try { BeeBookData.fromJson(JSONObject(String(json, Charsets.UTF_8))) } finally { json.fill(0) }
            }
            password = ""
            repeatPassword = ""
        } else {
            table = withContext(Dispatchers.Default) { beeTable(data) }
            showColumns = table?.columns?.take(3)?.any { it < 0 } ?: true
        }
    }
    fun write(uri: Uri, backup: Boolean) = task {
        withContext(Dispatchers.IO) {
            require(uri.scheme == "content" && Part.BEECOUNT.enabled(ctx))
            val out = if (backup) {
                require(password == repeatPassword)
                val raw = book.toJson().toString().toByteArray()
                try { beeSeal(BEE_BACKUP, raw, password, false) } finally { raw.fill(0) }
            } else beeCsv(book)
            try {
                ensureActive()
                require(Part.BEECOUNT.enabled(ctx))
                requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { it.write(out) }
            } finally { out.fill(0) }
        }
        password = ""
        repeatPassword = ""
        message = if (backup) "已保存本机账本的加密备份。" else "已导出流水，请妥善保管明文文件。"
    }
    val csv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        uri?.let { write(it, false) }
    }
    val journal = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { read(it, false) }
    }
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { write(it, true) }
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { read(it, true) }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("流水文件", style = MaterialTheme.typography.titleMedium)
        Text("支持微信、支付宝、Litz 及自定义 CSV / XLSX，最大 16 MiB。CSV 明文包含备注和金额，不含附件。")
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message)
        Row {
            Button(enabled = !working, onClick = { journal.launch(arrayOf("*/*")) }) { Text("导入账单") }
            TextButton(enabled = !working, onClick = { csv.launch("Litz-${LocalDate.now()}.csv") }) { Text("导出明文 CSV") }
        }
        table?.let { t ->
            Text("已读取 ${t.records.size} 行 · 目标为「${book.name}」")
            TextButton(onClick = { showColumns = !showColumns }) { Text(if (showColumns) "收起字段映射" else "调整字段映射") }
            if (showColumns) billFields.forEachIndexed { index, field ->
                var menu by remember(t.header, field) { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { menu = true }, enabled = !working) {
                        val label = t.header.getOrNull(t.columns[index]) ?: "不使用"
                        Text((if (index < 3) "* " else "") + "$field  →  $label")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        for (n in -1..t.header.lastIndex) {
                            DropdownMenuItem(text = { Text(if (n < 0) "不使用" else "${n + 1} · ${t.header[n]}") }, onClick = {
                                table = t.copy(columns = t.columns.toMutableList().apply { set(index, n) })
                                preview = null
                                menu = false
                            })
                        }
                    }
                }
            }
            Row {
                Button(enabled = !working, onClick = { task {
                    preview = withContext(Dispatchers.Default) { t.plan(book) }
                    showColumns = false
                } }) { Text("检查重复并预览") }
                TextButton(enabled = !working, onClick = { table = null; preview = null }) { Text("取消") }
            }
            preview?.let { p ->
                Text("新增 ${p.rows.size} · 重复 ${p.duplicates} · 非收支或已关闭 ${p.ignored} · 异常 ${p.invalid}")
                if (p.errors.isNotEmpty()) Text("异常行 ${p.errors.joinToString()}，将跳过。请核对退款与分类。")
                p.rows.drop(page * 8).take(8).forEach { item ->
                    val incoming = if (item.transfer) {
                        val target = book.accounts.firstOrNull { it.name == item.toAccount }?.currency ?: item.currency
                        " → ${item.toAccount}  ${beePlain(item.toAmount)} $target"
                    } else ""
                    Text("${item.day}  ${item.title}  ${if (item.expense) "−" else ""}${beePlain(item.amount)} ${item.currency}$incoming")
                }
                Row {
                    TextButton(enabled = page > 0, onClick = { page-- }) { Text("上页") }
                    TextButton(enabled = (page + 1) * 8 < p.rows.size, onClick = { page++ }) { Text("下页") }
                }
                Button(enabled = !working && p.rows.isNotEmpty(), onClick = { task {
                    val updated = withContext(Dispatchers.Default) { library.replacing(book.accept(p.rows)).also { it.validate() } }
                    if (Part.BEECOUNT.enabled(ctx)) save(updated)
                } }) { Text("确认仅导入 ${p.rows.size} 笔") }
            }
        }
        val groups = remember(book.entries) { book.importGroups() }
        if (groups.isNotEmpty()) {
            Text("撤销导入只移除未改动的流水，保留账户、分类及已改动的流水。")
            groups.entries.toList().asReversed().forEach { (group, ids) ->
                val confirm = group == confirmUndo
                TextButton(enabled = !working, onClick = {
                    if (confirm) {
                        val remove = ids.toHashSet()
                        save(library.replacing(book.copy(entries = book.entries.filterNot { it.id in remove })))
                        confirmUndo = ""
                    } else confirmUndo = group
                }) { Text((if (confirm) "确认撤销" else "撤销导入") + " · ${group.take(8)} · ${ids.size} 笔") }
                if (confirm) TextButton(onClick = { confirmUndo = "" }) { Text("取消撤销") }
            }
        }
        HorizontalDivider()
        TextButton(onClick = { showBackup = !showBackup; password = ""; repeatPassword = ""; restore = null }) {
            Text("本机完整备份与恢复")
        }
        if (showBackup) {
            Text("仅含当前账本、附件和周期计划，不含云端密钥。恢复为新账本，周期任务初始暂停。密码无法找回。")
            BeePassword(password, { password = it }, "备份密码 · 至少 12 位")
            BeePassword(repeatPassword, { repeatPassword = it }, "导出时再次输入")
            Row {
                Button(enabled = !working && password.length >= 12 && password == repeatPassword,
                    onClick = { backup.launch("Litz-${LocalDate.now()}.bee") }) { Text("加密导出") }
                TextButton(enabled = !working && password.length >= 12,
                    onClick = { openBackup.launch(arrayOf("*/*")) }) { Text("选择备份") }
            }
            restore?.let { item ->
                Text("恢复「${item.name}」 · ${item.currency} · ${item.entries.size} 笔。现有账本不会被替换。")
                Button(onClick = { task {
                    val bookCopy = item.copy(name = item.name.take(46) + " · 副本 " + beeId().take(6), id = beeId(),
                        schedules = item.schedules.map { it.copy(active = false) })
                    val updated = library.copy(activeId = bookCopy.id, books = library.books + bookCopy)
                    updated.validate()
                    save(updated)
                } }) { Text("确认另存并切换") }
            }
        }
        HorizontalDivider()
        BeeMirrorPanel(library, save)
        HorizontalDivider()
        Text("订阅与设备续费", style = MaterialTheme.typography.titleMedium)
        Text("选择来源预填周期支出。仅使用名称和到期日，金额和周期由你确认，不读取密码或生成扣款。")
        val active = LocalParts.current
        var options by remember(active) { mutableStateOf<List<Cost>?>(null) }
        TextButton(onClick = { task { options = costs(ctx) } }) { Text("读取本机已启用的订阅、节点和设备") }
        options?.let { sources ->
            if (sources.isEmpty()) Text("没有可用来源，可以手动添加周期支出。")
            sources.forEach { cost ->
                TextButton(onClick = { pick(cost.category, cost.label, cost.due?.takeUnless { it.isBefore(LocalDate.now()) }) }) {
                    Text("${cost.category} · ${cost.label}" + (cost.due?.let { " · $it" } ?: ""))
                }
            }
        }
        Row {
            TextButton(onClick = { pick("设备", "VPS 租金", null) }) { Text("VPS 租金") }
            TextButton(onClick = { pick("订阅", "域名续费", null) }) { Text("域名续费") }
        }
    }
}
