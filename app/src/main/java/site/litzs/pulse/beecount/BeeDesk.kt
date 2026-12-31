package site.litzs.pulse.beecount

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.*

internal tailrec fun Context.beeActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.beeActivity()
    else -> null
}

@Composable
internal fun BeeCountDesk(active: Boolean, quickEntry: Long = 0L, quickTarget: Int = 0) {
    val app = LocalContext.current.applicationContext
    if (!active || !Part.BEECOUNT.enabled(app)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Strong("蜜蜂记账", 22) }
        return
    }
    BeePrivacyHost { gate -> BeeOpenDesk(app, gate, quickEntry, quickTarget) }
}

@Composable
private fun BeeOpenDesk(app: Context, gate: BeePrivacySession, quickEntry: Long, quickTarget: Int) {
    val owner = LocalLifecycleOwner.current
    val allowed = gate.allowed
    val prefs = remember(app) { app.getSharedPreferences("bee-workspace", 0) }
    var consumed by remember { mutableLongStateOf(prefs.getLong("quick", 0L)) }
    val quick = quickEntry != 0L && quickEntry != consumed
    var initial by remember(prefs) {
        mutableStateOf(when {
            quick -> true
            prefs.contains("local") -> prefs.getBoolean("local", true)
            else -> null
        })
    }
    if (initial == null) {
        LaunchedEffect(allowed, quick) {
            if (allowed) initial = quick || !beeHasCloudRecord(app)
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Strong("蜜蜂记账", 22) }
        return
    }
    var local by remember { mutableStateOf(quick || initial == true) }
    val cloudFiles = rememberBeeCloudFiles(!local)
    fun selectLocal(value: Boolean) {
        if (local != value) gate.discardPickers()
        local = value
        prefs.edit().putBoolean("local", value).apply()
    }
    var current by remember(owner) { mutableStateOf<BeeLease?>(null) }
    val quickLocal = quick && current == null
    LaunchedEffect(allowed, quickLocal) {
        if (allowed && quickLocal && !local) selectLocal(true)
    }
    DisposableEffect(owner, local, allowed, gate.enabled, quickLocal) {
        // Cancel inside the lifecycle callback. Compose can pause frame delivery while stopped.
        val observer = LifecycleEventObserver { _, _ ->
            val minimum = if (gate.enabled) Lifecycle.State.RESUMED else Lifecycle.State.STARTED
            if (allowed && gate.allowed && !local && !quickLocal &&
                owner.lifecycle.currentState.isAtLeast(minimum) && Part.BEECOUNT.enabled(app)) {
                if (current == null) current = BeeSessions.open(app)
            } else {
                current?.cancel()
                current = null
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            current?.cancel()
            current = null
        }
    }
    // Keep the document picker registered across an external file chooser. Local drafts are
    // memory-only and never enter saved instance state. Do not start a cloud session here.
    if (local) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            BeeLocalDesk(
                quickEntry = if (quick) quickEntry else 0L, quickTarget = quickTarget,
                consumed = {
                    consumed = it
                    prefs.edit().putLong("quick", it).apply()
                },
                cloud = { selectLocal(false) },
            )
        }
        return
    }
    val lease = current
    if (!allowed || lease == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Strong("蜜蜂记账", 22) }
        return
    }
    key(lease) {
        val scope = rememberCoroutineScope()
        val model = remember {
            BeeState(scope, BeeVault(app, lease), { BeeClient(BeeProtocol(it, BeeHttp(lease))) })
        }
        LaunchedEffect(model) { if (gate.allowed && Part.BEECOUNT.enabled(app)) model.open() }
        LaunchedEffect(quickEntry, model.busy, model.sheet) {
            if (quick && !model.busy && model.sheet == null) selectLocal(true)
        }
        // Even internal text-field selection state should not be restored across accounts.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Column(Modifier.fillMaxSize()) {
                BeePlaces(local = false, enabled = !model.busy && model.sheet == null) { selectLocal(true) }
                Box(Modifier.weight(1f)) { BeePage(model, cloudFiles) }
            }
        }
    }
}

internal fun launchOriginal(context: Context, model: BeeState, web: Boolean, website: okhttp3.HttpUrl? = model.site) {
    val appId = "com.tntlikely.beecount"
    try {
        if (web) {
            val url = website ?: return
            context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url.toString()))
                .addCategory(Intent.CATEGORY_BROWSABLE))
        } else if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getLaunchIntentSenderForPackage(appId)
                .sendIntent(context, 0, null, null, null)
        } else {
            context.startActivity(Intent.makeMainActivity(android.content.ComponentName(appId, "$appId.MainActivity")))
        }
    } catch (_: Exception) {
        model.status = if (web) "没有可打开该地址的浏览器。" else "未找到蜜蜂记账 App，可使用原版网页。"
    }
}

