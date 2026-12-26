package site.litzs.pulse.beecount

import android.app.DatePickerDialog
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import site.litzs.pulse.ui.*
import java.time.LocalDate

internal fun beeQuery(row: BeeRow, query: String): Boolean {
    fun String.matchesText() = contains(query, ignoreCase = true)
    return row.note.matchesText() || row.account.matchesText() || row.toAccount.matchesText() ||
        row.category.matchesText() || row.tags.any { it.matchesText() } || row.currency.matchesText() ||
        query.length >= 6 && row.id.matchesText() || (query.any { it.isDigit() } &&
        (beePlain(row.amount).matchesText() || beePlain(row.baseAmount).matchesText() ||
            row.transfer && beePlain(row.toAmount).matchesText() ||
            ('-' in query || ':' in query) && beeStamp.format(row.date).matchesText()))
}

internal data class BeeAdvanced(
    val original: Boolean = false, val low: Long? = null, val high: Long? = null,
    val currency: String = "", val accounts: Set<String> = emptySet(), val side: Int = 0,
    val categories: Set<Pair<String, String>> = emptySet(), val children: Boolean = true,
    val tags: Set<String> = emptySet(), val everyTag: Boolean = false, val untagged: Boolean = false,
    val omitStats: Boolean = false, val omitBudget: Boolean = false, val withoutImage: Boolean = false,
    val noted: Int = 0, val noteOnly: Boolean = false, val everyWord: Boolean = false,
) {
    fun filter(book: BeeBookData, rows: List<BeeRow>): List<BeeRow> {
        if (this == BeeAdvanced()) return rows
        val selected = if (categories.isEmpty() || !children) categories else {
            categories + book.categories.filter { it.parent.isNotBlank() && (it.kind to it.parent) in categories }
                .map { it.kind to it.name }
        }
        return rows.filter { row ->
            (!original || (low == null || row.amount >= low) && (high == null || row.amount <= high)) &&
                (currency.isEmpty() || row.currency == currency) &&
                (accounts.isEmpty() || side != 2 && row.account in accounts || side != 1 && row.toAccount in accounts) &&
                (selected.isEmpty() || (row.kind to row.category) in selected) &&
                (!untagged || row.tags.isEmpty()) &&
                (tags.isEmpty() || if (everyTag) row.tags.containsAll(tags) else row.tags.any { it in tags }) &&
                (!omitStats || !row.transfer && row.noStats) && (!omitBudget || row.expense && row.noBudget) &&
                (!withoutImage || row.receipt == null) &&
                (noted == 0 || row.note.isNotBlank() == (noted == 1))
        }
    }

    fun summary(): List<String> = buildList {
        if (currency.isNotBlank()) add(currency)
        if (original && (low != null || high != null)) add("原币金额区间")
        if (accounts.isNotEmpty()) add(listOf("账户", "记入或转出", "转入")[side] + " " + accounts.joinToString("、"))
        if (categories.isNotEmpty()) add(categories.joinToString("、") { (k, n) ->
            (if (k == "income") "收 " else "支 ") + n.ifBlank { "未分类" }
        })
        if (tags.isNotEmpty()) add((if (everyTag) "全部标签 " else "任一标签 ") + tags.joinToString("、"))
        if (untagged) add("无标签")
        if (omitStats) add("不计统计")
        if (omitBudget) add("不计预算")
        if (withoutImage) add("无附件")
        if (noteOnly) add("只搜备注")
        if (everyWord) add("满足全部词")
        if (noted != 0) add(if (noted == 1) "有备注" else "无备注")
    }
}

internal fun <T> Set<T>.beeToggle(value: T) = if (contains(value)) minus(value) else plus(value)

@Composable
internal fun <T> LocalChoices(
    choices: List<T>, name: (T) -> String, selected: (T) -> Boolean, tint: (T) -> Int = { 3 },
    columns: Int = 3, click: (T) -> Unit,
) {
    if (choices.isEmpty()) return
    val batch = 18
    var page by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    if (choices.size > batch) {
        LocalField("搜索选项", query) { query = it; page = 0 }
    }
    val filtered = if (choices.size <= batch || query.isBlank()) choices
        else choices.filter { name(it).contains(query.trim(), ignoreCase = true) }
    val last = (filtered.size - 1).coerceAtLeast(0) / batch
    val index = page.coerceIn(0, last)
    if (last > 0) LocalPager("${index + 1} / ${last + 1}", "${filtered.size} 项",
        previous = { page = maxOf(0, index - 1) }, next = { page = minOf(last, index + 1) }, focus = { page = 0 })
    if (filtered.isEmpty()) Small("没有匹配的选项。")
    else LocalGrid(filtered.drop(index * batch).take(batch), columns) { option, m ->
        LocalChip(name(option), selected(option), m, tint(option)) { click(option) }
    }
}

