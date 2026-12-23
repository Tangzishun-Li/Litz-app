package site.litzs.pulse.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import site.litzs.pulse.R

// Stable component names survive upgrades and are local to this Android user.
internal enum class AppIcon(val alias: String, val title: String, @DrawableRes val art: Int) {
    PAWS("Paws", "搓手手", R.drawable.litz_mark),
    FLOWERS("Flowers", "捧花", R.drawable.litz_flowers),
    MUSIC("Music", "听音乐", R.drawable.litz_music),
    STRETCH("Stretch", "伸懒腰", R.drawable.litz_stretch);

    fun component(c: Context) = ComponentName(c.packageName, "site.litzs.pulse.launcher.$alias")
}

internal object LauncherIcons {
    private fun enabled(c: Context, icon: AppIcon): Boolean =
        when (c.packageManager.getComponentEnabledSetting(icon.component(c))) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> icon == AppIcon.PAWS
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }

    fun current(c: Context) = AppIcon.entries.firstOrNull { enabled(c, it) } ?: AppIcon.PAWS

    private fun state(icon: AppIcon, selected: AppIcon): Int {
        val wanted = icon == selected
        val byDefault = icon == AppIcon.PAWS
        return when {
            wanted == byDefault -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            wanted -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
    }

    // A process interrupted between the two writes on older Android may leave
    // two working launchers. Keep the one the user just opened when possible.
    fun recoverLegacy(c: Context, opened: ComponentName?) {
        if (Build.VERSION.SDK_INT >= 33) return
        try {
            val active = AppIcon.entries.filter { enabled(c, it) }
            if (active.size != 1) {
                select(c, active.find { it.component(c) == opened } ?: active.firstOrNull() ?: AppIcon.PAWS)
            }
        } catch (_: RuntimeException) {
            // Launcher policy must not prevent opening Litz. Selection is retryable in Settings.
        }
    }

    // PackageManager is the source of truth. Do not sync a second copy in account settings.
    fun select(c: Context, selected: AppIcon) {
        val pm = c.packageManager
        val flags = PackageManager.DONT_KILL_APP
        val before = AppIcon.entries.filter { enabled(c, it) }
        if (before == listOf(selected)) return
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(AppIcon.entries.map {
                PackageManager.ComponentEnabledSetting(it.component(c), state(it, selected), flags)
            })
        } else {
            // Always enable first, even when switching back to the manifest default.
            fun set(icon: AppIcon, target: AppIcon) {
                pm.setComponentEnabledSetting(icon.component(c), state(icon, target), flags)
            }
            set(selected, selected)
            try {
                check(enabled(c, selected))
                before.filterNot { it == selected }.forEach { set(it, selected) }
            } catch (failure: RuntimeException) {
                val old = before.firstOrNull()
                if (old != null && old != selected) {
                    try {
                        set(old, old)
                        if (enabled(c, old)) set(selected, old)
                    } catch (rollback: RuntimeException) {
                        failure.addSuppressed(rollback)
                    }
                }
                throw failure
            }
        }
        check(AppIcon.entries.filter { enabled(c, it) } == listOf(selected))
    }
}

@Composable
@DrawableRes
internal fun currentAppMark(): Int {
    val c = LocalContext.current
    return remember(c) { LauncherIcons.current(c).art }
}

@Composable
internal fun AppIconOption() {
    val c = LocalContext.current
    var current by remember(c) { mutableStateOf(LauncherIcons.current(c)) }
    var open by rememberSaveable { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    PanelBox(pad = 14, click = { open = true }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            Image(painterResource(current.art), null, Modifier.size(44.dp))
            Column(Modifier.weight(1f)) {
                Strong("应用图标")
                Small(if (current == AppIcon.PAWS) "搓手手 · 默认" else current.title)
            }
            Glyph(Mark.NEXT, Quiet, 17.dp)
        }
    }
    if (!open) return
    LibrarySheet("应用图标", { open = false }, initiallyFull = LocalDensity.current.fontScale >= 1.5f) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()
            .padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Small("只在这台设备上更换。桌面可能稍后更新，部分桌面需要重新摆放图标。", lines = 4)
            if (failure) Strong("切换未完成，请重新选择。", size = 14, lines = 2)
            for (pair in AppIcon.entries.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (icon in pair) {
                        val on = icon == current
                        val shape = RoundedCornerShape(20.dp)
                        Column(
                            Modifier.weight(1f).clip(shape).background(if (on) SoftSea else Panel)
                                .border(if (on) 2.dp else 1.dp, if (on) Tide else Line, shape)
                                .selectable(on, role = Role.RadioButton) {
                                    try {
                                        LauncherIcons.select(c, icon)
                                        current = icon
                                        failure = false
                                    } catch (_: RuntimeException) {
                                        current = LauncherIcons.current(c)
                                        failure = true
                                    }
                                }.padding(vertical = 14.dp, horizontal = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Image(painterResource(icon.art), null, Modifier.size(82.dp))
                            Strong(icon.title, size = 15, lines = 2)
                            Small(when {
                                on && icon == AppIcon.PAWS -> "默认 · 使用中"
                                on -> "使用中"
                                icon == AppIcon.PAWS -> "默认"
                                else -> "点按切换"
                            }, if (on) Tide else Quiet)
                        }
                    }
                }
            }
        }
    }
}
