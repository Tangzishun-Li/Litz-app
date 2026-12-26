package site.litzs.pulse.ui

import androidx.core.content.edit
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput

@Composable
internal fun MusicLibrary(
    doors: MusicDoors, facet: LibraryFacet, select: (LibraryFacet) -> Unit,
    play: PlaySelection, active: Boolean, reselections: kotlinx.coroutines.flow.Flow<Unit>,
    pairing: Pairing? = null, findSaved: () -> Unit,
) {
    val c = LocalContext.current
    val revision by ListeningLibrary.catalogRevision.collectAsStateWithLifecycle()
    var order by rememberSaveable { mutableStateOf(SongOrder.TITLE) }
    var sorting by remember { mutableStateOf(false) }
    var origin by rememberSaveable { mutableStateOf(MusicOrigin.PHONE) }
    var term by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(false) }
    var group by remember { mutableStateOf<LibraryGroup?>(null) }
    var error by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    val records by produceState(emptyList<CatalogSong>(), revision) {
        try {
            error = ""
            value = ListeningLibrary.catalog(c)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "读取曲库失败，请重新打开音乐库。" }
        finally { ready = true }
    }
    val isMix = facet == LibraryFacet.MIX
    val cased = facet == LibraryFacet.ALBUM || facet == LibraryFacet.ARTIST
    var grid by rememberSaveable { mutableStateOf(MusicRoutes.prefs(c).getBoolean("covers-grid", true)) }
    val albums = rememberLazyGridState()
    val artists = rememberLazyGridState()
    val gridState = if (facet == LibraryFacet.ARTIST) artists else albums
    val results by key(facet, origin) { produceState<LibraryIndex?>(null, records, term, order) {
        if (!isMix) {
            val query = term
            val source = origin
            val sort = order
            val snapshot = records
            if (query.isNotBlank()) delay(120)
            try {
                val indexed = withContext(Dispatchers.Default) { LibraryIndex.build(snapshot, facet, source, query, sort) }
                ensureActive()
                value = indexed
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "没有完成分类，请缩短筛选词再试。" }
        }
    } }
    val states = LibraryFacet.entries.map { key(it) { rememberLazyListState() } }
    val list = states[facet.ordinal]
    fun toTop() {
        if (cased && grid) gridState.requestScrollToItem(0) else list.requestScrollToItem(0)
    }
    LaunchedEffect(reselections, facet, grid) { reselections.collect { toTop() } }
    LaunchedEffect(term, origin) {
        if (term.isNotEmpty() || origin != MusicOrigin.PHONE) toTop()
    }
    val searchReturn = rememberLocalReturn(active && filter) { filter = false; term = "" }
    Column(Modifier.fillMaxSize().localReturn(searchReturn).padding(horizontal = 16.dp).testTag("music-catalog")) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            LocalFavorites(doors, revision, play, findSaved)
            LibraryFacet.entries.forEach { entry ->
                val selected = facet == entry
                Box(Modifier.clip(CircleShape).background(if (selected) Navy else Panel)
                    .clickable { select(entry) }.heightIn(min = 48.dp).padding(horizontal = 13.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center) {
                    Strong(entry.title, 14, if (selected) Color.White else Quiet, Modifier.width(IntrinsicSize.Max))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (!isMix) {
                var sourceMenu by remember { mutableStateOf(false) }
                Box {
                    TextButton({ sourceMenu = true }) {
                        Text(origin.title + "来源", color = Tide)
                        Glyph(Mark.DOWN, Tide, 15.dp, "切换曲库来源", Modifier.padding(start = 4.dp))
                    }
                    DropdownMenu(sourceMenu, { sourceMenu = false }) {
                        MusicOrigin.entries.forEach { option ->
                            DropdownMenuItem({ Text(option.title) }, { origin = option; toTop(); sourceMenu = false })
                        }
                    }
                }
                val found = results
                if (found != null) {
                    Small(if (facet == LibraryFacet.TRACK) found.tracks.size.toString() + " 首"
                        else found.groups.size.toString() + " 组")
                }
            } else {
                TextButton(doors.newMix) { Text("新建歌单") }
                TextButton(doors.mixes) { Text("管理歌单") }
            }
            Spacer(Modifier.weight(1f))
            if (origin == MusicOrigin.NAS && !isMix) TextButton(doors.nas) { Text("浏览飞牛") }
            if (facet == LibraryFacet.TRACK) Box {
                IconButton({ sorting = true }) { Glyph(Mark.SORT, Tide, 20.dp, "单曲排序") }
                DropdownMenu(sorting, { sorting = false }) {
                    SongOrder.entries.forEach { option ->
                        DropdownMenuItem({ Text(option.title) }, onClick = {
                            sorting = false
                            if (order != option) { order = option; toTop() }
                        }, trailingIcon = { if (order == option) Glyph(Mark.DONE, Tide, 16.dp, "已选") })
                    }
                }
            }
            if (cased) IconButton({
                grid = !grid
                MusicRoutes.prefs(c).edit { putBoolean("covers-grid", grid) }
            }) {
                Glyph(if (grid) Mark.LIBRARY else Mark.GRID, Tide, 20.dp, if (grid) "改用列表" else "改用封面墙")
            }
            IconButton({ filter = !filter; if (!filter) term = "" }) {
                Glyph(if (filter) Mark.CLOSE else Mark.SEARCH, Tide, 20.dp,
                    if (filter) "取消筛选" else "筛选曲库")
            }
        }
        if (filter) OutlinedTextField(term, { term = it.take(100) },
            Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("filter-library"), singleLine = true,
            placeholder = { Text(if (isMix) "筛选歌单" else "曲名、歌手、专辑、流派或文件夹") }, shape = Corners)
        val index = results
        when {
            error.isNotBlank() -> Notice(error, true)
            isMix -> PlaylistIndex(term, list, doors, play)
            !ready || index == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            index.rows.isEmpty() && index.groups.isEmpty() -> {
                PanelBox {
                    Strong(if (term.isBlank()) "还没有收录音乐" else "没有匹配的音乐", 18)
                    Spacer(Modifier.height(6.dp))
                    Small(when (origin) {
                        MusicOrigin.NAS -> "在飞牛中听过、喜欢或保存的歌曲会出现在这里。"
                        MusicOrigin.ONLINE -> "在线歌曲在喜欢、收听或加入手机歌单后收录。"
                        MusicOrigin.PHONE -> "已授权的音频和离线歌曲会出现在这里。"
                        MusicOrigin.ALL -> "在飞牛或在线听过、喜欢的歌曲会自动收录。"
                    }, lines = 3)
                    Row {
                        if (term.isNotBlank()) TextButton({ term = "" }) { Text("清空筛选") }
                        else if (origin == MusicOrigin.NAS) TextButton(doors.nas) { Text("飞牛播放") }
                        else if (origin == MusicOrigin.ONLINE && doors.online)
                            TextButton({ doors.search(MusicOrigin.ONLINE) }) { Text("搜索在线音乐") }
                        else {
                            if (origin == MusicOrigin.ALL) TextButton(doors.nas) { Text("打开飞牛") }
                            TextButton(doors.manage) { Text("管理音乐") }
                        }
                    }
                }
            }
            facet == LibraryFacet.TRACK -> SongIndex(index.tracks, list, play, index.letters, active, pairing)
            cased && grid -> AlbumGrid(index, gridState, { group = it }, play)
            else -> IndexedList(index.letters, list) {
                items(index.groups, key = { it.id.stableId }) { g ->
                    Row(Modifier.fillMaxWidth().clip(Corners).clickable { group = g }.padding(vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                        Box(Modifier.clip(if (facet == LibraryFacet.ARTIST) CircleShape else RoundedCornerShape(12.dp))) {
                            Cover(g.songs.first(), 53.dp)
                        }
                        Column(Modifier.weight(1f)) {
                            Strong(g.title)
                            Small(listOf(g.subtitle, g.songs.size.toString() + " 首").filter(String::isNotBlank)
                                .joinToString("  ·  "), lines = 1)
                        }
                        IconButton({ play(g.songs, null) }) { Glyph(Mark.PLAY, Tide, 19.dp, "播放" + g.title) }
                    }
                }
            }
        }
    }
    group?.let { GroupDetails(it, { group = null }, play, pairing) }
}

@Composable
private fun LocalFavorites(doors: MusicDoors, revision: Long, play: PlaySelection, findSaved: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    val available by produceState(false, revision) {
        value = try { ListeningLibrary.entries(c, MusicView.FAVORITES, limit = 1).isNotEmpty() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
    Row(Modifier.clip(CircleShape).background(SoftSea), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.clickable { doors.library(MusicView.FAVORITES) }
            .heightIn(min = 48.dp).padding(start = 13.dp, end = if (available) 0.dp else 13.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Mark.BOOKMARK, Tide, 18.dp)
            // A scrolling row has no horizontal bound. Measure the complete label before laying it out.
            Strong("本机收藏", 14, Tide, Modifier.width(IntrinsicSize.Max))
        }
        if (available) IconButton({
            loading = true
            scope.launch {
                try {
                    val tracks = ListeningLibrary.entries(c, MusicView.FAVORITES).map { it.track }
                    if (tracks.isEmpty()) doors.library(MusicView.FAVORITES)
                    else {
                        val copies = if (tracks.none { it.source == "netease" }) null else try {
                            CloudCopies.read(c)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        ensureActive()
                        play(cloudPlayback(tracks, copies), null)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    android.widget.Toast.makeText(c, "暂时无法播放本机收藏，请重试", android.widget.Toast.LENGTH_SHORT).show()
                } finally { loading = false }
            }
        }, Modifier.size(48.dp), enabled = !loading) { Glyph(Mark.PLAY, Tide, 17.dp, "播放本机收藏") }
        IconButton({ findSaved() }, Modifier.size(48.dp)) {
            Glyph(Mark.SEARCH, Tide, 17.dp, "查找收藏")
        }
    }
}

@Composable
private fun ColumnScope.IndexedList(
    letters: Map<String, Int>, state: LazyListState, content: LazyListScope.() -> Unit
) {
    val scope = rememberCoroutineScope()
    val alphabet = letters.keys.toList()
    val longList by remember(state) { derivedStateOf { state.layoutInfo.totalItemsCount > 10 } }
    val show = alphabet.size > 1 && longList
    Box(Modifier.fillMaxWidth().weight(1f)) {
        LazyColumn(Modifier.fillMaxSize().testTag("music-results"), state,
            contentPadding = PaddingValues(end = if (show) 28.dp else 0.dp, bottom = 14.dp), content = content)
        if (show) {
            val selected by remember(letters, state) {
                derivedStateOf { letters.entries.lastOrNull { it.value <= state.firstVisibleItemIndex }?.key }
            }
            Alphabet(letters, state, selected) { scope.launch { state.scrollToItem(it) } }
        }
    }
}

@Composable
private fun BoxScope.Alphabet(letters: Map<String, Int>, axis: Any, selected: String?, jump: (Int) -> Unit) {
    val alphabet = letters.keys.toList()
    val jumpTo by rememberUpdatedState(jump)
    fun jumpAt(y: Float, height: Int) {
        if (height < 1) return
        val index = (y / height * alphabet.size).toInt().coerceIn(alphabet.indices)
        val key = alphabet[index]
        jumpTo(letters.getValue(key))
    }
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(27.dp)) {
        val height = minOf(maxHeight, (alphabet.size * 25).dp)
        Column(Modifier.align(Alignment.Center).height(height).fillMaxWidth()
            .pointerInput(letters, axis) { detectTapGestures { jumpAt(it.y, size.height) } }
            .pointerInput(letters, axis) {
                detectVerticalDragGestures { change, _ -> change.consume(); jumpAt(change.position.y, size.height) }
            }.testTag("music-initials"),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly) {
            alphabet.forEach { letter ->
                val size = (height.value / alphabet.size - 1).coerceIn(9f, 12f).sp
                Text(letter, fontSize = size, lineHeight = size, fontWeight = FontWeight.Bold,
                    color = if (selected == letter) Tide else Quiet, maxLines = 1)
            }
        }
    }
}

private val LibraryKey.stableId: String get() = facet.name + name.length + "|" + name + credit

@Composable
private fun ColumnScope.AlbumGrid(
    index: LibraryIndex, state: LazyGridState, more: (LibraryGroup) -> Unit, play: PlaySelection
) {
    val scope = rememberCoroutineScope()
    val rail = index.letters.size > 1 && index.groups.size > 10
    Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyVerticalGrid(GridCells.Adaptive(122.dp), Modifier.fillMaxSize().testTag("music-results"), state,
            contentPadding = PaddingValues(end = if (rail) 28.dp else 0.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(index.groups, key = { it.id.stableId }) { group ->
                val round = group.id.facet == LibraryFacet.ARTIST
                val shape = if (round) CircleShape else RoundedCornerShape(19.dp)
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).clickable { more(group) },
                    horizontalAlignment = if (round) Alignment.CenterHorizontally else Alignment.Start) {
                    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1f)) {
                        val edge = maxWidth
                        Box(Modifier.clip(shape)) { Cover(group.songs.first(), edge) }
                        Box(Modifier.align(Alignment.BottomEnd).size(48.dp).clip(CircleShape)
                            .clickable { play(group.songs, null) }, contentAlignment = Alignment.Center) {
                            Glyph(Mark.PLAY, Color.White, 17.dp, "播放" + group.title,
                                Modifier.background(Navy.copy(.85f), CircleShape).padding(9.dp))
                        }
                    }
                    Spacer(Modifier.height(7.dp))
                    Strong(group.title, 15)
                    Small(listOf(group.subtitle, group.songs.size.toString() + " 首")
                        .filter(String::isNotBlank).joinToString(" · "), lines = 1)
                }
            }
        }
        if (rail) {
            val selected by remember(index, state) {
                derivedStateOf { index.letters.entries.lastOrNull { it.value <= state.firstVisibleItemIndex }?.key }
            }
            Alphabet(index.letters, state, selected) { scope.launch { state.scrollToItem(it) } }
        }
    }
}

