package site.litzs.pulse.beecount

import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Currency
import java.util.UUID

// Amounts in this file use 1/10,000 of a currency unit, never floating point.
// Limit both the size and aggregate exposure of an imported journal.
internal const val BEE_MONEY_LIMIT = 90_000_000_000_000L
internal const val BEE_ROWS_LIMIT = 40_000
internal val beeCards = listOf("本期收支", "常用分类", "最近流水", "今日与本周", "净资产", "预算", "支出排行", "记账日历", "即将入账", "消费节奏")
internal val beeWalletTypes = listOf("现金", "银行卡", "微信", "支付宝", "信用卡", "贷款", "投资", "其他", "应收款", "不动产", "车辆", "保险", "公积金/社保")
internal val beeFrequencies = listOf("每天", "每周", "每月", "每年")

internal fun beeId() = UUID.randomUUID().toString()
internal fun beeCurrency(code: String) = code.length == 3 && code.all { it in 'A'..'Z' } &&
    runCatching { Currency.getInstance(code).defaultFractionDigits >= 0 }.getOrDefault(false)

internal fun beeUnits(input: String): Long? {
    val text = input.trim()
    if (!text.matches(Regex("""-?[0-9]{1,10}(?:\.[0-9]{1,4})?"""))) return null
    return text.toBigDecimal().movePointRight(4).longValueExact().takeIf { it in -BEE_MONEY_LIMIT..BEE_MONEY_LIMIT }
}

internal fun beePlain(units: Long): String {
    val amount = BigDecimal.valueOf(units, 4).stripTrailingZeros()
    return amount.setScale(maxOf(2, amount.scale())).toPlainString()
}

internal fun beeRate(text: String): BigDecimal? =
    if (text.matches(Regex("""[0-9]{1,8}(?:\.[0-9]{1,10})?"""))) text.toBigDecimal().takeIf { it.signum() > 0 }
    else null

internal fun beeConverted(amount: Long, rate: String): Long {
    val multiplier = requireNotNull(beeRate(rate))
    return BigDecimal.valueOf(amount).multiply(multiplier).setScale(0, RoundingMode.HALF_UP).longValueExact()
}

internal data class BeeWallet(
    val name: String, val currency: String, val initial: Long = 0, val type: String = "现金",
    val rate: String = "1", val icon: Int = 0, val color: Int = 0,
    val hidden: Boolean = false, val defaultExpense: Boolean = false, val defaultIncome: Boolean = false,
    val bank: String = "", val lastFour: String = "", val note: String = "",
    val creditLimit: Long = 0, val billingDay: Int = 0, val paymentDueDay: Int = 0,
)

internal data class BeeCategory(
    val name: String, val kind: String = "expense", val parent: String = "",
    val icon: Int = 0, val color: Int = 0, val budget: Long = 0,
) {
    val label: String get() = if (parent.isBlank()) name else "$parent / $name"
}

internal data class BeeLocalTag(val name: String, val color: Int = 0)

internal data class BeeReceipt(val mime: String, val data: String, val extra: List<BeeReceipt> = emptyList()) {
    fun images(): List<BeeReceipt> = listOf(copy(extra = emptyList())) + extra
    val encodedSize: Long get() = data.length.toLong() + extra.sumOf { it.data.length.toLong() }
    companion object {
        fun combine(images: List<BeeReceipt>): BeeReceipt? {
            require(images.size <= 9 && images.all { it.extra.isEmpty() })
            return images.firstOrNull()?.copy(extra = images.drop(1))
        }
    }
}

internal data class BeeRow(
    val kind: String, val amount: Long, val currency: String, val date: LocalDateTime,
    val id: String = beeId(), val baseAmount: Long = amount,
    val category: String = "", val account: String = "", val toAccount: String = "",
    val tags: List<String> = emptyList(), val note: String = "",
    val noStats: Boolean = false, val noBudget: Boolean = false,
    val toAmount: Long = if (kind == "transfer") amount else 0,
    val receipt: BeeReceipt? = null,
) {
    val day: LocalDate get() = date.toLocalDate()
    val transfer get() = kind == "transfer"
    val expense get() = kind == "expense"
    val title get() = if (transfer) "$account → $toAccount" else category.ifBlank { "未分类" }
    val signed get() = if (expense) -amount else amount
    val counted get() = !transfer && !noStats
    val budgeted get() = expense && !noBudget
}

internal fun BeeRow.usesHiddenWallet(accounts: Map<String, BeeWallet>) =
    accounts[account]?.hidden == true || accounts[toAccount]?.hidden == true

