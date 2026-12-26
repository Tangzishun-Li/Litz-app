package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDateTime
import java.time.YearMonth

internal fun LazyListScope.localAssets(ui: BeeLocalState) {
    val book = ui.book
    val balances = book.balances(ui.today)
    val totals = book.totals(ui.today)
    item {
        PanelBox(color = Navy) {
            Small("净资产 · ${ui.today}", Foam)
            Strong(ui.mask(totals.net), 26, Color.White, lines = 2)
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BeeAmount("总资产", ui.mask(totals.assets), Foam, Modifier.weight(1f))
                BeeAmount("总负债", ui.mask(totals.debts), Apricot, Modifier.weight(1f))
            }
            Small("按账户余额正负分别汇总。未指定账户的流水不计入资产，外币按账户当前汇率折算。", Cloud, lines = 4)
        }
    }
    if (ui.hidden) item { Notice(BEE_HIDDEN_EDIT_HINT) }
    item { Section("我的账户", "新建账户") { ui.open(BeePane.Wallet()) } }
    if (book.accounts.isEmpty()) item {
        Notice("可分别添加现金、微信、银行卡和信用卡。负债请输入负的初始余额。")
    }
    items(book.accounts, key = { "wallet-${it.name}" }) { wallet ->
        val balance = balances.getValue(wallet.name)
        val index = book.accounts.indexOf(wallet)
        PanelBox {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Badge(beeIcons[wallet.icon], beeColors[wallet.color], beeSurfaces[wallet.color])
                Column(Modifier.weight(1f)) {
                    Strong(wallet.name, 17, lines = 2)
                    Small("${wallet.type} · ${wallet.currency}")
                }
                val edit = BeePane.Wallet(wallet)
                if (ui.requiresVisibleAmounts(edit)) {
                    Small("先显示金额", Copper, Modifier.padding(8.dp), lines = 2)
                } else {
                    Tool(Mark.EDIT, "编辑${wallet.name}", bg = Paper) { ui.open(edit) }
                }
            }
            Strong(ui.mask(balance, wallet.currency), 22, if (balance < 0) Copper else Tide, lines = 2)
            if (wallet.currency != book.currency)
                Small(if (ui.hidden) "折合 ••••" else "折合 ${ui.mask(beeConverted(balance, wallet.rate))} · 汇率 ${wallet.rate}")
            LocalStrip {
                LocalChip("流水") { ui.flow(BeeFind(account = wallet.name)) }
                val reconcile = BeePane.Reconcile(wallet)
                LocalChip("对账", color = 2, enabled = !ui.requiresVisibleAmounts(reconcile)) { ui.open(reconcile) }
                if (index > 0) LocalChip("上移", color = 0) { ui.update(book.copy(accounts = book.accounts.reposition(index, index - 1))) }
                if (index < book.accounts.lastIndex)
                    LocalChip("下移", color = 0) { ui.update(book.copy(accounts = book.accounts.reposition(index, index + 1))) }
            }
        }
    }
    if (book.accounts.isNotEmpty()) item {
        PanelBox {
            Strong("近六个月净资产", 17)
            val figures = remember(book, ui.today) {
                (0L..5L).map { ago ->
                    val month = YearMonth.from(ui.today).minusMonths(ago)
                    month to book.totals(minOf(ui.today, month.atEndOfMonth())).net
                }
            }
            figures.forEach { (month, value) ->
                LocalPair(month.toString(), ui.mask(value)) { ui.flow(BeeFind(BeeDates.month(month))) }
            }
            Small("各月期末余额按现有期初余额和最新汇率回算，当月截至今日。", lines = 4)
        }
    }
}

internal fun <T> List<T>.reposition(from: Int, to: Int): List<T> = toMutableList().apply {
    if (from in indices && to in indices) add(to, removeAt(from))
}

