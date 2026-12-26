package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.ui.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit

private data class BatchChange(
    val action: String,
    val category: String = "",
    val wallet: String? = null, val incoming: Boolean = false,
    val labels: List<String> = emptyList(), val tagMode: Int = 0,
    val note: String = "", val noteMode: Int = 0,
    val stats: Int = 0, val budget: Int = 0,
    val date: LocalDate? = null, val shift: Boolean = false, val attachments: Boolean = false,
) {
    fun apply(library: BeeLibrary, selected: List<BeeRow>): Pair<BeeLibrary, String> {
        val source = library.active
        val ids = selected.mapTo(hashSetOf()) { it.id }
        require(ids.isNotEmpty())
        val firstDay = selected.minOf { it.day }
        val delta = date?.let { ChronoUnit.DAYS.between(firstDay, it) } ?: 0
        fun whenChanged(row: BeeRow) = when {
            date == null -> row.date
            shift -> row.date.plusDays(delta)
            else -> date.atTime(row.date.toLocalTime())
        }
        val picked = labels.toSet()
        val values = when (action) {
            "删除" -> source.entries.filterNot { it.id in ids }
            "复制" -> {
                val wallets = source.accounts.associateBy { it.name }
                require(selected.none { it.usesHiddenWallet(wallets) }) {
                    "所选流水涉及隐藏账户。请先恢复对应账户，或移除相关流水再复制。"
                }
                require(library.books.sumOf { it.entries.size } + ids.size <= BEE_ROWS_LIMIT) { "复制后流水将超过本机容量。" }
                require(!attachments || selected.sumOf { it.receipt?.encodedSize ?: 0L } <= library.receiptCapacity()) {
                    "复制后附件将超过本机共享容量，请取消复制附件或减少选中的流水。"
                }
                source.entries + selected.map {
                    it.copy(id = beeId(), date = whenChanged(it), receipt = it.receipt.takeIf { attachments })
                }
            }
            else -> source.entries.map { row ->
                if (row.id !in ids) row else when (action) {
                    "分类" -> row.copy(category = category)
                    "账户" -> {
                        val name = requireNotNull(wallet) { "请选择目标账户。" }
                        require(!row.transfer || name.isNotEmpty()) { "转账不能取消账户。" }
                        require(!row.transfer || (if (incoming) row.account else row.toAccount) != name) {
                            "存在转入与转出账户相同的流水，请重新选择。"
                        }
                        if (incoming) row.copy(toAccount = name) else row.copy(account = name)
                    }
                    "标签" -> {
                        val tags = when (tagMode) {
                            0 -> (row.tags + labels).distinct()
                            1 -> row.tags.filterNot { it in picked }
                            2 -> labels
                            else -> emptyList()
                        }
                        require(tags.size <= 32) { "部分流水会超过 32 个标签，请减少标签。" }
                        row.copy(tags = tags)
                    }
                    "备注" -> {
                        val value = when (noteMode) {
                            0 -> note
                            1 -> listOf(row.note, note).filter { it.isNotBlank() }.joinToString(" ")
                            2 -> listOf(note, row.note).filter { it.isNotBlank() }.joinToString(" ")
                            else -> ""
                        }
                        require(value.length <= 1024) { "部分流水的备注会超过 1024 字，请缩短内容。" }
                        row.copy(note = value)
                    }
                    "统计与预算" -> row.copy(
                        noStats = if (stats == 0 || row.transfer) row.noStats else stats == 2,
                        noBudget = if (budget == 0 || !row.expense) row.noBudget else budget == 2,
                    )
                    "日期" -> row.copy(date = whenChanged(row))
                    else -> error("未知批量操作")
                }
            }
        }
        val count = if (action == "删除" || action == "复制") ids.size
            else source.entries.indices.count { values[it] != source.entries[it] }
        require(count > 0) { "没有需要变更的流水，请调整设置。" }
        val next = library.replacing(source.copy(entries = values))
        require(values.all { it.day.year in 1900..2200 }) { "移动后的日期超出允许范围。" }
        try { next.validate() } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("请检查账户币种、附件容量及关联资料。整批尚未写入。")
        }
        val details = when (action) {
            "分类" -> "统一设为「$category」。"
            "账户" -> (if (incoming) "转入" else "记入或转出") + "账户改为「${wallet.orEmpty().ifBlank { "未指定" }}」。折算金额保持原值。"
            "标签" -> listOf("追加", "移除", "替换为", "清空")[tagMode] + "标签" + labels.joinToString("、") + "。"
            "备注" -> listOf("替换", "末尾追加", "开头添加", "清空")[noteMode] + "备注。"
            "统计与预算" -> "统计${flag(stats)}，预算${flag(budget)}。"
            "日期" -> if (shift) "整体平移 $delta 天。" else "日期改为 $date，保留原时间。"
            "复制" -> "原流水保留，副本会重新计入账户和报表。" +
                (if (attachments) "连同 ${selected.sumOf { it.receipt.imageCount }} 张小票一起复制。" else "不复制小票。")
            else -> "随附的 ${selected.sumOf { it.receipt.imageCount }} 张小票将一同移除，删除无法撤销。"
        }
        return next to "$details\n「${source.name}」共有 $count 笔受影响，保存后将重新汇总余额、收支和预算。"
    }

    private fun flag(value: Int) = listOf("不变", "计入", "不计入")[value]
}

