package site.litzs.pulse.beecount

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

// The encrypted local file is bounded by BeeLocalVault. Image data has a separate
// base64-character quota in BeeLibrary.validate, covering both receipts and covers.
private const val VAULT_LIMIT = 24L * 1024 * 1024
private const val SEAL_BYTES = 29L
private const val PHOTO_PAGE = 5
private const val BOOK_PAGE = 4

private class UsageBook(
    val book: Int, val bytes: Long, val encoded: Long, val raw: Long,
    val cover: Long, val transactions: Int, val count: Int,
)
private class UsagePhoto(val book: Int, val row: Int, val index: Int, val bytes: Long)
private class UsageReport(val books: List<UsageBook>, val photos: List<UsagePhoto>, val total: Long)

internal fun BeeReceipt.attachmentBytes(): Long = data.length.toLong()/4*3 - when {
    data.endsWith("==") -> 2
    data.endsWith("=") -> 1
    else -> 0
}

private fun jsonBytes(value: JSONObject): Long {
    val bytes = value.toString().toByteArray(Charsets.UTF_8)
    return try { bytes.size.toLong() } finally { bytes.fill(0) }
}

// The empty arrays already include their brackets. Count each row separately so
// the estimate need not duplicate the entire plaintext vault, even for large books.
private suspend fun collectUsage(data: BeeLibrary): UsageReport {
    check(!data.hidden)
    val books = mutableListOf<UsageBook>()
    val pictures = mutableListOf<UsagePhoto>()
    var total = SEAL_BYTES + jsonBytes(BeeLocalJson.encode(data.copy(books = emptyList()))) +
        (data.books.size - 1).coerceAtLeast(0)
    for ((bookIndex, book) in data.books.withIndex()) {
        currentCoroutineContext().ensureActive()
        var bytes = jsonBytes(BeeLocalJson.encode(book.copy(entries = emptyList()))) +
            (book.entries.size - 1).coerceAtLeast(0)
        var raw = 0L
        var encoded = 0L
        var count = 0
        var withImage = 0
        for ((rowIndex,row) in book.entries.withIndex()) {
            if (rowIndex % 128 == 0) currentCoroutineContext().ensureActive()
            bytes += jsonBytes(BeeLocalJson.encodeRow(row))
            val album = row.receipt ?: continue
            encoded += album.encodedSize
            withImage++
            for ((index,image) in album.images().withIndex()) {
                val size = image.attachmentBytes()
                pictures += UsagePhoto(bookIndex,rowIndex,index,size)
                raw += size
                count++
            }
        }
        total += bytes
        books += UsageBook(bookIndex,bytes,encoded,raw,book.coverImage?.encodedSize ?: 0L,withImage,count)
    }
    return UsageReport(books.sortedByDescending { it.bytes },pictures.sortedByDescending { it.bytes },total)
}

@Composable
private fun UsageMeter(label: String, used: Long, total: Long) {
    val percent = used.toDouble() / total.coerceAtLeast(1L)
    val color = if (percent >= 0.9) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Text(label + "  ·  " + String.format(Locale.ROOT,"%.1f%%",percent*100),style = MaterialTheme.typography.titleSmall)
    LinearProgressIndicator(progress = { percent.toFloat().coerceIn(0f,1f) },
        modifier = Modifier.fillMaxWidth(),color = color)
    Text(attachmentSize(used) + " / " + attachmentSize(total) + "  ·  剩余 " + attachmentSize((total-used).coerceAtLeast(0L)))
}

@Composable
private fun UsagePage(page: Int,pages: Int,change: (Int) -> Unit) {
    if (pages <= 1) return
    Row {
        TextButton(onClick = { change(page-1) },enabled = page>0) { Text("上一页") }
        Text("第 " + (page+1) + " / $pages 页",Modifier.padding(top = 11.dp))
        TextButton(onClick = { change(page+1) },enabled = page+1 < pages) { Text("下一页") }
    }
}

