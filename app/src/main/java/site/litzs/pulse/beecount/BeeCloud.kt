package site.litzs.pulse.beecount

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Small, explicit subset of the public MCP contract. No access to the Litz pairing gateway. */
internal interface BeeCloud {
    suspend fun context(id: String?): Books
    suspend fun summary(book: Ledger, window: MonthWindow): Summary
    suspend fun transactions(books: Books, window: MonthWindow, filter: Filter, cursor: String?): Page
    suspend fun balances(book: Ledger): List<Balance>
    suspend fun budgets(book: Ledger): List<Budget>
    suspend fun create(preview: Preview)
}

internal class BeeClient(internal val protocol: BeeProtocol) : BeeCloud {
    override suspend fun context(id: String?): Books = beeIo {
        protocol.initialize()
        val args = JSONObject()
        if (id != null) args.put("ledger_id", id)
        BeeData.context(protocol.invoke(BeeTool.CONTEXT, args) as JSONObject, id)
    }

    override suspend fun summary(book: Ledger, window: MonthWindow): Summary = beeIo {
        val args = JSONObject().put("ledger_id", book.id).put("scope", "month")
            .put("period", window.month.toString()).put("tz_offset_minutes", window.report.start.offset.totalSeconds / 60)
        BeeData.summary(protocol.invoke(BeeTool.MONTH, args) as JSONObject, book, window)
    }

    override suspend fun transactions(books: Books, window: MonthWindow, filter: Filter, cursor: String?) =
        beeIo {
            val args = BeeData.query(books, window, filter, cursor)
            BeeData.page(protocol.invoke(BeeTool.ENTRIES, args) as JSONObject, books, window, filter)
        }

    override suspend fun balances(book: Ledger): List<Balance> = beeIo {
        BeeData.balances(protocol.invoke(BeeTool.BALANCES, JSONObject().put("ledger_id", book.id)) as JSONObject, book)
    }

    override suspend fun budgets(book: Ledger): List<Budget> = beeIo {
        val data = protocol.invoke(BeeTool.BUDGETS, JSONObject().put("ledger_id", book.id))
        val rows = if (data is JSONObject) JSONArray().put(data) else data as JSONArray
        BeeData.budgets(rows, book)
    }

    override suspend fun create(preview: Preview): Unit = beeIo {
        val result = protocol.invoke(BeeTool.CREATE, BeeData.arguments(preview))
        BeeData.requireReceipt(result as JSONObject, preview)
    }
}

private fun JSONObject.text(key: String): String = if (isNull(key)) "" else get(key).toString()
private fun JSONObject.required(key: String): String = text(key).also { beeCheck(it.isNotBlank()) }
internal fun JSONObject.ownerId(): String? = (opt("owner_user_id") as? String)?.takeIf {
    it.isNotBlank() && it == it.trim()
}
internal fun JSONObject.decimal(key: String): BigDecimal {
    val raw = required(key)
    beeCheck(raw.length <= 40)
    val value = raw.toBigDecimalOrNull() ?: throw BeeFailure(BeeProblem.RESPONSE)
    beeCheck(value.scale() in -20..30)
    return value
}

private fun JSONObject.currency(key: String = "currency"): String =
    required(key).uppercase(Locale.ROOT).also { beeCheck(it.matches(Regex("[A-Z]{3}"))) }

private fun <T> JSONArray.rows(map: (JSONObject) -> T): List<T> = List(length()) { map(getJSONObject(it)) }
private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

