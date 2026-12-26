package site.litzs.pulse.beecount

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.time.YearMonth
import java.util.zip.ZipInputStream

// Only the fixed-path journals and the JSON-scalar subset of the portable exporter.
private const val MIB = 1024 * 1024
private const val BAD = "请选择原版蜜蜂记账「导出全部数据」生成的 ZIP，勿手工修改目录或配置。"
private const val BAD_YAML = "无法识别配置。请选择 BeeCount 导出的 UTF-8 YAML 或 YML 文件，或改用完整导出 ZIP。"
private const val EMPTY_YAML = "配置中没有可迁入的本机资料。请在原版勾选账本、账户、分类、标签、预算或周期，并一同导出关联账本。"
private const val YAML_LIMIT = "配置文件最多 4 MiB、64 个账本和 1 万条配置，请在原版分批导出。"
private const val LARGE = "文件超过迁移上限。请在原版分账本导出 CSV，分别导入。"
internal class BeeMigrationIssue(val hint: String) : Exception()
private fun checkImport(ok: Boolean, message: String = BAD) {
    if (!ok) throw BeeMigrationIssue(message)
}
internal class BeeConfigItem : LinkedHashMap<String, String>() {
    val labels = mutableListOf<String>()
    fun name(key: String = "name") = get(key).orEmpty().trim()
    fun unit() = name("currency").uppercase().ifEmpty { "CNY" }.also { checkImport(beeCurrency(it), "备份中存在不支持的币种。") }
}
private typealias Config = Map<String, List<BeeConfigItem>>
private val itemGroups = setOf("accounts", "ledgers", "tags", "categories", "recurring_transactions", "budgets")
private val itemKeys = setOf(
    "name", "currency", "type", "created_at", "initial_balance", "bank_name", "credit_limit", "billing_day",
    "payment_due_day", "card_last_four", "note", "kind", "parent_name", "level", "sort_order", "ledger_name",
    "category_name", "account_name", "to_account_name", "amount", "frequency", "interval", "start_date", "end_date",
    "day_of_month", "day_of_week", "month_of_year", "currency_code", "start_day",
)
private val numeric = Regex("""-?[0-9]{1,18}(?:\.[0-9]{1,20})?""")
private fun scalar(raw: String): String {
    if (raw.startsWith('"')) {
        val reader = JSONTokener(raw.substring(1))
        return reader.nextString('"').also { checkImport(reader.nextClean() == '\u0000') }
    }
    checkImport(raw.matches(numeric))
    return raw
}
// The settings exporter writes the first key after the dash and encodes
// tag_names as a flat JSON string array. Do not instantiate arbitrary YAML.
private fun inlineTags(raw: String): List<String> {
    val reader = JSONTokener(raw)
    checkImport(reader.nextClean() == '[')
    val labels = mutableListOf<String>()
    var next = reader.nextClean()
    if (next != ']') while (true) {
        checkImport(next == '"' && labels.size < 32)
        labels.add(reader.nextString('"'))
        next = reader.nextClean()
        if (next == ']') break
        checkImport(next == ',')
        next = reader.nextClean()
    }
    checkImport(reader.nextClean() == '\u0000')
    return labels
}

