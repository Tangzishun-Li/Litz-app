package site.litzs.pulse.beecount

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Currency
import java.util.Locale

// This is the complete input to the renderer. No account, book, transaction
// identifier, free text, image, tag or category ever reaches the bitmap.
private data class PosterData(
    val range: BeeDates, val annual: Boolean, val currency: String, val expenseOnly: Boolean,
    val income: Long, val expense: Long, val days: Int, val count: Int, val streak: Long,
    val series: List<BeeReportPoint>,
)

private fun posterData(book: BeeBookData, pane: BeePane.Poster, expenseOnly: Boolean): PosterData {
    val rows = book.entries.filter { it.day in pane.range && it.counted && (!expenseOnly || it.expense) }
    val totals = rows.beeFigures()
    val days = rows.mapTo(hashSetOf()) { it.day }
    return PosterData(pane.range, pane.annual, book.currency, expenseOnly, totals.income, totals.expense,
        days.size, rows.size, longestBeeStreak(days)?.length ?: 0L, beeReportPoints(rows, pane.range, book.startDay))
}

@Composable
internal fun LocalPoster(ui: BeeLocalState, pane: BeePane.Poster) {
    val app = LocalContext.current.applicationContext
    if (ui.hidden || !Part.BEECOUNT.enabled(app)) {
        Notice("当前已隐藏金额，无法生成或保存分享卡片。")
        return
    }
    val scope = rememberCoroutineScope()
    val book = ui.book
    val revision = ui.data.revision
    var expenseOnly by remember { mutableStateOf(true) }
    var picture by remember(revision, expenseOnly) { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun valid() = Part.BEECOUNT.enabled(app) && ui.pane == pane && ui.library?.revision == revision && !ui.hidden && !ui.stale
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val image = picture
        if (uri != null && image != null && valid() && !busy) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        require(uri.scheme == "content")
                        ensureActive()
                        check(valid())
                        requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { stream ->
                            ensureActive()
                            check(valid())
                            check(image.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        }
                    }
                    message = "已保存 PNG 卡片。"
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { message = "保存未完成，请核对目标文件并重试。" }
                  finally { busy = false }
            }
        }
    }
    Strong(if (pane.annual) "年度收支卡片" else "月度收支卡片", 19)
    Small("${pane.range.from} 至 ${pane.range.to} · ${book.currency}")
    Small("仅汇总计入统计的收支，剔除转账。图片不含账本名、账户、分类、标签、备注、单号或附件。", lines = 5)
    LocalToggle("仅展示支出，隐藏收入和结余", expenseOnly) {
        if (!busy) { expenseOnly = it; message = "" }
    }
    if (picture == null) {
        BeeAction(if (busy) "正在生成…" else "在本机生成预览", Modifier.fillMaxWidth(), enabled = !busy && !ui.stale) {
            if (!valid()) return@BeeAction
            val hiddenIncome = expenseOnly
            busy = true
            message = ""
            scope.launch {
                try {
                    val preview = withContext(Dispatchers.Default) {
                        val data = posterData(book, pane, hiddenIncome)
                        if (data.count == 0) null else drawBeePoster(app, data)
                    }
                    if (valid() && expenseOnly == hiddenIncome) {
                        picture = preview
                        if (preview == null) message = if (hiddenIncome) "所选期间没有计入统计的支出。" else "所选期间没有计入统计的收支。"
                    }
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { message = "无法生成预览，请重新打开卡片。" }
                  finally { busy = false }
            }
        }
    } else {
        picture?.let { preview ->
            Image(preview.asImageBitmap(), "收支卡片预览", Modifier.fillMaxWidth().aspectRatio(3f / 4f), contentScale = ContentScale.Fit)
        }
        Small("1080 × 1440 · 保存为未加密 PNG。请核对金额和文件位置。", lines = 3)
        BeeAction(if (busy) "正在保存…" else "选择位置并保存", Modifier.fillMaxWidth(), color = Tide,
            enabled = !busy && !ui.stale) {
            if (valid()) runCatching { export.launch("Litz-${pane.range.from}.png") }
                .onFailure { message = "无法打开文件选择器。" }
        }
    }
    if (message.isNotEmpty()) Notice(message)
}

