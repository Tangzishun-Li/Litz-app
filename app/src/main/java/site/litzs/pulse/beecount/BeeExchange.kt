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
    history: (String) -> Unit,
    pick: (category: String, note: String, due: LocalDate?, repeat: Boolean) -> Unit,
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
    var archive by remember(library.revision) { mutableStateOf<BeeOriginal?>(null) }
    val currentLibrary by rememberUpdatedState(library)
    var originalTicket by remember { mutableStateOf<Pair<String, Long>?>(null) }
    fun task(block: suspend () -> Unit) {
        if (working || !Part.BEECOUNT.enabled(ctx)) return
        working = true
        message = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: BeeMigrationIssue) { message = e.hint }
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
        archive = null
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
    fun write(uri: Uri, backup: Boolean, original: Boolean = false) = task {
        withContext(Dispatchers.IO) {
            require(uri.scheme == "content" && Part.BEECOUNT.enabled(ctx))
            val out = if (backup) {
                require(password == repeatPassword)
                val raw = book.toJson().toString().toByteArray()
                try { beeSeal(BEE_BACKUP, raw, password, false) } finally { raw.fill(0) }
            } else beeCsv(book, original)
            try {
                ensureActive()
                require(Part.BEECOUNT.enabled(ctx) && currentLibrary.revision == library.revision &&
                    currentLibrary.activeId == library.activeId && !currentLibrary.hidden)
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
    val originalCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val ticket = originalTicket
        originalTicket = null
        if (uri != null && ticket == (book.id to library.revision)) write(uri, false, original = true)
        else if (uri != null) message = "账本或页面已改变，请重新选择导出文件。"
    }
    fun openOriginal(uri: Uri, configOnly: Boolean) = task {
        table = null
        preview = null
        restore = null
        archive = null
        val source = withContext(Dispatchers.IO) {
            require(uri.scheme == "content")
            requireNotNull(ctx.contentResolver.openInputStream(uri)).use {
                if (configOnly) beeOriginalConfig(it) else beeOriginal(it)
            }
        }
        if (Part.BEECOUNT.enabled(ctx) && currentLibrary.revision == library.revision &&
            currentLibrary.activeId == library.activeId && !currentLibrary.hidden) archive = source
    }
    val originalZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openOriginal(uri, false)
    }
    val originalConfig = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openOriginal(uri, true)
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
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message)
        Text("从 BeeCount 迁移", style = MaterialTheme.typography.titleMedium)
        Text("在原版蜜蜂记账选择「导出全部数据」，直接打开 ZIP。先检查后另存为新账本，不替换现有记录。最多 128 MiB。")
        Button(enabled = !working, onClick = { originalZip.launch(arrayOf("*/*")) }) { Text("打开 BeeCount 完整导出 ZIP") }
        Text("只有原版导出的配置时，可选择 YAML / YML（最多 4 MiB）。仅读取本机记账资料，不迁入历史流水、云连接或密钥。")
        OutlinedButton(enabled = !working, onClick = { originalConfig.launch(arrayOf("*/*")) }) { Text("打开 BeeCount 配置 YAML / YML") }
        BeeConfigOut(library, working)
        BeeAppLink(!working)
        archive?.let { source ->
            BeeOriginalPanel(source, library, working,
                run = { block -> task { block() } },
                cancel = { archive = null; message = "" },
                save = { updated ->
                    if (Part.BEECOUNT.enabled(ctx) && currentLibrary.revision == updated.revision && !currentLibrary.hidden) save(updated)
                })
        }
        HorizontalDivider()
        Text("流水文件", style = MaterialTheme.typography.titleMedium)
        Text("支持 BeeCount、微信、支付宝、Litz 及自定义 CSV / XLSX，最大 16 MiB。CSV 明文包含备注和金额，不含附件。")
        Row {
            Button(enabled = !working, onClick = { journal.launch(arrayOf("*/*")) }) { Text("导入账单") }
            TextButton(enabled = !working, onClick = { csv.launch("Litz-${LocalDate.now()}.csv") }) { Text("导出明文 CSV") }
        }
        Text("原版兼容 CSV 仅保留 12 列，不含本位与到账金额、统计排除标记或小票。标签以英文逗号分隔，含逗号时可能被拆开。")
        TextButton(enabled = !working, onClick = {
            originalTicket = book.id to library.revision
            originalCsv.launch("BeeCount-" + LocalDate.now() + ".csv")
        }) { Text("导出 BeeCount 兼容 CSV") }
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
                if (p.attachments.isNotEmpty()) Text("这份账单包含附件名。需带入小票时请打开完整导出 ZIP。")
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
                    val updated = withContext(Dispatchers.Default) { library.replacing(p.accept(book)).also { it.validate() } }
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
        BeeBundlePanel(library, working,
            run = { block -> task { block() } },
            message = { message = it },
            save = { updated ->
                if (Part.BEECOUNT.enabled(ctx) && currentLibrary.revision == updated.revision && !currentLibrary.hidden) save(updated)
            })
        TextButton(onClick = { showBackup = !showBackup; password = ""; repeatPassword = ""; restore = null }) {
            Text("旧版 Android 单账本备份与恢复 · .bee")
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
        Text("本次记账使用今天的日期，周期计划可带入到期日。仅预填名称与日期，金额由你确认。")
        Text("按同名备注提示已有支出与计划。请先核对，避免重复记账。", style = MaterialTheme.typography.bodySmall)
        val active = LocalParts.current
        var options by remember(active) { mutableStateOf<List<Cost>?>(null) }
        TextButton(enabled = !working, onClick = { task { options = costs(ctx) } }) {
            Text("读取本机已启用的订阅、节点和设备")
        }
        if (options?.isEmpty() == true) Text("没有可用来源，可以手动添加。")
        val sources = remember(options) {
            (options.orEmpty() + listOf(Cost("设备", "VPS 租金", null), Cost("订阅", "域名续费", null)))
                .map { it.copy(label = it.label.trim().take(300)) }.filter { it.label.isNotBlank() }.distinct()
        }
        val matches = remember(library.revision, sources) {
            val labels = sources.map { it.label }.toSet()
            val last = mutableMapOf<String, LocalDate>()
            for (row in book.entries) {
                if (row.kind == "expense" && row.note in labels && (last[row.note]?.isBefore(row.day) != false)) {
                    last[row.note] = row.day
                }
            }
            last to book.schedules.filter { it.active && it.template.kind == "expense" }
                .groupingBy { it.template.note }.eachCount()
        }
        sources.forEach { cost ->
            val note = cost.label
            val last = matches.first[note]
            val activePlans = matches.second[note] ?: 0
            Text("${cost.category} · $note" + (cost.due?.let { " · 到期 $it" } ?: ""))
            if (last != null || activePlans > 0) {
                Text(listOfNotNull(last?.let { "最近支出 $it" },
                    if (activePlans > 0) "已有 $activePlans 个启用计划" else null).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (activePlans > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row {
                TextButton(enabled = !working, onClick = { pick(cost.category, note, null, false) }) { Text("本次记账") }
                TextButton(enabled = !working, onClick = { pick(cost.category, note, cost.due, true) }) { Text("周期计划") }
                TextButton(enabled = !working, onClick = { history(note) }) { Text("查历史") }
            }
        }
    }
}

@Composable
private fun BeeOriginalPanel(
    source: BeeOriginal,
    library: BeeLibrary,
    busy: Boolean,
    run: (suspend () -> Unit) -> Unit,
    cancel: () -> Unit,
    save: (BeeLibrary) -> Unit,
) = key(source) {
    val known = remember(library.revision) { library.books.map { it.id }.toSet() }
    var picked by remember { mutableStateOf(source.books.filter { it.unit.isNotEmpty() }.map { it.id }.toSet() - known) }
    val names = remember { mutableStateMapOf<String, String>() }
    val units = remember { mutableStateMapOf<String, String>() }
    fun unit(s: BeeSourceBook) = s.unit.ifEmpty { units[s.id].orEmpty() }
    var keepImages by remember { mutableStateOf(true) }
    val rates = remember { mutableStateMapOf<String, String>() }
    val actual = remember { mutableStateMapOf<String, String>() }
    val starts = remember { mutableStateMapOf<String, String>() }
    val links = remember { mutableStateMapOf<Triple<String, String, String>, String>() }
    var preview by remember { mutableStateOf<BeeMigration?>(null) }
    var confirm by remember(preview) { mutableStateOf(false) }
    Text("已识别 " + source.accounts + " 个账户、" + source.categories + " 个分类、" + source.labels +
        " 个标签、" + source.periods + " 个周期和 " + source.budgets + " 项预算。")
    Text(if (source.yaml) "配置不含历史流水和小票。各新账本独立保留共用账户期初、分类和标签。仅按原名绑定预算和周期，周期一律暂停。"
        else "账户、期初余额、分类和标签在原版跨账本共用。迁移后每个账本各保留一份，余额按本账的流水计算。周期默认暂停。")
    source.hints.forEach { Text(it) }
    if (source.missingFiles) Text("原导出包标记了缺失文件，请保留原件并核对小票。")
    Text(if (source.yaml) "请核对每月起算日。预算未指定时默认 1 日。" else "原版导出包没有账本起算日，请核对每月从哪天开始统计。")
    for (s in source.books) {
        Row {
            Checkbox(s.id in picked, enabled = !busy && s.id !in known, onCheckedChange = {
                preview = null
                picked = if (it) picked + s.id else picked - s.id
            })
            Text(s.name.ifEmpty { "共用配置" } + " · " + unit(s).ifEmpty { "请填写本位币" } +
                (if (source.yaml) " · 无历史流水" else " · " + s.table.records.size + " 笔") +
                if (s.id in known) " · 已迁移" else "")
        }
        if (s.id in picked && s.name.isEmpty()) OutlinedTextField(names[s.id].orEmpty(), {
            if (it.length <= 64) { names[s.id] = it; preview = null }
        }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("独立新账本名称") }, singleLine = true)
        if (s.id in picked && s.unit.isEmpty()) OutlinedTextField(units[s.id].orEmpty(), {
            if (it.length <= 3 && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' }) { units[s.id] = it.uppercase(); preview = null }
        }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("本位币 · 如 CNY") }, singleLine = true)
        if (s.id in picked) OutlinedTextField(starts[s.id] ?: s.first.toString(), {
            if (it.length <= 2 && it.all(Char::isDigit)) { starts[s.id] = it; preview = null }
        }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("每月起算日 · 1–28") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    if (!source.yaml) Row {
        Checkbox(keepImages, { keepImages = it; preview = null }, enabled = !busy)
        Text("导入小票，每笔最多九图，缩放为 JPEG。")
    }
    val chosen = source.books.filter { it.id in picked }
    val currencies = chosen.filter { beeCurrency(unit(it)) }.flatMap { s -> (s.rates - unit(s)).map { it + "/" + unit(s) } }.distinct()
    if (currencies.isNotEmpty()) Text(if (source.yaml) "请填写账户估值和计划的参考汇率，1 单位原币折合多少本位币。"
        else "原版没有逐笔折算值。请填写统一的估算汇率，1 单位原币折合多少本位币。")
    currencies.forEach { pair ->
        OutlinedTextField(rates[pair].orEmpty(), {
            if (it.length <= 14) { preview = null; rates[pair] = it }
        }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("汇率 $pair") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
    }
    for (s in chosen) {
        if (s.unmatched.isNotEmpty()) {
            Text(s.name + " · 以下预算或周期的分类名与流水不一致，请按需关联。默认保留原名。")
            s.unmatched.forEach { (key, options) ->
                val id = Triple(s.id, key.first, key.second)
                var expanded by remember(id) { mutableStateOf(false) }
                Box {
                    TextButton(enabled = !busy, onClick = { expanded = true }) {
                        Text(key.second + " → " + (links[id] ?: "保留原名"))
                    }
                    DropdownMenu(expanded, { expanded = false }) {
                        DropdownMenuItem(text = { Text("保留原名") }, onClick = {
                            links.remove(id); preview = null; expanded = false
                        })
                        options.forEach { label ->
                            DropdownMenuItem(text = { Text(label) }, onClick = {
                                links[id] = label; preview = null; expanded = false
                            })
                        }
                    }
                }
            }
        }
        if (s.otherCurrency.isEmpty()) continue
        var page by remember(s.id) { mutableIntStateOf(0) }
        Text(s.name + " · 跨币转账缺少到账金额，请按原账单补填。")
        s.otherCurrency.entries.drop(page * 5).take(5).forEach { (line, unit) ->
            val id = s.id + "/" + line
            val data = s.table.records[line - s.table.offset]
            Text("第 $line 行 · " + data[9] + " · " + data[6] + " → " + data[7] + " · " + data[3] + " " + data[4])
            OutlinedTextField(actual[id].orEmpty(), {
                if (it.length <= 16) { preview = null; actual[id] = it }
            }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("实际到账 $unit") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }
        if (s.otherCurrency.size > 5) Row {
            TextButton(enabled = page > 0, onClick = { page-- }) { Text("上页") }
            TextButton(enabled = (page + 1) * 5 < s.otherCurrency.size, onClick = { page++ }) { Text("下页") }
        }
    }
    Row {
        Button(enabled = !busy && picked.isNotEmpty(), onClick = {
            val selected = picked
            val fx = rates.toMap()
            val amounts = actual.toMap()
            val images = keepImages
            val days = starts.toMap()
            val categories = links.toMap()
            val bookNames = names.toMap()
            val codes = units.toMap()
            preview = null
            run {
                preview = withContext(Dispatchers.Default) {
                    try { source.preview(library, selected, fx, amounts, images, days, categories, bookNames, codes) }
                    catch (e: IllegalArgumentException) {
                        if (!source.yaml) throw e
                        throw BeeMigrationIssue("配置中有名称、金额或数量超出本机范围。请核对账户、分类、标签和周期，未写入账本。")
                    }
                }
            }
        }) { Text("预览所选账本") }
        TextButton(enabled = !busy, onClick = cancel) { Text("取消迁移") }
    }
    preview?.let { p ->
        p.books.forEach { book ->
            Text(book.name + " · " + book.currency + " · " + book.entries.size + " 笔 · " +
                book.accounts.size + " 账户 · " + book.categories.size + " 分类 · " + book.tags.size + " 标签 · " +
                book.schedules.size + " 周期 · " + (book.categories.count { it.budget > 0 } + (if (book.budget > 0) 1 else 0)) +
                " 预算 · " + book.entries.sumOf { row -> row.receipt?.let { it.extra.size + 1 } ?: 0 } + " 小票")
            book.entries.take(3).forEach { row ->
                Text(row.day.toString() + "  " + row.title + "  " + beePlain(row.amount) + " " + row.currency)
            }
        }
        p.notes.forEach { Text(it) }
        Text(if (source.yaml) "以上为实际迁入数量。只新建独立账本，账户显示的是期初余额。无历史流水，周期暂停，未包含的预算和计划可稍后手动设置。云、AI、登录、外观及其他应用设置均已忽略。"
            else "请保留原始文件。原版流水按两位小数导出，未提供统计与预算排除标记、历史汇率和隐藏状态。分类显示名可能与内部名称不同。不会迁入连接、头像或图标。")
        Row {
            Checkbox(confirm, { confirm = it }, enabled = !busy)
            Text("已核对差异，同意新增独立账本并切换到第一本。")
        }
        Button(enabled = confirm && !busy, onClick = { confirm = false; save(p.updated) }) {
            Text("确认迁入 " + p.books.size + " 个新账本")
        }
    }
}


@Composable
private fun BeeBundlePanel(
    library: BeeLibrary,
    busy: Boolean,
    run: (suspend () -> Unit) -> Unit,
    message: (String) -> Unit,
    save: (BeeLibrary) -> Unit,
) = key(library.revision) {
    val context = LocalContext.current
    val ids = remember { library.books.map { it.id }.toSet() }
    var visible by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf(setOf(library.activeId)) }
    var restoring by remember { mutableStateOf(emptySet<String>()) }
    var bundle by remember { mutableStateOf<BeeBundlePreview?>(null) }
    var prepared by remember { mutableStateOf<BeeLibrary?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val allowed = mode == "open"
        mode = ""
        if (uri != null && !allowed) message("页面或账本已变化，请重新打开备份。")
        if (uri != null && allowed) run {
            val keyText = password
            password = ""
            repeat = ""
            bundle = null
            prepared = null
            val archive = withContext(Dispatchers.IO) {
                require(uri.scheme == "content" && Part.BEECOUNT.enabled(context))
                val bytes = try {
                    requireNotNull(context.contentResolver.openInputStream(uri)).use { it.beeRead(BEE_BUNDLE_MAX) }
                } catch (_: IllegalArgumentException) { throw BeeMigrationIssue("无法读取通用备份，文件上限 34 MiB。") }
                try { beeBundleOpen(bytes, keyText) } finally { bytes.fill(0) }
            }
            if (Part.BEECOUNT.enabled(context)) {
                restoring = archive.items.filter { it.book != null && it.id !in ids && !it.privateBook }.map { it.id }.toSet()
                bundle = archive
            }
        }
    }
    val output = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val allowed = mode == "export"
        mode = ""
        if (uri != null && !allowed) message("页面或账本已变化，没有写入数据，请重新导出。")
        if (uri != null && allowed) run {
            require(password == repeat)
            val keyText = password
            password = ""
            repeat = ""
            val selected = exporting
            withContext(Dispatchers.IO) {
                require(uri.scheme == "content" && Part.BEECOUNT.enabled(context))
                val bytes = beeBundleExport(library, selected, keyText)
                try {
                    ensureActive()
                    require(Part.BEECOUNT.enabled(context))
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                } finally { bytes.fill(0) }
            }
            message("已导出 " + selected.size + " 个账本。请把密码与备份分开保存。")
        }
    }
    val editable = !busy && mode.isEmpty()
    TextButton(enabled = editable, onClick = {
        visible = !visible
        password = ""
        repeat = ""
        bundle = null
        prepared = null
    }) { Text("手机与桌面通用加密备份 · 可选多个账本") }
    if (visible) {
        Text("含账本、账户、分类、标签、小票、流水、周期和预算。不含云端密钥。使用 12–256 位独立密码，忘记后无法恢复。")
        if (bundle == null) {
            TextButton(enabled = editable, onClick = {
                exporting = if (exporting == ids) emptySet() else ids
            }) { Text(if (exporting == ids) "取消全选" else "全部本机账本") }
            for (book in library.books) Row {
                Checkbox(book.id in exporting, enabled = editable, onCheckedChange = {
                    exporting = if (it) exporting + book.id else exporting - book.id
                })
                Text(book.name + " · " + book.currency + " · " + book.entries.size + " 笔")
            }
            BeePassword(password, { if (editable) password = it }, "备份密码")
            BeePassword(repeat, { if (editable) repeat = it }, "导出时再次输入")
            Row {
                Button(enabled = editable && password.length >= 12 && password == repeat && exporting.isNotEmpty(), onClick = {
                    mode = "export"
                    output.launch("Litz-Library-" + LocalDate.now() + ".litzbee")
                }) { Text("导出 " + exporting.size + " 本") }
                TextButton(enabled = editable && password.length >= 12, onClick = {
                    mode = "open"
                    pick.launch(arrayOf("*/*"))
                }) { Text("打开通用备份") }
            }
        }
        bundle?.let { opened ->
            Text(opened.platform + " · " + opened.created + " · 源时区 " + opened.zone)
            Text("按原账本当地日期和时间恢复。现有账本、默认账本与提醒设置均保留，恢复的周期全部暂停。")
            for (item in opened.items) {
                val b = item.book
                Row {
                    Checkbox(item.id in restoring, enabled = editable && item.id !in ids && b != null,
                        onCheckedChange = {
                            prepared = null
                            confirmed = false
                            restoring = if (it) restoring + item.id else restoring - item.id
                        })
                    Text(item.name + when {
                        item.id in ids -> " · 已恢复"
                        b == null -> " · 无法恢复"
                        item.privateBook -> " · 桌面隐私账本，默认不选"
                        else -> " · " + b.currency + " · " + b.entries.size + " 笔 · " + b.accounts.size + " 账户 · " +
                            b.schedules.size + " 周期 · " + b.entries.sumOf { row -> row.receipt?.let { it.extra.size + 1 } ?: 0 } + " 图"
                    })
                }
                if (item.warning.isNotBlank()) Text(item.warning)
            }
            Row {
                Button(enabled = editable && restoring.isNotEmpty(), onClick = {
                    confirmed = false
                    val chosen = restoring
                    run { prepared = withContext(Dispatchers.Default) { opened.apply(library, chosen) } }
                }) { Text("检查并预览") }
                TextButton(enabled = editable, onClick = { bundle = null; prepared = null }) { Text("取消恢复") }
            }
            prepared?.let { next ->
                for (book in next.books.drop(library.books.size)) {
                    Text("新增「" + book.name + "」· " + book.categories.size + " 分类 · " + book.tags.size +
                        " 标签 · " + (book.categories.count { it.budget > 0 } + if (book.budget > 0) 1 else 0) + " 项预算")
                }
                Row {
                    Checkbox(confirmed, { confirmed = it }, enabled = editable)
                    Text("已核对差异，另存并切换到第一本。")
                }
                Button(enabled = editable && confirmed, onClick = { confirmed = false; save(next) }) {
                    Text("确认恢复 " + restoring.size + " 本")
                }
            }
        }
    }
}
