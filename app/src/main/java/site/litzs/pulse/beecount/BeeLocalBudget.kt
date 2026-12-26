package site.litzs.pulse.beecount

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit

@Composable
internal fun LocalLimit(ui: BeeLocalState, limit: Long, used: Long, range: BeeDates) {
    val remaining = limit - used
    val tint = if (remaining <= 0) Copper else Tide
    LocalPair("已用 / 预算", ui.mask(used) + " / " + ui.mask(limit), tint)
    if (!ui.hidden && limit > 0) {
        LinearProgressIndicator(
            progress = { (used.toDouble() / limit).coerceIn(0.0, 1.0).toFloat() },
            modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp), color = tint, trackColor = Line,
        )
    }
    LocalPair(if (remaining < 0) "超支" else "剩余预算", ui.mask(kotlin.math.abs(remaining)), tint)
    if (range.to >= ui.today && remaining > 0L) {
        val days = ChronoUnit.DAYS.between(maxOf(ui.today, range.from), range.to) + 1
        LocalPair("余下 $days 天日均可用", ui.dailyAverage(remaining, days))
    }
}

internal fun LazyListScope.localBudget(ui: BeeLocalState) {
    val book = ui.book
    val range = BeeDates.month(ui.month, book.startDay)
    val usage = book.budgetUsage(range)
    if (ui.hidden) item { Notice(BEE_HIDDEN_EDIT_HINT) }
    item {
        LocalMonth(ui)
        PanelBox {
            val edit = BeePane.Limit()
            LocalSection("每月总预算", if (book.budget > 0) "修改" else "设置",
                enabled = !ui.requiresVisibleAmounts(edit)) { ui.open(edit) }
            if (book.budget > 0L) LocalLimit(ui, book.budget, usage.getValue(""), range)
            else Small("设置每月额度后，可查看剩余金额和日均可用金额。", lines = 4)
            LocalStrip {
                LocalChip("预算流水") { ui.flow(BeeFind(range, kind = "expense", budget = true)) }
                LocalChip("超支提醒", color = 2) { ui.select(BeeArea.SETUP) }
            }
        }
    }
    if (!ui.hidden && (book.entries.isNotEmpty() || book.budget > 0L || book.schedules.any { it.active }))
        item { BeeBudgetForecast(ui, range, usage.getValue("")) }
    item {
        Section("分类预算", "新建分类") { ui.open(BeePane.Group()) }
        Small("设置在每个账期生效，回看旧账期也按当前额度计算。父分类包含子分类，不重复加入总预算。", lines = 5)
    }
    val groups = book.categories.filter { it.kind == "expense" }.sortedByDescending { it.budget > 0 }
    items(groups, key = { "budget-${it.name}" }) { cat ->
        PanelBox(pad = 13) {
            val edit = BeePane.Limit(cat)
            LocalSection(cat.label, if (cat.budget > 0) "调整" else "设置",
                enabled = !ui.requiresVisibleAmounts(edit)) { ui.open(edit) }
            val spent = usage[cat.name] ?: 0L
            if (cat.budget > 0) LocalLimit(ui, cat.budget, spent, range)
            LocalPair("查看计入预算的流水", ui.mask(spent)) {
                ui.flow(BeeFind(range, kind = "expense", category = cat.name, budget = true, includeChildren = true))
            }
        }
    }
}

@Composable
internal fun LocalBudgetEditor(ui: BeeLocalState, group: BeeCategory?) {
    val book = ui.book
    val current = group?.budget ?: book.budget
    var text by remember { mutableStateOf(if (current == 0L) "" else beePlain(current)) }
    Strong(group?.label ?: "账本总预算", 18, lines = 3)
    LocalField("每期额度 · ${book.currency}", text, type = KeyboardType.Decimal) { text = it }
    Small("每月 ${book.startDay} 日开始新一期。额度留空将关闭本项预算。", lines = 4)
    BeeAction("确认保存", Modifier.fillMaxWidth()) {
        val amount = beeUnits(text.ifBlank { "0" })
        if (amount == null || amount < 0L) ui.problem = "请输入非负金额，最多四位小数。"
        else {
            val changed = if (group == null) book.copy(budget = amount) else book.copy(
                categories = book.categories.map { if (it == group) it.copy(budget = amount) else it })
            ui.update(changed, if (amount == 0L) "已关闭本项预算" else "已保存预算")
        }
    }
}

