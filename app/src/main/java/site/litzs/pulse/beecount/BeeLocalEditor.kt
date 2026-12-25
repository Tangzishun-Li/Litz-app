package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** Evaluate a short arithmetic expression without running a script or converting through Double. */
private fun beeCalculate(input: String): Long? {
    val text = input.replace("×", "*").replace("÷", "/").replace("−", "-").trim()
    if (text.length !in 1..60) return null
    var index = 0
    fun number(): BigDecimal {
        val first = index
        while (index < text.length && text[index] in "0123456789.") index++
        val decimal = text.substring(first, index).toBigDecimal()
        require(decimal.scale() <= 4 && decimal.precision() <= 15)
        return decimal
    }
    fun term(): BigDecimal {
        var result = number()
        while (index < text.length && text[index] in "*/") {
            val symbol = text[index++]
            val operand = number()
            result = if (symbol == '*') result.multiply(operand) else result.divide(operand, 12, RoundingMode.HALF_UP)
        }
        return result
    }
    return runCatching {
        var result = term()
        while (index < text.length) {
            val operator = text[index++]
            require(operator in "+-")
            val right = term()
            result = if (operator == '+') result + right else result - right
        }
        beeUnits(result.setScale(4, RoundingMode.HALF_UP).toPlainString())?.takeIf { it > 0 }
    }.getOrNull()
}

