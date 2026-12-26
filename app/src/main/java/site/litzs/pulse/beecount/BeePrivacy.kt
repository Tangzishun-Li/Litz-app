package site.litzs.pulse.beecount

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.view.WindowManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.*
import site.litzs.pulse.widget.BeeWidget

// This is a screen lock. Leave the encrypted journal available to the existing
// offline recurring-entry worker. No credential, unlock time or session goes to disk.
internal object BeePrivacy {
    private const val KEY = "require_device_credential"
    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("bee-privacy", Context.MODE_PRIVATE)
    fun enabled(c: Context): Boolean = runCatching { prefs(c).getBoolean(KEY, false) }.getOrDefault(true)

    fun observe(c: Context, changed: (Boolean) -> Unit): () -> Unit {
        val store = prefs(c)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY) changed(enabled(c))
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        changed(enabled(c))
        return { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun change(c: Context, requested: Boolean): Boolean {
        val before = enabled(c)
        if (requested == before) return true
        // commit() can update the in-memory map even when writing to disk failed.
        val saved = runCatching { prefs(c).edit().putBoolean(KEY, requested).commit() }.getOrDefault(false)
        if (!saved) runCatching { prefs(c).edit().putBoolean(KEY, before).commit() }
        BeeWidget.privacyChanged(c)
        return saved
    }
}

@Composable
internal fun rememberBeeLockEnabled(): Boolean {
    val app = LocalContext.current.applicationContext
    var value by remember(app) { mutableStateOf(BeePrivacy.enabled(app)) }
    DisposableEffect(app) {
        val unregister = BeePrivacy.observe(app) { value = it }
        onDispose { unregister() }
    }
    return value
}

private enum class Challenge { ENTER, ENABLE, DISABLE }

internal class BeePrivacySession(private val app: Context) {
    private val keyguard get() = app.getSystemService(KeyguardManager::class.java)
    private var foreground by mutableStateOf(false)
    private var granted by mutableStateOf(false)
    private var pending by mutableStateOf<Challenge?>(null)
    private var accepted: Challenge? = null
    private var disposed = false
    var enabled by mutableStateOf(BeePrivacy.enabled(app))
        private set
    var retained by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    val waiting get() = pending != null || accepted != null
    val allowed get() = !disposed && (!enabled || foreground && granted)
    var launch: (Intent) -> Unit = {}
    var discardPickers: () -> Unit = {}

    fun changed(value: Boolean) {
        if (value == enabled) return
        enabled = value
        granted = false
        retained = false
        pending = null
        accepted = null
        message = ""
    }

    fun pause() {
        if (enabled && granted) retained = true
        foreground = false
        granted = false
        accepted = null
    }

    fun resume() {
        if (disposed) return
        changed(BeePrivacy.enabled(app))
        foreground = true
        complete()
    }

    fun dispose() {
        disposed = true
        foreground = false
        pending = null
        accepted = null
        granted = false
        retained = false
        launch = {}
        discardPickers = {}
    }

    fun toggle() {
        if (allowed) request(if (enabled) Challenge.DISABLE else Challenge.ENABLE)
    }

    fun unlock() { if (enabled && !allowed) request(Challenge.ENTER) }

    @Suppress("DEPRECATION")
    private fun request(action: Challenge) {
        if (!foreground || disposed || waiting || !Part.BEECOUNT.enabled(app)) return
        val title = when (action) {
            Challenge.ENTER -> "解锁蜜蜂记账"
            Challenge.ENABLE -> "开启记账锁"
            Challenge.DISABLE -> "关闭记账锁"
        }
        // Same system-owned credential flow as the private bookshelf. The app
        // receives only RESULT_OK / cancellation and never sees a PIN or password.
        val intent = runCatching {
            keyguard?.takeIf { it.isDeviceSecure }?.createConfirmDeviceCredentialIntent(title, "请使用本机锁屏凭据确认")
        }.getOrNull()
        if (intent == null) {
            message = "请先在系统设置中设置锁屏 PIN、图案或密码，再返回验证。"
            return
        }
        pending = action
        message = ""
        try {
            launch(intent)
        } catch (_: Exception) {
            pending = null
            message = "无法启动系统验证，请检查锁屏设置后重试。"
        }
    }

    fun result(ok: Boolean) {
        val action = pending ?: return
        pending = null
        if (!ok || disposed || !Part.BEECOUNT.enabled(app)) {
            message = "已取消系统验证，记账锁设置未变。"
            return
        }
        accepted = action
        complete()
    }

    private fun complete() {
        val action = accepted ?: return
        if (!foreground) return // ActivityResult can run before ON_RESUME.
        accepted = null
        if (disposed || !Part.BEECOUNT.enabled(app) || BeePrivacy.enabled(app) != enabled ||
            !runCatching { keyguard?.let { it.isDeviceSecure && !it.isDeviceLocked } == true }.getOrDefault(false)) {
            message = "当前验证无效，请解锁手机后重试。"
            return
        }
        if (action != Challenge.ENTER) {
            val next = action == Challenge.ENABLE
            val saved = BeePrivacy.change(app, next)
            changed(BeePrivacy.enabled(app))
            if (!saved || enabled != next) {
                message = "无法保存记账锁设置，请稍后重试。"
                return
            }
        }
        granted = true
        retained = false
        message = ""
    }
}

internal val LocalBeePrivacy = staticCompositionLocalOf<BeePrivacySession?> { null }

// A chooser can finish before the system credential challenge. Park its typed
// result here until the same screen is verified again. Do not execute an import,
// export or photo read while the user is still looking at the locked screen.
private class BeePrivateResults(
    private val parent: ActivityResultRegistry, private val session: BeePrivacySession,
) : ActivityResultRegistry(), ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    private var running: ActivityResultLauncher<*>? = null
    private var delayed: (() -> Unit)? = null
    private var sequence = 0L
    private var closed = false