private fun parseConfig(bytes: ByteArray, standalone: Boolean = false): Config {
    val content = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    var section = ""
    var current: BeeConfigItem? = null
    var nested = false
    var compact = false
    var records = 0
    val fields = mutableMapOf<String, MutableList<BeeConfigItem>>()
    for (line in content.lineSequence()) {
        checkImport(line.length <= 16_384, LARGE)
        if (line.isBlank() || line.trimStart(' ').startsWith('#')) continue
        val text = line.trimStart(' ')
        val space = line.length - text.length
        if (space == 0) {
            section = if (text.endsWith(':')) text.dropLast(1) else ""
            current = null
            nested = false
            if (section in itemGroups || section == "app_settings") {
                checkImport(fields.put(section, mutableListOf()) == null)
            }
            continue
        }
        val list = fields[section] ?: continue
        if (section == "app_settings") {
            if (standalone) continue
            if (space == 2 && text.substringBefore(':') in setOf("default_income_account_name", "default_expense_account_name")) {
                if (list.isEmpty()) list.add(BeeConfigItem())
                list.first()[text.substringBefore(':')] = scalar(text.substringAfter(": "))
            }
            continue
        }
        val first = standalone && space == 4 && text.startsWith("- ")
        if (space == 4 && (text == "-" || first)) {
            checkImport(++records <= 10_000, LARGE)
            current = BeeConfigItem().also { list.add(it) }
            nested = false
            compact = first
            if (!first) continue
        }
        when {
            space == 2 && (text == "items:" || text == "items: []") -> Unit
            space == 6 || first -> {
                val item = current ?: throw BeeMigrationIssue(BAD)
                val field = if (first) text.drop(2) else text
                val key = field.substringBefore(':')
                nested = field == "tag_names:"
                if (standalone && section == "recurring_transactions" && field.startsWith("tag_names: ")) {
                    checkImport(item.labels.isEmpty())
                    item.labels.addAll(inlineTags(field.substringAfter(": ")))
                }
                if (key in itemKeys) {
                    checkImport(field.contains(": ") && !item.containsKey(key))
                    val value = field.substringAfter(": ")
                    // The compact exporter writes raw quotes except for tag names.
                    item[key] = if (compact && section != "tags" && value.startsWith('"')) {
                        checkImport(value.length >= 2 && value.endsWith('"'))
                        value.substring(1, value.length - 1)
                    } else scalar(value)
                }
            }
            space == 8 && nested && text.startsWith("- ") -> {
                val item = current ?: throw BeeMigrationIssue(BAD)
                checkImport(item.labels.size < 32)
                item.labels.add(scalar(text.removePrefix("- ")))
            }
            else -> throw BeeMigrationIssue(BAD)
        }
    }
    checkImport(fields["ledgers"].orEmpty().size <= 64, LARGE)
    checkImport(standalone || !fields["ledgers"].isNullOrEmpty())
    return fields
}
internal fun beeOriginalImage(bytes: ByteArray): BeeReceipt? = runCatching {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    val side = maxOf(opts.outWidth, opts.outHeight)
    require(side in 1..16_384 && minOf(opts.outWidth, opts.outHeight) > 0 &&
        opts.outMimeType in setOf("image/jpeg", "image/png", "image/webp"))
    while (side / opts.inSampleSize > 1400) opts.inSampleSize *= 2
    opts.inJustDecodeBounds = false
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
    val out = ByteArrayOutputStream()
    try {
        require(maxOf(bitmap.width, bitmap.height) <= BEE_RECEIPT_MAX_EDGE)
        require(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out))
    } finally { bitmap.recycle() }
    require(out.size() in 1..1_200_000)
    BeeReceipt("image/jpeg", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
}.getOrNull()

private class LimitedInput(stream: InputStream) : FilterInputStream(stream) {
    private var budget = 128 * MIB
    override fun read(): Int = super.read().also { if (it != -1) checkImport(--budget >= 0, LARGE) }
    override fun read(buffer: ByteArray, off: Int, len: Int) = super.read(buffer, off, len).also {
        if (it > 0) { budget -= it; checkImport(budget >= 0, LARGE) }
    }
}
private fun displayFolder(name: String): String {
    val raw = name.map { if (it in "<>:\"/\\|?*" || it.code < 32 || it.code == 127) '_' else it }
        .joinToString("").trim().trimStart('.').trimEnd { it == '.' || it.isWhitespace() }.ifEmpty { "Ledger" }
    val safe = if (raw.substringBefore('.').uppercase().matches(Regex("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]"))) "_$raw" else raw
    return safe.substring(0, safe.offsetByCodePoints(0, minOf(55, safe.codePointCount(0, safe.length))))
        .trimEnd { it == '.' || it.isWhitespace() }
}

private fun budgetStart(config: Config, name: String, hints: MutableList<String>): Int {
    val days = config["budgets"].orEmpty().filter { it.name("ledger_name") == name }
        .map { if ("start_day" in it) it.name("start_day").toIntOrNull() ?: 0 else 1 }.distinct()
    val first = days.singleOrNull()?.takeIf { it in 1..28 } ?: 1
    if (days.any { it != first }) hints.add("「$name」的预算起算日不一致或超出范围，暂按每月 1 日，请在预览中核对。")
    return first
}

