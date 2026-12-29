package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun NasSections(section: NasList, select: (NasList) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 310.dp || LocalDensity.current.fontScale > 1.32f
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Paper)
            .then(if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
            .padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            NasList.entries.filterNot { it == NasList.FAVORITES }.forEach { tab ->
                val current = section == tab
                Box((if (compact) Modifier.widthIn(min = 68.dp) else Modifier.weight(1f))
                    .heightIn(min = 46.dp).clip(RoundedCornerShape(15.dp))
                    .background(if (current) Navy else Color.Transparent)
                    .selectable(current, role = Role.Tab) { if (!current) select(tab) }
                    .padding(horizontal = 4.dp, vertical = 7.dp), contentAlignment = Alignment.Center) {
                    Strong(tab.title, 16, if (current) Color.White else Quiet)
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.NasFlatTracks(
    profile: NasProfile,
    rows: NasPage,
    scroll: LazyListState,
    extend: (NasPage) -> Unit,
    play: (List<Track>, Track?) -> Unit,
    save: (List<Track>) -> Unit,
    actions: (Track) -> Unit,
) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val revision = remember(profile) { NasAccess.changes.value }
    val newest by rememberUpdatedState(rows)
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var selecting by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf<Job?>(null) }
    var banner by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    val batch = rows.tracks
    val subset = remember(batch, selected) { batch.filter { it.key in selected } }
    val busy = loading != null
    val deck = LitzPlayer.state.collectAsState()
    val playingKey by remember { derivedStateOf { deck.value.track?.key } }
    var queueTail by remember { mutableStateOf<NasQueueTail?>(null) }
    fun select(song: Track) {
        selecting = true
        selected = if (song.key in selected) selected - song.key else selected + song.key
    }
    fun clear() { selecting = false; selected = emptySet() }
    fun load(throughEnd: Boolean, done: (List<Track>) -> Unit = {}) {
        if (loading != null) return
        problem = ""
        banner = ""
        var page = newest
        if (!page.more) { done(page.tracks); return }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                do {
                    page = page.moreSongs(c, profile, revision)
                    ensureActive()
                    if (revision != NasAccess.changes.value || !Part.MUSIC.enabled(c)) return@launch
                    extend(page)
                    if (page.more && throughEnd) delay(90)
                } while (page.more && throughEnd)
                done(page.tracks)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem = playbackIssue(e) }
            finally { loading = null }
        }
        loading = job
        job.start()
    }
    fun playFrom(song: Track?) {
        val start = if (selecting) subset else batch
        if (start.isEmpty()) return
        play(start, song)
        if (selecting || !rows.more) return
        val queue = NasQueueTail(LitzPlayer.state.value.ids, start)
        if (!queue.matches(LitzPlayer.state.value)) return
        // Start immediately. The player can keep playing while its queue grows.
        // A user's manual edit, reorder or playback of another collection wins.
        queueTail = queue
    }
    val nearEnd by remember(scroll, rows.songPage) {
        derivedStateOf { (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= batch.size - 12 }
    }
    LaunchedEffect(nearEnd, rows.songPage, busy, queueTail) {
        if (busy) return@LaunchedEffect
        val queue = queueTail
        if (queue != null) {
            queueTail = null
            if (queue.matches(LitzPlayer.state.value)) load(true) { whole ->
                queue.append(c, whole)?.let { if (!it.accepted) problem = it.hint }
            }
        } else if (nearEnd && rows.more && problem.isBlank() && banner.isEmpty()) load(false)
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SoftSea)
        .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val count = if (selecting) subset.size else batch.size
        Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
            .clickable(enabled = count > 0, onClickLabel = if (selecting) "播放所选" else "播放全部") { playFrom(null) }
            .testTag("nas-play-songs").padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.size(42.dp).background(Tide, CircleShape), contentAlignment = Alignment.Center) {
                Glyph(Mark.PLAY, Color.White, 21.dp)
            }
            Column(Modifier.weight(1f)) {
                Strong(if (selecting) "播放所选" else "播放全部", 16, Navy)
                Small(if (selecting) "已选 " + count + " 首" else count.toString() + (if (rows.more) "+ 首" else " 首"), Tide)
            }
        }
        IconButton(onClick = {
            if (selecting) save(subset) else load(true, save)
        }, enabled = count > 0 && !busy) {
            Glyph(Mark.BOOKMARK, Tide, 23.dp, if (selecting) "所选加入歌单" else "全部加入歌单")
        }
        IconButton(onClick = {
            if (selecting) banner = LitzPlayer.append(c, subset).hint
            else load(true) { banner = LitzPlayer.append(c, it).hint }
        }, enabled = count > 0 && !busy) {
            Glyph(Mark.ADD, Tide, 23.dp, if (selecting) "所选加到队尾" else "全部加到队尾")
        }
        IconButton(onClick = { if (selecting) clear() else selecting = true }) {
            Glyph(if (selecting) Mark.CLOSE else Mark.DONE, Tide, 22.dp, if (selecting) "取消多选" else "多选歌曲")
        }
    }
    if (selecting) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !busy && batch.isNotEmpty(), onClick = {
                if (selected.size == batch.size && !rows.more) selected = emptySet()
                else load(true) { all -> selected = all.mapTo(linkedSetOf()) { it.key } }
            }) { Text(if (selected.size == batch.size && !rows.more) "清空选择" else "全选歌曲") }
            Spacer(Modifier.weight(1f))
            if (subset.isNotEmpty()) OfflineButton(subset, compact = true)
        }
    }
    if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
        LinearProgressIndicator(Modifier.weight(1f))
        TextButton({ loading?.cancel(); banner = "已停止读取，保留当前列表" }) { Text("停止读取") }
    }
    if (problem.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
        Small(problem, Copper, Modifier.weight(1f), lines = 3)
        if (rows.more) TextButton({ load(false) }) { Text("重试") }
    } else if (banner.isNotEmpty()) Small(banner, Tide, lines = 2)
    LazyColumn(Modifier.weight(1f).testTag("nas-recordings"), state = scroll,
        contentPadding = PaddingValues(bottom = 18.dp)) {
        if (batch.isEmpty() && !rows.more) item { Notice("没有可播放的歌曲，可检查飞牛的索引或打开专辑。") }
        itemsIndexed(batch, key = { _, t -> t.key }) { index, t ->
            val picked = t.key in selected
            val playing = t.key == playingKey
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
                .background(if (picked) SoftSea else if (playing) Paper else Color.Transparent)
                .combinedClickable(onClick = { if (selecting) select(t) else playFrom(t) },
                    onLongClick = { select(t) }, onLongClickLabel = "选择歌曲")
                .testTag("nas-song-" + index).padding(vertical = 7.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                Cover(t, 52.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Strong(t.name, 17, if (playing) Tide else Print)
                    Small(listOf(t.artist, t.album).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                        .ifBlank { t.pressing.sourceCodec.ifBlank { "飞牛音乐" } }, lines = 1)
                }
                if (selecting) {
                    Checkbox(checked = picked, onCheckedChange = null)
                    Spacer(Modifier.width(5.dp))
                } else {
                    if (t.length.isNotEmpty()) Small(t.length)
                    IconButton({ actions(t) }) { Glyph(Mark.MORE, Quiet, 21.dp, "曲目操作 " + t.name) }
                }
            }
        }
    }
}
