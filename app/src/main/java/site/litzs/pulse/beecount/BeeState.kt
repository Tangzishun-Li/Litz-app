package site.litzs.pulse.beecount

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalDateTime
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal enum class BeeTab(val label: String) { SUMMARY("收支"), FLOW("流水"), LIBRARY("账本资料") }
internal enum class BeeSheet { CONNECTION, LEDGERS, MONTH, EDIT, PREVIEW, FILTER, PENDING, CLEAR, DETAIL }

/** Owned by one visible page. There are no scheduled requests and no saved-state payloads. */
internal class BeeState(
    private val scope: CoroutineScope,
    private val store: BeeStore,
    private val connect: (BeeConnection) -> BeeCloud,
    private val now: () -> Instant = { Instant.now() },
) {
    private var cloud: BeeCloud? = null
    private var account by mutableStateOf<BeeConnection?>(null)
    val connected get() = account != null
    val privateMode get() = account?.privateRoute != null
    val serviceHost get() = account?.endpoint?.host.orEmpty()
    val serviceAddress get() = account?.service.orEmpty()
    val webAddress get() = account?.customWebsite.orEmpty()
    val site get() = account?.web
    var books by mutableStateOf<Books?>(null)
        private set
    val ledger get() = books?.current
    var window by mutableStateOf<MonthWindow?>(null)
        private set
    var summary by mutableStateOf<Summary?>(null)
        private set
    var page by mutableStateOf<Page?>(null)
        private set
    var balances by mutableStateOf<List<Balance>?>(null)
        private set
    var budgets by mutableStateOf<List<Budget>?>(null)
        private set
    var filter by mutableStateOf(Filter())
        private set
    var tab by mutableStateOf(BeeTab.SUMMARY)
        private set
    var sheet by mutableStateOf<BeeSheet?>(null)
    var draft by mutableStateOf<Draft?>(null)
    var preview by mutableStateOf<Preview?>(null)
        private set
    var pending by mutableStateOf<Pending?>(null)
        private set
    var detail by mutableStateOf<Entry?>(null)
    var busy by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    var status by mutableStateOf<String?>(null)
    var problem by mutableStateOf<BeeProblem?>(null)
        private set

    private fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        status = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: BeeFailure) {
                showError(e.problem)
            } catch (_: Exception) {
                showError(BeeProblem.RESPONSE)
            } finally {
                busy = false
                ready = true
            }
        }
    }

    private fun showError(reason: BeeProblem) {
        if (reason == BeeProblem.AUTH || reason == BeeProblem.DENIED || reason == BeeProblem.STOPPED) {
            resetContent()
            if (sheet != BeeSheet.CONNECTION) sheet = null
        }
        if (reason == BeeProblem.CHANGED) page = null
        problem = reason
    }

    private fun resetContent() {
        books = null
        summary = null
        window = null
        page = null
        filter = Filter()
        balances = null
        budgets = null
        draft = null
        preview = null
        detail = null
        tab = BeeTab.SUMMARY
    }

    fun open() = work {
        val saved = store.read() ?: return@work
        pending = saved.pending
        account = saved.connection
        val client = connect(saved.connection)
        cloud = client
        select(client.context(null))
    }

    fun link(address: String, token: String, website: String = "") = work {
        beeCheck(pending == null, BeeProblem.LOCKED)
        val candidate = BeeConnection.of(address, token, website)
        val client = connect(candidate)
        // Validation belongs to the candidate, never invalidate the existing account on rejection.
        val result = try {
            client.context(null)
        } catch (e: BeeFailure) {
            problem = e.problem
            return@work
        }
        currentCoroutineContext().ensureActive()
        store.replace(candidate)
        resetContent()
        account = candidate
        cloud = client
        sheet = null
        select(result)
    }

    fun clear() = work {
        beeCheck(pending == null, BeeProblem.LOCKED)
        store.remove()
        cloud = null
        account = null
        resetContent()
        sheet = null
        status = "本机连接已移除，原版账本和令牌未更改。"
    }

    private fun currentMonth(ctx: Books, book: Ledger) =
        MonthWindow.current(now().atZone(ctx.zone).toLocalDate(), book.startDay)

    private suspend fun select(ctx: Books, month: YearMonth? = null) {
        books = ctx
        val book = ctx.current ?: return
        window = MonthWindow.of(month ?: currentMonth(ctx, book), book.startDay, ctx.zone)
        loadTab()
    }

    fun choose(id: String) = work {
        beeCheck(books?.ledgers?.any { it.id == id } == true, BeeProblem.DENIED)
        sheet = null
        resetContent()
        select(requireCloud().context(id))
    }

    fun refresh() = work {
        val saved = store.read()
        if (saved == null || saved.connection.identity != account?.identity) {
            resetContent()
            account = saved?.connection
            pending = saved?.pending
            cloud = account?.let(connect)
            if (saved == null) return@work
        }
        pending = saved.pending
        val oldId = ledger?.id
        val ctx = requireCloud().context(oldId)
        if (ctx.selected != oldId) resetContent()
        summary = null
        page = null
        balances = null
        budgets = null
        select(ctx, window?.month)
    }

    private fun requireCloud(): BeeCloud = cloud ?: throw BeeFailure(BeeProblem.AUTH)

    fun period(month: YearMonth?) = work {
        val set = books ?: return@work
        val book = set.current ?: return@work
        val target = month ?: currentMonth(set, book)
        beeCheck(target.year in 1..9998)
        sheet = null
        window = MonthWindow.of(target, book.startDay, set.zone)
        page = null
        summary = null
        loadTab()
    }

    fun go(destination: BeeTab) = work {
        tab = destination
        loadTab()
    }

    fun search(value: Filter) = work {
        sheet = null
        tab = BeeTab.FLOW
        page = null
        filter = value
        loadTab()
    }

    fun more() = work { readPage(true) }

    private suspend fun loadTab() {
        val book = ledger ?: return
        val time = window ?: return
        val api = requireCloud()
        when (tab) {
            BeeTab.SUMMARY -> if (summary == null) summary = api.summary(book, time)
            BeeTab.FLOW -> if (page == null) readPage(false)
            BeeTab.LIBRARY -> {
                if (balances == null) try {
                    balances = api.balances(book)
                } catch (e: BeeFailure) {
                    if (e.problem in setOf(BeeProblem.AUTH, BeeProblem.DENIED, BeeProblem.STOPPED, BeeProblem.RATE)) throw e
                    problem = e.problem
                }
                if (budgets == null) budgets = api.budgets(book)
            }
        }
    }

    private suspend fun readPage(append: Boolean) {
        val time = window ?: return
        val set = books ?: return
        var previous = if (append) page else null
        if (append && previous?.cursor == null) return
        // Rent matching is local across several fields. Bound work even if no row matches.
        repeat(if (filter.rent) 4 else 1) {
            val next = requireCloud().transactions(set, time, filter, previous?.cursor)
            val merged = previous?.append(next) ?: next.also {
                beeCheck(it.cursor != null || it.entries.size == it.total, BeeProblem.CHANGED)
            }
            page = merged
            previous = merged
            if (merged.cursor == null) return
        }
    }

    fun newEntry() {
        val set = books ?: return
        if (busy || !set.canWrite || pending != null) return
        problem = null
        status = null
        draft = Draft(EntryType.EXPENSE, "", null, null, LocalDateTime.ofInstant(now(), set.zone))
        preview = null
        sheet = BeeSheet.EDIT
    }

    fun review() {
        if (busy || sheet != BeeSheet.EDIT || pending != null) return
        val check = Preview.make(books ?: return, draft ?: return) ?: return
        preview = check
        sheet = BeeSheet.PREVIEW
    }

    fun dismiss() {
        if (busy) return
        if (sheet == BeeSheet.CONNECTION && books != null && problem != null) {
            status = "未更换连接，当前账本已保留。"
            problem = null
        }
        when (sheet) {
            BeeSheet.PREVIEW -> {
                preview = null
                sheet = BeeSheet.EDIT
            }
            else -> {
                sheet = null
                preview = null
                draft = null
                detail = null
            }
        }
    }

    fun confirm() {
        val fixed = preview ?: return
        val connection = account ?: return
        if (busy || sheet != BeeSheet.PREVIEW || pending != null) return
        work {
            val api = requireCloud()
            val checked = api.context(fixed.ledger.id)
            beeCheck(fixed.stillValid(checked), BeeProblem.DENIED)
            currentCoroutineContext().ensureActive()
            val marker = Pending(fixed)
            try {
                store.lock(connection, marker)
            } catch (e: BeeFailure) {
                // Atomic replacement can succeed before a verification read fails.
                // Check the encrypted marker before allowing a repeat confirmation.
                if (e.problem == BeeProblem.STORAGE || e.problem == BeeProblem.LOCKED) {
                    val previous = store.read()
                    if (previous?.connection?.identity == connection.identity && previous?.pending != null) {
                        pending = previous.pending
                        preview = null
                        draft = null
                        sheet = null
                        throw BeeFailure(BeeProblem.LOCKED)
                    }
                }
                throw e
            }
            pending = marker
            preview = null
            draft = null
            sheet = null
            try {
                currentCoroutineContext().ensureActive()
                api.create(fixed)
                store.resolve(connection, fixed.key)
                pending = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = (e as? BeeFailure)?.problem
                problem = when (reason) {
                    BeeProblem.ACCESS, BeeProblem.REDIRECT, BeeProblem.WEB_PAGE, BeeProblem.CERTIFICATE -> reason
                    else -> BeeProblem.UNKNOWN
                }
                page = null
                summary = null
                balances = null
                budgets = null
                return@work
            }
            // Never tie a failed refresh to the outcome of an already acknowledged write.
            resetContent()
            status = "已记入 ${fixed.ledger.name} · ${money(fixed.amount, fixed.ledger.currency)}"
            val actual = fixed.instant.atZone(fixed.zone).toLocalDate()
            select(checked, MonthWindow.current(actual, fixed.ledger.startDay))
        }
    }

    fun inspectPending() = work {
        val marker = pending ?: return@work
        val source = requireCloud()
        sheet = null
        resetContent()
        val ctx = source.context(marker.ledgerId)
        val book = ctx.current ?: throw BeeFailure(BeeProblem.DENIED)
        tab = BeeTab.FLOW
        filter = Filter(kind = marker.kind)
        val day = marker.instant.atZone(ctx.zone).toLocalDate()
        select(ctx, MonthWindow.current(day, book.startDay))
    }

    /** Explicit human acknowledgement only. This path never calls a remote write. */
    fun acknowledge() {
        val marker = pending ?: return
        val connection = account ?: return
        if (sheet != BeeSheet.PENDING) return
        work {
            store.resolve(connection, marker.key)
            pending = null
            sheet = null
            status = "已解除待核对状态，未重新提交。"
            loadTab()
        }
    }
}
