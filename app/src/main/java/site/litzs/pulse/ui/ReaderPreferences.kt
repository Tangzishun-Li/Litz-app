package site.litzs.pulse.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.json.JSONObject
import site.litzs.pulse.rss.*
import site.litzs.pulse.ui.theme.WenKai

@Composable
internal fun ReadingStyle.typeface() = when (font) {
    0 -> FontFamily.Default
    1 -> FontFamily.Serif
    2 -> FontFamily.SansSerif
    3 -> FontFamily.Monospace
    7 -> WenKai
    else -> MaterialTheme.typography.bodyLarge.fontFamily
}

internal val ReadingStyle.page: Color get() = when (paper) {
    1 -> Color(0xfffaf2df)
    2 -> Color(0xff172333)
    else -> Panel
}
internal val ReadingStyle.foreground: Color get() = if (paper == 2) Color(0xffe6ebf2) else Print
internal val ReadingStyle.muted: Color get() = if (paper == 2) Color(0xffb6c4d7) else Quiet
internal val ReadingStyle.accent: Color get() = if (paper == 2) Foam else Tide

private fun imported(c: Context, uri: Uri, style: ReadingStyle): ReadingStyle {
    require(uri.scheme == "content")
    val bytes = ByteArray(65537)
    var count = 0
    requireNotNull(c.contentResolver.openInputStream(uri)).use { input ->
        while (count < bytes.size) {
            val read = input.read(bytes, count, bytes.size - count)
            if (read <= 0) break
            count += read
        }
    }
    require(count in 1..65536)
    val json = JSONObject(String(bytes, 0, count, Charsets.UTF_8).removePrefix("\uFEFF"))
    return style.importDisplay(json)
}

@Composable
internal fun ReaderPreferences(original: ReadingStyle, actions: ReaderActions, close: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var style by remember { mutableStateOf(original) }
    var status by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                style = withContext(Dispatchers.IO) { imported(c, uri, style) }
                status = "已预览可识别的排版与手势。保存后生效，其他设置保持不变。"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "请选用 Read You 导出的排版或手势 JSON 文件，大小不超过 64 KB。当前设置未改动。"
            }
            scroll.scrollTo(0)
        }
    }
    LibrarySheet("阅读偏好", close, "仅当前账号 · 保存后生效") {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (status.isNotEmpty()) Notice(status)
            Text("天刚微亮，沿河的第一班渡船已靠岸。", Modifier.fillMaxWidth()
                .background(style.page, RoundedCornerShape(18.dp)).border(1.dp, Line, RoundedCornerShape(18.dp))
                .padding(18.dp), color = style.foreground, fontFamily = style.typeface(),
                fontSize = style.size.sp, lineHeight = (style.size * style.height).sp,
                letterSpacing = style.spacing.sp, fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Normal)
            Options(listOf("白纸", "浅米", "夜间"), style.paper) { style = style.copy(paper = it) }
            val fontCodes = listOf(8, 7, 0, 1, 2, 3)
            Options(listOf("随应用", "霞鹜文楷", "系统", "衬线", "无衬线", "等宽"), fontCodes.indexOf(style.font)) {
                style = style.copy(font = fontCodes[it])
            }
            ReadingSlider("字号", style.size.toFloat(), 14f..32f, 1f) { style = style.copy(size = it.roundToInt()) }
            ReadingSlider("行距", style.height, 1.2f..2.2f, .05f) { style = style.copy(height = it) }
            ReadingSlider("段距", style.gap.toFloat(), 3f..24f, 1f) { style = style.copy(gap = it.roundToInt()) }
            ReadingSlider("字距", style.spacing, -1f..4f, .1f) { style = style.copy(spacing = it) }
            ReadingSlider("列表缩进", style.indent.toFloat(), 10f..30f, 1f) { style = style.copy(indent = it.roundToInt()) }
            PreferenceFlag("加粗正文", style.bold) { style = style.copy(bold = it) }
            PreferenceFlag("识别 Markdown", style.markdown) { style = style.copy(markdown = it) }
            PreferenceFlag("精简列表，隐藏摘要", style.compact) { style = style.copy(compact = it) }
            PreferenceFlag("启用本机简报", style.recommend) { style = style.copy(recommend = it) }
            HorizontalDivider(color = Line)
            Strong("列表手势")
            val gestures = SwipeAction.entries.map { it.label }
            Small("向左滑")
            Options(gestures, style.left.ordinal) { style = style.copy(left = SwipeAction.entries[it]) }
            Small("向右滑")
            Options(gestures, style.right.ordinal) { style = style.copy(right = SwipeAction.entries[it]) }
            PreferenceFlag("打开正文时标为已读", style.markOnOpen) { style = style.copy(markOnOpen = it) }
            Small("已读与星标会同步到 FreshRSS。长按可打开文章操作，取消滑动不会提交。", lines = 3)
            HorizontalDivider(color = Line)
            Strong("沿用 Read You · Litz")
            Small("在原应用导出「字体与阅读排版」和「启动与手势」设置，选择 JSON 文件查看效果。忽略账号、登录和自动标记设置。", lines = 4)
            OutlinedButton({ picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                Modifier.fillMaxWidth()) { Text("导入 Read You 设置") }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ style = ReadingStyle(); status = "已切换为默认预览，保存后生效。" }) { Text("恢复默认") }
            Spacer(Modifier.weight(1f))
            TextButton(close) { Text("取消") }
            Button({
                val chosen = style
                actions.work { this.style(chosen) }
                close()
            }) { Text("保存偏好") }
        }
    }
}

@Composable
private fun ReadingSlider(title: String, value: Float, range: ClosedFloatingPointRange<Float>, step: Float,
                          change: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Strong(title, 14, modifier = Modifier.width(64.dp))
        Slider(value, { change(((it / step).roundToInt() * step).coerceIn(range)) },
            Modifier.weight(1f), valueRange = range)
        Small(if (step == 1f) value.roundToInt().toString() else String.format(Locale.ROOT, "%.2f", value),
            Tide, Modifier.width(42.dp))
    }
}

@Composable
private fun PreferenceFlag(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { change(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Strong(label, 15, modifier = Modifier.weight(1f), lines = 2)
        Switch(checked, change)
    }
}
