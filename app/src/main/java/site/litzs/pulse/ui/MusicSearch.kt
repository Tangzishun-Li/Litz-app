package site.litzs.pulse.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction

/** Lives with the desk, not a destination animation. The user's terms never go in settings. */
internal class SearchShelf {
    var term by mutableStateOf("")
    var zone by mutableStateOf(MusicOrigin.PHONE)
    var provider by mutableStateOf("mix")
    var results by mutableStateOf<List<SearchHit>>(emptyList())
    var expanded by mutableStateOf(setOf<String>())
    var previous by mutableStateOf("")
    val state = LazyListState()
    var job: Job? = null
    private var profiles: Long? = null
    private var hasSelection = false
    private fun clearResults() {
        job?.cancel()
        job = null
        results = emptyList()
        expanded = emptySet()
        previous = ""
    }
    fun initialSource(server: Boolean, nas: Boolean) {
        if (!hasSelection) change(when {
            server -> MusicOrigin.ALL
            nas -> MusicOrigin.NAS
            else -> MusicOrigin.PHONE
        })
    }
    fun change(next: MusicOrigin) {
        hasSelection = true
        if (zone == next) return
        clearResults()
        zone = next
    }
    fun refreshProfiles(revision: Long) {
        // Results include closures for fetching the next page. Never reuse one from an old library.
        if (profiles != null && profiles != revision && (zone == MusicOrigin.NAS || zone == MusicOrigin.ALL))
            clearResults()
        profiles = revision
    }
}

@Composable
internal fun MusicSearch(
    pairing: Pairing?, shelf: SearchShelf, doors: MusicDoors, play: PlaySelection,
    onlineActions: (Track) -> Unit, advanced: () -> Unit
) {
    val profiles by NasAccess.changes.collectAsStateWithLifecycle()
    key(profiles) { SearchContent(pairing, shelf, doors, play, onlineActions, advanced, profiles) }
}