internal data class BeeSourceBook(
    val folder: String, val name: String, val unit: String, val id: String, val table: BeeTable, val rates: Set<String>,
    val otherCurrency: Map<Int, String>,
    val unmatched: Map<Pair<String, String>, List<String>>,
    val first: Int = 1,
    val scoped: Boolean = true,
)
internal class BeeOriginal(
    val books: List<BeeSourceBook>,
    private val config: Config, private val photos: Map<String, BeeReceipt>, val missingFiles: Boolean,
    val yaml: Boolean = false, val hints: List<String> = emptyList(),
) {
    val accounts = config["accounts"].orEmpty().size
    val categories = config["categories"].orEmpty().size
    val labels = config["tags"].orEmpty().size
    val periods = config["recurring_transactions"].orEmpty().size
    val budgets = config["budgets"].orEmpty().size

    fun preview(library: BeeLibrary, selected: Set<String>, rates: Map<String, String>,
                received: Map<String, String>, keepImages: Boolean, startDays: Map<String, String>,
                linked: Map<Triple<String, String, String>, String>,
                namesById: Map<String, String> = emptyMap(), unitsById: Map<String, String> = emptyMap()): BeeMigration {
        val names = library.books.map { it.name }.toMutableSet()
        val known = library.books.map { it.id }.toMutableSet()
        var remaining = 8_000_000 - library.books.sumOf { b ->
            (b.coverImage?.data?.length ?: 0) + b.entries.sumOf { row ->
                row.receipt?.let { image -> image.data.length + image.extra.sumOf { it.data.length } } ?: 0
            }
        }
        val notes = mutableListOf<String>()
        val additions = books.filter { it.id in selected }.map { item ->
            val unit = item.unit.ifEmpty { unitsById[item.id].orEmpty().trim().uppercase() }
            checkImport(beeCurrency(unit), "请手动填写新账本的三位本位币代码。")
            val source = item.copy(unit = unit, rates = item.rates - unit)
            checkImport(known.add(source.id), "已有同源账本，本次不会重复写入。")
            val fx = source.rates.associateWith { code ->
                val value = rates[code + "/" + source.unit].orEmpty().trim()
                checkImport(beeRate(value) != null && value.substringAfter('.', "").length <= 4, "请补全正数汇率，最多四位小数。")
                value
            }
            val actual = source.otherCurrency.mapValues { (line, _) ->
                val entered = beeUnits(received[source.id + "/" + line].orEmpty()) ?: 0L
                checkImport(entered > 0, "跨币转账缺少到账金额，请核对原账单后补填。")
                entered
            }
            val provided = source.name.ifEmpty { namesById[source.id].orEmpty().trim() }
            checkImport(provided.isNotEmpty() && provided.length <= 64 && provided.none(Char::isISOControl),
                "请填写独立账本名称，最多 64 个字符。")
            var name = provided
            var suffix = 0
            while (!names.add(name)) {
                suffix++
                name = provided.take(48).trimEnd() + " · BeeCount " + suffix
            }
            val first = (startDays[source.id] ?: source.first.toString()).toIntOrNull() ?: 0
            checkImport(first in 1..28, "每个账本的账期起始日应为 1–28 日。")
            val prepared = prepare(config, source, name, fx, notes, yaml)
                .copy(startDay = first)
            if (yaml) {
                checkImport(source.scoped || prepared.accounts.isNotEmpty() || prepared.categories.isNotEmpty() ||
                    prepared.tags.isNotEmpty() || prepared.schedules.isNotEmpty() || prepared.budget > 0, EMPTY_YAML)
                return@map prepared
            }
            val plan = source.table.plan(prepared, fx, actual, fromZip = true)
            checkImport(plan.invalid + plan.duplicates + plan.ignored == 0,
                "「$name」流水与账户或分类资料不匹配，已阻止不完整迁移。请核对原版 CSV 行 " + plan.errors.joinToString())
            var skipped = 0
            val entries = plan.rows.map entry@ { row ->
                val files = plan.attachments[row.id] ?: return@entry row
                val chosen = mutableListOf<BeeReceipt>()
                if (keepImages) for (file in files) {
                    if (chosen.size >= 9) break
                    val image = photos["ledgers/" + source.folder + "/images/" + file] ?: continue
                    if (image.data.length <= remaining) {
                        remaining -= image.data.length
                        chosen.add(image)
                    }
                }
                skipped += files.size - chosen.size
                row.copy(receipt = chosen.firstOrNull()?.copy(extra = chosen.drop(1)))
            }
            if (skipped > 0) notes.add("「$name」有 $skipped 个附件未带入，可能因缺失、格式、空间上限或同笔多图。")
            var book = plan.copy(rows = entries).accept(prepared)
            for ((key, choices) in source.unmatched) {
                val (kind, raw) = key
                val label = linked[Triple(source.id, kind, raw)] ?: continue
                checkImport(label in choices && book.categories.any { it.kind == kind && it.name == label })
                val cap = book.categories.singleOrNull { it.kind == kind && it.name == raw }?.budget ?: 0L
                val categories = book.categories.map {
                    when {
                        it.kind != kind -> it
                        it.name == raw -> it.copy(budget = 0)
                        it.name == label && cap != 0L -> {
                            checkImport(it.budget == 0L, "「$name」同一分类不能绑定两个预算。")
                            it.copy(budget = cap)
                        }
                        else -> it
                    }
                }
                val schedules = book.schedules.map {
                    val row = it.template
                    if (row.kind == kind && row.category == raw) it.copy(template = row.copy(category = label)) else it
                }
                book = book.copy(categories = categories, schedules = schedules)
            }
            book
        }
        checkImport(additions.isNotEmpty() && additions.size + library.books.size <= 64, "请选择账本，导入后最多保留 64 个。")
        checkImport((library.books + additions).sumOf { it.entries.size } <= BEE_ROWS_LIMIT, "导入后流水将超过 4 万笔上限。")
        val updated = library.copy(books = library.books + additions, activeId = additions.first().id)
        updated.validate()
        beeCheckMigrationSize(updated)
        return BeeMigration(additions, updated, notes.distinct())
    }
}
internal class BeeMigration(val books: List<BeeBookData>, val updated: BeeLibrary, val notes: List<String>)

