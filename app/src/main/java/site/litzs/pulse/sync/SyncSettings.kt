package site.litzs.pulse.sync

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import site.litzs.pulse.data.NasAccess
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.interests.InterestVault
import site.litzs.pulse.ui.CodeCamera
import site.litzs.pulse.ui.Mark
import site.litzs.pulse.ui.Shortcut
import site.litzs.pulse.ui.SoftSea
import site.litzs.pulse.ui.Tide

@Composable
internal fun RealtimeSyncEntry() {
    var showDialog by remember { mutableStateOf(false) }
    Shortcut(Mark.REFRESH, "跨设备同步", "自建加密中转、同步范围与局域网互传", Tide, SoftSea) { showDialog = true }
    if (showDialog) SyncDialog { showDialog = false }
}

private typealias Submit = (suspend () -> String) -> Unit

@Composable
private fun SyncDialog(close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val revision by SyncRuntime.revision.collectAsState()
    val parts by Part.revision.collectAsState()
    val rss by RssRequests.reading.generation.collectAsState()
    val music by NasAccess.changes.collectAsState()
    val spaces by InterestVault.spaceRevision.collectAsState()
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf<SyncAccount?>(null) }
    var recovery by remember { mutableStateOf<StagedKey?>(null) }
    var available by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var message by remember { mutableStateOf("") }
    val submit: Submit = { action ->
        if (!busy) {
            busy = true
            message = ""
            scope.launch {
                try {
                    message = action()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    message = syncMessage(failure)
                } finally {
                    busy = false
                }
            }
        }
    }

    LaunchedEffect(revision, parts, rss, music, spaces) {
        try {
            val current = withContext(Dispatchers.IO) { SyncAccountStore(context).load() }
            recovery = if (current == null) withContext(Dispatchers.IO) { SyncAccountStore(context).staged() } else null
            var blocked = false
            val enabled = withContext(Dispatchers.IO) {
                val result = mutableMapOf<String, String>()
                if (current != null) {
                    val source = SyncMapping(context)
                    for (kind in syncKinds.keys) {
                        try {
                            source.scope(kind)?.let { result[kind] = it }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            blocked = true
                        }
                    }
                }
                result
            }
            if (blocked) message = "部分模块暂时无法读取，请在对应模块核对本机资料。"
            account = current
            available = enabled
            loaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            loaded = false
            message = syncMessage(failure)
        }
    }

    var savingFile by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = { if (!savingFile) close() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(26.dp)) {
            Column(
                Modifier.fillMaxWidth().imePadding().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("跨设备同步", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(enabled = !savingFile, onClick = close) { Text("完成") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
                val current = account
                Column(
                    Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LanExchange { savingFile = it }
                    HorizontalDivider()
                    key(current?.device) {
                        if (loaded) {
                            if (current == null) JoinPanel(busy, submit, recovery)
                            else PairedPanel(current, available, busy, submit) { account = it }
                        }
                    }
                }
            }
        }
    }
}

/** Strict transport for the first owner only. Do not trim, case-fold, or accept
 * the abbreviated URLs supported by the separate manual fields. */
internal class OwnerSetup private constructor(val address: String, val code: String) {
    companion object {
        private val route = Regex("""https://(?:[A-Za-z0-9.-]+|\[[A-Fa-f0-9:.]+\])(?::[0-9]{1,5})?/litz-sync/v1/""")

        fun parse(text: CharSequence?): OwnerSetup? {
            if (text == null || text.length > 480 + 2 + 28 + 2) return null
            val lines = text.toString().replace("\r\n", "\n").removeSuffix("\n")
            val split = lines.indexOf('\n')
            if (split !in 1..480) return null
            val address = lines.substring(0, split)
            val code = lines.substring(split + 1)
            if (code.length != 28 || !code.startsWith("O-") || !code.matches(syncCode) || !address.matches(route)) return null
            if (runCatching { syncAddress(address) }.isFailure) return null
            return OwnerSetup(address, code)
        }

        fun fromClip(clip: ClipData?): OwnerSetup? {
            if (clip == null || clip.itemCount != 1 ||
                !clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) return null
            val item = clip.getItemAt(0)
            // Never resolve a clipboard URI, open an intent or interpret markup.
            if (item.intent != null || item.uri != null || item.htmlText != null) return null
            return parse(item.text)
        }
    }
}

