package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.ui.*

private data class MovePreview(
    val next: BeeLibrary,
    val moved: List<BeeRow>,
    val skipped: List<BeeRow>,
    val similar: Int,
    val mappings: List<String>,
    val additions: List<String>,
    val warnings: List<String>,
)

private fun freeName(name: String, inUse: (String) -> Boolean): String {
    if (!inUse(name)) return name
    var i = 1
    while (true) {
        val suffix = " · 移入 ${i++}"
        val value = name.take(64 - suffix.length).trimEnd() + suffix
        if (!inUse(value)) return value
    }
}

// Work with a single immutable library revision. The preview is the exact object
// passed to the vault. A stale revision can never apply only one half of a move.
private fun BeeLibrary.prepareMove(targetId: String, ids: Set<String>, choices: Map<String, String>): MovePreview {
    val source = active
    val target = books.single { it.id == targetId }
    require(target.id != source.id && source.currency == target.currency)
    val requested = source.entries.filter { it.id in ids }
    require(requested.size == ids.size && ids.isNotEmpty())
    val usedIds = target.entries.mapTo(hashSetOf()) { it.id }
    val knownImports = target.entries.mapNotNullTo(hashSetOf()) { beeImportKey(it.id) }
    if (requested.any { beeImportKey(it.id) != null }) {
        usedIds.forEach { knownImports.add(beeDigest("litz|$it").take(32)) }
    }
    val (skipped, candidates) = requested.partition {
        it.id in usedIds || knownImports.isNotEmpty() &&
            (beeImportKey(it.id)?.let(knownImports::contains) == true || beeDigest("litz|${it.id}").take(32) in knownImports)
    }
    val incoming = candidates.mapTo(hashSetOf()) { it.id }
    val wallets = target.accounts.associateBy { it.name }.toMutableMap()
    val sourceWallets = source.accounts.associateBy { it.name }
    val mappings = linkedSetOf<String>()
    val added = linkedSetOf<String>()
    val warnings = linkedSetOf<String>()
    val accountMap = mutableMapOf<String, String>()
    fun link(name: String): String {
        if (name.isEmpty()) return ""
        return accountMap.getOrPut(name) {
            val old = sourceWallets.getValue(name)
            val same = target.accounts.firstOrNull { it.name == name }
            val chosen = choices[name]
            val match = when {
                chosen == "" -> null
                chosen != null -> target.accounts.single { it.name == chosen && !it.hidden && it.currency == old.currency }
                same != null && !same.hidden && old.currency == same.currency && old.type == same.type -> same
                else -> null
            }
            if (match != null) {
                mappings.add("$name → ${match.name} · ${match.currency}")
                if (match.rate.toBigDecimal().compareTo(old.rate.toBigDecimal()) != 0)
                    warnings.add("$name 将采用目标账户折算率计算净资产，历史流水折合金额不变。")
                match.name
            } else {
                val title = freeName(name) { it in wallets || it != name && it in sourceWallets }
                if (same != null) warnings.add("目标账户「$name」已存在，单独建为「$title」，不合并余额。")
                wallets[title] = BeeWallet(name = title, currency = old.currency, type = old.type,
                    rate = old.rate, icon = old.icon, color = old.color)
                added.add("账户 $title · ${old.currency} · 初始余额 0")
                mappings.add("$name → $title · 新账户")
                title
            }
        }
    }
    val sourceGroups = source.categories.associateBy { it.kind to it.name }
    val groups = target.categories.associateBy { it.kind to it.name }.toMutableMap()
    val groupMap = mutableMapOf<Pair<String, String>, String>()
    fun classify(kind: String, name: String): String {
        if (name.isBlank()) return ""
        val key = kind to name
        groupMap[key]?.let { return it }
        val old = sourceGroups.getValue(key)
        val parent = classify(kind, old.parent)
        val same = groups[key]
        val title = if (same != null && same.parent == parent) name else {
            val free = freeName(name) { (kind to it) in groups || it != name && (kind to it) in sourceGroups }
            val category = old.copy(name = free, parent = parent, budget = 0L)
            groups[kind to free] = category
            added.add((if (kind == "income") "收入分类 " else "支出分类 ") + category.label)
            if (same != null) warnings.add("「${old.label}」在目标账本层级不同，将改用「${category.label}」。")
            free
        }
        groupMap[key] = title
        return title
    }
    val labels = target.tags.associateBy { it.name }.toMutableMap()
    val oldLabels = source.tags.associateBy { it.name }
    val moved = candidates.map { row ->
        val from = link(row.account)
        val to = link(row.toAccount)
        require(!row.transfer || from != to) { "转账两端不能映射到同一账户，请调整账户对应关系。" }
        row.tags.forEach { tag ->
            if (tag !in labels) {
                labels[tag] = oldLabels.getValue(tag)
                added.add("标签 $tag")
            }
        }
        row.copy(account = from, toAccount = to, category = classify(row.kind, row.category))
    }
    val existing = target.entries.mapTo(hashSetOf()) {
        it.copy(id = "", date = it.date.withNano(0), receipt = null)
    }
    val similar = moved.count { it.copy(id = "", date = it.date.withNano(0), receipt = null) in existing }
    if (similar > 0) warnings.add("目标已有 $similar 笔时间与内容相同但单号不同的流水。继续会保留两份。")
    val next = replacing(source.copy(entries = source.entries.filterNot { it.id in incoming }))
        .replacing(target.copy(entries = target.entries + moved, accounts = wallets.values.toList(),
            categories = groups.values.toList(), tags = labels.values.toList()))
    next.validate()
    return MovePreview(next, moved, skipped, similar, mappings.toList(), added.toList(), warnings.toList())
}

