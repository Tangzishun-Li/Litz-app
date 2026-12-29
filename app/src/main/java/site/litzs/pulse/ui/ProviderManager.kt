package site.litzs.pulse.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
    val linked = settings.quotaDocument.isNotBlank()
    val files = settings.subscriptions.filter { it.source == QUOTA_DOCUMENT_SOURCE }
    val count = files.count { settings.linkedQuotaRow(it) && quotaDigest(it.id) !in settings.quotaDocumentMissing }
    val epoch = settings.quotaDocumentEpoch
    var confirmFile by remember(settings.quotaDocumentEpoch) { mutableStateOf<Uri?>(null) }
    var disconnect by remember(settings.quotaDocumentEpoch) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && Part.AI.enabled(context)) confirmFile = uri
    }
    LaunchedEffect(task.revision) { if (task.revision > openedAt) configuring = null }
    // A single scroll owner; status and navigation stay outside the list.
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("添加订阅", Modifier.weight(1f), fontSize = 30.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = close) { Text("完成") }
        }
        val feedback = if (task.busy) "正在处理…" else task.messageFor(settings)
        if (feedback.isNotBlank()) Text(
            feedback, modifier = Modifier.padding(vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium, color = Print,
        )
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("link-usage-file") {
                Surface(shape = RoundedCornerShape(18.dp), color = Panel, contentColor = Print) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text("多账号用量快照", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        if (linked || files.isNotEmpty()) Text(
                            if (linked) "已关联 · $count 项" else "已导入 · ${files.size} 项", color = Quiet,
                        )
                        if (linked) FilledTonalButton(
                            enabled = !task.busy, onClick = { model.refresh(epoch) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("重新读取") }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                enabled = !task.busy,
                                onClick = {
                                    try {
                                        picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                                    } catch (_: android.content.ActivityNotFoundException) {
                                        android.widget.Toast.makeText(context, "未找到系统文件选择器",
                                            android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text(if (linked) "更换文件" else "选择文件") }
                            if (linked) TextButton(enabled = !task.busy, onClick = { disconnect = true },
                                modifier = Modifier.weight(1f)) { Text("解除关联") }
                        }
                    }
                }
            }
            items(
                settings.subscriptions.filter { row ->
                    row.source == QUOTA_DOCUMENT_SOURCE || AiProvider.entries.none { it.id == row.id }
                },
                key = { "subscription/" + it.id },
            ) { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(settings.quotaAccountName(s))
                        if (s.source == QUOTA_DOCUMENT_SOURCE) Text(
                            when {
                                !settings.linkedQuotaRow(s) -> "单次快照"
                                quotaDigest(s.id) in settings.quotaDocumentMissing -> "本次快照暂缺"
                                else -> "关联文件"
                            }, color = Quiet,
                        )
                    }
                    Switch(
                        s.id !in settings.hiddenSubscriptions,
                        { show ->
                            model.visibility(s.id, s.name, show, epoch.takeIf { s.source == QUOTA_DOCUMENT_SOURCE })
                        },
                        enabled = !task.busy,
                    )
                }
            }
            items(AiProvider.entries, key = { "provider/" + it.id }) { p ->
                val fromFile = files.any { it.id == p.id }
                val visible = !fromFile && settings.visibleSubscriptions.any { it.id == p.id }
                val ready = !fromFile && (
                    p in connected ||
                        p == AiProvider.CODEX &&
                            settings.subscriptions.any { it.id == p.id && it.measuredAt != null } ||
                        p == AiProvider.QWEN && settings.subscriptions.any { it.id == p.id }
                    )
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
                                        AiProvider.CODEX -> if (ready) model.refreshCodex() else model.queryCodex()
                                        AiProvider.QWEN ->
                                            if (!ready && !fromFile) model.visibility(p.id, p.title, true)
                                            else openQwen(context)
                                        else -> {
                                            openedAt = task.revision
                                            configuring = p.id
                                        }
                                    }
                                },
                                enabled = !task.busy && (paired || p == AiProvider.QWEN) &&
                                    (p != AiProvider.CODEX || !ready || visible),
                            ) {
                                Text(
                                    when (p) {
                                        AiProvider.CODEX -> when {
                                            fromFile -> "换成服务器读数"
                                            ready -> "刷新额度"
                                            else -> "添加 Codex"
                                        }
                                        AiProvider.QWEN -> if (ready || fromFile) "打开控制台 ↗" else "添加入口"
                                        else -> when {
                                            p in connected -> "管理密钥"
                                            fromFile -> "换成直连"
                                            else -> "连接"
                                        }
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
        }
    }
    confirmFile?.let { uri ->
        AlertDialog(
            onDismissRequest = { confirmFile = null },
            title = { Text(if (linked) "更换用量快照？" else "关联用量快照？") },
            text = {
                Text("只选择可信的额度 JSON。同 ID 的新读数会替换原记录，关联后重新设置相应提醒。" +
                    if (linked) "原文件将停止刷新。" else "")
            },
            confirmButton = {
                TextButton(enabled = !task.busy, onClick = {
                    confirmFile = null
                    model.connect(uri, epoch)
                }) { Text("继续") }
            },
            dismissButton = { TextButton(onClick = { confirmFile = null }) { Text("取消") } },
        )
    }
    if (disconnect) AlertDialog(
        onDismissRequest = { disconnect = false },
        title = { Text("解除文件关联？") },
        text = { Text("停止读取该文件及对应提醒，保留上次读数。") },
        confirmButton = {
            TextButton(enabled = !task.busy, onClick = {
                disconnect = false
                model.disconnect(epoch)
            }) { Text("解除关联") }
        },
        dismissButton = { TextButton(onClick = { disconnect = false }) { Text("取消") } },
    )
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