@Composable
internal fun BeeAttachmentStorage(
    data: BeeLibrary,
    open: (book: BeeBookData, row: BeeRow) -> Unit,
    export: () -> Unit,
    close: () -> Unit,
) {
    if (data.hidden) return
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember(data,attempt) { mutableStateOf(false) }
    val report by produceState<UsageReport?>(null,data,attempt) {
        value = null
        try { value = withContext(Dispatchers.Default) { collectUsage(data) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    Text("本机存储用量",style = MaterialTheme.typography.titleMedium)
    Row {
        TextButton(onClick = { attempt++ },enabled = error || report != null) { Text("重新统计") }
        TextButton(onClick = close) { Text("收起") }
    }
    val summary = report
    if (error) { Text("无法估算本次用量，原账本没有修改。"); return }
    if (summary == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("正在统计本机账本与图片…")
        return
    }
    val encoded = summary.books.sumOf { it.encoded }
    val covers = summary.books.sumOf { it.cover }
    val quota = encoded + covers + remember(data) { data.receiptCapacity() }
    UsageMeter("全部账本文件估算",summary.total,VAULT_LIMIT)
    Text("按当前账本、流水、计划和附件序列化后加密估算，不包含系统文件和用户另存的备份。")
    UsageMeter("图片和封面编码配额",encoded + covers,quota)
    Text("图片上限 8,000,000 字节，已包含在账本文件中。小票编码占 " + attachmentSize(encoded) +
        "，封面占 " + attachmentSize(covers) + "。")
    if (summary.total >= VAULT_LIMIT * 9/10 || encoded + covers >= quota * 9/10) {
        Text("有一项余量不足一成。建议先制作加密备份，再核对较大的小票。",color = MaterialTheme.colorScheme.error)
    }
    HorizontalDivider()
    Text("各账本占用",style = MaterialTheme.typography.titleMedium)
    Text("共 " + summary.photos.size + " 张小票  ·  本机 JPEG " + attachmentSize(summary.books.sumOf { it.raw }))
    Text("点击账本筛选下方小票。每笔最多 9 张，单张编码上限 1,600,000 字节。")
    var booksPage by remember { mutableIntStateOf(0) }
    var scope by remember { mutableIntStateOf(-1) }
    for (usage in summary.books.drop(booksPage*BOOK_PAGE).take(BOOK_PAGE)) {
        val book = data.books[usage.book]
        FilterChip(scope == usage.book,onClick = { scope = if (scope == usage.book) -1 else usage.book },
            label = { Text(book.name + (if (book.id == data.activeId) " · 当前" else "") + "  ·  约 " + attachmentSize(usage.bytes)) })
        Text(book.entries.size.toString() + " 笔流水，" + usage.transactions + " 笔有小票，共 " + usage.count +
            " 张。JPEG " + attachmentSize(usage.raw) + "，编码后 " + attachmentSize(usage.encoded) +
            if (usage.cover > 0) "，封面编码 " + attachmentSize(usage.cover) + "。" else "。")
    }
    UsagePage(booksPage,(summary.books.size + BOOK_PAGE-1)/BOOK_PAGE) { booksPage = it }
    HorizontalDivider()
    Text("较大的小票",style = MaterialTheme.typography.titleMedium)
    if (scope >= 0) {
        Text("正在查看「" + data.books[scope].name + "」")
        TextButton(onClick = { scope = -1 }) { Text("查看全部账本") }
    }
    var floor by remember { mutableLongStateOf(0L) }
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((size,text) in listOf(0L to "所有大小",262144L to "至少 256 KiB",524288L to "至少 512 KiB",1048576L to "至少 1 MiB")) {
            FilterChip(floor == size,onClick = { floor = size },label = { Text(text) })
        }
    }
    val matches = remember(summary,scope,floor) {
        summary.photos.filter { (scope < 0 || it.book == scope) && it.bytes >= floor }
    }
    var page by remember(scope,floor) { mutableIntStateOf(0) }
    var preview by remember(page,scope,floor) { mutableStateOf<UsagePhoto?>(null) }
    Text(if (matches.isEmpty()) "没有符合条件的小票。" else "按本机 JPEG 单张由大到小，共 " + matches.size + " 张。")
    for (photo in matches.drop(page*PHOTO_PAGE).take(PHOTO_PAGE)) {
        val book = data.books[photo.book]
        val row = book.entries[photo.row]
        val album = row.receipt ?: continue
        key(photo.book,photo.row,photo.index) {
            Text(attachmentSize(photo.bytes) + "  ·  " + book.name + "  ·  第 " + (photo.index + 1) + " / " + album.imageCount + " 张")
            Text(row.attachmentLabel())
            Row {
                TextButton(onClick = { preview = if (preview === photo) null else photo }) {
                    Text(if (preview === photo) "收起图片" else "预览该图")
                }
                TextButton(onClick = { open(book,row) }) {
                    Text(if (book.id == data.activeId) "查看流水" else "切换账本并查看")
                }
            }
            if (preview === photo) LocalReceiptPreview(album.images()[photo.index])
        }
    }
    UsagePage(page,(matches.size + PHOTO_PAGE-1)/PHOTO_PAGE) { page = it }
    HorizontalDivider()
    Text("备份与整理",style = MaterialTheme.typography.titleSmall)
    Text("建议先在数据页导出加密备份，核对备份包含的账本并妥善保管密码。附件 ZIP 为明文，只包含图片与匹配摘要。")
    Text("确认副本可用后，可从排行进入流水编辑页，逐张核对附件。移除单张图片不会删除流水，本页不会自动清理。")
    if (data.active.entries.any { it.receipt != null }) {
        TextButton(onClick = export) { Text("导出当前账本小票…") }
    }
}
