package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.ui.*

private fun BeeState.management(route: BeeRoute) {
    if (route != BeeRoute.BUDGET) {
        panel(BeePanel(route))
        return
    }
    extraRead { api, set ->
        val book = requireNotNull(set.current)
        val rows = api.invoke(BeeTool.BUDGETS, JSONObject().put("ledger_id", book.id)).beeList()
        beeCheck(rows.all { it.getString("ledger_id") == book.id && it.getString("currency") == book.currency })
        BeePanel(route, rows = rows)
    }
}

@Composable
internal fun BeeCloudPanel(model: BeeState, files: BeeCloudFiles?) {
    val books = model.books ?: return
    val book = books.current ?: return
    val panel = model.cloudPanel
    var preview by remember(panel) { mutableStateOf<BeeCommand?>(null) }
    val confirm = preview
    val ready = !model.busy
    val write = model.pending == null && books.canWrite
    Strong(book.name + " · " + book.currency, 19, Tide, lines = 3)
    Small(model.serviceHost + " · " + books.zone.id)
    if (confirm != null) {
        var checked by remember(confirm) { mutableStateOf(false) }
        Dialog(onDismissRequest = { if (ready) preview = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = Corners, color = Paper) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Strong(book.name + " · " + model.serviceHost, 16, lines = 4)
        model.problem?.let { Notice(it.messageText, true) }
        PanelBox(color = if (confirm.dangerous) SoftOrange else SoftSea) {
            Strong(confirm.title, 18, if (confirm.dangerous) Copper else Tide, lines = 3)
            Small(confirm.summary, Print, lines = 80)
        }
        if (confirm.dangerous) TickBee("已确认影响范围，继续此操作", checked, "bee-cloud-verified") { checked = it }
        BeeAction("确认" + confirm.title, Modifier.fillMaxWidth(), enabled = ready && write &&
            (!confirm.dangerous || checked)) {
            model.submitCloud(confirm)
        }
        BeeAction("返回修改", Modifier.fillMaxWidth(), Panel, Quiet, ready) { preview = null }
        }
        }
        }
    }
    if (panel.route != BeeRoute.MENU) {
        BeeAction("返回云账本工具", Modifier.fillMaxWidth(), Panel, Quiet, ready) { model.panel() }
    }
    if (panel.message.isNotBlank()) Notice(panel.message)
    when (panel.route) {
        BeeRoute.MENU -> {
            if (write) {
                BeeAction("收入、支出、转账与小票", Modifier.fillMaxWidth(), enabled = ready) {
                    model.panel(BeePanel(BeeRoute.ENTRY))
                }
                for (pair in listOf(BeeRoute.ACCOUNT to BeeRoute.CATEGORY, BeeRoute.TAG to BeeRoute.BUDGET)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (item in listOf(pair.first, pair.second)) {
                            BeeAction(item.title + "管理", Modifier.weight(1f), SoftSea, Tide, ready) {
                                model.management(item)
                            }
                        }
                    }
                }
                BeeAction("新建、重命名或删除账本", Modifier.fillMaxWidth(), SoftSea, Tide, ready) {
                    model.management(BeeRoute.LEDGER)
                }
            } else Notice(books.writeRestriction ?: "请先核对上一次写入。")
            BeeAction("成员与收支", Modifier.fillMaxWidth(), Panel, Print, ready) {
                model.extraRead { api, set ->
                    val list = api.invoke(BeeTool.MEMBERS, JSONObject().put("ledger_id", set.current?.id)).beeList()
                    BeePanel(BeeRoute.MEMBERS, rows = list)
                }
            }
            BeeAction("导入、导出与小票选择", Modifier.fillMaxWidth(), Panel, Print, ready) {
                model.panel(BeePanel(BeeRoute.FILES))
            }
            Small("编辑已有交易请从流水详情进入。共享账本保留只读权限。", lines = 5)
        }
        BeeRoute.DETAIL -> {
            val row = panel.record
            PairBee("最新记录", row.beeString("category_name") + " · " + row.get("amount") + " " + row.beeString("currency_code"))
            PairBee("发生时间", beeTime.format(Instant.parse(row.getString("happened_at")).atZone(books.zone)))
            PairBee("备注", row.beeString("note"))
            for (item in row.optJSONArray("attachments")?.objects().orEmpty()) {
                BeeAction(item.beeString("originalName").ifBlank { "查看小票" }, Modifier.fillMaxWidth(),
                    Panel, Tide, ready) {
                    model.extraRead { api, _ -> api.downloadReceipt(item) }
                }
            }
            if (write) {
                BeeAction("编辑交易", Modifier.fillMaxWidth(), enabled = ready) {
                    model.panel(BeePanel(BeeRoute.ENTRY, row))
                }
                BeeAction("删除交易", Modifier.fillMaxWidth(), SoftOrange, Copper, ready) {
                    preview = BeeCommand(books, BeeTool.DELETE, "删除交易",
                        book.name + " · " + row.get("amount") + " " + row.beeString("currency_code") +
                            "\n" + row.beeString("happened_at") + "\n" + row.beeString("note") + "\n删除后不能直接恢复。",
                        JSONObject().put("ledger_id", book.id).put("sync_id", row.getString("sync_id"))
                            .put("expected_revision", row.getLong("revision")).put("confirm", true), dangerous = true)
                }
            }
        }
        BeeRoute.ENTRY -> if (write) BeeCloudEntry(model, books, panel.record, files) { preview = it }
        BeeRoute.ACCOUNT, BeeRoute.CATEGORY, BeeRoute.TAG, BeeRoute.BUDGET, BeeRoute.LEDGER ->
            if (write) BeeManage(model, books, panel) { preview = it }
        BeeRoute.MEMBERS -> {
            Small("金额只包含本页已载入且计入统计的流水，按创建人和本位币汇总。", lines = 5)
            for (user in panel.rows) {
                val id = user.beeString("user_id")
                val entries = model.page?.entries.orEmpty().filter { it.creator == id && !it.noStats }
                fun total(kind: EntryType) = entries.filter { it.kind == kind }
                    .mapNotNull { it.native ?: it.amount.takeIf { _ -> it.currency == book.currency } }
                    .fold(BigDecimal.ZERO) { sum, value -> sum + value }
                PanelBox {
                    Strong(user.beeString("display_name").ifBlank { id }, 16, lines = 3)
                    Small((if (user.beeString("role") == "owner") "所有者" else "成员") +
                        (if (user.optBoolean("is_self")) " · 我" else "") + " · " + id, lines = 4)
                    if (model.page != null) Small("收入 " + money(total(EntryType.INCOME), book.currency) +
                        " · 支出 " + money(total(EntryType.EXPENSE), book.currency), lines = 3)
                }
            }
            BeeShareLinks(model)
        }
        BeeRoute.FILES -> if (files != null) BeeCloudFileForm(model, files, write)
        BeeRoute.PLAN -> BeeImportReview(model, books, panel.record, write) { preview = it }
        BeeRoute.HISTORY -> {
            if (panel.rows.isEmpty()) Small("暂无导入计划。")
            for (item in panel.rows) {
                val state = when (item.beeString("status")) {
                    "completed" -> "已导入"
                    "ready" -> "待提交"
                    "undone" -> "已撤销"
                    else -> "需核对"
                }
                BeeAction(item.beeString("created_at").take(16) + " UTC · " + state,
                    Modifier.fillMaxWidth(), Panel, Print, ready) {
                    model.extraRead { api, set ->
                        BeePanel(BeeRoute.PLAN, api.verifiedPlan(set, item.getString("id"), item.getLong("revision")))
                    }
                }
            }
        }
        BeeRoute.DOWNLOAD -> BeeReceiptPreview(panel)
    }
}

