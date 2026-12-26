package site.litzs.pulse.beecount

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class WalletPoint(
    val month: YearMonth,
    val assets: Long, val debt: Long, val incoming: Long, val outgoing: Long,
) {
    fun amount(line: Int) = when (line) { 1 -> assets; 2 -> debt; else -> assets - debt }
}

/** Keep transfers out of income reports but count both legs in the correct account currency. */
internal fun BeeBookData.walletHistory(today: LocalDate, focus: String, unit: String): List<WalletPoint> {
    val wallets = accounts.filter {
        if (focus.isNotBlank()) it.name == focus else unit.isEmpty() || it.currency == unit
    }
    val first = YearMonth.from(today).minusMonths(12)
    val changes = wallets.associate { it.name to LongArray(13).apply { this[0] = it.initial } }
    val incoming = LongArray(13)
    val outgoing = LongArray(13)
    for (row in entries) {
        if (row.day > today) continue
        val i = ChronoUnit.MONTHS.between(first, YearMonth.from(row.day)).toInt().coerceIn(0, 12)
        changes[row.account]?.let { delta ->
            if (row.kind == "income") {
                delta[i] += row.amount
                if (focus.isNotEmpty()) incoming[i] += row.amount
            } else {
                delta[i] -= row.amount
                if (focus.isNotEmpty()) outgoing[i] += row.amount
            }
        }
        if (row.transfer) changes[row.toAccount]?.let { delta ->
            delta[i] += row.toAmount
            if (focus.isNotEmpty()) incoming[i] += row.toAmount
        }
    }
    val assets = LongArray(13)
    val debts = LongArray(13)
    for (wallet in wallets) {
        var balance = 0L
        changes.getValue(wallet.name).forEachIndexed { i, change ->
            balance += change
            val amount = if (focus.isBlank() && unit.isEmpty()) beeConverted(balance, wallet.rate) else balance
            if (amount > 0) assets[i] += amount else debts[i] -= amount
        }
    }
    return List(13) { i -> WalletPoint(first.plusMonths(i.toLong()), assets[i], debts[i], incoming[i], outgoing[i]) }
}

