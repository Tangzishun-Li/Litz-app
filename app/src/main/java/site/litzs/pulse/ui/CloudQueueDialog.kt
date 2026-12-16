package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import site.litzs.pulse.data.*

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
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { CloudCopies(emptyList(), emptyList(), emptyMap()) }
    }
    return snapshot
}

@Composable
internal fun CloudQueueDialog(
    selection: List<Track>, submitted: Set<String>, copies: CloudCopies?, busy: Boolean,
    close: () -> Unit, send: (List<Track>) -> Unit,
) {
    val songs = remember(selection, submitted, copies) { cloudQueue(selection, submitted, copies) }
    val skipped = selection.size - songs.size
    AlertDialog(onDismissRequest = close, title = { Strong("交给飞牛入库", 19) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    copies == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    songs.isEmpty() -> Text("没有需要新增的任务。已有副本可直接播放，失败的任务可在管理中重试。")
                    songs.size > 100 -> Text("还有 " + songs.size + " 首待入库。请分批选择，每次最多提交 100 首。")
                    else -> {
                        Text("将 " + songs.size + " 首加入入库队列。请确认你有权保存这些音频。")
                        songs.take(3).forEach { Small(it.name + " · " + it.artist, Print) }
                        if (songs.size > 3) Small("另有 " + (songs.size - 3) + " 首")
                        Small("接收端上线后领取，未配对时可在管理里连接飞牛。", lines = 3)
                    }
                }
                if (skipped > 0) Small("跳过 " + skipped + " 项重复歌曲、已有副本或任务。", Tide, lines = 3)
            }
        },
        confirmButton = {
            if (songs.size in 1..100) TextButton({
                if (copies?.current() == true && !busy) send(songs)
            }, enabled = !busy && copies != null) { Text("加入队列") }
        },
        dismissButton = { TextButton(close) { Text("取消") } })
}
