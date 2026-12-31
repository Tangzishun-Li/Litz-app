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
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.*
import site.litzs.pulse.widget.SourceSchedule

internal val LocalRssReader = staticCompositionLocalOf<(Context, Pairing?, FeedIndex?) -> ReaderRemote?> {
    { c, profile, index ->
        val bound = PulseService.readerIndex(c) ?: index?.takeIf { it.readableBy(c) && it.belongsTo(c) }
        if (profile != null && bound != null) GatewayReader(c, profile, bound) else null
    }
}

internal enum class ReaderStart { Inbox, Resume, Accounts, Sync, Style, Gestures, Cards }

// Instrumentation supplies an offline response factory for synthetic articles and pictures.
internal val LocalReaderResources = staticCompositionLocalOf<okhttp3.Call.Factory?> { null }

@Composable
internal fun RssReaderHost(
    profile: Pairing?, index: FeedIndex?, start: ReaderStart = ReaderStart.Inbox,
    embedded: Boolean = false, initialBrief: BriefDocument? = null,
    onBriefOpen: () -> Unit = {}, initialArticle: String? = null,
    onArticleOpen: () -> Unit = {}, homeArticle: HomeUpdateTarget.Article? = null,
    onHomeArticleOpen: () -> Unit = {}, close: () -> Unit,
) {
    val c = LocalContext.current.applicationContext
    val ticket by RssRequests.reading.generation.collectAsState()
    if (!Part.READ_YOU.enabled(c)) return
    key(ticket, profile, start) {
        ReaderRoute(c, ticket, profile, index, start, embedded, initialBrief, onBriefOpen,
            initialArticle, onArticleOpen, homeArticle, onHomeArticleOpen, close)
    }
}

