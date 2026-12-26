package site.litzs.pulse.beecount

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime

/** Lossless long amounts and explicit versioning for both the vault and single-book backups. */
internal object BeeLocalJson {
    private fun records(source: List<JSONObject>) = JSONArray().also { array -> source.forEach { array.put(it) } }
    private fun strings(source: Collection<String>) = JSONArray().also { array -> source.forEach { array.put(it) } }
    private fun JSONObject.objects(name: String, max: Int): List<JSONObject> {
        val values = getJSONArray(name)
        require(values.length() <= max)
        return List(values.length()) { values.getJSONObject(it) }
    }

    private fun JSONObject.list(name: String, max: Int): List<String> {
        val values = getJSONArray(name)
        require(values.length() <= max)
        return List(values.length()) { values.get(it) as String }
    }

    private fun JSONObject.text(name: String) = get(name) as String
    private fun JSONObject.bool(name: String) = get(name) as Boolean
    private fun JSONObject.number(name: String) = when (val value = get(name)) {
        is Long -> value
        is Int -> value.toLong()
        else -> throw IllegalArgumentException()
    }
    private fun JSONObject.integer(name: String) = Math.toIntExact(number(name))

    fun encode(data: BeeLibrary): JSONObject = JSONObject()
        .put("schema", if (data.cardLead >= 0 || data.cardNotifiedOn.isNotEmpty()) 2 else 1)
        .put("revision", data.revision).put("activeId", data.activeId)
        .put("defaultId", data.defaultId).put("hidden", data.hidden)
        .put("reminder", data.reminder).put("remindedOn", data.remindedOn)
        .put("budgetNotices", data.budgetNotices).put("notified", strings(data.notified))
        .put("cardLead", data.cardLead).put("cardNotifiedOn", data.cardNotifiedOn)
        .put("books", records(data.books.map { encode(it) }))

    fun library(json: JSONObject): BeeLibrary = with(json) {
        require(integer("schema") in 1..2)
        BeeLibrary(
            revision = number("revision"), activeId = text("activeId"), defaultId = text("defaultId"),
            hidden = bool("hidden"), books = objects("books", 64).map { decode(it) },
            reminder = text("reminder"), remindedOn = text("remindedOn"),
            budgetNotices = bool("budgetNotices"), notified = list("notified", 64).toSet(),
            cardLead = if (has("cardLead")) integer("cardLead") else -1,
            cardNotifiedOn = if (has("cardNotifiedOn")) text("cardNotifiedOn") else "",
        ).also { it.validate() }
    }

    // Older releases reject rather than silently resave extended fields.
    private val legacyWalletTypes = setOf("现金", "银行卡", "微信", "支付宝", "信用卡", "贷款", "投资", "其他")

    fun encode(book: BeeBookData, local: Boolean = true): JSONObject = JSONObject()
        .put("schema", if (book.summaryStyle != 0 || book.schedules.any { it.interval != 1 } ||
            book.entries.any { !it.receipt?.extra.isNullOrEmpty() } ||
            book.accounts.any { it.type !in legacyWalletTypes || it.hidden || it.defaultExpense || it.defaultIncome || it.bank.isNotEmpty() ||
                it.lastFour.isNotEmpty() || it.note.isNotEmpty() || it.creditLimit != 0L || it.billingDay != 0 || it.paymentDueDay != 0 } ||
            book.cards.any { it == "常用分类" || it == "消费节奏" }) 2 else 1).put("id", book.id).put("name", book.name)
        .put("currency", book.currency).put("startDay", book.startDay).put("budget", book.budget)
        .put("icon", book.icon).put("color", book.color).put("cover", book.cover)
        .apply { book.coverImage?.let { put("coverJpeg", it.data) } }
        .put("cards", strings(book.cards)).put("summaryStyle", book.summaryStyle)
        .put("accounts", records(book.accounts.map {
            JSONObject().put("name", it.name).put("currency", it.currency).put("initial", it.initial)
                .put("type", it.type).put("rate", it.rate).put("icon", it.icon).put("color", it.color)
                .put("hidden", it.hidden).put("defaultExpense", it.defaultExpense).put("defaultIncome", it.defaultIncome)
                .put("bank", it.bank).put("lastFour", it.lastFour).put("note", it.note)
                .put("creditLimit", it.creditLimit).put("billingDay", it.billingDay).put("paymentDueDay", it.paymentDueDay)
        }))
        .put("categories", records(book.categories.map {
            JSONObject().put("name", it.name).put("kind", it.kind).put("parent", it.parent)
                .put("icon", it.icon).put("color", it.color).put("budget", it.budget)
        }))
        .put("tags", records(book.tags.map { JSONObject().put("name", it.name).put("color", it.color) }))
        .put("entries", records(book.entries.map(::encodeRow)))
        .put("schedules", records(book.schedules.map {
            JSONObject().put("id", it.id).put("template", encodeRow(it.template))
                .put("frequency", it.frequency).put("next", it.next.toString()).put("interval", it.interval)
                .put("until", it.until?.toString().orEmpty()).put("active", it.active).put("anchor", it.anchor)
                .apply { if (local && it.conflict) put("conflict", true) }
        }))

