package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.*
import site.litzs.pulse.widget.SourceSchedule

internal val LocalRssReader = staticCompositionLocalOf<(Context, Pairing?, FeedIndex?) -> ReaderRemote?> {
    { c, profile, index ->
        val bound = index?.takeIf { it.supports("inbox") } ?: PulseService.cachedFeeds(c)
        if (profile != null && bound != null && bound.belongsTo(c) && bound.supports("inbox") &&
            SourceSchedule.scope().isNotEmpty()) GatewayReader(c, profile, bound) else null
    }
}

@Composable
internal fun RssReaderHost(profile: Pairing?, index: FeedIndex?, close: () -> Unit) {
    val c = LocalContext.current.applicationContext
    val ticket = remember { RssRequests.generation.value }
    val gatewayFactory = LocalRssReader.current
    val gateway = remember(gatewayFactory, profile, index?.account) { gatewayFactory(c, profile, index) }
    var vault by remember { mutableStateOf<ReaderAccounts?>(null) }
    var locked by remember { mutableStateOf(false) }
    var accounts by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            vault = withContext(Dispatchers.IO) {
                val saved = ReaderAccounts.load(c)
                synchronized(RssRequests) {
                    if (saved.selected != null && saved.selected != ReaderSchedule.owner(c) && RssRequests.active(c, ticket))
                        ReaderSchedule.changed(c, saved.selected)
                }
                saved
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            locked = true
            vault = ReaderAccounts()
        }
    }
    val saved = vault
    val login = saved?.login
    val remote = remember(login, gateway) {
        if (login != null) DirectReader.open(c, login, ticket) else gateway
    }
    val back = {
        if (remote != null && accounts) accounts = false else close()
    }
    Dialog(back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = if (accounts || remote == null) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        PanelSystemBars(lightTop = true)
        Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.TopCenter) {
            when {
                saved == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                accounts || remote == null -> ReaderAccountScreen(saved, ticket, locked, gateway != null, back) {
                    vault = it
                    accounts = false
                }
                else -> key(remote) {
                    val session = remember { ReaderSession(c, remote) }
                    DisposableEffect(session) {
                        RssIntegration.install(c, session)
                        onDispose { RssIntegration.uninstall(session) }
                    }
                    ReaderInbox(session, if (login == null) "网关" else login.user, close) { accounts = true }
                }
            }
        }
    }
}