@Composable
internal fun BeeAction(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = Navy,
    ink: Color = Color.White,
    enabled: Boolean = true,
    mark: Mark? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier.clip(RoundedCornerShape(17.dp)).background(if (enabled) color else Line)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 13.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mark != null) Glyph(mark, if (enabled) ink else Quiet, 18.dp)
        Strong(label, 14, if (enabled) ink else Quiet, lines = 3)
    }
}

@Composable
internal fun BeePage(model: BeeState, cloudFiles: BeeCloudFiles? = null) {
    val set = model.books
    val book = set?.current
    val summary = model.summary
    val page = model.page
    val period = model.window
    val tab = model.tab
    val filter = model.filter
    val pending = model.pending
    val review = pending?.takeIf { tab == BeeTab.FLOW && filter.reviewInstant == it.instant }
    val initialized = model.ready
    val ready = initialized && !model.busy
    val connected = model.connected
    val error = model.problem
    LaunchedEffect(model, model.automatic, book?.id) {
        if (model.automatic && book != null) while (true) {
            kotlinx.coroutines.delay(60_000L)
            model.poll()
        }
    }
    val context = LocalContext.current
    val privacy = LocalBeePrivacy.current
    val (securityOptions, setSecurityOptions) = remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().testTag("bee-desk")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 17.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Column(Modifier.weight(1f)) {
                Strong("蜜蜂记账", 24, lines = 2)
                Small(when {
                    !initialized -> "正在打开"
                    pending != null -> "待核对 · 暂停记账"
                    set?.canWrite == true -> if (model.privateMode) "私有直连 · 可记一笔" else "已连接 · 可记一笔"
                    set?.current != null -> if (model.privateMode) "私有直连 · 只读" else "已连接 · 只读"
                    connected -> "独立连接 · BeeCount Cloud"
                    else -> "独立授权 · 建议只读"
                })
            }
            if (privacy != null && ready) LocalChip("记账锁", securityOptions, color = 2) {
                setSecurityOptions(!securityOptions)
            }
            if (connected && ready) Tool(Mark.REFRESH, "刷新账本", Tide, SoftSea) { model.refresh() }
            if (ready && (connected || error == BeeProblem.STORAGE)) {
                Tool(Mark.SETTINGS, "记账连接设置") { model.sheet = BeeSheet.CONNECTION }
            }
        }
        if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Tide, trackColor = SoftSea)
        // The first open is asynchronous. Mount the list and its scroll effects together
        // only once the same composition can supply a first row.
        if (!initialized) return@Column
        val list = rememberLazyListState()
        val status = model.status
        val hasSite = model.site != null
        LaunchedEffect(tab, book?.id, period?.month, filter) {
            list.scrollToItem(0)
        }
        LaunchedEffect(error, status, pending, securityOptions) {
            if (securityOptions || error != null || status != null || pending != null) list.scrollToItem(0)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("bee-list"), state = list,
            contentPadding = PaddingValues(start = 17.dp, end = 17.dp, top = 5.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp)) {
            if (securityOptions) item { BeeLockSettings(ready && model.sheet == null) }
            status?.let { item { Notice(it) } }
            if (pending != null && review == null) {
                item {
                    PanelBox(color = SoftOrange) {
                        Strong("有一笔待核对", 17, Copper)
                        Small("可能已经入账。为了防止重记，已暂停新交易。", Copper, lines = 4)
                        Spacer(Modifier.height(10.dp))
                        BeeAction("查看待核对记录", Modifier.fillMaxWidth().testTag("bee-pending"),
                            enabled = ready) { model.sheet = BeeSheet.PENDING }
                    }
                }
            }
            if (error != null && error != BeeProblem.UNKNOWN) {
                item { Notice(error.messageText, true) }
            }
            if (!connected) {
                if (error == BeeProblem.STORAGE) {
                    item {
                        BeeAction("移除无法读取的本机连接", Modifier.fillMaxWidth(), SoftOrange, Copper,
                            enabled = ready) { model.sheet = BeeSheet.CLEAR }
                    }
                } else {
                    item(key = "bee-first-connect") { BeeConnect(model) }
                }
            } else if (set == null) {
                item {
                    BeeAction("重新读取账本", Modifier.fillMaxWidth(), enabled = ready) { model.refresh() }
                }
            } else if (book == null || period == null) {
                item { Section(if (set.ledgers.isEmpty()) "还没有可用账本" else "选择账本") }
                item { BeeShareLinks(model) }
                if (set.conflicts > 0) item { BeeConflicts(set.conflicts) }
                if (set.ledgers.isEmpty() && set.conflicts == 0) {
                    item { Notice("请在原版创建账本或检查访问权限，再回到这里刷新。") }
                }
                items(set.ledgers, key = { "ledger-" + it.id }) { ledger ->
                    BeeBook(ledger, enabled = ready) { model.choose(ledger.id) }
                }
            } else {
                item {
                    BeeBook(book, enabled = ready, selected = true) { model.sheet = BeeSheet.LEDGERS }
                }
                if (set.verifiedOwner != null) item {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BeeAction("云账本工具", Modifier.weight(1f), SoftSea, Tide, ready) { model.panel() }
                            BeeAction(if (model.automatic) "自动更新 · 开" else "自动更新 · 关",
                                Modifier.weight(1f), Panel, Print, ready) { model.automatic = !model.automatic }
                        }
                        Small(if (model.syncNote.isNotEmpty() && model.automatic) model.syncNote
                            else if (model.automatic) "停留本页时每分钟检查云端更新" else "仅手动刷新")
                        if (cloudFiles?.pendingFor(model) == true) {
                            BeeAction("已选择文件 · 返回导入与附件", Modifier.fillMaxWidth(), Panel, Tide, ready) {
                                model.panel(BeePanel(BeeRoute.FILES))
                            }
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth().clip(Corners).background(Panel).padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        BeeTab.entries.forEach { choice ->
                            val selected = choice == tab
                            BeeAction(choice.label, Modifier.weight(1f).testTag("bee-tab-" + choice.name),
                                if (selected) Navy else Panel, if (selected) Color.White else Quiet, ready) {
                                model.go(choice)
                            }
                        }
                    }
                }
                if (review != null) item { BeeReviewMinute(review, period, model) }
                else if (tab != BeeTab.LIBRARY) item { BeeMonth(period, model) }
                when (tab) {
                    BeeTab.SUMMARY -> {
                        if (summary != null) {
                            item { BeeTotals(summary, book) }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    BeeAction("全部流水", Modifier.weight(1f), Panel, Print, ready, Mark.NOTE) {
                                        model.search(Filter())
                                    }
                                    BeeAction("租金流水", Modifier.weight(1f).testTag("bee-rent"),
                                        SoftSea, Tide, ready, Mark.FOLDER) { model.search(Filter(rent = true)) }
                                }
                            }
                            if (summary.series.isNotEmpty()) item { BeeTrends(summary, book) }
                            if (summary.ranks.isNotEmpty()) item { BeeRanks(summary, book, set, model) }
                            item { Small("统计采用账本本位币和云端口径，排除不计入统计的流水。转账不增加收支。", lines = 5) }
                        }
                    }
                    BeeTab.FLOW -> {
                        if (review == null) item { BeeQuery(model) }
                        if (page != null) {
                            val shown = page.entries.filter { !filter.rent || it.rentReason() != null }
                            item { BeeCoverage(page, shown, filter.rent, book) }
                            if (shown.isEmpty()) item {
                                when {
                                    review != null -> Notice("这一分钟暂未查到同类流水，仍有可能已经入账。请到原版核对，避免重记。", true)
                                    page.cursor != null -> Notice("已检查的流水中暂无匹配，可继续查找。")
                                    else -> Notice("这段时间没有匹配的流水。")
                                }
                            }
                            items(shown, key = { "entry-" + it.id }) { entry ->
                                BeeTransaction(entry, set, filter.rent) {
                                    if (ready) {
                                        model.detail = entry
                                        model.sheet = BeeSheet.DETAIL
                                    }
                                }
                            }
                            if (page.cursor != null) item {
                                BeeAction(if (filter.rent) "继续查找租金" else "加载更多",
                                    Modifier.fillMaxWidth().testTag("bee-more"), Panel, Lime, ready) { model.more() }
                            }
                        }
                    }
                    BeeTab.LIBRARY -> beeResources(model, book, set)
                }
                if (error != null && error != BeeProblem.UNKNOWN) item {
                    BeeAction("重新查询", Modifier.fillMaxWidth(), Panel, Lime, ready) { model.refresh() }
                }
                set.writeRestriction?.let { reason -> item { Small(reason, lines = 6) } }
            }
            if (hasSite) item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    BeeAction("打开原版 App", Modifier.weight(1f), Panel, Quiet, ready) {
                        if (!model.busy && model.site != null) launchOriginal(context, model, false)
                    }
                    BeeAction("原版网页", Modifier.weight(1f).testTag("bee-open-web"), Panel, Quiet, ready) {
                        if (!model.busy && model.site != null) launchOriginal(context, model, true)
                    }
                }
            }
        }
        if (set?.canWrite == true && pending == null && book != null) {
            BeeAction("记一笔", Modifier.padding(horizontal = 17.dp, vertical = 8.dp)
                .fillMaxWidth().testTag("bee-add"), Navy, Foam, ready, Mark.ADD, model::newEntry)
        }
    }
    if (model.sheet != null) BeeOverlay(model, cloudFiles)
}

