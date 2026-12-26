package site.litzs.pulse.beecount

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.PanelBox
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

// Fetch a whole table on explicit request only. No ledger, credential, selected
// pair or host settings are available to this HTTP function.
private const val MIXED = "https://api.frankfurter.dev/v2/rates.csv?base=EUR"
private const val ECB = "https://api.frankfurter.dev/v2/rates.csv?base=EUR&providers=ecb"
private const val NETWORK = "无法获取参考汇率。请检查网络或手动更换来源，当前汇率保持不变。"
private const val EXPIRED = "预览已过期，请重新获取参考汇率。"
private const val LIMIT = "汇率过低或超出支持范围，无法按四位小数应用。"
private const val PLAN = "折算后有周期或账户超出金额范围，请保留手工汇率。"
private const val CHANGED = "账本、账户或计划已变动，请重新获取。"
private const val TTL = 600_000L
private val priceSyntax = Regex("""[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]{1,2})?""")
private val unitSyntax = Regex("[A-Z]{3}")
private val minimum = BigDecimal("0.0001")
private val maximum = BigDecimal("100000000")
private val rawMaximum = BigDecimal("10000000000")

private data class Quote(val date: LocalDate, val value: BigDecimal?)
private data class Price(val date: String, val rate: String? = null, val error: String = "", val loss: Boolean = false)
private class QuoteTable(val data: Map<String, Quote>, val day: LocalDate, val fetched: Long) {
    fun valid() = LocalDate.now(ZoneOffset.UTC) == day && (SystemClock.elapsedRealtime() - fetched) in 0 until TTL

    fun cross(base: String, code: String): Price {
        val absent = Price("无报价", error = "此来源未提供对应币种。")
        val a = data[if (base == "EUR") code else base] ?: return absent
        val b = data[if (code == "EUR") base else code] ?: return absent
        val date = a.date.toString()
        if (a.date != b.date) return Price(date + " / " + b.date, error = "两种货币报价日期不同，请换源或手工维护。")
        val age = ChronoUnit.DAYS.between(a.date, day)
        if (age < 0L) return Price(date, error = "报价日期在未来，请检查系统时间。")
        if (age > 7L) return Price(date, error = "报价超过 7 天，已过期。")
        val invalid = Price(date, error = LIMIT)
        val to = if (base == "EUR") BigDecimal.ONE else a.value ?: return invalid
        val from = if (code == "EUR") BigDecimal.ONE else b.value ?: return invalid
        if (to < from * minimum) return invalid
        val value = to.divide(from, 4, RoundingMode.HALF_UP)
        if (value < minimum || value >= maximum) return invalid
        val loss = (value * from - to).abs().movePointRight(2) > to
        return Price(date, rate = value.toPlainString(), loss = loss)
    }
}

private fun parseQuote(raw: String): BigDecimal? {
    if (raw.length > 48 || !priceSyntax.matches(raw)) return null
    val exponent = raw.substringAfter('e', raw.substringAfter('E', "0")).toIntOrNull() ?: return null
    if (exponent !in -18..18) return null
    return runCatching { raw.toBigDecimal().setScale(18, RoundingMode.UNNECESSARY) }.getOrNull()
        ?.takeIf { it.signum() > 0 && it < rawMaximum }
}

private fun quoteTable(bytes: ByteArray): QuoteTable {
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    val lines = text.lineSequence().iterator()
    require(lines.hasNext() && lines.next().replace("\"", "") == "date,base,quote,rate")
    val prices = mutableMapOf<String, Quote>()
    for (line in lines) {
        if (line.isBlank()) continue
        require(prices.size <= 512 && line.length <= 256)
        val parts = line.split(',').map { it.trim().trim('"') }
        require(parts.size == 4 && parts[1] == "EUR")
        val code = parts[2]
        if (!unitSyntax.matches(code)) continue
        val price = parseQuote(parts[3])
        require(code != "EUR" || price?.compareTo(BigDecimal.ONE) == 0)
        require(prices.put(code, Quote(LocalDate.parse(parts[0]), price)) == null)
    }
    require(prices.size >= 2)
    return QuoteTable(prices, LocalDate.now(ZoneOffset.UTC), SystemClock.elapsedRealtime())
}

private val quoteClient by lazy {
    BeeHttp.base().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS).proxy(java.net.Proxy.NO_PROXY).build()
}