@Composable
private fun ReaderRoute(
    c: Context, ticket: Long, profile: Pairing?, index: FeedIndex?, start: ReaderStart,
    embedded: Boolean, initialBrief: BriefDocument?, onBriefOpen: () -> Unit,
    initialArticle: String?, onArticleOpen: () -> Unit,
    homeArticle: HomeUpdateTarget.Article?, onHomeArticleOpen: () -> Unit, close: () -> Unit,
) {
    val gatewayFactory = LocalRssReader.current
    var connected by remember { mutableStateOf<FeedIndex?>(null) }
    var vault by remember { mutableStateOf<ReaderAccounts?>(null) }
    var locked by remember { mutableStateOf(false) }
    var accounts by remember { mutableStateOf(start == ReaderStart.Accounts) }
    var syncFirst by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            vault = withContext(Dispatchers.IO) {
                val saved = ReaderAccounts.load(c)
                synchronized(RssRequests) {
                    if (saved.selected != null && saved.selected != ReaderSchedule.owner(c) && RssRequests.reading.active(c, ticket))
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
    if (saved == null) {
        if (embedded) LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val login = saved.login
    // A maintenance account switch must never tear down a direct or local reading session.
    val gateway = if (login == null || accounts) {
        val binding by SourceSchedule.bindingRevision.collectAsState()
        remember(gatewayFactory, binding, connected, index?.account) { gatewayFactory(c, profile, connected ?: index) }
    } else null
    val remote = if (login == null) gateway else remember(login, ticket) { DirectReader.open(c, login, ticket) }
    var accountsFromInbox by remember(remote) { mutableStateOf(false) }
    val inboxProfile = profile?.takeIf {
        !locked && saved.selected == null && (start == ReaderStart.Inbox || start == ReaderStart.Resume)
    }
    val docked = embedded && start == ReaderStart.Inbox && Destination.READ_YOU in LocalDock.current
    val inboxBack = if (docked) null else close
    if (!accounts && remote == null && inboxProfile != null) {
        val first: @Composable () -> Unit = {
            ReaderWelcome(c, inboxProfile, ticket, inboxBack, { accounts = true }) {
                syncFirst = true
                connected = it
            }
        }
        if (embedded) first() else ReaderWindow(close, secure = false, content = first)
        return
    }
    // Swiping to an unconfigured tab must not put a modal over the whole rail.
    // The credential form itself still belongs to a separate secure window.
    if (docked && !accounts && (remote == null || locked)) {
        Box(Modifier.fillMaxSize().background(Paper), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Badge(Mark.NOTE, Foam, Navy, 46.dp)
                if (locked) Strong("阅读账号已锁定", 16)
                Button({ accounts = true }) { Text("阅读账号") }
            }
        }
        return
    }
    // Keep the existing reader below its secure account window. A new binding or login
    // disposes that session and its navigation before any new account can be displayed.
    if (remote != null && !locked && (!accounts || accountsFromInbox)) key(remote, saved) {
        val resources = LocalReaderResources.current
        val session = remember(resources) { ReaderSession(c, remote, resources) }
        DisposableEffect(session) {
            if (RssRequests.reading.active(c, ticket)) {
                RssIntegration.install(c, session)
                // The first gateway bind can complete after the app's startup reconciliation.
                if (session.gateway) ReaderSchedule.reconcile(c)
            }
            onDispose { RssIntegration.uninstall(session) }
        }
        if (start == ReaderStart.Inbox || start == ReaderStart.Resume) {
            val inbox: @Composable () -> Unit = {
                ReaderInbox(session, login?.user ?: "网关", inboxBack, embedded, start == ReaderStart.Resume,
                    syncFirst, { syncFirst = false }, { accountsFromInbox = true; accounts = true }, initialBrief, onBriefOpen,
                    initialArticle, onArticleOpen, homeArticle, onHomeArticleOpen)
            }
            if (embedded) Box(Modifier.fillMaxSize().background(Paper), contentAlignment = Alignment.TopCenter) {
                inbox()
            } else ReaderWindow(close, secure = false, content = inbox)
        } else {
            // A settings shortcut opens the local store only. It must not run an on-open sync.
            val scope = rememberCoroutineScope()
            val actions = remember { ReaderActions(session, scope) }
            val shelf by session.shelf.collectAsState()
            LaunchedEffect(session) { actions.start() }
            when {
                actions.failed -> AlertDialog(close, title = { Text("阅读设置暂不可用") },
                    text = { Text(actions.message) },
                    confirmButton = { TextButton(close) { Text("返回设置") } })
                !actions.ready -> Unit
                start == ReaderStart.Sync -> ReaderSyncSettings(actions, close)
                start == ReaderStart.Cards -> ReaderCardSettings(actions, shelf, close)
                else -> ReaderPreferences(shelf.style, actions, gestures = start == ReaderStart.Gestures, close = close)
            }
        }
    }
    if (accounts || remote == null || locked) {
        val back = {
            accountsFromInbox = false
            if (accounts && (docked || (!locked && start != ReaderStart.Accounts && (remote != null || inboxProfile != null))))
                accounts = false else close()
        }
        ReaderWindow(back, secure = true) {
            ReaderAccountScreen(saved, ticket, locked, gateway != null, profile, { connected = it }, back) {
                if (start == ReaderStart.Accounts) close()
                else {
                    vault = it
                    accountsFromInbox = false
                    accounts = false
                }
            }
        }
    }
}

/** No account switch or network request just because a paired phone opened the inbox. */
@Composable
private fun ReaderWelcome(
    c: Context, profile: Pairing, ticket: Long, back: (() -> Unit)?, accounts: () -> Unit,
    ready: (FeedIndex) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var request by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    Box(Modifier.fillMaxSize().background(Paper), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 660.dp).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (back != null) Tool(Mark.BACK, "返回上页", Navy, Paper, back)
                Strong("最新文章", 24, Navy, Modifier.weight(1f), lines = 2)
                Tool(Mark.SETTINGS, "阅读账号", Tide, SoftSea) { request?.cancel(); accounts() }
            }
            PanelBox(color = SoftSea, pad = 20) {
                Badge(Mark.NOTE, Foam, Navy, 46.dp)
                Spacer(Modifier.height(16.dp))
                Strong("读一读最近的订阅", 21, Navy)
                Spacer(Modifier.height(16.dp))
                if (request != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton({ request?.cancel() }) { Text("取消同步") }
                } else Button({
                    request = scope.launch {
                        error = ""
                        try {
                            val index = PulseService.readerFeeds(profile, c, ticket)
                            if (RssRequests.reading.active(c, ticket) && index.readableBy(c)) ready(index)
                            else error = "网关尚未提供文章阅读。可重试，或换用本地订阅和直连账号。"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = rssMessage(e)
                        } finally {
                            request = null
                        }
                    }
                }, Modifier.fillMaxWidth()) { Text(if (error.isEmpty()) "同步最近文章" else "重新同步") }
            }
            if (error.isNotBlank()) Notice(error, true)
            Shortcut(Mark.SERVER, "选择其他阅读账号") {
                request?.cancel()
                accounts()
            }
        }
    }
}

@Composable
private fun ReaderWindow(back: () -> Unit, secure: Boolean, content: @Composable () -> Unit) {
    ReturnDialog(back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        PanelSystemBars(lightTop = true)
        Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.TopCenter) {
            content()
        }
    }
}

