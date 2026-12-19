package site.litzs.pulse.desktop

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.SettingsRepository

internal enum class PcTile(val label: String, @DrawableRes val icon: Int, val action: PcAction) {
    RUST("启动 RustDesk", R.drawable.tile_rustdesk, PcAction.START),
    BETT("切换 Bettbox", R.drawable.tile_bettbox, PcAction.SWITCH);

    fun component(context: Context) =
        ComponentName(context, if (this == RUST) RustDeskTile::class.java else BettboxTile::class.java)

    fun toastText(result: PcResult): String {
        val reason = result.issue
        if (this == RUST && result.action == action && reason != null &&
            (reason == PcIssue.RUST_MISSING || reason == PcIssue.RUST_DISABLED)) {
            return reason.title + "。" + reason.detail
        }
        return result.title
    }

    fun subtitle(view: PcView, tools: Boolean, rust: Boolean): String {
        if (!tools) return PcIssue.BLOCKED.title
        if (this == RUST && !rust) return PcIssue.RUST_OFF.title
        view.active?.let {
            val applies = if (this == RUST) it == PcAction.START else
                it == PcAction.SWITCH || it == PcAction.TUN || it == PcAction.SYSTEM
            return if (applies) it.pending else PcIssue.BUSY.title
        }
        if (!view.paired) return PcIssue.UNPAIRED.title
        val last = view.last
        if (last != null && (last.action == action || last.action == PcAction.CHECK ||
                this == BETT && last.action in setOf(PcAction.TUN, PcAction.SYSTEM))) {
            if (last.action != PcAction.CHECK || last.issue != null) return last.title
        }
        val status = last?.status
        if (status != null) return "上次 · " + if (this == RUST) status.deskText else status.modeText
        return if (this == RUST) "启动电脑服务" else "系统代理 ⇄ 虚拟网卡"
    }

    fun add(context: Context, report: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 33) {
            report("请在下拉快捷设置的编辑页中添加「$label」。")
            return
        }
        try {
            val service = checkNotNull(context.getSystemService(StatusBarManager::class.java))
            service.requestAddTileService(component(context), label, Icon.createWithResource(context, icon),
                ContextCompat.getMainExecutor(context)) { report(addedMessage(it)) }
        } catch (_: Exception) {
            report("未能请求添加，请在下拉快捷设置中手动添加「$label」。")
        }
    }

    @RequiresApi(33)
    fun addedMessage(result: Int) = when (result) {
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加「$label」"
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "「$label」已在快捷设置中"
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "未添加「$label」，可稍后重新申请。"
        StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS -> "还有一个添加请求等待确认。"
        else -> "添加失败，请在下拉快捷设置中手动添加「$label」。"
    }
}

internal class RustDeskTile : ComputerTile(PcTile.RUST)
internal class BettboxTile : ComputerTile(PcTile.BETT)

internal abstract class ComputerTile(private val tile: PcTile) : TileService() {
    private var observing: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val app = applicationContext
        observing?.cancel()
        observing = actions.launch {
            // Opening Quick Settings reads local state only. It never contacts the computer.
            combine(PcActions.get(app).state, Part.revision,
                SettingsRepository(app).settings.map { it.rustEnabled }.distinctUntilChanged()
            ) { view, _, rust -> tile.subtitle(view, Part.TOOLS.enabled(app), rust) }
                .distinctUntilChanged().collect { show(it) }
        }
    }

    override fun onStopListening() {
        observing?.cancel()
        observing = null
        super.onStopListening()
    }

    override fun onDestroy() {
        observing?.cancel()
        super.onDestroy()
    }

    private fun show(detail: String) {
        val current = qsTile ?: return
        current.label = tile.label
        if (Build.VERSION.SDK_INT >= 29) current.subtitle = detail
        current.contentDescription = tile.label + "，" + detail
        // These are momentary actions, not a live indicator of a remote service.
        current.state = Tile.STATE_INACTIVE
        current.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext
        val choice = tile
        if (isLocked || phoneLocked(app)) {
            show(PcIssue.LOCKED.title)
            val start = SystemClock.elapsedRealtime()
            feedback(app, choice, PcIssue.LOCKED.title)
            // Android does not deliver this callback if the challenge was dismissed.
            runCatching {
                unlockAndRun {
                    if (phoneLocked(app) || SystemClock.elapsedRealtime() - start > 30_000L)
                        feedback(app, choice, "未执行，请解锁后重试")
                    else dispatch(app, choice)
                }
            }.onFailure { feedback(app, choice, "未执行，请解锁后重试") }
        } else dispatch(app, choice)
    }

    private companion object {
        // Collapsing the shade unbinds the service. Only retain the application for the bounded call.
        val actions = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        fun dispatch(app: Context, choice: PcTile) {
            actions.launch {
                val result = PcActions.get(app).perform(choice.action)
                feedback(app, choice, choice.toastText(result))
            }
        }

        fun feedback(app: Context, choice: PcTile, text: String) {
            val prefix = if (choice == PcTile.RUST) "RustDesk" else "Bettbox"
            Toast.makeText(app, "$prefix · $text", Toast.LENGTH_LONG).show()
        }
    }
}