@Composable
internal fun BeeConflicts(count: Int) {
    if (count > 0) Notice("有 $count 本账本与其他账本编号相同，已暂停访问。请在原版查看。", true)
}

@Composable
private fun BeeReviewMinute(marker: Pending, period: MonthWindow, model: BeeState) {
    PanelBox(Modifier.testTag("bee-review-minute"), color = SoftOrange, pad = 15) {
        Strong("核对交易发生的这一分钟", 17, Copper, lines = 2)
        Small("${beeTime.format(marker.instant.atZone(marker.zone))} · ${marker.zone.id}", Copper, lines = 3)
        if (period.zone != marker.zone) {
            Small("当前服务时间 ${beeTime.format(marker.instant.atZone(period.zone))} · ${period.zone.id}",
                Copper, lines = 3)
        }
        Spacer(Modifier.height(6.dp))
        Small("只查同一分钟的${marker.kind.title}。请逐笔核对 ${money(marker.amount.toBigDecimal(), marker.currency)}，即使金额相同也可能是其他交易。",
            Copper, lines = 6)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BeeAction("查看整期流水", Modifier.weight(1f).testTag("bee-whole-period"),
                Panel, Print, !model.busy) { model.search(Filter()) }
            BeeAction("返回核对", Modifier.weight(1f).testTag("bee-pending"),
                enabled = !model.busy) { model.sheet = BeeSheet.PENDING }
        }
    }
}

