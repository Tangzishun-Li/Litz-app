package site.litzs.pulse.ui.theme

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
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
    PanelBox(pad = 16) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Strong("界面使用霞鹜文楷")
                Small("关闭后使用系统字体。阅读正文可以单独设置。", lines = 3)
            }
            Spacer(Modifier.width(10.dp))
            Switch(checked = enabled, onCheckedChange = change)
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Line)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "清风徐来，水波不兴。",
                Modifier.weight(1f),
                fontFamily = WenKai,
                fontSize = 18.sp,
                color = Print,
            )
            TextButton(onClick = { license = true }) { Text("许可") }
        }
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