// Only allowlisted records participate in duplicate detection. Timestamps in
// comments and secrets in service settings never become part of a source id.
private fun configKey(config: Config): String = beeDigest(buildString {
    fun part(value: String) { append(value.toByteArray().size).append(':').append(value) }
    for (section in itemGroups.sorted()) {
        part(section)
        for (record in config[section].orEmpty()) {
            append('-')
            record.toSortedMap().forEach { (k, v) -> part(k); part(v) }
            record.labels.forEach { part(it) }
        }
    }
})

internal fun beeOriginalConfig(input: InputStream): BeeOriginal {
    val raw = try { input.beeRead(4 * MIB) } catch (_: IllegalArgumentException) { throw BeeMigrationIssue(YAML_LIMIT) }
    val cfg = try { parseConfig(raw, standalone = true) }
    catch (e: BeeMigrationIssue) { throw BeeMigrationIssue(if (e.hint == LARGE) YAML_LIMIT else BAD_YAML) }
    catch (_: Exception) { throw BeeMigrationIssue(BAD_YAML) }
    finally { raw.fill(0) }
    val hints = mutableListOf<String>()
    val ledgers = cfg["ledgers"].orEmpty()
    val accounts = cfg["accounts"].orEmpty()
    val budgets = cfg["budgets"].orEmpty()
    val periods = cfg["recurring_transactions"].orEmpty()
    val groups = cfg["categories"].orEmpty()
    val skipped = groups.count { it["kind"] !in setOf("income", "expense") }
    if (skipped > 0) hints.add("已跳过 $skipped 个非收支分类。")
    checkImport(accounts.map { it.name() }.distinct().size == accounts.size, "存在同名账户，请在原版区分后重新导出。")
    checkImport(accounts.all { it.name("currency").isNotEmpty() }, "账户缺少币种，请在原版补全后重新导出。")
    val shared = accounts.isNotEmpty() || cfg["tags"].orEmpty().isNotEmpty() || groups.size > skipped
    fun valid(name: String) = name.isNotEmpty() && name.length <= 64 && name.none(Char::isISOControl)
    fun bound(name: String) = valid(name) && !name.equals("Unknown", ignoreCase = true)
    val names = if (ledgers.isNotEmpty()) {
        ledgers.map { it.name() }.also {
            checkImport(it.all(::valid) && it.size == it.distinct().size, "账本名称为空、过长或重名，请在原版区分后重新导出。")
        }
    } else {
        val named = (budgets + periods).map { it.name("ledger_name") }.filter(::bound).distinct()
        if (named.isEmpty()) {
            checkImport(shared, EMPTY_YAML)
            hints.add("文件没有账本分组。只迁入共用账户期初、分类与标签，请手填新账本名称和本位币。")
            listOf("")
        } else {
            hints.add("文件没有账本分组。仅按预算或周期明确写出的账本名列出候选，请勾选并手填各自本位币。")
            named
        }
    }
    checkImport(names.size <= 64, YAML_LIMIT)
    val allowed = names.filter(::bound).toSet()
    val clean = cfg.toMutableMap()
    for (key in listOf("budgets", "recurring_transactions")) {
        val all = cfg[key].orEmpty()
        val retained = all.filter { it.name("ledger_name") in allowed }
        clean[key] = retained
        if (retained.size < all.size) {
            val what = if (key == "budgets") "预算" else "周期"
            hints.add("已略过 ${all.size - retained.size} 项未对应到明确账本的$what。")
        }
    }
    val key = configKey(clean)
    val currencies = accounts.map { it.unit() }.toSet()
    val sources = names.mapIndexed { index, name ->
        val header = ledgers.getOrNull(index)
        val unit = header?.name("currency").orEmpty().uppercase()
        checkImport(unit.isEmpty() || beeCurrency(unit), "账本币种无效，请在原版核对。")
        val id = "BCY-" + beeDigest("4|$key|$name")
        val rates = currencies.toMutableSet()
        for (item in clean["recurring_transactions"].orEmpty().filter { it.name("ledger_name") == name }) {
            item.name("currency_code").uppercase().takeIf { it.isNotEmpty() }?.let(rates::add)
        }
        rates.remove(unit)
        checkImport(rates.size <= 64 && rates.all(::beeCurrency), "账户或周期的币种无效，请在原版核对。")
        val first = budgetStart(clean, name, hints)
        BeeSourceBook("", name, unit, id, BeeTable(emptyList(), emptyList(), emptyList(), 2),
            rates, emptyMap(), emptyMap(), first, header != null)
    }
    return BeeOriginal(sources, clean, emptyMap(), missingFiles = false, yaml = true, hints = hints)
}