@Composable
private fun ReaderAccountScreen(
    vault: ReaderAccounts, ticket: Long, locked: Boolean, gateway: Boolean,
    profile: Pairing?, connected: (FeedIndex) -> Unit,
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
    var committing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<ReaderLogin?>(null) }
    fun save(accounts: suspend () -> ReaderAccounts) {
        if (busy != null || locked) return
        message = ""
        busy = jobs.launch {
            try {
                val next = withContext(Dispatchers.IO) { accounts() }
                currentCoroutineContext().ensureActive()
                // Validation can be cancelled. Once credentials are written, the reader must
                // observe that exact login, even if the account window closes during the write.
                committing = true
                withContext(NonCancellable) {
                    if (next != vault) withContext(Dispatchers.IO) { next.save(c, ticket) }
                    password = ""
                    if (RssRequests.reading.active(c, ticket)) changed(next)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                message = "请填写 HTTPS 站点地址、用户名和 API 密码，最多保存 8 个账号"
            } catch (e: Exception) {
                message = if (e is java.io.IOException) rssMessage(e) else "未能验证或加密保存账号，原配置已保留"
            } finally {
                committing = false
                busy = null
            }
        }
    }
    val enabled = busy == null
    fun canReturnToList() = editing && (gateway || vault.direct.isNotEmpty())
    val stepBack: () -> Unit = {
        when {
            committing -> Unit
            !canReturnToList() -> back()
            else -> {
                busy?.cancel()
                address = ""
                user = ""
                password = ""
                message = ""
                editing = false
            }
        }
    }
    val editorBack = rememberLocalReturn(canReturnToList() || committing, commit = stepBack)
    Column(Modifier.widthIn(max = 600.dp).fillMaxSize().localReturn(editorBack).verticalScroll(rememberScrollState())
        .padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tool(Mark.BACK, if (canReturnToList()) "返回账号列表" else "返回订阅", click = stepBack)
            Strong("阅读账号", 24, Navy)
        }
        if (locked) Notice("无法解锁本机阅读凭据，原记录已保留。请解锁设备后重新打开。", true)
        if (gateway) {
            PanelBox(click = if (enabled && !locked) ({ save { vault.copy(selected = null) } }) else null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Badge(Mark.SERVER, Tide, SoftSea)
                    Strong("使用网关订阅", modifier = Modifier.weight(1f))
                    Glyph(if (vault.selected == null) Mark.DONE else Mark.NEXT, Tide)
                }
            }
        } else if (profile != null && !locked) {
            PanelBox(pad = 15) {
                Strong("沿用手机绑定的 FreshRSS")
                OutlinedButton({
                    message = ""
                    busy = jobs.launch {
                        try {
                            val index = PulseService.readerFeeds(profile, c, ticket)
                            if (RssRequests.reading.active(c, ticket) && index.readableBy(c)) connected(index)
                            else message = "当前网关尚未提供阅读服务，可以使用本地订阅或直连。"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = rssMessage(e)
                        } finally {
                            busy = null
                        }
                    }
                }, Modifier.fillMaxWidth(), enabled = enabled) { Text("读取网关订阅") }
            }
        }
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
                local -> "手机直接访问所选来源。同名账号会打开已有的本机资料。"
                service == ReaderService.Fresh -> "在 FreshRSS 的个人设置里设置 API 密码并开启 API 访问。验证后仅加密保存登录授权，不保存密码。"
                else -> "验证后仅加密保存 API 授权，不保存明文密码。"
            }, lines = 4)
            Spacer(Modifier.height(12.dp))
            if (enabled) Button({
                save {
                    val login = DirectReader.connect(address, user, password, { RssRequests.reading.active(c, ticket) },
                        { RssRequests.direct(c, ticket, it) }, service)
                    vault.withLogin(login)
                }
            }, Modifier.fillMaxWidth(), enabled = user.isNotBlank() && (local || address.isNotBlank() && password.isNotEmpty())) {
                Text(if (local) "打开本地账号" else "验证并使用")
            }
        }
        if (!enabled) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!committing) TextButton({ busy?.cancel() }) { Text("取消连接") }
        }
        if (message.isNotEmpty()) Notice(message, true)
    }
    removing?.let { login ->
        AlertDialog({ removing = null }, title = { Text("移除这份登录？") },
            text = { Text("只移除本机凭据，文章、排版与待同步标记留在此账号。再次登录后可继续使用。") },
            confirmButton = {
                TextButton({ removing = null; save { vault.without(login.id) } }) { Text("移除登录") }
            }, dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
