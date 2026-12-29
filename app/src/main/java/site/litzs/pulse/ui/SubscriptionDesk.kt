package site.litzs.pulse.ui

import site.litzs.pulse.widget.canPoll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.QuotaWidgetProvider

@Composable
internal fun quotaDisplayTime(subscriptions: List<Subscription>, countdown: Boolean = false): Long {
    val owner = LocalLifecycleOwner.current
    var time by remember(subscriptions) { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    val enabled = Part.AI in LocalParts.current
    LaunchedEffect(owner, subscriptions, countdown, enabled) {
        if (!enabled) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val millis = System.currentTimeMillis()
                time = millis / 1000
                val expires = subscriptions.mapNotNull { sub ->
                    sub.measuredAt?.let { it + sub.quotaMaxAgeSeconds() + 1L }?.takeIf { it > time }
                }.minOrNull()
                val reset = listOfNotNull(subscriptions.nextQuotaReset(time), expires).minOrNull() ?: break
                val wait = reset * 1000 - millis
                delay(if (countdown) minOf(wait, 60_000L) else wait)
            }
        }
    }
    return time
}

@Composable
internal fun SubscriptionDesk(
    settings: SettingsState,
    manage: (String?) -> Unit,
    active: Boolean = true,
    model: SubscriptionViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
) {
    val context = LocalContext.current
    val task by model.state.collectAsState()
    val busy = task.busy
    val list = settings.visibleSubscriptions
    val failures = settings.quotaFailures

    val connected = remember(task.revision) { model.connected() }
    fun canRead(row: Subscription) = if (row.source == QUOTA_DOCUMENT_SOURCE) settings.linkedQuotaRow(row)
        else connected.any { it.id == row.id } ||
            (row.id == AiProvider.CODEX.id && Seoul.supports(settings.pairing))

    var deleting by remember(settings.quotaDocumentEpoch) { mutableStateOf<Subscription?>(null) }
    var status by rememberSaveable { mutableStateOf("") }

    val now = quotaDisplayTime(list, countdown = true)
    LaunchedEffect(settings.loaded, settings.pairing, settings.servicesReady, active) {
        if (!active) return@LaunchedEffect
        val openedAt = System.currentTimeMillis() / 1000
        val clock = site.litzs.pulse.widget.RefreshPlan.QUOTA.clock(context)
        val minutes = clock.minutes
        if (
            settings.loaded &&
            clock.periodSeconds > 0 && clock.canPoll(context) &&
                list.any { row ->
                    canRead(row) && openedAt - (row.measuredAt ?: 0L) >= minutes * 60
                }
        )
            model.updateVisible()
    }
    var handled by rememberSaveable { mutableLongStateOf(task.revision) }
    LaunchedEffect(task.revision) {
        if (task.revision != handled) {
            handled = task.revision

            deleting = null
            status = ""
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().background(Paper),
        contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "AI 订阅",
                    Modifier.weight(1f),
                    color = Print,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                )
                Button(onClick = { manage(null) }) { Text("＋ 添加订阅") }
            }
        }
        if (list.isEmpty())
            item {
                Surface(shape = RoundedCornerShape(22.dp), color = SoftBlue, contentColor = Print) {
                    Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("把常用的 AI 放在一起", fontWeight = FontWeight.Bold, fontSize = 21.sp)
                        Text("添加直连订阅或关联多账号快照", color = Quiet)
                        if (Seoul.supports(settings.pairing) && settings.subscriptions.none {
                            it.id == AiProvider.CODEX.id && it.source == QUOTA_DOCUMENT_SOURCE
                        })
                            Button(onClick = model::queryCodex, enabled = !busy) {
                                Text(if (busy) "正在读取…" else "添加 Codex")
                            }
                        else Button(onClick = { manage(null) }) { Text("选择订阅来源") }
                    }
                }
            }
        else
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("已显示 ${list.size} 项", Modifier.weight(1f), color = Quiet)
                    TextButton(
                        onClick = model::updateVisible,
                        enabled = !busy && list.any(::canRead),
                    ) {
                        Text(if (busy) "正在查询…" else "刷新用量")
                    }
                }
            }
        val notice = status.ifBlank { task.messageFor(settings) }
        if (notice.isNotBlank()) item { Text(notice, color = Quiet) }
        if (settings.quotaDocumentFailed && list.none { settings.linkedQuotaRow(it) })
            item { Text("关联快照文件同步失败", color = MaterialTheme.colorScheme.error) }
        items(list, key = { it.id }) { s ->
            val reading = s.quotaReading(now, failed = s.id in failures)
            val windows = reading.windows
            val failed = reading.failed
            val fromFile = s.source == QUOTA_DOCUMENT_SOURCE
            val fileLinked = settings.linkedQuotaRow(s)
            val failureReason = when {
                fileLinked && !settings.quotaDocumentFailed && quotaDigest(s.id) in settings.quotaDocumentMissing ->
                    "本次快照缺少该账号"
                fromFile -> ""
                else -> settings.quotaProviderFailureReasons[s.id].orEmpty()
            }
            val fresh = reading.freshness == Freshness.Valid
            Surface(
                onClick = {
                    when {
                        busy -> Unit
                        fileLinked -> model.refresh(settings.quotaDocumentEpoch)
                        fromFile -> deleting = s
                        s.id == AiProvider.CODEX.id -> model.refreshCodex()
                        s.id == AiProvider.QWEN.id -> openQwen(context)
                        AiProvider.entries.any { it.id == s.id } -> manage(s.id)
                        else -> deleting = s
                    }
                },
                color = Panel,
                contentColor = Print,
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row {
                        Text(
                            settings.quotaAccountName(s),
                            Modifier.weight(1f),
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            when {
                                fileLinked -> "读取快照  ↻"
                                fromFile -> "移除快照"
                                s.id == "qwen" -> "官方控制台  ↗"
                                s.id == AiProvider.CODEX.id -> "服务器刷新  ↻"
                                connected.any { it.id == s.id } -> "管理密钥  ›"
                                AiProvider.entries.any { it.id == s.id } -> "连接  ›"
                                else -> "移除"
                            },
                            color = Quiet,
                        )
                    }
                    if (failed) {
                        val failure = "最近同步失败" +
                            (if (failureReason.isNotBlank()) " · $failureReason" else "") +
                            (if (reading.freshness != Freshness.Valid)
                                " · " + reading.reason()
                            else "")
                        Text(
                            failure,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (!fromFile && s.id == "qwen") Text("个人套餐用量在百炼查看", color = Quiet)
                    else if (!failed && !fresh) {
                        val expired = if (reading.freshness == Freshness.Stale) {
                            "额度采样已过期"
                        } else {
                            "暂无有效读数"
                        }
                        val expiredColor =
                            if (reading.freshness == Freshness.Stale) {
                                MaterialTheme.colorScheme.error
                            } else {
                                Quiet
                            }
                        Text(
                            expired,
                            color = expiredColor,
                        )
                    } else if (fresh && windows.isEmpty() && s.balance.isBlank()) {
                        Text("暂无有效读数", color = Quiet)
                    }
                    for (win in windows) {
                        val remaining = win.remaining
                        val tone =
                            when {
                                failed -> Quiet
                                remaining <= 10 -> Color(0xff9e3d2a)
                                remaining <= 30 -> Color(0xff93502a)
                                else -> Color(0xff285e48)
                            }
                        HorizontalDivider(
                            color = Color(0xffc9d3c7),
                            modifier = Modifier.padding(vertical = 6.dp),
                        )
                        Text(quotaPeriod(win.label), color = Quiet, fontWeight = FontWeight.Medium)
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                (if (failed) "上次剩余 " else "剩余 ") + quotaPercent(remaining),
                                Modifier.weight(1f),
                                fontSize = 28.sp,
                                lineHeight = 36.sp,
                                fontWeight = FontWeight.Bold,
                                color = tone,
                            )
                            Text(
                                (if (failed) "上次已用 " else "已用 ") + quotaPercent(100 - remaining),
                                color = Quiet,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { remaining.toFloat() / 100 },
                            modifier = Modifier.fillMaxWidth().height(10.dp),
                            color = tone,
                            trackColor = Color(0xffcbd3c8),
                            drawStopIndicator = {},
                        )
                        if (win.resetsAt == null) Small("重置时间未知")
                        win.resetsAt?.let { reset ->
                            Text(
                                "约 " + resetHint(reset, now),
                                color = tone,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            Text(
                                "预计重置  " + quotaTime(reset) + " · 本地时间",
                                color = Quiet,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (s.balance.isNotBlank())
                        Text(
                            (if (failed || !fresh) "上次余额  " else "余额  ") + s.balance + " " + s.currency,
                            fontWeight = FontWeight.Medium,
                        )
                    if (s.expireDate.isNotBlank()) Text("到期  " + s.expireDate)
                    if (s.providerDetail.isNotBlank() && (s.windows.isEmpty() || windows.isNotEmpty())) {
                        Text(s.providerDetail, color = Quiet)
                    }
                    if (s.note.isNotBlank()) Text(s.note, color = Quiet)
                    if (s.measuredAt != null)
                        Text(
                            (s.source.ifBlank { "手动记录" }) + " · 采样于 " + quotaTime(s.measuredAt) +
                                (if (!fresh && reading.reason().isNotBlank()) " · " + reading.reason() else ""),
                            color = Quiet,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    else if (!fresh && reading.reason().isNotBlank())
                        Text(reading.reason(), color = Quiet, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (list.isNotEmpty())
            item {
                OutlinedButton(
                    onClick = {
                        if (!QuotaWidgetProvider.pin(context, settings))
                            status = "长按桌面空白处，在小组件中添加「AI 订阅仪表」。"
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("添加用量小组件到桌面")
                }
                TextButton(onClick = { manage(null) }) { Text("管理订阅和显示方式") }
            }
    }
    val removal = list.firstOrNull { it == deleting }
    if (removal != null)
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("移除" + settings.quotaAccountName(removal) + "？") },
            text = { Text("这会移除手机和桌面仪表上的这条记录。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { model.remove(removal, settings.quotaDocumentEpoch) }) { Text("移除") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
}
