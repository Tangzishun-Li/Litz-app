package site.litzs.pulse.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import site.litzs.pulse.data.*

@Composable
internal fun MacPairingEntry(settings: SettingsState) {
    val revision by ServiceProfile.revision.collectAsState()
    val binding by ServiceProfile.bindingRevision.collectAsState()
    val modules by Part.revision.collectAsState()
    val app = LocalContext.current.applicationContext
    val owner = rememberDesktopBookOwner()
    // Dispose the entire flow on account, gateway or module changes, including work in flight.
    key(settings.pairing, settings.servicesReady, settings.localOnly, settings.fleetAuthEpoch,
        revision, binding, modules, owner) {
        val books = remember { owner?.takeIf { Part.READER.enabled(app) }?.let { DesktopBookAccess.bound(app, it) } }
        val link = remember { if (settings.localOnly) null else MacLink.from(settings, books) }
        val qr = remember { DeviceQrLink.from(app, settings, books) }
        val setup = when {
            settings.pairing == null -> "连接自己的服务器"
            !settings.servicesReady -> "重新读取原服务配置"
            else -> "服务地址与绑定"
        }
        var open by remember { mutableStateOf(false) }
        Surface(onClick = { open = true }, color = MaterialTheme.colorScheme.secondaryContainer,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().semantics {
                if (link == null) stateDescription = "请先$setup"
            }) {
            Row(Modifier.heightIn(min = 60.dp).padding(horizontal = 18.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(Mark.SCAN, Tide, 24.dp)
                Text("连接设备", Modifier.weight(1f), fontSize = 17.sp, lineHeight = 24.sp, color = Tide,
                    fontWeight = FontWeight.Bold)
                Glyph(Mark.NEXT, Tide, 17.dp)
            }
        }
        if (open) {
            val available = remember {
                MacGrant.entries.filterTo(mutableSetOf()) { grant -> grant.allowedByModule { it.enabled(app) } }
            }
            DeviceConnection(link, qr, close = { open = false }, enabledGrants = available, setup = setup)
        }
    }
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
    manageOnly: Boolean = false,
    enabledGrants: Set<MacGrant> = MacGrant.entries.toSet(),
) {
    val context = LocalContext.current
    var status by remember(link) { mutableStateOf<MacStatus?>(null) }
    var action by remember(link) { mutableStateOf<MacAction?>(if (link == null) null else MacAction.STATUS) }
    var warning by remember(link) { mutableStateOf("") }
    var hint by remember(link) { mutableStateOf("") }
    val choice = remember(link) { DeviceGrantChoice() }
    var expanded by remember(link) { mutableStateOf(manageOnly) }
    var revokeTarget by remember(link) { mutableStateOf<String?>(null) }
    var confirmRevoke by remember(link) { mutableStateOf<String?>(null) }
    var now by remember(link) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    val requests = rememberPairingRequests(link) {
        status = null
        close()
    }
    fun leave() {
        requests.close()
        status = null
        close()
    }
    fun MacStatus.availableGrants(): Set<MacGrant> {
        val allowed = supported.filterTo(mutableSetOf()) { it in enabledGrants && it.wire !in unsupported }
        if (MacGrant.MONITOR !in allowed) allowed.removeAll { it.requiresMonitor }
        return allowed
    }
    fun acceptOffer(latest: MacStatus) {
        choice.retain(latest.availableGrants(), latest.bookRequests, latest.pairMusic)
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
                "当前配对码已使用、失效或已撤销。请在已授权设备中核对。"
            MacTicketOutcome.UNKNOWN -> warning =
                "缺少票据编号，无法确认当前配对码是否有效。请核对已授权设备。"
        }
    }

    // Only one user-triggered operation is in flight. A dropped response is never
    // replayed automatically; the explicit status query recovers server truth.
    LaunchedEffect(link, action) {
        val op = action ?: return@LaunchedEffect
        if (link == null || !requests.start(coroutineContext.job)) return@LaunchedEffect
        hint = ""
        warning = ""
        val selected = choice.grants.toSet()
        val target = revokeTarget
        confirmRevoke = null
        val prior = status
        val actionNow = System.currentTimeMillis() / 1000L
        val active = prior?.takeIf { it.code != null && it.expiresAt > actionNow }
        val replaceId = if (op == MacAction.ISSUE) active?.ticketId else null
        val cancelId = if (op == MacAction.CANCEL) active?.ticketId else null
        if (op == MacAction.CANCEL && active == null) {
            warning = "当前配对码已失效。其他配对码未改动，请刷新状态。"
            revokeTarget = null
            action = null
            return@LaunchedEffect
        }
        // Another phone may issue a code after our last poll. Even a previous
        // count of one cannot make a server-wide cancellation safe.
        if (op == MacAction.CANCEL && cancelId == null) {
            warning = "缺少票据编号，无法只作废当前配对码。其他配对码未改动。"
            revokeTarget = null
            action = null
            return@LaunchedEffect
        }
        try {
            val requestBooks = op == MacAction.ISSUE && choice.booksOnly
            val requestMusic = op == MacAction.ISSUE && choice.music && !choice.booksOnly && MacGrant.NETEASE in selected
            if (op == MacAction.ISSUE && (manageOnly || prior == null ||
                !choice.valid(prior.availableGrants(), prior.bookRequests, prior.pairMusic)))
                throw MacLinkFailure("请重新核对设备权限。")
            if (requestBooks && (prior?.bookRequests != true || selected.isNotEmpty()))
                throw MacLinkFailure("请刷新后重新核对书籍申请能力")
            if (requestMusic && prior?.pairMusic != true)
                throw MacLinkFailure("请刷新后重新核对这台电脑的音乐授权。")
            val next = link.request(op, selected, target, replaceId = replaceId,
                ticketId = cancelId, booksOnly = requestBooks, pairMusic = requestMusic)
            ensureActive()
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
                            pairDefaults = it.pairDefaults,
                            issuedMusic = it.issuedMusic,
                            unsupported = it.unsupported,
                            revoked = next.revoked,
                            revokedFor = removed,
                            ticketId = it.ticketId,
                            pendingIds = it.pendingIds,
                            cancelled = it.cancelled,
                        )
                    } ?: MacStatus(false, 0, revoked = next.revoked, revokedFor = removed)
                    if (next.revoked != true) hint = "这台设备已无有效授权。"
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
                            "当前配对码已替换，其他配对码不受影响。"
                        replaceId != null ->
                            "服务器未确认替换结果，请核对已授权设备。"
                        oldPending > 0 ->
                            "其他待用配对码仍可能有效。"
                        else -> ""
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
                            pairDefaults = old.pairDefaults,
                            unsupported = old.unsupported,
                            pendingIds = pendingIds,
                            cancelled = count,
                        )
                        hint = when {
                            count > 1 -> "服务器已作废 $count 个配对码，请核对其他待用码。"
                            count > 0 -> "仅作废了当前配对码，其他配对码不受影响。"
                            else -> "当前配对码此前已使用、失效或撤销。其他配对码未改动。"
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
        if (!requests.start(coroutineContext.job, polling = true)) return@LaunchedEffect
        while (now < issued.expiresAt) {
            delay((issued.expiresAt - now).coerceIn(1L, 8L) * 1000L)
            val checkedNow = System.currentTimeMillis() / 1000L
            now = checkedNow
            if (checkedNow < issued.expiresAt) {
                try {
                    val latest = link.request(MacAction.STATUS)
                    ensureActive()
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
            hint = "配对码已过期、失效或已使用。请重新生成或核对已授权设备。"
        }
    }

    val current = status
    val busy = action != null
    val pending = current != null && current.code != null && current.expiresAt > now
    val code = current?.code?.takeIf { pending }
    PairingWindow(if (manageOnly) "已授权设备" else "手动配对码", ::leave) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        key(pending, current?.ticketId) {
            PairingBody {
                if (link == null) {
                    Text("请先在账号设置中配对这部手机。", color = Print)
                    return@PairingBody
                }
                if (warning.isNotBlank()) {
                    Text(warning, color = Copper)
                    OutlinedButton({ action = MacAction.STATUS }, Modifier.fillMaxWidth(), enabled = !busy) {
                        Text("重新查询")
                    }
                }
                if (hint.isNotBlank()) Text(hint, color = Tide)
                if (current == null) return@PairingBody
                if (!manageOnly && code != null) {
                    ManualInvitation(current, code, current.expiresAt - now, link.edge)
                    Button({
                        hint = try {
                            val clip = macClip(link.edge, code)
                            if (copy != null) copy(clip)
                            else checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                            "地址和配对码已复制"
                        } catch (_: Exception) {
                            "无法复制，请在电脑上手动输入。"
                        }
                    }, Modifier.fillMaxWidth().heightIn(min = 50.dp), enabled = !busy) { Text("复制地址和配对码") }
                    OutlinedButton({ action = MacAction.CANCEL }, Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        enabled = !busy) { Text("作废配对码") }
                    if (current.ticketId == null) {
                        Text("旧服务未提供票据编号，不能单独作废当前码。请等待到期。", color = Copper)
                    }
                }
                if (!manageOnly) {
                    val available = current.availableGrants()
                    val canIssue = !busy && choice.valid(available, current.bookRequests, current.pairMusic)
                    when {
                        !link.canIssue -> Text("此服务器路径仅可管理已有授权。", color = Copper)
                        available.isEmpty() && !current.bookRequests ->
                            Text("当前没有可授权的内容，请检查手机中已启用的功能。", color = Copper)
                        code != null && current.ticketId == null ->
                            Text("服务器暂不支持单独替换。请等当前码过期后再生成。", color = Copper)
                        else -> {
                            DeviceGrants(choice, available, current.bookRequests, !busy, current.pairDefaults,
                                current.pairMusic)
                            if (code != null) {
                                Text("重新生成后，当前码立即失效，其他配对码不受影响。", color = Copper)
                            } else if (current.pending > 0) {
                                Text("当前待用码未在本机保存，新码不会作废其他配对码。", color = Copper)
                            }
                            Button({ action = MacAction.ISSUE }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                enabled = canIssue) {
                                Text(if (current.pending == 0 && code == null) "生成配对码" else "重新生成配对码",
                                    fontSize = 16.sp)
                            }
                        }
                    }
                }
                if (current.revokedFor != null && current.revoked == true) {
                    Text("已撤销：" + current.revokedFor, color = Tide)
                }
                if (manageOnly && current.devices.isEmpty() && !current.legacy) {
                    Text("暂无已授权设备", color = Quiet)
                }
                if (!manageOnly && (current.devices.isNotEmpty() || current.legacy)) {
                    val count = when (current.devices.size) {
                        0 -> "旧绑定"
                        1 -> "已授权一台电脑"
                        else -> "已授权 ${current.devices.size} 台设备"
                    }
                    Surface(onClick = {
                        confirmRevoke = null
                        expanded = !expanded
                    }, enabled = !busy, color = Panel, shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.semantics { stateDescription = if (expanded) "已展开" else "已收起" }) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(count, Modifier.weight(1f), color = Print)
                            Glyph(if (expanded) Mark.DOWN else Mark.NEXT, Tide, 18.dp)
                        }
                    }
                }
                if (expanded) {
                    for (device in current.devices) {
                        AuthorizedDevice(device, confirmRevoke == device.device, !busy,
                            confirm = { confirmRevoke = if (it) device.device else null },
                            revoke = {
                                revokeTarget = device.device
                                action = MacAction.REVOKE
                            })
                    }
                    if (current.legacy) {
                        Text("旧绑定仅保留设备负载、AI 额度和 RSS 未读权限。", color = Quiet)
                    }
                }
                TextButton({ action = MacAction.STATUS }, Modifier.fillMaxWidth(), enabled = !busy) {
                    Text("刷新授权状态")
                }
            }
        }
    }
}