private fun BeeFind.expand(book: BeeBookData): BeeFind {
    val selected = book.categories.filter {
        it.name == category && (kind.isBlank() || it.kind == kind) && (groupKind.isBlank() || it.kind == groupKind)
    }.map { it.kind to it.name }.toSet()
    return copy(
        advanced = advanced.copy(
            categories = if (category.isBlank()) advanced.categories else selected,
            children = if (category.isBlank()) advanced.children else includeChildren,
            accounts = if (account.isBlank()) advanced.accounts else setOf(account),
            tags = if (tag.isBlank()) advanced.tags else setOf(tag),
        ), account = "", tag = "", category = "", groupKind = "", includeChildren = false,
    )
}

private val firstSearchDay = LocalDate.of(1900, 1, 1)
private val lastSearchDay = LocalDate.of(2200, 12, 31)

@Composable
internal fun LocalFilter(ui: BeeLocalState) {
    if (ui.hidden) {
        Notice(BEE_HIDDEN_FILTER_HINT)
        BeeAction("应用筛选", Modifier.fillMaxWidth()) { ui.flow(ui.filter) }
        BeeAction("清除全部筛选", Modifier.fillMaxWidth(), Panel, Print) { ui.flow(BeeFind()) }
        return
    }
    val book = ui.book
    var find by remember { mutableStateOf(ui.filter.expand(book)) }
    var min by remember { mutableStateOf((find.advanced.low ?: find.floor)?.let(::beePlain).orEmpty()) }
    var max by remember { mutableStateOf((find.advanced.high ?: find.ceiling)?.let(::beePlain).orEmpty()) }
    val adv = find.advanced
    val range = find.range
    val floor = beeUnits(min)
    val ceiling = beeUnits(max)
    val valid = (min.isBlank() || floor != null && floor >= 0L) && (max.isBlank() || ceiling != null && ceiling >= 0L) &&
        (floor == null || ceiling == null || floor <= ceiling)
    val pending = find.copy(
        query = find.query.trim(), floor = if (adv.original) null else floor, ceiling = if (adv.original) null else ceiling,
        advanced = adv.copy(low = if (adv.original) floor else null, high = if (adv.original) ceiling else null),
    )
    var count by remember { mutableIntStateOf(-1) }
    LaunchedEffect(pending, valid, book) {
        count = -1
        if (valid) {
            delay(180)
            count = withContext(Dispatchers.Default) { pending.rows(book).size }
        }
    }
    fun apply() {
        if (!valid) {
            ui.problem = "请核对金额范围，最低金额不能高于最高金额。"
            return
        }
        if (!ui.hidden && pending.query.isNotEmpty()) {
            ui.queryHistory = (listOf(pending.query) + ui.queryHistory).distinct().take(8)
        }
        ui.flow(pending)
    }
    LocalField(if (adv.noteOnly) "搜索备注" else "分类、账户、标签、备注、金额、币种或单号", find.query, limit = 300) {
        find = find.copy(query = it)
    }
    LocalStrip {
        LocalChip("只搜备注", adv.noteOnly) { find = find.copy(advanced = adv.copy(noteOnly = !adv.noteOnly)) }
        LocalChip("满足全部词", adv.everyWord) { find = find.copy(advanced = adv.copy(everyWord = !adv.everyWord)) }
    }
    if (!ui.hidden && ui.queryHistory.isNotEmpty()) LocalStrip {
        LocalChip("清空历史", color = 1) { ui.queryHistory = emptyList() }
        ui.queryHistory.forEach { q -> LocalChip(q.take(24), q == find.query) { find = find.copy(query = q) } }
    }
    BeeAction(if (count < 0) "查看匹配流水" else "查看 $count 笔流水", Modifier.fillMaxWidth(), enabled = valid) { apply() }
    LocalStrip {
        val today = ui.today
        val month = book.period(today)
        listOf("不限" to null, "今天" to BeeDates(today, today), "本周" to BeeDates.week(today),
            "本期" to month, "上期" to book.period(month.from.minusDays(1)),
            "今年" to BeeDates(today.withDayOfYear(1), LocalDate.of(today.year, 12, 31))).forEach { (title, dates) ->
            LocalChip(title, dates == range) { find = find.copy(range = dates) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        val from = range?.from ?: firstSearchDay
        val to = range?.to ?: lastSearchDay
        BeeDateBound("起", from, firstSearchDay, ui.today, Modifier.weight(1f)) {
            find = find.copy(range = BeeDates(it, maxOf(to, it)).takeUnless { d -> d.from == firstSearchDay && d.to == lastSearchDay })
        }
        BeeDateBound("止", to, lastSearchDay, ui.today, Modifier.weight(1f)) {
            find = find.copy(range = BeeDates(minOf(from, it), it).takeUnless { d -> d.from == firstSearchDay && d.to == lastSearchDay })
        }
    }
    LocalStrip {
        listOf("" to "全部", "income" to "收入", "expense" to "支出", "transfer" to "转账").forEach { (kind, name) ->
            LocalChip(name, find.kind == kind) {
                find = find.copy(kind = kind, uncategorized = false, stats = false, budget = false,
                    unassigned = kind != "transfer" && find.unassigned, rent = kind != "transfer" && find.rent,
                    advanced = adv.copy(categories = emptySet(), omitBudget = false, omitStats = false, side = 0))
            }
        }
    }
    LocalStrip {
        LocalChip("折合 ${book.currency}", !adv.original) { find = find.copy(advanced = adv.copy(original = false)) }
        LocalChip("原币金额", adv.original) { find = find.copy(advanced = adv.copy(original = true)) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LocalField("最低金额", min, Modifier.weight(1f), 16, KeyboardType.Decimal) { min = it }
        LocalField("最高金额", max, Modifier.weight(1f), 16, KeyboardType.Decimal) { max = it }
    }
    if (!valid) Notice("请核对金额上下限，最多保留四位小数。", true)
    val codes = remember(book) { book.entries.map { it.currency }.distinct().sorted() }
    if (codes.size > 1) LocalStrip {
        LocalChip("全部币种", adv.currency.isBlank()) { find = find.copy(advanced = adv.copy(currency = "")) }
        codes.forEach { code -> LocalChip(code, adv.currency == code) { find = find.copy(advanced = adv.copy(currency = code)) } }
    }
    if (adv.original && codes.size > 1 && adv.currency.isEmpty()) Small("原币区间会比较各币种原始数值。可指定单一币种。", lines = 3)
    FilterResources(book, find) { find = it }
    if (find.kind != "transfer") LocalToggle("仅显示租金", find.rent) { find = find.copy(rent = it) }
    FilterChoice("附件", find.onlyReceipts, adv.withoutImage, "有", "无") {
        find = find.copy(onlyReceipts = it == 1, advanced = adv.copy(withoutImage = it == 2))
    }
    FilterChoice("备注", adv.noted == 1, adv.noted == 2, "有", "无") { find = find.copy(advanced = adv.copy(noted = it)) }
    if (find.kind != "transfer") FilterChoice("统计", find.stats, adv.omitStats, "计入", "不计入") {
        find = find.copy(stats = it == 1, advanced = adv.copy(omitStats = it == 2))
    }
    if (find.kind.isBlank() || find.kind == "expense") FilterChoice("预算", find.budget, adv.omitBudget, "计入", "不计入") {
        find = find.copy(budget = it == 1, advanced = adv.copy(omitBudget = it == 2))
    }
    BeeAction("应用筛选", Modifier.fillMaxWidth(), enabled = valid) { apply() }
    BeeAction("清除全部筛选", Modifier.fillMaxWidth(), Panel, Print) { ui.flow(BeeFind()) }
}

@Composable
private fun BeeDateBound(label: String, date: LocalDate, empty: LocalDate, today: LocalDate, m: Modifier, update: (LocalDate) -> Unit) {
    Column(m) {
        if (date == empty) {
            val context = LocalContext.current
            BeeAction(if (label == "起") "设置开始日期" else "设置截止日期", Modifier.fillMaxWidth(), Panel, Print) {
                DatePickerDialog(context, { _, year, month, day ->
                    if (year in 1900..2200) update(LocalDate.of(year, month + 1, day))
                }, today.year, today.monthValue - 1, today.dayOfMonth).apply {
                    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    show()
                }
            }
        } else {
            LocalDay(label, date, Modifier.fillMaxWidth(), update)
            LocalChip("不限${label}日") { update(empty) }
        }
    }
}

@Composable
private fun FilterChoice(label: String, yes: Boolean, no: Boolean, positive: String, negative: String, choose: (Int) -> Unit) {
    LocalStrip {
        Small(label)
        listOf("不限", positive, negative).forEachIndexed { i, name ->
            LocalChip(name, i == (if (yes) 1 else if (no) 2 else 0)) { choose(i) }
        }
    }
}

@Composable
private fun FilterResources(book: BeeBookData, find: BeeFind, set: (BeeFind) -> Unit) {
    val a = find.advanced
    var show by remember { mutableStateOf("") }
    fun toggle(name: String) { show = if (show == name) "" else name }
    LocalPair("账户", if (find.unassigned) "未指定" else a.accounts.joinToString("、").ifBlank { "不限" }) { toggle("accounts") }
    if (show == "accounts") {
        LocalStrip {
            LocalChip("不限", a.accounts.isEmpty() && !find.unassigned) { set(find.copy(unassigned = false, advanced = a.copy(accounts = emptySet(), side = 0))) }
            if (find.kind != "transfer") LocalChip("未指定", find.unassigned) {
                set(find.copy(unassigned = true, advanced = a.copy(accounts = emptySet(), side = 0)))
            }
        }
        LocalChoices(book.accounts, { it.name + if (it.hidden) " · 隐藏" else "" }, { it.name in a.accounts }, { it.color }) {
            set(find.copy(unassigned = false, advanced = a.copy(accounts = a.accounts.beeToggle(it.name))))
        }
        if (a.accounts.isNotEmpty() && (find.kind.isEmpty() || find.kind == "transfer")) {
            FilterChoice("方向", a.side == 1, a.side == 2, "记入或转出", "转入") { set(find.copy(advanced = a.copy(side = it))) }
        }
    }
    if (find.kind != "transfer") {
        LocalPair("分类", if (find.uncategorized) "未分类" else a.categories.joinToString("、") {
            it.second.ifBlank { "未分类" }
        }.ifBlank { "不限" }) {
            toggle("groups")
        }
        if (show == "groups") {
            LocalStrip {
                LocalChip("不限", a.categories.isEmpty() && !find.uncategorized) { set(find.copy(uncategorized = false, advanced = a.copy(categories = emptySet()))) }
                LocalChip("未分类", find.uncategorized) { set(find.copy(uncategorized = true, advanced = a.copy(categories = emptySet()))) }
            }
            LocalChoices(book.categories.filter { find.kind.isBlank() || it.kind == find.kind },
                { (if (it.kind == "income") "收 · " else "支 · ") + it.label }, { (it.kind to it.name) in a.categories }, { it.color }, 2) {
                set(find.copy(uncategorized = false, advanced = a.copy(categories = a.categories.beeToggle(it.kind to it.name))))
            }
            if (a.categories.isNotEmpty()) LocalToggle("包含子分类", a.children) { set(find.copy(advanced = a.copy(children = it))) }
        }
    }
    LocalPair("标签", if (a.untagged) "无标签" else a.tags.joinToString("、").ifBlank { "不限" }) { toggle("tags") }
    if (show == "tags") {
        LocalStrip {
            LocalChip("不限", a.tags.isEmpty() && !a.untagged) { set(find.copy(advanced = a.copy(tags = emptySet(), untagged = false))) }
            LocalChip("无标签", a.untagged) { set(find.copy(advanced = a.copy(tags = emptySet(), untagged = true))) }
        }
        LocalChoices(book.tags, { it.name }, { it.name in a.tags }, { it.color }) {
            set(find.copy(advanced = a.copy(tags = a.tags.beeToggle(it.name), untagged = false)))
        }
        if (a.tags.size > 1) LocalToggle("必须同时具备所选标签", a.everyTag) {
            set(find.copy(advanced = a.copy(everyTag = it)))
        }
    }
}
