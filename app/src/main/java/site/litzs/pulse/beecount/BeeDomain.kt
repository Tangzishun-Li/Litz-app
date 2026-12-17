package site.litzs.pulse.beecount

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.Locale
import java.util.UUID

/** Only fixed, local explanations are safe for presentation. Never expose remote messages. */
internal enum class BeeProblem(val messageText: String) {
    ADDRESS("请填写最终 HTTPS 服务地址或完整的 LITZBEE1 连接串。"),
    WEBSITE("请填写独立的 HTTPS 网页地址，不带令牌、账号、参数或跳转片段。"),
    PRIVATE_FORMAT("私有连接串格式有误。请核对地址、端口 47127 和 64 位小写证书指纹。"),
    TOKEN("请填写蜜蜂记账生成的 MCP 令牌，检查前后是否混入空格。"),
    AUTH("认证未通过。请核对访问网关和蜜蜂记账的令牌。"),
    DENIED("没有相应权限。请检查访问网关、令牌授权和账本成员角色。"),
    ACCESS("Cloudflare Access 要求网页登录。已停止跳转，未将令牌转发到登录页。网页会话仅供原版使用。"),
    REDIRECT("服务要求跳转，已拒绝转发令牌。请使用可直接接受 MCP 请求的最终 HTTPS 地址。"),
    WEB_PAGE("接口返回网页，可能需要网关登录。请核对 MCP 端点，网页登录只对原版有效。"),
    CERTIFICATE("无法验证服务证书。请检查地址、证书有效期和设备时间。私有直连还需核对 IP 和叶证书指纹。"),
    RATE("服务器正在限流，请稍后手动刷新。"),
    NETWORK("暂时无法连接服务。请检查网络、地址和证书。"),
    RESPONSE("服务返回的内容不完整或版本不兼容，请核对 BeeCount Cloud 设置。"),
    TOO_LARGE("响应过大，请缩小查询范围或在原版查看。"),
    CHANGED("账本、账期或流水已变化，请重新查询。"),
    STORAGE("无法安全读写本机连接，请检查设备密钥和剩余空间。"),
    LOCKED("有一笔交易等待核对，请先检查原版流水。"),
    UNKNOWN("未能确认是否已入账。请先核对流水，不要再次提交。"),
    STOPPED("模块已关闭或连接已变更。"),
}

internal class BeeFailure(val problem: BeeProblem) : Exception(problem.name)

internal fun beeCheck(ok: Boolean, reason: BeeProblem = BeeProblem.RESPONSE) {
    if (!ok) throw BeeFailure(reason)
}

internal data class Ledger(
    val id: String, val name: String, val currency: String, val startDay: Int, val shared: Boolean,
)

internal data class Category(
    val id: String, val name: String, val kind: String, val parent: String = "",
) {
    val label: String get() = if (parent.isBlank()) name else "$parent / $name"
}

internal data class Account(val id: String, val name: String, val currency: String)
internal data class BeeTag(val id: String, val name: String)

internal data class Books(
    val ledgers: List<Ledger>,
    val selected: String?,
    val role: String,
    val scopes: Set<String>,
    val zone: ZoneId,
    val categories: List<Category>,
    val accounts: List<Account>,
    val tags: List<BeeTag>,
) {
    val current get() = ledgers.singleOrNull { it.id == selected }
    // create_transaction accepts tag names. Avoid a name that cannot identify a single tag.
    val selectableTags: List<BeeTag> by lazy {
        val counts = tags.groupingBy { it.name.trim().lowercase(Locale.ROOT) }.eachCount()
        tags.filter {
            it.name.isNotBlank() && it.name.trim() == it.name && ',' !in it.name &&
                counts[it.name.lowercase(Locale.ROOT)] == 1
        }
    }
    val canWrite get() = current != null && role in setOf("owner", "editor") &&
        "mcp:write" in scopes && "mcp:read" in scopes
}

internal data class MonthWindow(
    val month: YearMonth, val start: LocalDate, val end: LocalDate, val offset: ZoneOffset,
) {
    val startInstant: Instant get() = start.atStartOfDay().toInstant(offset)
    val endExclusive: Instant get() = end.plusDays(1).atStartOfDay().toInstant(offset)
    val from: String get() = start.atStartOfDay().atOffset(offset).toString()
    val until: String get() = end.plusDays(1).atStartOfDay().atOffset(offset).toString()
    val caption: String get() = "${start.monthValue} 月 ${start.dayOfMonth} 日 至 ${end.monthValue} 月 ${end.dayOfMonth} 日"

    companion object {
        fun current(date: LocalDate, day: Int): YearMonth =
            YearMonth.from(date).let { if (date.dayOfMonth < day) it.minusMonths(1) else it }

        fun of(month: YearMonth, day: Int, zone: ZoneId): MonthWindow {
            beeCheck(day in 1..28)
            val start = month.atDay(day)
            // Cloud analytics accepts one fixed offset for the entire reporting period.
            val offset = start.atStartOfDay(zone).offset
            return MonthWindow(month, start, start.plusMonths(1).minusDays(1), offset)
        }
    }
}

