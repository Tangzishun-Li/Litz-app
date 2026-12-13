package site.litzs.pulse.ui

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
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.QuotaWidgetProvider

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

    val connected = remember(task.revision) { model.connected() }

    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf("") }

    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(settings.loaded, settings.pairing, active) {
        if (!active) return@LaunchedEffect
        val minutes = site.litzs.pulse.widget.RefreshPlan.QUOTA.minutes(context)
        if (
            settings.loaded &&
                minutes > 0 &&
                list.any { row ->
                    val online =
                        connected.any { it.id == row.id } ||
                            (row.id == AiProvider.CODEX.id && Seoul.supports(settings.pairing))
                    online && now - (row.measuredAt ?: 0L) >= minutes * 60
                }
        )
            model.updateVisible()
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis() / 1000
            delay(60_000)
        }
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
                androidx.compose.foundation.Image(
                    androidx.compose.ui.res.painterResource(site.litzs.pulse.R.drawable.ic_ai_dial),
                    null,
                    Modifier.size(32.dp),
                )
                Spacer(Modifier.width(8.dp))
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
                        Text("添加 Codex、OpenCode Go 等订阅，查看剩余额度和重置时间。用量统一由服务器 查询。", color = Quiet)
                        if (Seoul.supports(settings.pairing))
                            Button(onClick = model::queryCodex, enabled = !busy) {
                                Text(if (busy) "正在读取…" else "添加 Codex")
                            }
                        else Button(onClick = { manage(null) }) { Text("连接服务器并添加订阅") }
                    }
                }
            }
        else
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("服务器  ·  ${list.size} 项", Modifier.weight(1f), color = Quiet)
                    TextButton(
                        onClick = model::updateVisible,
                        enabled = !busy && list.any { it.id != "qwen" },
                    ) {
                        Text(if (busy) "正在查询…" else "刷新用量")
                    }
                }
            }
        if (status.isNotBlank() || task.message.isNotBlank())
            item { Text(status.ifBlank { task.message }, color = Quiet) }
        items(list, key = { it.id }) { s ->
            Surface(
                onClick = {
                    when (s.id) {
                        AiProvider.CODEX.id -> if (!busy) model.queryCodex()
                        AiProvider.QWEN.id -> openQwen(context)
                        else ->
                            if (AiProvider.entries.any { it.id == s.id }) {
                                manage(s.id)
                            } else deleting = s.id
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
                            s.name,
                            Modifier.weight(1f),
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            when {
                                s.id == "qwen" -> "官方控制台  ↗"
                                s.id == AiProvider.CODEX.id -> "服务器刷新  ↻"
                                connected.any { it.id == s.id } -> "管理密钥  ›"
                                AiProvider.entries.any { it.id == s.id } -> "连接  ›"
                                else -> "移除"
                            },
                            color = Quiet,
                        )
                    }
                    if (s.id == "qwen") Text("个人套餐用量在百炼查看", color = Quiet)
                    else if (s.measuredAt == null)
                        Text(
                            if (s.id == AiProvider.CODEX.id) "点此从服务器读取额度" else "连接后自动读取官方用量",
                            color = Quiet,
                        )
                    for (win in s.windows) {
                        val expired = win.resetsAt?.let { it <= now } == true
                        val remaining = win.remaining
                        val tone =
                            when {
                                expired -> Quiet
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
                                (if (expired) "上次剩余 " else "剩余 ") + quotaPercent(remaining),
                                Modifier.weight(1f),
                                fontSize = if (expired) 22.sp else 28.sp,
                                lineHeight = 36.sp,
                                fontWeight = FontWeight.Bold,
                                color = tone,
                            )
                            Text(
                                "已用 " + quotaPercent(100 - remaining),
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
                        win.resetsAt?.let { reset ->
                            Text(
                                if (expired) "已过重置时间，请刷新用量" else resetHint(reset, now),
                                color = tone,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            Text(
                                "重置时间  " + quotaTime(reset),
                                color = Quiet,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (s.balance.isNotBlank())
                        Text("余额  " + s.balance + " " + s.currency, fontWeight = FontWeight.Medium)
                    if (s.expireDate.isNotBlank()) Text("到期  " + s.expireDate)
                    if (s.providerDetail.isNotBlank()) Text(s.providerDetail, color = Quiet)
                    if (s.note.isNotBlank()) Text(s.note, color = Quiet)
                    if (s.measuredAt != null)
                        Text(
                            (s.source.ifBlank { "手动记录" }) + " · 更新于 " + quotaTime(s.measuredAt),
                            color = Quiet,
                            style = MaterialTheme.typography.labelMedium,
                        )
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
    val removal = list.firstOrNull { it.id == deleting }
    if (removal != null)
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("移除" + removal.name + "？") },
            text = { Text("这会移除手机和桌面仪表上的这条记录。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { model.remove(removal.id) }) { Text("移除") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
}