private class LocalDraft(val edit: BeePane.Edit, private val book: BeeBookData) {
    val original = edit.rule?.template ?: edit.row
    val editing = !edit.repeat && original != null && book.entries.any { it.id == original.id }
    val id = original?.id ?: beeId()
    private val recent = book.entries.sortedByDescending { it.date }
    private val seed = original?.date ?: LocalDateTime.now().withSecond(0).withNano(0)
    var kind by mutableStateOf(original?.kind ?: "expense")
    var expression by mutableStateOf(original?.let { beePlain(it.amount) }.orEmpty())
    var day by mutableStateOf(edit.rule?.next ?: edit.day ?: seed.toLocalDate())
    var time by mutableStateOf(seed.toLocalTime())
    var account by mutableStateOf(original?.account ?: recent.firstOrNull()?.account.orEmpty())
    var toAccount by mutableStateOf(original?.toAccount.orEmpty())
    var category by mutableStateOf(original?.category ?: edit.category)
    var currency by mutableStateOf(original?.currency ?: source?.currency ?: book.currency)
    var rate by mutableStateOf(original?.let {
        it.baseAmount.toBigDecimal().divide(it.amount.toBigDecimal(), 10, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
    } ?: source?.rate.orEmpty())
    var targetValue by mutableStateOf(original?.takeIf { it.transfer }?.let { beePlain(it.toAmount) }.orEmpty())
    var labels by mutableStateOf(original?.tags.orEmpty())
    var note by mutableStateOf(original?.note ?: edit.note)
    var noStats by mutableStateOf(original?.noStats ?: false)
    var noBudget by mutableStateOf(original?.noBudget ?: false)
    var frequency by mutableStateOf(edit.rule?.frequency ?: "每月")
    var until by mutableStateOf(edit.rule?.until)
    var receipt by mutableStateOf(original?.receipt)
    var reading by mutableStateOf(false)
    var active by mutableStateOf(edit.rule?.active ?: true)
    val transfer get() = kind == "transfer"
    val source: BeeWallet? get() = book.accounts.firstOrNull { it.name == account }
    val target: BeeWallet? get() = book.accounts.firstOrNull { it.name == toAccount }
    val amount get() = beeCalculate(expression)
    val converted: Long? get() {
        val native = amount ?: return null
        if (currency == book.currency) return native
        if (original != null && native == original.amount && currency == original.currency &&
            rate == original.baseAmount.toBigDecimal().divide(original.amount.toBigDecimal(), 10, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString()) return original.baseAmount
        return runCatching { beeConverted(native, rate) }.getOrNull()?.takeIf { it in 1..BEE_MONEY_LIMIT }
    }

    fun chooseAccount(wallet: BeeWallet?) {
        account = wallet?.name.orEmpty()
        if (account == toAccount) toAccount = ""
        currency = wallet?.currency ?: book.currency
        rate = wallet?.rate.orEmpty()
        targetValue = ""
    }

    fun row(): BeeRow {
        val value = requireNotNull(amount) { "请填写大于零的金额，最多四位小数。" }
        require(beeCurrency(currency)) { "请填写有效的三位币种代码。" }
        val base = requireNotNull(converted) { "请核对汇率和折算金额。" }
        require(day.year in 1900..2200) { "请核对记账日期。" }
        require(transfer || category.isNotBlank()) { "请选择分类。" }
        require(!transfer || source != null && target != null && account != toAccount) { "请先添加并选择两个不同账户。" }
        val incoming = when {
            !transfer -> 0L
            target?.currency == currency -> value
            else -> requireNotNull(beeUnits(targetValue)?.takeIf { it > 0 }) { "请填写对方账户实际收到的金额。" }
        }
        val limit = until
        require(!edit.repeat || limit == null || day <= limit) { "结束日期不能早于下次记账日期。" }
        return BeeRow(kind = kind, amount = value, currency = currency, date = day.atTime(time),
            id = id, baseAmount = base, category = if (transfer) "" else category.trim(), account = account,
            toAccount = if (transfer) toAccount else "", toAmount = incoming, tags = labels,
            note = note.trim(), noStats = transfer || noStats, noBudget = transfer || noBudget,
            receipt = if (edit.repeat) null else receipt)
    }

    fun submit(ui: BeeLocalState, again: Boolean) {
        if (ui.busy || reading) return
        val row = try { row() } catch (e: IllegalArgumentException) {
            ui.problem = e.message ?: "请核对输入。"
            return
        }
        val groups = if (!transfer && book.categories.none { it.name == row.category && it.kind == kind })
            book.categories + BeeCategory(row.category, kind) else book.categories
        val tags = book.tags + labels.filter { name -> book.tags.none { it.name == name } }.map { BeeLocalTag(it) }
        val enriched = book.copy(categories = groups, tags = tags)
        if (edit.repeat) {
            val previous = edit.rule
            val rule = BeePeriodical(
                template = row, frequency = frequency, next = day, active = active, until = until,
                id = previous?.id ?: beeId(), anchor = if (previous != null && day == previous.next &&
                    frequency == previous.frequency) previous.anchor else day.dayOfMonth,
            )
            val rules = if (previous == null) book.schedules + rule else book.schedules.map { if (it.id == rule.id) rule else it }
            val next = enriched.copy(schedules = rules).settle(LocalDateTime.now())
            val count = next.entries.size - book.entries.size
            ui.update(next, if (count > 0) "周期已保存，已补记 $count 笔" else "周期记账已保存")
        } else {
            val entries = if (editing) book.entries.map { if (it.id == row.id) row else it } else book.entries + row
            ui.update(enriched.copy(entries = entries), if (editing) "已更新流水" else "已记入「${book.name}」") {
                if (again) ui.open(BeePane.Edit(day = day))
            }
        }
    }
}

@Composable
internal fun LocalEditor(ui: BeeLocalState, edit: BeePane.Edit) {
    val book = ui.book
    val draft = remember(edit) { LocalDraft(edit, book) }
    val transfer = draft.transfer
    val amount = draft.amount
    val source = draft.source
    val target = draft.target
    val currency = draft.currency
    var pad by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyUp && event.key == Key.Enter && event.isCtrlPressed) {
                draft.submit(ui, false)
                true
            } else false
        }, verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        LocalGrid(listOf("expense" to "支出", "income" to "收入", "transfer" to "转账")) { (kind, title), mod ->
            LocalChip(title, draft.kind == kind, mod, when (kind) { "income" -> 3; "expense" -> 1; else -> 2 }) {
                if (draft.kind != kind) {
                    draft.kind = kind
                    draft.category = ""
                    draft.noStats = false
                    draft.noBudget = false
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LocalField("金额 · $currency", draft.expression, Modifier.weight(1f), 60, KeyboardType.Decimal) { draft.expression = it }
            LocalChip("计算", pad) { pad = !pad }
        }
        if (pad) {
            LocalGrid(listOf("7","8","9","÷","4","5","6","×","1","2","3","−","0",".","=","+"), 4) { key, mod ->
                LocalChip(key, modifier = mod, color = if (key in listOf("÷","×","−","+","=")) 3 else 0) {
                    if (key == "=") {
                        if (amount != null) draft.expression = beePlain(amount)
                        else ui.problem = "请核对算式。"
                    } else if (draft.expression.length < 60) draft.expression += key
                }
            }
            LocalStrip {
                LocalChip("清空", color = 1) { draft.expression = "" }
                LocalChip("退一位", color = 2) { draft.expression = draft.expression.dropLast(1) }
                if (amount != null) Strong("= " + beePlain(amount), 17, Tide)
            }
        }
        if (!transfer) LocalChooseCategory(book, draft)
        Small(if (transfer) "转出账户" else "记入账户")
        LocalStrip {
            if (!transfer) LocalChip("不指定", source == null) { draft.chooseAccount(null) }
            book.accounts.forEach { wallet ->
                LocalChip("${wallet.name} · ${wallet.currency}", wallet.name == draft.account, color = wallet.color,
                    icon = wallet.icon) { draft.chooseAccount(wallet) }
            }
        }
        if (transfer) {
            if (book.accounts.size < 2) Notice("请先到资产页添加两个账户，再选择转出和转入账户。")
            Small("转入账户")
            LocalStrip {
                book.accounts.filterNot { it == source }.forEach { wallet ->
                    LocalChip("${wallet.name} · ${wallet.currency}", wallet.name == draft.toAccount, color = wallet.color,
                        icon = wallet.icon) { draft.toAccount = wallet.name; draft.targetValue = "" }
                }
            }
            if (target != null && target.currency != currency) {
                LocalField("实际到账 · ${target.currency}", draft.targetValue, type = KeyboardType.Decimal) { draft.targetValue = it }
            }
        } else if (source == null) {
            var multi by remember { mutableStateOf(currency != book.currency) }
            LocalChip(if (multi) "恢复账本币种" else "使用其他币种", color = 2) {
                multi = !multi
                draft.currency = book.currency
                draft.rate = ""
            }
            if (multi) LocalCurrency(currency) { draft.currency = it; draft.rate = "" }
        }
        if (currency != book.currency) {
            LocalField("每 1 $currency 折合 ${book.currency}", draft.rate, type = KeyboardType.Decimal) { draft.rate = it }
            draft.converted?.let { Strong("本笔折合 " + ui.mask(it), 15, Tide) }
            Small("按本笔汇率保存，后续改动账户汇率不会重算历史收支。", lines = 3)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LocalDay(if (edit.repeat) "下次" else "日期", draft.day, Modifier.weight(1f)) { draft.day = it }
            LocalClock(draft.time) { draft.time = it }
        }
        if (edit.repeat) {
            Options(beeFrequencies, beeFrequencies.indexOf(draft.frequency)) { draft.frequency = beeFrequencies[it] }
            LocalToggle("启用自动入账", draft.active) { draft.active = it }
            LocalToggle("指定结束日", draft.until != null) { draft.until = if (it) draft.day.plusMonths(1) else null }
            draft.until?.let { end -> LocalDay("截至", end) { draft.until = it } }
            val due = draft.day.atTime(draft.time)
            if (draft.active && due <= LocalDateTime.now()) {
                Notice("计划已到期。保存会从 ${draft.day} 起补记，每轮每项最多 366 笔。", true)
            }
            Small("仅记入本机账本，绝不会发起扣款。暂停后重新启用会补记到期流水，请先核对下次日期。", lines = 5)
        }
        LocalChooseTags(book, draft)
        LocalField("备注", draft.note, limit = 1_024) { draft.note = it }
        if (!edit.repeat) LocalReceiptPicker(draft.receipt, { draft.reading = it }) { draft.receipt = it }
        if (!transfer) {
            LocalToggle("不计入统计", draft.noStats) { draft.noStats = it }
            if (draft.kind == "expense") LocalToggle("不计入预算", draft.noBudget) { draft.noBudget = it }
        }
        Small("保存到本机 · ${book.name} · Ctrl + Enter", lines = 3)
        BeeAction(if (edit.repeat) "确认保存周期" else if (draft.editing) "保存修改" else "确认记入本机",
            Modifier.fillMaxWidth(), color = Tide, enabled = !ui.busy && !draft.reading) { draft.submit(ui, false) }
        if (!edit.repeat && !draft.editing) BeeAction("保存并继续", Modifier.fillMaxWidth(), Panel, Print,
            enabled = !ui.busy && !draft.reading) { draft.submit(ui, true) }
    }
}

@Composable
private fun LocalChooseCategory(book: BeeBookData, draft: LocalDraft) {
    val kind = draft.kind
    val options = book.categories.filter { it.kind == kind }
    var parent by remember(kind) { mutableStateOf(options.firstOrNull { it.name == draft.category }?.parent.orEmpty()) }
    val recent = remember(book, kind) {
        book.entries.asSequence().filter { it.kind == kind && it.category.isNotBlank() }.sortedByDescending { it.date }
            .map { it.category }.distinct().take(5).toList()
    }
    Small("分类 · " + draft.category.ifEmpty { "请选择" })
    if (recent.isNotEmpty()) LocalStrip {
        Small("最近")
        recent.forEach { category ->
            LocalChip(category, category == draft.category) {
                draft.category = category
                parent = options.firstOrNull { it.name == category }?.parent.orEmpty()
            }
        }
    }
    LocalGrid(options.filter { it.parent.isEmpty() }) { cat, m ->
        LocalChip(cat.name, cat.name == draft.category || cat.name == parent, m, cat.color, cat.icon) {
            parent = cat.name
            draft.category = cat.name
        }
    }
    if (parent.isNotEmpty()) LocalGrid(options.filter { it.parent == parent }) { cat, m ->
        LocalChip(cat.name, cat.name == draft.category, m, cat.color) { draft.category = cat.name }
    }
    LocalField("或输入新分类", draft.category) { draft.category = it }
}

@Composable
private fun LocalChooseTags(book: BeeBookData, draft: LocalDraft) {
    var tag by remember { mutableStateOf("") }
    Small("标签 · 可多选")
    LocalStrip {
        (book.tags.map { it.name } + draft.labels).distinct().forEach { name ->
            LocalChip(name, name in draft.labels, color = book.tags.find { it.name == name }?.color ?: 3) {
                draft.labels = if (name in draft.labels) draft.labels - name
                else if (draft.labels.size < 32) draft.labels + name else draft.labels
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LocalField("新标签", tag, Modifier.weight(1f)) { tag = it }
        LocalChip("添加") {
            if (tag.isNotBlank() && draft.labels.size < 32) {
                draft.labels = (draft.labels + tag.trim()).distinct()
                tag = ""
            }
        }
    }
}
