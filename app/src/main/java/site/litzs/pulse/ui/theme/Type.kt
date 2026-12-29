package site.litzs.pulse.ui.theme

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import site.litzs.pulse.R
import site.litzs.pulse.ui.*

internal val WenKai =
    FontFamily(
        Font(R.font.lxgw_wenkai_regular, FontWeight.Normal),
        Font(R.font.lxgw_wenkai_medium, FontWeight.Medium),
    )

private val original = Typography()
private val literary by lazy {
    with(original) {
        copy(
            displayLarge = displayLarge.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            displayMedium = displayMedium.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            displaySmall = displaySmall.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            headlineLarge = headlineLarge.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            headlineMedium = headlineMedium.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            headlineSmall = headlineSmall.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            titleLarge = titleLarge.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            titleMedium = titleMedium.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            titleSmall = titleSmall.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            bodyLarge = bodyLarge.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            bodyMedium = bodyMedium.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            bodySmall = bodySmall.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            labelLarge = labelLarge.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            labelMedium = labelMedium.copy(fontFamily = WenKai, letterSpacing = 0.sp),
            labelSmall = labelSmall.copy(fontFamily = WenKai, letterSpacing = 0.sp),
        )
    }
}

@Composable
private fun fontSetting(): Pair<Boolean, (Boolean) -> Unit> {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences("appearance", 0) }
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean("wenkai", true)) }
    DisposableEffect(prefs) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
                if (key == "wenkai") enabled = p.getBoolean(key, true)
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled to { on -> prefs.edit().putBoolean("wenkai", on).apply() }
}

@Composable internal fun appType(): Typography = if (fontSetting().first) literary else original

@Composable
internal fun FontOption() {
    val (enabled, change) = fontSetting()
    var license by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    SettingRow(Mark.EDIT, "界面字体", if (enabled) "霞鹜文楷" else "系统字体") { open = true }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("界面字体") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    listOf(true, false).forEach { useWenKai ->
                        Row(Modifier.fillMaxWidth().selectable(
                            selected = enabled == useWenKai,
                            onClick = { change(useWenKai) },
                            role = Role.RadioButton,
                        ).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Strong(if (useWenKai) "霞鹜文楷" else "系统字体")
                                Text("清风徐来，水波不兴。",
                                    fontFamily = if (useWenKai) WenKai else FontFamily.Default,
                                    fontSize = 18.sp, lineHeight = 26.sp, color = Print)
                            }
                            RadioButton(selected = enabled == useWenKai, onClick = null)
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { license = true }) { Text("许可") } },
            confirmButton = { TextButton(onClick = { open = false }) { Text("完成") } },
        )
    }
    if (license) {
        val c = LocalContext.current
        var text by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            text =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    c.assets.list("licenses").orEmpty().sorted().joinToString("\n\n") { name ->
                        name +
                            "\n" +
                            c.assets.open("licenses/" + name).bufferedReader().use { it.readText() }
                    }
                }
        }
        AlertDialog(
            onDismissRequest = { license = false },
            title = { Text("字体与阅读组件许可") },
            text = {
                androidx.compose.foundation.lazy.LazyColumn {
                    item {
                        Text(
                            text,
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { license = false }) { Text("关闭") } },
        )
    }
}