    fun encodeRow(row: BeeRow) = JSONObject()
        .put("kind", row.kind).put("amount", row.amount).put("currency", row.currency)
        .put("date", row.date.toString()).put("id", row.id).put("baseAmount", row.baseAmount)
        .put("category", row.category).put("account", row.account).put("toAccount", row.toAccount)
        .put("tags", strings(row.tags)).put("note", row.note).put("noStats", row.noStats)
        .put("noBudget", row.noBudget).put("toAmount", row.toAmount)
        .apply { row.receipt?.let { group ->
            fun encodeImage(pic: BeeReceipt) = JSONObject().put("mime", pic.mime).put("data", pic.data)
            val root = encodeImage(group)
            if (group.extra.isNotEmpty()) root.put("extra", records(group.extra.map(::encodeImage)))
            put("receipt", root)
        } }

    fun decodeRow(json: JSONObject): BeeRow = with(json) {
        BeeRow(kind = text("kind"), amount = number("amount"), currency = text("currency"),
            date = LocalDateTime.parse(text("date")), id = text("id"), baseAmount = number("baseAmount"),
            category = text("category"), account = text("account"), toAccount = text("toAccount"),
            tags = list("tags", 32), note = text("note"), noStats = bool("noStats"),
            noBudget = bool("noBudget"), toAmount = number("toAmount"),
            receipt = if (!has("receipt")) null else getJSONObject("receipt").let {
                BeeReceipt(it.text("mime"), it.text("data"),
                    if (!it.has("extra")) emptyList() else it.objects("extra", 8).map { pic ->
                        require(!pic.has("extra"))
                        BeeReceipt(pic.text("mime"), pic.text("data"))
                    })
            })
    }

    fun decode(json: JSONObject): BeeBookData = with(json) {
        require(integer("schema") in 1..2)
        BeeBookData(id = text("id"), name = text("name"), currency = text("currency"),
            startDay = integer("startDay"), budget = number("budget"), cards = list("cards", beeCards.size),
            summaryStyle = if (has("summaryStyle")) integer("summaryStyle") else 0,
            icon = integer("icon"), color = integer("color"), cover = text("cover"),
            coverImage = if (has("coverJpeg")) BeeReceipt("image/jpeg", text("coverJpeg")) else null,
            accounts = objects("accounts", 512).map {
                BeeWallet(it.text("name"), it.text("currency"), it.number("initial"),
                    it.text("type"), it.text("rate"), it.integer("icon"), it.integer("color"),
                    hidden = it.has("hidden") && it.bool("hidden"),
                    defaultExpense = it.has("defaultExpense") && it.bool("defaultExpense"),
                    defaultIncome = it.has("defaultIncome") && it.bool("defaultIncome"),
                    bank = if (it.has("bank")) it.text("bank") else "",
                    lastFour = if (it.has("lastFour")) it.text("lastFour") else "",
                    note = if (it.has("note")) it.text("note") else "",
                    creditLimit = if (it.has("creditLimit")) it.number("creditLimit") else 0L,
                    billingDay = if (it.has("billingDay")) it.integer("billingDay") else 0,
                    paymentDueDay = if (it.has("paymentDueDay")) it.integer("paymentDueDay") else 0)
            },
            categories = objects("categories", 1024).map {
                BeeCategory(it.text("name"), it.text("kind"), it.text("parent"),
                    it.integer("icon"), it.integer("color"), it.number("budget"))
            },
            tags = objects("tags", 1024).map { BeeLocalTag(it.text("name"), it.integer("color")) },
            entries = objects("entries", BEE_ROWS_LIMIT).map(::decodeRow),
            schedules = objects("schedules", 500).map {
                BeePeriodical(
                    template = decodeRow(it.getJSONObject("template")), id = it.text("id"),
                    frequency = it.text("frequency"), active = it.bool("active"), anchor = it.integer("anchor"),
                    interval = if (it.has("interval")) it.integer("interval") else 1,
                    conflict = it.has("conflict") && it.bool("conflict"),
                    next = LocalDate.parse(it.text("next")),
                    until = it.text("until").ifEmpty { null }?.let { end -> LocalDate.parse(end) },
                )
            },
        )
    }
}