private fun drawBeePoster(context: Context, data: PosterData): Bitmap {
    val bitmap = Bitmap.createBitmap(1080, 1440, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val regular = runCatching { context.resources.getFont(R.font.lxgw_wenkai_regular) }.getOrDefault(Typeface.DEFAULT)
    val bold = runCatching { context.resources.getFont(R.font.lxgw_wenkai_medium) }.getOrDefault(Typeface.DEFAULT_BOLD)
    val forest = 0xff0a554a.toInt()
    val mint = 0xffa4efd4.toInt()
    val ivory = 0xfff3f4ed.toInt()
    val white = 0xffffffff.toInt()
    val ink = 0xff163633.toInt()
    val muted = 0xff52726c.toInt()
    val teal = 0xff09826e.toInt()
    val warm = 0xffd26a42.toInt()
    val precision = Currency.getInstance(data.currency).defaultFractionDigits.coerceIn(0, 4)
    val decimal = DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.ROOT)).apply {
        minimumFractionDigits = precision
        maximumFractionDigits = 4
        roundingMode = RoundingMode.HALF_UP
    }
    fun money(value: Long) = decimal.format(BigDecimal.valueOf(value, 4))
    fun rect(left: Float, top: Float, right: Float, bottom: Float, radius: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
    }
    fun text(value: String, x: Int, baseline: Int, size: Int, color: Int, width: Int, strong: Boolean = false) {
        paint.color = color
        paint.typeface = if (strong) bold else regular
        paint.style = Paint.Style.FILL
        paint.textSize = size.toFloat()
        val actual = paint.measureText(value)
        if (actual > width) paint.textSize *= width / actual
        canvas.drawText(value, x.toFloat(), baseline.toFloat(), paint)
    }
    val label = data.range.from.let { if (data.annual) "${it.year} 年" else "${it.year} 年 ${it.monthValue} 月" }
    canvas.drawColor(ivory)
    text("Litz   /   蜜蜂记账", 58, 81, 37, forest, 585, true)
    text(if (data.annual) "年度回顾" else "月度小结", 845, 81, 32, muted, 175)
    rect(52f, 120f, 1028f, 650f, 55f, forest)
    canvas.save()
    canvas.clipRect(570, 120, 1028, 650)
    paint.color = 0x1745ccaa
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 4f
    for (i in 0..9) canvas.drawCircle(870f, 299f, 90f + i * 23f, paint)
    canvas.restore()
    text("$label  ·  ${data.currency}", 101, 204, 39, mint, 810)
    text(if (data.expenseOnly) "支出合计" else "收支结余", 101, 298, 40, white, 775)
    text(money(if (data.expenseOnly) data.expense else data.income - data.expense), 94, 429, 118, white, 890, true)
    rect(104f, 484f, 970f, 486f, 1f, 0x45ffffff)
    if (data.expenseOnly) {
        text("记录期间", 102, 544, 31, mint, 740)
        text("${data.range.from}   —   ${data.range.to}", 102, 605, 40, white, 856, true)
    } else {
        text("收入", 102, 544, 31, mint, 395)
        text(money(data.income), 102, 605, 49, white, 406, true)
        text("支出", 555, 544, 31, 0xffffc3a5.toInt(), 395)
        text(money(data.expense), 555, 605, 49, white, 408, true)
    }
    rect(52f, 686f, 1028f, 1094f, 48f, white)
    text(if (data.annual) "逐月趋势" else "逐日趋势", 99, 758, 38, ink, 440, true)
    if (!data.expenseOnly) {
        rect(685f, 733f, 704f, 752f, 9f, teal)
        text("收入", 717, 755, 28, muted, 92)
    }
    rect(847f, 733f, 866f, 752f, 9f, warm)
    text("支出", 879, 755, 28, muted, 93)
    for (i in 0..3) {
        val y = 811f + 60f * i
        rect(103f, y, 976f, y + 2f, 1f, 0xffe8ede8.toInt())
    }
    val maximum = data.series.maxOf { maxOf(it.figures.expense, it.figures.income) }.coerceAtLeast(1L)
    val step = 874f / data.series.size
    val width = minOf(21f, step * if (data.expenseOnly) .55f else .34f)
    fun bar(center: Float, amount: Long, color: Int) {
        if (amount <= 0L) return
        val height = maxOf(3f, 179f * (amount.toDouble() / maximum).toFloat())
        rect(center - width / 2, 991f - height, center + width / 2, 991f, width / 3f, color)
    }
    data.series.forEachIndexed { index, point ->
        val x = 103f + step * (index + .5f)
        if (!data.expenseOnly) bar(x - width * .63f, point.figures.income, teal)
        bar(if (data.expenseOnly) x else x + width * .63f, point.figures.expense, warm)
        if (data.annual || index == 0 || index % 7 == 0 && index < data.series.lastIndex - 2 || index == data.series.lastIndex) {
            text(point.label, (x - 23f).toInt(), 1051, 24, muted, 57)
        }
    }
    rect(52f, 1128f, 1028f, 1323f, 45f, 0xffdcece3.toInt())
    listOf("记录笔数" to "${data.count} 笔", "记录天数" to "${data.days} 天", "最长连续" to "${data.streak} 天")
        .forEachIndexed { i, (title, value) ->
            val x = 100 + i * 319
            text(title, x, 1195, 30, muted, 246)
            text(value, x, 1270, 48, ink, 258, true)
        }
    text("${data.range.from}  —  ${data.range.to}", 64, 1391, 27, muted, 564)
    text(if (data.expenseOnly) "仅统计支出" else "不含转账", 835, 1391, 27, muted, 183)
    return bitmap
}
