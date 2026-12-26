package site.litzs.pulse.beecount

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.Part
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private const val CONFIG_TITLE = "导出 BeeCount 配置 YAML"
private const val CONFIG_LIMIT = 4 * 1024 * 1024
private const val TOO_LARGE = "配置超出 4 MiB、1 万项或单行长度上限。请减少项目，或改用加密备份。"
private val configTime = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT)

internal class BeeConfigExport(
    val bytes: ByteArray,
    val accounts: Int,
    val categories: Int,
    val tags: Int,
    val budgets: Int,
    val plans: Int,
    val notes: List<String>,
)

private fun exportCheck(ok: Boolean, hint: String) {
    if (!ok) throw BeeMigrationIssue(hint)
}

// YAML double-quoted strings and JSON share these escapes. Emit slash literally,
// preserving any preceding backslash, independently of platform JSON writers.
private fun quotedConfig(value: String): String = buildString {
    append('"')
    value.forEachIndexed { i, ch ->
        when {
            ch == '"' || ch == '\\' -> append('\\').append(ch)
            ch.isISOControl() || ch == '\u2028' || ch == '\u2029' || ch == '\ufeff' ||
                ch == '\ufffe' || ch == '\uffff' -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            ch.isHighSurrogate() -> {
                exportCheck(value.getOrNull(i + 1)?.isLowSurrogate() == true, "文字中有不完整的字符，请核对后再导出。")
                append(ch)
            }
            ch.isLowSurrogate() -> {
                exportCheck(value.getOrNull(i - 1)?.isHighSurrogate() == true, "文字中有不完整的字符，请核对后再导出。")
                append(ch)
            }
            else -> append(ch)
        }
    }
    append('"')
}

// Do not serialize a book or its JSON representation: this is a small allowlist
// of interchange fields, without local ids, receipts or application settings.
private class ConfigWriter {
    private val text = StringBuilder("# BeeCount 应用配置\n")
    private var records = 0
    private var lastSection = ""

    fun item(section: String) {
        exportCheck(++records <= 10_000, TOO_LARGE)
        if (section != lastSection) {
            text.append(section).append(":\n  items:\n")
            lastSection = section
        }
        text.append("    -\n")
    }

    private fun field(key: String, raw: String) {
        exportCheck(8 + key.length + raw.length <= 16_384 && text.length + raw.length <= CONFIG_LIMIT, TOO_LARGE)
        text.append("      ").append(key).append(": ").append(raw).append('\n')
    }

    fun string(key: String, value: String) = field(key, quotedConfig(value))
    fun integer(key: String, value: Int) = field(key, value.toString())
    fun money(key: String, value: Long) {
        val raw = beePlain(value)
        exportCheck(beeUnits(raw) == value, "配置中的金额超出支持范围，请检查后重试。")
        field(key, raw)
    }
    fun labels(values: List<String>) = field("tag_names", values.joinToString(",", "[", "]", transform = ::quotedConfig))
    fun paused() = field("enabled", "false")
    fun finish(): ByteArray {
        val data = text.toString().toByteArray(Charsets.UTF_8)
        if (data.size > CONFIG_LIMIT) {
            data.fill(0)
            throw BeeMigrationIssue(TOO_LARGE)
        }
        return data
    }
}

private fun BeeWallet.configKind() = when (type) {
    "现金" -> "cash"
    "银行卡" -> "bank_card"
    "信用卡" -> "credit_card"
    "微信" -> "wechat"
    "支付宝" -> "alipay"
    "投资" -> "investment"
    "贷款" -> "loan"
    "不动产" -> "real_estate"
    "车辆" -> "vehicle"
    "保险" -> "insurance"
    "公积金/社保" -> "social_fund"
    else -> "other"
}

// Start at the stored cursor. Jump across old paused periods in constant time,
// retaining the nominal 29th/30th/31st instead of anchoring to a short month.
private fun BeePeriodical.configStart(now: LocalDateTime): LocalDateTime? {
    val time = template.date.toLocalTime()
    val today = now.toLocalDate()
    var date = next
    if (next < today) {
        val step = interval.toLong()
        date = if (frequency == "每天" || frequency == "每周") {
            val days = if (frequency == "每周") step * 7 else step
            next.plusDays(ChronoUnit.DAYS.between(next, today) / days * days)
        } else {
            val months = if (frequency == "每年") step * 12 else step
            val start = YearMonth.from(next)
            val span = ChronoUnit.MONTHS.between(start, YearMonth.from(today))
            val target = start.plusMonths(span / months * months)
            target.atDay(minOf(anchor, target.lengthOfMonth()))
        }
    }
    if (date.atTime(time) < now) date = copy(next = date).following()
    return date.atTime(time).takeIf { date.year in 1900..2200 && (until == null || date <= until) }
}