@Composable
internal fun BeeShareLinks(model: BeeState) {
    val context = LocalContext.current
    val site = model.site
    Small("在原版账本页选择「加入共享账本」。所有者可从账本的「成员/邀请」生成或撤销邀请码、移除成员。浏览器需单独登录。", lines = 7)
    if (site == null) {
        Small("请先在连接设置填写原版 HTTPS 网页，也可打开原版 App。", lines = 4)
        BeeAction("打开原版 App", Modifier.fillMaxWidth(), Panel, Tide, !model.busy) {
            launchOriginal(context, model, false)
        }
        return
    }
    val base = site.encodedPath.trimEnd('/').substringBefore("/app/").removeSuffix("/app").removeSuffix("/login")
    val ledgers = site.newBuilder().encodedPath(base + "/app/ledgers").build()
    BeeAction("加入共享账本或管理邀请", Modifier.fillMaxWidth(), Panel, Tide, !model.busy) {
        launchOriginal(context, model, true, ledgers)
    }
}

@Composable
private fun BeeManage(model: BeeState, set: Books, panel: BeePanel, onReview: (BeeCommand) -> Unit) {
    val route = panel.route
    val book = set.current ?: return
    val ledger = route == BeeRoute.LEDGER
    var target by remember { mutableStateOf<String?>(null) }
    val choices = when (route) {
        BeeRoute.ACCOUNT -> set.accounts.map { it.id to (it.name + " · " + it.currency) }
        BeeRoute.CATEGORY -> set.categories.map { it.id to (it.label + if (it.kind == "income") " · 收入" else " · 支出") }
        BeeRoute.TAG -> set.tags.map { it.id to it.name }
        BeeRoute.BUDGET -> panel.rows.map { it.beeString("id") to
            (it.beeString("category_name").ifBlank { "总预算" } + " · " + it.opt("amount") + " · " + it.beeString("period")) }
        BeeRoute.LEDGER -> listOf(book.id to book.name)
        else -> return
    }
    if (route in listOf(BeeRoute.CATEGORY, BeeRoute.TAG, BeeRoute.ACCOUNT))
        Notice("这份资料由同一所有者的多个账本共用。改名或删除会影响其他账本。")
    Picker("选择管理对象", "bee-extra-target", choices, target, "新建" + route.title) { target = it }
    key(target) {
        val id = target
        val create = id == null
        val category = set.categories.firstOrNull { it.id == id }
        val budget = panel.rows.firstOrNull { it.beeString("id") == id }
        val initial = when (route) {
            BeeRoute.ACCOUNT -> set.accounts.firstOrNull { it.id == id }?.name
            BeeRoute.CATEGORY -> category?.name
            BeeRoute.TAG -> set.tags.firstOrNull { it.id == id }?.name
            BeeRoute.LEDGER -> if (create) "" else book.name
            else -> ""
        }.orEmpty()
        var name by remember { mutableStateOf(initial) }
        var currency by remember { mutableStateOf(book.currency) }
        var day by remember { mutableStateOf(if (create) "1" else book.startDay.toString()) }
        var kind by remember { mutableStateOf(category?.kind ?: "expense") }
        var parent by remember { mutableStateOf<String?>(null) }
        var amount by remember { mutableStateOf(budget?.opt("amount")?.toString().orEmpty()) }
        var period by remember { mutableStateOf(budget?.beeString("period") ?: "monthly") }
        var enabled by remember { mutableStateOf(budget?.optBoolean("enabled") ?: true) }
        var type by remember { mutableStateOf(if (create) "cash" else "") }
        var hidden by remember { mutableStateOf<String?>(null) }
        var color by remember { mutableStateOf("") }
        var extension by remember { mutableStateOf("") }
        val data = JSONObject()
        val lines = mutableListOf<String>()
        val currencyCode = currency.trim().uppercase()
        val canSaveName = name.trim().isNotEmpty() && name.length <= 120
        var valid = route == BeeRoute.BUDGET || canSaveName
        if (route != BeeRoute.BUDGET) {
            BeeField("名称", name, "bee-extra-name") { name = it }
            data.put(if (ledger) "ledger_name" else "name", name.trim())
            lines += if (create) name.trim() else initial + " → " + name.trim()
        }
        if (create && (ledger || route == BeeRoute.ACCOUNT)) {
            BeeField("币种，如 CNY", currency, "bee-extra-currency", max = 3) { currency = it }
            valid = valid && currencyCode.matches(Regex("[A-Z]{3}"))
            data.put("currency", currencyCode)
            lines += currencyCode
        }
        when (route) {
            BeeRoute.LEDGER -> {
                BeeField("每月开始日 1–28", day, "bee-extra-day", KeyboardType.Number, max = 2) { day = it }
                valid = valid && (day.toIntOrNull() ?: 0) in 1..28
                data.put("month_start_day", day.toIntOrNull())
                lines += "每月 " + day + " 日起算"
            }
            BeeRoute.ACCOUNT -> {
                val options = listOf("cash" to "现金", "bank_card" to "银行卡", "credit_card" to "信用卡",
                    "wechat" to "微信", "alipay" to "支付宝", "other" to "其他")
                Picker("账户类型", "bee-extra-acct", options, type, "保持不变", !create) { type = it.orEmpty() }
                if (type.isNotBlank()) {
                    data.put("account_type", type)
                    lines += options.firstOrNull { it.first == type }?.second.orEmpty()
                }
                BeeField(if (create) "初始余额，留空为零" else "修改初始余额，留空不改",
                    amount, "bee-extra-initial", max = 16) { amount = it }
                if (amount.isNotBlank()) {
                    val unit = set.accounts.singleOrNull { it.id == id }?.currency ?: currencyCode
                    val value = amount.toBigDecimalOrNull()
                    valid = valid && amount.matches(Regex("-?[0-9]{1,10}(?:[.][0-9]{1,4})?")) &&
                        value != null && value.scale() <= scaleFor(unit)
                    if (valid) data.put("initial_balance", value)
                    lines += "初始余额 " + amount + " " + unit
                }
                if (!create) {
                    Picker("账户状态", "bee-extra-hidden", listOf("yes" to "隐藏", "no" to "显示"), hidden,
                        "保持不变") { hidden = it }
                    if (hidden != null) {
                        data.put("hidden", hidden == "yes")
                        lines += if (hidden == "yes") "隐藏账户" else "显示账户"
                    }
                }
            }
            BeeRoute.CATEGORY -> {
                if (create) Picker("收支类型", "bee-extra-kind", listOf("expense" to "支出", "income" to "收入"),
                    kind, allowEmpty = false) { kind = it ?: "expense"; parent = null }
                data.put("kind", kind)
                lines += if (kind == "expense") "支出" else "收入"
                val parents = set.categories.filter { it.kind == kind && it.parent.isBlank() && it.id != id }
                Picker("上级分类", "bee-extra-parent", parents.map { it.id to it.label }, parent,
                    if (create) "一级分类" else "保持不变") { parent = it }
                parent?.let { p ->
                    data.put("parent_sync_id", p)
                    lines += "上级 " + parents.firstOrNull { it.id == p }?.label.orEmpty()
                }
                BeeField("图标标识，选填", extension, "bee-extra-icon", max = 48) { extension = it }
                if (extension.isNotBlank()) { data.put("icon", extension); lines += "图标 " + extension }
            }
            BeeRoute.TAG -> {
                BeeField("颜色，如 #168C79，留空不改", color, "bee-extra-color", max = 7) { color = it }
                valid = valid && ',' !in name
                if (color.isNotBlank()) {
                    valid = valid && color.matches(Regex("#[0-9a-fA-F]{6}"))
                    data.put("color", color)
                    lines += color
                }
            }
            BeeRoute.BUDGET -> {
                BeeField("预算金额", amount, "bee-extra-limit", KeyboardType.Decimal, max = 15) { amount = it }
                val value = parseAmount(amount, book.currency)
                valid = value != null
                data.put("amount", value)
                val periods = listOf("monthly" to "每月", "weekly" to "每周", "yearly" to "每年")
                Picker("预算周期", "bee-extra-period", periods, period, allowEmpty = false) { period = it ?: "monthly" }
                data.put("period", period)
                if (create) {
                    val list = set.categories.filter { it.kind == "expense" }
                    Picker("支出分类", "bee-extra-scope", list.map { it.id to it.label }, parent, "全部支出") { parent = it }
                    data.put("type", if (parent == null) "total" else "category")
                    data.put("category_id", parent)
                    lines += list.firstOrNull { it.id == parent }?.label ?: "总预算"
                } else lines += choices.firstOrNull { it.first == id }?.second.orEmpty()
                TickBee("启用预算", enabled, "bee-extra-enabled") { enabled = it }
                data.put("enabled", enabled)
                lines += periods.firstOrNull { it.first == period }?.second.orEmpty() + " " + amount + " " + book.currency
                lines += if (enabled) "启用" else "停用"
            }
            else -> return@key
        }
        fun preview(delete: Boolean) {
            val action = when { delete -> "delete"; create -> "create"; else -> "update" }
            val args = JSONObject().put("action", action).put("ledger_id", if (ledger && create)
                "litz_" + UUID.randomUUID().toString().replace("-", "") else book.id)
            if (id != null) args.put(route.idKey, id)
            if (delete) args.put("confirm", true) else args.put("data", data)
            val label = when { delete -> "删除"; create -> "新建"; else -> "修改" } + route.title
            val body = if (delete) (choices.firstOrNull { it.first == id }?.second.orEmpty() +
                if (ledger) "\n将删除整个云账本及其流水，无法通过本机撤销。" else "\n删除可能影响关联流水，无法通过本机撤销。")
                else lines.joinToString("\n")
            onReview(BeeCommand(set, requireNotNull(route.tool), label, body, args, dangerous = delete))
        }
        val available = !model.busy && (id == null || beeSafeId(id))
        BeeAction("核对" + if (create) "新建内容" else "修改内容", Modifier.fillMaxWidth(),
            enabled = valid && available) { preview(false) }
        if (!create) BeeAction("删除此" + route.title, Modifier.fillMaxWidth(), SoftOrange, Copper, available) { preview(true) }
    }
}