@Composable
internal fun LocalMove(ui: BeeLocalState, ids: Set<String>) {
    if (ui.hidden) { Notice("请先显示金额，再核对跨账本移动。"); return }
    val library = ui.data
    val source = library.active
    val targets = library.books.filter { it.id != source.id && it.currency == source.currency }
    Strong("从「${source.name}」移出 ${ids.size} 笔", 18, lines = 3)
    Small("仅在本机同本位币账本间移动。保留单号、原币金额、折合金额、时间、附件和统计设置。周期计划仍留在原账本。", lines = 6)
    if (targets.isEmpty()) {
        Notice("请先在账本页建立另一本 ${source.currency} 账本，再选择要移动的流水。")
        return
    }
    var targetId by remember(library.revision) { mutableStateOf("") }
    LocalChoices(targets, { it.name }, { it.id == targetId }, { it.color }, 2) { targetId = it.id }
    val target = targets.firstOrNull { it.id == targetId } ?: return
    var matches by remember(targetId) { mutableStateOf(emptyMap<String, String>()) }
    var configuring by remember(targetId) { mutableStateOf("") }
    val involved = remember(source, ids) {
        val names = source.entries.filter { it.id in ids }.flatMapTo(hashSetOf()) { listOf(it.account, it.toAccount) }
        source.accounts.filter { it.name in names }
    }
    if (involved.isNotEmpty()) {
        Section("账户对应")
        Small("优先沿用同名、同币种和同类型的可用账户。可逐个指定目标。新账户的初始余额为零。", lines = 5)
        LocalChoices(involved, { it.name }, { it.name == configuring }, { it.color }) {
            configuring = if (configuring == it.name) "" else it.name
        }
        val old = involved.firstOrNull { it.name == configuring }
        if (old != null) {
            Small("${old.name} · ${old.currency} 转至")
            LocalStrip {
                LocalChip("自动匹配", matches[old.name] == null) { matches = matches - old.name }
                LocalChip("新建独立账户", matches[old.name] == "") { matches = matches + (old.name to "") }
            }
            LocalChoices(target.accounts.filter { !it.hidden && it.currency == old.currency },
                { it.name + " · " + it.type }, { it.name == matches[old.name] }, { it.color }, 2) {
                matches = matches + (old.name to it.name)
            }
        }
    }
    // Key the entire review to the exact inputs. Never show an old commit button
    // while recalculating a different destination or wallet assignment.
    key(targetId, matches, library.revision, ids) {
        val snapshot = matches
        val reviewed by produceState<Result<MovePreview>?>(null) {
            value = withContext(Dispatchers.Default) { runCatching { library.prepareMove(target.id, ids, snapshot) } }
        }
        val result = reviewed
        if (result == null) {
            Small("正在核对单号、账户和分类…")
        } else {
            val plan = result.getOrNull()
            if (plan == null) {
                val conflict = result.exceptionOrNull()?.message?.takeIf { it.startsWith("转账两端") }
                Notice(conflict ?: "无法移动。请检查目标账本的账户、分类和标签容量，或减少所选流水。", true)
            } else MoveReview(ui, target, plan)
        }
    }
}