internal fun LazyListScope.localRules(ui: BeeLocalState) {
    val book = ui.book
    if (ui.hidden) item { Notice(BEE_HIDDEN_EDIT_HINT) }
    item {
        Section("周期记账", "新建") { ui.open(BeePane.Edit(repeat = true)) }
        Small("按本机时区执行。系统后台任务可能延迟，打开本机账本会补记。只登记收支，不发起转账或付款。", lines = 5)
        Spacer(Modifier.height(9.dp))
        LocalStrip {
            LocalChip("跨模块续费") { ui.select(BeeArea.DATA) }
            LocalChip("处理到期流水", color = 2) {
                val next = book.settle(LocalDateTime.now())
                if (next == book) ui.status = "暂时没有到期任务"
                else if (next.entries.size == book.entries.size) ui.update(next, "已核对已有流水并推进周期，未重复入账。")
                else ui.update(next, "已补记 ${next.entries.size - book.entries.size} 笔")
            }
        }
        if (book.schedules.isEmpty()) Small("可在此安排工资、房租、分期还款和订阅费用。", lines = 4)
    }
    items(book.schedules.sortedBy { it.next }, key = { "rule-${it.id}" }) { rule ->
        val row = rule.template
        val blocked = row.usesHiddenWallet(book.accounts.associateBy { it.name })
        val done = rule.next.year > 2200 || rule.until?.let { it < rule.next } == true
        PanelBox {
            Strong(row.title, 17, lines = 3)
            LocalPair(rule.label, ui.mask(row.amount, row.currency), if (row.expense) Copper else Tide)
            Small(when {
                done -> "已结束"
                rule.conflict -> "已暂停 · 原定 ${rule.next}"
                blocked -> "等待关联账户恢复"
                rule.active -> "下次 ${rule.next} ${beeClock.format(row.date)}"
                else -> "已暂停 · 原定 ${rule.next}"
            })
            if (rule.conflict) {
                Notice("本期已有流水但内容不同或存在多份。原流水与小票均保留。请核对后恢复，恢复会跳过已过日期。", true)
                if (blocked) Small("关联账户已隐藏，请先恢复账户。")
            }
            if (rule.active && !done && !blocked) {
                val dates = generateSequence(rule) { it.copy(next = it.following()) }.take(4)
                    .map { it.next }.takeWhile { it.year <= 2200 && (rule.until == null || it <= rule.until) }.toList()
                if (dates.size > 1) Small("之后  " + dates.drop(1).joinToString("  ·  ") { "${it.monthValue}/${it.dayOfMonth}" }, lines = 3)
                if (rule.anchor >= 29 && rule.frequency in listOf("每月", "每年"))
                    Small("每期 ${rule.anchor} 日，短月取月末，下期按原日恢复。", lines = 3)
            }
            if (!ui.hidden && row.note.isNotBlank()) Small(row.note, Print, lines = 3)
            Spacer(Modifier.height(9.dp))
            LocalStrip {
                if (!done && !blocked) LocalChip(if (rule.active) "暂停" else "恢复") {
                    fun changed(next: BeePeriodical) = book.copy(schedules = book.schedules.map {
                        if (it.id == rule.id) next else it
                    })
                    if (rule.active) ui.update(changed(rule.copy(active = false)), "已暂停周期入账")
                    else {
                        val now = LocalDateTime.now()
                        var next = rule
                        while (next.next.atTime(row.date.toLocalTime()) < now) {
                            next = next.copy(next = next.following())
                        }
                        if (next.next.year > 2200 || rule.until?.let { next.next > it } == true) {
                            ui.status = "已过结束日期，可编辑周期任务续期。"
                        } else ui.confirm("将从 ${next.next} 恢复，跳过暂停期间的入账日期。") {
                            ui.update(changed(next.copy(active = true, conflict = false)), "已恢复周期记账")
                        }
                    }
                }
                val edit = BeePane.Edit(rule = rule, repeat = true)
                LocalChip("编辑", color = 2, enabled = !ui.requiresVisibleAmounts(edit)) { ui.open(edit) }
                LocalChip("删除", color = 1) {
                    ui.confirm("删除此周期任务？已生成的流水会保留。") {
                        ui.update(book.copy(schedules = book.schedules - rule), "周期任务已删除")
                    }
                }
            }
        }
    }
}