@Composable
internal fun JoinPanel(
    busy: Boolean, submit: (suspend () -> String) -> Unit, staged: StagedKey?,
    readClip: (Context) -> ClipData? = { it.getSystemService(ClipboardManager::class.java)?.primaryClip },
) {
    val context = LocalContext.current.applicationContext
    var address by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var grants by remember { mutableStateOf<Set<String>>(emptySet()) }
    var review by remember(staged) { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf("") }
    fun prefill(setup: OwnerSetup) {
        address = setup.address
        code = setup.code
        key = ""
        review = false
        preview = "已填入首机配对信息。请先核对服务地址，再点确认配对。\n" + setup.address
    }
    val validAddress = remember(address) { runCatching { syncAddress(address) }.isSuccess }
    val first = code.startsWith("O-")
    val recovery = code.startsWith("R-")
    val validKey = first || (recovery && key.isBlank()) ||
        remember(key) { runCatching { SyncCipher(key) }.isSuccess }
    Text("连接自建中转", style = MaterialTheme.typography.titleMedium)
    Text("手机离线时，电脑可继续使用已同步的内容。中转保存加密记录，能看到类别、时间和大小。原书与音频请走局域网或飞牛。")
    Text("与手机监控、Mac 只读配对相互独立。配对后还需选择范围并开启同步。", style = MaterialTheme.typography.bodySmall)
    OutlinedButton({ scanning = true }, Modifier.fillMaxWidth(), enabled = !busy) { Text("扫描首机配对码") }
    OutlinedButton({
        val setup = runCatching { OwnerSetup.fromClip(readClip(context)) }.getOrNull()
        if (setup == null) preview = "请复制完整的两行首机配对信息。原输入未变。"
        else prefill(setup)
    }, Modifier.fillMaxWidth(), enabled = !busy) { Text("粘贴首机配对信息") }
    if (preview.isNotEmpty()) Text(preview, style = MaterialTheme.typography.bodySmall)
    if (scanning) CodeCamera(
        title = "扫描首机配对码", help = "对准自建服务提供的二维码。扫码仅填入地址和一次码。",
        invalid = "请扫描首台管理设备的配对码。", close = { scanning = false },
    ) { raw ->
        val setup = OwnerSetup.parse(raw)
        if (setup == null || busy) false else {
            prefill(setup)
            scanning = false
            true
        }
    }
    OutlinedTextField(
        address, { address = it.trim().take(2048); preview = "" }, Modifier.fillMaxWidth(),
        label = { Text("HTTPS 服务地址") }, placeholder = { Text("https://sync.example.org/litz-sync/v1/") },
        singleLine = true, enabled = !busy, isError = address.isNotBlank() && !validAddress,
    )
    OutlinedTextField(
        code, { code = it.trim().uppercase().take(64); preview = "" }, Modifier.fillMaxWidth().testTag("sync-pair-code"),
        label = { Text("一次性配对码") }, singleLine = true, enabled = !busy,
        visualTransformation = PasswordVisualTransformation(),
    )
    if (first) {
        Text("首次 O- 配对会在本机生成空间密钥。成功后请在「设备与密钥」中另存。收不到确认时，用同一地址和 R- 恢复码重新连接。")
    } else {
        Text("成员请用 M- 邀请码和原空间密钥。恢复请用 R- 码和原密钥。密钥只在设备间离线传递。")
        OutlinedTextField(
            key, { key = it.trim().take(128) }, Modifier.fillMaxWidth().testTag("sync-pair-secret"),
            label = { Text("空间密钥") }, singleLine = true, enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
        )
        if (code.isNotBlank()) {
            Text(
                if (code.startsWith("M-")) {
                    "邀请授权类别（必须与邀请方选择的类别完全一致；以服务端返回为准）"
                } else {
                    "本次配对授权类别（显式选择，不预选；未选则无同步权限）"
                },
                style = MaterialTheme.typography.bodySmall,
            )
            for ((kind, label) in syncKinds) {
                FilterChip(
                    selected = kind in grants,
                    onClick = { grants = if (kind in grants) grants - kind else grants + kind },
                    label = { Text(label) },
                    enabled = !busy,
                )
            }
            Text("未选择任何类别时，新设备不能读取或写入同步内容。")
        }
        if (recovery) Text("首次配对未收到确认时，可留空以尝试本机留存的待恢复密钥。")
    }
    Button({
        submit {
            SyncRuntime.join(context, address, code, key, grants)
            code = ""
            key = ""
            grants = emptySet()
            "配对成功。本机尚未启用类别；服务端仅授权所选类别。"
        }
    }, Modifier.fillMaxWidth(), enabled = !busy && validAddress && code.matches(syncCode) && validKey) {
        Text("确认配对")
    }
    if (staged != null) {
        Text("上次配对未完成。恢复 " + staged.endpoint + " 时可留空密钥。")
        TextButton({ review = !review }, enabled = !busy) {
            Text(if (review) "隐藏待恢复密钥" else "查看待恢复密钥")
        }
        if (review) {
            SecretText("待恢复密钥", staged.secret)
            Text("若中转已接受过这次配对，清除密钥可能导致无法恢复。请先另存。")
            TextButton({
                submit {
                    SyncRuntime.clearStaged(context, staged)
                    "已清除本机待恢复密钥。"
                }
            }, enabled = !busy) { Text("已另存，清除待恢复密钥") }
        }
    }
}