private fun ConfigWriter.plan(book: BeeBookData, rule: BeePeriodical, start: LocalDateTime) {
    val row = rule.template
    item("recurring_transactions")
    string("ledger_name", book.name)
    string("type", row.kind)
    money("amount", row.amount)
    if (row.category.isNotEmpty()) string("category_name", row.category)
    if (row.account.isNotEmpty()) string("account_name", row.account)
    if (row.transfer) string("to_account_name", row.toAccount)
    if (row.note.isNotEmpty()) string("note", row.note)
    if (row.tags.isNotEmpty()) labels(row.tags)
    when (rule.frequency) {
        "每天" -> string("frequency", "daily")
        "每周" -> {
            string("frequency", "weekly")
            integer("day_of_week", start.dayOfWeek.value)
        }
        "每月" -> {
            string("frequency", "monthly")
            integer("day_of_month", rule.anchor)
        }
        "每年" -> {
            string("frequency", "yearly")
            integer("day_of_month", rule.anchor)
            integer("month_of_year", start.monthValue)
        }
    }
    integer("interval", rule.interval)
    string("start_date", configTime.format(start))
    rule.until?.let { string("end_date", configTime.format(it.atTime(23, 59, 59))) }
    paused()
    string("currency_code", row.currency)
}

private fun ConfigWriter.budget(book: BeeBookData, amount: Long, name: String? = null) {
    item("budgets")
    string("ledger_name", book.name)
    string("type", if (name == null) "total" else "category")
    if (name != null) string("category_name", name)
    money("amount", amount)
    integer("start_day", book.startDay)
}