@Composable
private fun BeeCloudEntry(model: BeeState, books: Books, row: JSONObject, files: BeeCloudFiles?, review: (BeeCommand) -> Unit) {
    val book = books.current ?: return
    val editing = row.has("sync_id")
    val initial = row.beeString("tx_type").ifBlank { "expense" }
    var kind by remember { mutableStateOf(initial) }
    val transfer = kind == "transfer"
    val types = listOf("expense" to "支出", "income" to "收入", "transfer" to "转账")
    if (!editing) Picker("类型", "bee-full-kind", types, kind, allowEmpty = false) { kind = it ?: initial }
    else Small("当前类型 " + types.firstOrNull { it.first == kind }?.second + " · 修改时锁定类型与币种")
    key(kind) {
        val originalAt = remember { row.beeString("happened_at").takeIf(String::isNotBlank)?.let(Instant::parse) }
        val originalDate = remember { beeTime.format((originalAt ?: Instant.now()).atZone(books.zone)) }
        val oldCurrency = row.beeString("currency_code").ifBlank { book.currency }
        var amount by remember { mutableStateOf(row.opt("amount")?.toString()?.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString().orEmpty()) }
        var at by remember { mutableStateOf(originalDate) }
        var account by remember { mutableStateOf<String?>(row.beeString(if (transfer) "from_account_id" else "account_id").ifBlank { null }) }
        var target by remember { mutableStateOf<String?>(row.beeString("to_account_id").ifBlank { null }) }
        var category by remember { mutableStateOf<String?>(row.beeString("category_id").ifBlank { null }) }
        var note by remember { mutableStateOf(row.beeString("note")) }
        var settlement by remember { mutableStateOf("") }
        var excluded by remember { mutableStateOf(row.optBoolean("exclude_from_stats")) }
        var outside by remember { mutableStateOf(row.optBoolean("exclude_from_budget")) }
        var tags by remember { mutableStateOf<Set<String>>(emptySet()) }
        var replaceTags by remember { mutableStateOf(!editing) }
        var removeAttachments by remember { mutableStateOf(false) }
        var includeReceipt by remember { mutableStateOf(false) }
        val initialFiles = row.optJSONArray("attachments")?.objects().orEmpty()
        val categories = books.categories.filter { it.kind == kind }
        val accounts = books.accounts.filter { !editing || it.currency == oldCurrency }
        val source = accounts.singleOrNull { it.id == account }
        val unit = source?.currency ?: oldCurrency
        val destination = accounts.singleOrNull { it.id == target && it.id != account && it.currency == unit }
        if (!transfer) Picker("分类", "bee-full-category", categories.map { it.id to it.label }, category,
            if (editing) "保持原分类" else "请选择") { category = it }
        Picker(if (transfer) "转出账户" else "账户", "bee-full-account",
            accounts.map { it.id to (it.name + " · " + it.currency) }, account,
            if (transfer) "请选择" else if (editing) "保持原账户" else "不指定") { account = it; target = null }
        if (transfer) Picker("转入账户", "bee-full-target",
            accounts.filter { it.currency == unit && it.id != account }.map { it.id to it.name }, target,
            "选择另一个同币种账户") { target = it }
        BeeField("金额 · " + unit, amount, "bee-full-amount", KeyboardType.Decimal, max = 15) { amount = it }
        if (!transfer && unit != book.currency) BeeField(
            "本位币金额 · " + book.currency + if (editing) "，留空沿用原折算比例" else "，留空由服务折算",
            settlement, "bee-full-settlement", KeyboardType.Decimal, max = 15) { settlement = it }
        BeeField("交易时间，年-月-日 时:分", at, "bee-full-time", max = 16) { at = it }
        BeeField("备注", note, "bee-full-note", max = 300) { note = it }
        TickBee("不计入统计", excluded, "bee-full-stats") { excluded = it }
        TickBee("不计入预算", outside, "bee-full-budget") { outside = it }
        if (editing) TickBee("替换全部标签（原标签 " + row.beeString("tags").ifBlank { "无" } + "）",
            replaceTags, "bee-full-tags") { replaceTags = it }
        if (replaceTags) {
            Picker("添加标签，可多选", "bee-full-tag", books.selectableTags.filter { it.name !in tags }
                .map { it.name to it.name }, null, "选填") { if (it != null) tags = tags + it }
            for (tag in tags) BeeAction("移除 · " + tag, Modifier.fillMaxWidth(), SoftSea, Tide) { tags = tags - tag }
        }
        if (initialFiles.isNotEmpty()) TickBee("移除已有 " + initialFiles.size + " 个附件", removeAttachments,
            "bee-full-clear-files") { removeAttachments = it }
        val resolver = LocalContext.current.contentResolver
        val receipt = files?.takeIf { it.kind == BeeFileKind.RECEIPT && it.pendingFor(model) }?.uri
        if (receipt != null) TickBee("同时上传所选小票，原图可能含敏感信息", includeReceipt,
            "bee-full-receipt") { includeReceipt = it }
        else Small("附小票时请在云账本工具的「导入、导出与小票选择」先选好文件，随后填写交易。", lines = 5)
        val value = parseAmount(amount, unit)
        val native = if (unit != book.currency && !transfer && settlement.isNotBlank())
            parseAmount(settlement, book.currency) else null
        val date = if (at == originalDate && originalAt != null) originalAt else runCatching {
            val t = LocalDateTime.parse(at, DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
                .withResolverStyle(ResolverStyle.STRICT))
            if (t.year in 2..9997) books.zone.rules.getValidOffsets(t).singleOrNull()?.let { t.toInstant(it) } else null
        }.getOrNull()
        val cat = categories.firstOrNull { it.id == category }
        val valid = value != null && date != null && note.length <= 300 &&
            (transfer || editing || cat != null) && (!transfer || source != null && destination != null) &&
            (transfer || unit == book.currency || settlement.isBlank() || native != null) &&
            (!includeReceipt || receipt != null)
        if (date == null) Small("请核对日期、时区和夏令时，时间应唯一有效。", Copper)
        if (transfer && (source == null || destination == null)) Small("转账需要两个不同的同币种账户。", Copper)
        BeeAction("核对交易", Modifier.fillMaxWidth(), enabled = valid && !model.busy) {
            if (date == null || value == null) return@BeeAction
            val args = JSONObject().put("ledger_id", book.id).put("amount", value)
                .put("tx_type", kind).put("time_zone", books.zone.id).put("happened_at", date.toString())
                .put("note", note).put("exclude_from_stats", excluded).put("exclude_from_budget", outside)
            if (transfer) args.put("from_account_id", account).put("to_account_id", target)
            else {
                if (cat != null) args.put("category_id", cat.id)
                if (source != null) args.put("account_id", source.id)
                if (native != null) args.put("native_amount", native)
            }
            if (replaceTags) args.put("tags", JSONArray(tags.toList()))
            if (editing) args.put("sync_id", row.getString("sync_id")).put("expected_revision", row.getLong("revision"))
            else args.put("currency", unit)
            if (removeAttachments || includeReceipt) args.put("attachments", JSONArray(
                if (removeAttachments) emptyList<String>() else initialFiles.map { it.beeString("cloudFileId") }))
            val title = if (editing) "修改交易" else "新增" + types.first { it.first == kind }.second
            val lines = mutableListOf(
                money(value, unit) + if (native != null) " · 折合 " + money(native, book.currency) else "",
                at + " · " + books.zone.id,
                if (transfer) source?.name + " → " + destination?.name else
                    (cat?.label ?: row.beeString("category_name")) + " · " +
                        (source?.name ?: row.beeString("account_name").ifBlank { "未指定账户" }),
                if (replaceTags) "标签 " + tags.joinToString("、").ifBlank { "无" } else "保留原标签",
                "备注 " + note.ifBlank { "无" },
                (if (excluded) "不计统计" else "计入统计") + " · " + if (outside) "不计预算" else "计入预算",
            )
            if (removeAttachments) lines += "移除已有附件"
            if (includeReceipt && receipt != null) {
                model.previewReceipt(resolver, receipt) { file ->
                    review(BeeCommand(books, if (editing) BeeTool.UPDATE else BeeTool.CREATE, title,
                        lines.joinToString("\n") + "\n上传 " + file.suffix + " · " + file.bytes.size + " 字节",
                        args, dangerous = removeAttachments, upload = file))
                }
            } else review(BeeCommand(books, if (editing) BeeTool.UPDATE else BeeTool.CREATE, title,
                lines.joinToString("\n"), args, dangerous = removeAttachments))
        }
    }
}

