package site.litzs.pulse.beecount

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

internal const val BEE_HIDDEN_EDIT_HINT = "金额和备注已隐藏。轻点账本旁的眼睛，恢复显示后即可编辑。"
internal const val BEE_HIDDEN_FILTER_HINT = "金额已隐藏。恢复显示后可查看和修改筛选范围。"

internal enum class BeeArea(val title: String) {
    HOME("概览"), FLOW("流水"), DAYS("日历"), MONEY("资产"), REPORT("统计"), BUDGET("预算"),
    REPEAT("周期"), BOOKS("账本"), GROUPS("分类"), LABELS("标签"), DATA("数据"), SETUP("设置"),
}

internal sealed class BeePane(val title: String) {
    data class Edit(
        val row: BeeRow? = null, val repeat: Boolean = false, val rule: BeePeriodical? = null,
        val category: String = "", val note: String = "", val day: LocalDate? = null,
        val nonce: String = beeId(), val duplicate: Boolean = false, val continueEntry: Boolean = false,
        val repayment: BeeWallet? = null,
    ) : BeePane(when {
        repeat -> if (rule != null) "编辑周期记账" else "新建周期记账"
        row == null || duplicate -> "记一笔"
        else -> "编辑流水"
    })
    data class Detail(val row: BeeRow) : BeePane("流水详情")
    data class Lens(val category: BeeCategory? = null, val tag: BeeLocalTag? = null) :
        BeePane(if (tag != null) "标签详情" else "分类详情")
    data class Move(val ids: Set<String>) : BeePane("跨账本移动")
    data class Poster(val range: BeeDates, val annual: Boolean) : BeePane("生成分享卡片")
    data class Wallet(val wallet: BeeWallet? = null) : BeePane(if (wallet == null) "新建账户" else "编辑账户")
    data class Reconcile(val wallet: BeeWallet) : BeePane("余额对账")
    data class Book(val book: BeeBookData? = null) : BeePane(if (book == null) "新建账本" else "账本资料")
    data class Group(val original: BeeCategory? = null, val kind: String = "expense") :
        BeePane(if (original == null) "新建分类" else "编辑分类")
    data class Label(val tag: BeeLocalTag? = null) : BeePane(if (tag == null) "新建标签" else "编辑标签")
    data class Limit(val category: BeeCategory? = null) : BeePane("设置月预算")
    data class Confirm(val question: String, val action: () -> Unit) : BeePane("请确认")
    data object Filter : BeePane("筛选流水")
    data object Batch : BeePane("批量管理")
    data object Cards : BeePane("自定义概览")
}

internal data class BeeFind(
    val range: BeeDates? = null, val query: String = "", val kind: String = "", val category: String = "",
    val account: String = "", val tag: String = "", val floor: Long? = null, val ceiling: Long? = null,
    val rent: Boolean = false, val includeChildren: Boolean = false, val stats: Boolean = false,
    val budget: Boolean = false, val onlyReceipts: Boolean = false, val groupKind: String = "",
    val uncategorized: Boolean = false, val unassigned: Boolean = false,
    val advanced: BeeAdvanced = BeeAdvanced(),
) {
    fun rows(book: BeeBookData): List<BeeRow> {
        val children = if (includeChildren && category.isNotEmpty()) book.categories
            .filter { it.parent == category && (kind.isBlank() || it.kind == kind) }.map { it.name }.toSet() else emptySet()
        val terms = when {
            query.isBlank() -> emptyList()
            advanced.everyWord -> query.trim().split(Regex("\\s+")).distinct()
            else -> listOf(query.trim())
        }
        return book.entries.filter { row ->
            (range == null || row.day in range) &&
                (kind.isBlank() || row.kind == kind) &&
                (groupKind.isBlank() || row.kind == groupKind) &&
                (category.isBlank() || category == row.category || row.category in children) &&
                (account.isBlank() || row.account == account || row.toAccount == account) &&
                (!uncategorized || !row.transfer && row.category.isEmpty()) && (!unassigned || row.account.isEmpty()) &&
                (tag.isBlank() || tag in row.tags) &&
                (floor == null || row.baseAmount >= floor) && (ceiling == null || row.baseAmount <= ceiling) &&
                (!stats || row.counted) && (!budget || row.budgeted) &&
                (!onlyReceipts || row.receipt != null) &&
                (!rent || !row.transfer && (row.category + row.tags.joinToString(" ") + row.note)
                    .let { "租金" in it || "房租" in it || it.contains("rent", true) }) &&
                terms.all { term ->
                    if (advanced.noteOnly) row.note.contains(term, ignoreCase = true) else beeQuery(row, term)
                }
        }.let { advanced.filter(book, it) }
    }
}

internal class BeeLocalState(private val app: Context, private val scope: CoroutineScope) {
    var library by mutableStateOf<BeeLibrary?>(null)
        private set
    val data get() = checkNotNull(library)
    val book get() = data.active
    var area by mutableStateOf(BeeArea.HOME)
        private set
    var source by mutableStateOf(BeeArea.HOME)
    var pane by mutableStateOf<BeePane?>(null)
        private set
    var status by mutableStateOf("")
    var problem by mutableStateOf("")
    var busy by mutableStateOf(false)
    var stale by mutableStateOf(false)
    var today by mutableStateOf(LocalDate.now())
    var month by mutableStateOf(YearMonth.now())
    var day by mutableStateOf(LocalDate.now())
    var filter by mutableStateOf(BeeFind())
    var selection by mutableStateOf(setOf<String>())
    var walletFocus by mutableStateOf("")
    var assetUnit by mutableStateOf("")
    var showHiddenWallets by mutableStateOf(false)
    var queryHistory by mutableStateOf(emptyList<String>())
    var ordering by mutableIntStateOf(0)
    var reportSpan by mutableIntStateOf(2)
    var reportDate by mutableStateOf(LocalDate.now())
    var custom by mutableStateOf(BeeDates.month(YearMonth.now()))
    val hidden get() = data.hidden

