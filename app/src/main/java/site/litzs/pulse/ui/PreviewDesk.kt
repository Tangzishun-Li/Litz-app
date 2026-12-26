package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.util.Locale
import site.litzs.pulse.data.*

@Composable
internal fun PreviewDesk(
    current: String,
    catalog: PreviewStatus,
    busy: Boolean,
    refresh: () -> Unit,
    choose: (Release) -> Unit
) {
    val installed = LitzVersion.read(current)
    var requested by remember { mutableStateOf<Release?>(null) }
    val enabled = !busy && !catalog.loading
    val canChoose = enabled && !catalog.unavailable
    PanelBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Strong("模块预览", 18)
                Small("手动查看 · 不参与每日提醒")
            }
            TextButton(onClick = refresh, enabled = enabled) {
                Text(if (catalog.queried) "重新查询" else "查看预览版")
            }
        }
        Spacer(Modifier.height(10.dp))
        if (catalog.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        when {
            catalog.issue.isNotEmpty() -> Small(catalog.issue, Copper, lines = 4)
            catalog.unavailable -> Small(
                if (catalog.choices.isEmpty()) "暂时无法获取预览版，请检查网络后重试。"
                else "查询失败，仍显示上一次的结果。请联网重试。", Copper, lines = 3)
            !catalog.queried -> Small("音乐、阅读、兴趣馆和 RSS 分开试用。只在你点选时查询和下载。", lines = 4)
            catalog.choices.isEmpty() && !catalog.loading -> Small("当前没有已发布的模块预览包。")
        }
        catalog.choices.forEach { release ->
            val channel = release.channel ?: return@forEach
            val active = release.name == current
            val eligible = release.eligibleFrom(current)
            val (icon, tint, paper) = when (channel) {
                PreviewChannel.MUSIC -> Triple(Mark.MUSIC, Copper, SoftOrange)
                PreviewChannel.READER -> Triple(Mark.READ, Tide, SoftSea)
                PreviewChannel.INTERESTS -> Triple(Mark.BOOKMARK, Plum, SoftPlum)
                PreviewChannel.RSS -> Triple(Mark.RSS, Lime, SoftBlue)
                PreviewChannel.INTEGRATED -> Triple(Mark.SERVER, Tide, SoftSea)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().testTag("preview-" + channel.suffix)
                    .clip(RoundedCornerShape(17.dp)).background(if (active) paper else Paper)
                    .clickable(enabled = canChoose && eligible && !active, role = Role.Button,
                        onClickLabel = "查看" + channel.title + "预览版说明") { requested = release }
                    .padding(horizontal = 12.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Badge(icon, tint, if (active) Panel else paper, 38.dp)
                Column(Modifier.weight(1f)) {
                    Strong(channel.title, 16)
                    Small(channel.summary, lines = 2)
                    val size = String.format(Locale.ROOT, "%.1f MiB", release.bytes / 1048576.0)
                    Small(release.name + "  ·  " + size, lines = 2)
                }
                Strong(when {
                    active -> "使用中"
                    !eligible && release.versionCode != null -> "不可覆盖"
                    !eligible -> "较早版本"
                    installed?.channel != null -> "切换"
                    else -> "试用"
                }, 13, if (eligible || active) tint else Quiet)
            }
        }
        if (catalog.choices.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Small("同一批预览可以互切。升级到更高的正式版后，不能覆盖回旧预览。", lines = 4)
        }
    }
    requested?.let { item ->
        AlertDialog(
            onDismissRequest = { requested = null },
            title = { Text("试用" + item.channel?.title.orEmpty() + "预览版") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Strong(current + " → " + item.name, 16, Lime, lines = 3)
                    Text("这一版可试用" + item.channel?.summary.orEmpty() + "。")
                    Text("会覆盖当前应用，其他预览独有的功能会暂时不可用。请保留现有安装。")
                    Text("安装前会保存设置恢复点。重要书籍、歌单等资料建议先单独备份。")
                    Small("下载后还需要你在系统安装器里确认。", lines = 2)
                }
            },
            confirmButton = {
                Button(onClick = { requested = null; choose(item) },
                    enabled = canChoose && item in catalog.choices) { Text("下载并校验") }
            },
            dismissButton = { TextButton(onClick = { requested = null }) { Text("取消") } }
        )
    }
}
