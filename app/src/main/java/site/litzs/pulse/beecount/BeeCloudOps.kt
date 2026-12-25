package site.litzs.pulse.beecount

import android.util.Base64
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Only a verified Cloud context can open a panel. These payloads never enter SavedState. */
internal enum class BeeRoute(val title: String, val tool: BeeTool? = null, val idKey: String = "") {
    MENU("云账本工具"), ENTRY("完整记账"), DETAIL("流水与附件"), MEMBERS("共同记账"),
    ACCOUNT("账户", BeeTool.ACCOUNT, "account_id"),
    CATEGORY("分类", BeeTool.CATEGORY, "category_id"),
    TAG("标签", BeeTool.TAG, "tag_id"),
    BUDGET("预算", BeeTool.BUDGET, "budget_id"),
    LEDGER("账本", BeeTool.LEDGER, "ledger_id"),
    FILES("导入与导出"), PLAN("核对导入"), HISTORY("导入记录"), DOWNLOAD("保存文件"),
}

internal data class BeePanel(
    val route: BeeRoute = BeeRoute.MENU,
    val record: JSONObject = JSONObject(),
    val rows: List<JSONObject> = emptyList(),
    val blob: ByteArray? = null,
    val message: String = "",
)

internal fun beeSafeId(s: String) = s.length in 1..256 && s != "." && s != ".." &&
    s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_:.~" }

internal fun JSONObject.beeString(k: String) = if (isNull(k)) "" else getString(k)
internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }
internal fun Any.beeList(): List<JSONObject> = when (this) {
    is JSONObject -> listOf(this)
    is JSONArray -> objects()
    else -> throw BeeFailure(BeeProblem.RESPONSE)
}

internal fun beeDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal data class BeeUpload(val bytes: ByteArray, val suffix: String) {
    val digest by lazy { beeDigest(bytes) }
    suspend fun send(protocol: BeeProtocol, book: Ledger): String {
        beeCheck(bytes.size in 1..(8 * 1024 * 1024))
        beeCheck(suffix in setOf("csv", "tsv", "xlsx", "png", "jpg", "webp", "pdf"))
        val reply = protocol.invoke(BeeTool.UPLOAD, JSONObject().put("ledger_id", book.id)
            .put("file_name", "Litz-" + digest.take(12) + "." + suffix)
            .put("content_base64", Base64.encodeToString(bytes, Base64.NO_WRAP))) as JSONObject
        val id = reply.getString("file_id")
        beeCheck(beeSafeId(id) && reply.getString("ledger_id") == book.id &&
            reply.getString("sha256") == digest && reply.getInt("size") == bytes.size)
        return id
    }
}

internal suspend fun BeeProtocol.verifiedItem(books: Books, id: String, revision: Long?): JSONObject {
    beeCheck(beeSafeId(id))
    val book = books.current ?: throw BeeFailure(BeeProblem.LEDGER_UNAVAILABLE)
    val row = invoke(BeeTool.GET_ENTRY, JSONObject().put("ledger_id", book.id).put("sync_id", id)) as JSONObject
    beeCheck(row.getString("ledger_id") == book.id && row.getString("sync_id") == id &&
        row.getLong("revision") >= 0 && (revision == null || row.getLong("revision") == revision), BeeProblem.CHANGED)
    beeCheck(row.getString("tx_type") in setOf("income", "expense", "transfer") &&
        row.getString("currency_code").matches(Regex("[A-Z]{3}")) &&
        Instant.parse(row.getString("happened_at")).atZone(books.zone).year in 2..9997)
    val decimal = row.get("amount").toString().toBigDecimal()
    beeCheck(decimal.signum() > 0 && decimal.scale() in -16..16 && decimal.precision() <= 24)
    row.optJSONArray("attachments")?.objects()?.forEach {
        beeCheck(beeSafeId(it.getString("cloudFileId")))
    }
    return row
}

internal suspend fun BeeProtocol.verifiedPlan(books: Books, id: String, revision: Long): JSONObject {
    beeCheck(beeSafeId(id) && revision >= 0)
    val row = invoke(BeeTool.RECORD, JSONObject().put("record_id", id)) as JSONObject
    beeCheck(row.getString("ledger_id") == books.current?.id && row.getString("kind") == "import_plan" &&
        row.getString("id") == id && row.getLong("revision") == revision, BeeProblem.CHANGED)
    return row
}