internal fun beeExportYaml(book: BeeBookData, now: LocalDateTime = LocalDateTime.now()): BeeConfigExport {
    val visible = book.accounts.filterNot { it.hidden }
    val accounts = book.accounts.associateBy { it.name }
    val groups = book.categories.sortedBy { if (it.parent.isEmpty()) 0 else 1 }
    val categories = groups.map { it.kind to it.name }.toSet()
    val tags = book.tags.map { it.name }.toSet()
    val limits = groups.filter { it.budget > 0 }
    val budgetCount = limits.size + if (book.budget > 0) 1 else 0
    val notes = mutableListOf<String>()
    val hidden = book.accounts.size - visible.size
    val other = visible.count { it.type != "其他" && it.configKind() == "other" }
    exportCheck(visible.distinctBy { it.name.lowercase(Locale.ROOT) }.size == visible.size &&
        book.tags.distinctBy { it.name.lowercase(Locale.ROOT) }.size == book.tags.size &&
        groups.distinctBy { it.kind to it.name.lowercase(Locale.ROOT) }.size == groups.size,
        "账户、标签或同一收支类型的分类存在忽略大小写后相同的名称。请先区分名称再导出。")
    exportCheck((visible.map { it.currency }.toSet() - book.currency).size <= 64 && book.schedules.size <= 500,
        "本机仅支持导入最多 64 个外币币种和 500 个周期计划。请减少项目后重试。")
    exportCheck(!book.name.equals("Unknown", ignoreCase = true) || budgetCount == 0 && book.schedules.isEmpty(),
        "Unknown 是原版未匹配账本的占位名。请先重命名，防止预算或周期关联错误。")
    // Check only fields this export can carry. A bad or hidden schedule must
    // not prevent the other independent settings from being exported.
    try {
        book.copy(entries = emptyList(), schedules = emptyList(), coverImage = null, accounts = visible.map {
            BeeWallet(it.name, it.currency, it.initial)
        }).validate()
    } catch (_: IllegalArgumentException) {
        throw BeeMigrationIssue("账本、分类、账户、标签或预算无法完整迁移，请核对名称、层级、币种和金额。")
    }
    if (hidden > 0) notes.add("已排除 $hidden 个隐藏账户及其期初余额。")
    if (other > 0) notes.add("$other 个账户类型将归入“其他”。")
    if (visible.any { it.currency != book.currency }) notes.add("外币账户保留原币和期初金额，不带汇率，导入后请核对估值。")
    if (budgetCount == 0 && book.startDay != 1) notes.add("未设置预算，原版配置无法单独保存账期起算日。")
    val writer = ConfigWriter()
    with(writer) {
        item("ledgers")
        string("name", book.name)
        string("currency", book.currency)
        string("type", "personal")
        for (wallet in visible) {
            item("accounts")
            string("name", wallet.name)
            string("type", wallet.configKind())
            string("currency", wallet.currency)
            money("initial_balance", wallet.initial)
        }
        groups.forEachIndexed { index, category ->
            item("categories")
            string("name", category.name)
            string("kind", category.kind)
            integer("sort_order", index)
            integer("level", if (category.parent.isEmpty()) 1 else 2)
            if (category.parent.isNotEmpty()) string("parent_name", category.parent)
        }
        for (tag in book.tags) {
            item("tags")
            string("name", tag.name)
        }
        if (book.budget > 0) budget(book, book.budget)
        for (category in limits) budget(book, category.budget, category.name)
    }

    var plans = 0
    var advanced = 0
    val skipped = linkedMapOf<String, Int>()
    for (rule in book.schedules) {
        val row = rule.template
        val issue = when {
            rule.conflict -> "周期流水冲突待核对"
            row.usesHiddenWallet(accounts) -> "关联隐藏账户"
            row.currency != book.currency || row.baseAmount != row.amount ||
                row.transfer && (accounts[row.toAccount]?.currency != row.currency || row.toAmount != row.amount) ->
                "有外币折算、跨币转账或两端金额不同"
            !row.transfer && (row.noStats || row.noBudget) -> "带有不计统计或预算的标记"
            row.kind !in setOf("expense", "income", "transfer") || row.amount !in 1..BEE_MONEY_LIMIT ||
                row.account.isNotEmpty() && accounts[row.account]?.currency != row.currency ||
                row.transfer && (row.account.isEmpty() || row.account == row.toAccount || row.category.isNotEmpty()) ||
                !row.transfer && (row.toAccount.isNotEmpty() || row.toAmount != 0L) ||
                row.category.isNotEmpty() && (row.kind to row.category) !in categories ||
                row.tags.size > 32 || row.tags.distinct().size != row.tags.size || !tags.containsAll(row.tags) ||
                row.note.length > 1024 || row.receipt != null -> "金额或关联资料不完整"
            rule.frequency !in beeFrequencies || rule.interval !in 1..365 || rule.anchor !in 1..31 ||
                rule.next.year < 1900 || rule.until?.year?.let { it !in 1900..2200 } == true || row.date.nano != 0 ||
                (rule.frequency == "每月" || rule.frequency == "每年") &&
                    rule.next.dayOfMonth != minOf(rule.anchor, rule.next.lengthOfMonth()) -> "日期、时间精度或约定日无法保留"
            else -> null
        }
        val start = if (issue == null) rule.configStart(now) else null
        if (start == null) {
            val reason = issue ?: "已结束或超出支持日期"
            skipped[reason] = (skipped[reason] ?: 0) + 1
            continue
        }
        if (start.toLocalDate() > rule.next) advanced++
        writer.plan(book, rule, start)
        plans++
    }
    if (plans > 0) notes.add("所有周期按下次日期导出并暂停。原版按自然日结算，启用前请核对日期。")
    if (advanced > 0) notes.add("$advanced 个计划已跳过过去的日期，原账本保持不变。")
    skipped.forEach { (reason, count) -> notes.add("跳过 $count 个周期计划，原因是$reason。") }
    return BeeConfigExport(writer.finish(), visible.size, groups.size, tags.size, budgetCount, plans, notes)
}


