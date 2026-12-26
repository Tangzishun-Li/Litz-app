package site.litzs.pulse.beecount

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.Part
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun BeeRow.attachmentLabel(): String = buildString {
    append(date.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)))
    append("  ·  ").append(if (transfer) "转账" else if (expense) "支出" else "收入")
    append("  ").append(currency).append(" ").append(beePlain(amount))
    append("  ·  ").append(title)
    if (!transfer && account.isNotBlank()) append("  ·  ").append(account)
}
internal fun attachmentSize(bytes: Long) = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1_048_576L -> String.format(Locale.ROOT, "%.2f KiB", bytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.2f MiB", bytes / 1048576.0)
}
private class ReceiptLink(
    val index: Int?, val manual: Boolean, val old: Int, val same: Boolean, val selected: Boolean,
) {
    fun applies(overwrite: Boolean) = index != null && selected && !same && (old == 0 || overwrite)
}

private fun AttachmentSet.bind(book: BeeBookData, index: Int?, manual: Boolean): ReceiptLink {
    val existing = index?.let { book.entries[it].receipt }
    val same = existing != null && existing == images
    return ReceiptLink(index,manual,existing.imageCount,same,index != null && invalid == 0 && !same)
}

private class IncomingReview(val pack: AttachmentPackage, book: BeeBookData) {
    var links by mutableStateOf(pack.groups.map { it.bind(book, it.matched, false) })
    var active by mutableIntStateOf(0)
    var overwrite by mutableStateOf(false)
    var checked by mutableStateOf(false)
    var mapping by mutableStateOf(false)
    fun change(next: ReceiptLink) {
        links = links.toMutableList().also { it[active] = next }
        checked = false
    }
    fun select(n: Int) { active = n; mapping = false }
    fun nextMatch(missing: Boolean) {
        (1..links.size).map { (active + it) % links.size }.firstOrNull { i ->
            if (missing) links[i].index == null && pack.groups[i].invalid == 0
            else links[i].old > 0 && !links[i].same
        }?.let(::select)
    }

    fun plan(data: BeeLibrary): AlbumPlan {
        val rows = linkedMapOf<Int, BeeReceipt>()
        var free = data.receiptCapacity()
        var conflicts = 0
        var unresolved = 0
        var invalid = 0
        var identical = 0
        var replaced = 0
        var duplicate = false
        for ((i,target) in links.withIndex()) {
            val incoming = pack.groups[i]
            val index = target.index
            val images = incoming.images
            when {
                incoming.invalid > 0 || images == null -> invalid++
                index == null -> unresolved++
                target.same || !target.selected -> identical++
                !target.applies(overwrite) -> conflicts++
                rows.containsKey(index) -> duplicate = true
                else -> {
                    val old = data.active.entries[index].receipt
                    if (old != null) replaced++
                    rows[index] = images
                    free += (old?.encodedSize ?: 0L) - images.encodedSize
                }
            }
        }
        val status = "新增 " + (rows.size - replaced) + " 笔  ·  覆盖 $replaced 笔  ·  写入 " +
            rows.values.sumOf { it.imageCount } + " 张\n冲突跳过 $conflicts  ·  未关联 $unresolved  ·  不完整 $invalid  ·  其他跳过 $identical"
        val block = when {
            duplicate -> "多组图片指向同一笔流水，请重新选择或取消勾选。"
            free < 0 -> "本机图片容量不足，还缺 " + attachmentSize(-free) + " 编码空间。请减少勾选数量。"
            rows.isEmpty() -> "还没有可导入的图片组。"
            else -> null
        }
        return AlbumPlan(status,block,rows,replaced)
    }
}
private class AlbumPlan(val status: String, val block: String?, val rows: Map<Int,BeeReceipt>, val replaced: Int) {
    fun applyTo(book: BeeBookData): BeeBookData {
        require(block == null && rows.isNotEmpty())
        return book.copy(entries = book.entries.mapIndexed { i,row ->
            rows[i]?.let { row.copy(receipt = it) } ?: row
        })
    }
}

