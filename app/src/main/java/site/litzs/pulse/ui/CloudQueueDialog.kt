package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.data.*

private sealed class QualityLoad {
    object Loading : QualityLoad()
    data class Unavailable(val message: String) : QualityLoad()
    data class Ready(val support: MusicQualitySupport) : QualityLoad()
}

@Composable
internal fun rememberCloudCopies(enabled: Boolean = true): CloudCopies? {
    if (!enabled) return null
    val c = LocalContext.current.applicationContext
    val revision by ListeningLibrary.catalogRevision.collectAsState()
    val nas by NasAccess.changes.collectAsState()
    val server by ServiceProfile.revision.collectAsState()
    val receipts by DownloadReview.revision.collectAsState()
    var snapshot by remember(nas, server, receipts) { mutableStateOf<CloudCopies?>(null) }
    LaunchedEffect(nas, server, receipts, revision) {
        snapshot = try {
            CloudCopies.read(c)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CloudCopies(emptyList(), emptyList(), emptyMap())
        }
    }
    return snapshot
}

@Composable
internal fun CloudQueueDialog(
    selection: List<Track>, submitted: Set<String>, copies: CloudCopies?, busy: Boolean,
    close: () -> Unit, send: (List<Track>) -> Unit,
) {
    CloudQueueDialog(selection, submitted, copies, busy, close, null) { songs, _ -> send(songs) }
}