internal fun beeOriginal(input: InputStream): BeeOriginal {
    val tables = linkedMapOf<String, BeeTable>()
    val photos = mutableMapOf<String, BeeReceipt>()
    val paths = mutableSetOf<String>()
    var config: Config? = null
    var remaining = 192 * MIB
    var images = 8_000_000
    var documents = 24 * MIB
    var rows = 0
    var pictures = 0
    ZipInputStream(LimitedInput(input)).use { zip ->
        val buffer = ByteArray(16384)
        while (true) {
            val entry = zip.nextEntry ?: break
            val path = entry.name
            val parts = path.removeSuffix("/").split('/')
            checkImport(paths.size < 8192 && paths.add(path) && path.length <= 1024 && '\\' !in path &&
                parts.none { it.isBlank() || it == "." || it == ".." || it.any(Char::isISOControl) })
            val csv = parts.size == 3 && parts[0] == "ledgers" && parts[2] == "transactions.csv"
            val photo = parts.size == 4 && parts[0] == "ledgers" && parts[2] == "images" && images > 0 && pictures < 500
            val limit = when {
                entry.isDirectory -> 0
                path == "config.yaml" -> minOf(4 * MIB, documents)
                csv -> minOf(BEE_FILE_MAX, documents)
                photo -> 8 * MIB
                else -> 0
            }
            var bytes = if (limit == 0) null else ByteArrayOutputStream()
            while (true) {
                val n = zip.read(buffer)
                if (n == -1) break
                checkImport(n > 0 && n <= remaining, LARGE)
                remaining -= n
                if ((bytes?.size() ?: 0) + n > limit) {
                    checkImport(!csv && path != "config.yaml", LARGE)
                    bytes = null
                }
                bytes?.write(buffer, 0, n)
            }
            val data = bytes?.toByteArray() ?: continue
            if (!photo) documents -= data.size
            when {
                path == "config.yaml" -> config = parseConfig(data)
                csv -> {
                    val table = beeTable(data, portable = true)
                    rows += table.records.size
                    checkImport(tables.size < 64 && rows <= BEE_ROWS_LIMIT, LARGE)
                    tables[parts[1]] = table
                }
                photo -> {
                    pictures++
                    beeOriginalImage(data)?.takeIf { it.data.length <= images }?.let {
                        images -= it.data.length
                        photos[path] = it
                    }
                }
            }
        }
    }
    val cfg = config ?: throw BeeMigrationIssue(BAD)
    val ledgers = cfg["ledgers"].orEmpty()
    val walletUnits = cfg["accounts"].orEmpty().associate { it.name() to it.unit() }
    checkImport(walletUnits.size == cfg["accounts"].orEmpty().size, "存在同名账户，请在原版区分账户后重新导出。")
    val hints = mutableListOf<String>()
    val sources = ledgers.map { item ->
        val name = item.name()
        val unit = item.unit()
        val folder = displayFolder(item["name"].orEmpty())
        val table = tables[folder] ?: throw BeeMigrationIssue("无法匹配账本目录，请检查原版是否有重名账本并重新导出。")
        checkImport(ledgers.count { displayFolder(it["name"].orEmpty()).equals(folder, true) } == 1,
            "多个账本共用同一目录名。请先在原版区分名称，避免合并到错误账本。")
        val id = "BC-" + beeDigest("4|" + item.name("created_at") + "|" + unit + "|" + name)
        val fx = walletUnits.values.toMutableSet()
        val targets = mutableMapOf<Int, String>()
        table.records.forEachIndexed { i, row ->
            checkImport(row.size == 12 && beeCurrency(row[4].uppercase()))
            val code = row[4].uppercase()
            fx.add(code)
            val target = walletUnits[row[7]]
            if (target != null && target != code) targets[i + table.offset] = target
        }
        for (p in cfg["recurring_transactions"].orEmpty().filter { it.name("ledger_name") == name }) {
            p.name("currency_code").uppercase().takeIf { it.isNotEmpty() }?.let(fx::add)
        }
        fx.remove(unit)
        checkImport(fx.size <= 64 && fx.all(::beeCurrency), "币种无法识别，请检查原版账户。")
        val observed = mutableMapOf<String, MutableSet<String>>()
        for (row in table.records) {
            val kind = when (row[0].lowercase()) {
                "支出", "expense", "расход", "지출" -> "expense"
                "收入", "income", "доход", "수입" -> "income"
                else -> continue
            }
            val labels = observed.getOrPut(kind) { sortedSetOf() }
            if (row[1].isNotBlank()) labels.add(row[1])
            if (row[2].isNotBlank()) labels.add(row[2])
        }
        val choices = observed.mapValues { it.value.toList() }
        val unmatched = mutableMapOf<Pair<String, String>, List<String>>()
        for (value in cfg["budgets"].orEmpty() + cfg["recurring_transactions"].orEmpty()) {
            if (value.name("ledger_name") != name) continue
            val kind = if (value["type"] == "category") "expense" else value.name("type")
            val key = value.name("category_name")
            if (key.isNotEmpty() && kind in observed && key !in observed.getValue(kind)) {
                unmatched[kind to key] = choices.getValue(kind)
            }
        }
        BeeSourceBook(folder, name, unit, id, table, fx, targets, unmatched, budgetStart(cfg, name, hints))
    }
    checkImport(sources.size == tables.size)
    return BeeOriginal(sources, cfg, photos, "missing_files.csv" in paths, hints = hints)
}

