package site.litzs.pulse.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import site.litzs.pulse.data.*

/** Keep the handoff independent from the home layout and playback window. */
@Composable
internal fun CloudPlaylistEntry(pairing: Pairing?, close: () -> Unit, play: (List<Track>, Track?) -> Unit) {
    if (pairing != null) {
        MusicFinder(pairing, close, cloudPlaylists = true, play = play)
        return
    }
    var saved by remember { mutableStateOf(false) }
    if (saved) ListeningShelf(MusicView.FAVORITES, close, play)
    else AlertDialog(onDismissRequest = close,
        title = { Text("网易云歌单") },
        text = { Text("搜索网易云歌单需要先在设置中配对服务器。你仍可查看已收藏的歌曲。") },
        confirmButton = { TextButton({ saved = true }) { Text("查看我喜欢") } },
        dismissButton = { TextButton(close) { Text("返回") } })
}
