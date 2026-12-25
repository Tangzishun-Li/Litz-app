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
    4 -> FontFamily.Cursive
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

internal fun readReaderFile(c: Context, uri: Uri, maxBytes: Int): String {
    require(uri.scheme == "content")
    val bytes = ByteArray(maxBytes + 1)
    var count = 0
    requireNotNull(c.contentResolver.openInputStream(uri)).use { input ->
        while (count < bytes.size) {
            val read = input.read(bytes, count, bytes.size - count)
            if (read <= 0) break
            count += read
        }
    }
    require(count in 1..maxBytes)
    return String(bytes, 0, count, Charsets.UTF_8).removePrefix("\uFEFF")
}

@Composable
internal fun ReaderPreferences(
    original: ReadingStyle, actions: ReaderActions, gestures: Boolean = false, close: () -> Unit,
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var style by remember { mutableStateOf(original) }
    var status by remember { mutableStateOf("") }
    var imported by remember { mutableStateOf<JSONObject?>(null) }
    var groups by remember { mutableStateOf(ReaderGroup.entries.toSet()) }
    var tab by remember { mutableIntStateOf(if (gestures) 2 else 0) }
    val scroll = key(tab) { rememberScrollState() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                imported = withContext(Dispatchers.IO) {
                    val file = JSONObject(readReaderFile(c, uri, 65536))
                    portableStyle(file, ReaderGroup.entries.toSet()).also { require(it.length() > 0) }
                }
                groups = ReaderGroup.entries.toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "请选用 Read You 导出的排版或手势 JSON 文件，大小不超过 64 KB。当前设置未改动。"
            }
            scroll.scrollTo(0)
        }
    }
    LibrarySheet("阅读偏好", close, "仅当前账号 · 保存后生效") {
        ReaderSegments(listOf("正文排版", "图片与列表", "手势与操作"), tab) { tab = it }
        Spacer(Modifier.height(16.dp))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (status.isNotEmpty()) Notice(status)
            if (tab == 0) {
                Text("天刚微亮，沿河的第一班渡船已靠岸。", Modifier.fillMaxWidth()
                    .background(style.page, RoundedCornerShape(18.dp)).border(1.dp, Line, RoundedCornerShape(18.dp))
                    .padding(18.dp), color = style.foreground, fontFamily = style.typeface(),
                    fontSize = style.size.sp, lineHeight = (style.size * style.height).sp,
                    letterSpacing = style.spacing.sp, fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Normal)
                ReaderSegments(listOf("白纸", "浅米", "夜间"), style.paper) { style = style.copy(paper = it) }
                val fontCodes = listOf(8, 7, 0, 1, 2, 3, 4)
                ReaderSegments(listOf("随应用", "霞鹜文楷", "系统", "衬线", "无衬线", "等宽", "手写"), fontCodes.indexOf(style.font)) {
                    style = style.copy(font = fontCodes[it])
                }
                ReadingSlider("字号", style.size.toFloat(), 14f..32f, 1f) { style = style.copy(size = it.roundToInt()) }
                ReadingSlider("行距", style.height, 1.2f..2.2f, .05f) { style = style.copy(height = it) }
                ReadingSlider("段距", style.gap.toFloat(), 3f..24f, 1f) { style = style.copy(gap = it.roundToInt()) }
                ReadingSlider("字距", style.spacing, -1f..4f, .1f) { style = style.copy(spacing = it) }
                ReadingSlider("列表缩进", style.indent.toFloat(), 10f..30f, 1f) { style = style.copy(indent = it.roundToInt()) }
                ReadingSlider("页边距", style.margin.toFloat(), 10f..48f, 1f) { style = style.copy(margin = it.roundToInt()) }
                ReadingSlider("朗读速度", style.readSpeed, .6f..2f, .1f) { style = style.copy(readSpeed = it) }
                val alignments = listOf("左对齐", "右对齐", "居中", "两端对齐")
                Small("正文对齐")
                ReaderSegments(alignments, style.align) { style = style.copy(align = it) }
                Small("标题对齐")
                ReaderSegments(alignments, style.titleAlign) { style = style.copy(titleAlign = it) }
                PreferenceFlag("加粗标题", style.titleBold) { style = style.copy(titleBold = it) }
                PreferenceFlag("英文标题大写", style.titleUppercase) { style = style.copy(titleUppercase = it) }
                Small("小标题对齐")
                ReaderSegments(alignments, style.subheadAlign) { style = style.copy(subheadAlign = it) }
                PreferenceFlag("加粗小标题", style.subheadBold) { style = style.copy(subheadBold = it) }
                PreferenceFlag("英文小标题大写", style.subheadUppercase) { style = style.copy(subheadUppercase = it) }
                PreferenceFlag("加粗正文", style.bold) { style = style.copy(bold = it) }
                PreferenceFlag("加粗英文单词的前半部分", style.focusWords) { style = style.copy(focusWords = it) }
                PreferenceFlag("识别 Markdown", style.markdown) { style = style.copy(markdown = it) }
                PreferenceFlag("优先阅读已下载的全文", style.preferFull) { style = style.copy(preferFull = it) }
                PreferenceFlag("下滑阅读时收起工具栏", style.hideBars) { style = style.copy(hideBars = it) }
                PreferenceFlag("分享时仅发送链接", style.shareLinkOnly) { style = style.copy(shareLinkOnly = it) }
            }
            if (tab == 1) {
                Strong("自动访问与隐私")
                PreferenceFlag("自动载入图片和来源头像", style.autoImages) {
                    style = style.copy(autoImages = it, showImage = it || style.showImage)
                }
                PreferenceFlag("打开短文时自动补全", style.autoFull) { style = style.copy(autoFull = it) }
                Small("公开图片和全文会直接访问原站，对方能看到你的网络地址。网关图片仅向已配对网关请求。关闭后只在点按时访问。仅对当前账号生效。", lines = 5)
                HorizontalDivider(color = Line)
                Strong("图片")
                PreferenceFlag("显示文章配图", style.showImage) {
                    style = style.copy(showImage = it, autoImages = it && style.autoImages)
                }
                PreferenceFlag("显示来源头像", style.showIcon) { style = style.copy(showIcon = it) }
                PreferenceFlag("图片优先铺满宽度", style.maximize) { style = style.copy(maximize = it) }
                ReadingSlider("图片边距", style.picturePadding.toFloat(), 0f..48f, 1f) {
                    style = style.copy(picturePadding = it.roundToInt())
                }
                ReadingSlider("图片圆角", style.pictureCorners.toFloat(), 0f..48f, 1f) {
                    style = style.copy(pictureCorners = it.roundToInt())
                }
                HorizontalDivider(color = Line)
                Strong("最新文章")
                ReaderSegments(listOf("不显示摘要", "短摘要", "长摘要"), if (style.compact) 0 else if (style.longSummary) 2 else 1) {
                    style = style.copy(compact = it == 0, longSummary = it == 2)
                }
                PreferenceFlag("显示来源", style.showSource) { style = style.copy(showSource = it) }
                PreferenceFlag("显示时间", style.showTime) { style = style.copy(showTime = it) }
                PreferenceFlag("固定当前日期", style.stickyDate) { style = style.copy(stickyDate = it) }
                PreferenceFlag("未读列表默认最早优先", style.oldestUnread) { style = style.copy(oldestUnread = it) }
                Small("阅读状态提示")
                ReaderSegments(listOf("星标除外", "全部显示", "隐藏"), style.readIndicator) {
                    style = style.copy(readIndicator = it)
                }
                PreferenceFlag("启用本机简报", style.recommend) { style = style.copy(recommend = it) }
                Small("默认喜好期限")
                ReaderSegments(InterestEngine.durations.map { it.toString() + " 天" }, InterestEngine.durations.indexOf(style.voteDays)) {
                    style = style.copy(voteDays = InterestEngine.durations[it])
                }
            }
            if (tab == 2) {
                Strong("启动与手势")
                ReaderSegments(listOf("从首页打开", "从订阅打开"), if (style.subscriptionsFirst) 1 else 0) {
                    style = style.copy(subscriptionsFirst = it == 1)
                }
                ReaderSegments(listOf("全部", "未读", "星标"), style.initial.ordinal) {
                    style = style.copy(initial = ViewMode.entries[it])
                }
                val gestures = SwipeAction.entries.map { it.label }
                Small("向左滑")
                ReaderSegments(gestures, style.left.ordinal) { style = style.copy(left = SwipeAction.entries[it]) }
                Small("向右滑")
                ReaderSegments(gestures, style.right.ordinal) { style = style.copy(right = SwipeAction.entries[it]) }
                PreferenceFlag("打开正文时标为已读", style.markOnOpen) { style = style.copy(markOnOpen = it) }
                PreferenceFlag("滚过整篇卡片时标为已读", style.markOnScroll) { style = style.copy(markOnScroll = it) }
                PreferenceFlag("到顶下拉上一篇，读完上拉下一篇", style.swipeNext) { style = style.copy(swipeNext = it) }
                Small("在来源列表末尾上拉")
                ReaderSegments(listOf("无操作", "切换下一源", "先确认已读再切换"), style.nextSource) {
                    style = style.copy(nextSource = it)
                }
                Small(if (actions.session.localOnly)
                    "星标与已读写入本机 RSS 库（当前账号仅本机，不上传）；离线可操作，联网后也不会远端写入。长按可打开文章操作。"
                    else "星标与已读写入当前 RSS 阅读账号；离线时先保存在本机待同步，失败可在「待同步」中重试。长按可打开文章操作，取消滑动不会提交。",
                    lines = 4)
            }
            HorizontalDivider(color = Line)
            Strong("沿用 Read You · Litz")
            Small("选择原应用导出的 JSON，可分组导入列表、字体排版和手势。忽略登录、自动标记和原应用专属项目。", lines = 4)
            OutlinedButton({ picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                Modifier.fillMaxWidth()) { Text("导入 Read You 设置") }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ style = ReadingStyle(); status = "已切换为默认预览，保存后生效。" }) { Text("恢复默认") }
            Spacer(Modifier.weight(1f))
            TextButton(close) { Text("取消") }
            Button({
                val chosen = style
                actions.work { this.style(chosen); close() }
            }) { Text("保存偏好") }
        }
    }
    imported?.let { data ->
        AlertDialog({ imported = null }, title = { Text("合并选中的设置") }, text = {
            Column {
                Small("仅替换当前账号中所选类别的已识别字段，不改登录、通知和自动标记。", lines = 4)
                for (group in ReaderGroup.entries) {
                    val count = group.keys.count { data.has(it) }
                    if (count > 0) PreferenceFlag(group.title + " · " + count + " 项", group in groups) {
                        groups = if (it) groups + group else groups - group
                    }
                }
            }
        }, confirmButton = {
            TextButton({
                style = style.importDisplay(portableStyle(data, groups))
                status = "已合并到预览，保存后生效。"
                imported = null
            }, enabled = groups.any { group -> group.keys.any { data.has(it) } }) { Text("预览设置") }
        }, dismissButton = { TextButton({ imported = null }) { Text("取消") } })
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
internal fun PreferenceFlag(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { change(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Strong(label, 15, modifier = Modifier.weight(1f), lines = 2)
        Switch(checked, change)
    }
}