internal data class Bucket(val label: String, val income: BigDecimal, val expense: BigDecimal)
internal data class Rank(val name: String, val amount: BigDecimal)
internal data class Summary(
    val income: BigDecimal, val expense: BigDecimal, val balance: BigDecimal,
    val count: Int, val ranks: List<Rank>, val series: List<Bucket>,
)
internal data class Balance(
    val id: String, val name: String, val currency: String, val amount: BigDecimal,
    val income: BigDecimal, val expense: BigDecimal, val hidden: Boolean,
)
internal data class Budget(
    val name: String, val period: String, val amount: BigDecimal,
    val spent: BigDecimal, val enabled: Boolean,
)
internal enum class EntryType(val code: String, val title: String) {
    ALL("", "全部"), EXPENSE("expense", "支出"), INCOME("income", "收入"), TRANSFER("transfer", "转账");
}

internal data class Entry(
    val id: String, val kind: EntryType, val amount: BigDecimal, val currency: String,
    val native: BigDecimal?, val time: Instant, val category: String,
    val account: String, val note: String, val tags: String,
    val noStats: Boolean, val noBudget: Boolean,
) {
    fun rentReason(): String? {
        if (kind != EntryType.EXPENSE && kind != EntryType.INCOME) return null
        for ((label, field) in listOf("分类" to category, "标签" to tags, "备注" to note)) {
            val phrase = rentTerms.firstOrNull { field.contains(it, ignoreCase = true) }
            if (phrase != null) return "$label · $phrase"
        }
        return null
    }
}

internal val rentTerms = listOf("房租", "租金", "租房", "房屋租赁", "铺租", "租赁费")

internal data class Filter(
    val text: String = "",
    val kind: EntryType = EntryType.ALL,
    val rent: Boolean = false,
    val accountId: String? = null,
    val categoryId: String? = null,
    val tagId: String? = null,
    val minimum: String = "",
    val maximum: String = "",
) {
    private fun bound(raw: String): BigDecimal? = raw.trim().takeIf {
        Regex("""[0-9]{1,10}(?:\.[0-9]{1,4})?""").matches(it)
    }?.toBigDecimalOrNull()

    val min get() = bound(minimum)
    val max get() = bound(maximum)
    val validRange: Boolean get() {
        val low = min
        val high = max
        return (minimum.isBlank() || low != null) && (maximum.isBlank() || high != null) &&
            (low == null || high == null || low <= high)
    }
}

internal data class Page(
    val revision: Long, val total: Int, val entries: List<Entry>, val cursor: String?,
) {
    fun append(next: Page): Page {
        beeCheck(revision == next.revision && total == next.total &&
            cursor != null && cursor != next.cursor, BeeProblem.CHANGED)
        val combined = entries + next.entries
        beeCheck(combined.size <= total && combined.distinctBy { it.id }.size == combined.size &&
            ((next.cursor == null) == (combined.size == total)), BeeProblem.CHANGED)
        return copy(entries = combined, cursor = next.cursor)
    }
}

internal fun scaleFor(currency: String): Int = runCatching {
    Currency.getInstance(currency).defaultFractionDigits.takeIf { it in 0..4 } ?: 2
}.getOrDefault(2)

internal fun money(value: BigDecimal, currency: String): String {
    val number = value.setScale(scaleFor(currency), RoundingMode.HALF_UP).toPlainString()
    return if (currency == "CNY") "¥$number" else "$currency $number"
}

internal fun parseAmount(text: String, currency: String): BigDecimal? {
    val value = text.trim()
    if (!Regex("""[0-9]{1,10}(?:\.[0-9]{1,4})?""").matches(value)) return null
    return value.toBigDecimalOrNull()?.takeIf {
        it.signum() > 0 && it.scale() <= scaleFor(currency) &&
            BigDecimal.valueOf(it.toDouble()).compareTo(it) == 0
    }
}

internal data class Draft(
    val type: EntryType,
    val amount: String,
    val categoryId: String?,
    val accountId: String?,
    val at: LocalDateTime,
    val note: String = "",
    val excluded: Boolean = false,
    val outsideBudget: Boolean = false,
    val tagId: String? = null,
)

internal data class Preview(
    val ledger: Ledger, val category: Category, val account: Account?,
    val draft: Draft, val amount: BigDecimal, val zone: ZoneId,
    val instant: Instant, val key: String, val tag: BeeTag?,
) {
    fun stillValid(books: Books): Boolean =
        books.canWrite && ledger == books.current && category in books.categories &&
            (account == null || account in books.accounts) &&
            (tag == null || tag in books.selectableTags) && zone == books.zone

    companion object {
        fun make(books: Books, draft: Draft): Preview? {
            val ledger = books.current ?: return null
            if (!books.canWrite || draft.type !in listOf(EntryType.EXPENSE, EntryType.INCOME)) return null
            val category = books.categories.singleOrNull {
                it.id == draft.categoryId && it.kind == draft.type.code
            } ?: return null
            val account = draft.accountId?.let { id ->
                books.accounts.singleOrNull { it.id == id && it.currency == ledger.currency } ?: return null
            }
            val tag = draft.tagId?.let { id -> books.selectableTags.singleOrNull { it.id == id } ?: return null }
            val amount = parseAmount(draft.amount, ledger.currency) ?: return null
            val at = draft.at.withSecond(0).withNano(0)
            val offset = books.zone.rules.getValidOffsets(at).singleOrNull() ?: return null
            if (draft.note.length > 300) return null
            return Preview(ledger, category, account, draft.copy(at = at, note = draft.note.trim()),
                amount, books.zone, at.toInstant(offset), UUID.randomUUID().toString(), tag)
        }
    }
}

internal val beeTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
