package site.litzs.pulse.beecount

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.ui.*

/** SAF can stop the Activity. Keep only a user-selected URI, scoped to the same connection
 * and owner. Never carry a pending submit, bytes, token or draft across that transition. */
internal enum class BeeFileKind { RECEIPT, STATEMENT, LOCAL, EXPORT }
internal class BeeCloudFiles {
    private var identity: String? = null
    private var ledger: String? = null
    private var owner: String? = null
    var kind by mutableStateOf(BeeFileKind.STATEMENT)
        private set
    var uri by mutableStateOf<Uri?>(null)
        private set
    var launch: (BeeFileKind) -> Unit = {}

    fun choose(model: BeeState, mode: BeeFileKind) {
        if (model.busy || model.ledger == null) return
        identity = model.connectionId
        ledger = model.ledger?.id
        owner = model.books?.verifiedOwner
        kind = mode
        uri = null
        launch(mode)
    }
    fun accept(value: Uri?) {
        uri = value?.takeIf { identity != null && it.scheme == ContentResolver.SCHEME_CONTENT }
    }
    fun clear() {
        uri = null
        identity = null
        owner = null
        ledger = null
    }
    fun pendingFor(model: BeeState) = uri != null && owner != null && identity == model.connectionId &&
        ledger == model.ledger?.id && owner == model.books?.verifiedOwner
}

@Composable
internal fun rememberBeeCloudFiles(visible: Boolean): BeeCloudFiles {
    val files = remember { BeeCloudFiles() }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), files::accept)
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv"), files::accept)
    SideEffect {
        if (!visible) files.clear()
        files.launch = { mode ->
            when (mode) {
                BeeFileKind.EXPORT -> save.launch("Litz-Cloud.csv")
                BeeFileKind.RECEIPT -> open.launch(arrayOf("image/png", "image/jpeg", "image/webp", "application/pdf"))
                else -> open.launch(arrayOf("*/*"))
            }
        }
    }
    return files
}

internal fun ContentResolver.readBeeUpload(uri: Uri, kind: BeeFileKind): BeeUpload {
    val ext = query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0)?.substringAfterLast('.', "")?.lowercase() else null
    }?.let { if (it == "jpeg") "jpg" else it } ?: throw BeeFailure(BeeProblem.RESPONSE)
    beeCheck(when (kind) {
        BeeFileKind.RECEIPT -> ext in setOf("jpg", "png", "webp", "pdf")
        BeeFileKind.LOCAL -> ext == "csv"
        BeeFileKind.STATEMENT -> ext in setOf("csv", "tsv", "xlsx")
        BeeFileKind.EXPORT -> false
    })
    val bytes = openInputStream(uri)?.use { stream ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            beeCheck(out.size() + n <= 8 * 1024 * 1024, BeeProblem.TOO_LARGE)
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    } ?: throw BeeFailure(BeeProblem.RESPONSE)
    beeCheck(bytes.isNotEmpty())
    return BeeUpload(bytes, ext)
}

internal suspend fun BeeProtocol.exportFile(book: Ledger): ByteArray {
    val info = invoke(BeeTool.EXPORT, JSONObject().put("ledger_id", book.id)) as JSONObject
    val id = info.getString("export_id")
    beeCheck(info.getString("resource_uri") == "beecount://exports/$id" && info.getInt("row_count") in 0..50000)
    val data = resource("exports", id).getString("text").toByteArray()
    beeCheck(beeDigest(data) == info.getString("sha256"))
    return data
}

internal suspend fun BeeProtocol.downloadReceipt(item: JSONObject): BeePanel {
    val id = item.getString("cloudFileId")
    beeCheck(item.getLong("fileSize") in 1L..(2L * 1024 * 1024), BeeProblem.TOO_LARGE)
    val raw = Base64.decode(resource("attachments", id).getString("blob"), Base64.DEFAULT)
    beeCheck(raw.size == item.getInt("fileSize") && beeDigest(raw) == item.getString("cloudSha256"))
    return BeePanel(BeeRoute.DOWNLOAD, item, blob = raw)
}

@Composable
internal fun BeeReceiptPreview(panel: BeePanel) {
    val bytes = panel.blob ?: return
    val bitmap by produceState<android.graphics.Bitmap?>(null, bytes) {
        value = withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth in 1..12000 && options.outHeight in 1..12000) {
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1800) options.inSampleSize *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            } else null
        }
    }
    Small(panel.record.beeString("originalName") + " · " + bytes.size + " 字节")
    bitmap?.let {
        Image(it.asImageBitmap(), "小票附件", Modifier.fillMaxWidth().heightIn(max = 560.dp))
    } ?: Small("仅支持预览不超过 2 MiB 的图片，其他文件请在原版打开。")
}

// Litz CSV is handled locally so the original settlement and exclusion flags survive migration.
private fun localRows(text: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    val row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var closed = false
    var i = 0
    fun cell() {
        row += field.toString()
        beeCheck(row.size <= 24)
        field.clear()
        closed = false
    }
    while (i < text.length) {
        val char = text[i++]
        if (quoted) {
            if (char != '"') field.append(char)
            else if (text.getOrNull(i) == '"') { field.append('"'); i++ }
            else { quoted = false; closed = true }
        } else when (char) {
            '"' -> { beeCheck(field.isEmpty() && !closed); quoted = true }
            ',' -> cell()
            '\n', '\r' -> {
                if (char == '\r' && text.getOrNull(i) == '\n') i++
                cell()
                if (row.any { it.isNotBlank() }) rows.add(row.toList())
                row.clear()
                beeCheck(rows.size <= 50001, BeeProblem.TOO_LARGE)
            }
            else -> { beeCheck(!closed); field.append(char) }
        }
        beeCheck(field.length <= 8192)
    }
    beeCheck(!quoted)
    if (row.isNotEmpty() || field.isNotEmpty() || closed) { cell(); rows.add(row.toList()) }
    return rows
}

