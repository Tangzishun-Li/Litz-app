package site.litzs.pulse.beecount

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.view.WindowManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import site.litzs.pulse.ui.*

private val secureDialog = DialogProperties(
    dismissOnClickOutside = false,
    usePlatformDefaultWidth = false,
    securePolicy = SecureFlagPolicy.SecureOn,
)

@Composable
internal fun BeeField(
    title: String, value: String, tag: String, type: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true, max: Int = 120, change: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = { if (it.length <= max) change(it) },
        label = { Text(title) }, modifier = Modifier.fillMaxWidth().testTag(tag),
        enabled = enabled, singleLine = true, shape = RoundedCornerShape(17.dp),
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Print, unfocusedTextColor = Print,
            focusedBorderColor = Tide, unfocusedBorderColor = Quiet,
            focusedLabelColor = Tide, unfocusedLabelColor = Quiet,
            focusedContainerColor = Panel, unfocusedContainerColor = Panel, cursorColor = Tide,
        ),
    )
}

@Composable
internal fun BeeConnect(model: BeeState) {
    val connected = model.connected
    var address by remember(model.serviceAddress) { mutableStateOf(model.serviceAddress) }
    var website by remember(model.webAddress) { mutableStateOf(model.webAddress) }
    // Never prefill the stored PAT. Invalidate even a freshly typed one when a target is edited.
    var token by remember(address, website) { mutableStateOf("") }
    val browser = remember(address, website) {
        try { BeeConnection.browser(address, website) } catch (_: BeeFailure) { null }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PanelBox(color = Navy) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                Badge(Mark.CHART, Navy, Apricot)
                Column(Modifier.weight(1f)) {
                    Strong(if (!connected) "连接自建账本" else "蜜蜂记账云端", 20, Color.White, lines = 2)
                    Small("BeeCount Cloud · MCP", Foam)
                }
            }
            Spacer(Modifier.height(13.dp))
            Small("只向你填写的服务发送请求。令牌在本机加密保存，不使用 Litz 配对信息，也不进入备份。",
                Color.White, lines = 8)
        }
        if (model.pending == null) {
            PanelBox {
                Strong(if (!connected) "连接信息" else "更换连接或更新令牌", 17, lines = 3)
                Small("填最终 HTTPS 首页或 MCP 端点，也可以粘贴 LITZBEE1 私有连接串。请先核对服务地址。", lines = 6)
                Spacer(Modifier.height(10.dp))
                BeeField("服务地址或私有连接串", address, "bee-url", KeyboardType.Ascii, !model.busy, 1024) {
                    if (address != it) {
                        address = it
                        website = ""
                        token = ""
                    }
                }
                Spacer(Modifier.height(8.dp))
                BeeField("原版网页 · HTTPS（选填）", website, "bee-website", KeyboardType.Uri, !model.busy, 1024) {
                    if (website != it) {
                        website = it
                        token = ""
                    }
                }
                Small(if (address.startsWith("LITZBEE", true))
                    "先连接 Tailscale。私有直连会核对指定的 IP 和证书指纹。网页留空时不显示外开入口。"
                    else "网页留空默认打开服务首页。独立网页仅供手动打开，不会收到记账令牌。", lines = 6)
                Spacer(Modifier.height(8.dp))
                BeeField("个人访问令牌 · PAT", token, "bee-pat", KeyboardType.Password, !model.busy, 1024) {
                    token = it
                }
                Spacer(Modifier.height(13.dp))
                BeeAction(if (!connected) "验证并连接" else "验证并替换", Modifier.fillMaxWidth().testTag("bee-link"),
                    enabled = !model.busy && token.isNotBlank() && address.isNotBlank()) {
                    model.link(address, token, website)
                }
                if (connected) Small("改地址后需重新填令牌。验证通过后才会替换原连接。", lines = 5)
                if (browser != null) {
                    val context = LocalContext.current
                    Spacer(Modifier.height(8.dp))
                    BeeAction("在浏览器打开原版网页", Modifier.fillMaxWidth().testTag("bee-web-candidate"),
                        Paper, Lime, !model.busy) { launchOriginal(context, model, true, browser) }
                }
            }
        } else {
            Notice("请先核对待确认交易，再更换或移除连接。", true)
        }
        PanelBox {
            Strong("如何取得令牌", 16)
            Spacer(Modifier.height(7.dp))
            Small("在原版网页打开头像 → 设置 → 开发者 → 新建 Token。", Print, lines = 6)
            Spacer(Modifier.height(8.dp))
            Small("查账选择 mcp:read。管理个人账本另需 mcp:write，允许新增、修改、删除记录。共享账本在 Litz 中只读，请单独签发并妥善保存令牌。", lines = 8)
            Spacer(Modifier.height(8.dp))
            Small("关闭模块会停止访问并保留连接。移除连接仅清理本机，撤销令牌请到原版网页操作。", lines = 6)
            Spacer(Modifier.height(8.dp))
            Small("云端有自己的调用历史，可能保留访问时间、IP 和查询条件摘要。", lines = 5)
        }
        if ((connected || model.problem == BeeProblem.STORAGE) && model.pending == null) {
            BeeAction("移除本机连接", Modifier.fillMaxWidth().testTag("bee-remove"), SoftOrange, Copper, !model.busy) {
                model.sheet = BeeSheet.CLEAR
            }
        }
    }
}