private fun wallet(item: BeeConfigItem, settings: BeeConfigItem?, fx: Map<String, String>, notes: MutableList<String>): BeeWallet {
    val name = item.name()
    fun warn() { notes.add("账户「$name」有资料超限，未带入不合规的银行、尾号、备注、额度或日号。") }
    fun day(key: String): Int = item[key]?.let {
        it.toIntOrNull()?.takeIf { n -> n in 0..31 } ?: run { warn(); 0 }
    } ?: 0
    fun field(key: String, ok: (String) -> Boolean): String {
        val value = item[key].orEmpty()
        if (value.isEmpty() || ok(value)) return value
        warn()
        return ""
    }
    val type = when (item["type"]) {
        "cash" -> "现金"
        "bank_card" -> "银行卡"
        "credit_card" -> "信用卡"
        "wechat" -> "微信"
        "alipay" -> "支付宝"
        "investment" -> "投资"
        "loan" -> "贷款"
        "real_estate" -> "不动产"
        "vehicle" -> "车辆"
        "insurance" -> "保险"
        "social_fund" -> "公积金/社保"
        else -> "其他"
    }
    val unit = item.unit()
    val initial = beeUnits(item["initial_balance"] ?: "0") ?: throw BeeMigrationIssue("「$name」初始余额超出范围或精度。")
    val limit = beeUnits(item["credit_limit"] ?: "0")?.takeIf { it >= 0 } ?: run { warn(); 0L }
    return BeeWallet(name, unit, initial, type, fx[unit] ?: "1",
        defaultExpense = name == settings?.name("default_expense_account_name"),
        defaultIncome = name == settings?.name("default_income_account_name"),
        bank = field("bank_name") { it == it.trim() && it.length <= 64 && it.none(Char::isISOControl) },
        lastFour = field("card_last_four") { it.length == 4 && it.all { c -> c in '0'..'9' } },
        note = field("note") { it.length <= 240 && it.none { c -> c.isISOControl() && c != '\n' } },
        creditLimit = limit, billingDay = day("billing_day"), paymentDueDay = day("payment_due_day"))
}