internal object BeeData {
    fun context(data: JSONObject, requested: String?): Books {
        val scopes = data.getJSONArray("pat_scopes").strings().toSet()
        beeCheck("mcp:read" in scopes, BeeProblem.DENIED)
        var unnamed = 0
        val ledgers = data.getJSONArray("ledgers").rows {
            val title = (it.opt("name") as? String)?.trim().orEmpty()
            Ledger(it.required("id"), title.ifBlank { "未命名账本 ${++unnamed}" }, it.currency(),
                it.optInt("month_start_day", 1).coerceIn(1, 28), it.opt("shared") != false,
                it.ownerId(), named = title.isNotEmpty())
        }
        // A shared ledger can reuse the external ID of another owner's ledger. Never pick the first.
        val counts = ledgers.groupingBy { it.id }.eachCount()
        val books = ledgers.filter { counts[it.id] == 1 }
        val zone = ZoneId.of(data.required("time_zone"))
        val selected = data.text("selected_ledger_id").ifBlank { null }
        val choice = Books(books, null, "", emptySet(), zone, emptyList(), emptyList(), emptyList(),
            dictionaryOwnerId = null, conflicts = ledgers.size - books.size)
        if (requested == null && (ledgers.size != 1 || selected == null)) return choice
        beeCheck(requested == null || requested == selected, BeeProblem.LEDGER_UNAVAILABLE)
        val book = books.singleOrNull { it.id == selected } ?: throw BeeFailure(BeeProblem.LEDGER_UNAVAILABLE)
        beeCheck(book.currency == data.currency())
        val dict = data.optJSONObject("dictionary")
        val owner = dict?.ownerId()
        if (dict == null || owner == null || book.ownerId == null) return choice.copy(selected = selected)
        beeCheck(book.ownerId == owner, BeeProblem.LEDGER_UNAVAILABLE)
        val categoryRows = dict.getJSONArray("categories").rows { it }
        val categoryNames = categoryRows.associate { it.required("sync_id") to it.text("name") }
        beeCheck(categoryNames.size == categoryRows.size)
        val categories = categoryRows.map {
            val parent = categoryNames[it.text("parent_sync_id")].orEmpty().ifBlank { it.text("parent_name") }
            Category(it.required("sync_id"), it.text("name"), it.text("kind"), parent)
        }.filter { it.name.isNotBlank() && it.kind in setOf("expense", "income") }
        val accounts = dict.getJSONArray("accounts").rows {
            Account(it.required("sync_id"), it.text("name"),
                it.text("currency").ifBlank { book.currency }.uppercase(Locale.ROOT))
        }.filter { it.name.isNotBlank() }
        val tags = dict.getJSONArray("tags").rows { BeeTag(it.required("sync_id"), it.text("name")) }
            .filter { it.name.isNotBlank() }
        beeCheck(accounts.distinctBy { it.id }.size == accounts.size && tags.distinctBy { it.id }.size == tags.size)
        return choice.copy(selected = selected, role = data.text("role"), scopes = scopes,
            categories = categories, accounts = accounts, tags = tags, dictionaryOwnerId = owner,
            revision = data.optLong("revision", -1).takeIf { it >= 0 })
    }

    fun summary(data: JSONObject, book: Ledger, window: MonthWindow): Summary {
        // Missing ledger in 1.11.0 is an empty summary, not an all-zero month.
        beeCheck(data.length() != 0, BeeProblem.LEDGER_UNAVAILABLE)
        beeCheck(data.required("ledger_id") == book.id && data.currency() == book.currency &&
            data.required("period") == window.month.toString() && data.required("scope") == "month")
        val coverage = data.getJSONObject("range")
        beeCheck(Instant.parse(coverage.required("start_at")) == window.report.startInstant &&
            Instant.parse(coverage.required("end_at")).plusSeconds(1) == window.report.endExclusive, BeeProblem.CHANGED)
        val ranks = data.getJSONArray("top_categories").rows {
            Rank(it.text("name").ifBlank { "未分类" }, it.decimal("total"))
        }
        val series = data.getJSONArray("series").rows {
            Bucket(it.required("bucket"), it.decimal("income"), it.decimal("expense"))
        }
        val count = data.getInt("transaction_count")
        beeCheck(count >= 0 && series.size <= 31 && ranks.size <= 10)
        return Summary(data.decimal("income"), data.decimal("expense"), data.decimal("balance"),
            count, ranks, series)
    }

    fun query(books: Books, window: MonthWindow, filter: Filter, cursor: String?): JSONObject {
        val book = books.current ?: throw BeeFailure(BeeProblem.DENIED)
        beeCheck(filter.validRange)
        val range = filter.rangeFor(window)
        return JSONObject().put("ledger_id", book.id)
            .put("date_from", range.from).put("date_to", range.until).put("time_zone", books.zone.id)
            .put("limit", if (filter.rent) 150 else 50)
            .apply {
                if (filter.kind != EntryType.ALL) put("tx_type", filter.kind.code)
                if (filter.text.isNotBlank()) put("q", filter.text.trim())
                filter.accountId?.let { put("account_id", it) }
                filter.categoryId?.let { put("category_id", it) }
                filter.tagId?.let { put("tag_id", it) }
                filter.min?.let { put("min_amount", it) }
                filter.max?.let { put("max_amount", it) }
                if (cursor != null) put("cursor", cursor)
            }
    }

