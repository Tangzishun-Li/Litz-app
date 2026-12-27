package site.litzs.pulse.ui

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
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

internal typealias PlaySelection = (List<Track>, Track?) -> Unit

internal class MusicDoors(
    val choose: (Int) -> Unit,
    val search: (MusicOrigin) -> Unit,
    val browse: (LibraryFacet) -> Unit,
    val settings: () -> Unit,
    val files: () -> Unit,
    val folders: () -> Unit,
    val mixes: () -> Unit,
    val newMix: () -> Unit,
    val importMix: () -> Unit,
    val nas: () -> Unit,
    val cloud: () -> Unit,
    val manage: () -> Unit,
    val library: (MusicView) -> Unit,
    val cloudLikes: () -> Unit,
    val connect: () -> Unit,
    val remote: (Boolean) -> Unit,
    val online: Boolean
)

@Composable
internal fun MusicNavigation(tab: Int, doors: MusicDoors, back: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val compact = scale > 1.3f || maxWidth < (185 * scale + 124).dp
        val brief = maxWidth < (152 * scale + 119).dp
        val tiny = maxWidth < (143 * scale + 98).dp
        val titles = listOf("在线发现", "旧版在线记录", "入库任务", "已写入")
        Row(Modifier.fillMaxWidth().padding(start = if (compact) 8.dp else 16.dp, end = 8.dp)
            .heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tab < 4) {
                IconButton(back) { Glyph(Mark.BACK, Tide, 21.dp, "返回音乐首页") }
                Strong(titles[tab], 21, modifier = Modifier.weight(1f))
            } else {
                val first = when {
                    tiny -> "歌单"
                    brief -> "歌单下载"
                    else -> "歌单与下载"
                }
                listOf(first, "本机", "在线听").forEachIndexed { i, title ->
                    val chosen = tab == 4 + i
                    val progress by animateFloatAsState(if (chosen) 1f else 0f, label = "音乐导航")
                    Column(Modifier.clip(RoundedCornerShape(16.dp)).testTag("music-tab-" + i)
                        .semantics { selected = chosen; role = Role.Tab }
                        .clickable { doors.choose(4 + i) }.widthIn(min = 48.dp)
                        .padding(horizontal = if (compact) 4.dp else 8.dp, vertical = 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(title, fontSize = ((if (tiny) 14 else 16) + (if (compact) 2 else 5) * progress).sp,
                            fontWeight = FontWeight.Bold, color = lerp(Quiet, Print, progress),
                            lineHeight = 30.sp, maxLines = 1)
                        Spacer(Modifier.height(3.dp).width((21 * progress).dp).background(Tide, CircleShape))
                    }
                }
                Spacer(Modifier.weight(1f))
            }
            Row(Modifier.clip(CircleShape).clickable(onClick = doors.manage)
                .semantics { contentDescription = "整理与任务" }
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                Glyph(Mark.GRID, Tide, if (compact) 21.dp else 18.dp)
                if (!compact) Strong("管理", 15, Tide)
            }
        }
    }
}

private enum class DeskPanel { MENU, FILES, LAYOUT, LABELS }