    fun mask(amount: Long, currency: String = book.currency) =
        if (hidden) "••••" else (if (currency == "CNY") "¥" else "$currency ") + beePlain(amount)

    fun dailyAverage(total: Long, days: Long): String {
        if (hidden) return "••••"
        val currency = book.currency
        val precision = java.util.Currency.getInstance(currency).defaultFractionDigits.coerceIn(0, 4)
        val value = java.math.BigDecimal.valueOf(total, 4)
            .divide(java.math.BigDecimal.valueOf(days.coerceAtLeast(1L)), precision, java.math.RoundingMode.HALF_UP)
        return (if (currency == "CNY") "¥" else "$currency ") + value.toPlainString()
    }

    fun togglePrivacy() { queryHistory = emptyList(); save(data.copy(hidden = !hidden), "") }

    fun select(target: BeeArea) {
        if (busy) return
        area = target
        selection = emptySet()
        source = BeeArea.HOME
        problem = ""
        status = ""
    }

    fun flow(find: BeeFind) {
        val previous = area
        select(BeeArea.FLOW)
        if (previous != BeeArea.FLOW) source = previous
        filter = find
        pane = null
    }

    internal fun requiresVisibleAmounts(edit: BeePane): Boolean {
        val current = library ?: return false
        if (!current.hidden) return false
        val active = current.active
        return when (edit) {
            is BeePane.Edit -> edit.row != null || edit.rule != null || edit.repayment != null || edit.note.isNotBlank()
            is BeePane.Book -> edit.book != null && (edit.book.cover.isNotBlank() || edit.book.coverImage != null)
            is BeePane.Wallet -> edit.wallet != null
            is BeePane.Reconcile -> true
            is BeePane.Limit -> (edit.category?.budget ?: active.budget) > 0L
            else -> false
        }
    }

    fun open(edit: BeePane) {
        if (busy) return
        problem = ""
        status = ""
        if (requiresVisibleAmounts(edit)) {
            problem = BEE_HIDDEN_EDIT_HINT
            return
        }
        pane = edit
    }

    fun back() {
        if (busy) return
        when {
            pane != null -> { pane = null; problem = "" }
            selection.isNotEmpty() -> selection = emptySet()
            area == BeeArea.MONEY && walletFocus.isNotEmpty() -> walletFocus = ""
            area == BeeArea.FLOW -> select(source)
            else -> select(BeeArea.HOME)
        }
    }

    private fun resetBook() {
        queryHistory = emptyList()
        walletFocus = ""
        assetUnit = ""
        showHiddenWallets = false
        today = LocalDate.now()
        day = today
        month = MonthWindow.current(today, book.startDay)
        filter = BeeFind(book.period(today))
        reportSpan = 2
        reportDate = today
        custom = book.period(today)
        selection = emptySet()
        source = BeeArea.HOME
    }

    fun load(useDefault: Boolean = false) {
        if (busy) return
        busy = true
        problem = ""
        scope.launch {
            try {
                val saved = BeeLocalVault.read(app) ?: BeeLibrary()
                val now = LocalDateTime.now()
                val next = withContext(Dispatchers.Default) {
                    val active = if (useDefault) saved.defaultId.ifBlank { saved.activeId } else saved.activeId
                    saved.settleAll(now).copy(activeId = active)
                }
                val count = next.books.sumOf { it.entries.size } - saved.books.sumOf { it.entries.size }
                library = if (next == saved) saved else try {
                    BeeLocalVault.save(app, next)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    problem = "未能更新默认账本或周期任务。已打开原资料，请核对后重试。"
                    saved
                }
                if (problem.isEmpty()) {
                    status = BeeLocalSchedule.conflictNotice(data)
                        ?: if (count > 0) "已补记 $count 笔周期流水" else ""
                }
                stale = false
                area = BeeArea.HOME
                pane = null
                resetBook()
                runCatching { BeeLocalSchedule.update(app, data) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                problem = "无法读取本机账本。请检查设备密钥与剩余空间，原资料已保留。"
            } finally { busy = false }
        }
    }

    fun save(next: BeeLibrary, message: String = "已保存", done: (() -> Unit)? = null) {
        if (busy) return
        if (stale || next.revision != data.revision) {
            problem = "账本已经更新，请重新加载后核对。"
            stale = true
            return
        }
        busy = true
        problem = ""
        status = ""
        scope.launch {
            try {
                val old = book
                val previous = data
                val updated = BeeLocalVault.save(app, next, previous = previous)
                library = updated
                if (old.id != book.id || old.startDay != book.startDay) {
                    resetBook()
                    area = BeeArea.HOME
                }
                status = BeeLocalSchedule.conflictNotice(updated, previous) ?: message
                selection = emptySet()
                pane = null
                busy = false
                done?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: BeeRevisionConflict) {
                stale = true
                problem = "后台已更新账本。请重新加载再操作，未覆盖新流水。"
            } catch (_: IllegalArgumentException) {
                problem = "未能保存，请核对名称、币种、关联资料或账本容量。"
            } catch (_: Exception) {
                stale = true
                problem = "未能确认保存结果。请重新加载，核对原记录后再操作。"
            } finally { busy = false }
        }
    }

    fun update(next: BeeBookData, message: String = "已保存", done: (() -> Unit)? = null) =
        save(data.replacing(next), message, done)

    fun confirm(question: String, action: () -> Unit) = open(BeePane.Confirm(question, action))
}
