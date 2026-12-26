package site.litzs.pulse.beecount

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import site.litzs.pulse.ui.*
import java.time.LocalDate
import java.time.YearMonth

@Composable
internal fun BeeLocalDesk(quickEntry: Long, consumed: (Long) -> Unit, quickTarget: Int = 0, cloud: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val privacy = LocalBeePrivacy.current
    if (privacy == null && BeePrivacy.enabled(app)) {
        Notice("请先返回蜜蜂记账入口并完成验证。")
        return
    }
    val allowed = privacy?.allowed != false
    val scope = rememberCoroutineScope()
    val ui = remember(app) { BeeLocalState(app, scope) }
    // Widget totals come from the active book. Only an ordinary launch selects the pinned one.
    LaunchedEffect(ui, allowed) {
        if (privacy?.allowed != false && ui.library == null && !ui.busy) ui.load(useDefault = quickEntry == 0L)
    }
    LaunchedEffect(quickEntry, ui.library != null, ui.busy, ui.pane != null, allowed) {
        if (privacy?.allowed != false && quickEntry != 0L && ui.library != null && !ui.busy && ui.pane == null) {
            consumed(quickEntry)
            if (quickEntry > 0L) {
                val category = if (!ui.hidden && quickTarget == 7)
                    BeeActivitySummary(ui.book, ui.today).frequent.firstOrNull().orEmpty() else ""
                ui.open(BeePane.Edit(category = category))
            } else if (!ui.hidden) {
                when (quickTarget) {
                    1 -> ui.flow(BeeFind(ui.book.period(ui.today), stats = true))
                    2 -> { ui.month = MonthWindow.current(ui.today, ui.book.startDay); ui.select(BeeArea.BUDGET) }
                    3 -> { ui.walletFocus = ""; ui.assetUnit = ""; ui.select(BeeArea.MONEY) }
                    4 -> ui.flow(BeeFind(BeeDates(ui.today, ui.today)))
                    5 -> { ui.day = ui.today; ui.month = YearMonth.from(ui.today); ui.select(BeeArea.DAYS) }
                    6 -> ui.flow(BeeFind(BeeDates(ui.today.minusDays(29), ui.today), kind = "expense", stats = true))
                    7 -> ui.open(BeePane.Edit())
                    8 -> { ui.ordering = 0; ui.flow(BeeFind(stats = true)) }
                    9 -> ui.select(BeeArea.REPEAT)
                    10 -> ui.select(BeeArea.BOOKS)
                    else -> ui.select(BeeArea.HOME)
                }
            }
        }
    }
    LaunchedEffect(ui, allowed) {
        while (allowed) {
            delay(60_000)
            val today = LocalDate.now()
            if (today != ui.today && ui.library != null) {
                if (ui.month == MonthWindow.current(ui.today, ui.book.startDay))
                    ui.month = MonthWindow.current(today, ui.book.startDay)
                if (ui.day == ui.today) ui.day = today
                ui.today = today
            }
        }
    }

    val back = rememberLocalReturn(allowed && ui.pane == null &&
        (ui.area != BeeArea.HOME || ui.selection.isNotEmpty() || ui.busy), ui.area) { ui.back() }
    Column(Modifier.fillMaxSize().beeProtected(privacy).localReturn(back).testTag("bee-local-desk")) {
        BeePlaces(local = true, enabled = !ui.busy, switch = cloud)
        if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Tide)
        val current = ui.library
        if (current == null) {
            if (!ui.busy) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Notice(ui.problem, true)
                BeeAction("重新打开本机账本", onClick = { ui.load(useDefault = quickEntry == 0L) })
            }
            return@Column
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            val book = current.active
            Tool(beeIcons[book.icon], "切换账本", beeColors[book.color], beeSurfaces[book.color]) {
                ui.select(BeeArea.BOOKS)
            }
            Column(Modifier.weight(1f)) {
                Strong(book.name, 19, lines = 2)
                Small("${book.currency} · 每月 ${book.startDay} 日起 · 本机账本", lines = 2)
            }
            Tool(Mark.EYE, if (ui.hidden) "显示金额" else "隐藏金额",
                if (ui.hidden) Copper else Quiet, click = ui::togglePrivacy)
            BeeAction("记一笔", color = Tide, enabled = !ui.busy, mark = Mark.ADD) {
                ui.open(BeePane.Edit(day = ui.day.takeIf { ui.area == BeeArea.DAYS }))
            }
        }
        val tabs = rememberLazyListState()
        LaunchedEffect(ui.area) {
            if (tabs.layoutInfo.visibleItemsInfo.none { it.index == ui.area.ordinal && it.offset >= 0 &&
                    it.offset + it.size <= tabs.layoutInfo.viewportEndOffset })
                tabs.scrollToItem(ui.area.ordinal)
        }
        LazyRow(Modifier.fillMaxWidth().testTag("bee-local-tabs"), state = tabs,
            contentPadding = PaddingValues(horizontal = 15.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(BeeArea.entries) { item ->
                LocalChip(item.title, selected = ui.area == item,
                    modifier = Modifier.testTag("bee-local-area-${item.name}"),
                    color = if (ui.area == item) 0 else 5) {
                    ui.select(item)
                }
            }
        }
        if (ui.stale && ui.pane == null) {
            BeeAction("账本已变化，重新加载", Modifier.padding(horizontal = 16.dp), SoftOrange, Copper) { ui.load() }
        }
        if (ui.problem.isNotBlank() && ui.pane == null) Notice(ui.problem, true, Modifier.padding(horizontal = 16.dp))
        if (ui.status.isNotBlank()) Notice(ui.status, modifier = Modifier.padding(horizontal = 16.dp))
        if (ui.area == BeeArea.FLOW && ui.selection.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BeeAction("管理已选 ${ui.selection.size} 笔", Modifier.weight(1f)) { ui.open(BeePane.Batch) }
                BeeAction("取消选择", color = Panel, ink = Print) { ui.selection = emptySet() }
            }
        }
        val lists = remember(current.activeId) { BeeArea.entries.associateWith { androidx.compose.foundation.lazy.LazyListState() } }
        val mirror = remember(current.activeId, current.hidden, privacy) {
            BeeMirror(app, allowed = { privacy?.allowed != false })
        }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(mirror, lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (privacy?.enabled == true && event == Lifecycle.Event.ON_PAUSE) mirror.clear()
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                mirror.clear()
            }
        }
        if (allowed && !current.hidden) mirror.follow(ui, current)
        if (ui.area != BeeArea.DATA && mirror.attention && !current.hidden) {
            BeeAction("跨端同步需要核对 · 打开数据", Modifier.padding(horizontal = 16.dp)) { ui.select(BeeArea.DATA) }
        }
        val list = lists.getValue(ui.area)
        LaunchedEffect(ui.walletFocus) { if (ui.area == BeeArea.MONEY) list.scrollToItem(0) }
        LaunchedEffect(ui.filter, ui.ordering) { if (ui.area == BeeArea.FLOW) list.scrollToItem(0) }
        LazyColumn(
            state = list, modifier = Modifier.weight(1f).fillMaxWidth().imePadding().testTag("bee-local-list"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            when (ui.area) {
                BeeArea.HOME -> localHome(ui)
                BeeArea.FLOW -> localFlow(ui)
                BeeArea.DAYS -> localCalendar(ui)
                BeeArea.MONEY -> localAssets(ui)
                BeeArea.REPORT -> localReport(ui)
                BeeArea.BUDGET -> localBudget(ui)
                BeeArea.REPEAT -> localRules(ui)
                BeeArea.BOOKS -> localBooks(ui)
                BeeArea.GROUPS -> localGroups(ui)
                BeeArea.LABELS -> localLabels(ui)
                BeeArea.DATA -> item {
                    // Keep the exchange component alive during a system file chooser.
                    if (current.hidden) Notice("请先点账本旁的眼睛显示金额，再操作导入、导出和同步。")
                    else CompositionLocalProvider(LocalBeeMirror provides mirror) {
                        BeeExchange(current, { ui.save(it, "已更新本机账本") }, history = { note ->
                            ui.flow(BeeFind(query = note, kind = "expense", advanced = BeeAdvanced(noteOnly = true)))
                        }) { category, note, due, repeat ->
                            ui.open(BeePane.Edit(repeat = repeat, category = category, note = note,
                                day = if (repeat) due?.coerceAtLeast(ui.today) else ui.today))
                        }
                        BeeAttachments(ui)
                    }
                }
                BeeArea.SETUP -> item { LocalPreferences(ui) }
            }
        }
    }
    ui.pane?.let { panel -> key(panel) { LocalSheet(ui, panel) } }
}