private suspend fun requestQuotes(ecb: Boolean): QuoteTable = suspendCancellableCoroutine { continuation ->
    val request = Request.Builder().url(if (ecb) ECB else MIXED)
        .header("Accept", "text/csv").header("Cache-Control", "no-cache").get().build()
    val call = quoteClient.newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
        override fun onResponse(call: Call, response: Response) {
            val outcome = runCatching {
                response.use {
                    require(it.code == 200)
                    quoteTable(it.body.byteStream().beeRead(128 * 1024))
                }
            }
            if (continuation.isActive) continuation.resumeWith(outcome)
        }
    })
}

private data class Impact(
    val book: BeeBookData, val net: Long, val updatedNet: Long, val accounts: Int, val plans: Int, val date: LocalDate,
)
private fun previewRates(book: BeeBookData, table: QuoteTable, selected: Set<String>, today: LocalDate): Impact {
    require(table.valid() && selected.isNotEmpty())
    val rates = selected.associateWith { code ->
        require(code != book.currency)
        requireNotNull(table.cross(book.currency, code).rate)
    }
    var count = 0
    var plans = 0
    val wallets = book.accounts.map { wallet ->
        val rate = rates[wallet.currency] ?: return@map wallet
        count++
        wallet.copy(rate = rate)
    }
    val schedules = book.schedules.map { plan ->
        val row = plan.template
        val rate = rates[row.currency] ?: return@map plan
        val base = beeConverted(row.amount, rate)
        require(base in 1..BEE_MONEY_LIMIT)
        plans++
        plan.copy(template = row.copy(baseAmount = base))
    }
    require(count + plans > 0)
    val next = book.copy(accounts = wallets, schedules = schedules)
    next.validate()
    val before = book.totals(today)
    val after = next.totals(today)
    return Impact(next, before.assets - before.debts, after.assets - after.debts, count, plans, today)
}

private class FxPanel {
    var expanded by mutableStateOf(false)
    var ecb by mutableStateOf(false)
    var lookup by mutableStateOf("")
    var work by mutableStateOf<Job?>(null)
    var prices by mutableStateOf<QuoteTable?>(null)
    var selected by mutableStateOf(emptySet<String>())
    var preview by mutableStateOf<Impact?>(null)
    var confirmed by mutableStateOf(false)
    var error by mutableStateOf("")
    var generation = 0L

    fun reset(close: Boolean = false) {
        generation++
        work?.cancel()
        work = null
        prices = null
        selected = emptySet()
        preview = null
        confirmed = false
        error = ""
        lookup = ""
        if (close) expanded = false
    }
    fun toggle(code: String) {
        selected = if (code in selected) selected - code else selected + code
        preview = null
        confirmed = false
        error = ""
    }
}