@Composable
internal fun LocalPreferences(ui: BeeLocalState) {
    val data = ui.data
    val context = LocalContext.current
    var daily by remember(data.reminder) { mutableStateOf(data.reminder.isNotBlank()) }
    var time by remember(data.reminder) { mutableStateOf(if (data.reminder.isBlank()) LocalTime.of(21, 0) else LocalTime.parse(data.reminder)) }
    var budget by remember(data.budgetNotices) { mutableStateOf(data.budgetNotices) }
    var allowed by remember { mutableStateOf(BeeLocalSchedule.allowed(context)) }
    var lead by remember(data.cardLead) { mutableIntStateOf(data.cardLead) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = BeeLocalSchedule.allowed(context)
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BeeLockSettings(!ui.busy)
        PanelBox {
            Strong("显示与隐私", 17)
            LocalToggle("隐藏金额和流水备注", data.hidden) { ui.togglePrivacy() }
            Small("隐藏后仍可浏览掩码摘要和新增空白流水；修改已有金额、预算、账户、周期任务或导入导出前，请先点账本旁的眼睛恢复显示。", lines = 6)
            Spacer(Modifier.height(8.dp))
            LocalChip("自定义首页卡片") { ui.open(BeePane.Cards) }
        }
        PanelBox {
            Strong("本机提醒", 17)
            LocalToggle("每日记账提醒", daily) { daily = it }
            if (daily) LocalClock(time) { time = it }
            LocalToggle("达到月度或分类预算时提醒", budget) { budget = it }
            LocalToggle("信用卡还款提醒", lead >= 0) { lead = if (it) 3 else -1 }
            if (lead >= 0) {
                LocalStrip {
                    listOf(0, 1, 3, 5, 7, 14).forEach { days ->
                        LocalChip(if (days == 0) "当天" else "提前 $days 天", lead == days) { lead = days }
                    }
                }
                Small("选中的提醒期内每天 9 点后提醒一次，仅限已设置还款日、有欠款且未隐藏的信用卡。请按银行账单核实。", lines = 5)
            }
            Small("提醒适用于所有本机账本，不会在通知中显示金额。系统可能延后送达。", lines = 5)
            if ((daily || budget || lead >= 0) && !allowed) {
                Notice("系统通知未开启，请允许应用通知并核对本机记账提醒通知渠道。", true)
                if (Build.VERSION.SDK_INT >= 33) LocalChip("允许通知") {
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            Spacer(Modifier.height(8.dp))
            BeeAction("保存提醒设置", Modifier.fillMaxWidth(), enabled = !ui.busy) {
                ui.save(data.copy(reminder = if (daily) beeClock.format(time) else "", cardLead = lead,
                    budgetNotices = budget, notified = if (budget) data.notified else emptySet()), "提醒设置已保存")
            }
        }
        PanelBox {
            Strong("本机资料", 17)
            Small("账本、交易和小票在手机上加密保存。清除应用数据、卸载或丢失设备密钥都可能导致资料无法恢复。请定期在数据页备份。", lines = 7)
            LocalPair("账本", "${data.books.size} / 64")
            LocalPair("流水", "${data.books.sumOf { it.entries.size }} / $BEE_ROWS_LIMIT")
            Small("加密文件上限 24 MiB，图片储存总量约 6 MB。")
            Spacer(Modifier.height(10.dp))
            LocalStrip {
                LocalChip("数据管理") { ui.select(BeeArea.DATA) }
                LocalChip("重新加载", color = 2) { ui.load() }
            }
        }
    }
}

@Composable
internal fun LocalCards(ui: BeeLocalState) {
    val book = ui.book
    var cards by remember { mutableStateOf(book.cards) }
    var style by remember { mutableIntStateOf(book.summaryStyle) }
    Strong("本期收支样式", 17)
    LocalStrip {
        listOf("完整", "预算环", "精简").forEachIndexed { i, text -> LocalChip(text, style == i) { style = i } }
    }
    Small("可隐藏不需要的卡片，自定义显示顺序。")
    (cards + beeCards.filterNot { it in cards }).forEach { item ->
        val position = cards.indexOf(item)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                LocalToggle(item, position >= 0) { cards = if (it) cards + item else cards - item }
            }
            if (position > 0) Tool(Mark.BACK, "上移$item") { cards = cards.reposition(position, position - 1) }
            if (position in 0 until cards.lastIndex)
                Tool(Mark.NEXT, "下移$item") { cards = cards.reposition(position, position + 1) }
        }
    }
    BeeAction("保存概览", Modifier.fillMaxWidth()) { ui.update(book.copy(cards = cards, summaryStyle = style), "概览已更新") }
    BeeAction("恢复默认顺序", Modifier.fillMaxWidth(), Panel, Print) { cards = beeCards; style = 1 }
}
