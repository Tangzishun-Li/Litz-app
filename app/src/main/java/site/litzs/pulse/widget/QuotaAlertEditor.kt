package site.litzs.pulse.widget

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

@Composable
internal fun QuotaAlertEntry(onPlan: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val revision by QuotaAlerts.revision.collectAsStateWithLifecycle()
    val plans by RefreshPlan.changed.collectAsStateWithLifecycle()
    val resumed = rememberAlertRevision()
    val rule = remember(app, plans) { RefreshPlan.QUOTA.clock(app) }
    val enabled = remember(app, revision, resumed) { QuotaAlerts.enabled(app) }
    val status = when {
        !enabled -> "未开启"
        rule.manual -> "仅手动"
        QuotaAlerts.notificationBlock(app) != null -> "通知已关"
        else -> "已开启"
    }
    var open by rememberSaveable { mutableStateOf(false) }
    PanelBox(pad = 4) {
        SettingRow(Mark.QUOTA, "AI 额度提醒", status) { open = true }
    }
    if (!open) return
    val binding by ServiceProfile.bindingRevision.collectAsStateWithLifecycle()
    val modules by Part.revision.collectAsStateWithLifecycle()
    key(binding, modules) {
        QuotaAlertSheet(app, rule, onPlan, revision, resumed) { open = false }
    }
}

private data class QuotaEditorScope(
    val epoch: Long,
    val paired: Boolean,
    val document: String?,
    val generations: Map<String, Long>,
    val visible: Set<String>,
)

private data class QuotaEditorData(
    val accounts: List<QuotaAlertAccount>,
    val records: List<AlertRecord>,
)

private data class QuotaEdit(
    val account: QuotaAlertAccount,
    val restartTask: Boolean,
    val captureBaseline: Boolean,
)

// Finish scheduling an explicit save even if the activity rotates during the write.
private suspend fun QuotaEdit.applyAndSchedule(app: Context) = withContext(NonCancellable + Dispatchers.IO) {
    val binding = ServiceProfile.bindingRevision.value
    val version = QuotaAlerts.saveAccount(app, account, restartTask)
    if (ServiceProfile.bindingRevision.value != binding || !Part.AI.enabled(app)) return@withContext false
    try {
        RefreshPlan.QUOTA.schedule(app, true)
        if (QuotaAlerts.enabled(app)) {
            // A pre-existing refresh may have sampled before the user started this meter.
            if (captureBaseline) QuotaRefreshWorker.enqueueBaseline(app, account.key, version)
            else if (!RefreshPlan.QUOTA.clock(app).manual) QuotaRefreshWorker.enqueue(app)
        }
        true
    } catch (_: Exception) {
        false
    }
}