@Composable
internal fun BeeBook(book: Ledger, enabled: Boolean, selected: Boolean = false, onClick: () -> Unit) {
    PanelBox(modifier = Modifier.testTag(if (selected) "bee-book" else "bee-choice"),
        pad = 13, click = if (enabled) onClick else null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Badge(Mark.NOTE, Copper, SoftOrange, 42.dp)
            Column(Modifier.weight(1f)) {
                Strong(book.name, 17, lines = 3)
                val label = when {
                    book.shared -> "共享 · 只读"
                    !book.named || book.ownerId == null -> "个人 · 只读"
                    else -> "个人"
                }
                Small("$label · ${book.currency} · 每月 ${book.startDay} 日起", lines = 3)
            }
            if (selected) Small("切换", Lime)
            Glyph(if (selected) Mark.DOWN else Mark.NEXT, Quiet, 18.dp)
        }
    }
}

@Composable
private fun BeeMonth(period: MonthWindow, model: BeeState) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tool(Mark.BACK, "上一账期") { if (!model.busy) model.period(period.month.minusMonths(1)) }
        Column(Modifier.weight(1f).testTag("bee-period").clickable(enabled = !model.busy, onClickLabel = "选择账期") {
            model.sheet = BeeSheet.MONTH
        }, horizontalAlignment = Alignment.CenterHorizontally) {
            Strong("${period.month.year} 年 ${period.month.monthValue} 月", 18)
            Small(period.caption + " · 选月份", lines = 3)
        }
        Tool(Mark.NEXT, "下一账期") { if (!model.busy) model.period(period.month.plusMonths(1)) }
    }
    if (period.flows != period.report) {
        PanelBox(Modifier.testTag("bee-time-boundary"), color = SoftBlue, pad = 13) {
            Strong("本期有时差变化", 15, Lime)
            Small("云端月报固定使用期初时差 ${period.report.start.offset}。流水按 ${period.zone.id} 当地日期计算，期末时差 ${period.flows.limit.offset}。边界附近的交易可能计入不同账期。",
                Print, lines = 7)
        }
    }
}

@Composable
internal fun BeeAmount(label: String, value: String, tint: Color, modifier: Modifier = Modifier) {
    Column(modifier) {
        Small(label, tint)
        Text(value, color = tint, fontWeight = FontWeight.Bold, fontSize = 18.sp, lineHeight = 24.sp)
    }
}