@Composable
private fun ColumnScope.PlaylistIndex(term: String, list: LazyListState, doors: MusicDoors, play: PlaySelection) {
    val c = LocalContext.current
    val revision by ListeningLibrary.catalogRevision.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<Mix?>(null) }
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    val all by produceState(emptyList<CoverMix>(), revision) {
        try { value = ListeningLibrary.home(c).mixes }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "读取手机歌单失败" }
    }
    val filtered = remember(all, term) { all.filter { it.mix.title.contains(term.trim(), true) } }
    if (error.isNotEmpty()) Notice(error, true)
    if (filtered.isEmpty()) Notice(if (term.isBlank()) "可以新建歌单，也可以浏览飞牛歌单。" else "没有匹配的歌单")
    LazyColumn(Modifier.fillMaxWidth().weight(1f), list) {
        items(filtered, key = { it.mix.id }) { item ->
            val m = item.mix
            Row(Modifier.fillMaxWidth().clip(Corners).clickable { selected = m }.padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.CenterVertically) {
                val cover = item.cover
                if (cover != null) Cover(cover, 51.dp) else AlbumPrint(m.title.hashCode(), Modifier.size(51.dp).clip(Corners))
                Column(Modifier.weight(1f)) {
                    Strong(m.title)
                    Small((if (m.pinned) "置顶  ·  " else "") + m.size + " 首")
                }
                IconButton({ scope.launch {
                    try { play(ListeningLibrary.tracks(c, m), null) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = "歌单已改动，请重新打开" }
                } }, enabled = m.size > 0) { Glyph(Mark.PLAY, Tide, 19.dp, "播放" + m.title) }
            }
        }
        if (doors.online) item {
            TextButton({ doors.remote(false) }) { Text("浏览服务器歌单") }
        }
        item { TextButton(doors.nas) { Text("浏览飞牛歌单") } }
    }
    selected?.let { LocalMixEditor(it, { selected = null }, play) }
}