@Composable
private fun MoveReview(ui: BeeLocalState, target: BeeBookData, plan: MovePreview) {
    var agreed by remember { mutableStateOf(false) }
    var showRows by remember { mutableStateOf(false) }
    val moved = plan.moved
    val figures = moved.beeFigures()
    Section("移动预演")
    PanelBox {
        Strong("移入「${target.name}」${moved.size} 笔", 17, lines = 3)
        LocalPair("计入收入", ui.mask(figures.income), Tide)
        LocalPair("计入支出", ui.mask(figures.expense), Copper)
        LocalPair("转账", "${moved.count { it.transfer }} 笔")
        LocalPair("保留附件", "${moved.sumOf { it.receipt.imageCount }} 张")
        if (moved.isNotEmpty()) LocalPair("核对清单", if (showRows) "收起" else "展开") { showRows = !showRows }
    }
    if (showRows) MovePages(moved.map { "${beeStamp.format(it.date)} · ${it.title} · ${ui.mask(it.amount, it.currency)}" })
    if (plan.skipped.isNotEmpty()) {
        Notice("${plan.skipped.size} 笔单号相同或来自同一导入来源，将保留在原账本。不会覆盖目标已有流水。", true)
        MovePages(plan.skipped.map { "${beeStamp.format(it.date)} · ${it.title} · ${it.id}" })
    }
    if (moved.isEmpty()) return
    if (plan.mappings.isNotEmpty()) MovePages(plan.mappings)
    if (plan.additions.isNotEmpty()) {
        Small("新增 ${plan.additions.size} 项，已有分类及标签沿用目标样式，不带入分类预算。", lines = 4)
        MovePages(plan.additions)
    }
    if (plan.warnings.isNotEmpty()) {
        MovePages(plan.warnings, warning = true)
    }
    Notice("本次仅调整本机账本。不删除已同步的远端流水，若日后合并旧同步文件，移出的流水可能再次出现。")
    val caution = plan.warnings.isNotEmpty() || plan.skipped.isNotEmpty()
    if (caution) LocalToggle("已核对冲突并接受以上处理", agreed) { agreed = it }
    BeeAction("确认移动 ${moved.size} 笔", Modifier.fillMaxWidth(), enabled = !ui.busy && (!caution || agreed)) {
        if (plan.next.revision != ui.data.revision) {
            ui.problem = "账本已变化，请重新预演。"
        } else {
            ui.save(plan.next, "已移入「${target.name}」${moved.size} 笔，原账本保留冲突 ${plan.skipped.size} 笔")
        }
    }
}

@Composable
private fun MovePages(lines: List<String>, warning: Boolean = false) {
    var page by remember(lines) { mutableIntStateOf(0) }
    val end = (lines.size - 1).coerceAtLeast(0) / 8
    if (end > 0) LocalPager("${page + 1} / ${end + 1}", previous = { page = maxOf(0, page - 1) },
        next = { page = minOf(end, page + 1) }, focus = { page = 0 })
    lines.drop(page * 8).take(8).forEach { Small(it, if (warning) Copper else Print, lines = 8) }
}