private val explanations = mapOf(
    "book" to "允许同步的本地公开书名、作者和收藏。移除不删除原书。",
    "position" to "同版原书的进度。私密、下架及在线连载除外。",
    "playlist" to "自建歌单及曲序，保留重复曲目。",
    "history" to "每首歌最近播放时间，不改收听统计。",
    "read" to "当前账号的文章已读状态，不发送正文。",
    "star" to "当前账号的星标，不发送订阅地址。",
    "interest" to "当前空间的公开链接、标题、作者和收藏日期，排除个人备注。",
    "favorites" to "已匹配曲目的喜欢列表。",
    "queue" to "曲序和位置，接收需确认，接续后保持暂停。",
)

private fun moment(time: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))

@Composable
private fun PairedPanel(
    account: SyncAccount,
    available: Map<String, String>,
    busy: Boolean,
    submit: Submit,
    onAccount: (SyncAccount) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val status by SyncRuntime.status.collectAsState()
    var manage by remember { mutableStateOf(false) }
    val selectedActive = account.grants.filter { (kind, scope) ->
        account.allowsServer(kind) && available[kind] == scope
    }
    var selected by remember(account.grants, account.serverGrants, available) {
        mutableStateOf(selectedActive)
    }
    Text(account.endpoint, style = MaterialTheme.typography.bodyMedium)
    Text((if (account.owner) "管理设备" else "成员设备") + " · " + account.device, fontFamily = FontFamily.Monospace)
    if (status.message.isNotEmpty()) Text(status.message)
    OutlinedButton({ manage = !manage }, Modifier.fillMaxWidth(), enabled = !busy) {
        Text(if (manage) "返回同步范围" else "设备与密钥")
    }
    if (manage) {
        DevicePanel(account, busy, submit)
        return
    }
    val serverGrants = account.serverGrants
    if (serverGrants == null) {
        Text("旧绑定：服务端保留原有九类兼容；不会自动勾选任何同步类别。",
            style = MaterialTheme.typography.bodySmall)
    } else {
        Text("当前设备服务端授权：" + if (serverGrants.isEmpty()) "无（任何类别均不可读写）"
            else serverGrants.joinToString("、") { syncKinds[it] ?: it },
            style = MaterialTheme.typography.bodySmall)
        if (serverGrants.isEmpty()) {
            Text("当前设备未获服务端同步授权任何类别。请在管理设备上重新授权或重新配对；本机内容和未发送修改会保留。",
                style = MaterialTheme.typography.bodySmall)
        }
    }
    OutlinedButton({
        submit {
            val updated = SyncRuntime.refreshGrants(context, account)
            onAccount(updated)
            val grants = updated.serverGrants
            when {
                grants == null -> "已核对：当前设备为旧绑定，服务端保留原有九类兼容。"
                grants.isEmpty() -> "已核对：当前设备未获服务端授权任何同步类别；本机内容保留。"
                else -> "已核对当前设备服务端授权：" + grants.joinToString("、") { syncKinds[it] ?: it }
            }
        }
    }, Modifier.fillMaxWidth(), enabled = !busy) { Text("核对当前设备授权") }
    if (account.running) {
        Text(selectedActive.keys.mapNotNull { syncKinds[it] }.joinToString("、")
            .ifEmpty { "当前没有可同步类别" })
        Text("待上传 " + status.queued + " 项" + if (status.last > 0) " · 上次核对 " + moment(status.last) else "")
        Button({
            submit {
                SyncRuntime.permissions(context, account, selectedActive, false)
                "同步已暂停，本地内容保留。"
            }
        }, Modifier.fillMaxWidth(), enabled = !busy) { Text("暂停并调整范围") }
        OutlinedButton({
            submit {
                SyncRuntime.permissions(context, account, selectedActive, true)
                "已请求立即核对。"
            }
        }, Modifier.fillMaxWidth(), enabled = !busy && selectedActive.isNotEmpty()) { Text("立即同步") }
        status.report?.let { report -> PendingPanel(account, report, busy, submit) }
    } else {
        Text("选择要双向同步的内容", style = MaterialTheme.typography.titleMedium)
        Text("仅在应用前台自动同步。断网后保留本地修改，联网时重试。关闭模块或切换账号后请重新确认范围。")
        for ((kind, label) in syncKinds) {
            val grant = available[kind]
            val allowed = account.allowsServer(kind)
            val enabled = !busy && grant != null && allowed
            val reason = when {
                !allowed -> "当前设备未获此同步类别的服务端授权，不能选择或提交。"
                grant == null -> "模块未开启或未连接账号。"
                else -> explanations.getValue(kind)
            }
            Row(
                Modifier.fillMaxWidth()
                    .toggleable(kind in selected, enabled = enabled, role = Role.Checkbox) { checked ->
                        if (grant != null) selected = if (checked) selected + (kind to grant) else selected - kind
                    }
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.titleSmall)
                    Text(reason, style = MaterialTheme.typography.bodySmall)
                }
                Checkbox(kind in selected, onCheckedChange = null, enabled = enabled)
            }
        }
        Button({
            submit {
                SyncRuntime.permissions(context, account, selected, true)
                "已授权所选内容。"
            }
        }, Modifier.fillMaxWidth(), enabled = !busy && selected.isNotEmpty()) { Text("授权并开启同步") }
        if (account.grants.isNotEmpty()) {
            TextButton({
                submit {
                    SyncRuntime.permissions(context, account, emptyMap(), false)
                    "已清除同步范围，服务器已有副本保留。"
                }
            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("清除本机同步授权") }
        }
    }
}

