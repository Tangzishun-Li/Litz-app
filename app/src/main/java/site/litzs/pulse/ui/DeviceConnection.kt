package site.litzs.pulse.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import site.litzs.pulse.data.*

@Composable
internal fun PairingWindow(
    title: String, close: () -> Unit, showDone: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    ReturnDialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        PanelSystemBars(lightTop = true)
        val colors = MaterialTheme.colorScheme.copy(primary = Tide, onPrimary = Panel, error = Copper)
        MaterialTheme(colorScheme = colors) {
            Box(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding(),
                contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 576.dp).fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 20.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f).semantics { heading() }, color = colors.onSurface,
                            fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 29.sp)
                        if (showDone) TextButton(onClick = close) { Text("完成", fontSize = 16.sp) }
                    }
                    content()
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.PairingBody(
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        // Keep the action within thumb reach, unless it would crowd out the choices.
        val docked = maxHeight >= 240.dp * LocalDensity.current.fontScale
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                content()
                if (!docked) footer?.invoke()
            }
            if (docked && footer != null) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) { footer() }
            }
        }
    }
}

// Keep the code and the exact capability issued by DeviceQrLink in this composition only.
private sealed interface ConnectionStep {
    object Home : ConnectionStep
    object Camera : ConnectionStep
    object Manual : ConnectionStep
    object Devices : ConnectionStep
    class Reading(val raw: String) : ConnectionStep
    class Review(val scan: DeviceQrScan) : ConnectionStep
    class Decide(val scan: DeviceQrScan, val grants: Set<MacGrant>?, val booksOnly: Boolean) : ConnectionStep
    class Result(val title: String, val detail: String, val approved: Boolean = false) : ConnectionStep
}

private fun expiredQr() = ConnectionStep.Result("二维码已过期", "请在电脑上点「重新申请」，再扫描新二维码。")

// Lifecycle callbacks can run while recomposition is paused. Stop the actual requests immediately.
internal class PairingRequests(private val lifecycle: Lifecycle) {
    private var command: Job? = null
    private var poll: Job? = null
    private var closed = false
    val active get() = !closed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    val resumed get() = !closed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    fun start(job: Job, polling: Boolean = false): Boolean {
        if (!active || !job.isActive) return false
        if (polling) poll = job else command = job
        return true
    }

    fun cancel() {
        command?.cancel()
        poll?.cancel()
        command = null
        poll = null
    }

    fun close() {
        closed = true
        cancel()
    }
}

@Composable
internal fun rememberPairingRequests(owner: Any?, onStop: () -> Unit): PairingRequests {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val requests = remember(lifecycle, owner) { PairingRequests(lifecycle) }
    val leave by rememberUpdatedState(onStop)
    DisposableEffect(requests) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                requests.close()
                leave()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            requests.close()
            lifecycle.removeObserver(observer)
        }
    }
    return requests
}