internal data class BeePeriodical(
    val template: BeeRow, val frequency: String, val next: LocalDate,
    val id: String = beeId(), val active: Boolean = true,
    val until: LocalDate? = null, val anchor: Int = next.dayOfMonth, val interval: Int = 1,
    val conflict: Boolean = false,
) {
    val label: String get() = if (interval == 1) frequency else "每 $interval ${frequency.last()}"
    fun following(): LocalDate = when (frequency) {
        "每天" -> next.plusDays(interval.toLong())
        "每周" -> next.plusWeeks(interval.toLong())
        "每月" -> YearMonth.from(next).plusMonths(interval.toLong()).let { it.atDay(minOf(anchor, it.lengthOfMonth())) }
        "每年" -> YearMonth.from(next).plusYears(interval.toLong()).let { it.atDay(minOf(anchor, it.lengthOfMonth())) }
        else -> error("无效周期")
    }
}

internal fun beeTemplates(): List<BeeCategory> = listOf(
    BeeCategory("餐饮", icon = 1, color = 1),
    BeeCategory("早餐", parent = "餐饮", icon = 1, color = 1),
    BeeCategory("午餐", parent = "餐饮", icon = 1, color = 1),
    BeeCategory("晚餐", parent = "餐饮", icon = 1, color = 1),
    BeeCategory("交通", icon = 2, color = 2),
    BeeCategory("购物", icon = 3, color = 3),
    BeeCategory("居住", icon = 4, color = 4),
    BeeCategory("房租", parent = "居住", icon = 4, color = 4),
    BeeCategory("医疗", icon = 5, color = 1),
    BeeCategory("订阅", icon = 6, color = 2),
    BeeCategory("设备", icon = 7, color = 3),
    BeeCategory("学习", icon = 0, color = 4),
    BeeCategory("娱乐", icon = 5, color = 5),
    BeeCategory("其他支出"),
    BeeCategory("工资", "income", icon = 3, color = 3),
    BeeCategory("奖金", "income", icon = 3, color = 4),
    BeeCategory("理财", "income", icon = 2, color = 2),
    BeeCategory("其他收入", "income"),
)

