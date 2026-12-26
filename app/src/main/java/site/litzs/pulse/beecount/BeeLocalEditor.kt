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

private class LocalDraft(val edit: BeePane.Edit, private val book: BeeBookData, today: LocalDate) {
    val original = edit.rule?.template ?: edit.row
    val editing = !edit.repeat && !edit.duplicate && original != null && book.entries.any { it.id == original.id }
    val id = if (edit.duplicate) beeId() else original?.id ?: beeId()
    private val recent = book.entries.sortedByDescending { it.date }
    private val previous = edit.rule?.template ?: original?.takeIf { editing }
    val wallets = book.accounts.filter { !it.hidden || it.name == previous?.account || it.name == previous?.toAccount }
    private val available = wallets.mapTo(hashSetOf()) { it.name }
    val card = edit.repayment?.let { ref ->
        wallets.firstOrNull { it.name == ref.name && it.type == "信用卡" && !it.hidden && it.currency == ref.currency }
    }
    val payable = card?.let { -book.balances(today).getValue(it.name) }?.coerceAtLeast(0L)
    val funding = if (card == null) wallets else wallets.filter {
        it.name != card.name && !it.hidden && it.currency == card.currency
    }
    private var chosenAccount = original != null || card != null
    var needsAccount by mutableStateOf(original?.account?.let { it.isNotBlank() && it !in available } == true)
        private set
    private fun preferred(kind: String): String {
        val preset = wallets.firstOrNull {
            !it.hidden && ((kind == "expense" && it.defaultExpense) || (kind == "income" && it.defaultIncome))
        }
        return preset?.name ?: recent.firstOrNull { it.account.isBlank() || it.account in available }?.account.orEmpty()
    }
    private val seed = original?.date ?: LocalDateTime.now().withSecond(0).withNano(0)
    var kind by mutableStateOf(if (card != null) "transfer" else original?.kind ?: "expense")
    var expression by mutableStateOf(payable?.takeIf { it in 1..BEE_MONEY_LIMIT }?.let(::beePlain)
        ?: original?.takeUnless { edit.continueEntry }?.let { beePlain(it.amount) }.orEmpty())
    var day by mutableStateOf(edit.rule?.next ?: edit.day ?: seed.toLocalDate())
    var time by mutableStateOf(seed.toLocalTime())
    var account by mutableStateOf(when {
        card != null -> (funding.firstOrNull { it.defaultExpense && it.type !in setOf("信用卡", "贷款") }
            ?: funding.firstOrNull { it.type !in setOf("信用卡", "贷款") })?.name.orEmpty()
        original != null -> original.account.takeIf { it in available }.orEmpty()
        else -> preferred(kind)
    })
    var toAccount by mutableStateOf(card?.name ?: original?.toAccount?.takeIf { it in available }.orEmpty())
    var category by mutableStateOf(original?.category ?: edit.category)
    var currency by mutableStateOf(original?.currency ?: source?.currency ?: card?.currency ?: book.currency)
    var rate by mutableStateOf(original?.let {
        it.baseAmount.toBigDecimal().divide(it.amount.toBigDecimal(), 10, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
    } ?: source?.rate.orEmpty())
    var targetValue by mutableStateOf(original?.takeIf { it.transfer && !edit.continueEntry }?.let { beePlain(it.toAmount) }.orEmpty())
    var labels by mutableStateOf(original?.tags.orEmpty())
    var note by mutableStateOf(if (card != null) "信用卡还款" else original?.note ?: edit.note)
    var noStats by mutableStateOf(original?.noStats ?: false)
    var noBudget by mutableStateOf(original?.noBudget ?: false)
    var frequency by mutableStateOf(edit.rule?.frequency ?: "每月")
    var interval by mutableStateOf((edit.rule?.interval ?: 1).toString())
    var until by mutableStateOf(edit.rule?.until)
    var receipt by mutableStateOf(original?.receipt)
    var reading by mutableStateOf(false)
    var active by mutableStateOf(edit.rule?.active ?: true)
    val transfer get() = kind == "transfer"
    val source: BeeWallet? get() = wallets.firstOrNull { it.name == account }
    val target: BeeWallet? get() = wallets.firstOrNull { it.name == toAccount }
    val amount get() = beeCalculate(expression)
    val converted: Long? get() {
        val native = amount ?: return null
        if (currency == book.currency) return native
        if (!edit.continueEntry && original != null && native == original.amount && currency == original.currency &&
            rate == original.baseAmount.toBigDecimal().divide(original.amount.toBigDecimal(), 10, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString()) return original.baseAmount
        return runCatching { beeConverted(native, rate) }.getOrNull()?.takeIf { it in 1..BEE_MONEY_LIMIT }
    }

    fun changeKind(next: String) {
        if (kind == next) return
        kind = next
        category = ""
        noStats = false
        noBudget = false
        if (!transfer) { toAccount = ""; targetValue = "" }
        if (!chosenAccount) {
            val selected = preferred(next)
            if (selected != account) chooseAccount(wallets.firstOrNull { it.name == selected }, manual = false)
        }
    }

    fun chooseAccount(wallet: BeeWallet?, manual: Boolean = true) {
        if (manual) { chosenAccount = true; needsAccount = false }
        if (wallet != null && wallet.name == account) return
        account = wallet?.name.orEmpty()
        if (account == toAccount) toAccount = ""
        currency = wallet?.currency ?: book.currency
        rate = wallet?.rate.orEmpty()
        targetValue = ""
    }

    fun reverse() {
        val outgoing = source ?: return
        val incoming = target ?: return
        val oldAmount = amount
        val received = targetValue
        chooseAccount(incoming)
        toAccount = outgoing.name
        if (outgoing.currency != incoming.currency) {
            expression = received
            targetValue = oldAmount?.let(::beePlain).orEmpty()
        }
    }

    fun row(): BeeRow {
        val value = requireNotNull(amount) { "请填写大于零的金额，最多四位小数。" }
        require(beeCurrency(currency)) { "请填写有效的三位币种代码。" }
        val base = requireNotNull(converted) { "请核对汇率和折算金额。" }
        require(day.year in 1900..2200) { "请核对记账日期。" }
        require(transfer || category.isNotBlank()) { "请选择分类。" }
        require(!edit.repeat || (interval.toIntOrNull() ?: 0) in 1..365) { "周期间隔应为 1 至 365 的整数。" }
        require(!needsAccount) { "原账户已隐藏，请重新选择账户或明确选择不指定。" }
        require(!edit.repeat || !active || (source?.hidden != true && (!transfer || target?.hidden != true))) {
            "关联账户已隐藏，请更换为可用账户后再启用计划。"
        }
        require(edit.repayment == null || card != null && transfer && target == card && source?.let { it in funding } == true) {
            "请选择同币种的还款账户。"
        }
        require(account.isEmpty() || source?.currency == currency) { "请重新选择同币种账户。" }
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
        if (row.receipt != null && row.receipt.encodedSize > ui.data.receiptCapacity(original?.receipt.takeIf { editing })) {
            ui.problem = "附件将超过本机总容量，请移除部分图片后再保存。"
            return
        }
        val groups = if (!transfer && book.categories.none { it.name == row.category && it.kind == kind })
            book.categories + BeeCategory(row.category, kind) else book.categories
        val tags = book.tags + labels.filter { name -> book.tags.none { it.name == name } }.map { BeeLocalTag(it) }
        val enriched = book.copy(categories = groups, tags = tags)
        if (edit.repeat) {
            val previous = edit.rule
            var rule = BeePeriodical(
                template = row, frequency = frequency, next = day, active = active, until = until,
                id = previous?.id ?: beeId(), anchor = if (previous != null && day == previous.next &&
                    frequency == previous.frequency) previous.anchor else day.dayOfMonth,
                interval = interval.toInt(),
            )
            val now = LocalDateTime.now()
            if (previous != null && !previous.active && active && day == previous.next) {
                while (rule.next.atTime(time) < now) rule = rule.copy(next = rule.following())
                if (rule.next.year > 2200 || rule.until?.let { rule.next > it } == true) {
                    ui.problem = "暂停期后的首次入账超出结束日，请调整日期。"
                    return
                }
            }
            val rules = if (previous == null) book.schedules + rule else book.schedules.map { if (it.id == rule.id) rule else it }
            val next = enriched.copy(schedules = rules).settle(now)
            val count = next.entries.size - book.entries.size
            ui.update(next, if (count > 0) "周期已保存，已补记 $count 笔" else "周期记账已保存")
        } else {
            val entries = if (editing) book.entries.map { if (it.id == row.id) row else it } else book.entries + row
            ui.update(enriched.copy(entries = entries), if (editing) "已更新流水" else "已记入「${book.name}」") {
                if (again) {
                    val fresh = row.copy(id = beeId(), note = "", receipt = null,
                        date = day.atTime(LocalTime.now().withSecond(0).withNano(0)))
                    ui.open(BeePane.Edit(row = fresh, duplicate = true, continueEntry = true))
                }
            }
        }
    }
}

@Composable
internal fun LocalEditor(ui: BeeLocalState, edit: BeePane.Edit) {
    val book = ui.book
    if (ui.hidden && (edit.repayment != null || edit.row != null || edit.rule != null)) {
        Notice("请先显示金额，再编辑已有流水、周期或信用卡还款。")
        return
    }
    val draft = remember(edit) { LocalDraft(edit, book, ui.today) }
    val card = draft.card
    val repayment = edit.repayment != null
    if (repayment && card == null) {
        Notice("信用卡账户已不可用，请返回资产重新选择。", true)
        return
    }
    val capacity = remember(ui.data, edit) { ui.data.receiptCapacity(draft.original?.receipt.takeIf { draft.editing }) }
    val transfer = draft.transfer
    val amount = draft.amount
    val source = draft.source
    val target = draft.target
    val currency = draft.currency
    var pad by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyUp && event.key == Key.Enter && event.isCtrlPressed) {
                draft.submit(ui, event.isShiftPressed && !edit.repeat && !draft.editing && !repayment)
                true
            } else false
        }, verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        if (card != null) {
            val due = draft.payable ?: 0L
            LocalPair("信用卡还款", card.name)
            LocalPair("今日账面欠款", ui.mask(due, card.currency), Copper)
            Small("已按账户余额预填，可修改为实际还款金额。仅记录账户间转账，不会发起付款。", lines = 4)
            if (amount != null && amount > due) Notice("本次还款高于账面欠款，请核对金额。", true)
        } else LocalGrid(listOf("expense" to "支出", "income" to "收入", "transfer" to "转账")) { (kind, title), mod ->
            LocalChip(title, draft.kind == kind, mod, when (kind) { "income" -> 3; "expense" -> 1; else -> 2 }) {
                draft.changeKind(kind)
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
        if (draft.expression.isNotBlank() && amount != null && draft.expression.any { it in "+-*/×÷−" } && !pad) {
            LocalChip("使用结果 · ${beePlain(amount)}", color = 2) { draft.expression = beePlain(amount) }
        }
        if (draft.expression.isNotBlank() && amount == null && !pad) Small("金额需大于零，可点计算输入算式。", Copper)
        if (!transfer) LocalChooseCategory(book, draft)
        Small(if (transfer) "转出账户" else "记入账户")
        if (draft.needsAccount) {
            Small("原账户已隐藏，本笔请重新选择账户。", Copper, lines = 3)
        }
        EditorAccounts(draft.funding, source, optional = !transfer, kind = draft.kind) { draft.chooseAccount(it) }
        if (card != null) {
            if (draft.funding.isEmpty()) Notice("没有可用的同币种账户，请先到资产页添加或显示其他 ${card.currency} 账户。", true)
            else if (source == null) Notice("可用账户均为信用卡或贷款，请核对并手动指定还款账户。", true)
            LocalPair("转入账户", card.name)
        } else if (transfer) {
            if (draft.wallets.size < 2) Notice("请先到资产页添加或显示两个账户，再选择转出和转入账户。")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Small("转入账户", modifier = Modifier.weight(1f))
                if (source != null && target != null) LocalChip("对调账户", color = 2) { draft.reverse() }
            }
            EditorAccounts(draft.wallets.filterNot { it == source }, target, optional = false, kind = draft.kind) { wallet ->
                if (wallet != null && wallet.name != draft.toAccount) {
                    draft.toAccount = wallet.name
                    draft.targetValue = ""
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
        LocalStrip {
            listOf("今天" to ui.today, "昨天" to ui.today.minusDays(1), "前天" to ui.today.minusDays(2)).forEach { (label, date) ->
                LocalChip(label, date == draft.day) { draft.day = date }
            }
            LocalChip("现在", color = 2) { draft.time = LocalTime.now().withSecond(0).withNano(0) }
        }
        if (edit.repeat) {
            Options(beeFrequencies, beeFrequencies.indexOf(draft.frequency)) { draft.frequency = beeFrequencies[it] }
            LocalField("间隔 · 每隔几${draft.frequency.last()}记一次", draft.interval, limit = 3, type = KeyboardType.Number) {
                if (it.all { c -> c in '0'..'9' }) draft.interval = it
            }
            val step = draft.interval.toIntOrNull()
            if (step != null && step in 1..365) {
                LocalStrip {
                    listOf(1, 2, 3, 6, 12).forEach { n ->
                        LocalChip("每 $n ${draft.frequency.last()}", step == n) { draft.interval = n.toString() }
                    }
                }
            } else Notice("请填写 1 到 365 的整数。", true)
            if (source?.hidden == true || (transfer && target?.hidden == true)) {
                Notice("关联了隐藏账户。请更换为可用账户后再启用计划。", true)
                if (draft.active) LocalChip("暂停计划") { draft.active = false }
            } else LocalToggle("启用自动入账", draft.active) { draft.active = it }
            LocalToggle("指定结束日", draft.until != null) { draft.until = if (it) draft.day.plusMonths(1) else null }
            draft.until?.let { end -> LocalDay("截至", end) { draft.until = it } }
            val due = draft.day.atTime(draft.time)
            if (edit.rule != null && !edit.rule.active && draft.active && draft.day == edit.rule.next && due <= LocalDateTime.now()) {
                Notice("恢复时会跳过暂停期间的入账。如需补记，请主动指定新的开始日。")
            } else if (draft.active && due <= LocalDateTime.now()) {
                Notice("计划已到期。保存会从 ${draft.day} 起补记，每轮每项最多 366 笔。", true)
            }
            Small("仅记入本机账本，不会发起扣款。恢复时跳过暂停期间的入账日期。", lines = 5)
        }
        LocalChooseTags(book, draft)
        LocalField("备注", draft.note, limit = 1_024) { draft.note = it }
        if (!ui.hidden) RecentNotes(book, draft)
        if (!edit.repeat && !ui.hidden) LocalReceiptPicker(draft.receipt, { draft.reading = it },
            capacity = capacity) { draft.receipt = it }
        if (!transfer) {
            LocalToggle("不计入统计", draft.noStats) { draft.noStats = it }
            if (draft.kind == "expense") LocalToggle("不计入预算", draft.noBudget) { draft.noBudget = it }
        }
        Small("保存到本机 · ${book.name} · Ctrl + Enter", lines = 3)
        if (!edit.repeat && !draft.editing && !repayment) Small("保存并继续将保留分类、账户、标签和日期，清空金额、备注和小票。", lines = 3)
        BeeAction(if (repayment) "确认记录还款" else if (edit.repeat) "确认保存周期" else if (draft.editing) "保存修改" else "确认记入本机",
            Modifier.fillMaxWidth(), color = Tide, enabled = !ui.busy && !draft.reading && (!repayment || source != null)) { draft.submit(ui, false) }
        if (!edit.repeat && !draft.editing && !repayment) BeeAction("保存并继续", Modifier.fillMaxWidth(), Panel, Print,
            enabled = !ui.busy && !draft.reading) { draft.submit(ui, true) }
    }
}

@Composable
private fun LocalChooseCategory(book: BeeBookData, draft: LocalDraft) {
    val kind = draft.kind
    val options = remember(book, kind) { book.categories.filter { it.kind == kind } }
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
    if (options.size <= 18) {
        LocalGrid(options.filter { it.parent.isEmpty() }) { cat, m ->
            LocalChip(cat.name, cat.name == draft.category || cat.name == parent, m, cat.color, cat.icon) {
                parent = cat.name
                draft.category = cat.name
            }
        }
        if (parent.isNotEmpty()) LocalGrid(options.filter { it.parent == parent }) { cat, m ->
            LocalChip(cat.name, cat.name == draft.category, m, cat.color) { draft.category = cat.name }
        }
    } else LocalChoices(options, { it.label }, { it.name == draft.category }, { it.color }, 2) {
        draft.category = it.name
        parent = it.parent
    }
    LocalField("或输入新分类", draft.category) { value ->
        draft.category = value
        val group = options.firstOrNull { it.name == value.trim() }
        parent = group?.let { found -> found.parent.ifBlank { found.name } }.orEmpty()
    }
}

@Composable
private fun LocalChooseTags(book: BeeBookData, draft: LocalDraft) {
    var tag by remember { mutableStateOf("") }
    Small("标签 · 已选 ${draft.labels.size} / 32")
    LocalStrip {
        (draft.labels + book.tags.map { it.name }).distinct().take(32).forEach { name ->
            LocalChip(name, name in draft.labels, color = book.tags.find { it.name == name }?.color ?: 3) {
                draft.labels = if (name in draft.labels) draft.labels - name
                else if (draft.labels.size < 32) draft.labels + name else draft.labels
            }
        }
    }
    if (book.tags.size > 32) {
        var show by remember { mutableStateOf(false) }
        LocalChip("查找全部标签", show) { show = !show }
        if (show) LocalChoices(book.tags, { it.name }, { it.name in draft.labels }, { it.color }) {
            if (it.name in draft.labels) draft.labels = draft.labels - it.name
            else if (draft.labels.size < 32) draft.labels = draft.labels + it.name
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

@Composable
private fun EditorAccounts(
    wallets: List<BeeWallet>, selected: BeeWallet?, optional: Boolean, kind: String,
    choose: (BeeWallet?) -> Unit,
) {
    fun caption(item: BeeWallet): String {
        val detail = when {
            item.hidden -> " · 隐藏"
            kind == "expense" && item.defaultExpense || kind == "income" && item.defaultIncome -> " · 默认"
            else -> ""
        }
        return "${item.name} · ${item.currency}$detail"
    }
    LocalStrip {
        if (optional) LocalChip("不指定", selected == null) { choose(null) }
        val options = if (wallets.size <= 8) wallets else (listOfNotNull(selected) + wallets.take(7)).distinct()
        options.forEach { wallet ->
            LocalChip(caption(wallet), selected == wallet, color = wallet.color, icon = wallet.icon) { choose(wallet) }
        }
    }
    if (wallets.size > 8) {
        var more by remember { mutableStateOf(false) }
        LocalPair("可选账户", if (more) "收起" else "查看全部 ${wallets.size} 个") { more = !more }
        if (more) LocalChoices(wallets, ::caption, { it == selected }, { it.color }, 2) {
            choose(it)
            more = false
        }
    }
}

@Composable
private fun RecentNotes(book: BeeBookData, draft: LocalDraft) {
    val category = draft.category.trim()
    val kind = draft.kind
    val notes = remember(book, kind) {
        book.entries.filter { it.kind == kind && it.note.isNotBlank() }.sortedByDescending { it.date }
    }
    if (notes.isEmpty()) return
    var expanded by remember(kind) { mutableStateOf(false) }
    LocalPair("历史备注", if (expanded) "收起" else "快捷填入") { expanded = !expanded }
    if (!expanded) return
    var related by remember(kind) { mutableStateOf(category.isNotEmpty()) }
    var query by remember { mutableStateOf("") }
    if (category.isNotEmpty()) LocalToggle("仅显示同分类", related) { related = it }
    LocalField("搜索本账本备注", query, limit = 80) { query = it }
    val matches = remember(query, category, related, notes) {
        notes.asSequence().filter { !related || category.isBlank() || it.category == category }
            .map { it.note }.filter { it.contains(query.trim(), ignoreCase = true) }.distinct().take(12).toList()
    }
    if (matches.isEmpty()) Small("没有匹配的备注。")
    matches.forEach { note ->
        PanelBox(pad = 11, click = { draft.note = note; expanded = false }) {
            Small(note, Print, lines = 4)
        }
    }
}