@Composable
private fun SearchContent(
    pairing: Pairing?, shelf: SearchShelf, doors: MusicDoors, play: PlaySelection,
    onlineActions: (Track) -> Unit, advanced: () -> Unit, profiles: Long
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val finder = remember(pairing) { SongSearch(c) { q, key -> MusicApi.search(pairing, q.term, q.provider, q.kind.api, key) } }
    var hasNas by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(false) }
    var choice by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<Track?>(null) }
    var group by remember { mutableStateOf<Pair<MusicScope, MusicPage>?>(null) }
    var issue by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf<List<Track>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val zones = MusicOrigin.entries.filter { it != MusicOrigin.ONLINE || doors.online }
    val targets = SearchSessions.targets(shelf.zone, hasNas, doors.online, shelf.provider)
    LaunchedEffect(shelf, profiles) {
        shelf.refreshProfiles(profiles)
        if (shelf.zone !in zones) shelf.change(MusicOrigin.PHONE)
        hasNas = withContext(Dispatchers.IO) { runCatching { NasAccess.read(c) != null }.getOrDefault(false) }
        shelf.initialSource(doors.online, hasNas)
        checked = true
    }
    DisposableEffect(shelf) {
        onDispose {
            shelf.job?.cancel()
            shelf.results = shelf.results.filter { it.page != null || it.error.isNotEmpty() }
        }
    }
    fun submit() {
        if (!checked || targets.isEmpty()) { issue = "请先连接飞牛"; return }
        val query = shelf.term.trim()
        if (query.isEmpty() && shelf.zone != MusicOrigin.PHONE) { issue = "请先填写关键词"; return }
        shelf.job?.cancel()
        focus.clearFocus()
        issue = ""
        shelf.previous = query
        shelf.results = targets.map { SearchHit(it) }
        shelf.expanded = emptySet()
        shelf.job = scope.launch {
            shelf.state.requestScrollToItem(0)
            SearchSessions.collect(targets, query, lookup = finder::submit) { hit ->
                shelf.results = shelf.results.map { if (it.from == hit.from) hit else it }
            }
        }
    }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { issue = ""; action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = "暂时无法打开，请重试" }
            finally { busy = false }
        }
    }
    val hits = if (checked) shelf.results else emptyList()
    val editions by produceState(emptyList<SongEdition>(), hits) {
        if (hits.none { it.page != null }) value = emptyList()
        else value = withContext(Dispatchers.Default) {
            SearchSessions.versions(hits.flatMap { it.page?.songs.orEmpty() })
        }
    }
    val tracks = remember(editions) { editions.flatMap { it.items } }
    val loading = hits.any { it.page == null && it.error.isEmpty() }
    val from = targets.joinToString("、") { it.title }
    val platformEditable = shelf.zone == MusicOrigin.ONLINE && targets.any { it.scope == MusicScope.ONLINE }
    Column(Modifier.fillMaxSize().padding(horizontal = 17.dp).testTag("music-search")) {
        Options(zones.map { it.title }, zones.indexOf(shelf.zone).coerceAtLeast(0)) { i ->
            if (!busy) { issue = ""; shelf.change(zones[i]) }
        }
        OutlinedTextField(shelf.term, { shelf.term = it.take(72) }, Modifier.fillMaxWidth().padding(top = 6.dp)
            .testTag("music-finder-query"), singleLine = true, shape = Corners,
            placeholder = { Text("歌名、歌手、专辑或歌单") },
            trailingIcon = { IconButton(::submit, enabled = !busy && checked && targets.isNotEmpty()) {
                Glyph(Mark.SEARCH, Tide, 22.dp, "在" + shelf.zone.title + "搜索")
            } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { if (!busy) submit() }))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Small(if (from.isEmpty()) "尚未连接" else "搜索范围  ·  " + from, modifier = Modifier.weight(1f), lines = 2)
            if (platformEditable) Box {
                TextButton({ choice = true }, enabled = !busy) { Text("换平台") }
                DropdownMenu(choice, { choice = false }) {
                    Track.origins.forEach { (k, label) ->
                        DropdownMenuItem({ Text(label) }, {
                            choice = false
                        if (k != shelf.provider) {
                            shelf.job?.cancel()
                            shelf.provider = k
                            shelf.results = emptyList()
                            shelf.expanded = emptySet()
                            shelf.previous = ""
                        }
                        })
                    }
                }
            }
            TextButton(advanced) { Text("分源搜索") }
        }
        if (issue.isNotEmpty()) Notice(issue, true)
        if (busy || loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (hits.isEmpty()) {
            PanelBox(pad = 16) {
                Strong(when (shelf.zone) {
                    MusicOrigin.ALL -> "一次查看多个版本"
                    MusicOrigin.PHONE -> "从手机开始"
                    MusicOrigin.NAS -> "家庭曲库"
                    MusicOrigin.ONLINE -> "按平台发现音乐"
                }, 19)
                Small(when (shelf.zone) {
                    MusicOrigin.ALL -> "点搜索后联查手机、飞牛和网易云。手机先显示，飞牛和网易云分别返回或报局部失败。"
                    MusicOrigin.PHONE -> "可以搜手机文件、离线副本和歌单。留空可浏览全部。"
                    MusicOrigin.NAS -> if (hasNas) "查找飞牛里的歌手、专辑或歌单。" else "连接直连或中转地址后即可搜索。"
                    MusicOrigin.ONLINE -> "选好平台后点搜索。分源搜索里还可以指定专辑或歌单。"
                }, lines = 4)
                Row {
                    if (shelf.zone != MusicOrigin.ONLINE) TextButton(doors.nas) { Text("飞牛播放") }
                    if (doors.online) TextButton({ doors.choose(0) }) { Text("在线发现与榜单") }
                }
            }
        } else LazyColumn(Modifier.weight(1f), shelf.state, contentPadding = PaddingValues(bottom = 18.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Strong(shelf.previous.ifEmpty { "手机曲库" } + "  ·  " + tracks.size + " 首",
                        modifier = Modifier.weight(1f))
                    if (tracks.isNotEmpty()) {
                        TextButton({ saving = tracks }) { Text("存为歌单") }
                        TextButton({ play(tracks, null) }) { Text("播放全部") }
                    }
                }
            }
            if (shelf.zone == MusicOrigin.ALL) item {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    hits.forEach { hit ->
                        val page = hit.page
                        val detail = if (hit.error.isNotBlank()) "失败 · " + hit.error
                            else if (page == null) "查询中…"
                            else if (page.size == 0) "没有匹配"
                            else page.size.toString() + " 项"
                        Small(hit.from.title + "  ·  " + detail, if (hit.error.isNotBlank()) Copper else Tide, lines = 2)
                    }
                }
            }
            hits.forEach { hit ->
                if (hit.error.isNotBlank() && shelf.zone != MusicOrigin.ALL)
                    item { Small(hit.from.title + "  ·  " + hit.error, Copper) }
                val page = hit.page ?: return@forEach
                if (page.groups.isNotEmpty()) item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(9.dp),
                        contentPadding = PaddingValues(vertical = 6.dp)) {
                        items(page.groups) { g ->
                            Column(Modifier.width(146.dp).clip(RoundedCornerShape(16.dp)).background(SoftSea)
                                .clickable(enabled = !busy) { work {
                                    val opened = withContext(Dispatchers.IO) { g.open() }
                                    group = hit.from.scope to opened
                                } }.padding(12.dp)) {
                                Strong(g.title, 15)
                                Small(hit.from.title + "  ·  " + g.kind.label, Tide, lines = 1)
                            }
                        }
                    }
                }
            }
            if (!loading && hits.all { (it.page?.size ?: 0) == 0 }) item { Notice("没有匹配的音乐，可换一个关键词或范围。") }
            items(editions, key = { it.id }) { edition ->
                val many = edition.items.size > 1
                val show = edition.id in shelf.expanded
                fun expand() { shelf.expanded = if (show) shelf.expanded - edition.id else shelf.expanded + edition.id }
                Column {
                    for (track in if (show) edition.items else edition.items.take(1)) {
                        Row(Modifier.fillMaxWidth().clip(Corners).clickable {
                            if (many && !show) expand() else play(tracks, track)
                        }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Cover(track, 46.dp)
                            Column(Modifier.weight(1f)) {
                                Strong(track.name)
                                Small(listOf(track.searchSourceLabel(), track.artist,
                                    track.album.takeUnless { it == track.name }.orEmpty())
                                    .filter { it.isNotBlank() }.joinToString("  ·  "), lines = 1)
                                if (track.soundInfo().isNotBlank()) Small(track.soundInfo(), Tide, lines = 1)
                            }
                            if (many && !show) TextButton({ expand() }) { Text(edition.items.size.toString() + " 个版本") }
                            else {
                                if (!track.phoneAudio && !track.onNas && doors.online) IconButton({ onlineActions(track) }) {
                                    Glyph(Mark.SEND, Tide, 18.dp, "服务器收藏与入库")
                                }
                                IconButton({ expanded = track }) { Glyph(Mark.MORE, Tide, 18.dp, "歌曲详情 " + track.name) }
                            }
                        }
                    }
                    if (many && show) TextButton({ expand() }) { Text("收起版本") }
                }
            }
            hits.forEach { hit ->
                val page = hit.page ?: return@forEach
                page.more?.let { next -> item {
                    TextButton({ work {
                        val result = withContext(Dispatchers.IO) { page.append(next()) }
                        shelf.results = shelf.results.map { if (it === hit) hit.copy(page = result) else it }
                    } }, enabled = !busy) { Text("再加载一页 · " + hit.from.title) }
                } }
            }
        }
    }
    expanded?.let { t -> TrackSheet(t, { expanded = null }, artistPlay = play, pairing = pairing) { play(tracks, t) } }
    saving?.let { SaveMix(it, { saving = null }) }
    group?.let { MusicFinder(pairing, { group = null }, initial = it, play = play) }
}