@Composable
private fun AttachmentRows(book: BeeBookData, gallery: Boolean, onSelect: (Int) -> Unit) {
    var search by remember { mutableStateOf("") }
    var page by remember(search) { mutableIntStateOf(0) }
    val matches = remember(book,search,gallery) {
        val q = search.trim()
        book.entries.indices.filter { i ->
            val row = book.entries[i]
            (!gallery || row.receipt != null) && (q.isEmpty() || row.attachmentLabel().contains(q,true) ||
                row.note.contains(q,true) || row.tags.any { it.contains(q,true) })
        }
    }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedTextField(search, { search = it.take(96) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (gallery) "查询有附件的流水" else "查找目标流水") },
            placeholder = { Text("日期、金额、分类、账户或备注") })
    }
    Row {
        TextButton(onClick = { page-- }, enabled = page > 0) { Text("上页") }
        Text("共 " + matches.size + " 笔 · 第 " + (page+1) + " 页", Modifier.padding(top = 10.dp))
        TextButton(onClick = { page++ }, enabled = (page+1)*5 < matches.size) { Text("下页") }
    }
    for (index in matches.drop(page*5).take(5)) {
        val row = book.entries[index]
        TextButton(onClick = { onSelect(index) }) {
            Text((if (gallery) "预览  ·  " else "选这笔  ·  ") + row.attachmentLabel() +
                (if (row.receipt != null) "  ·  已有 " + row.receipt.imageCount + " 张" else "") +
                (if (!gallery && row.note.isNotBlank()) "\n" + row.note.take(120) else ""))
        }
    }
}

@Composable
private fun AttachmentBrowser(ui: BeeLocalState, book: BeeBookData) {
    var selected by remember { mutableStateOf<Int?>(null) }
    AttachmentRows(book,true) { selected = it }
    selected?.let { index ->
        val row = book.entries[index]
        Text(row.attachmentLabel())
        row.receipt?.let { key(index) { LocalReceiptPreview(it) } }
        Button(onClick = {
            if (!ui.hidden && !ui.busy && !ui.stale && ui.book === book) ui.open(BeePane.Detail(row))
        }) { Text("打开这笔流水") }
    }
}

@Composable
private fun AttachmentReview(data: BeeLibrary, review: IncomingReview, save: () -> Unit, cancel: () -> Unit) {
    val book = data.active
    val pack = review.pack
    val n = review.active
    val group = pack.groups[n]
    val link = review.links[n]
    Text(if (pack.native) "Litz 附件预览" else "原版附件预览", style = MaterialTheme.typography.titleMedium)
    Text("共 " + pack.groups.size + " 组  ·  跳过头像与图标 " + pack.skipped + " 个、清单外图片 " + pack.extra + " 张")
    Text(if (pack.native) "只自动关联来源标识和流水内容都匹配且唯一的记录。其余可逐笔手动指定。"
        else "原版数字流水号仅用于分组。请看图后手动选择对应流水，不会按编号或顺序猜测。")
    Text("手机端将按本机图片规则转换 " + pack.groups.sumOf { it.converted } + " 张为 JPEG 副本。")
    Row {
        FilterChip(!review.overwrite, onClick = { review.overwrite = false; review.checked = false }, label = { Text("有附件时跳过") })
        Spacer(Modifier.width(8.dp))
        FilterChip(review.overwrite, onClick = { review.overwrite = true; review.checked = false }, label = { Text("整组覆盖") })
    }
    Row {
        TextButton(onClick = { review.select(n - 1) }, enabled = n > 0) { Text("上一组") }
        Text("第 " + (n+1) + " / " + pack.groups.size + " 组",Modifier.padding(top = 11.dp))
        TextButton(onClick = { review.select(n + 1) }, enabled = n < pack.groups.lastIndex) { Text("下一组") }
    }
    Row {
        TextButton(onClick = { review.nextMatch(true) }) { Text("下一组未关联") }
        TextButton(onClick = { review.nextMatch(false) }) { Text("下一处冲突") }
    }
    var summary by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    TextButton(onClick = { summary = !summary; page = n/6 }) {
        Text(if (summary) "收起分组" else "全部分组与对应流水")
    }
    if (summary) {
        Row {
            TextButton(enabled = page>0, onClick = { page-- }) { Text("上页") }
            Text("第 " + (page+1) + " 页",Modifier.padding(top=12.dp))
            TextButton(enabled = (page+1)*6<review.links.size,onClick = {page++}) { Text("下页") }
        }
        for (i in review.links.indices.drop(page*6).take(6)) {
            val destination = review.links[i]
            val batch = pack.groups[i]
            val status = when {
                batch.invalid > 0 -> "不完整，跳过"
                destination.index == null -> "未关联"
                destination.same -> "图片相同"
                !destination.selected -> "未选中"
                destination.old == 0 -> "新增"
                review.overwrite -> "覆盖整组"
                else -> "有附件，跳过"
            }
            val target = destination.index?.let { book.entries[it].attachmentLabel() }.orEmpty()
            TextButton(onClick = {review.select(i); summary=false}) {
                Text((i+1).toString() + "  ·  " + batch.files.size + " 张  ·  $status  $target")
            }
        }
    }
    key(n) {
        group.originalNumber?.let { Text("原版流水组 $it") }
        var filenames by remember { mutableStateOf(false) }
        TextButton(onClick = { filenames = !filenames }) { Text(if (filenames) "收起文件名" else "包内图片文件名") }
        if (filenames) Text(group.files.joinToString("\n"))
        if (group.invalid != 0) Text("有 " + group.invalid + " 张缺失、损坏或超过每笔 9 张上限，本组全部跳过。")
        group.images?.let { LocalReceiptPreview(it) }
        val idx = link.index
        if (idx != null) {
            val row = book.entries[idx]
            Text((if (link.manual) "已指定  ·  " else "已匹配  ·  ") + row.attachmentLabel())
            if (row.note.isNotBlank()) Text(row.note)
            row.receipt?.let { old ->
                var showExisting by remember(idx) { mutableStateOf(false) }
                TextButton(onClick = { showExisting = !showExisting }) {
                    Text(if (showExisting) "收起原图" else "查看本机原有 " + old.imageCount + " 张")
                }
                if (showExisting) LocalReceiptPreview(old)
            }
        } else Text("尚未关联，将跳过此组。")
        if (group.invalid == 0) {
            if (link.same) Text("图片相同，自动跳过。")
            else if (idx != null) {
                Row {
                    Checkbox(link.selected, onCheckedChange = {
                        review.change(ReceiptLink(idx, link.manual, link.old, false,it))
                    })
                    Text(when {
                        !link.selected -> "已取消勾选"
                        link.old == 0 -> "选择此组 · 新增"
                        review.overwrite -> "选择此组 · 整组覆盖"
                        else -> "已有附件 · 跳过"
                    }, Modifier.padding(top = 11.dp))
                }
            }
            TextButton(onClick = { review.mapping = !review.mapping }) {
                Text(if (review.mapping) "收起查找" else "指定目标流水")
            }
            if (review.mapping) AttachmentRows(book,false) { index ->
                review.change(group.bind(book,index,true))
                review.mapping = false
            }
        }
    }
    HorizontalDivider()
    val plan = remember(data,review.links,review.overwrite) { review.plan(data) }
    Text(plan.status)
    if (plan.block != null) Text(plan.block)
    else Row {
        Checkbox(review.checked,onCheckedChange = { review.checked = it })
        Text(if (plan.replaced > 0) "已核对流水，确认旧图将整组替换且无法撤销" else "已核对每组目标流水", Modifier.padding(top = 10.dp))
    }
    Row {
        Button(onClick = save,enabled = review.checked && plan.block == null) { Text("确认导入已选附件") }
        TextButton(onClick = cancel) { Text("取消") }
    }
}