@Composable
internal fun DeviceConnection(
    link: MacLink?, qr: DeviceQrLink?, close: () -> Unit,
    enabledGrants: Set<MacGrant> = MacGrant.entries.toSet(),
    setup: String = "连接自己的服务器",
    scanner: @Composable (() -> Unit, (String) -> Boolean) -> Unit = { back, read ->
        CodeCamera("扫一扫", "扫描电脑上 Litz 的登录二维码", "请扫描 Litz 的设备登录二维码", back, read)
    },
) {
    var step by remember(link, qr) { mutableStateOf<ConnectionStep>(ConnectionStep.Home) }
    val requests = rememberPairingRequests(qr) {
        step = ConnectionStep.Home
        close()
    }
    val current = step
    fun move(next: ConnectionStep) {
        if (step === current && requests.active) step = next
    }
    fun home() = move(ConnectionStep.Home)
    fun decide(scan: DeviceQrScan, grants: Set<MacGrant>?, books: Boolean) {
        if (SystemClock.elapsedRealtime() >= scan.expiresAtElapsedMs) move(expiredQr())
        else move(ConnectionStep.Decide(scan, grants, books))
    }
    LaunchedEffect(qr, current) {
        if (qr == null || step !== current ||
            (current !is ConnectionStep.Reading && current !is ConnectionStep.Decide) ||
            !requests.start(coroutineContext.job)) return@LaunchedEffect
        val result = try {
            when (current) {
                is ConnectionStep.Reading -> ConnectionStep.Review(qr.scan(current.raw))
                is ConnectionStep.Decide -> when {
                    SystemClock.elapsedRealtime() >= current.scan.expiresAtElapsedMs -> expiredQr()
                    current.grants == null -> {
                        qr.deny(current.scan)
                        ConnectionStep.Result("已取消登录", "此二维码已失效。")
                    }
                    else -> {
                        qr.approve(current.scan, current.grants, current.booksOnly)
                        ConnectionStep.Result("已确认登录", "请在电脑上查看连接结果。", approved = true)
                    }
                }
                else -> return@LaunchedEffect
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val title = if (current is ConnectionStep.Reading) "无法连接设备" else "未确认操作结果"
            ConnectionStep.Result(title, (e as? MacLinkFailure)?.hint ?: "请在已授权设备中核对后再试。")
        }
        ensureActive()
        move(result)
    }

    when (current) {
        ConnectionStep.Home -> PairingWindow("连接设备", close) {
            PairingBody {
                if (link == null) {
                    Text("请先在账号设置中选择「$setup」。", color = MaterialTheme.colorScheme.onSurface)
                    Button(close, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("返回账号设置") }
                } else {
                    if (qr != null) {
                        Surface(onClick = { move(ConnectionStep.Camera) }, color = Tide, contentColor = Panel,
                            shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Glyph(Mark.SCAN, Panel, 46.dp)
                                Text("扫一扫", fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    } else {
                        Text("当前连接不支持扫码。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DeviceAction(Mark.PC, "已授权设备") { move(ConnectionStep.Devices) }
                    if (link.canIssue) DeviceAction(Mark.EDIT, "手动配对码") { move(ConnectionStep.Manual) }
                }
            }
        }
        ConnectionStep.Camera -> scanner(::home) { raw ->
            if (!requests.resumed || step !== current || !DeviceQrLink.accepts(raw)) false
            else {
                move(ConnectionStep.Reading(raw))
                true
            }
        }
        ConnectionStep.Manual, ConnectionStep.Devices ->
            MacPairingDialog(link, ::home, manageOnly = current === ConnectionStep.Devices, enabledGrants = enabledGrants)
        is ConnectionStep.Reading, is ConnectionStep.Decide -> {
            fun stop() {
                if (step !== current) return
                requests.cancel()
                if (current is ConnectionStep.Reading) home()
                else move(ConnectionStep.Result("未确认操作结果", "请先核对电脑和已授权设备，再决定是否重新扫码。"))
            }
            PairingWindow("连接设备", ::stop, showDone = false) {
                PairingBody {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (current is ConnectionStep.Reading) "正在核对设备…" else "正在提交…",
                        color = MaterialTheme.colorScheme.onSurface)
                    OutlinedButton(::stop, Modifier.fillMaxWidth().heightIn(min = 50.dp)) { Text("停止等待") }
                }
            }
        }
        is ConnectionStep.Review -> {
            val scan = current.scan
            fun cancel() = decide(scan, null, false)
            PairingWindow("登录确认", ::cancel, showDone = false) {
                DeviceReview(scan, ::cancel, { move(expiredQr()) }) { grants, books ->
                    decide(scan, grants, books)
                }
            }
        }
        is ConnectionStep.Result -> PairingWindow("连接设备", ::home) {
            PairingBody {
                Column(Modifier.fillMaxWidth().padding(vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Glyph(if (current.approved) Mark.DONE else Mark.NOTE, Tide, 38.dp)
                    Text(current.title, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold,
                        fontSize = 21.sp, lineHeight = 29.sp, textAlign = TextAlign.Center)
                    Text(current.detail, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                if (!current.approved) Button({ move(ConnectionStep.Camera) },
                    Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("重新扫码") }
                DeviceAction(Mark.PC, "已授权设备") { move(ConnectionStep.Devices) }
                if (!current.approved && link?.canIssue == true)
                    DeviceAction(Mark.EDIT, "手动配对码") { move(ConnectionStep.Manual) }
            }
        }
    }
}

@Composable
private fun DeviceAction(mark: Mark, title: String, open: () -> Unit) {
    Surface(onClick = open, shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 18.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(mark, Tide, 23.dp)
            Text(title, Modifier.weight(1f), fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
            Glyph(Mark.NEXT, MaterialTheme.colorScheme.onSurfaceVariant, 17.dp)
        }
    }
}

@Composable
private fun ColumnScope.DeviceReview(
    scan: DeviceQrScan, cancel: () -> Unit, expired: () -> Unit, approve: (Set<MacGrant>, Boolean) -> Unit,
) {
    val choice = remember(scan) { DeviceGrantChoice() }
    val expire by rememberUpdatedState(expired)
    fun secondsLeft() = ((scan.expiresAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 999L) / 1000L
    var seconds by remember(scan) { mutableLongStateOf(secondsLeft()) }
    LaunchedEffect(scan) {
        while (true) {
            val remaining = scan.expiresAtElapsedMs - SystemClock.elapsedRealtime()
            seconds = secondsLeft()
            if (remaining <= 0) break
            delay(minOf(1000L, remaining))
        }
        expire()
    }
    val platform = when (scan.platform) {
        "macos" -> "Mac"
        "windows" -> "Windows"
        else -> "Linux"
    }
    val valid = seconds > 0 && choice.valid(scan.supported, scan.bookRequests)
    PairingBody(footer = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(cancel, Modifier.weight(2f).heightIn(min = 52.dp),
                contentPadding = PaddingValues(8.dp)) { Text("取消", fontSize = 17.sp) }
            Button({
                if (choice.valid(scan.supported, scan.bookRequests)) approve(choice.grants.toSet(), choice.booksOnly)
            }, Modifier.weight(3f).heightIn(min = 52.dp), enabled = valid, contentPadding = PaddingValues(8.dp)) {
                Text("确认登录", fontSize = 17.sp, textAlign = TextAlign.Center)
            }
        }
    }) {
        Surface(color = SoftSea, shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("请核对 $platform 上的六位数字", fontSize = 16.sp, lineHeight = 23.sp,
                    color = Navy, textAlign = TextAlign.Center)
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val size = with(LocalDensity.current) { minOf(38.sp.toDp(), maxWidth / 5).toSp() }
                    Text(scan.check, Modifier.semantics { contentDescription = scan.check.toList().joinToString(" ") },
                        fontSize = size, lineHeight = size * 1.2f, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                        letterSpacing = .1.em, color = Navy, maxLines = 1)
                }
                Text("${seconds} 秒后失效", color = Tide, fontSize = 15.sp, lineHeight = 22.sp)
            }
        }
        if (scan.supported.isEmpty() && !scan.bookRequests) {
            Text("当前没有可授权的内容，请检查手机中已启用的功能。", color = Copper)
        } else {
            DeviceGrants(choice, scan.supported, scan.bookRequests, enabled = seconds > 0)
        }
    }
}