@Composable
internal fun MusicManagement(doors: MusicDoors, openReport: () -> Unit, close: () -> Unit) {
    var panel by rememberSaveable { mutableStateOf(DeskPanel.MENU) }
    when (panel) {
        DeskPanel.LAYOUT -> { ShelfSettings(close); return }
        DeskPanel.LABELS -> { LabelStudio(close); return }
        else -> Unit
    }
    val files = panel == DeskPanel.FILES
    fun back() { if (files) panel = DeskPanel.MENU else close() }
    LibrarySheet(if (files) "导入与空间" else "音乐管理", ::back) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            fun open(action: () -> Unit) { close(); action() }
            if (files) {
                ListeningLink(Mark.BACK, "返回音乐管理", ::back)
                ListeningLink(Mark.MUSIC, "打开本地音频") { open(doors.files) }
                ListeningLink(Mark.FOLDER, "授权文件夹与管理空间") { open(doors.folders) }
                ListeningLink(Mark.LIBRARY, "导入 M3U 歌单") { open(doors.importMix) }
                ListeningLink(Mark.DEVICE, "手机文件") { open { doors.library(MusicView.LOCAL) } }
                ListeningLink(Mark.COPY, "离线副本") { open { doors.library(MusicView.COPIED) } }
                ListeningLink(Mark.CLOCK, "旧版手机记录") { open { doors.library(MusicView.FAVORITES) } }
                if (doors.online) ListeningLink(Mark.CLOCK, "旧版在线记录") { open { doors.choose(1) } }
            } else {
                ListeningLink(Mark.SETTINGS, "音乐设置") { open(doors.settings) }
                ListeningLink(Mark.GRID, "编辑音乐首页") { panel = DeskPanel.LAYOUT }
                ListeningLink(Mark.EDIT, "曲库整理") { panel = DeskPanel.LABELS }
                ListeningLink(Mark.FOLDER, "导入与空间") { panel = DeskPanel.FILES }
                Section("我的音乐")
                ListeningLink(Mark.SERVER, "飞牛播放") { open(doors.nas) }
                ListeningLink(Mark.LIBRARY, "手机歌单") { open(doors.mixes) }
                ListeningLink(Mark.ADD, "新建手机歌单") { open(doors.newMix) }
                ListeningLink(Mark.CLOCK, "最近常听") { open { doors.library(MusicView.FREQUENT) } }
                ListeningLink(Mark.CHART, "听歌报告") { open(openReport) }
                if (doors.online) {
                    Section("在线服务")
                    ListeningLink(Mark.SEARCH, "在线发现") { open { doors.choose(0) } }
                    ListeningLink(Mark.NOTE, "服务器歌单") { open { doors.remote(false) } }
                    ListeningLink(Mark.SEND, "入库任务") { open { doors.choose(2) } }
                    ListeningLink(Mark.DONE, "已写入") { open { doors.choose(3) } }
                    ListeningLink(Mark.FOLDER, "NAS 文件") { open { doors.remote(true) } }
                    ListeningLink(Mark.DEVICE, "连接飞牛接收端") { open(doors.connect) }
                }
            }
        }
    }
}