private fun BeeLocalState.acceptAttachments(app: Context, data: BeeLibrary): Boolean =
    !data.hidden && library === data && area == BeeArea.DATA && !busy && !stale && pane == null &&
        Part.BEECOUNT.enabled(app)

@Composable
internal fun BeeAttachments(ui: BeeLocalState) {
    val data = ui.library ?: return
    val app = LocalContext.current.applicationContext
    if (data.hidden || !Part.BEECOUNT.enabled(app)) return
    key(data.activeId, data.revision) {
        val book = data.active
        val scope = rememberCoroutineScope()
        var working by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        var browse by remember { mutableStateOf(false) }
        var storage by remember { mutableStateOf(false) }
        var review by remember { mutableStateOf<IncomingReview?>(null) }
        var confirming by remember { mutableStateOf(false) }
        var consent by remember { mutableStateOf(false) }
        // Keep authorization only in the live composition. Never restore a queued export after recreation.
        var pending by remember { mutableStateOf("") }

        fun task(action: suspend () -> Unit) {
            if (working || !ui.acceptAttachments(app,data)) return
            message = ""
            working = true
            scope.launch {
                try { action() }
                catch (e: CancellationException) { throw e }
                catch (e: BeeMigrationIssue) { message = e.hint }
                catch (_: Exception) { message = "附件操作未完成。请检查所选附件包、保存位置或重新加载账本。原流水已保留。" }
                finally { working = false }
            }
        }

        val read = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val requested = pending == "open"
            pending = ""
            if (requested && uri != null) task {
                val incoming = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content" && Part.BEECOUNT.enabled(app))
                    requireNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                        IncomingReview(attachmentPackage(input, book),book)
                    }
                }
                if (ui.acceptAttachments(app,data)) {
                    browse = false
                    review = incoming
                }
            }
        }
        val write = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            val allowed = pending == "save" && confirming && consent
            pending = ""
            confirming = false
            consent = false
            if (allowed && uri != null) task {
                withContext(Dispatchers.IO) {
                    require(uri.scheme == "content" && ui.acceptAttachments(app,data))
                    val raw = book.attachmentZip()
                    try {
                        ensureActive()
                        require(ui.acceptAttachments(app,data))
                        requireNotNull(app.contentResolver.openOutputStream(uri,"wt")).use { file ->
                            ensureActive()
                            require(ui.acceptAttachments(app,data))
                            file.write(raw)
                        }
                    } finally { raw.fill(0) }
                }
                message = "已保存明文附件 ZIP，请妥善保管。"
            }
        }
        val albums = remember(book) { book.entries.mapNotNull { it.receipt } }
        val count = remember(albums) { albums.sumOf { it.imageCount } }
        val rawBytes = remember(albums) { albums.sumOf { album ->
            album.images().sumOf { pic -> pic.attachmentBytes() }
        } }
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HorizontalDivider()
            Text("附件管理", style = MaterialTheme.typography.titleMedium)
            Text(albums.size.toString() + " 笔流水  ·  $count 张小票  ·  图片 " + attachmentSize(rawBytes))
            Text("全部账本与封面剩余编码空间 " + attachmentSize(remember(data) { data.receiptCapacity() }) + "。每笔最多 9 张。")
            if (message.isNotBlank()) Text(message)
            val incoming = review
            when {
                working || pending.isNotEmpty() || ui.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                ui.stale -> Text("账本已变化，请重新加载后再处理附件。")
                storage -> BeeAttachmentStorage(data,
                    open = { target, row ->
                        if (ui.acceptAttachments(app,data)) {
                            if (target.id == book.id) ui.open(BeePane.Detail(row))
                            else ui.save(data.copy(activeId = target.id),"已切换账本") {
                                val current = ui.library
                                if (current != null && !current.hidden && current.activeId == target.id &&
                                    !ui.stale && Part.BEECOUNT.enabled(app)) {
                                    val exact = current.active.entries.singleOrNull { it.id == row.id }
                                    if (exact?.receipt != null) {
                                        ui.select(BeeArea.DATA)
                                        ui.open(BeePane.Detail(exact))
                                    }
                                }
                            }
                        }
                    },
                    export = {
                        if (ui.acceptAttachments(app,data)) {
                            storage = false
                            confirming = true
                            consent = false
                        }
                    },
                    close = { storage = false },
                )
                incoming != null -> AttachmentReview(data,incoming,save = {
                    if (ui.acceptAttachments(app,data) && incoming.checked) {
                        val plan = incoming.plan(data)
                        if (plan.block == null) {
                            val next = plan.applyTo(book)
                            incoming.checked = false
                            ui.update(next, "已保存选中的小票，流水金额、账户和日期没有修改。")
                        }
                    }
                },cancel = { review = null })
                confirming -> {
                    Text("此 ZIP 不加密，包含本机保存的图片和用于关联流水的摘要。请只保存到可信位置。")
                    Row {
                        Checkbox(consent,onCheckedChange = { consent = it })
                        Text("我确认导出当前账本全部小票",Modifier.padding(top = 10.dp))
                    }
                    Row {
                        Button(enabled = consent,onClick = {
                            if (ui.acceptAttachments(app,data) && consent) {
                                pending = "save"
                                val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss",Locale.ROOT))
                                runCatching { write.launch("Litz-attachments-$stamp.zip") }.onFailure {
                                    pending = ""
                                    consent = false
                                    message = "无法打开保存位置。"
                                }
                            }
                        }) { Text("选择位置并保存") }
                        TextButton(onClick = { confirming = false; consent = false }) { Text("取消") }
                    }
                }
                else -> {
                    Text("电脑与手机可互导 Litz 附件 ZIP。也能读取原版专用 .tar.gz，包体上限 32 MiB。头像及自定义图标不导入。")
                    Row {
                        Button(onClick = {
                            if (ui.acceptAttachments(app,data)) {
                                pending = "open"
                                runCatching { read.launch(arrayOf("*/*")) }.onFailure {
                                    pending = ""
                                    message = "无法打开文件选择器。"
                                }
                            }
                        }) { Text("打开附件包") }
                        if (count > 0) TextButton(onClick = { confirming = true; consent = false }) { Text("导出附件 ZIP") }
                    }
                    Row {
                        TextButton(onClick = { storage = true; browse = false }) { Text("存储用量") }
                        if (count > 0) TextButton(onClick = { browse = !browse }) {
                            Text(if (browse) "收起附件" else "按流水预览")
                        }
                    }
                    if (browse) AttachmentBrowser(ui,book)
                }
            }
        }
    }
}