@Composable
internal fun BeeConfigOut(library: BeeLibrary, busy: Boolean) {
    val app = LocalContext.current.applicationContext
    val gate = LocalBeePrivacy.current
    val latest by rememberUpdatedState(library)
    val occupied by rememberUpdatedState(busy)
    if (library.hidden) return
    // An export ticket belongs to exactly one preview of one revision. Re-entering
    // the screen or recreating the activity must never authorize a stale picker.
    key(library.activeId, library.revision) {
        val book = library.active
        val scope = rememberCoroutineScope()
        var preview by remember { mutableStateOf<BeeConfigExport?>(null) }
        var confirmed by remember { mutableStateOf(false) }
        var pending by remember { mutableStateOf(false) }
        var working by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        val ready = !busy && !working && !pending && gate?.allowed != false

        fun current(data: BeeLibrary) =
            !data.hidden && data.activeId == book.id && data.revision == library.revision
        fun allowed() = !occupied && current(latest) && Part.BEECOUNT.enabled(app) &&
            (gate?.allowed ?: !BeePrivacy.enabled(app))

        DisposableEffect(preview) {
            val payload = preview
            onDispose { payload?.bytes?.fill(0) }
        }

        val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/yaml")) { uri ->
            val payload = preview
            val valid = pending && confirmed && !working && allowed()
            pending = false
            confirmed = false
            if (uri != null) {
                preview = null
                if (valid && payload != null && uri.scheme == "content") {
                    // The UI discards its preview on leaving this screen. Write a
                    // private copy so disposal cannot turn a partial file into zeros.
                    val bytes = payload.bytes.copyOf()
                    working = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val actual = BeeLocalVault.read(app)
                                val same = actual?.let(::current) ?: (library.revision == 0L)
                                ensureActive()
                                if (!same || !allowed()) throw BeeMigrationIssue("账本或权限已变更，请重新预览。")
                                requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                                    ensureActive()
                                    check(allowed())
                                    it.write(bytes)
                                }
                            }
                            message = "已保存 BeeCount 配置 YAML，请妥善保管明文文件。"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BeeMigrationIssue) {
                            message = e.hint
                        } catch (_: Exception) {
                            message = "未确认保存结果。请核对文件权限和存储空间，并检查所选文件是否完整。"
                        } finally {
                            bytes.fill(0)
                            working = false
                        }
                    }
                } else message = "账本、权限或页面已变更，请重新预览。"
            }
        }

        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message)
        val file = preview
        if (file == null) {
            OutlinedButton(enabled = ready, onClick = {
                if (!working && !pending && allowed()) {
                    working = true
                    message = ""
                    confirmed = false
                    scope.launch {
                        try {
                            val payload = withContext(Dispatchers.Default) { beeExportYaml(book) }
                            if (allowed()) preview = payload else payload.bytes.fill(0)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BeeMigrationIssue) {
                            message = e.hint
                        } catch (_: Exception) {
                            message = "无法生成配置，请检查账本及关联资料。"
                        } finally { working = false }
                    }
                }
            }) { Text(CONFIG_TITLE) }
        } else {
            Text(CONFIG_TITLE, style = MaterialTheme.typography.titleMedium)
            Text("仅当前账本「" + book.name + "」 · " + book.currency + " · " + file.bytes.size + " 字节")
            Text("账户 " + file.accounts + " · 分类 " + file.categories + " · 标签 " + file.tags +
                " · 预算 " + file.budgets + " · 暂停计划 " + file.plans)
            file.notes.forEach { Text(it) }
            Text("明文包含名称、账户期初金额、预算、周期计划金额、备注和标签。请只保存到可信位置。")
            Text("不含流水、小票、隐藏账户、银行资料、账户备注、默认账户、外观、应用设置或登录凭据。")
            Text("原版按名称匹配，可能复用已有同名资料。请先核对目标账本，避免重复导入计划。")
            Row {
                Checkbox(checked = confirmed, enabled = ready, onCheckedChange = { confirmed = it })
                Text("我已了解明文内容和导出范围")
            }
            Row {
                Button(enabled = ready && confirmed, onClick = {
                    if (!working && !pending && confirmed && allowed() && preview === file) {
                        pending = true
                        message = ""
                        try {
                            save.launch("BeeCount-Config-" + LocalDate.now() + ".yaml")
                        } catch (_: Exception) {
                            pending = false
                            confirmed = false
                            message = "无法打开系统文件选择器，请检查文件服务。"
                        }
                    }
                }) { Text("确认保存 YAML") }
                TextButton(enabled = !working, onClick = {
                    pending = false
                    confirmed = false
                    preview = null
                    message = ""
                }) { Text("取消") }
            }
        }
    }
}