@Composable
internal fun LocalWalletEditor(ui: BeeLocalState, original: BeeWallet?) {
    val book = ui.book
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var type by remember { mutableStateOf(original?.type ?: beeWalletTypes.first()) }
    var currency by remember { mutableStateOf(original?.currency ?: book.currency) }
    var rate by remember { mutableStateOf(original?.rate.orEmpty()) }
    var initial by remember { mutableStateOf(original?.let { beePlain(kotlin.math.abs(it.initial)) }.orEmpty()) }
    var negative by remember { mutableStateOf((original?.initial ?: 0L) < 0) }
    var icon by remember { mutableIntStateOf(original?.icon ?: 3) }
    var color by remember { mutableIntStateOf(original?.color ?: 3) }
    val linked = original != null && (
        book.entries.any { it.account == original.name || it.toAccount == original.name } ||
            book.schedules.any { it.template.account == original.name || it.template.toAccount == original.name })
    LocalField("账户名称", name) { name = it }
    LocalGrid(beeWalletTypes) { item, modifier ->
        LocalChip(item, type == item, modifier) {
            type = item
            if (original == null) negative = item == "信用卡" || item == "贷款"
        }
    }
    if (linked) Notice("已有流水或周期任务，币种锁定为 $currency。重命名会同步更新相关记录。")
    else LocalCurrency(currency) { currency = it; rate = "" }
    if (currency != book.currency) {
        LocalField("每 1 $currency 折合 ${book.currency}", rate, type = KeyboardType.Decimal) { rate = it }
        Small("用于余额折算，历史流水仍保留记账时的汇率。")
    }
    LocalField("期初余额 · 留空为零", initial, type = KeyboardType.Decimal) { initial = it }
    LocalToggle("期初为负债", negative) { negative = it }
    LocalStyle(icon, color, { icon = it }) { color = it }
    BeeAction("保存账户", Modifier.fillMaxWidth(), enabled = !ui.busy) {
        val title = name.trim()
        val amount = beeUnits(initial.ifBlank { "0" })
        when {
            title.isBlank() || book.accounts.any { it != original && it.name == title } -> ui.problem = "请填写未使用的账户名称。"
            !beeCurrency(currency) -> ui.problem = "请填写有效的币种代码。"
            currency != book.currency && beeRate(rate) == null -> ui.problem = "请输入正数汇率。"
            amount == null || amount < 0 -> ui.problem = "请输入非负金额，负债请勾选期初为负债。"
            else -> {
                val wallet = BeeWallet(title, currency, if (negative) -amount else amount,
                    type, if (currency == book.currency) "1" else rate, icon, color)
                val accounts = if (original == null) book.accounts + wallet else book.accounts.map {
                    if (it == original) wallet else it
                }
                val changed = if (original == null || title == original.name) book else book.mapRows {
                    it.copy(account = if (it.account == original.name) title else it.account,
                        toAccount = if (it.toAccount == original.name) title else it.toAccount)
                }
                ui.update(changed.copy(accounts = accounts), "账户已保存")
            }
        }
    }
    if (original != null) {
        if (linked) Small("先迁移或删除相关流水与周期任务，才能删除此账户。", lines = 3)
        else BeeAction("删除账户", Modifier.fillMaxWidth(), SoftOrange, Copper) {
            ui.confirm("删除「${original.name}」及其期初余额？") {
                ui.update(book.copy(accounts = book.accounts - original), "已删除账户")
            }
        }
    }
}

@Composable
internal fun LocalReconcile(ui: BeeLocalState, wallet: BeeWallet) {
    val book = ui.book
    val balance = book.balances(ui.today).getValue(wallet.name)
    var actual by remember { mutableStateOf("") }
    var negative by remember { mutableStateOf(balance < 0) }
    Strong(wallet.name, 20)
    LocalPair("账面余额", ui.mask(balance, wallet.currency))
    LocalField("实际余额 · ${wallet.currency}", actual, type = KeyboardType.Decimal) { actual = it }
    LocalToggle("实际为负债", negative) { negative = it }
    val value = beeUnits(actual)?.takeIf { it >= 0 }
    val change = value?.let { (if (negative) -it else it) - balance }
    if (change != null) LocalPair("差额", ui.mask(change, wallet.currency))
    Small("系统会新增一笔余额调整，不计入收支统计和预算。原流水不变。", lines = 4)
    BeeAction("确认对账", Modifier.fillMaxWidth(), enabled = change != null && change != 0L) {
        val delta = change ?: return@BeeAction
        val amount = kotlin.math.abs(delta)
        val base = runCatching { beeConverted(amount, wallet.rate) }.getOrDefault(0L)
        if (amount !in 1..BEE_MONEY_LIMIT || base !in 1..BEE_MONEY_LIMIT) {
            ui.problem = "差额或折算金额超出单笔范围。"
            return@BeeAction
        }
        val row = BeeRow(if (delta > 0) "income" else "expense", amount, wallet.currency, LocalDateTime.now(),
            baseAmount = base, account = wallet.name, category = "余额调整", noStats = true, noBudget = true)
        ui.confirm("确认将「${wallet.name}」的余额调整为 ${ui.mask(balance + delta, wallet.currency)}？") {
            val groups = if (book.categories.any { it.kind == row.kind && it.name == row.category }) book.categories
                else book.categories + BeeCategory(row.category, row.kind)
            ui.update(book.copy(entries = book.entries + row, categories = groups), "已新增余额调整")
        }
    }
}