@Composable
private fun ManualInvitation(status: MacStatus, code: String, seconds: Long, edge: String) {
    Surface(color = SoftSea, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("配对码剩余 " + (seconds / 60) + " 分 " + (seconds % 60) + " 秒", color = Tide)
            Text(code.chunked(4).joinToString(" "), color = Print,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                fontSize = 20.sp, lineHeight = 28.sp, textAlign = TextAlign.Center)
            Text(edge, color = Print, fontSize = 15.sp, textAlign = TextAlign.Center)
            Text(if (status.grants.isEmpty()) "只申请书籍，原书仍需单独批准"
                else "本次邀请授权：" + status.grants.joinToString("、") { it.title.substringBefore("（") },
                color = Tide, textAlign = TextAlign.Center)
            if (status.issuedMusic) Text("已确认本次授权包含播放、搜歌和飞牛入库。", color = Tide)
        }
    }
    Text("打开电脑端的「设备监控」，点「连接设备」。已连接的电脑点「更换授权」。", color = Print)
    Text("在「手动配对」中选择「手机配对码」，核对权限后输入地址和配对码。仅可使用一次，请勿转发。", color = Print)
}

@Composable
private fun AuthorizedDevice(
    device: MacDevice, confirming: Boolean, enabled: Boolean, confirm: (Boolean) -> Unit, revoke: () -> Unit,
) {
    Surface(color = Panel, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (device.legacy) "旧绑定" else device.device, fontFamily = FontFamily.Monospace,
                fontSize = 17.sp, color = Print, fontWeight = FontWeight.Bold)
            if (!device.legacy) Text(device.label, color = Quiet, fontSize = 15.sp, lineHeight = 22.sp)
            if (confirming) {
                Text("撤销后这台设备将失去访问权限，其他设备不受影响。", color = Copper)
                Button(revoke, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled,
                    colors = ButtonDefaults.buttonColors(containerColor = Copper)) { Text("确认撤销") }
                TextButton({ confirm(false) }, Modifier.fillMaxWidth(), enabled = enabled) { Text("保留连接") }
            } else {
                TextButton({ confirm(true) }, Modifier.align(Alignment.End), enabled = enabled,
                    colors = ButtonDefaults.textButtonColors(contentColor = Copper)) { Text("撤销此设备") }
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