@Composable
internal fun BeeOverlay(model: BeeState, files: BeeCloudFiles? = null) {
    val sheet = model.sheet ?: return
    val title = when (sheet) {
        BeeSheet.CONNECTION -> "记账连接"
        BeeSheet.LEDGERS -> "切换账本"
        BeeSheet.MONTH -> "选择账期"
        BeeSheet.EDIT -> "记一笔"
        BeeSheet.PREVIEW -> "核对这一笔"
        BeeSheet.FILTER -> "检索与筛选"
        BeeSheet.PENDING -> "核对入账结果"
        BeeSheet.CLEAR -> "移除本机连接"
        BeeSheet.DETAIL -> "流水详情"
        BeeSheet.CLOUD -> model.cloudPanel.route.title
    }
    Dialog(onDismissRequest = model::dismiss, properties = secureDialog) {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
            Surface(Modifier.fillMaxWidth().fillMaxHeight(.94f).testTag("bee-sheet-" + sheet.name),
                color = Paper, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Strong(title, 21, modifier = Modifier.weight(1f), lines = 2)
                        if (!model.busy) Tool(if (sheet == BeeSheet.PREVIEW) Mark.BACK else Mark.CLOSE,
                            if (sheet == BeeSheet.PREVIEW) "返回修改" else "关闭", click = model::dismiss)
                    }
                    if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Tide)
                    key(sheet, model.cloudPanel) {
                        val scroll = rememberScrollState()
                        LaunchedEffect(model.problem, model.status) {
                            if (model.problem != null || model.status != null) scroll.scrollTo(0)
                        }
                        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
                            .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (sheet == BeeSheet.CONNECTION || sheet == BeeSheet.PENDING) {
                                model.status?.let { Notice(it) }
                            }
                            model.problem?.takeIf { it != BeeProblem.UNKNOWN }?.let { Notice(it.messageText, true) }
                            when (sheet) {
                                BeeSheet.CONNECTION -> BeeConnect(model)
                                BeeSheet.LEDGERS -> {
                                    BeeConflicts(model.books?.conflicts ?: 0)
                                    BeeShareLinks(model)
                                    model.books?.ledgers?.forEach { book ->
                                        BeeBook(book, !model.busy) { model.choose(book.id) }
                                    }
                                }
                                BeeSheet.MONTH -> MonthBee(model)
                                BeeSheet.EDIT -> EditBee(model)
                                BeeSheet.PREVIEW -> PreviewBee(model)
                                BeeSheet.FILTER -> FilterBee(model)
                                BeeSheet.PENDING -> PendingBee(model)
                                BeeSheet.CLEAR -> {
                                    Notice("移除本机的加密连接，不删除云端账本，也不会撤销服务器上的令牌。若设备密钥已失效，请在原版核对最近的记账结果。", true)
                                    BeeAction("确认移除", Modifier.fillMaxWidth(), SoftOrange, Copper,
                                        !model.busy, onClick = model::clear)
                                }
                                BeeSheet.DETAIL -> DetailBee(model)
                                BeeSheet.CLOUD -> BeeCloudPanel(model, files)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthBee(model: BeeState) {
    val selected = model.window?.month ?: return
    val book = model.ledger ?: return
    val zone = model.books?.zone ?: return
    var year by remember(selected) { mutableIntStateOf(selected.year) }
    PanelBox {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Tool(Mark.BACK, "上一年") { if (year > 1) year-- }
            Strong("$year 年", 20)
            Tool(Mark.NEXT, "下一年") { if (year < 9998) year++ }
        }
        Spacer(Modifier.height(10.dp))
        repeat(4) { row ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                repeat(3) { col ->
                    val month = YearMonth.of(year, 1 + row * 3 + col)
                    val active = month == selected
                    BeeAction("${month.monthValue} 月", Modifier.weight(1f).testTag("bee-month-$month"),
                        if (active) Navy else Paper, if (active) Foam else Print, !model.busy) {
                        model.period(month)
                    }
                }
            }
        }
    }
    Small("按账期开始月份选择，每月 ${book.startDay} 日起。流水按 ${zone.id} 的当地日期查询，云端月报使用期初时差。", lines = 6)
    BeeAction("回到当前账期", Modifier.fillMaxWidth().testTag("bee-current-month"),
        enabled = !model.busy) { model.period(null) }
}

@Composable
internal fun Picker(
    name: String,
    tag: String,
    choices: List<Pair<String, String>>,
    selected: String?,
    empty: String = "不限",
    allowEmpty: Boolean = true,
    change: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val current = choices.find { it.first == selected }?.second ?: empty
    PanelBox(Modifier.testTag(tag), pad = 15, click = { open = true }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Small(name)
                Strong(current, 16, lines = 4)
            }
            Glyph(Mark.DOWN, Lime, 20.dp)
        }
    }
    if (open) {
        var query by remember { mutableStateOf("") }
        val matches = choices.filter { it.second.contains(query.trim(), ignoreCase = true) }
        Dialog(onDismissRequest = { open = false }, properties = secureDialog) {
            Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(12.dp),
                contentAlignment = Alignment.Center) {
                Surface(Modifier.fillMaxWidth().fillMaxHeight(.82f), color = Paper, shape = Corners) {
                    Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Strong(name, 19, modifier = Modifier.weight(1f))
                            Tool(Mark.CLOSE, "取消选择") { open = false }
                        }
                        if (choices.size > 7) BeeField("搜索", query, "bee-pick-search") { query = it }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (allowEmpty) item {
                                BeeAction(empty, Modifier.fillMaxWidth(), Panel, Quiet) {
                                    open = false
                                    change(null)
                                }
                            }
                            if (matches.isEmpty()) item { Notice("没有匹配的选项。") }
                            items(matches) { option ->
                                BeeAction(option.second, Modifier.fillMaxWidth(),
                                    if (selected == option.first) SoftSea else Panel, Print) {
                                    open = false
                                    change(option.first)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TickBee(label: String, checked: Boolean, tag: String, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(role = Role.Checkbox) { change(!checked) }
        .heightIn(min = 48.dp).padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, fontSize = 14.sp, color = Print, lineHeight = 21.sp)
    }
}

@Composable
private fun EditBee(model: BeeState) {
    val draft = model.draft ?: return
    val book = model.ledger ?: return
    val set = model.books ?: return
    val context = LocalContext.current
    var picker by remember { mutableStateOf<android.app.Dialog?>(null) }
    picker?.let { dialog ->
        DisposableEffect(dialog) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.setOnDismissListener { picker = null }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
    val validAmount = parseAmount(draft.amount, book.currency) != null
    val validTime = set.zone.rules.getValidOffsets(draft.at.withSecond(0).withNano(0)).size == 1
    val categories = set.categories.filter { it.kind == draft.type.code }
    val accounts = set.accounts.filter { it.currency == book.currency }
    PanelBox {
        Small("当前账本 · ${book.name}", Print, lines = 4)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            listOf(EntryType.EXPENSE, EntryType.INCOME).forEach { kind ->
                val on = draft.type == kind
                BeeAction(kind.title, Modifier.weight(1f).testTag("bee-type-" + kind.code),
                    if (on) Navy else Paper, if (on) Color.White else Quiet) {
                    if (!on) model.draft = draft.copy(type = kind, categoryId = null)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        BeeField("金额 · ${book.currency}", draft.amount, "bee-amount", KeyboardType.Decimal, max = 16) {
            model.draft = draft.copy(amount = it)
        }
        if (draft.amount.isNotEmpty() && !validAmount)
            Small("请输入正数，最多 ${scaleFor(book.currency)} 位小数。", Copper)
    }
    Picker("分类", "bee-category", categories.map { it.id to it.label }, draft.categoryId, "请选择分类", false) {
        model.draft = draft.copy(categoryId = it)
    }
    if (categories.isEmpty()) Notice("当前没有可选分类，请先在原版创建${draft.type.title}分类。")
    Picker("账户", "bee-account", accounts.map { it.id to it.name }, draft.accountId, "不指定账户") {
        model.draft = draft.copy(accountId = it)
    }
    if (accounts.size < set.accounts.size) Small("快速记账只列出同币种账户。跨币种记账请使用原版。", lines = 4)
    if (set.selectableTags.isNotEmpty()) {
        Picker("标签", "bee-tag", set.selectableTags.map { it.id to it.name }, draft.tagId, "不添加标签") {
            model.draft = draft.copy(tagId = it)
        }
    }
    if (set.selectableTags.size < set.tags.size)
        Small("重名或含分隔符的标签请在原版处理。", lines = 4)
    PanelBox {
        Small("交易时间 · ${set.zone.id}", lines = 3)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BeeAction(draft.at.toLocalDate().toString(), Modifier.weight(1.4f), SoftBlue, Lime) {
                picker = DatePickerDialog(context, { _, y, m, d ->
                    model.draft = draft.copy(at = LocalDate.of(y, m + 1, d).atTime(draft.at.toLocalTime()))
                }, draft.at.year, draft.at.monthValue - 1, draft.at.dayOfMonth)
            }
            BeeAction(draft.at.toLocalTime().withSecond(0).withNano(0).toString(),
                Modifier.weight(1f), SoftBlue, Lime) {
                picker = TimePickerDialog(context, { _, h, m ->
                    model.draft = draft.copy(at = draft.at.toLocalDate().atTime(LocalTime.of(h, m)))
                }, draft.at.hour, draft.at.minute, true)
            }
        }
        if (!validTime) Small("该时刻在账本时区不存在或有歧义，请换一个时间。", Copper, lines = 4)
        Spacer(Modifier.height(9.dp))
        BeeField("备注（选填）", draft.note, "bee-note", max = 300) { model.draft = draft.copy(note = it) }
        TickBee("不计入统计", draft.excluded, "bee-no-stats") { model.draft = draft.copy(excluded = it) }
        TickBee("不计入预算", draft.outsideBudget, "bee-no-budget") { model.draft = draft.copy(outsideBudget = it) }
    }
    BeeAction("预览这一笔", Modifier.fillMaxWidth().testTag("bee-review"),
        enabled = !model.busy && validAmount && validTime && categories.any { it.id == draft.categoryId },
        onClick = model::review)
}

@Composable
internal fun PairBee(title: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Small(title)
        Text(value.ifBlank { "未填写" }, color = Print, fontSize = 16.sp, lineHeight = 23.sp)
    }
}

@Composable
private fun PreviewBee(model: BeeState) {
    val fixed = model.preview ?: return
    val d = fixed.draft
    PanelBox(color = Navy) {
        Small("${d.type.title} · ${fixed.ledger.currency}", Cloud)
        Strong(money(fixed.amount, fixed.ledger.currency), 28, Color.White, lines = 4)
    }
    PanelBox {
        PairBee(if (model.privateMode) "私有直连" else "服务", model.serviceHost)
        PairBee("记入账本", fixed.ledger.name)
        PairBee("分类", fixed.category.label)
        PairBee("账户", fixed.account?.name ?: "不指定账户")
        PairBee("标签", fixed.tag?.name ?: "未指定")
        PairBee("交易时间", beeTime.format(d.at) + " · " + fixed.zone.id)
        PairBee("备注", d.note)
        PairBee("计算方式", (if (d.excluded) "不计入统计" else "计入统计") + " · " +
            if (d.outsideBudget) "不计入预算" else "计入预算")
    }
    Small("确认后会再次核对账本归属，再向 BeeCount Cloud 提交一笔。服务可能自动添加 MCP 标签。提交期间请勿更换账本归属，退出或超时后请先核对结果。", lines = 7)
    BeeAction("确认记入账本", Modifier.fillMaxWidth().testTag("bee-confirm"), enabled = !model.busy,
        onClick = model::confirm)
    BeeAction("返回修改", Modifier.fillMaxWidth(), Panel, Print, !model.busy, onClick = model::dismiss)
}

@Composable
private fun FilterBee(model: BeeState) {
    val books = model.books ?: return
    var value by remember { mutableStateOf(model.filter) }
    BeeField("备注、分类、账户或标签", value.text, "bee-search") { value = value.copy(text = it) }
    val kinds = EntryType.entries.filter { !value.rent || it != EntryType.TRANSFER }
    Options(kinds.map { it.title }, kinds.indexOf(value.kind)) {
        value = value.copy(kind = kinds[it], categoryId = null)
    }
    TickBee("筛选租金流水", value.rent, "bee-rent-toggle") {
        value = value.copy(rent = it, kind = if (it && value.kind == EntryType.TRANSFER) EntryType.ALL else value.kind)
    }
    if (value.rent) Small("在上述检索范围内，匹配分类、标签和备注中的租金关键词，不含转账。", lines = 5)
    if (value.kind != EntryType.TRANSFER) Picker("分类", "bee-filter-category",
        books.categories.filter { value.kind == EntryType.ALL || it.kind == value.kind.code }.map {
            it.id to ((if (it.kind == "income") "收入" else "支出") + " · " + it.label)
        }, value.categoryId) {
        value = value.copy(categoryId = it)
    }
    Picker("账户", "bee-filter-account", books.accounts.map { it.id to (it.name + " · " + it.currency) }, value.accountId) {
        value = value.copy(accountId = it)
    }
    Picker("标签", "bee-filter-tag", books.tags.map { it.id to it.name }, value.tagId) {
        value = value.copy(tagId = it)
    }
    PanelBox {
        Strong("金额范围", 16)
        Small("按每笔原币金额的绝对值筛选，包含上下限。留空表示不限。", lines = 5)
        Spacer(Modifier.height(7.dp))
        BeeField("最低金额", value.minimum, "bee-min", KeyboardType.Decimal, max = 15) {
            value = value.copy(minimum = it)
        }
        Spacer(Modifier.height(6.dp))
        BeeField("最高金额", value.maximum, "bee-max", KeyboardType.Decimal, max = 15) {
            value = value.copy(maximum = it)
        }
        if (!value.validRange) Small("需填写非负数，最低金额不能大于最高金额。", Copper, lines = 4)
    }
    BeeAction("应用筛选", Modifier.fillMaxWidth().testTag("bee-apply"),
        enabled = !model.busy && value.validRange) {
        model.search(value)
    }
    BeeAction("清空条件", Modifier.fillMaxWidth(), Panel, Quiet, !model.busy) { value = Filter() }
}

@Composable
private fun PendingBee(model: BeeState) {
    val pending = model.pending ?: return
    val context = LocalContext.current
    var verified by remember(pending.key) { mutableStateOf(false) }
    val zone = pending.zone
    Notice("这笔请求的结果尚未确认，可能已经写入。请根据账本、金额和时间核对。Litz 不会自动重发。", true)
    PanelBox {
        PairBee("服务", model.serviceHost)
        PairBee("账本", pending.ledgerTitle)
        if (pending.operation.isNotBlank()) PairBee("操作", pending.operation)
        else PairBee(pending.kind.title, money(pending.amount.toBigDecimal(), pending.currency))
        PairBee(if (pending.operation.isBlank()) "交易时间" else "提交时间",
            beeTime.format(pending.instant.atZone(zone)) + " · " + if (zone.id == "Z") "UTC" else zone.id)
    }
    val available = model.books?.ledgers?.singleOrNull { it.id == pending.ledgerId }
    when {
        pending.operation.isNotBlank() -> {
            Notice("请在对应账本检查最新记录或管理项，确认操作结果。若上传中断，附件可能已单独保存在云端。")
            BeeAction("在原版 App 核对", Modifier.fillMaxWidth(), Panel, Print, !model.busy) {
                launchOriginal(context, model, false)
            }
        }
        pending.ownerId == null -> Notice(BeeProblem.EXTERNAL_REVIEW.messageText, true)
        model.books != null && (available == null || available.ownerId != pending.ownerId ||
            available.currency != pending.currency) ->
            Notice("无法确认原账本的归属，请在原版核对。待核对记录仍会保留。", true)
        else -> BeeAction("查看交易当分钟的流水", Modifier.fillMaxWidth().testTag("bee-inspect"),
            SoftBlue, Lime, !model.busy, onClick = model::inspectPending)
    }
    if (model.site != null) BeeAction("在原版网页核对", Modifier.fillMaxWidth(), Panel, Print, !model.busy) {
        launchOriginal(context, model, true)
    }
    TickBee("我已核对入账结果，解除待核对状态", verified, "bee-verified") { verified = it }
    BeeAction("解除待核对，不再提交", Modifier.fillMaxWidth().testTag("bee-ack"),
        enabled = verified && !model.busy, onClick = model::acknowledge)
}

@Composable
private fun DetailBee(model: BeeState) {
    val row = model.detail ?: return
    val set = model.books ?: return
    val book = set.current ?: return
    PanelBox(color = Navy) {
        Small(row.kind.title + " · " + book.name, Cloud, lines = 4)
        Strong(money(row.amount, row.currency), 26, Color.White, lines = 3)
        if (row.native != null && row.currency != book.currency)
            Small("折合 " + money(row.native, book.currency), Foam, lines = 4)
    }
    PanelBox {
        PairBee("时间", beeTime.format(row.time.atZone(set.zone)) + " · " + set.zone.id)
        PairBee("分类", row.category)
        PairBee("账户", row.account)
        PairBee("标签", row.tags)
        PairBee("备注", row.note)
        PairBee("计算方式", (if (row.noStats) "不计入统计" else "计入统计") + " · " +
            if (row.noBudget) "不计入预算" else "计入预算")
        row.rentReason()?.let { PairBee("租金筛选依据", it) }
        if (row.creator.isNotBlank()) PairBee("创建人编号", row.creator)
        if (row.editor.isNotBlank()) PairBee("最近编辑人编号", row.editor)
    }
    if (set.verifiedOwner != null) BeeAction(
        if (set.canWrite && model.pending == null) "修改、删除或管理附件" else "查看云端附件",
        Modifier.fillMaxWidth(), SoftSea, Tide, !model.busy,
    ) {
        model.extraRead { protocol, current ->
            BeePanel(BeeRoute.DETAIL, protocol.verifiedItem(current, row.id, row.revision))
        }
    }
    val context = LocalContext.current
    BeeAction("在原版管理", Modifier.fillMaxWidth(), Panel, Print) { launchOriginal(context, model, true) }
}