internal fun LazyListScope.localBooks(ui: BeeLocalState) {
    val data = ui.data
    item {
        Section("本机账本", "新建") { ui.open(BeePane.Book()) }
        Small("默认打开指定账本，取消默认后记住上次选择。各账本独立记账、统计与管理。", lines = 4)
    }
    items(data.books, key = { "book-${it.id}" }) { book ->
        val selected = book.id == data.activeId
        val pinned = book.id == data.defaultId
        PanelBox(color = if (selected) SoftSea else Panel) {
            if (!data.hidden && book.coverImage != null) {
                LocalReceiptPreview(book.coverImage, cover = true)
                Spacer(Modifier.height(10.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Badge(beeIcons[book.icon], beeColors[book.color], beeSurfaces[book.color])
                Column(Modifier.weight(1f)) {
                    Strong(book.name, 17, lines = 3)
                    Small("${book.currency} · ${book.entries.size} 笔 · 每月 ${book.startDay} 日起", lines = 3)
                }
                Tool(Mark.EDIT, "编辑账本资料", bg = Paper) { ui.open(BeePane.Book(book)) }
            }
            if (book.cover.isNotBlank() && !data.hidden) Small(book.cover, lines = 4)
            Spacer(Modifier.height(10.dp))
            LocalStrip {
                LocalChip(if (selected) "使用中" else "切换", selected) {
                    if (!selected) ui.save(data.copy(activeId = book.id), "已切换到「${book.name}」")
                }
                LocalChip(if (pinned) "取消默认" else "设为默认", pinned, color = 2) {
                    ui.save(data.copy(defaultId = if (pinned) "" else book.id), if (pinned) "已改为记住上次使用" else "已设为默认")
                }
            }
        }
    }
}

@Composable
internal fun LocalBookEditor(ui: BeeLocalState, original: BeeBookData?) {
    val data = ui.data
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var cover by remember { mutableStateOf(original?.cover.orEmpty()) }
    var coverImage by remember { mutableStateOf(original?.coverImage) }
    var reading by remember { mutableStateOf(false) }
    var currency by remember { mutableStateOf(original?.currency ?: "CNY") }
    var start by remember { mutableStateOf(original?.startDay?.toString() ?: "1") }
    var icon by remember { mutableIntStateOf(original?.icon ?: 0) }
    var color by remember { mutableIntStateOf(original?.color ?: 3) }
    var templates by remember { mutableStateOf(true) }
    LocalField("账本名称", name) { name = it }
    LocalField("封面寄语", cover, limit = 80) { cover = it }
    LocalReceiptPicker(coverImage, { reading = it }, cover = true) { coverImage = it }
    LocalStyle(icon, color, { icon = it }) { color = it }
    val fixed = original != null && (original.entries.isNotEmpty() || original.schedules.isNotEmpty() ||
        original.accounts.isNotEmpty() || original.budget > 0L || original.categories.any { it.budget > 0L })
    if (fixed) Small("已有关联数据，本位币固定为 $currency。")
    else LocalCurrency(currency) { currency = it }
    LocalField("账期每月开始日 · 1 至 28", start, limit = 2, type = KeyboardType.Number) { start = it }
    if (original == null) LocalToggle("预置常用收支分类", templates) { templates = it }
    BeeAction("保存账本", Modifier.fillMaxWidth(), enabled = !ui.busy && !reading) {
        val day = start.toIntOrNull()
        val title = name.trim()
        when {
            title.isBlank() || data.books.any { it.id != original?.id && it.name == title } -> ui.problem = "请输入不同的账本名称。"
            !beeCurrency(currency) -> ui.problem = "请填写有效的三位币种代码。"
            day == null || day !in 1..28 -> ui.problem = "请填写 1 至 28 的日期。"
            else -> {
                val book = (original ?: BeeBookData(categories = if (templates) beeTemplates() else emptyList()))
                    .copy(name = title, cover = cover.trim(), coverImage = coverImage, icon = icon, color = color,
                        currency = currency, startDay = day)
                if (original == null) ui.save(data.copy(books = data.books + book, activeId = book.id), "已创建并切换账本")
                else ui.update(book, "账本已更新")
            }
        }
    }
    if (original != null && data.books.size > 1) {
        var confirmName by remember { mutableStateOf("") }
        Notice("删除会永久移除此本机账本的全部流水、附件、预算和周期任务。建议先在数据页备份。", true)
        LocalField("输入原账本全名后方可删除", confirmName) { confirmName = it }
        BeeAction("删除本机账本", Modifier.fillMaxWidth(), SoftOrange, Copper, enabled = confirmName == original.name) {
            ui.confirm("确认永久删除「${original.name}」及其 ${original.entries.size} 笔流水？") {
                val books = data.books.filterNot { it.id == original.id }
                ui.save(data.copy(books = books,
                    activeId = if (data.activeId == original.id) books.first().id else data.activeId,
                    defaultId = if (data.defaultId == original.id) "" else data.defaultId), "已删除本机账本")
            }
        }
    }
}