@Composable
private fun LocalSheet(ui: BeeLocalState, panel: BeePane) {
    val privacy = LocalBeePrivacy.current
    val properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn,
    )
    ReturnDialog(ui::back, properties, sheet = true) {
        val focus = LocalFocusManager.current
        LaunchedEffect(privacy?.allowed) {
            if (privacy?.allowed == false) focus.clearFocus(force = true)
        }
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Box(Modifier.fillMaxSize().beeProtected(privacy).systemBarsPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
                Surface(Modifier.fillMaxWidth().fillMaxHeight(.95f), color = Paper,
                    shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)) {
                    Column {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Strong(panel.title, 21, modifier = Modifier.weight(1f), lines = 2)
                            if (!ui.busy) Tool(Mark.CLOSE, "关闭", click = ui::back)
                        }
                        if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Tide)
                        if (ui.problem.isNotEmpty()) Notice(ui.problem, true, Modifier.padding(horizontal = 16.dp))
                        if (ui.stale) BeeAction("放弃草稿并重新加载", Modifier.padding(horizontal = 16.dp),
                            SoftOrange, Copper, !ui.busy) { ui.load() }
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, bottom = 22.dp),
                            verticalArrangement = Arrangement.spacedBy(11.dp)) {
                            if (ui.requiresVisibleAmounts(panel)) {
                                Notice(BEE_HIDDEN_EDIT_HINT, true)
                            } else when (panel) {
                                is BeePane.Edit -> LocalEditor(ui, panel)
                                is BeePane.Detail -> LocalDetail(ui, panel.row)
                                is BeePane.Lens -> LocalLens(ui, panel)
                                is BeePane.Move -> LocalMove(ui, panel.ids)
                                is BeePane.Poster -> LocalPoster(ui, panel)
                                is BeePane.Wallet -> LocalWalletEditor(ui, panel.wallet)
                                is BeePane.Reconcile -> LocalReconcile(ui, panel.wallet)
                                is BeePane.Book -> LocalBookEditor(ui, panel.book)
                                is BeePane.Group -> LocalGroupEditor(ui, panel)
                                is BeePane.Label -> LocalTagEditor(ui, panel.tag)
                                is BeePane.Limit -> LocalBudgetEditor(ui, panel.category)
                                is BeePane.Confirm -> {
                                    Notice(panel.question, true)
                                    BeeAction("确认操作", Modifier.fillMaxWidth(), Copper, Color.White,
                                        enabled = !ui.busy, onClick = panel.action)
                                    BeeAction("取消", Modifier.fillMaxWidth(), Panel, Print, !ui.busy, onClick = ui::back)
                                }
                                BeePane.Filter -> LocalFilter(ui)
                                BeePane.Batch -> LocalBatch(ui)
                                BeePane.Cards -> LocalCards(ui)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LocalMonth(ui: BeeLocalState) {
    val range = BeeDates.month(ui.month, ui.book.startDay)
    val month = ui.month
    LocalPager("${month.year} 年 ${month.monthValue} 月", "${range.from} 至 ${range.to} · 点按回本期",
        previous = { if (month > YearMonth.of(1900, 1)) ui.month = month.minusMonths(1) },
        next = { if (month < YearMonth.of(2200, 12)) ui.month = month.plusMonths(1) },
        focus = { ui.month = MonthWindow.current(ui.today, ui.book.startDay) })
}