@Composable
internal fun AssetControls(ui: BeeLocalState, focus: BeeWallet?) {
    val codes = ui.book.accounts.map { it.currency }.distinct()
    val hidden = ui.book.accounts.count { it.hidden }
    if (focus != null) {
        Section(focus.name, "全部账户") { ui.walletFocus = "" }
    } else if (hidden > 0 || codes.any { it != ui.book.currency }) {
        LocalStrip {
            if (codes.any { it != ui.book.currency }) {
                LocalChip("统一折算", ui.assetUnit.isEmpty()) { ui.assetUnit = "" }
                codes.forEach { code -> LocalChip(code, ui.assetUnit == code) { ui.assetUnit = code } }
            }
            if (hidden > 0) LocalChip("已隐藏 $hidden", ui.showHiddenWallets, color = 0) {
                ui.showHiddenWallets = !ui.showHiddenWallets
            }
        }
        if (hidden > 0) Small("隐藏账户仍计入净资产。")
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
internal fun WalletHistory(ui: BeeLocalState, focus: BeeWallet?) {
    val book = ui.book
    val today = ui.today
    val unit = if (focus == null) ui.assetUnit else ""
    val currency = focus?.currency ?: unit.ifEmpty { book.currency }
    val series = remember(book, today, focus, unit) { book.walletHistory(today, focus?.name.orEmpty(), unit) }
    var count by remember { mutableIntStateOf(6) }
    var line by remember(focus) { mutableIntStateOf(0) }
    var active by remember(count, focus, unit) { mutableIntStateOf(count - 1) }
    val samples = series.takeLast(count)
    val values = samples.map { it.amount(line) }
    val month = samples[active].month
    val amount = values[active]
    val diff = amount - series[series.size - count + active - 1].amount(line)
    val tint = if (line == 2) Copper else Tide
    PanelBox {
        Strong(if (focus == null) "净值走势 · $currency" else "余额走势 · $currency", 17)
        Spacer(Modifier.height(10.dp))
        LocalStrip {
            listOf(3, 6, 12).forEach { n -> LocalChip("$n 个月", count == n) { count = n } }
        }
        if (focus == null) {
            Spacer(Modifier.height(6.dp))
            LocalStrip {
                listOf("净资产", "总资产", "总负债").forEachIndexed { i, name ->
                    LocalChip(name, line == i, color = if (i == 2) 1 else 0) { line = i }
                }
            }
        }
        LocalPair("$month" + if (month == YearMonth.from(today)) "  至今" else "  期末", ui.mask(amount, currency), tint)
        Canvas(Modifier.fillMaxWidth().height(125.dp).pointerInput(count) {
            detectTapGestures { pos ->
                val pad = 10.dp.toPx()
                active = ((pos.x - pad) * (count - 1) / (size.width - pad * 2).coerceAtLeast(1f)).roundToInt().coerceIn(0, count - 1)
            }
        }) {
            val pad = 10.dp.toPx()
            val high = values.max()
            val low = values.min()
            fun y(v: Long) = if (high == low) size.height / 2 else
                size.height - pad - (v - low).toFloat() / (high - low) * (size.height - 2 * pad)
            val points = values.mapIndexed { i, value ->
                Offset(pad + (size.width - pad * 2) * i / (count - 1), y(value))
            }
            repeat(4) { i ->
                val row = pad + (size.height - 2 * pad) * i / 3
                drawLine(Line, Offset(pad, row), Offset(size.width - pad, row), 1.dp.toPx())
            }
            if (low < 0 && high > 0) drawLine(Quiet, Offset(pad, y(0)), Offset(size.width - pad, y(0)), 1.dp.toPx())
            val path = Path().apply {
                moveTo(points.first().x, points.first().y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
            }
            drawPath(path, tint, style = Stroke(2.5.dp.toPx()))
            path.lineTo(size.width - pad, size.height)
            path.lineTo(pad, size.height)
            path.close()
            drawPath(path, Brush.verticalGradient(listOf(tint.copy(alpha = .22f), tint.copy(alpha = 0f))))
            points.forEachIndexed { i, point ->
                if (i == active) {
                    drawLine(tint.copy(alpha = .4f), Offset(point.x, pad), Offset(point.x, size.height), 1.dp.toPx())
                    drawCircle(tint.copy(alpha = .2f), 9.dp.toPx(), point)
                }
                drawCircle(tint, if (i == active) 5.dp.toPx() else 3.dp.toPx(), point)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            samples.forEachIndexed { i, point ->
                if (count <= 6 || i % 2 == 0 || i == samples.lastIndex)
                    Small("${point.month.monthValue}月", if (active == i) tint else Quiet)
            }
        }
        LocalPair("当月变化", (if (diff > 0) "+" else "") + ui.mask(diff, currency), if (diff < 0) Copper else Print)
        if (focus != null) {
            LocalPair("收入与转入", ui.mask(samples[active].incoming, currency), Tide)
            LocalPair("支出与转出", ui.mask(samples[active].outgoing, currency), Copper)
        }
        Small("点选月份查看变化。按当前期初余额回算，统一折算时使用最新汇率。", lines = 3)
        if (unit.isEmpty()) LocalPair("查看该月流水", month.toString(), Tide) {
            ui.flow(BeeFind(BeeDates(month.atDay(1), minOf(today, month.atEndOfMonth())), account = focus?.name.orEmpty()))
        }
    }
}

@Composable
internal fun AssetMix(ui: BeeLocalState, balances: Map<String, Long>) {
    val code = ui.assetUnit.ifBlank { ui.book.currency }
    val grouped = ui.book.accounts.filter { ui.assetUnit.isEmpty() || it.currency == code }
        .map { account ->
            val balance = balances.getValue(account.name)
            account to if (ui.assetUnit.isEmpty()) beeConverted(balance, account.rate) else balance
        }.filter { it.second != 0L }.sortedByDescending { abs(it.second) }
    if (grouped.isEmpty()) return
    var full by remember(ui.assetUnit) { mutableStateOf(false) }
    PanelBox {
        listOf(false, true).forEach { debt ->
            val items = grouped.filter { (it.second < 0) == debt }
            if (items.isNotEmpty()) {
                val total = items.sumOf { abs(it.second) }
                Strong(if (debt) "负债构成" else "资产构成", 17)
                val visible = items.filter { !it.first.hidden || ui.showHiddenWallets }
                val privateAmount = if (ui.showHiddenWallets) 0L else items.filter { it.first.hidden }.sumOf { abs(it.second) }
                visible.take(if (full) visible.size else 4).forEach { (wallet, value) ->
                    val pct = abs(value).toFloat() / total
                    val tint = if (debt) Copper else beeColors[wallet.color]
                    LocalPair(wallet.name + if (wallet.hidden) " · 已隐藏" else "",
                        String.format(Locale.ROOT, "%.1f%%  ", pct * 100) + ui.mask(value, code), tint) {
                        ui.walletFocus = wallet.name
                    }
                    Box(Modifier.fillMaxWidth().height(5.dp).background(Line, RoundedCornerShape(4.dp))) {
                        Box(Modifier.fillMaxWidth(pct.coerceIn(0f, 1f)).fillMaxHeight().background(tint, RoundedCornerShape(4.dp)))
                    }
                }
                if (privateAmount > 0L)
                    LocalPair("隐藏账户合计", String.format(Locale.ROOT, "%.1f%%", 100.0 * privateAmount / total))
                Spacer(Modifier.height(10.dp))
            }
        }
        if (grouped.filter { ui.showHiddenWallets || !it.first.hidden }.count { it.second > 0 } > 4 || grouped.count { it.second < 0 && (ui.showHiddenWallets || !it.first.hidden) } > 4)
            LocalChip(if (full) "收起" else "显示全部") { full = !full }
    }
}

internal fun beeNextCardDate(day: Int, today: LocalDate): LocalDate? {
    if (day !in 1..31) return null
    fun date(month: YearMonth) = month.atDay(minOf(day, month.lengthOfMonth()))
    val month = YearMonth.from(today)
    return date(month).takeIf { it >= today } ?: date(month.plusMonths(1))
}

@Composable
internal fun WalletInfo(ui: BeeLocalState, wallet: BeeWallet, balance: Long) {
    val tags = buildList {
        if (wallet.hidden) add("已隐藏")
        if (wallet.defaultExpense) add("默认支出")
        if (wallet.defaultIncome) add("默认收入")
        if (!ui.hidden && wallet.bank.isNotBlank()) add(wallet.bank)
        if (!ui.hidden && wallet.lastFour.isNotBlank()) add("尾号 ${wallet.lastFour}")
    }
    if (tags.isNotEmpty()) Small(tags.joinToString(" · "), lines = 3)
    if (ui.hidden) return
    if (wallet.creditLimit > 0) {
        LocalPair("可用额度", ui.mask(wallet.creditLimit + minOf(balance, 0), wallet.currency))
        LocalPair("信用额度", ui.mask(wallet.creditLimit, wallet.currency))
    }
    beeNextCardDate(wallet.billingDay, ui.today)?.let { Small("出账日  $it") }
    beeNextCardDate(wallet.paymentDueDay, ui.today)?.let {
        val days = ChronoUnit.DAYS.between(ui.today, it)
        val whenText = when (days) { 0L -> "今天"; 1L -> "明天"; else -> "$days 天后" }
        Small("还款日  $it  ·  $whenText", if (days <= 3) Copper else Quiet)
    }
    if (wallet.note.isNotBlank()) Small(wallet.note, lines = 5)
}
