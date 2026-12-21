package site.litzs.pulse.desktop

import android.app.KeyguardManager
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.LocalSecret
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.SettingsRepository
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.security.GeneralSecurityException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

internal enum class PcAction(val pending: String) {
    PAIR("正在核对电脑"), FORGET("正在断开"), CHECK("正在查询状态"),
    START("正在启动服务"), SWITCH("正在查询模式"), SYSTEM("正在切到系统代理"), TUN("正在切到虚拟网卡"),
    MODE("正在切换连接方式"),
}

internal enum class PcMode { DIRECT, RELAY }

internal enum class PcIssue(val title: String, val detail: String) {
    LOCKED("请先解锁", "解锁手机后再试。"),
    BLOCKED("电脑工具已停用", "在设置的功能模块中启用电脑工具。"),
    RUST_OFF("RustDesk 通道已关闭", "在连接设置中开启 RustDesk 电脑通道。"),
    RUST_MISSING("服务未登记", "请在电脑上的 RustDesk 中安装服务。"),
    RUST_DISABLED("服务已禁用", "请在电脑的「服务」中启用 RustDesk。"),
    LOCAL("请先打开 Litz", "完成本机设置后再试。"),
    RELAY_BINDING("请确认服务端连接", "请先绑定手机，再关闭并重新开启「通过服务端连接」。也可以关闭开关，改用直连。"),
    RELAY_OFFLINE("无法连接转发服务", "请检查手机网络、服务端转发设置和电脑助手。手机无需开启 Tailscale。"),
    UNPAIRED("未配对电脑", "在连接设置中扫描 Litz 电脑助手的专属二维码。"),
    BAD_CODE("连接串无效", "请使用 Litz 电脑助手为这部手机生成的完整连接串。"),
    STORAGE("凭据不可用", "请检查手机安全设置，必要时断开后重新配对。"),
    CERTIFICATE("电脑身份未通过", "检查电脑证书和两端时间。更换证书后需要重新配对。"),
    OFFLINE("电脑离线或无法直连", "检查两端的 Tailscale 连接和 Litz 电脑助手。"),
    REVOKED("授权无效", "请在电脑上为此设备生成新的连接串。"),
    DENIED("电脑拒绝了操作", "请检查 Litz 电脑助手的操作权限。"),
    BUSY("电脑正忙", "请等待上一次操作完成。"),
    ROLLED_BACK("切换失败，已回退", "请在电脑上检查网络设置。"),
    UNAVAILABLE("电脑服务不可用", "请检查电脑上的软件和服务状态。"),
    UNKNOWN("模式未知，未切换", "在电脑工具中直接选择系统代理或虚拟网卡。"),
    TIMEOUT("超时，结果未确认", "请查询状态，操作不会自动重发。"),
    FAILED("操作失败", "请在电脑上检查相关服务。"),
    MODE_FAILED("模式未确认，先刷新", "Bettbox 切换失败，实际模式未确认。请点「查询状态」刷新后再试。"),
    UNCONFIRMED("结果未确认", "请查询状态，操作不会自动重发。")
}

// PC1 describes the Windows service, independently of the desktop application.
internal fun rustServiceIssue(state: String?): PcIssue? = when (state) {
    "missing" -> PcIssue.RUST_MISSING
    "disabled" -> PcIssue.RUST_DISABLED
    else -> null
}

internal val PcStatus.deskText get() = when (rustdesk) {
    "running" -> "运行中"
    "stopped" -> "服务已停止"
    else -> rustServiceIssue(rustdesk)?.title ?: "状态未知"
}

internal val PcStatus.modeText get() = when (mode) {
    "tun" -> "虚拟网卡"
    "system" -> "系统代理"
    else -> "模式未知"
}

internal data class PcResult(
    val action: PcAction,
    val status: PcStatus? = null,
    val issue: PcIssue? = null,
    val mode: PcMode? = null,
) {
    private val checkStart get() = action == PcAction.START && (issue == PcIssue.UNAVAILABLE || issue == PcIssue.FAILED)

    val title: String get() = if (checkStart) "启动未确认，请查状态" else issue?.title ?: when (action) {
        PcAction.FORGET -> "已断开电脑"
        PcAction.PAIR -> "已配对电脑"
        PcAction.CHECK -> "状态已更新"
        PcAction.START -> if (status?.already == true) "服务已在运行" else "服务已启动"
        PcAction.MODE -> if (mode == PcMode.RELAY) "已切换为通过服务端连接" else "已切换为直连电脑"
        else -> if (status == null) PcIssue.UNCONFIRMED.title else
            (if (status.already) "已是" else "已切到") + status.modeText
    }

    fun guidance(rustEnabled: Boolean): String? = when {
        checkStart -> "请点「查询状态」确认 RustDesk 服务状态。"
        issue != null -> issue.detail
        !rustEnabled || (action != PcAction.CHECK && action != PcAction.PAIR) -> null
        status?.rustdesk == "stopped" -> "可直接点「启动 RustDesk 服务」。"
        else -> rustServiceIssue(status?.rustdesk)?.detail
    }
}