@Composable
private fun ShelfSettings(close: () -> Unit) {
    val c = LocalContext.current
    var plan by remember { mutableStateOf(ShelfPlan.read(c)) }
    LibrarySheet("编辑音乐首页", close, "置顶歌单固定在前面，隐藏分区会保留收藏") {
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(plan.order, key = { _, v -> v.name }) { i, section ->
                Row(Modifier.animateItem().fillMaxWidth().heightIn(min = 62.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Switch(section !in plan.hidden, { plan = plan.show(section, it) },
                        modifier = Modifier.semantics { contentDescription = "显示" + section.title })
                    Strong(section.title, modifier = Modifier.weight(1f).padding(start = 12.dp))
                    IconButton({ plan = plan.move(section, -1) }, enabled = i > 0) {
                        Glyph(Mark.DOWN, if (i > 0) Tide else Line, 18.dp, "上移" + section.title, Modifier.rotate(180f))
                    }
                    IconButton({ plan = plan.move(section, 1) }, enabled = i < plan.order.lastIndex) {
                        Glyph(Mark.DOWN, if (i < plan.order.lastIndex) Tide else Line, 18.dp, "下移" + section.title)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ plan = ShelfPlan() }) { Text("恢复默认") }
            Button({ plan.save(c); close() }) { Text("保存布局") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CoverTile(
    title: String, detail: String, art: Track?, round: Boolean, open: () -> Unit,
    play: () -> Unit, hold: (() -> Unit)? = null, pinned: Boolean = false, emptyMix: Boolean = false
) {
    Column(Modifier.width(111.dp)) {
        Box(Modifier.size(111.dp).clip(if (round) CircleShape else RoundedCornerShape(17.dp))
            .combinedClickable(onClick = open, onLongClick = hold)) {
            if (art == null) AlbumPrint(title.hashCode(), Modifier.fillMaxSize()) else Cover(art, 111.dp)
            if (pinned) Glyph(Mark.PIN, Color.White, 16.dp, "已置顶",
                Modifier.padding(6.dp).background(Navy.copy(.76f), CircleShape).padding(4.dp))
            Box(Modifier.align(Alignment.BottomEnd).size(48.dp).clickable(onClick = play),
                contentAlignment = Alignment.Center) {
                Glyph(if (emptyMix) Mark.ADD else Mark.PLAY, Color.White, 15.dp,
                    if (emptyMix) "向" + title + "添加歌曲" else "播放" + title,
                    Modifier.background(Navy.copy(.84f), CircleShape).padding(8.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        Strong(title, 15, modifier = Modifier.clickable(onClick = open))
        if (detail.isNotEmpty()) Small(detail, lines = 1)
    }
}

private data class CollectionAction(
    val title: String, val pinned: Boolean, val pin: suspend () -> Unit, val remove: (suspend () -> Unit)? = null
)

@Composable
internal fun MusicHome(
    state: LazyListState, doors: MusicDoors, play: PlaySelection, pairing: Pairing? = null
) {
    val c = LocalContext.current
    var plan by remember { mutableStateOf(ShelfPlan.read(c)) }
    DisposableEffect(c) {
        val prefs = MusicRoutes.prefs(c)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "shelf" || key == "hidden-shelves") plan = ShelfPlan.read(c)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val revision by ListeningLibrary.revision.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var issue by remember { mutableStateOf("") }
    var record by remember { mutableStateOf<MusicBookmark?>(null) }
    var song by remember { mutableStateOf<Track?>(null) }
    var mix by remember { mutableStateOf<Mix?>(null) }
    var menu by remember { mutableStateOf<CollectionAction?>(null) }
    var loaded by remember { mutableStateOf(false) }
    val snap by produceState(MusicHomeSnapshot(), revision) {
        try {
            value = ListeningLibrary.home(c)
            loaded = true
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = "暂时无法读取音乐收藏，请稍后重试" }
    }
    val showFrequent = ShelfSection.FREQUENT !in plan.hidden && snap.recent.isNotEmpty()
    val frequent by produceState(emptyList<CollectionEntry>(), revision, showFrequent) {
        value = if (!showFrequent) emptyList() else try {
            ListeningLibrary.entries(c, MusicView.FREQUENT, limit = 3)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = "暂时无法读取常听记录"; emptyList() }
    }
    val featured = remember(snap) { snap.mixes.filter { it.mix.pinned } }
    val mixes = remember(snap) { snap.mixes.filterNot { it.mix.pinned } }
    val profiles by NasAccess.changes.collectAsStateWithLifecycle()
    val route by produceState<NasRoute?>(null, profiles) {
        value = withContext(Dispatchers.IO) { runCatching { NasAccess.read(c)?.mode }.getOrNull() }
    }
    fun work(job: suspend () -> Unit) {
        scope.launch {
            issue = ""
            try { job() }
            catch (e: CancellationException) { throw e }
            catch (e: MixConflict) { issue = e.message.orEmpty() }
            catch (_: Exception) { issue = "资料已变更，请重新打开" }
        }
    }
    fun listen(m: Mix) {
        if (m.size == 0) { mix = m; return }
        work { play(ListeningLibrary.tracks(c, m), null) }
    }
    fun hold(m: Mix) {
        menu = CollectionAction(m.title, m.pinned, { ListeningLibrary.pin(c, m) })
    }
    LazyColumn(Modifier.fillMaxSize().testTag("music-home"), state = state,
        contentPadding = PaddingValues(top = 3.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item("listening") {
            ListeningFront(doors) { doors.search(MusicOrigin.ALL) }
        }
        if (issue.isNotEmpty()) item("error") { Box(Modifier.padding(horizontal = 18.dp)) { Notice(issue, true) } }
        val sections = plan.order.filterNot(plan.hidden::contains)
        val combine = sections.firstOrNull() == ShelfSection.MIXES
        if (!combine && featured.isNotEmpty()) item("pinned") {
            Ribbon("置顶歌单", doors.mixes) {
                items(featured, key = { it.mix.id }) { tile ->
                    val m = tile.mix
                    CoverTile(m.title, m.size.toString() + " 首", tile.cover, false,
                        { mix = m }, { listen(m) }, { hold(m) }, true, m.size == 0)
                }
            }
        }
        for (section in sections) {
            when (section) {
                ShelfSection.MIXES -> if (mixes.isNotEmpty() || (combine && featured.isNotEmpty())) item(section.name) {
                    Ribbon(section.title, doors.mixes, modifier = Modifier.testTag("music-home-mixes")) {
                        items(if (combine) snap.mixes else mixes, key = { it.mix.id }) { tile ->
                            val m = tile.mix
                            CoverTile(m.title, m.size.toString() + " 首", tile.cover, false,
                                { mix = m }, { listen(m) }, { hold(m) }, m.pinned, m.size == 0)
                        }
                    }
                }
                ShelfSection.ALBUMS, ShelfSection.ARTISTS -> {
                    val artist = section == ShelfSection.ARTISTS
                    val kind = if (artist) LibraryFacet.ARTIST else LibraryFacet.ALBUM
                    val marked = snap.saved.filter { it.id.facet == kind }
                    if (marked.isNotEmpty()) item(section.name) {
                        Ribbon(section.title, { doors.browse(kind) }, "浏览曲库") {
                            items(marked) { b ->
                                CoverTile(b.title, if (artist) "" else b.cover.artist, b.cover, artist,
                                    { record = b }, { work { play(ListeningLibrary.group(c, b.id), null) } },
                                    { menu = CollectionAction(b.title, b.pinned, { ListeningLibrary.pinBookmark(c, b) },
                                        { ListeningLibrary.bookmark(c, b.cover, kind, false) }) }, b.pinned)
                            }
                        }
                    }
                }
                ShelfSection.FREQUENT -> if (showFrequent && frequent.isNotEmpty()) item(section.name) {
                    FrequentSongs(frequent, open = { doors.library(MusicView.FREQUENT) }, details = { song = it }, play = play)
                }
                ShelfSection.RECENT, ShelfSection.ADDED -> {
                    val recent = section == ShelfSection.RECENT
                    val songs = if (recent) snap.recent else snap.added
                    if (songs.isNotEmpty()) item(section.name) {
                        Ribbon(section.title, { doors.library(if (recent) MusicView.RECENT else MusicView.NEW) }) {
                            items(songs, key = { it.key }) { t ->
                                CoverTile(t.name, t.artist.ifBlank { t.provider }, t, false,
                                    { song = t }, { play(songs, t) }, { song = t })
                            }
                        }
                    }
                }
            }
        }
        if (loaded && snap.mixes.isEmpty() && snap.saved.isEmpty() && snap.recent.isEmpty() && snap.added.isEmpty()) {
            item("discover") { ListeningStart(route, doors) }
        }
    }
    mix?.let { LocalMixEditor(it, { mix = null }, play) }
    song?.let { t -> TrackSheet(t, { song = null }, artistPlay = play, pairing = pairing) { play(listOf(t), t) } }
    record?.let { b ->
        val songs by produceState<List<Track>?>(null, b.id) {
            try { value = ListeningLibrary.group(c, b.id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = "读取收藏失败"; record = null }
        }
        songs?.let { GroupDetails(LibraryGroup(b.id, b.title, "", it), { record = null }, play, pairing) }
    }
    menu?.let { option ->
        AlertDialog(onDismissRequest = { menu = null }, title = { Text(option.title) },
            text = { Text(if (option.remove == null) "置顶歌单优先显示在首页，取消后回到我的歌单。"
                else "移出收藏只影响当前专辑或歌手的标记，保留歌曲、文件和歌单。") },
            confirmButton = { TextButton({ menu = null; work(option.pin) }) {
                Text(if (option.pinned) "取消置顶" else "置顶") } },
            dismissButton = {
                Row {
                    TextButton({ menu = null }) { Text("取消") }
                    option.remove?.let { remove -> TextButton({ menu = null; work(remove) }) { Text("移出收藏") } }
                }
            })
    }
}

@Composable
private fun FrequentSongs(entries: List<CollectionEntry>, open: () -> Unit, details: (Track) -> Unit, play: PlaySelection) {
    val songs = remember(entries) { entries.map { it.track } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).testTag("frequent-songs")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong(ShelfSection.FREQUENT.title, 18, modifier = Modifier.weight(1f), lines = 2)
            TextButton(open, Modifier.heightIn(min = 48.dp)) {
                Strong("近 30 天", 14, Tide)
                Spacer(Modifier.width(4.dp))
                Glyph(Mark.NEXT, Tide, 14.dp, "全部常听歌曲")
            }
        }
        entries.forEachIndexed { i, entry ->
            val t = entry.track
            key(t.key) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .clickable(onClickLabel = "播放" + t.name) { play(songs, t) }
                    .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    Cover(t, 52.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name, 16)
                        val artist = t.artist.ifBlank { t.provider }
                        Small(listOf(artist, "听了" + heardText(entry.millis)).filter { it.isNotBlank() }
                            .joinToString("  ·  "), lines = 2)
                    }
                    IconButton({ details(t) }, Modifier.size(48.dp)) {
                        Glyph(Mark.MORE, Quiet, 20.dp, "常听第" + (i + 1) + "首详情")
                    }
                }
            }
        }
    }
}

@Composable
private fun Ribbon(name: String, open: () -> Unit, label: String = "全部",
                   modifier: Modifier = Modifier, content: LazyListScope.() -> Unit) {
    Column {
        Box(Modifier.padding(horizontal = 18.dp)) { Section(name, label, open) }
        LazyRow(modifier, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SavedCollection(snap: MusicHomeSnapshot, close: () -> Unit, openMix: (Mix) -> Unit,
    openGroup: (MusicBookmark) -> Unit, likes: () -> Unit, pairing: Pairing? = null) {
    var term by rememberSaveable { mutableStateOf("") }
    val query = term.trim()
    val mixes = remember(snap, query) { snap.mixes.filter { it.mix.title.contains(query, true) } }
    val saved = remember(snap, query) {
        snap.saved.filter { it.title.contains(query, true) || it.cover.artist.contains(query, true) }
    }
    val liked = NETEASE_FAVORITES.contains(query, true) || "我喜欢".contains(query, true)
    LibrarySheet("查找收藏", close) {
        OutlinedTextField(term, { term = it.take(80) }, Modifier.fillMaxWidth().testTag("saved-filter"),
            placeholder = { Text("网易云收藏、歌单、专辑或歌手") }, shape = Corners, singleLine = true)
        LazyColumn(Modifier.weight(1f).testTag("saved-results"), contentPadding = PaddingValues(vertical = 10.dp)) {
            if (liked) item {
                ListeningLink(Mark.HEART, NETEASE_FAVORITES, likes)
            }
            if (mixes.isNotEmpty()) {
                item { Caption("手机歌单  ·  " + mixes.size, Tide, Modifier.padding(vertical = 8.dp)) }
                items(mixes, key = { it.mix.id }) { tile ->
                    SavedRow(tile.mix.title, tile.mix.size.toString() + " 首", tile.cover, tile.mix.pinned) {
                        openMix(tile.mix)
                    }
                }
            }
            for (facet in listOf(LibraryFacet.ALBUM, LibraryFacet.ARTIST)) {
                val matches = saved.filter { it.id.facet == facet }
                if (matches.isNotEmpty()) {
                    item { Caption((if (facet == LibraryFacet.ALBUM) "收藏专辑" else "关注歌手") + "  ·  " + matches.size,
                        Tide, Modifier.padding(vertical = 8.dp)) }
                    items(matches) { item ->
                        SavedRow(item.title, if (facet == LibraryFacet.ALBUM) item.cover.artist else "已关注",
                            item.cover, item.pinned) { openGroup(item) }
                    }
                }
            }
            if (!liked && mixes.isEmpty() && saved.isEmpty()) item { Small("没有匹配的收藏，试试其他名称") }
        }
    }
}

@Composable
internal fun SavedFinder(close: () -> Unit, play: PlaySelection, pairing: Pairing? = null, openFavorites: () -> Unit) {
    val c = LocalContext.current
    var issue by remember { mutableStateOf("") }
    var record by remember { mutableStateOf<MusicBookmark?>(null) }
    var mix by remember { mutableStateOf<Mix?>(null) }
    var snap by remember { mutableStateOf<MusicHomeSnapshot?>(null) }
    var attempt by remember { mutableStateOf(0) }
    val revision by ListeningLibrary.revision.collectAsStateWithLifecycle()
    LaunchedEffect(revision, attempt) {
        try {
            issue = ""
            snap = ListeningLibrary.home(c)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = "暂时无法读取音乐收藏，请稍后重试" }
    }
    val loaded = snap
    if (loaded == null) {
        LibrarySheet("查找收藏", close) {
            if (issue.isNotBlank()) {
                Notice(issue, true)
                TextButton({ issue = ""; attempt++ }, Modifier.heightIn(min = 48.dp)) { Text("重试") }
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        return
    }
    SavedCollection(loaded, close,
        openMix = { mix = it }, openGroup = { record = it },
        likes = { close(); openFavorites() }, pairing = pairing)
    mix?.let { LocalMixEditor(it, { mix = null }, play) }
    record?.let { bookmark ->
        val songs by produceState<List<Track>?>(null, bookmark.id) {
            try {
                issue = ""
                value = ListeningLibrary.group(c, bookmark.id)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { record = null; issue = "读取收藏失败，请稍后重试" }
        }
        songs?.let { GroupDetails(LibraryGroup(bookmark.id, bookmark.title, "", it), { record = null }, play, pairing) }
    }
    if (issue.isNotBlank()) AlertDialog(
        onDismissRequest = { issue = "" },
        text = { Text(issue) },
        confirmButton = { TextButton({ issue = "" }) { Text("知道了") } },
    )
}

@Composable
private fun SavedRow(name: String, hint: String, art: Track?, pinned: Boolean, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(Corners).clickable(onClick = open).padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (art != null) Cover(art, 46.dp)
        else Box(Modifier.size(46.dp).background(SoftSea, Corners), contentAlignment = Alignment.Center) {
            Glyph(Mark.MUSIC, Tide, 20.dp)
        }
        Column(Modifier.weight(1f)) {
            Strong(name)
            Small(hint, lines = 1)
        }
        if (pinned) Glyph(Mark.PIN, Tide, 16.dp, "已置顶")
    }
}