@Composable
private fun QuotaAlertSheet(
    app: Context,
    rule: Schedule,
    onPlan: () -> Unit,
    revision: Int,
    resumed: Int,
    close: () -> Unit,
) {
    // Retire old accounts immediately on identity changes, but keep the draft on ordinary meter updates.
    val source by remember(app) {
        SettingsRepository(app).settings.map { settings ->
            val visible = settings.visibleSubscriptions
            Triple(
                QuotaEditorScope(
                    settings.fleetAuthEpoch, !settings.localOnly && settings.pairing != null,
                    settings.quotaDocument.takeIf(String::isNotBlank)?.let(::quotaDigest),
                    settings.quotaAlertGenerations, visible.map { it.id }.toSet(),
                ),
                visible, settings.quotaFailures,
            )
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    val owner = source?.first
    val sampleClock = quotaDisplayTime(source?.second.orEmpty())
    val today = rememberCurrentDay()
    var data by remember(owner) { mutableStateOf<QuotaEditorData?>(null) }
    // Only the grant-scoped, hashed account key is saved. Never restore by list position.
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember(owner) { mutableStateOf(false) }
    var saving by remember(owner) { mutableStateOf(false) }
    var error by remember(owner) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    LaunchedEffect(source, sampleClock, today, revision, resumed, retry) {
        if (owner == null) return@LaunchedEffect
        failed = false
        try {
            val snapshot = if (owner.paired) {
                val (accounts, records) = checkNotNull(QuotaAlerts.editor(app))
                QuotaEditorData(accounts, records)
            } else QuotaEditorData(emptyList(), emptyList())
            data = snapshot
            if (snapshot.accounts.none { it.key == selected }) selected = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    fun back() {
        if (saving) return
        if (selected == null) close() else {
            selected = null
            error = ""
        }
    }
    val snapshot = data
    val account = snapshot?.accounts?.find { it.key == selected }
    LibrarySheet("AI 额度提醒", ::back, initiallyFull = true) {
        if (account != null) {
            key(account.key) {
                QuotaAccountEditor(account, rule, onPlan, saving, error, ::back) { edit ->
                    if (saving) return@QuotaAccountEditor
                    saving = true
                    error = ""
                    scope.launch {
                        try {
                            val scheduled = edit.applyAndSchedule(app)
                            selected = null
                            retry++
                            if (!scheduled) error = "已保存，未能安排额度检查"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: IllegalStateException) {
                            error = "账号或设置已更改，请重新打开"
                        } catch (_: IllegalArgumentException) {
                            error = "请重新选择额度周期和目标"
                        } catch (_: Exception) {
                            error = "未能保存，请核对账号后重试"
                        } finally {
                            saving = false
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).testTag("quota-alert-accounts"),
                state = list, verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                item { QuotaDelivery(rule, onPlan) }
                if (error.isNotEmpty()) item { Notice(error, true) }
                if (failed) item {
                    OutlinedButton({ retry++ }, Modifier.fillMaxWidth()) { Text("读取失败，点按重试") }
                }
                if (snapshot == null) {
                    if (!failed) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                } else {
                    if (snapshot.accounts.isEmpty()) item {
                        Notice(if (owner?.paired == true) "请先添加 AI 订阅" else "请先绑定账号")
                    }
                    itemsIndexed(snapshot.accounts, key = { _, row -> row.key }) { index, row ->
                        QuotaAccountRow(row, index) {
                            selected = row.key
                            error = ""
                        }
                    }
                    item {
                        AlertRecordsPanel(snapshot.records, "额度提醒记录",
                            "quota-alert-records", showExplanations = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun QuotaDelivery(rule: Schedule, onPlan: () -> Unit) {
    PanelBox(color = Paper, pad = 12) {
        Row(
            Modifier.fillMaxWidth().testTag("quota-alert-plan")
                .clickable(role = Role.Button, onClick = onPlan).heightIn(min = 50.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(Mark.CLOCK, Tide, 20.dp)
            Column(Modifier.weight(1f)) {
                Strong("自动检查")
                Strong(if (rule.manual) "已暂停 · 仅手动" else rule.caption(),
                    15, if (rule.manual) Copper else Tide, lines = 3)
            }
            Glyph(Mark.NEXT, Quiet, 16.dp)
        }
        HorizontalDivider(color = Line)
        SystemNotificationRow(QUOTA_ALERT_CHANNEL, "AI 额度提醒")
    }
}

@Composable
private fun QuotaAccountRow(account: QuotaAlertAccount, index: Int, edit: () -> Unit) {
    val configured = account.task != null || account.daily != null || account.low != null
    val editable = configured || account.windows.isNotEmpty()
    val detail = when {
        !editable -> "暂无百分比额度"
        !configured -> "设置提醒"
        (account.task != null || account.daily != null) && account.window !in account.windows ->
            "原额度周期不可用"
        !account.fresh -> "等待读数更新"
        account.task != null || account.daily != null -> quotaPeriod(account.window)
        else -> ""
    }
    PanelBox(
        Modifier.testTag("quota-alert-account-$index"),
        color = if (configured) SoftSea else Paper,
        pad = 15, click = if (editable) edit else null,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Strong(account.name, 18, Navy, lines = 3)
                if (detail.isNotEmpty()) Strong(detail, 14, if (editable) Tide else Quiet, lines = 2)
            }
            if (editable) Glyph(Mark.NEXT, Tide, 18.dp)
        }
        account.task?.let { QuotaProgress(it, account.taskUsed, account.taskDone) }
        account.daily?.let { QuotaProgress(it, account.dailyUsed, account.dailyDone, daily = true) }
        account.low?.let {
            Spacer(Modifier.height(8.dp))
            Strong("剩余 ≤ $it% 时提醒", 15, lines = 2)
        }
    }
}

@Composable
private fun QuotaProgress(goal: Int, used: Double?, done: Boolean, daily: Boolean = false) {
    val label = if (daily) "今日" else "本次"
    val actual = used?.takeIf { it.isFinite() && it >= 0.0 }
    val text = if (actual == null) {
        label + "目标 $goal%" + if (done) " · 已提醒" else " · 待获取起始读数"
    } else {
        val reached = actual + 1e-9 >= goal
        val amount = quotaPercent(actual).let { if (!reached && it == "$goal%") "< $it" else it }
        label + "已用 $amount / $goal%" + when {
            done -> " · 已提醒"
            reached -> " · 达标待通知"
            else -> ""
        }
    }
    Spacer(Modifier.height(10.dp))
    Strong(text, 15, lines = 3)
    if (actual != null) {
        Spacer(Modifier.height(5.dp))
        LinearProgressIndicator(
            progress = { (actual / goal).coerceIn(0.0, 1.0).toFloat() },
            modifier = Modifier.fillMaxWidth(), color = Tide, trackColor = Line,
        )
    }
}

@Composable
private fun ColumnScope.QuotaAccountEditor(
    account: QuotaAlertAccount,
    rule: Schedule,
    onPlan: () -> Unit,
    saving: Boolean,
    error: String,
    cancel: () -> Unit,
    save: (QuotaEdit) -> Unit,
) {
    val originalVersion = rememberSaveable { account.editVersion }
    val windows = remember(account.windows) { account.windows.associateBy(::quotaDigest) }
    var windowKey by rememberSaveable { mutableStateOf(quotaDigest(account.window)) }
    val window = windows[windowKey].orEmpty()
    var task by rememberSaveable { mutableStateOf(account.task?.toString()) }
    var daily by rememberSaveable { mutableStateOf(account.daily?.toString()) }
    var low by rememberSaveable { mutableStateOf(account.low?.toString()) }
    var restart by rememberSaveable { mutableStateOf(false) }
    val next = account.copy(window = window, task = task?.toIntOrNull(),
        daily = daily?.toIntOrNull(), low = low?.toIntOrNull())
    val valid = listOfNotNull(task, daily, low).all { (it.toIntOrNull() ?: 0) in 1..100 }
    val usesWindow = task != null || daily != null
    val changedWindow = window != account.window
    val newTask = task != null && (restart || changedWindow || account.task != next.task)
    val newDay = daily != null && (changedWindow || account.daily == null)
    val available = account.windows.isNotEmpty()
    val problem = when {
        originalVersion != account.editVersion -> "设置已更改，请重新打开账号"
        !valid -> "请输入 1 至 100 的百分比"
        (newTask || newDay) && window !in account.windows -> "请选择可用的额度周期"
        low != null && account.low != next.low && !available -> "当前账号没有百分比额度"
        else -> ""
    }
    val changed = newTask || newDay || account.task != next.task ||
        account.daily != next.daily || account.low != next.low
    val app = LocalContext.current.applicationContext
    val resumed = rememberAlertRevision()
    val blocked = remember(app, resumed) { QuotaAlerts.notificationBlock(app) != null }
    if (saving) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    Column(
        Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Strong(account.name, 21, Navy, lines = 4)
        if (rule.manual || blocked) QuotaDelivery(rule, onPlan)
        if (!available) Strong("暂无百分比额度", 15, Copper)
        if (usesWindow && available) {
            if (account.windows.size == 1 && window in account.windows) {
                Strong(quotaPeriod(window), 16, Tide, lines = 3)
            } else {
                Strong("用量周期")
                ChoiceRow(account.windows.map(::quotaPeriod), account.windows.indexOf(window)) {
                    windowKey = quotaDigest(account.windows[it])
                }
            }
        }
        if (available || account.task != null) {
            QuotaThreshold("本次用量 · 提醒一次", "用掉", "quota-alert-task", task,
                account.task ?: 5, available) {
                task = it
                if (it == null) restart = false
            }
            if (account.task != null && account.task == next.task && !changedWindow) {
                QuotaProgress(account.task, account.taskUsed, account.taskDone)
                if (window in account.windows) {
                    FilterChip(
                        selected = restart, onClick = { restart = !restart },
                        label = { Text(if (restart) "取消重新计量" else "从现在重新开始") },
                        modifier = Modifier.testTag("quota-alert-restart"),
                    )
                }
            }
        }
        if (available || account.daily != null) {
            HorizontalDivider(color = Line)
            QuotaThreshold("每日用量 · 每天一次", "每天用掉", "quota-alert-daily", daily,
                account.daily ?: 5, available) { daily = it }
            if (account.daily != null && account.daily == next.daily && !changedWindow)
                QuotaProgress(account.daily, account.dailyUsed, account.dailyDone, daily = true)
        }
        if (available || account.low != null) {
            HorizontalDivider(color = Line)
            QuotaThreshold("低余量 · 任一周期", "剩余 ≤", "quota-alert-threshold", low,
                account.low ?: QUOTA_ALERT_DEFAULT_THRESHOLD, available) { low = it }
        }
    }
    if (problem.isNotBlank() || error.isNotBlank()) Notice(problem.ifBlank { error }, true)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(cancel, Modifier.heightIn(min = 48.dp)) { Text("取消") }
        Button(
            { save(QuotaEdit(next, restartTask = restart && next.task != null, captureBaseline = newTask || newDay)) },
            Modifier.weight(1f).heightIn(min = 48.dp).testTag("quota-alert-save"),
            enabled = changed && problem.isBlank(),
        ) {
            Text(when {
                newTask && account.task != null -> "保存并重新开始"
                newTask || newDay -> "保存并获取读数"
                else -> "保存"
            })
        }
    }
}

@Composable
private fun QuotaThreshold(
    title: String,
    label: String,
    tag: String,
    value: String?,
    default: Int,
    available: Boolean,
    change: (String?) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        BookSwitch(title, value != null, showFullText = true) { change(if (it) "$default" else null) }
        if (value == null || !available) return@Column
        val amount = value.toIntOrNull() ?: 0
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilledTonalIconButton(
                { change((amount - 1).coerceIn(1, 100).toString()) },
                Modifier.semantics { contentDescription = "减少$title" },
                enabled = amount > 1,
            ) { Text("−", style = MaterialTheme.typography.titleLarge) }
            OutlinedTextField(
                value, { if (it.length <= 3 && it.all { ch -> ch in '0'..'9' }) change(it) },
                Modifier.weight(1f).testTag(tag), singleLine = true, isError = amount !in 1..100,
                label = { Text(label) }, suffix = { Text("%") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = RoundedCornerShape(16.dp),
            )
            FilledTonalIconButton(
                { change((amount + 1).coerceIn(1, 100).toString()) },
                Modifier.semantics { contentDescription = "增加$title" },
                enabled = amount < 100,
            ) { Text("+", style = MaterialTheme.typography.titleLarge) }
        }
    }
}