@Composable
internal fun CloudQueueDialog(
    selection: List<Track>, submitted: Set<String>, copies: CloudCopies?, busy: Boolean,
    close: () -> Unit, qualityProbe: (suspend () -> MusicQualitySupport?)?,
    send: (List<Track>, String?) -> Unit,
) {
    val songs = remember(selection, submitted, copies) { cloudQueue(selection, submitted, copies) }
    val skipped = selection.size - songs.size
    val legacy = "当前服务器不支持手动音质选择（未声明能力），将按自动档入库。"
    val probe by rememberUpdatedState(qualityProbe)
    var load by remember(selection) {
        mutableStateOf<QualityLoad>(
            if (qualityProbe == null) QualityLoad.Unavailable(legacy) else QualityLoad.Loading
        )
    }
    var quality by remember(selection) { mutableStateOf(MUSIC_QUALITY_AUTO) }
    LaunchedEffect(selection, qualityProbe != null) {
        val current = probe ?: return@LaunchedEffect
        load = try {
            current()?.let { QualityLoad.Ready(it) }
                ?: QualityLoad.Unavailable(legacy)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            QualityLoad.Unavailable("暂时无法确认服务器音质能力，将按自动档入库，不伪装为手选档位。")
        }
    }
    val ready = load as? QualityLoad.Ready
    val support = ready?.support
    val options = support?.options.orEmpty()
    val neteaseOnly = songs.all { it.source == "netease" && it.song }
    val chosen = support?.option(quality) ?: options.firstOrNull { it.value == MUSIC_QUALITY_AUTO }
    val fits = chosen?.let { option ->
        option.value == MUSIC_QUALITY_AUTO || option.maxDuration <= 0 ||
            songs.all { it.duration <= option.maxDuration }
    } ?: true
    val canSendQuality = when (load) {
        is QualityLoad.Loading -> false
        is QualityLoad.Unavailable -> true
        is QualityLoad.Ready -> chosen?.available == true && fits &&
            (chosen?.value == MUSIC_QUALITY_AUTO || neteaseOnly)
    }
    val sentQuality = if (support != null) quality else null
    AlertDialog(onDismissRequest = close, title = { Strong("交给飞牛入库", 19) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    copies == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    songs.isEmpty() -> Text("没有需要新增的任务。这里只检查已知副本和入库记录。若飞牛缺歌，请在个人歌单的「飞牛自动入库」核对文件，或在入库任务里重试失败项。")
                    songs.size > 100 -> Text("还有 " + songs.size + " 首待入库。请分批选择，每次最多提交 100 首。")
                    else -> {
                        Text("将 " + songs.size + " 首加入入库队列。请确认你有权保存这些音频。")
                        songs.take(3).forEach { Small(it.name + " · " + it.artist, Print) }
                        if (songs.size > 3) Small("另有 " + (songs.size - 3) + " 首")
                        Small("接收端上线后领取，未配对时可在管理里连接飞牛。", lines = 3)
                    }
                }
                if (skipped > 0) Small("跳过 " + skipped + " 项重复歌曲、已有副本或任务。", Tide, lines = 3)
                if (songs.isNotEmpty()) {
                    HorizontalDivider()
                    when (val state = load) {
                        is QualityLoad.Loading -> {
                            Text("入库音质")
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Small("正在核对当前账号与接收端的音质能力…", lines = 2)
                        }
                        is QualityLoad.Unavailable -> {
                            Text("入库音质")
                            Small(state.message, Copper, lines = 3)
                        }
                        is QualityLoad.Ready -> {
                            Text("入库音质")
                            val info = state.support
                            if (info.note.isNotBlank()) Small(info.note, Copper, lines = 3)
                            Small(
                                "自动档由服务按当前账号权益与接收端资源选择，默认任务保持自动档、不升档；" +
                                    "手动档位按当前账号与所选歌曲逐曲核对免费下载权益、非试听与资源上限，" +
                                    "不可用会标明原因并在提交时再次核对；无损本批关闭，仅提供可验证的 MP3 档位。",
                                lines = 5,
                            )
                            if (!neteaseOnly) {
                                Small("手动音质选择仅适用于网易云歌曲；其他来源保持自动档。", Copper, lines = 3)
                            }
                            info.options.forEach { option ->
                                val fitsOption = option.value == MUSIC_QUALITY_AUTO ||
                                    option.maxDuration <= 0 || songs.all { it.duration <= option.maxDuration }
                                val selectable = (option.value == MUSIC_QUALITY_AUTO || info.manual) &&
                                    option.available && fitsOption &&
                                    (option.value == MUSIC_QUALITY_AUTO || neteaseOnly)
                                val on = option.value == quality
                                val reason = when {
                                    !option.available -> option.reasonText.ifBlank {
                                        musicQualityReasonText(option.reason)
                                    }
                                    !fitsOption -> "所选歌曲超过该档位时长上限（最长 " + option.maxDuration + " 秒）"
                                    !info.manual && option.value != MUSIC_QUALITY_AUTO ->
                                        "当前服务未提供手动档位"
                                    !neteaseOnly && option.value != MUSIC_QUALITY_AUTO ->
                                        "仅网易云歌曲支持手动音质选择"
                                    else -> ""
                                }
                                Row(
                                    Modifier.fillMaxWidth()
                                        .testTag("quality-" + option.value)
                                        .selectable(
                                            selected = on,
                                            enabled = selectable,
                                            role = Role.RadioButton,
                                        ) { if (selectable) quality = option.value }
                                        .padding(vertical = 5.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    RadioButton(selected = on, onClick = null, enabled = selectable)
                                    Column(Modifier.weight(1f)) {
                                        Strong(option.label, 15, if (selectable) Print else Quiet)
                                        if (option.detail.isNotBlank()) Small(option.detail, Quiet, lines = 2)
                                        if (reason.isNotBlank()) Small(reason, Copper, lines = 3)
                                    }
                                }
                            }
                            if (chosen != null) {
                                Small(
                                    "当前选择：" + chosen.label + if (chosen.value == MUSIC_QUALITY_AUTO) "（默认）" else "",
                                    Tide,
                                    lines = 2,
                                )
                            }
                            if (info.accountWarning.isNotBlank()) {
                                Small("上游音质探测提示：" + info.accountWarning, Quiet, lines = 2)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (songs.size in 1..100) TextButton({
                if (copies?.current() == true && !busy && canSendQuality) send(songs, sentQuality)
            }, enabled = !busy && copies != null && canSendQuality) { Text("加入队列") }
        },
        dismissButton = { TextButton(close) { Text("取消") } })
}