@Composable
private fun BeeCloudFileForm(model: BeeState, files: BeeCloudFiles, write: Boolean) {
    val resolver = LocalContext.current.contentResolver
    val ready = !model.busy
    val uri = files.uri?.takeIf { files.pendingFor(model) }
    val kind = files.kind
    if (uri != null) {
        var start by remember(uri) { mutableStateOf("1") }
        var source by remember(uri) { mutableStateOf("") }
        when (kind) {
            BeeFileKind.EXPORT -> {
                Notice("将当前云账本的全部流水以明文 CSV 写入你选择的位置。服务也会生成导出快照。")
                BeeAction("确认导出当前账本", Modifier.fillMaxWidth(), enabled = ready) {
                    model.exportCloud(resolver, uri) { files.clear() }
                }
            }
            BeeFileKind.RECEIPT -> {
                Notice("小票尚未上传。勾选随交易提交后才会上传。")
                BeeAction("新建交易并添加小票", Modifier.fillMaxWidth(), enabled = ready && write) {
                    model.panel(BeePanel(BeeRoute.ENTRY))
                }
                Small("要附到旧交易，请关闭这里，进入流水详情并选择编辑交易。", lines = 5)
            }
            BeeFileKind.LOCAL, BeeFileKind.STATEMENT -> {
                Notice(if (kind == BeeFileKind.LOCAL)
                    "将本机 CSV 中选定的最多 200 笔发送到当前账本生成预览。按本机时区读取，分类与账户名称需与云端一致。"
                    else "将完整账单文件上传并保存在此云账本，使用服务端自动匹配字段。生成预览时不会直接入账。")
                BeeField("起始数据行，不含表头", start, "bee-cloud-offset", KeyboardType.Number, max = 5) { start = it }
                if (kind == BeeFileKind.STATEMENT) BeeField("唯一交易单号列名，选填", source, "bee-cloud-source") { source = it }
                val from = start.toIntOrNull() ?: 0
                BeeAction("确认发送并核对预览", Modifier.fillMaxWidth(), enabled = write && ready && from in 1..50000) {
                    model.extraRead(writeScope = true) { api, current ->
                        api.previewFile(current, resolver.readBeeUpload(uri, kind), kind, from - 1, source)
                    }
                }
            }
        }
        BeeAction("忘记文件选择", Modifier.fillMaxWidth(), Panel, Quiet, ready) { files.clear() }
    }
    Small("切换到文件选择器会暂停连接，回来后请重新选择同一云账本。仅支持不超过 8 MiB 的文件。", lines = 5)
    if (write) {
        BeeAction("选择小票 · 图片或 PDF", Modifier.fillMaxWidth(), SoftSea, Tide, ready) {
            files.choose(model, BeeFileKind.RECEIPT)
        }
        BeeAction("选择 Litz 本机 CSV 迁移", Modifier.fillMaxWidth(), SoftSea, Tide, ready) {
            files.choose(model, BeeFileKind.LOCAL)
        }
        BeeAction("选择账单 · CSV、TSV 或 XLSX", Modifier.fillMaxWidth(), SoftSea, Tide, ready) {
            files.choose(model, BeeFileKind.STATEMENT)
        }
        BeeAction("最近导入与撤销", Modifier.fillMaxWidth(), Panel, Print, ready) {
            model.extraRead { api, current ->
                val data = api.invoke(BeeTool.HISTORY, JSONObject().put("ledger_id", current.selected)
                    .put("kind", "import_plan").put("limit", 10)) as JSONObject
                BeePanel(BeeRoute.HISTORY, rows = data.getJSONArray("items").objects())
            }
        }
    }
    BeeAction("选择 CSV 导出位置", Modifier.fillMaxWidth(), Panel, Print, ready) {
        files.choose(model, BeeFileKind.EXPORT)
    }
}