@Composable
internal fun LocalBatch(ui: BeeLocalState) {
    val library = ui.data
    val book = library.active
    val ids = ui.selection
    val chosen = remember(book, ids) { book.entries.filter { it.id in ids } }
    if (chosen.isEmpty() || chosen.size != ids.size) {
        Notice("部分流水已变化，请重新选择。", true)
        return
    }
    val summary = remember(chosen) { chosen.beeFigures() }
    val kind = remember(chosen) { chosen.map { it.kind }.distinct().singleOrNull() }
    val expense = chosen.count { it.expense }
    val transfers = chosen.count { it.transfer }
    Strong("已选 ${chosen.size} 笔 · 转账 $transfers 笔", 17)
    LocalPair("计入统计", "+${ui.mask(summary.income)}   −${ui.mask(summary.expense)}")
    if (ui.hidden) { Notice("请先显示金额并核对流水，再进行批量管理。"); return }
    var operation by remember { mutableStateOf("") }
    val actions = listOf("分类", "账户", "标签", "备注", "统计与预算", "日期", "复制", "跨账本", "删除")
    LocalGrid(actions) { name, m ->
        LocalChip(name, operation == name, m, if (name == "删除") 1 else 3) {
            if (name == "跨账本") ui.open(BeePane.Move(ids))
            else { operation = name; ui.problem = "" }
        }
    }
    if (operation.isEmpty()) {
        if (chosen.size == 1) BeeAction("编辑所选流水", Modifier.fillMaxWidth()) { ui.open(BeePane.Edit(chosen.single())) }
        Small("仅修改所选流水。周期规则、未选中的收支和附件保持原样。", lines = 3)
        return
    }
    key(operation) {
        var draft by remember { mutableStateOf(BatchChange(action = operation,
            date = if (operation == "日期" || operation == "复制") ui.today else null)) }
        var ready = true
        val scope = rememberCoroutineScope()
        var working by remember { mutableStateOf(false) }
        when (operation) {
            "分类" -> {
                ready = draft.category.isNotEmpty()
                if (kind == "expense" || kind == "income") {
                    LocalChoices(book.categories.filter { it.kind == kind }, { it.label }, { draft.category == it.name }, { it.color }) {
                        draft = draft.copy(category = it.name)
                    }
                } else Notice("请只选择同一类型的收入或支出。转账不能修改分类。")
            }
            "账户" -> {
                val byName = remember(book) { book.accounts.associateBy { it.name } }
                if (transfers == chosen.size) LocalStrip {
                    LocalChip("转出账户", !draft.incoming) { draft = draft.copy(incoming = false, wallet = null) }
                    LocalChip("转入账户", draft.incoming) { draft = draft.copy(incoming = true, wallet = null) }
                }
                val code = chosen.map { if (draft.incoming) byName.getValue(it.toAccount).currency else it.currency }
                    .distinct().singleOrNull()
                val denied = chosen.filter { it.transfer }.map { if (draft.incoming) it.account else it.toAccount }.toSet()
                if (code == null) Notice("所选原币不同，请先按币种或账户筛选，再批量修改。")
                else {
                    Small("只显示同币种的可用账户，转账会排除另一端。混选时仅修改记入和转出账户。", lines = 4)
                    LocalChoices(book.accounts.filter { it.currency == code && !it.hidden && it.name !in denied },
                        { "${it.name} · $code" }, { it.name == draft.wallet }, { it.color }, 2) { draft = draft.copy(wallet = it.name) }
                }
                if (transfers == 0) LocalChip("取消账户关联", draft.wallet == "") { draft = draft.copy(wallet = "") }
                ready = draft.wallet != null
            }
            "标签" -> {
                LocalStrip {
                    listOf("追加", "移除", "替换全部", "清空").forEachIndexed { index, name ->
                        LocalChip(name, draft.tagMode == index) { draft = draft.copy(tagMode = index, labels = emptyList()) }
                    }
                }
                if (draft.tagMode != 3) {
                    ready = draft.labels.isNotEmpty()
                    LocalChoices(book.tags, { it.name }, { it.name in draft.labels }, { it.color }) {
                        draft = draft.copy(labels = draft.labels.toSet().beeToggle(it.name).toList())
                    }
                    if (book.tags.isEmpty()) Small("请先在标签页创建标签。")
                }
            }
            "备注" -> {
                LocalStrip {
                    listOf("替换全部", "末尾追加", "开头添加", "清空").forEachIndexed { index, name ->
                        LocalChip(name, draft.noteMode == index) { draft = draft.copy(noteMode = index) }
                    }
                }
                if (draft.noteMode != 3) {
                    LocalField("新备注", draft.note, limit = 1024) { draft = draft.copy(note = it) }
                    ready = draft.note.isNotBlank()
                }
            }
            "统计与预算" -> {
                Small("统计只影响收入和支出，预算只影响支出，转账保持不变。", lines = 3)
                if (transfers < chosen.size) BatchFlags("统计", draft.stats) { draft = draft.copy(stats = it) }
                if (expense > 0) BatchFlags("预算", draft.budget) { draft = draft.copy(budget = it) }
                ready = draft.stats != 0 || draft.budget != 0
            }
            "日期", "复制" -> {
                val date = draft.date
                if (operation == "复制") {
                    val blocked = remember(book, chosen) {
                        val wallets = book.accounts.associateBy { it.name }
                        chosen.count { it.usesHiddenWallet(wallets) }
                    }
                    if (blocked > 0) {
                        ready = false
                        Notice("其中 $blocked 笔涉及隐藏账户。请先恢复对应账户，或移除相关流水再复制。", true)
                    }
                    LocalToggle("使用原日期", date == null) { draft = draft.copy(date = if (it) null else ui.today) }
                    val pictures = remember(chosen) { chosen.sumOf { it.receipt.imageCount } }
                    if (pictures > 0) LocalToggle("同时复制 $pictures 张小票", draft.attachments) {
                        draft = draft.copy(attachments = it)
                    }
                }
                if (date != null) {
                    if (chosen.size > 1) LocalToggle("按最早一笔整体平移，保留间隔", draft.shift) { draft = draft.copy(shift = it) }
                    LocalDay(if (draft.shift) "起始日" else "统一日期", date) { draft = draft.copy(date = it) }
                }
                Small("保留每笔的时分秒。复制会使用新单号，原始收支和转账不会被替换。", lines = 3)
            }
            "删除" -> Notice("即将永久移除所选流水和附件。已同步的记录仍可能在下次合并时返回。", true)
        }
        BeeAction(if (working) "核对中…" else "核对批量$operation", Modifier.fillMaxWidth(),
            color = if (operation == "删除") Copper else Navy, enabled = ready && !working && !ui.busy) {
            val frozen = draft
            working = true
            ui.problem = ""
            scope.launch {
                val result = withContext(Dispatchers.Default) { runCatching { frozen.apply(library, chosen) } }
                working = false
                if (draft == frozen && ui.data.revision == library.revision) {
                    result.onSuccess { (next, question) ->
                        ui.confirm(question) { ui.save(next, "批量${frozen.action}已完成") }
                    }.onFailure {
                        ui.problem = if (it is IllegalArgumentException) it.message ?: "请核对批量修改内容。"
                            else "无法完成批量处理，尚未写入。"
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchFlags(label: String, selected: Int, choose: (Int) -> Unit) {
    LocalStrip {
        Small(label)
        listOf("保持", "计入", "不计入").forEachIndexed { index, name ->
            LocalChip(name, index == selected) { choose(index) }
        }
    }
}
