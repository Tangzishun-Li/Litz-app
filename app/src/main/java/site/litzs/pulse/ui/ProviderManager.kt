package site.litzs.pulse.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import site.litzs.pulse.data.*

@Composable
internal fun ProviderManager(
    settings: SettingsState,
    initialProvider: String?,
    close: () -> Unit,
    model: SubscriptionViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
) {
    val task by model.state.collectAsState()
    val connected = remember(task.revision) { model.connected() }
    val paired = Seoul.supports(settings.pairing)
    val context = LocalContext.current
    var configuring by rememberSaveable { mutableStateOf(initialProvider.takeIf { paired }) }
    var openedAt by rememberSaveable { mutableLongStateOf(task.revision) }
    val provider = AiProvider.entries.find { it.id == configuring && it.requiresKey }
    LaunchedEffect(task.revision) { if (task.revision > openedAt) configuring = null }
    // A single scroll owner; status and navigation stay outside the list.
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("添加订阅", Modifier.weight(1f), fontSize = 30.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = close) { Text("完成") }
        }
        Text(
            if (paired) "用量由服务器 查询。关闭显示可暂停更新，保留连接。"
            else "正在载入服务配置",
            style = MaterialTheme.typography.bodySmall,
            color = Quiet,
        )
        Box(Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.CenterStart) {
            Text(
                if (task.busy) "正在处理…" else task.messageFor(settings).ifBlank { "选择服务，连接后自动加入仪表" },
                maxLines = 2,
                style = MaterialTheme.typography.bodyMedium,
                color = Print,
            )
        }
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(AiProvider.entries, key = { it.id }) { p ->
                val visible = settings.visibleSubscriptions.any { it.id == p.id }
                val ready =
                    p in connected ||
                        p == AiProvider.CODEX &&
                            settings.subscriptions.any { it.id == p.id && it.measuredAt != null } ||
                        p == AiProvider.QWEN && settings.subscriptions.any { it.id == p.id }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (visible) Color(0xffdce7db) else Panel,
                    contentColor = Print,
                ) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(p.title, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                Text(
                                    p.info,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Quiet,
                                )
                            }
                            if (ready)
                                Switch(
                                    checked = visible,
                                    enabled = !task.busy,
                                    onCheckedChange = { model.visibility(p.id, p.title, it) },
                                    modifier =
                                        Modifier.semantics {
                                            contentDescription = p.title + " 显示在仪表"
                                        },
                                )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    when (p) {
                                        AiProvider.CODEX -> model.queryCodex()
                                        AiProvider.QWEN ->
                                            if (!ready) model.visibility(p.id, p.title, true)
                                            else openQwen(context)
                                        else -> {
                                            openedAt = task.revision
                                            configuring = p.id
                                        }
                                    }
                                },
                                enabled = !task.busy && (paired || p == AiProvider.QWEN),
                            ) {
                                Text(
                                    when (p) {
                                        AiProvider.CODEX -> if (ready) "刷新额度" else "添加 Codex"
                                        AiProvider.QWEN -> if (ready) "打开控制台 ↗" else "添加入口"
                                        else -> if (ready) "管理密钥" else "连接"
                                    }
                                )
                            }
                            if (p == AiProvider.GO)
                                TextButton(onClick = { openConsole(context) }) { Text("获取密钥 ↗") }
                            else if (ready)
                                Text(
                                    if (visible) "已显示" else "已隐藏",
                                    color = Quiet,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                        }
                    }
                }
            }
            items(
                settings.subscriptions.filter { row ->
                    AiProvider.entries.none { it.id == row.id }
                },
                key = { it.id },
            ) { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.name, Modifier.weight(1f))
                    Switch(
                        s.id !in settings.hiddenSubscriptions,
                        { model.visibility(s.id, s.name, it) },
                        enabled = !task.busy,
                    )
                }
            }
        }
    }
    if (provider != null)
        key(provider.id) {
            var secret by remember { mutableStateOf("") }
            var attempted by remember { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { if (!task.busy) configuring = null },
                title = { Text("连接 " + provider.title) },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (provider == AiProvider.GO) {
                            Text(
                                "在 OpenCode Console 打开 Account → Personal API keys → Add API key，选择订阅 Go 的工作区。"
                            )
                            TextButton(onClick = { openConsole(context) }) {
                                Text("打开 OpenCode Console ↗")
                            }
                        } else Text(provider.info)
                        OutlinedTextField(
                            secret,
                            {
                                secret = it
                                attempted = false
                            },
                            singleLine = true,
                            enabled = !task.busy,
                            label = {
                                Text(
                                    if (provider == AiProvider.MIMO) "Token Plan 密钥（tp-）"
                                    else "API Key"
                                )
                            },
                            visualTransformation = PasswordVisualTransformation(),
                        )
                        Text(
                            "密钥在手机加密保存。每次查询由服务器临时转发，服务器不保存这把密钥。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (attempted && !task.busy && task.revision == openedAt)
                            Text(task.message, color = MaterialTheme.colorScheme.error)
                        if (provider in connected)
                            TextButton(onClick = { model.forget(provider) }, enabled = !task.busy) {
                                Text("断开并移除密钥")
                            }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !task.busy && secret.isNotBlank(),
                        onClick = {
                            attempted = true
                            model.authorize(provider, secret)
                        },
                    ) {
                        Text(if (task.busy) "正在验证…" else "验证并保存")
                    }
                },
                dismissButton = {
                    TextButton(enabled = !task.busy, onClick = { configuring = null }) {
                        Text("取消")
                    }
                },
            )
        }
}

private fun openConsole(ctx: Context) = browse(ctx, "https://opencode.ai/console")

internal fun openQwen(ctx: Context) =
    browse(
        ctx,
        "https://bailian.console.aliyun.com/cn-beijing/subscription/token-plan/personal/usage-detail",
    )

private fun browse(ctx: Context, url: String) {
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(ctx, "请安装浏览器后打开控制台", android.widget.Toast.LENGTH_LONG).show()
    }
}