internal data class PcView(
    val paired: Boolean,
    val active: PcAction? = null,
    val last: PcResult? = null,
    val mode: PcMode = PcMode.DIRECT,
)

internal fun phoneLocked(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java)?.let { it.isDeviceLocked || it.isKeyguardLocked } ?: true

// A failed SharedPreferences commit can still change memory. Force a fresh
// generation on every retry, including a second removal of an absent key.
internal fun commitRelay(scope: String?, persist: (String?, String) -> Boolean) {
    if (!persist(scope, java.util.UUID.randomUUID().toString()))
        throw IOException("relay preference was not saved")
}

/** One gate for the two tiles and both in-app entry points. Nothing is queued for later execution. */
internal class PcActions(
    private val exists: () -> Boolean,
    private val load: () -> String?,
    private val save: (String?) -> Unit,
    private val denied: (PcAction) -> PcIssue?,
    private val relayConsent: () -> String? = { null },
    private val currentScope: () -> String? = { null },
    private val saveRelay: (String?) -> Unit = {},
    private val relayExchange: (PcKey, PcRequest, () -> Unit) -> PcStatus = PcRelay::exchange,
    private val exchange: (PcKey, PcRequest, () -> Unit) -> PcStatus = PcProtocol::exchange,
) {
    private val lock = Mutex()
    private var selectedScope = relayConsent()
    private val view = MutableStateFlow(PcView(exists(), mode = modeOf(exists())))
    val state = view.asStateFlow()

    private fun modeOf(paired: Boolean): PcMode =
        if (paired && selectedScope != null) PcMode.RELAY else PcMode.DIRECT

    private inline fun <T> credential(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        throw PcFailure(PcIssue.STORAGE)
    }

    private fun issueFor(e: Exception, dispatch: PcRequest?, transport: PcMode): PcIssue {
        val uncertainWrite = dispatch != null && dispatch != PcRequest.STATUS
        return when (e) {
            is PcFailure -> e.issue
            is InterruptedIOException -> PcIssue.TIMEOUT
            is GeneralSecurityException, is IllegalStateException -> PcIssue.STORAGE
            is IOException -> when {
                transport == PcMode.DIRECT && (e is ConnectException || e is NoRouteToHostException) -> PcIssue.OFFLINE
                uncertainWrite -> PcIssue.UNCONFIRMED
                transport == PcMode.RELAY -> PcIssue.RELAY_OFFLINE
                dispatch == null && (e is SSLHandshakeException || e is SSLPeerUnverifiedException) -> PcIssue.CERTIFICATE
                else -> PcIssue.OFFLINE
            }
            else -> PcIssue.UNCONFIRMED
        }
    }

    suspend fun perform(action: PcAction, code: String = "", relay: Boolean = false): PcResult {
        if (!lock.tryLock()) return PcResult(action, issue = PcIssue.BUSY)
        try {
            val paired = exists()
            view.value = PcView(paired, active = action, mode = modeOf(paired))
            return withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                var dispatch: PcRequest? = null
                var transport = PcMode.DIRECT
                var scope = selectedScope
                fun requireScope() = currentScope() ?: throw PcFailure(PcIssue.RELAY_BINDING)
                fun guard() {
                    job.ensureActive()
                    denied(action)?.let { throw PcFailure(it) }
                    if (transport == PcMode.RELAY && requireScope() != scope)
                        throw PcFailure(PcIssue.RELAY_BINDING)
                }
                fun request(key: PcKey, op: PcRequest): PcStatus {
                    guard()
                    dispatch = null
                    val beforeSend: () -> Unit = {
                        // The transport interceptor calls this after TLS, immediately before sending.
                        // Once it returns, a lost response cannot tell us whether the PC acted.
                        guard()
                        dispatch = op
                    }
                    return if (transport == PcMode.RELAY) relayExchange(key, op, beforeSend)
                    else exchange(key, op, beforeSend)
                }
                val result = try {
                    guard()
                    val response = when (action) {
                        PcAction.FORGET -> {
                            credential { save(null) }
                            try {
                                credential { saveRelay(null) }
                            } finally {
                                selectedScope = null
                            }
                            null
                        }
                        PcAction.PAIR -> {
                            val candidate = PcKey.parse(code) ?: throw PcFailure(PcIssue.BAD_CODE)
                            scope = if (relay) requireScope() else null
                            transport = if (relay) PcMode.RELAY else PcMode.DIRECT
                            val verified = request(candidate, PcRequest.STATUS)
                            guard()
                            try {
                                credential {
                                    saveRelay(scope)
                                    save(code)
                                }
                            } catch (e: Exception) {
                                // LocalSecret replaces the PC credential atomically.
                                runCatching { saveRelay(selectedScope) }
                                throw e
                            }
                            selectedScope = scope
                            verified
                        }
                        PcAction.MODE -> {
                            guard()
                            if (relay && !exists()) throw PcFailure(PcIssue.UNPAIRED)
                            scope = if (relay) requireScope() else null
                            credential { saveRelay(scope) }
                            selectedScope = scope
                            null
                        }
                        else -> {
                            val raw = credential { load() } ?: throw PcFailure(PcIssue.UNPAIRED)
                            val key = PcKey.parse(raw) ?: throw PcFailure(PcIssue.STORAGE)
                            transport = modeOf(true)
                            val op = when (action) {
                                PcAction.START -> PcRequest.START
                                PcAction.CHECK -> PcRequest.STATUS
                                PcAction.SYSTEM -> PcRequest.SYSTEM
                                PcAction.TUN -> PcRequest.TUN
                                PcAction.SWITCH -> when (request(key, PcRequest.STATUS).mode) {
                                    "system" -> PcRequest.TUN
                                    "tun" -> PcRequest.SYSTEM
                                    else -> throw PcFailure(PcIssue.UNKNOWN)
                                }
                                else -> error("Unexpected local action")
                            }
                            if (action == PcAction.SWITCH) {
                                view.value = PcView(
                                    true,
                                    active = if (op == PcRequest.TUN) PcAction.TUN else PcAction.SYSTEM,
                                    mode = transport,
                                )
                            }
                            request(key, op)
                        }
                    }
                    PcResult(
                        action,
                        status = response,
                        mode = if (action == PcAction.MODE) {
                            if (relay) PcMode.RELAY else PcMode.DIRECT
                        } else null,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    PcResult(action, issue = issueFor(e, dispatch, transport))
                }
                // Keep the confirmed result even if the user dismissed the panel after transmission.
                view.value = PcView(exists(), last = result, mode = modeOf(exists()))
                result
            }
        } finally {
            if (view.value.active != null) view.value = PcView(exists(), mode = modeOf(exists()))
            lock.unlock()
        }
    }

    suspend fun setRelay(enabled: Boolean): PcResult = perform(PcAction.MODE, relay = enabled)

    companion object {
        private var instance: PcActions? = null
        private const val RELAY_PREFS = "pc-connection"
        private const val RELAY_KEY = "relay"

        @Synchronized fun get(context: Context): PcActions {
            instance?.let { return it }
            val app = context.applicationContext
            val local = LocalSecret(app, "pc1")
            val prefs = app.getSharedPreferences(RELAY_PREFS, Context.MODE_PRIVATE)
            if (!local.exists() && prefs.contains(RELAY_KEY)) prefs.edit().remove(RELAY_KEY).apply()
            val settings = SettingsRepository(app)
            // Invoked only by the IO worker, also immediately before putting a credential on the wire.
            fun denied(action: PcAction): PcIssue? = when {
                !Part.TOOLS.enabled(app) -> PcIssue.BLOCKED
                phoneLocked(app) -> PcIssue.LOCKED
                !runBlocking { settings.canEnter() } -> PcIssue.LOCAL
                action == PcAction.START && !runBlocking { settings.current().rustEnabled } -> PcIssue.RUST_OFF
                else -> null
            }
            return PcActions(
                local::exists,
                local::load,
                local::save,
                ::denied,
                relayConsent = { prefs.all[RELAY_KEY] as? String },
                currentScope = { runBlocking { PcRelay.scope(settings) } },
                saveRelay = { scope ->
                    commitRelay(scope) { value, revision ->
                        val editor = prefs.edit().putString("revision", revision)
                        if (value != null) editor.putString(RELAY_KEY, value) else editor.remove(RELAY_KEY)
                        editor.commit()
                    }
                },
                relayExchange = PcRelay::exchange,
            ).also { instance = it }
        }
    }
}