private fun period(item: BeeConfigItem, book: BeeBookData, fx: Map<String, String>): BeePeriodical {
    val start = billDate(item.name("start_date"))
    val end = item["end_date"]?.let { billDate(it).toLocalDate() }
    val kind = item.name("type")
    require(kind in setOf("expense", "income", "transfer"))
    val transfer = kind == "transfer"
    val input = item.name("account_name")
    val output = item.name("to_account_name")
    val code = item.name("currency_code").uppercase().ifBlank {
        book.accounts.firstOrNull { it.name == input }?.currency ?: book.currency
    }
    if (input.isNotEmpty()) require(book.accounts.single { it.name == input }.currency == code)
    if (transfer) require(book.accounts.single { it.name == output }.currency == code)
    val amount = requireNotNull(beeUnits(item.name("amount")))
    val base = if (code == book.currency) amount else beeConverted(amount, fx.getValue(code))
    require(amount in 1..BEE_MONEY_LIMIT && base in 1..BEE_MONEY_LIMIT)
    require(if (transfer) input.isNotEmpty() && input != output else output.isEmpty())
    require((item["note"]?.length ?: 0) <= 1024 && start.year in 1900..2200)
    val template = BeeRow(kind, amount, code, start, baseAmount = base,
        category = if (transfer) "" else item.name("category_name"),
        account = input, toAccount = output, tags = item.labels.distinct(),
        note = item["note"].orEmpty(), noStats = transfer, noBudget = transfer)
    val frequency = listOf("daily", "weekly", "monthly", "yearly").indexOf(item.name("frequency"))
    val interval = item.name("interval").toInt()
    require(interval in 1..365)
    val date = start.toLocalDate()
    var anchor = date.dayOfMonth
    val first = when (frequency) {
        0 -> date
        1 -> {
            val weekday = item["day_of_week"]?.toInt() ?: date.dayOfWeek.value
            require(weekday in 1..7)
            date.plusDays(((weekday - date.dayOfWeek.value + 7) % 7).toLong())
        }
        2, 3 -> {
            val yearly = frequency == 3
            val month = if (yearly) item["month_of_year"]?.toInt() ?: date.monthValue else date.monthValue
            if (!yearly || "month_of_year" in item) anchor = item["day_of_month"]?.toInt() ?: anchor
            require(anchor in 1..31)
            var ym = YearMonth.of(date.year, month)
            if (ym.atDay(minOf(anchor, ym.lengthOfMonth())) < date) ym = ym.plusMonths(if (yearly) 12L else 1L)
            ym.atDay(minOf(anchor, ym.lengthOfMonth()))
        }
        else -> error("周期不支持")
    }
    require(end == null || end >= first)
    return BeePeriodical(template, beeFrequencies[frequency], first, active = false, until = end, anchor = anchor, interval = interval)
}