@Composable
private fun ReaderAccountScreen(
    vault: ReaderAccounts, ticket: Long, locked: Boolean, gateway: Boolean,
    back: () -> Unit, changed: (ReaderAccounts) -> Unit,
) {
    val c = LocalContext.current.applicationContext
    val jobs = rememberCoroutineScope()
    var editing by remember { mutableStateOf(!gateway && vault.direct.isEmpty() && !locked) }
    var service by remember { mutableStateOf(ReaderService.Fresh) }
    var address by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    // Never place credentials in a saved state Bundle.
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<ReaderLogin?>(null) }
    fun save(accounts: suspend () -> ReaderAccounts) {
        if (busy != null || locked) return
        message = ""
        busy = jobs.launch {
            try {
                val next = withContext(Dispatchers.IO) {
                    val value = accounts()
                    currentCoroutineContext().ensureActive()
                    value.save(c, ticket)
                    value
                }
                password = ""
                if (RssRequests.active(c, ticket)) changed(next)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                message = "请填写 HTTPS 站点地址、用户名和 API 密码，最多保存 8 个账号"
            } catch (e: Exception) {
                message = if (e is java.io.IOException) rssMessage(e) else "未能验证或加密保存账号，原配置已保留"
            } finally {
                busy = null
            }
        }
    }
    val enabled = busy == null
    Column(Modifier.widthIn(max = 600.dp).fillMaxSize().verticalScroll(rememberScrollState())
        .padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tool(Mark.BACK, "返回订阅", click = back)
            Column {
                Strong("阅读账号", 24, Navy)
                Small("Read You · Litz", Tide)
            }
        }
        if (locked) Notice("无法解锁本机阅读凭据，原记录已保留。请解锁设备后重新打开。", true)
        if (gateway) {
            PanelBox(click = if (enabled && !locked) ({ save { vault.copy(selected = null) } }) else null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Badge(Mark.SERVER, Tide, SoftSea)
                    Column(Modifier.weight(1f)) {
                        Strong("使用网关订阅")
                        Small("沿用当前设备绑定和 FreshRSS 账号")
                    }
                    Glyph(if (vault.selected == null) Mark.DONE else Mark.NEXT, Tide)
                }
            }
        } else Notice("网关尚未提供阅读服务。可以先读取订阅状态，或在这里直连 FreshRSS。")
        for (entry in vault.direct) {
            PanelBox(pad = 14) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable(enabled = enabled) { save { vault.copy(selected = entry.id) } }
                        .padding(vertical = 8.dp)) {
                        Strong(entry.user)
                        Small(if (entry.service == ReaderService.Local) "本地订阅" else
                            entry.service.title + " · " + entry.endpoint.removeSuffix("/api/greader.php"))
                    }
                    if (vault.login == entry) Glyph(Mark.DONE, Tide, 19.dp, "使用中")
                    if (entry.service != ReaderService.Local) IconButton({
                        service = entry.service
                        address = if (entry.service == ReaderService.Fresh) entry.endpoint.removeSuffix("/api/greader.php")
                            else entry.endpoint
                        user = entry.user
                        password = ""
                        editing = true
                    }, enabled = enabled) { Glyph(Mark.EDIT, Tide, 20.dp, "重新登录") }
                    IconButton({ removing = entry }, enabled = enabled) {
                        Glyph(Mark.CLOSE, Copper, 20.dp, "移除登录")
                    }
                }
            }
        }
        if (!editing && !locked && vault.direct.size < 8) {
            OutlinedButton({
                address = ""; user = ""; password = ""; editing = true
            }, Modifier.fillMaxWidth(), enabled = enabled) { Text("添加阅读账号") }
        }
        if (editing) PanelBox {
            val local = service == ReaderService.Local
            Strong("添加阅读账号", 18)
            Spacer(Modifier.height(8.dp))
            Options(ReaderService.entries.map { it.title }, service.ordinal) { i ->
                if (enabled && service.ordinal != i) {
                    service = ReaderService.entries[i]
                    address = ""
                    user = ""
                    password = ""
                    message = ""
                }
            }
            Spacer(Modifier.height(6.dp))
            Small(when (service) {
                ReaderService.Local -> "无需绑定服务器。自行添加或导入订阅，手机直接访问所选来源，阅读状态只保存在本机。"
                ReaderService.Fresh -> "使用同一个 FreshRSS 账号，即可接续原阅读器的订阅、已读和星标。两款应用仍可分别使用。"
                ReaderService.Google -> "填写兼容 Google Reader 的 API 根地址，需支持 ClientLogin、文章列表和标签操作。"
                ReaderService.Fever -> "填写完整的 Fever API 地址。Fever 支持同步文章与标记，订阅管理需在原服务完成。"
            }, lines = 4)
            Spacer(Modifier.height(12.dp))
            if (!local) OutlinedTextField(address, { address = it.take(2048) }, Modifier.fillMaxWidth(),
                enabled = enabled, label = { Text(if (service == ReaderService.Fresh) "HTTPS 站点或 API 地址" else "HTTPS API 地址") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(user, { user = it.take(256) }, Modifier.fillMaxWidth(),
                enabled = enabled, label = { Text(if (local) "本地账号名" else "用户名") }, singleLine = true)
            if (!local) OutlinedTextField(password, { password = it.take(4096) }, Modifier.fillMaxWidth(),
                enabled = enabled, label = { Text("API 密码") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Spacer(Modifier.height(12.dp))
            Small(when {
                local -> "同名账号会打开已有的本机资料。"
                service == ReaderService.Fresh -> "在 FreshRSS 的个人设置里设置 API 密码并开启 API 访问。验证后仅加密保存登录授权，不保存密码。"
                else -> "验证后仅加密保存 API 授权，不保存明文密码。"
            }, lines = 4)
            Spacer(Modifier.height(12.dp))
            if (enabled) Button({
                save {
                    val login = DirectReader.connect(address, user, password, { RssRequests.active(c, ticket) },
                        { RssRequests.direct(c, ticket, it) }, service)
                    vault.withLogin(login)
                }
            }, Modifier.fillMaxWidth(), enabled = user.isNotBlank() && (local || address.isNotBlank() && password.isNotEmpty())) {
                Text(if (local) "打开本地账号" else "验证并使用")
            }
        }
        if (!enabled) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton({ busy?.cancel() }) { Text("取消连接") }
        }
        if (message.isNotEmpty()) Notice(message, true)
        Small("各账号独立保存离线文章、排版和本机简报。切换阅读账号不会更改订阅维护的绑定或抓取计划。", lines = 4)
    }
    removing?.let { login ->
        AlertDialog({ removing = null }, title = { Text("移除这份登录？") },
            text = { Text("只移除本机凭据，文章、排版与待同步标记留在此账号。再次登录后可继续使用。") },
            confirmButton = {
                TextButton({ removing = null; save { vault.without(login.id) } }) { Text("移除登录") }
            }, dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
