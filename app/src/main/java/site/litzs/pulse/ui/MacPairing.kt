package site.litzs.pulse.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import site.litzs.pulse.data.*

@Composable
internal fun MacPairingEntry(settings: SettingsState) {
    val revision by ServiceProfile.revision.collectAsState()
    val binding by ServiceProfile.bindingRevision.collectAsState()
    val routes = remember(revision) { ServiceProfile.routes }
    val app = LocalContext.current.applicationContext
    val owner = rememberDesktopBookOwner()
    val link = remember(settings.pairing, settings.servicesReady, routes, binding, owner) {
        MacLink.from(settings, owner?.let { DesktopBookAccess.bound(app, it) })
    }
    var open by remember(link) { mutableStateOf(false) }
    Shortcut(
        Mark.PC, "连接 Mac 或 Windows",
        if (link == null) "先在连接设置中配对" else "选择电脑能读取的内容，或仅申请书籍",
        Tide, SoftSea,
    ) { open = true }
    if (open) MacPairingDialog(link, { open = false })
}

internal fun macClip(edge: String, code: String): ClipData {
    val payload = edge + "\n" + code.chunked(4).joinToString("-")
    return ClipData.newPlainText("Litz 电脑配对", payload).apply {
        description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
}

@Composable
internal fun MacPairingDialog(
    link: MacLink?,
    close: () -> Unit,
    copy: ((ClipData) -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(link) { mutableStateOf<MacStatus?>(null) }
    var action by remember(link) { mutableStateOf<MacAction?>(if (link == null) null else MacAction.STATUS) }
    var warning by remember(link) { mutableStateOf("") }
    var hint by remember(link) { mutableStateOf("") }
    var selectedGrants by remember(link) {
        mutableStateOf(emptySet<MacGrant>())
    }
    var booksOnly by remember(link) { mutableStateOf(false) }
    var music by remember(link) { mutableStateOf(false) }
    var firstStatus by remember(link) { mutableStateOf(true) }
    var edited by remember(link) { mutableStateOf(false) }
    var revokeTarget by remember(link) { mutableStateOf<String?>(null) }
    var confirmRevoke by remember(link) { mutableStateOf<String?>(null) }
    var now by remember(link) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    val leave by rememberUpdatedState(close)
    fun acceptOffer(latest: MacStatus) {
        if (firstStatus && !edited && selectedGrants.isEmpty() && !booksOnly) {
            selectedGrants = latest.pairDefaults
            music = latest.pairMusic && MacGrant.NETEASE in selectedGrants
        }
        firstStatus = false
        val kept = selectedGrants.filterTo(mutableSetOf()) { it in latest.supported && it.wire !in latest.unsupported }
        if (MacGrant.MONITOR !in kept) kept.removeAll { it.requiresMonitor }
        selectedGrants = kept
        if (MacGrant.NETEASE !in kept || !latest.pairMusic) music = false
        if (!latest.bookRequests) booksOnly = false
    }
    fun chooseGrant(grant: MacGrant, checked: Boolean) {
        edited = true
        selectedGrants = if (checked) selectedGrants + grant else selectedGrants - grant
        if (grant == MacGrant.NETEASE && !checked) music = false
    }
    fun applyTicketStatus(held: MacStatus, latest: MacStatus) {
        acceptOffer(latest)
        val check = macCheckTicket(held, latest)
        status = check.status
        warning = ""
        hint = ""
        when (check.outcome) {
            MacTicketOutcome.PENDING -> Unit
            MacTicketOutcome.GONE -> hint =
                "当前配对码已使用、失效或已撤销；请查看设备列表核对，不会仅凭状态推断已连接。"
            MacTicketOutcome.UNKNOWN -> warning =
                "服务器未提供当前待用码的票据编号，无法确认是否已使用、失效或撤销；不会自动作废其他待用码，请查看设备列表核对。"
        }
    }
    DisposableEffect(link, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                status = null
                leave()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Only one user-triggered operation is in flight. A dropped response is never
    // replayed automatically; the explicit status query recovers server truth.
    LaunchedEffect(link, action) {
        val op = action ?: return@LaunchedEffect
        if (link == null) return@LaunchedEffect
        hint = ""
        warning = ""
        val selected = selectedGrants.toSet()
        val target = revokeTarget
        confirmRevoke = null
        val prior = status
        val actionNow = System.currentTimeMillis() / 1000L
        val active = prior?.takeIf { it.code != null && it.expiresAt > actionNow }
        val replaceId = if (op == MacAction.ISSUE) active?.ticketId else null
        val cancelId = if (op == MacAction.CANCEL) active?.ticketId else null
        if (op == MacAction.CANCEL && active == null) {
            warning = "当前没有可定位的待用作废票据；不会默认作废其他待用码，请刷新状态核对。"
            revokeTarget = null
            action = null
            return@LaunchedEffect
        }
        // Another phone may issue a code after our last poll. Even a previous
        // count of one cannot make a server-wide cancellation safe.
        if (op == MacAction.CANCEL && cancelId == null) {
            warning = "无法只作废当前配对码：服务器未提供票据编号，不会默认作废其他待用码。请刷新状态或等待到期。"
            revokeTarget = null
            action = null
            return@LaunchedEffect
        }
        try {
            val requestBooks = op == MacAction.ISSUE && booksOnly
            val requestMusic = op == MacAction.ISSUE && music && !booksOnly && MacGrant.NETEASE in selected
            if (requestBooks && (prior?.bookRequests != true || selected.isNotEmpty()))
                throw MacLinkFailure("请刷新后重新核对书籍申请能力")
            if (requestMusic && prior?.pairMusic != true)
                throw MacLinkFailure("请刷新后重新核对这台电脑的音乐授权。")
            val next = link.request(op, selected, target, replaceId = replaceId,
                ticketId = cancelId, booksOnly = requestBooks, pairMusic = requestMusic)
            now = System.currentTimeMillis() / 1000L
            when (op) {
                MacAction.REVOKE -> {
                    val removed = target
                    val old = status
                    val kept = old?.devices.orEmpty().filterNot { it.device == removed }
                    status = old?.let {
                        MacStatus(
                            enabled = kept.isNotEmpty() || it.pending > 0,
                            expiresAt = if (it.code == null) 0 else it.expiresAt,
                            code = it.code,
                            grants = it.grants,
                            devices = kept,
                            pending = it.pending,
                            legacy = it.legacy && kept.any { d -> d.legacy },
                            supported = it.supported,
                            bookRequests = it.bookRequests,
                            pairMusic = it.pairMusic,
                            issuedMusic = it.issuedMusic,
                            unsupported = it.unsupported,
                            revoked = next.revoked,
                            revokedFor = removed,
                            ticketId = it.ticketId,
                            pendingIds = it.pendingIds,
                            cancelled = it.cancelled,
                        )
                    } ?: MacStatus(false, 0, revoked = next.revoked, revokedFor = removed)
                    hint = if (next.revoked == true) {
                        "已按设备撤销只读访问，其他设备授权不受影响。"
                    } else {
                        "服务器未找到这台设备的有效授权（可能已被撤销）。"
                    }
                }
                MacAction.ISSUE -> {
                    val old = prior
                    val oldPending = old?.pending ?: 0
                    val pending = when {
                        old == null -> 1
                        replaceId != null -> oldPending.coerceAtLeast(1)
                        else -> oldPending + 1
                    }.coerceAtMost(49)
                    val oldIds = old?.pendingIds
                    val pendingIds: Set<String>? = if (oldIds != null && next.ticketId != null) {
                        buildSet<String> {
                            addAll(oldIds)
                            if (replaceId != null) remove(replaceId)
                            add(next.ticketId)
                        }
                    } else {
                        null
                    }
                    status = MacStatus(
                        enabled = old?.enabled ?: false,
                        expiresAt = next.expiresAt,
                        code = next.code,
                        grants = next.grants,
                        devices = old?.devices.orEmpty(),
                        pending = pending,
                        legacy = old?.legacy == true,
                        supported = next.supported,
                        bookRequests = next.bookRequests,
                        pairMusic = old?.pairMusic == true && MacGrant.NETEASE in next.supported &&
                            MacGrant.NETEASE.wire !in next.unsupported,
                        issuedMusic = next.issuedMusic,
                        unsupported = next.unsupported,
                        ticketId = next.ticketId,
                        pendingIds = pendingIds,
                    )
                    hint = when {
                        replaceId != null && next.ticketId != null ->
                            "已原子替换当前待用配对码；其他待用码不受影响。"
                        replaceId != null ->
                            "新配对码已生成；服务器未提供替换票据编号，请核对设备列表。"
                        oldPending > 0 ->
                            "配对码已生成；未替换已有待用码，旧码仍可能有效，请核对设备列表。"
                        old?.pendingIds != null && next.ticketId != null ->
                            "配对码已生成；服务端已确认只授予所选类别。"
                        else ->
                            "配对码已生成；旧服务未提供票据编号，新码不会自动作废旧待用码。"
                    }
                }
                MacAction.CANCEL -> {
                    val old = prior
                    val count = next.cancelled ?: 0
                    if (old == null) {
                        status = next
                    } else {
                        checkNotNull(cancelId)
                        val remaining = (old.pending - maxOf(count, 1)).coerceAtLeast(0)
                        val pendingIds = old.pendingIds?.minus(cancelId)
                        status = MacStatus(
                            enabled = old.devices.isNotEmpty() || old.legacy || remaining > 0,
                            expiresAt = 0,
                            devices = old.devices,
                            pending = remaining,
                            legacy = old.legacy,
                            supported = old.supported,
                            bookRequests = old.bookRequests,
                            pairMusic = old.pairMusic,
                            unsupported = old.unsupported,
                            pendingIds = pendingIds,
                            cancelled = count,
                        )
                        hint = when {
                            count > 1 -> "服务器已作废 $count 张待用票据；请查看设备列表核对其他待用码。"
                            count > 0 -> "已作废当前配对码（仅此码）；其他待用码不受影响。"
                            else -> "当前配对码此前已使用、失效或撤销；未改动其他待用码，请查看设备列表。"
                        }
                    }
                }
                MacAction.STATUS -> {
                    if (active != null) applyTicketStatus(active, next) else {
                        acceptOffer(next)
                        status = next
                    }
                }
                MacAction.DEVICES -> {
                    status = next
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warning = (e as? MacLinkFailure)?.hint
                ?: "未能确认当前状态，请检查网络后重新查询。"
        } finally {
            revokeTarget = null
            action = null
        }
    }

    // Poll only while this secure dialog holds a pending code, not on startup,
    // in the background, or on each return to the Connection screen.
    LaunchedEffect(status) {
        val ends = status?.takeIf { it.code != null }?.expiresAt ?: return@LaunchedEffect
        while (now < ends) {
            delay(1000L)
            now = System.currentTimeMillis() / 1000L
        }
    }
    LaunchedEffect(link, action, status) {
        val issued = status ?: return@LaunchedEffect
        if (link == null || action != null || issued.code == null || issued.expiresAt <= 0L) {
            return@LaunchedEffect
        }
        while (now < issued.expiresAt) {
            delay((issued.expiresAt - now).coerceIn(1L, 8L) * 1000L)
            val checkedNow = System.currentTimeMillis() / 1000L
            now = checkedNow
            if (checkedNow < issued.expiresAt) {
                try {
                    val latest = link.request(MacAction.STATUS)
                    applyTicketStatus(issued, latest)
                    return@LaunchedEffect
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep the clock running even if a status check times out.
                }
            }
        }
        if (issued.code != null) {
            status = issued.expiredTicket()
            hint = "配对码已过期、失效或已使用；请重新生成或查看设备列表核对。"
        }
    }

    val current = status
    val busy = action != null
    val pending = current != null && current.code != null && current.expiresAt > now
    val code = current?.code?.takeIf { pending }
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(28.dp), color = Panel) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Mark.PC, Tide, SoftSea)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Strong("连接 Mac 或 Windows", 20)
                        val title = when {
                            current == null -> "桌面端只读"
                            current.devices.size == 1 -> "已授权一台电脑"
                            current.devices.size > 1 -> "已授权 ${current.devices.size} 台设备"
                            current.legacy -> "旧绑定保留原只读范围"
                            current.pairMusic -> "按电脑分别授权"
                            else -> "桌面端只读"
                        }
                        Small(title, Tide)
                    }
                    TextButton(onClick = close) { Text("完成") }
                }
                if (link == null) {
                    Text("先在连接设置中配对这部手机，再为电脑生成一次性配对码。", color = Print)
                } else {
                    Text("每台电脑的权限单独保存，撤销只影响指定设备。核对下方选项后，点生成配对码才会签发。",
                        color = Quiet)
                    if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    if (warning.isNotBlank()) {
                        Text(warning, color = Copper)
                        OutlinedButton({ action = MacAction.STATUS }, Modifier.fillMaxWidth()) { Text("重新查询") }
                    }
                    Text("读取权限", color = Print,
                        fontWeight = FontWeight.SemiBold)
                    if (current != null && (current.pairDefaults.isNotEmpty() || selectedGrants.isNotEmpty() || booksOnly)) {
                        if (!edited && selectedGrants.isNotEmpty() && current.code == null)
                            Small("已按当前网关建议预选，可以逐项修改或清空。", lines = 3)
                        TextButton({
                            edited = true
                            selectedGrants = emptySet()
                            music = false
                            booksOnly = false
                        }, enabled = !busy) { Text("清空选择") }
                    }
                    if (current?.bookRequests == true) {
                        val choose = !busy && selectedGrants.isEmpty()
                        Row(Modifier.fillMaxWidth().clickable(enabled = choose) { edited = true; booksOnly = !booksOnly },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(booksOnly, { edited = true; booksOnly = it }, enabled = choose)
                            Text("只申请书籍", color = Print)
                        }
                        Small("仅配对电脑，不授予任何只读数据。电脑发起申请后，仍须在书房单独批准一本原书。", lines = 4)
                    }
                    for (grant in MacGrant.entries) {
                        if (grant == MacGrant.FLOW && current?.supported?.contains(grant) != true) continue
                        val checked = grant in selectedGrants
                        val selectable = !busy && !booksOnly && current != null && grant in current.supported &&
                            grant.wire !in current.unsupported && when (grant) {
                            MacGrant.DETAILS, MacGrant.PROCESSES, MacGrant.FLOW -> MacGrant.MONITOR in selectedGrants
                            MacGrant.MONITOR -> MacGrant.DETAILS !in selectedGrants &&
                                MacGrant.PROCESSES !in selectedGrants && MacGrant.FLOW !in selectedGrants
                            else -> true
                        }
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = selectable) {
                                chooseGrant(grant, !checked)
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, { chooseGrant(grant, it) }, enabled = selectable)
                            Text(grant.title + "  ·  " + grant.wire, color = Print)
                        }
                        if (grant == MacGrant.NETEASE && current?.pairMusic == true) {
                            val available = selectable && checked
                            Column(Modifier.fillMaxWidth().padding(start = 12.dp)) {
                                Row(Modifier.fillMaxWidth().toggleable(
                                    value = music, enabled = available, role = Role.Checkbox,
                                    onValueChange = { edited = true; music = it },
                                ), verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(music, onCheckedChange = null, enabled = available)
                                    Text("网易云播放、搜歌和飞牛入库", color = Print)
                                }
                                Small("需先勾选网易云读取。允许这台电脑使用现有授权播放和搜歌，并提交飞牛入库任务。仅此电脑有效，手机换绑后失效。",
                                    lines = 8)
                            }
                        }
                    }
                    Small("节点管理（nodes）当前没有桌面接口，不支持授权；未选中的类别不会被授予。", lines = 3)
                    if (current != null) {
                        if (current.devices.isNotEmpty()) {
                            Strong("已授权设备", 16, Tide)
                            for (device in current.devices) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(if (device.legacy) "旧绑定" else device.device,
                                            fontFamily = FontFamily.Monospace, color = Print)
                                        Small(device.label, lines = 12)
                                    }
                                    if (confirmRevoke == device.device) {
                                        TextButton({ confirmRevoke = null }, enabled = !busy) { Text("保留连接") }
                                        Button({
                                            revokeTarget = device.device
                                            action = MacAction.REVOKE
                                        }, enabled = !busy,
                                            colors = ButtonDefaults.buttonColors(containerColor = Copper)) {
                                            Text("确认撤销")
                                        }
                                    } else {
                                        TextButton({ confirmRevoke = device.device }, enabled = !busy) {
                                            Text("撤销此设备", color = Copper)
                                        }
                                    }
                                }
                                if (confirmRevoke == device.device) {
                                    Small("撤销后该设备令牌无法再读取；其他设备与手机绑定不受影响。", Copper, lines = 3)
                                }
                            }
                        }
                        if (current.legacy) Small("旧绑定保留原只读能力（monitor/usage/unread）；不会自动获得网易云读取。", lines = 3)
                        if (pending) {
                            val seconds = current.expiresAt - now
                            Surface(color = SoftSea, shape = RoundedCornerShape(18.dp)) {
                                Column(Modifier.fillMaxWidth().padding(14.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Small("配对码剩余 " + (seconds / 60) + " 分 " + (seconds % 60) + " 秒", Tide)
                                    if (code != null) {
                                        Text(code.chunked(4).joinToString(" "), color = Print,
                                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                                            fontSize = 20.sp, lineHeight = 28.sp, textAlign = TextAlign.Center)
                                        Text(link.edge, color = Quiet, fontSize = 14.sp, textAlign = TextAlign.Center)
                                        Small(if (current.grants.isEmpty()) "只申请书籍，原书仍需单独批准"
                                            else "本次邀请授权：" + current.grants.joinToString("、") { it.title },
                                            Tide, lines = 8)
                                        if (current.issuedMusic) Small("已确认本次授权包含播放、搜歌和飞牛入库。", Tide, lines = 3)
                                    } else {
                                        Text("配对码只展示一次。若未保存，可重新生成。", color = Print)
                                    }
                                }
                            }
                        }
                        if (code != null) {
                            Small("在电脑打开「设备监控」。已连接的电脑先刷新，在「服务器只读监控」点「更换授权」。首次连接点「连接服务器」。",
                                lines = Int.MAX_VALUE)
                            Small("选择「手机配对码」，填入地址和配对码，核对两端所选的只读范围一致。请勿转发配对码。",
                                lines = Int.MAX_VALUE)
                            Button({
                                hint = try {
                                    val clip = macClip(link.edge, code)
                                    if (copy != null) copy(clip)
                                    else checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                                    "地址和配对码已复制"
                                } catch (_: Exception) {
                                    "无法复制，请在电脑上手动输入。"
                                }
                            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("复制地址和配对码") }
                        }
                        val canIssue = !busy && if (booksOnly)
                            current.bookRequests && selectedGrants.isEmpty()
                        else selectedGrants.isNotEmpty() && selectedGrants.hasGrantDependencies() &&
                            selectedGrants.all { it in current.supported && it.wire !in current.unsupported } &&
                            (!music || current.pairMusic && MacGrant.NETEASE in selectedGrants)
                        if (!link.canIssue) {
                            Text("电脑配对当前只支持 /pulse-edge 地址。请先确认服务器路径，已有授权仍可撤销。", color = Copper)
                        } else if (current.pending == 0 && code == null) {
                            Button({
                                action = MacAction.ISSUE
                            }, Modifier.fillMaxWidth(), enabled = canIssue) {
                                Text("生成配对码")
                            }
                            Small("每台电脑单独授权。配对码 15 分钟内有效，只能用一次。", lines = 3)
                        } else if (code == null || current.ticketId != null) {
                            Button({
                                action = MacAction.ISSUE
                            }, Modifier.fillMaxWidth(), enabled = canIssue) {
                                Text("重新生成配对码")
                            }
                            if (code != null) {
                                Small("重新生成后，当前码立即失效。其他设备的配对码不受影响。", lines = 3)
                            } else {
                                Small("15 分钟内有效，仅可使用一次；当前待用码未在本机保存，新码不会作废已有待用码，请核对设备列表。", lines = 4)
                            }
                        } else {
                            Small("服务器暂不支持单独替换。请等当前码过期后再生成。", lines = 3)
                        }
                        TextButton({ action = MacAction.STATUS }, enabled = !busy) { Text("刷新授权状态") }
                        if (pending) {
                            OutlinedButton({ action = MacAction.CANCEL }, Modifier.fillMaxWidth(), enabled = !busy) {
                                Text("作废配对码")
                            }
                            if (current.ticketId == null) {
                                Small("服务器或旧票据未提供票据编号，无法只作废当前码；不会默认作废其他待用码，请等待到期或更新服务端后重试。",
                                    Copper, lines = 3)
                            }
                        }
                        if (current.revokedFor != null && current.revoked == true) {
                            Text("已撤销：" + current.revokedFor, color = Tide)
                        }
                    } else {
                        Button({
                            action = MacAction.STATUS
                        }, Modifier.fillMaxWidth(), enabled = !busy) { Text("查询授权状态") }
                    }
                    if (hint.isNotBlank()) Text(hint, color = Tide)
                }
            }
        }
    }
}

private fun MacStatus.expiredTicket(): MacStatus {
    val removed = ticketId
    val remaining = (pending - 1).coerceAtLeast(0)
    return MacStatus(
        enabled = devices.isNotEmpty() || legacy || remaining > 0,
        expiresAt = 0,
        code = null,
        grants = emptySet(),
        devices = devices,
        pending = remaining,
        legacy = legacy,
        supported = supported,
        bookRequests = bookRequests,
        pairMusic = pairMusic,
        unsupported = unsupported,
        revoked = revoked,
        revokedFor = revokedFor,
        ticketId = null,
        pendingIds = pendingIds?.let { if (removed != null) it - removed else it },
    )
}