private fun prepare(config: Config, source: BeeSourceBook, name: String, fx: Map<String, String>,
                    notes: MutableList<String>, yaml: Boolean): BeeBookData {
    val settings = config["app_settings"]?.firstOrNull()
    val wallets = config["accounts"].orEmpty().map { wallet(it, settings, fx, notes) }
    val groups = linkedMapOf<Pair<String, String>, BeeCategory>()
    val tags = config["tags"].orEmpty().map { BeeLocalTag(it.name()) }.distinctBy { it.name }
    val items = config["categories"].orEmpty().filter { it["kind"] in setOf("expense", "income") }
        .sortedBy { it["sort_order"]?.toIntOrNull() ?: 0 }
    for (item in items) {
        val kind = item.name("kind")
        val category = BeeCategory(item.name(), kind, item.name("parent_name"))
        val existing = groups.put(kind to category.name, category)
        checkImport(existing == null || existing.parent == category.parent,
            "同一收支类型中存在不同父级的同名子分类，请在原版区分后重新导出。")
    }
    for (item in groups.values.toList()) {
        if (item.parent.isNotEmpty()) groups.putIfAbsent(item.kind to item.parent, BeeCategory(item.parent, item.kind))
    }
    if (yaml && tags.size < config["tags"].orEmpty().size) notes.add("「$name」已合并同名标签。")
    if (yaml && items.distinctBy { it.name("kind") to it.name() }.size < items.size) notes.add("「$name」已合并同名同级分类。")
    var total = 0L
    for (item in config["budgets"].orEmpty().filter { it.name("ledger_name") == source.name }.sortedBy { it["type"] != "total" }) {
        val amount = beeUnits(item.name("amount")) ?: 0L
        val key = "expense" to item.name("category_name")
        val current = groups[key]
        if (amount <= 0L) {
            notes.add("「$name」有金额无效的预算，已略过。")
        } else if (item["type"] == "total" && total == 0L) {
            total = amount
        } else if (item["type"] == "category" && current != null && current.budget == 0L) {
            groups[key] = current.copy(budget = amount)
        } else if (yaml && item["type"] == "category" && current == null && key.second.isNotBlank() &&
            key.second.length <= 64 && key.second.none(Char::isISOControl)) {
            groups[key] = BeeCategory(key.second, budget = amount)
            notes.add("「$name」有预算仅提供分类名，已新建同名一级支出分类。")
        } else notes.add("「$name」有重复或无法对应分类的预算，已略过。")
    }
    val book = BeeBookData(id = source.id, name = name, currency = source.unit,
        budget = total, accounts = wallets, categories = groups.values.toList(), tags = tags)
    val periods = config["recurring_transactions"].orEmpty().filter { it.name("ledger_name") == source.name }
    val plans = periods.mapIndexedNotNull { index, item ->
        runCatching { period(item, book, fx) }.getOrNull()?.let {
            if (yaml) it.copy(id = "YC-" + beeDigest(source.id + "|" + index).take(40)) else it
        }
    }
    if (periods.size != plans.size) {
        notes.add("「$name」已略过 " + (periods.size - plans.size) + " 个无法匹配日期、账户或币种的周期。")
    }
    return book.copy(schedules = plans).accept(plans.map { it.template }).copy(entries = emptyList())
}