/** Captured once on preview. Subsequent input changes cannot alter the reviewed request. */
internal class BeeCommand(
    val context: Books,
    val tool: BeeTool,
    val title: String,
    val summary: String,
    arguments: JSONObject,
    val dangerous: Boolean = false,
    private val upload: BeeUpload? = null,
) {
    private val book = requireNotNull(context.current)
    private val key = UUID.randomUUID().toString()
    private val raw = arguments.toString()
    val ledgerChanged get() = tool == BeeTool.LEDGER

    fun marker() = Pending(key, book.id, book.name, book.currency, EntryType.ALL, "0",
        Instant.now(), context.zone, context.verifiedOwner, title)

    fun checkCatalog(fresh: Books) {
        val args = JSONObject(raw)
        val id = args.getString("ledger_id")
        val match = fresh.ledgers.singleOrNull { it.id == id }
        if (args.getString("action") == "delete") {
            beeCheck(match == null && fresh.conflicts == 0, BeeProblem.UNKNOWN)
        } else {
            val data = args.getJSONObject("data")
            beeCheck(match != null && match.ownerId == book.ownerId && !match.shared &&
                match.name == data.getString("ledger_name") &&
                match.startDay == data.getInt("month_start_day") &&
                match.currency == data.optString("currency", book.currency), BeeProblem.UNKNOWN)
        }
    }

    suspend fun perform(protocol: BeeProtocol) {
        val args = JSONObject(raw)
        val action = args.beeString("action")
        val isNew = ledgerChanged && action == "create"
        val plan = tool == BeeTool.IMPORT || tool == BeeTool.UNDO
        beeCheck(context.canWrite && beeSafeId(book.id), BeeProblem.DENIED)
        if (!plan && !isNew) beeCheck(args.getString("ledger_id") == book.id, BeeProblem.DENIED)
        if (tool == BeeTool.UPDATE || tool == BeeTool.DELETE) {
            protocol.verifiedItem(context, args.getString("sync_id"), args.getLong("expected_revision"))
        } else if (plan) {
            val row = protocol.verifiedPlan(context, args.getString("plan_id"), args.getLong("expected_revision"))
            beeCheck(row.getString("status") == if (tool == BeeTool.IMPORT) "ready" else "completed", BeeProblem.CHANGED)
        } else {
            args.put("idempotency_key", key)
        }
        if (upload != null) {
            beeCheck(tool == BeeTool.CREATE || tool == BeeTool.UPDATE)
            val newId = upload.send(protocol, book)
            val ids = args.optJSONArray("attachments") ?: JSONArray()
            if ((0 until ids.length()).none { ids.getString(it) == newId }) ids.put(newId)
            args.put("attachments", ids)
        }
        val check = BeeData.context(protocol.invoke(BeeTool.CONTEXT, JSONObject().put("ledger_id", book.id)) as JSONObject, book.id)
        beeCheck(check == context && check.canWrite, BeeProblem.CHANGED)
        val data = protocol.invoke(tool, args) as JSONObject
        fun expect(ok: Boolean) = beeCheck(ok, BeeProblem.UNKNOWN)
        fun verifyResult(meta: JSONObject) {
            expect(meta.getString("ledger_id") == args.getString("ledger_id") && meta.getLong("new_change_id") >= 0)
        }
        when (tool) {
            BeeTool.CREATE -> {
                expect(data.getString("status") == "created" && data.getString("ledger_id") == book.id &&
                    data.getString("operation_id").isNotBlank() && data.getInt("created_count") == 1 &&
                    data.getString("tx_type") == args.getString("tx_type") &&
                    data.get("amount").toString().toBigDecimal().compareTo(args.get("amount").toString().toBigDecimal()) == 0 &&
                    Instant.parse(data.getString("happened_at")) == Instant.parse(args.getString("happened_at")) &&
                    data.getJSONArray("sync_ids").length() == 1 && beeSafeId(data.getString("sync_id")) &&
                    data.getJSONArray("sync_ids").getString(0) == data.getString("sync_id"))
            }
            BeeTool.UPDATE, BeeTool.DELETE -> {
                expect(data.getString("ledger_id") == book.id && data.getString("sync_id") == args.getString("sync_id"))
                if (tool == BeeTool.DELETE) expect(data.getString("status") == "deleted")
                else {
                    verifyResult(data.getJSONObject("_meta"))
                    val keys = data.getJSONArray("updated")
                    expect(keys.length() > 0)
                }
            }
            BeeTool.IMPORT, BeeTool.UNDO -> {
                expect(data.getString("plan_id") == args.getString("plan_id") &&
                    data.getString("status") == "completed" && data.getString("operation_id").isNotBlank() &&
                    data.getString("kind") == if (tool == BeeTool.IMPORT) "import" else "undo_import")
                if (tool == BeeTool.IMPORT) expect(data.getBoolean("sources_linked") &&
                    data.getLong("plan_revision") == args.getLong("expected_revision"))
            }
            BeeTool.ACCOUNT, BeeTool.CATEGORY, BeeTool.TAG, BeeTool.BUDGET, BeeTool.LEDGER -> {
                if (isNew) verifyResult(data) else {
                    val entity = tool.method.removePrefix("manage_")
                    val suffix = when (tool) {
                        BeeTool.CATEGORY -> "categories"
                        BeeTool.LEDGER -> "ledger"
                        else -> entity + "s"
                    }
                    expect(data.getString("status") == "completed" && data.getString("kind") == action + "_" + suffix &&
                        data.getString("operation_id").isNotBlank() && data.getInt("completed_steps") == 1 &&
                        data.getInt("total_steps") == 1 && data.getJSONArray("results").length() == 1)
                    val result = data.getJSONArray("results").getJSONObject(0)
                    verifyResult(result)
                    if (action != "create" && !result.isNull("entity_id"))
                        expect(result.getString("entity_id") == args.getString(entity + "_id"))
                }
            }
            else -> throw BeeFailure(BeeProblem.DENIED)
        }
        if (args.has("attachments")) {
            val result = data.getJSONArray("attachments")
            val wanted = args.getJSONArray("attachments")
            expect(result.length() == wanted.length() && (0 until result.length()).all {
                result.getJSONObject(it).getString("cloudFileId") == wanted.getString(it)
            })
        }
    }
}