@Composable
internal fun BeeFx(ui: BeeLocalState) = key(ui.book.id, ui.data.revision, ui.hidden) {
    val book = ui.book
    val panel = remember { FxPanel() }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val revision = ui.data.revision
    fun available() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
        !ui.stale && !ui.busy && ui.library?.revision == revision && !ui.hidden &&
        ui.book === book && Part.BEECOUNT.enabled(context)
    DisposableEffect(panel, lifecycle) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) panel.reset(close = true)
        }
        lifecycle.addObserver(listener)
        onDispose {
            lifecycle.removeObserver(listener)
            panel.reset(close = true)
        }
    }
    val current = panel.prices
    LaunchedEffect(current) {
        if (current != null) {
            while (current.valid()) delay(15_000)
            if (panel.prices === current) {
                panel.reset()
                panel.error = EXPIRED
            }
        }
    }
    if (!ui.hidden) PanelBox {
        TextButton(enabled = !ui.stale && !ui.busy, onClick = {
            if (panel.expanded) panel.reset(close = true) else panel.expanded = true
        }) { Text(if (panel.expanded) "收起公开参考汇率" else "公开参考汇率") }
        if (panel.expanded) {
            val ready = !ui.busy && !ui.stale && panel.work == null
            Text("仅点击获取时联网。Frankfurter 会收到一次固定欧元全表请求和网络地址。账本、余额和所选币种留在本机。")
            Text("按 1 单位外币折合本位币。报价以 UTC 为准，超过 7 天或不同日的价格不应用。仅供参考。")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !panel.ecb, onClick = {
                    if (panel.ecb) { panel.reset(); panel.ecb = false }
                }, label = { Text("Frankfurter 综合") })
                FilterChip(selected = panel.ecb, onClick = {
                    if (!panel.ecb) { panel.reset(); panel.ecb = true }
                }, label = { Text("欧洲央行") })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = ready, onClick = {
                    if (!available()) return@Button
                    panel.reset()
                    val token = panel.generation
                    val ecb = panel.ecb
                    panel.work = scope.launch {
                        try {
                            val result = requestQuotes(ecb)
                            ensureActive()
                            if (token == panel.generation && panel.expanded && available()) panel.prices = result
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { if (token == panel.generation) panel.error = NETWORK }
                        finally { if (token == panel.generation) panel.work = null }
                    }
                }) { Text("获取参考汇率") }
                TextButton(onClick = { panel.reset(close = true) }) { Text("取消并收起") }
            }
            if (panel.work != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.error.isNotBlank()) Text(panel.error, color = MaterialTheme.colorScheme.error)
            if (current != null) {
                val base = book.currency
                val newest = remember(current) { current.data.values.maxOf { it.date } }
                Text("Frankfurter " + (if (panel.ecb) "欧洲央行" else "综合") + " · 全表最新日期 " + newest)
                Text("本位币 $base · 仅更新勾选币种的账户和周期模板，历史流水保持不变。预览 10 分钟内有效。")
                val currencies = (book.accounts.map { it.currency } + book.schedules.map { it.template.currency })
                    .filterNot { it == base }.toSortedSet()
                if (currencies.isEmpty()) Text("暂无外币账户或周期。可先查价，新建账户时再填入。")
                for (code in currencies) {
                    val price = current.cross(base, code)
                    val accounts = book.accounts.filter { it.currency == code }
                    val plans = book.schedules.filter { it.template.currency == code }
                    val prior = accounts.map { it.rate }.distinct()
                    val rate = price.rate
                    val change = rate != null && (prior.any { it.toBigDecimal().compareTo(rate.toBigDecimal()) != 0 } ||
                        plans.any { runCatching { beeConverted(it.template.amount, rate) }.getOrNull() != it.template.baseAmount })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(code in panel.selected, enabled = ready && change, onCheckedChange = { panel.toggle(code) })
                        Column(Modifier.weight(1f)) {
                            val old = if (prior.isEmpty()) "周期" else prior.joinToString("、")
                            Text("$code  $old → " + (rate ?: "—") + " $base")
                            Text(price.date + when {
                                price.error.isNotEmpty() -> " · " + price.error
                                price.loss -> " · 四位舍入偏差超过 1%"
                                !change -> " · 未变"
                                prior.isNotEmpty() && prior.all { it.toBigDecimal().compareTo(rate.toBigDecimal()) == 0 } -> " · 仅周期折算变动"
                                else -> ""
                            })
                        }
                    }
                }
                OutlinedTextField(panel.lookup, {
                    panel.lookup = it.uppercase().filter { c -> c in 'A'..'Z' }.take(3)
                }, Modifier.fillMaxWidth(), label = { Text("本机查价 · USD") },
                    singleLine = true, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters))
                if (panel.lookup.length == 3 && panel.lookup != base) {
                    val price = current.cross(base, panel.lookup)
                    Text((price.rate?.let { "1 " + panel.lookup + " ≈ $it $base" } ?: price.error) + " · " + price.date +
                        if (price.loss) " · 四位舍入偏差超过 1%" else "")
                }
                Button(enabled = ready && panel.selected.isNotEmpty(), onClick = {
                    if (!available() || !current.valid()) {
                        panel.reset()
                        panel.error = EXPIRED
                        return@Button
                    }
                    panel.confirmed = false
                    panel.error = ""
                    panel.preview = null
                    val token = panel.generation
                    val picked = panel.selected
                    val date = ui.today
                    panel.work = scope.launch {
                        try {
                            val preview = withContext(Dispatchers.Default) { previewRates(book, current, picked, date) }
                            if (token == panel.generation && picked == panel.selected && available() && current.valid()) {
                                panel.preview = preview
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { if (token == panel.generation) panel.error = PLAN }
                        finally { if (token == panel.generation) panel.work = null }
                    }
                }) { Text("预览所选变动") }
                panel.preview?.let { review ->
                    Text("估算净资产 " + ui.mask(review.net) + " → " + ui.mask(review.updatedNet))
                    Text("影响 " + review.accounts + " 个账户、" + review.plans + " 个周期（含隐藏账户及暂停计划）。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(panel.confirmed, { panel.confirmed = it }, enabled = ready)
                        Text("已核对报价，替换所选币种现有汇率（含手工值）。")
                    }
                    Button(enabled = ready && panel.confirmed, onClick = {
                        if (!available() || !current.valid() || panel.prices !== current ||
                            panel.preview !== review || !panel.confirmed || !panel.expanded || review.date != LocalDate.now()) {
                            panel.reset()
                            panel.error = if (!current.valid()) EXPIRED else CHANGED
                        } else {
                            panel.reset(close = true)
                            ui.update(review.book, "已按选择更新资产汇率，历史流水折算金额未变。")
                        }
                    }) { Text("确认应用") }
                }
            }
        }
    }
    Unit
}
