package site.litzs.pulse.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import site.litzs.pulse.data.FloatingLyricsOptions
import site.litzs.pulse.data.FloatingLyricsPrefs
import site.litzs.pulse.data.MusicRoutes
import site.litzs.pulse.data.floatingLyricsOpacity
import site.litzs.pulse.ui.theme.WenKai

@Composable
internal fun FloatingLyricsSettings(close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val stream = remember(app) { FloatingLyricsPrefs.observe(app) }
    val options by stream.collectAsStateWithLifecycle(remember(app) { FloatingLyricsPrefs.read(app) })
    val alpha = remember(app, options.opacity, options.locked) { floatingLyricsOpacity(app, options) }
    val privacy = remember(app) { MusicRoutes.prefs(app) }
    var hidden by remember(privacy) { mutableStateOf(privacy.getBoolean("hide-song", false)) }
    DisposableEffect(privacy) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == null || key == "hide-song") hidden = prefs.getBoolean("hide-song", false)
        }
        privacy.registerOnSharedPreferenceChangeListener(listener)
        onDispose { privacy.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    var explain by rememberSaveable { mutableStateOf(false) }
    var requested by rememberSaveable { mutableStateOf(false) }
    var issue by rememberSaveable { mutableStateOf("") }
    fun change(edit: (FloatingLyricsOptions) -> FloatingLyricsOptions) = FloatingLyricsPrefs.update(app, edit)
    fun openPermission() {
        explain = false
        issue = ""
        requested = true
        if (!openOverlayPermission(context)) {
            requested = false
            issue = "无法打开授权页，请在系统设置中允许 Litz 显示在其他应用上层。"
        }
    }
    // The special app access screen does not return a reliable result code.
    // Only a trip initiated by the enable switch can turn lyrics on.
    LifecycleResumeEffect(app) {
        val allowed = FloatingLyricsPrefs.permitted(app)
        if (requested) {
            requested = false
            if (allowed && !privacy.getBoolean("hide-song", false)) change { it.copy(enabled = true) }
            issue = if (allowed) "" else "未获得悬浮窗权限"
        } else if (!allowed && FloatingLyricsPrefs.read(app).enabled) {
            change { it.copy(enabled = false) }
            issue = "悬浮窗权限已关闭"
        } else if (allowed) {
            issue = ""
        }
        onPauseOrDispose {}
    }

    LibrarySheet("桌面歌词", close, initiallyFull = true) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).testTag("floating-lyrics-settings")) {
            val pin = maxHeight > 540.dp && LocalDensity.current.fontScale <= 1.4f
            Column(Modifier.fillMaxSize()) {
                if (pin) FloatingLyricsPreview(options, alpha)
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(top = if (pin) 12.dp else 0.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!pin) FloatingLyricsPreview(options, alpha)
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                        .background(SoftSea).padding(horizontal = 15.dp, vertical = 4.dp)) {
                        val editable = !requested && (!hidden || options.enabled)
                        Row(Modifier.fillMaxWidth().toggleable(options.enabled, enabled = editable,
                            role = Role.Switch) { enabled ->
                            if (!enabled || FloatingLyricsPrefs.permitted(app)) {
                                change { it.copy(enabled = enabled) }
                                issue = ""
                            } else if (issue.isBlank()) explain = true else openPermission()
                        }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Strong("显示桌面歌词", 17, modifier = Modifier.weight(1f), lines = Int.MAX_VALUE)
                            Switch(options.enabled, onCheckedChange = null, enabled = editable)
                        }
                        val message = if (hidden) "已开启「隐藏桌面曲名」" else issue
                        if (message.isNotEmpty()) Text(message, Modifier.padding(bottom = 10.dp),
                            color = Print, fontSize = 15.sp, lineHeight = 22.sp)
                    }
                    ReaderSegments(listOf("浅色字", "深色字"), if (options.darkText) 1 else 0) { i ->
                        change { it.copy(darkText = i == 1) }
                    }
                    LyricsSlider("字号", options.fontSp, 11..28, 1, "") { n -> change { it.copy(fontSp = n) } }
                    LyricsSlider("宽度", options.widthPercent, 35..95, 5, "%") { n ->
                        change { it.copy(widthPercent = n) }
                    }
                    val actual = (alpha * 100).roundToInt()
                    val suffix = if (actual < options.opacity) "% · 实际 $actual%" else "%"
                    LyricsSlider("不透明度", options.opacity, 45..100, 5, suffix) { n ->
                        change { it.copy(opacity = n) }
                    }
                    BookSwitch("显示译文", options.translation, showFullText = true) { on ->
                        change { it.copy(translation = on) }
                    }
                    BookSwitch("锁定位置并穿透触摸", options.locked, showFullText = true) { on ->
                        change { it.copy(locked = on) }
                    }
                    OutlinedButton(onClick = {
                        val defaults = FloatingLyricsOptions()
                        change { it.copy(xFraction = defaults.xFraction, yFraction = defaults.yFraction) }
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("恢复默认位置") }
                }
            }
        }
        if (explain) AlertDialog(onDismissRequest = { explain = false },
            title = { Text("允许显示悬浮窗？") },
            text = {
                val pick = if (android.os.Build.VERSION.SDK_INT >= 30) "在系统列表中选择 Litz。" else ""
                Text("返回桌面后，歌词会显示在其他应用上方。" + pick)
            },
            confirmButton = { TextButton(onClick = ::openPermission) { Text("去授权") } },
            dismissButton = { TextButton({ explain = false }) { Text("取消") } })
    }
}