@Composable
internal fun GroupDetails(g: LibraryGroup, close: () -> Unit, play: PlaySelection, pairing: Pairing? = null) {
    val canSave = g.id.facet in listOf(LibraryFacet.ARTIST, LibraryFacet.ALBUM) && g.id.name.isNotEmpty()
    LibrarySheet(g.title, close, listOf(g.subtitle, g.id.facet.title, g.songs.size.toString() + " 首")
        .filter(String::isNotBlank).joinToString("  ·  ")) {
        if (canSave && g.songs.isNotEmpty()) CollectionButtons(g.songs.first(), listOf(g.id.facet),g.songs)
        else OfflineButton(g.songs)
        if (g.songs.isEmpty()) Notice("这些歌曲尚未收录到手机曲库。")
        else SongIndex(g.songs, rememberLazyListState(), play, pairing = pairing)
    }
}

@Composable
internal fun CollectionButtons(t: Track, facets: List<LibraryFacet> = listOf(LibraryFacet.ALBUM, LibraryFacet.ARTIST),
    offline:List<Track> = emptyList()) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by ListeningLibrary.catalogRevision.collectAsStateWithLifecycle()
    val saved by produceState<Set<LibraryKey>?>(null, revision) {
        try { value = ListeningLibrary.bookmarks(c).mapTo(hashSetOf()) { it.id } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { value = null }
    }
    var issue by remember(t.key) { mutableStateOf(false) }
    var busy by remember(t.key) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OfflineButton(offline)
        facets.forEach { facet ->
            val key = t.collectionKey(facet) ?: return@forEach
            val checked = saved?.contains(key) == true
            val label = if (facet == LibraryFacet.ARTIST) {
                if (checked) "取消关注歌手" else "关注歌手"
            } else if (checked) "取消收藏专辑" else "收藏专辑"
            FilledTonalButton({
                busy = true
                scope.launch {
                    try { ListeningLibrary.bookmark(c, t, facet, !checked); issue = false }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { issue = true }
                    finally { busy = false }
                }
            }, enabled = !busy && saved != null) {
                Glyph(if (checked) Mark.DONE else Mark.ADD, Tide, 15.dp)
                Spacer(Modifier.width(4.dp))
                Text(label)
            }
        }
    }
    if (issue) Small("没有保存这次修改，请重试", Copper)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColumnScope.SongIndex(
    songs: List<Track>, state: LazyListState, play: PlaySelection,
    letters: Map<String, Int> = emptyMap(), active: Boolean = true, pairing: Pairing? = null
) {
    val c = LocalContext.current
    val focus = LocalFocusManager.current
    // Filtering finishes asynchronously. Only prune missing tracks, never close a selection in progress.
    var chosen by remember { mutableStateOf<Set<String>>(emptySet()) }
    var marking by remember { mutableStateOf(false) }
    LaunchedEffect(songs) {
        if (chosen.isNotEmpty()) chosen = songs.mapNotNullTo(mutableSetOf()) { it.key.takeIf(chosen::contains) }
    }
    var save by remember { mutableStateOf<List<Track>?>(null) }
    var details by remember { mutableStateOf<Track?>(null) }
    var info by remember { mutableStateOf("") }
    fun clear() { marking = false; chosen = emptySet() }
    fun toggle(t: Track) {
        if (!marking) focus.clearFocus()
        marking = true
        chosen = if (t.key in chosen) chosen - t.key else chosen + t.key
    }
    val batch = remember(chosen, marking, songs) { if (marking) songs.filter { it.key in chosen } else songs }
    val markingReturn = rememberLocalReturn(marking && active) { clear() }
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().localReturn(markingReturn), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        if (marking) {
            TextButton({ clear() }) { Text("取消") }
            TextButton({ chosen = if (batch.size == songs.size) emptySet() else songs.map { it.key }.toSet() }) {
                Text(if (batch.size == songs.size) "全不选" else "全选")
            }
        }
        FilledTonalButton({ play(batch, null) }, enabled = batch.isNotEmpty(),
            contentPadding = PaddingValues(horizontal = 13.dp)) {
            Glyph(Mark.PLAY, Tide, 15.dp)
            Spacer(Modifier.width(4.dp))
            Text(if (marking) "播放 " + batch.size else "播放全部", maxLines = 1)
        }
        if (!marking) {
            TextButton({ focus.clearFocus(); marking = true }) { Text("多选") }
            TextButton({ save = batch }) { Text("加入歌单") }
        }
        Box {
            IconButton({ menu = true }, enabled = batch.isNotEmpty()) {
                Glyph(Mark.MORE, Tide, 20.dp, "批量操作")
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("加入歌单") }, { menu = false; save = batch })
                DropdownMenuItem({ Text("下一首播") }, { menu = false; info = LitzPlayer.append(c, batch, true).hint })
                DropdownMenuItem({ Text("加到队尾") }, { menu = false; info = LitzPlayer.append(c, batch).hint })
            }
        }
    }
    if (info.isNotEmpty()) Small(info, Tide)
    IndexedList(letters, state) {
        items(songs, key = { it.key }) { t ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
                .background(if (t.key in chosen) SoftSea else Color.Transparent)
                .combinedClickable(onClick = { if (marking) toggle(t) else play(songs, t) }, onLongClick = { toggle(t) })
                .padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (marking) Checkbox(t.key in chosen, { toggle(t) })
                Cover(t, 45.dp)
                Column(Modifier.weight(1f)) {
                    Strong(t.name)
                    Small(listOf(t.artist, if (t.onNas) "飞牛" else t.provider).filter(String::isNotEmpty)
                        .joinToString("  ·  "), lines = 1)
                }
                if (!marking) {
                    Small(t.length, lines = 1)
                    IconButton({ details = t }) { Glyph(Mark.MORE, Tide, 17.dp, "歌曲详情 " + t.name) }
                }
            }
        }
    }
    details?.let { t -> TrackSheet(t, { details = null }, artistPlay = play, pairing = pairing) { play(songs, t) } }
    save?.let { SaveMix(it, { save = null }) { mix -> info = "已保存到「" + mix.title + "」"; save = null; clear() } }
}