    override fun <I, O> onLaunch(
        requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
    ) {
        if (closed || !session.allowed) return
        // Only one external picker owns a result. A subsequent picker, a change
        // between local and cloud, or disposal invalidates the old registration.
        discard()
        val ticket = sequence
        val launcher = parent.register("bee-picker-" + beeId(), contract) { result ->
            if (!closed && ticket == sequence) {
                running?.unregister()
                running = null
                delayed = { dispatchResult(requestCode, result) }
                deliver()
            }
        }
        running = launcher
        try {
            launcher.launch(input, options)
        } catch (error: Exception) {
            discard()
            throw error
        }
    }

    fun deliver() {
        if (closed || !session.allowed) return
        val send = delayed ?: return
        delayed = null
        send()
    }

    fun discard() {
        sequence++
        running?.unregister()
        running = null
        delayed = null
    }

    fun close() {
        closed = true
        discard()
    }
}

@Composable
internal fun BeePrivacyHost(content: @Composable (BeePrivacySession) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val owner = LocalLifecycleOwner.current
    val session = remember(owner, app) { BeePrivacySession(app) }
    val focus = LocalFocusManager.current
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val registry = checkNotNull(LocalActivityResultRegistryOwner.current).activityResultRegistry
    val privateResults = remember(session, registry) { BeePrivateResults(registry, session) }
    var leaving by remember(session) { mutableStateOf(false) }
    DisposableEffect(owner, session, privateResults) {
        val window = context.beeActivity()?.window
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val existing = ((window?.attributes?.flags ?: 0) and secure) != 0
        window?.addFlags(secure)
        val unregister = BeePrivacy.observe(app, session::changed)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> session.resume()
                Lifecycle.Event.ON_PAUSE -> {
                    session.pause()
                    if (session.enabled) focus.clearFocus(force = true)
                }
                Lifecycle.Event.ON_STOP -> session.pause()
                Lifecycle.Event.ON_DESTROY -> session.dispose()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            unregister()
            session.dispose()
            privateResults.close()
            if (!existing) window?.clearFlags(secure)
        }
    }
    // Neither the result key nor any pending approval is restored by the navigation host.
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        val authenticate = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            session.result(it.resultCode == Activity.RESULT_OK)
        }
        SideEffect {
            session.launch = { intent -> authenticate.launch(intent) }
            session.discardPickers = privateResults::discard
        }
        val open = session.allowed
        val retain = session.retained
        if (leaving) {
            LaunchedEffect(Unit) {
                privateResults.close()
                session.dispose()
                back?.onBackPressed()
            }
        } else {
            if (open || retain) {
                CompositionLocalProvider(
                    LocalBeePrivacy provides session,
                    LocalActivityResultRegistryOwner provides privateResults,
                ) {
                    content(session)
                }
            }
            if (open) LaunchedEffect(privateResults, session.enabled) { privateResults.deliver() }
            else if (retain) {
                // The in-memory editor and its picker must keep the same composition.
                // This separate, opaque window covers secondary sheets and their keyboard.
                Dialog(onDismissRequest = { leaving = true }, properties = DialogProperties(
                    dismissOnClickOutside = false, usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn,
                )) {
                    BeeLocked(session, true) { leaving = true }
                }
            } else BeeLocked(session, false) { leaving = true }
        }
    }
}

internal fun Modifier.beeProtected(session: BeePrivacySession?): Modifier {
    if (session == null) return this
    val node = if (session.allowed) this else clearAndSetSemantics { }
    return node.drawWithContent { if (session.allowed) drawContent() else drawRect(Paper) }
}

@Composable
private fun BeeLocked(session: BeePrivacySession, draft: Boolean, leave: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Paper).systemBarsPadding().verticalScroll(rememberScrollState())
        .padding(25.dp), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Strong("蜜蜂记账已锁定", 23)
        Small("请使用系统锁屏凭据验证身份，再打开本机账本或 BeeCount 云端。", Print, lines = 4)
        if (session.message.isNotEmpty()) Notice(session.message, true)
        BeeAction(if (session.waiting) "等待系统验证" else "验证并解锁",
            Modifier.fillMaxWidth(), color = Tide, enabled = !session.waiting, onClick = session::unlock)
        if (draft) Small("返回会丢弃未保存的本机草稿和待处理的文件选择。", lines = 3)
        BeeAction("返回上一页", Modifier.fillMaxWidth(), Panel, Print, onClick = leave)
    }
}

@Composable
internal fun BeeLockSettings(available: Boolean = true) {
    val session = LocalBeePrivacy.current ?: return
    PanelBox {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong("记账锁", 17, modifier = Modifier.weight(1f))
            Small(if (session.enabled) "已开启" else "已关闭")
            Spacer(Modifier.width(8.dp))
            Switch(checked = session.enabled, onCheckedChange = { session.toggle() },
                enabled = available && session.allowed && !session.waiting,
                modifier = Modifier.semantics { contentDescription = "记账锁" })
        }
        Small("进入记账或切回应用时需验证锁屏凭据。本机和云端共用此开关。开启后会清除小组件的摘要选项。", lines = 5)
        Small("本机草稿只在当前页面暂存，离开页面或系统重建应用后会丢弃。周期入账和不含金额的提醒照常运行。", lines = 6)
        if (session.message.isNotEmpty()) Notice(session.message, true)
    }
}