@Composable
private fun PendingPanel(account: SyncAccount, report: SyncReport, busy: Boolean, submit: Submit) {
    val context = LocalContext.current.applicationContext
    var expanded by remember { mutableStateOf(false) }
    var titles by remember { mutableStateOf<List<String>>(emptyList()) }
    if (report.oversized > 0) Text("有 ${report.oversized} 项超过单项 48 KiB，完整保留在本机。可手动分成多个较小的歌单分批同步，或缩短播放队列。")
    if (report.held > 0) Text("待匹配 ${report.held} 项。请导入同版原书、授权曲库或载入当前账号的文章。")
    if (report.books.isNotEmpty()) {
        TextButton({ expanded = !expanded }) { Text(if (expanded) "收起书目" else "查看待补原书") }
        LaunchedEffect(expanded, report.books) {
            if (expanded) {
                try {
                    titles = withContext(Dispatchers.IO) { pendingBookTitles(context, report.books) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    titles = emptyList()
                }
            }
        }
        if (expanded) titles.forEach { Text(it) }
    }
    if (report.blocked == 0) return
    Text("待确认 ${report.blocked} 项", style = MaterialTheme.typography.titleMedium)
    Text("冲突时双方内容均会保留，直至选择一份。正在播放的队列只在你确认后接续。")
    for (issue in report.issues) {
        key(issue.space, issue.key, issue.rev) {
            var confirm by remember(issue.pending) { mutableStateOf<Boolean?>(null) }
            var title by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(issue) {
                val grant = account.grants[issue.kind] ?: return@LaunchedEffect
                try {
                    title = withContext(Dispatchers.IO) {
                        if (SyncMapping(context).scope(issue.kind) != grant) return@withContext null
                        val value = issue.here?.value
                        when (issue.kind) {
                            "book", "position", "read", "star" ->
                                syncConflictTitle(context, issue.kind, grant, issue.there.id)
                            "history" -> value?.optJSONObject("song")?.optString("title")
                            "playlist", "interest" -> value?.optString("title")
                            else -> null
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    title = null
                }
            }
            HorizontalDivider()
            Text(syncKinds.getValue(issue.kind) + " · " + (title?.takeIf { it.isNotBlank() } ?: issue.key.take(8)))
            issue.here?.let { Text("本机 " + summary(issue.kind, it)) }
            Text("另一端 " + summary(issue.kind, issue.there))
            val local = confirm
            if (local == null) {
                if (issue.here != null) {
                    OutlinedButton({ confirm = true }, enabled = !busy) { Text("保留本机") }
                } else if (issue.kind == "queue") {
                    TextButton({
                        submit {
                            SyncRuntime.choose(context, account, issue, true)
                            "已忽略本次接续，不会改动其他设备。"
                        }
                    }, enabled = !busy) { Text("忽略本次接续") }
                }
                OutlinedButton({ confirm = false }, enabled = !busy) {
                    Text(if (issue.kind == "queue") "接续到本机（保持暂停）" else "采用另一端")
                }
            } else {
                Button({
                    submit {
                        SyncRuntime.choose(context, account, issue, local)
                        "已记录选择。"
                    }
                }, enabled = !busy) { Text(if (local) "确认更新另一端" else "确认更新本机") }
                TextButton({ confirm = null }, enabled = !busy) { Text("取消选择") }
            }
        }
    }
    if (report.blocked > report.issues.size) Text("处理完当前列表后会显示其余记录。")
}

private fun summary(kind: String, item: SyncItem): String {
    val value = item.value ?: return "移除 · " + moment(item.modifiedMs)
    val text = when (kind) {
        "read" -> if (value.optBoolean("read")) "已读" else "未读"
        "star" -> if (value.optBoolean("starred")) "已星标" else "未星标"
        "position" -> value.optInt("percent", -1).takeIf { it >= 0 }?.let { "$it%" } ?: "阅读位置"
        "book" -> if (value.optBoolean("favorite")) "已收藏" else "在架"
        "queue", "favorites", "playlist" -> (value.optJSONArray("songs")?.length() ?: 0).toString() + " 首"
        "history" -> "最近播放"
        else -> "收藏记录"
    }
    return text + " · " + moment(item.modifiedMs)
}


@Composable
private fun DevicePanel(account: SyncAccount, busy: Boolean, submit: Submit) {
    val context = LocalContext.current.applicationContext
    var invite by remember { mutableStateOf<SyncInvite?>(null) }
    var inviteGrants by remember { mutableStateOf<Set<String>>(emptySet()) }
    var devices by remember { mutableStateOf<List<SyncDevice>>(emptyList()) }
    var reveal by remember { mutableStateOf(false) }
    var revoke by remember { mutableStateOf<String?>(null) }
    var detach by remember { mutableStateOf(false) }
    var recover by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var recoverGrants by remember { mutableStateOf<Set<String>>(emptySet()) }
    val current = invite
    LaunchedEffect(current) {
        if (current != null) {
            delay((current.expires * 1_000L - System.currentTimeMillis()).coerceIn(0, 900_000))
            invite = null
        }
    }

    Text("请把密钥另存到安全位置。只通过可信离线方式传给自己的设备。剪贴板可能跨设备共享。")
    OutlinedButton({ reveal = !reveal }, Modifier.fillMaxWidth(), enabled = !busy) {
        Text(if (reveal) "隐藏密钥" else "查看空间密钥")
    }
    if (reveal) {
        SecretText("空间密钥", account.secret)
    }
    if (account.owner) {
        Text("邀请另一台设备", style = MaterialTheme.typography.titleMedium)
        Text("先显式选择本次邀请允许的类别；新设备兑换时也必须选择完全相同的类别，否则服务端拒绝。一次码有效 15 分钟，生成新码会作废旧码。")
        for ((kind, label) in syncKinds) {
            FilterChip(
                selected = kind in inviteGrants,
                onClick = { inviteGrants = if (kind in inviteGrants) inviteGrants - kind else inviteGrants + kind },
                label = { Text(label) },
                enabled = !busy,
            )
        }
        Button({
            submit {
                invite = null
                invite = SyncPairing.invite(account, inviteGrants)
                "邀请已绑定所选类别并返回服务端确认；请只在受信任设备上输入。"
            }
        }, Modifier.fillMaxWidth(), enabled = !busy && inviteGrants.isNotEmpty()) { Text("生成一次性邀请码") }
        if (current != null) {
            SecretText("邀请码", current.code)
            Text("有效至 " + moment(current.expires * 1_000))
            Text("服务端确认的邀请范围：" + current.grants.mapNotNull { syncKinds[it] }.joinToString("、"))
        }
        TextButton({
            submit {
                SyncPairing.cancel(account)
                invite = null
                "已作废待用邀请。"
            }
        }, enabled = !busy) { Text("作废待用邀请码") }
    }
    HorizontalDivider()
    Text("设备使用随机编号，请在另一端核对。撤销会阻止后续访问，无法清除已下载的副本和密钥。")
    if (account.owner) {
        OutlinedButton({
            submit {
                devices = SyncPairing.list(account)
                revoke = null
                "已核对设备与服务端授权类别。"
            }
        }, Modifier.fillMaxWidth(), enabled = !busy) { Text("查询已配对设备") }
    } else {
        Text("普通成员不能查询其他设备的授权类别；仅可撤销/移除本机连接。")
    }
    for (device in devices) {
        val self = device.device == account.device
        Text(device.device + if (self) " · 本机" else if (device.owner) " · 管理设备" else " · 成员")
        Text("授权：" + device.grants.mapNotNull { syncKinds[it] }.joinToString("、") +
            if (device.legacy) "  ·  旧绑定（服务端保留原有九类兼容）" else "")
        if (!self && account.owner) {
            if (revoke == device.device) {
                Button({
                    submit {
                        SyncPairing.revoke(account, device.device)
                        devices = devices.filterNot { it.device == device.device }
                        revoke = null
                        "已按设备撤销这台设备。"
                    }
                }, enabled = !busy) { Text("确认撤销该成员") }
                TextButton({ revoke = null }, enabled = !busy) { Text("取消撤销") }
            } else {
                TextButton({ revoke = device.device }, enabled = !busy) { Text("撤销此设备") }
            }
        }
    }
    HorizontalDivider()
    OutlinedButton({ recover = !recover }, enabled = !busy) { Text("服务恢复后重新配对") }
    if (recover) {
        Text("使用同一空间的新 R- 恢复码或 M- 邀请码。保留本机内容和待办，重新选择范围后从头核对。请在自建服务上另行撤销旧设备。")
        Text("本次重新配对的授权类别（显式选择，不预选）")
        for ((kind, label) in syncKinds) {
            FilterChip(
                selected = kind in recoverGrants,
                onClick = { recoverGrants = if (kind in recoverGrants) recoverGrants - kind else recoverGrants + kind },
                label = { Text(label) },
                enabled = !busy,
            )
        }
        OutlinedTextField(
            code, { code = it.trim().uppercase().take(64) }, label = { Text("恢复码或邀请") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !busy,
        )
        Button({
            submit {
                SyncRuntime.recover(context, account, code, recoverGrants)
                recoverGrants = emptySet()
                "已重新配对，请确认同步范围。"
            }
        }, enabled = !busy && code.matches(syncCode) && !code.startsWith("O-")) { Text("恢复并重新核对") }
    }
    if (detach) {
        Text("移除会清除本机的同步密钥、授权和待办副本。不会删除各模块的本地资料。请先另存密钥。")
        Button({
            submit {
                SyncRuntime.disconnect(context, account, true)
                "已撤销本机并移除连接。"
            }
        }, enabled = !busy) { Text("撤销本机并移除") }
        TextButton({
            submit {
                SyncRuntime.disconnect(context, account, false)
                "已移除本机连接。请另行撤销服务端授权。"
            }
        }, enabled = !busy) { Text("仅移除本机，不撤销授权") }
        TextButton({ detach = false }, enabled = !busy) { Text("保留连接") }
    } else {
        TextButton({ detach = true }, enabled = !busy) { Text("移除本机连接") }
    }
}

@Composable
private fun SecretText(label: String, value: String) {
    val context = LocalContext.current
    var copied by remember(value) { mutableStateOf("") }
    Text(value, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
    TextButton({
        copied = try {
            val clip = ClipData.newPlainText(label, value).apply {
                description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
            }
            checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
            "已复制，请及时清除剪贴板。"
        } catch (_: Exception) {
            "复制失败，请手动输入。"
        }
    }) { Text("复制" + label) }
    if (copied.isNotEmpty()) Text(copied)
}
