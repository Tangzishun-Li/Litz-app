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
        .put("schema", 1).put("revision", data.revision).put("activeId", data.activeId)
        .put("defaultId", data.defaultId).put("hidden", data.hidden)
        .put("reminder", data.reminder).put("remindedOn", data.remindedOn)
        .put("budgetNotices", data.budgetNotices).put("notified", strings(data.notified))
        .put("books", records(data.books.map { encode(it) }))

    fun library(json: JSONObject): BeeLibrary = with(json) {
        require(integer("schema") == 1)
        BeeLibrary(
            revision = number("revision"), activeId = text("activeId"), defaultId = text("defaultId"),
            hidden = bool("hidden"), books = objects("books", 64).map { decode(it) },
            reminder = text("reminder"), remindedOn = text("remindedOn"),
            budgetNotices = bool("budgetNotices"), notified = list("notified", 64).toSet(),
        ).also { it.validate() }
    }

    fun encode(book: BeeBookData): JSONObject = JSONObject()
        .put("schema", 1).put("id", book.id).put("name", book.name)
        .put("currency", book.currency).put("startDay", book.startDay).put("budget", book.budget)
        .put("icon", book.icon).put("color", book.color).put("cover", book.cover)
        .apply { book.coverImage?.let { put("coverJpeg", it.data) } }
        .put("cards", strings(book.cards))
        .put("accounts", records(book.accounts.map {
            JSONObject().put("name", it.name).put("currency", it.currency).put("initial", it.initial)
                .put("type", it.type).put("rate", it.rate).put("icon", it.icon).put("color", it.color)
        }))
        .put("categories", records(book.categories.map {
            JSONObject().put("name", it.name).put("kind", it.kind).put("parent", it.parent)
                .put("icon", it.icon).put("color", it.color).put("budget", it.budget)
        }))
        .put("tags", records(book.tags.map { JSONObject().put("name", it.name).put("color", it.color) }))
        .put("entries", records(book.entries.map(::encodeRow)))
        .put("schedules", records(book.schedules.map {
            JSONObject().put("id", it.id).put("template", encodeRow(it.template))
                .put("frequency", it.frequency).put("next", it.next.toString())
                .put("until", it.until?.toString().orEmpty()).put("active", it.active).put("anchor", it.anchor)
        }))

    fun encodeRow(row: BeeRow) = JSONObject()
        .put("kind", row.kind).put("amount", row.amount).put("currency", row.currency)
        .put("date", row.date.toString()).put("id", row.id).put("baseAmount", row.baseAmount)
        .put("category", row.category).put("account", row.account).put("toAccount", row.toAccount)
        .put("tags", strings(row.tags)).put("note", row.note).put("noStats", row.noStats)
        .put("noBudget", row.noBudget).put("toAmount", row.toAmount)
        .apply { row.receipt?.let { put("receipt", JSONObject().put("mime", it.mime).put("data", it.data)) } }

    fun decodeRow(json: JSONObject): BeeRow = with(json) {
        BeeRow(kind = text("kind"), amount = number("amount"), currency = text("currency"),
            date = LocalDateTime.parse(text("date")), id = text("id"), baseAmount = number("baseAmount"),
            category = text("category"), account = text("account"), toAccount = text("toAccount"),
            tags = list("tags", 32), note = text("note"), noStats = bool("noStats"),
            noBudget = bool("noBudget"), toAmount = number("toAmount"),
            receipt = if (!has("receipt")) null else getJSONObject("receipt").let {
                BeeReceipt(it.text("mime"), it.text("data"))
            })
    }

    fun decode(json: JSONObject): BeeBookData = with(json) {
        require(integer("schema") == 1)
        BeeBookData(id = text("id"), name = text("name"), currency = text("currency"),
            startDay = integer("startDay"), budget = number("budget"), cards = list("cards", beeCards.size),
            icon = integer("icon"), color = integer("color"), cover = text("cover"),
            coverImage = if (has("coverJpeg")) BeeReceipt("image/jpeg", text("coverJpeg")) else null,
            accounts = objects("accounts", 512).map {
                BeeWallet(it.text("name"), it.text("currency"), it.number("initial"),
                    it.text("type"), it.text("rate"), it.integer("icon"), it.integer("color"))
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
                    next = LocalDate.parse(it.text("next")),
                    until = it.text("until").ifEmpty { null }?.let { end -> LocalDate.parse(end) },
                )
            },
        )
    }
}
