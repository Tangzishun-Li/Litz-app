package site.litzs.pulse.beecount

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.util.zip.ZipInputStream

internal const val BEE_FILE_MAX = 16 * 1024 * 1024
private const val MAX_INFLATED = 48 * 1024 * 1024
private const val MAX_CELLS = 600_000
private val groupedMoney = Regex("""[0-9]{1,3}(,[0-9]{3})+(\.[0-9]{1,4})?""")

internal fun InputStream.beeRead(max: Int = BEE_FILE_MAX): ByteArray {
    val buffer = ByteArray(16384)
    val out = ByteArrayOutputStream()
    while (true) {
        val read = read(buffer)
        if (read == -1) break
        require(read > 0 && read <= max - out.size())
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

// No formulas, macros, external relationships or embedded documents are evaluated.
private fun workbook(bytes: ByteArray): List<List<String>> {
    var budget = MAX_INFLATED
    val parts = mutableMapOf<String, ByteArray>()
    ZipInputStream(bytes.inputStream()).use { zip ->
        var count = 0
        while (true) {
            val entry = zip.nextEntry ?: break
            require(++count <= 512)
            val buffer = zip.beeRead(budget)
            budget -= buffer.size
            if (entry.name in setOf("xl/sharedStrings.xml", "xl/worksheets/sheet1.xml", "xl/workbook.xml")) {
                require(parts.put(entry.name, buffer) == null)
            }
        }
    }
    fun xml(path: String, event: (XmlPullParser, Int) -> Unit) {
        val block = parts[path] ?: return
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(block.inputStream(), "UTF-8")
        while (true) {
            val type = parser.nextToken()
            if (type == XmlPullParser.END_DOCUMENT) break
            require(type != XmlPullParser.DOCDECL && parser.depth <= 64)
            event(parser, type)
        }
    }
    xml("xl/workbook.xml") { p, event ->
        if (event == XmlPullParser.START_TAG && p.name == "workbookPr") {
            require(p.getAttributeValue(null, "date1904") !in setOf("true", "1"))
        }
    }
    val shared = ArrayList<String>()
    val text = StringBuilder()
    var capture = false
    fun collect(p: XmlPullParser, event: Int) {
        if (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT || event == XmlPullParser.ENTITY_REF) {
            if (capture) {
                text.append(requireNotNull(p.text))
                require(text.length <= 8192)
            }
        }
    }
    xml("xl/sharedStrings.xml") { p, event ->
        when (event) {
            XmlPullParser.START_TAG -> when (p.name) {
                "si" -> text.clear()
                "t" -> capture = true
            }
            XmlPullParser.END_TAG -> when (p.name) {
                "t" -> capture = false
                "si" -> { require(shared.size < MAX_CELLS); shared.add(text.toString()) }
            }
            else -> collect(p, event)
        }
    }
    val rows = ArrayList<List<String>>()
    var row = ArrayList<String>()
    var type = ""
    var cells = 0
    var col = 0
    xml("xl/worksheets/sheet1.xml") { p, event ->
        when (event) {
            XmlPullParser.START_TAG -> when (p.name) {
                "row" -> row = ArrayList()
                "c" -> {
                    val ref = p.getAttributeValue(null, "r").orEmpty().takeWhile { it in 'A'..'Z' }
                    require(ref.length <= 2)
                    col = if (ref.isEmpty()) row.size else ref.fold(0) { n, c -> n * 26 + (c - 'A') + 1 } - 1
                    require(col in row.size..127)
                    type = p.getAttributeValue(null, "t").orEmpty()
                    text.clear()
                }
                "v", "t" -> capture = true
                "f" -> error("请先将公式转为数值")
            }
            XmlPullParser.END_TAG -> when (p.name) {
                "v", "t" -> capture = false
                "c" -> {
                    while (row.size < col) row.add("")
                    row.add(if (type == "s") shared[text.toString().toInt()] else text.toString())
                }
                "row" -> {
                    cells += row.size
                    require(rows.size < 50000 && cells <= MAX_CELLS)
                    if (row.isNotEmpty()) rows.add(row)
                }
            }
            else -> collect(p, event)
        }
    }
    return rows
}

private fun delimited(bytes: ByteArray, portable: Boolean = false): List<List<String>> {
    fun decode(cs: Charset) = cs.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    val text = runCatching { decode(Charsets.UTF_8) }.getOrElse {
        require(!portable)
        decode(Charset.forName("GB18030"))
    }
        .removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    val delimiter = if (portable || beeOriginalHead(text.substringBefore('\n').split(',').map { it.trim('"') })) ',' else listOf(',', '\t', ';').maxByOrNull { ch ->
        text.lineSequence().take(70).maxOfOrNull { s -> s.count { it == ch } } ?: 0
    } ?: ','
    val out = ArrayList<List<String>>()
    var row = ArrayList<String>()
    var quoted = false
    var cells = 0
    val field = StringBuilder()
    var i = 0
    while (i <= text.length) {
        val ch = text.getOrNull(i++) ?: '\n'
        when {
            quoted && ch == '"' && text.getOrNull(i) == '"' -> { field.append('"'); i++ }
            ch == '"' && (quoted || field.isEmpty()) -> quoted = !quoted
            !quoted && (ch == delimiter || ch == '\n') -> {
                require(row.size < 128 && ++cells <= MAX_CELLS)
                row.add(field.toString().trim())
                field.clear()
                if (ch == '\n') {
                    if (row.any { it.isNotBlank() }) out.add(row)
                    require(out.size <= 50000)
                    row = ArrayList()
                }
            }
            else -> { require(field.length < 8192 && ch != '\u0000'); field.append(ch) }
        }
    }
    require(!quoted)
    return out
}

internal val billFields = listOf("交易时间", "收支", "金额", "币种", "分类", "账户", "转入账户", "标签", "备注",
    "不计入统计", "不计入预算", "交易单号", "本位币金额", "转入金额", "本位币", "转入币种", "交易状态", "交易对方", "商品",
    "二级分类", "转出账户", "附件")
private val aliases = listOf(
    listOf("时间", "日期", "账单时间", "交易日期", "创建时间", "date", "time", "happened_at"),
    listOf("收/支", "收入/支出", "类型", "方向", "type", "tx_type"),
    listOf("金额(元)", "交易金额", "amount"),
    listOf("currency"), listOf("交易分类", "交易类型", "category"),
    listOf("支付方式", "收/付款方式", "付款方式", "account"),
    listOf("to_account", "toaccount"), listOf("tags"), listOf("说明", "note"),
    listOf("exclude_from_stats"), listOf("exclude_from_budget"), listOf("交易订单号", "订单号", "流水号", "id"),
    listOf("base_amount"), listOf("to_amount"), listOf("base_currency"), listOf("to_currency"),
    listOf("当前状态", "状态"), listOf("对方"), listOf("商品说明", "商品名称"),
    listOf("子分类", "subcategory"), listOf("fromaccount", "from_account"), listOf("attachments"),
)
private val beeOriginalHeaders = listOf(
    "类型,分类,二级分类,金额,币种,账户,转出账户,转入账户,备注,时间,标签,附件",
    "類型,分類,二級分類,金額,幣種,帳戶,轉出帳戶,轉入帳戶,備註,時間,標籤,附件",
    "Type,Category,Subcategory,Amount,Currency,Account,From Account,To Account,Note,Time,Tags,Attachments",
    "유형,카테고리,하위 카테고리,금액,Currency,계정,출금 계정,입금 계정,메모,시간,태그,첨부파일",
    "Тип,Категория,Подкатегория,Сумма,Валюта,Счёт,Счёт списания,Счёт зачисления,Заметка,Время,Теги,Вложения",
).map { it.split(',') }
private fun beeOriginalHead(header: List<String>) = header.size == 12 && header in beeOriginalHeaders
private fun fieldKey(s: String) = s.trim().replace("（", "(").replace("）", ")").replace(" ", "").lowercase()
internal data class BeeTable(val header: List<String>, val records: List<List<String>>, val columns: List<Int>, val offset: Int)

internal fun beeTable(bytes: ByteArray, portable: Boolean = false): BeeTable {
    val rows = if (!portable && bytes.size > 2 && bytes[0] == 80.toByte() && bytes[1] == 75.toByte()) workbook(bytes)
        else delimited(bytes, portable)
    if (rows.isNotEmpty() && beeOriginalHead(rows.first())) {
        return BeeTable(rows.first(), rows.drop(1), listOf(9, 0, 3, 4, 1, 5, 7, 10, 8,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2, 6, 11), 2)
    }
    require(!portable)
    val options = rows.take(100).mapIndexed { i, row ->
        val keys = row.map(::fieldKey)
        val cols = billFields.mapIndexed { n, name ->
            (listOf(name) + aliases[n]).firstNotNullOfOrNull { key -> keys.indexOf(key).takeIf { it >= 0 } } ?: -1
        }
        i to cols
    }
    val (offset, columns) = requireNotNull(options.maxByOrNull { (_, cols) -> cols.count { it >= 0 } })
    require(rows.size > offset + 1 && rows[offset].size > 1)
    return BeeTable(rows[offset], rows.drop(offset + 1), columns, offset + 2)
}

private val billFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", java.util.Locale.ROOT)
private val readFormat = DateTimeFormatterBuilder().appendPattern("uuuu-M-d[ H:m[:s]]")
    .toFormatter(java.util.Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
internal fun billDate(text: String): LocalDateTime {
    if (text.matches(Regex("[0-9]{4,5}(\\.[0-9]+)?"))) {
        val seconds = text.toBigDecimal().multiply(BigDecimal(86400)).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
        return LocalDate.of(1899, 12, 30).atStartOfDay().plusSeconds(seconds)
    }
    val normalized = text.replace('/', '-').replace('T', ' ').substringBefore('.').trim()
    return if (' ' in normalized) LocalDateTime.parse(normalized, readFormat)
        else LocalDate.parse(normalized, readFormat).atStartOfDay()
}

private fun quoted(value: String): String {
    val safe = if (value.trimStart().firstOrNull()?.let { it in "=+-@'" } == true) "'$value" else value
    return "\"" + safe.replace("\"", "\"\"") + "\""
}
internal fun beeCsv(book: BeeBookData, original: Boolean = false): ByteArray = buildString {
    append('\uFEFF')
    append((if (original) beeOriginalHeaders.first() else billFields.take(16)).joinToString(",")).append("\r\n")
    val accounts = book.accounts.associate { it.name to it.currency }
    val categories = book.categories.associateBy { it.kind to it.name }
    book.entries.forEach { row ->
        val kind = if (row.transfer) "转账" else if (row.expense) "支出" else "收入"
        val tags = row.tags.joinToString("|") { it.replace("%", "%25").replace("|", "%7C") }
        val fields = if (original) {
            val parent = categories[row.kind to row.category]?.parent.orEmpty()
            listOf(kind, parent.ifEmpty { row.category }, if (parent.isEmpty()) "" else row.category,
                beePlain(row.amount), row.currency, if (row.transfer) "" else row.account,
                if (row.transfer) row.account else "", row.toAccount, row.note,
                row.date.format(billFormat), row.tags.joinToString(","), "")
        } else listOf(row.date.format(billFormat), kind, beePlain(row.amount), row.currency, row.category,
            row.account, row.toAccount, tags, row.note, if (row.noStats) "1" else "0",
            if (row.noBudget) "1" else "0", row.id, beePlain(row.baseAmount),
            if (row.transfer) beePlain(row.toAmount) else "", book.currency, accounts[row.toAccount].orEmpty())
        append(fields.joinToString(",") { quoted(it) }).append("\r\n")
        require(length <= BEE_FILE_MAX)
    }
}.toByteArray().also { require(it.size <= BEE_FILE_MAX) }

internal fun beeDigest(value: String): String {
    val digits = "0123456789abcdef"
    return buildString {
        for (b in MessageDigest.getInstance("SHA-256").digest(value.toByteArray())) {
            append(digits[(b.toInt() ushr 4) and 15])
            append(digits[b.toInt() and 15])
        }
    }
}

private fun BeeRow.fingerprint() = beeDigest(copy(id = "").toString()).take(24)
private fun BeeRow.contentKey() = listOf(date.withNano(0), kind, amount, currency, category, account, toAccount, toAmount, note)
private val batchPattern = Regex("I-([a-f0-9]{32})-([a-f0-9]{24})-([a-f0-9]{24})")
internal fun beeImportKey(id: String): String? = batchPattern.matchEntire(id)?.groupValues?.get(1)

// Both platforms use the same second-resolution civil time and decimal integer fields.
// Length-prefix text to keep a literal separator in the note or account unambiguous.
private fun BeeRow.noOrderKey(): String {
    val parts = listOf(date.withNano(0).format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME),
        kind, amount.toString(), currency, category, account, toAccount, toAmount.toString(), note)
    return beeDigest(parts.joinToString("") { "${it.toByteArray().size}:$it" }).take(32)
}

internal fun BeeBookData.importGroups() = entries.mapNotNull { row ->
    val parts = batchPattern.matchEntire(row.id)?.groupValues ?: return@mapNotNull null
    if (parts[3] == row.fingerprint()) parts[2] to row.id else null
}.groupBy({ it.first }, { it.second })

internal data class BeeBatch(
    val rows: List<BeeRow>, val duplicates: Int, val ignored: Int, val errors: List<Int>, val invalid: Int,
    val categories: List<BeeCategory>, val attachments: Map<String, List<String>>,
) {
    fun accept(book: BeeBookData) = book.copy(categories = book.categories + categories).accept(rows)
}

internal fun BeeTable.plan(book: BeeBookData, ratesOverride: Map<String, String> = emptyMap(),
                           received: Map<Int, Long> = emptyMap(), fromZip: Boolean = false): BeeBatch {
    require(columns.take(3).all { it >= 0 } && columns.filter { it >= 0 }.distinct().size == columns.count { it >= 0 })
    val original = beeOriginalHead(header)
    val source = if (original) "beecount" else if (header.contains("本位币金额")) "litz" else if (header.any { it.trim() == "当前状态" }) "wechat" else "bill"
    val batch = beeId().replace("-", "").take(24)
    val old = book.entries.map { it.contentKey() }.toHashSet()
    val known = book.entries.map { it.id }.toHashSet()
    val existing = known.mapNotNull { batchPattern.matchEntire(it)?.groupValues?.get(1) }.toMutableSet()
    val result = mutableListOf<BeeRow>()
    val failed = mutableListOf<Int>()
    var duplicates = 0
    var ignored = 0
    var invalid = 0
    val wallets = book.accounts.associateBy { it.name }
    val rates = book.accounts.groupBy { it.currency }.mapValues { (_, items) ->
        items.map { it.rate.toBigDecimal().stripTrailingZeros().toPlainString() }.distinct().singleOrNull()
    }
    val assigned = wallets.mapValues { it.value.currency }.toMutableMap()
    val parents = book.categories.associate { (it.kind to it.name) to it.parent }.toMutableMap()
    val categories = mutableListOf<BeeCategory>()
    val attachments = mutableMapOf<String, List<String>>()
    val occurrences = mutableMapOf<String, Int>()
    records.forEachIndexed { index, data ->
        fun get(i: Int): String {
            val raw = data.getOrNull(columns[i])?.trim().orEmpty()
            return when {
                source == "litz" -> raw.removePrefix("'")
                original -> raw
                else -> raw.takeUnless { it == "/" }.orEmpty()
            }
        }
        fun flag(i: Int) = when (get(i).lowercase()) {
            "", "0", "false", "否" -> false
            "1", "true", "是" -> true
            else -> error("标记无效")
        }
        val direction = get(1)
        if (!original && (direction in listOf("不计收支", "不计入收支", "中性交易", "其他", "不计收支项") ||
            listOf("失败", "关闭", "已撤销", "已取消", "待付款").any { get(16).contains(it) })) {
            ignored++
            return@forEachIndexed
        }
        try {
            if (original) require(data.size == 12)
            val kind = when (direction.lowercase()) {
                "支出", "expense", "付款", "出", "지출", "расход" -> "expense"
                "收入", "income", "收款", "入", "수입", "доход" -> "income"
                "转账", "轉帳", "transfer", "이체", "перевод" -> "transfer"
                else -> error("未知收支")
            }
            val transfer = kind == "transfer"
            val currency = get(3).uppercase().ifEmpty { if (source == "wechat" || get(2).contains("¥") ||
                get(2).contains("￥") || header.any { "元" in it }) "CNY" else book.currency }
            require(beeCurrency(currency))
            val rawMoney = get(2).removePrefix("¥").removePrefix("￥").trim()
            require(',' !in rawMoney || rawMoney.matches(groupedMoney))
            val amount = requireNotNull(beeUnits(rawMoney.replace(",", "")))
            require(amount > 0)
            val account = if (transfer) get(20).ifEmpty { get(5) } else get(5)
            val dest = get(6)
            val base = when {
                currency == book.currency -> amount
                get(14) == book.currency && get(12).isNotEmpty() -> requireNotNull(beeUnits(get(12)))
                else -> beeConverted(amount, requireNotNull(ratesOverride[currency] ?: wallets[account]?.rate ?: rates[currency]))
            }
            require(base in 1..BEE_MONEY_LIMIT)
            require(account !in assigned || assigned[account] == currency)
            val actual = received[index + offset]
            val to = if (!transfer) 0L else actual ?: if (get(13).isBlank()) amount else requireNotNull(beeUnits(get(13)))
            if (transfer) {
                require(dest.isNotBlank() && account.isNotBlank() && dest != account)
                val target = assigned[dest] ?: currency
                require(get(15).isBlank() || target == get(15).uppercase())
                require(target == currency || actual != null || (get(13).isNotBlank() && get(15).isNotBlank()))
                require(to in 1..BEE_MONEY_LIMIT && (currency != target || to == amount))
            } else require(dest.isBlank())
            val parent = if (!transfer && get(19).isNotEmpty()) get(4) else ""
            val row = BeeRow(kind, amount, currency, billDate(get(0)), baseAmount = base,
                category = if (transfer) "" else get(19).ifEmpty { get(4) }.ifBlank { if (kind == "expense") "其他支出" else "其他收入" },
                account = account, toAccount = dest, toAmount = to,
                tags = get(7).split(if (original) ',' else '|').map { if (source == "litz") it.replace("%7C", "|").replace("%25", "%") else it.trim() }
                    .filter(String::isNotBlank).distinct(),
                note = listOf(get(17), get(18), get(8)).filter(String::isNotBlank).distinct().joinToString(" · "),
                noStats = transfer || flag(9), noBudget = transfer || flag(10))
            require(row.date.year in 1900..2200 && row.note.length <= 1024 && row.tags.size <= 32)
            require((row.tags + listOf(row.account, row.toAccount, row.category, parent)).all { it.length <= 64 && it.none(Char::isISOControl) })
            if (parent.isNotEmpty()) {
                require(parent != row.category && parents[kind to parent].isNullOrEmpty())
                require(parents[kind to row.category]?.let { it == parent } != false)
            }
            val origin = get(11)
            val key = when {
                original && origin.isEmpty() -> {
                    val identity = beeDigest(data.joinToString("") { it.toByteArray().size.toString() + ":" + it })
                    val rank = occurrences.getOrDefault(identity, 0)
                    occurrences[identity] = rank + 1
                    beeDigest("beecount|$identity|$rank").take(32)
                }
                origin.isEmpty() -> row.noOrderKey()
                source == "litz" -> beeImportKey(origin) ?: beeDigest("litz|$origin").take(32)
                else -> beeDigest("$source|$origin").take(32)
            }
            if (origin in known || key in existing || row.contentKey() in old) duplicates++ else {
                existing.add(key)
                if (account.isNotBlank()) assigned[account] = currency
                if (transfer) assigned.putIfAbsent(dest, currency)
                if (parent.isNotEmpty()) {
                    if (parents.putIfAbsent(kind to parent, "") == null) categories.add(BeeCategory(parent, kind))
                    if (parents.putIfAbsent(kind to row.category, parent) == null) categories.add(BeeCategory(row.category, kind, parent))
                }
                val id = if (fromZip) "B-" + beeDigest(book.id + "|" + key) else "I-$key-$batch-" + row.fingerprint()
                if (get(21).isNotBlank()) attachments[id] = get(21).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                result.add(row.copy(id = id))
            }
        } catch (_: Exception) {
            invalid++
            if (failed.size < 8) failed.add(index + offset)
        }
    }
    return BeeBatch(result, duplicates, ignored, failed, invalid, categories, attachments)
}