private fun openOverlayPermission(context: Context): Boolean {
    val action = Settings.ACTION_MANAGE_OVERLAY_PERMISSION
    val app = Uri.fromParts("package", context.packageName, null)
    for (intent in listOf(Intent(action, app), Intent(action))) {
        try {
            context.startActivity(intent)
            return true
        } catch (_: android.content.ActivityNotFoundException) {
            // Some devices expose only the full app list.
        } catch (_: SecurityException) {
            return false
        }
    }
    return false
}

@Composable
private fun LyricsSlider(
    label: String, value: Int, range: IntRange, step: Int, suffix: String, change: (Int) -> Unit,
) {
    val shown = value.toString() + suffix
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Strong(label, 16, modifier = Modifier.weight(1f), lines = Int.MAX_VALUE)
            Text(shown, Modifier.weight(1.45f), color = Tide, fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp, textAlign = TextAlign.End)
        }
        Slider(value.toFloat(), { candidate ->
            val updated = candidate.roundToInt().coerceIn(range)
            if (updated != value) change(updated)
        }, Modifier.fillMaxWidth().semantics { contentDescription = label; stateDescription = shown },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / step - 1)
    }
}

@Composable
private fun FloatingLyricsPreview(options: FloatingLyricsOptions, alpha: Float) {
    val ink = if (options.darkText) Color.Black else Color.White
    val shade = if (options.darkText) Color.White else Color.Black
    val shadow = with(LocalDensity.current) { Shadow(shade, Offset(0f, .5.dp.toPx()), 1.8.dp.toPx()) }
    val weight = if (MaterialTheme.typography.bodyLarge.fontFamily == WenKai) FontWeight.Medium else FontWeight.Bold
    val backdrop = if (options.darkText) listOf(SoftSea, Paper, Cloud) else listOf(Navy, Tide, Print)
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Brush.linearGradient(backdrop))
        .heightIn(min = 110.dp).padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.fillMaxWidth(options.widthPercent / 100f).padding(horizontal = 6.dp).alpha(alpha)) {
            val style = MaterialTheme.typography.bodyLarge.copy(fontWeight = weight, shadow = shadow)
            Text("桌面歌词预览", Modifier.fillMaxWidth(), color = ink, style = style,
                fontSize = options.fontSp.sp, lineHeight = (options.fontSp * 1.3f).sp,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (options.translation) {
                val size = maxOf(10f, options.fontSp * .84f)
                Text("Lyrics preview", Modifier.fillMaxWidth(), color = ink.copy(alpha = .88f),
                    style = style, fontSize = size.sp, lineHeight = (size * 1.3f).sp,
                    textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