@Composable
private fun BeeImportReview(model: BeeState, set: Books, plan: JSONObject, write: Boolean, review: (BeeCommand) -> Unit) {
    val data = plan.optJSONObject("data") ?: return
    val rows = data.optJSONArray("items")?.objects().orEmpty()
    val ready = rows.count { it.beeString("status") == "ready" }
    val existing = rows.count { it.beeString("status") == "existing" }
    val state = plan.beeString("status")
    val undo = state == "completed"
    val errors = data.optJSONArray("errors")?.length() ?: 0
    val text = "新增 $ready 笔 · 已存在 $existing 笔 · 问题 $errors 处"
    Strong(text, 17, lines = 3)
    if (state == "undone") Notice("本计划已撤销。")
    else if (!undo && state != "ready") Notice("存在待核对或相似交易，请修正源文件后重新预览。", true)
    for (item in rows) {
        val tx = item.optJSONObject("transaction") ?: continue
        val status = when (item.beeString("status")) {
            "ready" -> if (undo) "已新增" else "新增"
            "existing" -> "已存在"
            "review_required" -> "相似"
            else -> "需核对"
        }
        Small(status + " · " + tx.beeString("happened_at") + " · " + tx.beeString("tx_type") +
            " · " + tx.opt("amount") + " " + tx.beeString("currency") + " · " + tx.beeString("category") +
            " · " + tx.beeString("note"), lines = 6)
    }
    if (ready > 0 && (undo || state == "ready" && data.optBoolean("ready"))) {
        val title = if (undo) "撤销本次导入" else "导入已核对的流水"
        BeeAction(title, Modifier.fillMaxWidth(), enabled = !model.busy && write) {
            review(BeeCommand(set, if (undo) BeeTool.UNDO else BeeTool.IMPORT, title,
                text + if (undo) "\n只删除此次导入新增且之后未修改的流水。" else "\n每 50 笔独立提交，中断时请核对记录。",
                JSONObject().put("plan_id", plan.getString("id")).put("expected_revision", plan.getLong("revision"))
                    .put("confirm", true), dangerous = true))
        }
    }
}