    fun page(data: JSONObject, books: Books, window: MonthWindow, filter: Filter): Page {
        val book = books.current ?: throw BeeFailure(BeeProblem.DENIED)
        if (!data.has("ledger_id") && data.optInt("total", -1) == 0 && data.optJSONArray("items")?.length() == 0)
            throw BeeFailure(BeeProblem.LEDGER_UNAVAILABLE)
        beeCheck(data.required("ledger_id") == book.id && data.currency() == book.currency)
        val tagNames = books.tags.associate { it.id to it.name }
        val total = data.getInt("total")
        val cursor = data.text("next_cursor").ifBlank { null }
        beeCheck(data.getBoolean("has_more") == (cursor != null))
        val range = filter.rangeFor(window)
        val rows = data.getJSONArray("items").rows { item ->
            beeCheck(item.required("ledger_id") == book.id)
            val type = EntryType.entries.firstOrNull { it != EntryType.ALL && it.code == item.text("tx_type") }
                ?: throw BeeFailure(BeeProblem.RESPONSE)
            val time = Instant.parse(item.required("happened_at"))
            beeCheck(time in range && (filter.kind == EntryType.ALL || filter.kind == type),
                BeeProblem.CHANGED)
            val tags = item.text("tags").split(',').map { it.trim() } +
                item.optJSONArray("tag_ids")?.strings().orEmpty().mapNotNull(tagNames::get)
            val account = if (type == EntryType.TRANSFER)
                listOf(item.text("from_account_name"), item.text("to_account_name"))
                    .map { it.ifBlank { "未指定" } }.joinToString(" → ")
            else item.text("account_name")
            Entry(item.required("sync_id"), type, item.decimal("amount"), item.currency("currency_code"),
                if (item.isNull("native_amount")) null else item.decimal("native_amount"),
                time, item.text("category_name"), account,
                item.text("note"), tags.filter { it.isNotEmpty() }.distinct().joinToString("、"),
                item.optBoolean("exclude_from_stats"), item.optBoolean("exclude_from_budget"),
                item.optLong("revision", -1).takeIf { it >= 0 },
                item.text("created_by_user_id"), item.text("last_edited_by_user_id"))
        }
        val revision = data.getLong("revision")
        beeCheck(revision >= 0 && total >= rows.size && (cursor == null || rows.size in 1 until total) &&
            rows.distinctBy { it.id }.size == rows.size, BeeProblem.CHANGED)
        return Page(revision, total, rows, cursor)
    }

    fun balances(data: JSONObject, book: Ledger): List<Balance> {
        val coverage = data.getJSONObject("coverage")
        beeCheck(coverage.getJSONArray("ledger_ids").strings() == listOf(book.id))
        return data.getJSONArray("accounts").rows {
            beeCheck(book.ownerId != null && it.ownerId() == book.ownerId, BeeProblem.LEDGER_UNAVAILABLE)
            Balance(it.required("account_id"), it.text("name").ifBlank { "未命名账户" },
                it.currency(), it.decimal("balance"), it.decimal("income"),
                it.decimal("expense"), it.optBoolean("hidden"))
        }
    }

    fun budgets(data: JSONArray, book: Ledger) = data.rows {
        beeCheck(it.required("ledger_id") == book.id && it.currency() == book.currency)
        val label = it.text("category_name").ifBlank {
            if (it.text("type") == "category") "未命名分类预算" else "总预算"
        }
        Budget(label, it.required("period"),
            it.decimal("amount"), it.decimal("spent"), it.getBoolean("enabled"))
    }

    fun arguments(preview: Preview) = with(preview) {
        beeCheck(!ledger.shared && ledger.named && !ledger.ownerId.isNullOrBlank(), BeeProblem.DENIED)
        JSONObject().put("ledger_id", ledger.id).put("tx_type", draft.type.code)
            .put("amount", amount).put("currency", ledger.currency)
            .put("category_id", category.id).put("happened_at", instant.toString())
            .put("time_zone", zone.id).put("idempotency_key", key)
            .put("exclude_from_stats", draft.excluded).put("exclude_from_budget", draft.outsideBudget)
            .apply {
                account?.let { put("account_id", it.id) }
                tag?.let { put("tags", JSONArray().put(it.name)) }
                if (draft.note.isNotEmpty()) put("note", draft.note)
            }
    }

    fun requireReceipt(data: JSONObject, preview: Preview) {
        beeCheck(data.text("status") != "ledger_not_found", BeeProblem.LEDGER_UNAVAILABLE)
        beeCheck(data.text("status") == "created" && data.text("ledger_id") == preview.ledger.id &&
            data.optInt("created_count") == 1 && data.text("operation_id").isNotEmpty() &&
            data.text("sync_id").isNotBlank() && data.text("tx_type") == preview.draft.type.code &&
            data.decimal("amount").compareTo(preview.amount) == 0 &&
            data.getJSONArray("sync_ids").strings() == listOf(data.text("sync_id")) &&
            Instant.parse(data.required("happened_at")) == preview.instant, BeeProblem.UNKNOWN)
    }
}