// Desktop writes all four storage digits. Never round a non-zero digit to fit the currency.
private fun migrationAmount(raw: String, currency: String): java.math.BigDecimal {
    beeCheck(raw.matches(Regex("[0-9]{1,10}(?:[.][0-9]{1,4})?")), BeeProblem.IMPORT_AMOUNT)
    val normalized = if ('.' in raw) raw.trimEnd('0').removeSuffix(".") else raw
    return parseAmount(normalized, currency) ?: throw BeeFailure(BeeProblem.IMPORT_AMOUNT)
}

private fun localCandidates(blob: BeeUpload, books: Books, offset: Int): Pair<JSONArray, Int> {
    val rows = localRows(blob.bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF"))
    val header = "交易时间,收支,金额,币种,分类,账户,转入账户,标签,备注,不计入统计,不计入预算,交易单号,本位币金额,转入金额,本位币,转入币种".split(',')
    beeCheck(rows.firstOrNull() == header && offset in 0 until rows.size - 1)
    val candidates = JSONArray()
    val book = requireNotNull(books.current)
    val zone = ZoneId.systemDefault()
    val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(java.time.format.ResolverStyle.STRICT)
    for (values in rows.drop(1 + offset).take(200)) {
        val row = values.map { value ->
            if (value.startsWith("'") && value.drop(1).trimStart().firstOrNull()?.let { it in "=+-@'" } == true)
                value.drop(1) else value
        }
        beeCheck(row.size == header.size && row[11].isNotBlank() && row[11].length <= 255)
        val type = when (row[1]) {
            "收入" -> "income"
            "支出" -> "expense"
            "转账" -> "transfer"
            else -> throw BeeFailure(BeeProblem.RESPONSE)
        }
        val at = LocalDateTime.parse(row[0], format)
        val localOffset = zone.rules.getValidOffsets(at).singleOrNull() ?: throw BeeFailure(BeeProblem.CHANGED)
        val amount = migrationAmount(row[2], row[3])
        val item = JSONObject().put("happened_at", at.toInstant(localOffset).toString())
            .put("tx_type", type).put("amount", amount).put("currency", row[3]).put("note", row[8])
            .put("exclude_from_stats", row[9] == "1").put("exclude_from_budget", row[10] == "1")
        beeCheck(row[9] in listOf("1", "0") && row[10] in listOf("1", "0") &&
            row[14].ifBlank { book.currency } == book.currency)
        if (type == "transfer") {
            beeCheck(row[5].isNotEmpty() && row[6].isNotEmpty() && row[5] != row[6] &&
                row[15].ifBlank { row[3] } == row[3] &&
                (row[13].isBlank() || migrationAmount(row[13], row[3]).compareTo(amount) == 0),
                BeeProblem.IMPORT_TRANSFER)
            item.put("from_account", row[5]).put("to_account", row[6])
        } else {
            if (row[5].isNotBlank()) item.put("account", row[5])
            if (row[4].isNotBlank()) item.put("category", row[4])
            if (row[12].isNotBlank()) item.put("native_amount", migrationAmount(row[12], book.currency))
        }
        if (row[7].isNotBlank()) item.put("tags", JSONArray(row[7].split('|').map {
            it.replace("%7C", "|").replace("%25", "%")
        }))
        val source = JSONObject().put("source_system", "litz").put("source_id", row[11])
        candidates.put(JSONObject().put("transaction", item).put("sources", JSONArray().put(source)))
    }
    return candidates to rows.size - 1
}

internal suspend fun BeeProtocol.previewFile(
    books: Books, file: BeeUpload, kind: BeeFileKind, offset: Int, sourceField: String,
): BeePanel {
    val book = requireNotNull(books.current)
    val plan: JSONObject
    val total: Int
    if (kind == BeeFileKind.LOCAL) {
        val (items, count) = localCandidates(file, books, offset)
        total = count
        plan = invoke(BeeTool.PLAN, JSONObject().put("ledger_id", book.id).put("candidates", items)
            .put("time_zone", books.zone.id)) as JSONObject
    } else {
        val id = file.send(this, book)
        val args = JSONObject().put("file_id", id).put("time_zone", books.zone.id).put("offset", offset)
            .put("source_system", "litz-file")
        if (sourceField.isNotBlank()) args.put("source_id_column", sourceField.trim())
        val data = invoke(BeeTool.PLAN_FILE, args) as JSONObject
        beeCheck(data.getString("file_id") == id && data.getString("file_sha256") == file.digest)
        if (data.optJSONObject("plan") == null) return BeePanel(BeeRoute.FILES,
            message = "未生成导入计划。请检查文件列名、日期和金额。问题行数 " + data.optJSONArray("errors")?.length())
        total = data.getInt("total_rows")
        plan = data.getJSONObject("plan")
    }
    val checked = verifiedPlan(books, plan.getString("id"), plan.getLong("revision"))
    val end = offset + checked.getJSONObject("data").getJSONArray("items").length()
    return BeePanel(BeeRoute.PLAN, checked, message = "本批第 " + (offset + 1) + "–" + end +
        " 行，共 " + total + " 行。" + if (end < total) "下批请从第 " + (end + 1) + " 行继续。" else "")
}