internal data class BeeBookData(
    val id: String = beeId(), val name: String = "日常账本", val currency: String = "CNY",
    val startDay: Int = 1, val budget: Long = 0,
    val entries: List<BeeRow> = emptyList(), val accounts: List<BeeWallet> = emptyList(),
    val categories: List<BeeCategory> = beeTemplates(), val tags: List<BeeLocalTag> = emptyList(),
    val schedules: List<BeePeriodical> = emptyList(), val cards: List<String> = beeCards,
    val icon: Int = 0, val color: Int = 0, val cover: String = "",
    val coverImage: BeeReceipt? = null, val summaryStyle: Int = 1,
) {
    fun toJson(): JSONObject = BeeLocalJson.encode(this, local = false)
    companion object {
        fun fromJson(json: JSONObject) = BeeLocalJson.decode(json).also { it.validate() }
    }

    /** Fill in new dictionary entries on import, never reinterpret an existing account's currency. */
    fun accept(rows: List<BeeRow>): BeeBookData {
        val wallets = accounts.associateBy { it.name }.toMutableMap()
        val groups = categories.associateBy { it.kind to it.name }.toMutableMap()
        val labels = tags.associateBy { it.name }.toMutableMap()
        rows.forEach { row ->
            if (row.account.isNotBlank() && row.account !in wallets) {
                val rate = if (row.currency == currency) "1" else
                    row.baseAmount.toBigDecimal().divide(row.amount.toBigDecimal(), 10, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString()
                wallets[row.account] = BeeWallet(row.account, row.currency, rate = rate)
            }
            if (row.transfer && row.toAccount !in wallets) {
                require(row.amount == row.toAmount)
                wallets[row.toAccount] = BeeWallet(row.toAccount, row.currency, rate = wallets.getValue(row.account).rate)
            }
            if (!row.transfer && row.category.isNotBlank()) {
                groups.getOrPut(row.kind to row.category) { BeeCategory(row.category, row.kind) }
            }
            row.tags.forEach { label -> labels.getOrPut(label) { BeeLocalTag(label) } }
        }
        return copy(entries = entries + rows, accounts = wallets.values.toList(),
            categories = groups.values.toList(), tags = labels.values.toList()).also { it.validate() }
    }

    fun period(day: LocalDate = LocalDate.now()): BeeDates =
        BeeDates.month(MonthWindow.current(day, startDay), startDay)

    fun balances(until: LocalDate? = null): Map<String, Long> {
        val result = accounts.associate { it.name to it.initial }.toMutableMap()
        entries.forEach { entry ->
            if (until != null && entry.day > until) return@forEach
            if (entry.account.isNotEmpty()) {
                val delta = if (entry.kind == "income") entry.amount else -entry.amount
                result[entry.account] = Math.addExact(result.getValue(entry.account), delta)
            }
            if (entry.transfer) result[entry.toAccount] = Math.addExact(result.getValue(entry.toAccount), entry.toAmount)
        }
        return result
    }

    fun totals(today: LocalDate = LocalDate.now()): BeeFigures {
        val range = period(today)
        val summary = entries.filter { it.day in range }.beeFigures()
        val balances = balances(today)
        val amounts = accounts.map { beeConverted(balances.getValue(it.name), it.rate) }
        return summary.copy(assets = amounts.filter { it > 0 }.sum(), debts = -amounts.filter { it < 0 }.sum())
    }
}

internal data class BeeLibrary(
    val books: List<BeeBookData> = listOf(BeeBookData()), val activeId: String = books.first().id,
    val hidden: Boolean = false, val revision: Long = 0,
    val defaultId: String = "", val reminder: String = "", val remindedOn: String = "",
    val budgetNotices: Boolean = false, val notified: Set<String> = emptySet(),
    val cardLead: Int = -1, val cardNotifiedOn: String = "",
) {
    val active: BeeBookData get() = books.single { it.id == activeId }
    fun replacing(book: BeeBookData): BeeLibrary {
        require(books.any { it.id == book.id })
        return copy(books = books.map { if (it.id == book.id) book else it })
    }

    fun validate() {
        require(revision in 0 until Long.MAX_VALUE && books.size in 1..64)
        require(books.map { it.id }.distinct().size == books.size && books.any { it.id == activeId })
        require(defaultId.isEmpty() || books.any { it.id == defaultId })
        require(books.map { it.name }.distinct().size == books.size)
        require(reminder.isEmpty() || reminder.matches(Regex("""(?:[01]\d|2[0-3]):[0-5]\d""")))
        require(remindedOn.isEmpty() || LocalDate.parse(remindedOn).year in 1900..2200)
        require(notified.size <= 64 && notified.all { it.length <= 128 })
        require(cardLead in -1..14 && (cardNotifiedOn.isEmpty() || LocalDate.parse(cardNotifiedOn).year in 1900..2200))
        books.forEach { it.validate() }
        require(books.sumOf { it.entries.size } <= BEE_ROWS_LIMIT)
        require(books.sumOf { book ->
            (book.coverImage?.data?.length ?: 0) + book.entries.sumOf { it.receipt?.encodedSize ?: 0L }
        } <= 8_000_000L)
    }
}

internal data class BeeFigures(
    val income: Long = 0, val expense: Long = 0, val spent: Long = 0,
    val assets: Long = 0, val debts: Long = 0,
) {
    val net: Long get() = assets - debts
}

internal fun List<BeeRow>.beeFigures() = BeeFigures(
    income = sumOf { if (it.counted && !it.expense) it.baseAmount else 0L },
    expense = sumOf { if (it.counted && it.expense) it.baseAmount else 0L },
    spent = sumOf { if (it.budgeted) it.baseAmount else 0L },
)

internal data class BeeDates(val from: LocalDate, val to: LocalDate) {
    init { require(from <= to) }
    operator fun contains(day: LocalDate) = day >= from && day <= to
    val length: Long get() = ChronoUnit.DAYS.between(from, to) + 1
    fun previous() = BeeDates(from.minusDays(length), from.minusDays(1))

    companion object {
        fun month(month: YearMonth, start: Int = 1): BeeDates {
            val first = month.atDay(start)
            return BeeDates(first, first.plusMonths(1).minusDays(1))
        }
        fun week(day: LocalDate): BeeDates {
            val monday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            return BeeDates(monday, monday.plusDays(6))
        }
    }
}

internal fun BeeBookData.validate() {
    fun clean(value: String, max: Int = 64) = value.isNotBlank() && value.length <= max &&
        value.trim() == value && value.none { it.isISOControl() }
    fun style(icon: Int, color: Int) = icon in 0..7 && color in 0..5
    fun validAmount(value: Long) = value in 1..BEE_MONEY_LIMIT
    require(clean(id, 128) && clean(name) && beeCurrency(currency) && startDay in 1..28)
    require(style(icon, color) && cover.length <= 80 && budget in 0..BEE_MONEY_LIMIT)
    coverImage?.let { require(it.extra.isEmpty() && it.mime == "image/jpeg" && it.data.length in 4..1_600_000) }
    require(summaryStyle in 0..2)
    require(cards.size == cards.distinct().size && cards.all { it in beeCards })
    require(entries.size <= BEE_ROWS_LIMIT && schedules.size <= 500 && accounts.size <= 512 &&
        categories.size <= 1_024 && tags.size <= 1_024)
    val wallets = accounts.associateBy { it.name }
    val groups = categories.associateBy { it.kind to it.name }
    val labels = tags.associateBy { it.name }
    require(wallets.size == accounts.size && groups.size == categories.size && labels.size == tags.size)
    require(accounts.count { it.defaultExpense } <= 1 && accounts.count { it.defaultIncome } <= 1)
    accounts.forEach {
        require(!it.hidden || (!it.defaultExpense && !it.defaultIncome))
        require(it.creditLimit in 0..BEE_MONEY_LIMIT && it.billingDay in 0..31 && it.paymentDueDay in 0..31)
        require(it.bank.isEmpty() || clean(it.bank))
        require(it.lastFour.isEmpty() || it.lastFour.matches(Regex("[0-9]{4}")))
        require(it.note.length <= 240 && it.note.none { ch -> ch.isISOControl() && ch != '\n' })
        require(clean(it.name) && beeCurrency(it.currency) && it.type in beeWalletTypes && style(it.icon, it.color))
        require(it.initial in -BEE_MONEY_LIMIT..BEE_MONEY_LIMIT && beeRate(it.rate) != null)
        require(it.currency != currency || it.rate.toBigDecimal().compareTo(BigDecimal.ONE) == 0)
    }
    categories.forEach {
        require(clean(it.name) && it.kind in listOf("expense", "income") && style(it.icon, it.color))
        require(it.budget in 0..BEE_MONEY_LIMIT && (it.kind == "expense" || it.budget == 0L))
        require(it.parent.isEmpty() || groups[it.kind to it.parent]?.parent == "")
    }
    tags.forEach { require(clean(it.name) && it.color in 0..5) }
    val currencies = (entries.map { it.currency } + schedules.map { it.template.currency }).toSet()
    require(currencies.size <= 256 && currencies.all(::beeCurrency))
    fun validateRow(row: BeeRow) {
        require(clean(row.id, 128) && row.date.year in 1900..2200 && row.note.length <= 1_024)
        require(row.kind == "expense" || row.kind == "income" || row.transfer)
        require(validAmount(row.amount) && validAmount(row.baseAmount))
        require(row.currency != currency || row.baseAmount == row.amount)
        require(row.account.isEmpty() || wallets[row.account]?.currency == row.currency)
        if (row.transfer) {
            require(row.account.isNotEmpty() && row.account != row.toAccount && row.category.isEmpty())
            val target = requireNotNull(wallets[row.toAccount])
            require(validAmount(row.toAmount) && (target.currency != row.currency || row.toAmount == row.amount))
        } else {
            require(row.toAccount.isEmpty() && row.toAmount == 0L)
            require(row.category.isEmpty() || (row.kind to row.category) in groups)
        }
        require(row.tags.size <= 32 && row.tags.distinct().size == row.tags.size && row.tags.all { it in labels })
        row.receipt?.let { receipt ->
            require(receipt.extra.size <= 8 && receipt.extra.all { it.extra.isEmpty() })
            require(receipt.images().all { it.mime == "image/jpeg" && it.data.length in 4..1_600_000 })
        }
    }
    val seen = mutableSetOf<String>()
    // Bound the sum of absolute movement so any interval or order of display is safe.
    val exposure = accounts.associate { it.name to kotlin.math.abs(it.initial) }.toMutableMap()
    entries.forEach { row ->
        validateRow(row)
        require(seen.add(row.id))
        if (row.account.isNotEmpty()) exposure[row.account] = Math.addExact(exposure.getValue(row.account), row.amount)
        if (row.transfer) exposure[row.toAccount] = Math.addExact(exposure.getValue(row.toAccount), row.toAmount)
    }
    val totalExposure = accounts.fold(BigDecimal.ZERO) { sum, wallet ->
        sum + wallet.rate.toBigDecimal().multiply(exposure.getValue(wallet.name).toBigDecimal())
    }
    require(totalExposure < BigDecimal.valueOf(Long.MAX_VALUE / 2))
    require(schedules.map { it.id }.distinct().size == schedules.size)
    schedules.forEach {
        // Retain every old local id and accept desktop ids of up to 100 UTF-8 bytes.
        // The auto- prefix, separator and civil date add 16 units (mirror limit 128).
        require(clean(it.id, 100) && (it.id.length <= 64 || it.id.toByteArray().size <= 100))
        require(it.frequency in beeFrequencies && it.next.year in 1900..2565 && it.anchor in 1..31)
        require(it.interval in 1..365)
        require(it.until == null || it.until.year in 1900..2200)
        require(!it.active || it.next.year <= 2200 && (it.until == null || it.until >= it.next))
        require(it.template.receipt == null)
        require(!it.active || !it.template.usesHiddenWallet(wallets))
        require(!it.active || !it.conflict)
        validateRow(it.template)
    }
}

/** Bound catch-up across the entire vault, including very old imported schedules. */
internal fun BeeLibrary.settleAll(now: LocalDateTime): BeeLibrary {
    var remaining = (BEE_ROWS_LIMIT - books.sumOf { it.entries.size }).coerceIn(0, 4_096)
    return copy(books = books.map { book ->
        val settled = book.settle(now, remaining)
        remaining -= settled.entries.size - book.entries.size
        settled
    })
}

// Use the scheduled civil date, even if daylight saving moves the posting time.
// An older desktop backup can have an unrelated serial number after restoration.
private fun BeeRow.occurrenceKey(): String? {
    if (id.startsWith("auto-")) return id
    if (!id.startsWith("plan-")) return null
    val serial = id.lastIndexOf('-')
    if (serial <= 5 || id.substring(serial + 1).toUIntOrNull() == null) return null
    return "auto-" + id.substring(5, serial) + "-" + day
}

private fun BeeRow.postedValue() = copy(
    id = "", receipt = null, date = date.withNano(0),
    noStats = transfer || noStats, noBudget = transfer || noBudget,
)

/** A missed run advances only in the same atomic update that persists all generated entries. */
internal fun BeeBookData.settle(now: LocalDateTime, available: Int = 4_096): BeeBookData {
    val capacity = minOf(available, BEE_ROWS_LIMIT - entries.size)
    if (schedules.none { it.active && it.next <= now.toLocalDate() }) return this
    val zone = ZoneId.systemDefault().rules
    val generated = mutableListOf<BeeRow>()
    val existing = hashMapOf<String, MutableList<BeeRow>>()
    val imports = hashMapOf<String, MutableList<BeeRow>>()
    for (row in entries) {
        val key = row.occurrenceKey()
        if (key != null) existing.getOrPut(key) { mutableListOf() }.add(row)
        else if (row.id.startsWith("I-")) beeImportKey(row.id)?.let {
            imports.getOrPut(it) { mutableListOf() }.add(row)
        }
    }
    val rules = schedules.map { source ->
        var rule = source
        var count = 0
        while (rule.active && count++ < 366) {
            val scheduled = rule.next.atTime(rule.template.date.toLocalTime())
            val at = zone.getTransition(scheduled)?.takeIf { it.isGap }?.dateTimeAfter ?: scheduled
            if (at > now) break
            val row = rule.template.copy(
                date = at,
                id = "auto-" + rule.id + "-" + rule.next,
            )
            val saved = existing[row.id]
            val imported = if (imports.isEmpty()) null else imports[beeDigest("litz|" + row.id).take(32)]
            val matches = (saved?.size ?: 0) + (imported?.size ?: 0)
            if (matches == 0) {
                if (generated.size >= capacity) break
                generated.add(row)
            } else {
                val prior = saved?.singleOrNull() ?: imported?.singleOrNull()
                if (matches != 1 || prior?.postedValue() != row.postedValue()) {
                    // Keep the cursor on the disputed day, leaving the original and its photos alone.
                    rule = rule.copy(active = false, conflict = true)
                    break
                }
            }
            val next = rule.following()
            val end = rule.until
            rule = rule.copy(next = next, active = next.year <= 2200 && (end == null || next <= end))
        }
        rule
    }
    return if (rules == schedules) this else copy(entries = entries + generated, schedules = rules)
}

internal fun BeeBookData.mapRows(transform: (BeeRow) -> BeeRow) = copy(
    entries = entries.map(transform),
    schedules = schedules.map { it.copy(template = transform(it.template)) },
)
