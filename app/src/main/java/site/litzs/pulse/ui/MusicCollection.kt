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
    val connect: () -> Unit,
    val remote: (Boolean) -> Unit,
    val online: Boolean
)

@Composable
internal fun MusicNavigation(tab: Int, doors: MusicDoors, back: () -> Unit) {
    var more by remember { mutableStateOf(false) }
    var add by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var organize by remember { mutableStateOf(false) }
    val titles = listOf("在线发现", "服务器收藏", "入库任务", "已写入")
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp).heightIn(min = 58.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (tab < 4) {
            IconButton(back) { Glyph(Mark.BACK, Tide, 21.dp, "返回音乐首页") }
            Strong(titles[tab], 21, modifier = Modifier.weight(1f))
        } else {
            listOf("首页", "曲库", "搜索").forEachIndexed { i, title ->
                val chosen = tab == 4 + i
                val progress by animateFloatAsState(if (chosen) 1f else 0f, label = "音乐导航")
                Column(Modifier.clip(RoundedCornerShape(16.dp)).testTag("music-tab-" + i)
                    .semantics { selected = chosen; role = Role.Tab }
                    .clickable { doors.choose(4 + i) }.padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(title, fontSize = (16 + 5 * progress).sp, fontWeight = FontWeight.Bold,
                        color = lerp(Quiet, Print, progress), lineHeight = 30.sp, maxLines = 1)
                    Spacer(Modifier.height(3.dp).width((21 * progress).dp).background(Tide, CircleShape))
                }
            }
            Spacer(Modifier.weight(1f))
        }
        Box {
            IconButton({ add = true }) { Glyph(Mark.ADD, Tide, 22.dp, "添加音乐") }
            DropdownMenu(add, { add = false }) {
                fun run(action: () -> Unit) { add = false; action() }
                DropdownMenuItem({ Text("打开本地音频") }, { run(doors.files) })
                DropdownMenuItem({ Text("授权文件夹与管理空间") }, { run(doors.folders) })
                DropdownMenuItem({ Text("新建手机歌单") }, { run(doors.newMix) })
                DropdownMenuItem({ Text("导入 M3U 歌单") }, { run(doors.importMix) })
                DropdownMenuItem({ Text("飞牛播放与连接") }, { run(doors.nas) })
            }
        }
        Box {
            IconButton({ more = true }) { Glyph(Mark.MORE, Print, 22.dp, "整理与任务") }
            DropdownMenu(more, { more = false }) {
                fun run(action: () -> Unit) { more = false; action() }
                DropdownMenuItem({ Text("曲库整理") }, { run { organize=true } })
                DropdownMenuItem({ Text("编辑音乐首页") }, { run { edit = true } })
                DropdownMenuItem({ Text("音乐设置") }, { run(doors.settings) })
                DropdownMenuItem({ Text("飞牛播放") }, { run(doors.nas) })
                if (doors.online) {
                    HorizontalDivider()
                    titles.forEachIndexed { i, label ->
                        DropdownMenuItem({ Text(label) }, { run { doors.choose(i) } })
                    }
                    DropdownMenuItem({ Text("服务器歌单") }, { run { doors.remote(false) } })
                    DropdownMenuItem({ Text("NAS 文件") }, { run { doors.remote(true) } })
                    DropdownMenuItem({ Text("连接飞牛接收端") }, { run(doors.connect) })
                }
            }
        }
    }
    if (organize) LabelStudio { organize=false }
    if (edit) ShelfSettings { edit = false }
}

@Composable
private fun ShelfSettings(close: () -> Unit) {
    val c = LocalContext.current
    var plan by remember { mutableStateOf(ShelfPlan.read(c)) }
    LibrarySheet("编辑音乐首页", close, "我喜欢与置顶歌单固定在前面，隐藏分区会保留收藏") {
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

@Composable
private fun DeskSearch(doors: MusicDoors, findSaved: () -> Unit) {
    var range by rememberSaveable { mutableStateOf(MusicOrigin.PHONE) }
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(CircleShape).background(Panel),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable { doors.search(range) }.heightIn(min = 46.dp)
            .padding(horizontal = 15.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Mark.SEARCH, Tide, 19.dp)
            Spacer(Modifier.width(9.dp))
            Text("搜索音乐", color = Quiet, fontSize = 15.sp)
        }
        IconButton(findSaved) { Glyph(Mark.BOOKMARK, Tide, 18.dp, "查找收藏") }
        Spacer(Modifier.height(18.dp).width(1.dp).background(Line))
        Box {
            TextButton({ menu = true }) {
                Text(range.title, color = Tide)
                Glyph(Mark.DOWN, Tide, 14.dp, "选择搜索音源", Modifier.padding(horizontal = 6.dp))
            }
            DropdownMenu(menu, { menu = false }) {
                MusicOrigin.entries.filter { it != MusicOrigin.ONLINE || doors.online }.forEach { entry ->
                    DropdownMenuItem({ Text(entry.title) }, { menu = false; range = entry })
                }
            }
        }
    }
}

/** Printed record jacket. No remote cover request is needed for the artwork to render. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeaturedRecord(
    title: String, caption: String, cover: Track?, width: Dp, favorite: Boolean, empty: Boolean,
    open: () -> Unit, play: () -> Unit, hold: (() -> Unit)? = null
) {
    val ink = if (favorite) Color(0xff194b46) else Color(0xff3a415b)
    val accent = if (favorite) Color(0xffb8debd) else Color(0xfff3cdad)
    Box(Modifier.width(width).height(144.dp).clip(RoundedCornerShape(25.dp))
        .background(Brush.linearGradient(listOf(ink, if (favorite) Color(0xff307463) else Color(0xff736178))))
        .combinedClickable(onClick = open, onLongClick = hold)) {
        Canvas(Modifier.fillMaxSize()) {
            val h = size.height
            val center = Offset(size.width - h * .29f, h * .48f)
            drawCircle(accent.copy(.13f), h * .79f, center)
            drawCircle(Color(0xff172427), h * .66f, center)
            repeat(23) { i ->
                drawCircle(accent.copy(if (i % 4 == 0) .24f else .10f), h * (.30f + i * .015f),
                    center, style = Stroke(.75.dp.toPx()))
            }
            drawCircle(accent, h * .223f, center)
            drawCircle(ink, h * .042f, center)
        }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = if (width >= 300.dp) 57.dp else 33.dp)
            .rotate(-9f).shadow(8.dp, RoundedCornerShape(8.dp))) {
            if (cover == null) AlbumPrint(11, Modifier.size(92.dp).clip(RoundedCornerShape(8.dp)))
            else Cover(cover, 92.dp)
        }
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
            0f to ink, .30f to ink.copy(.92f), .66f to Color.Transparent)))
        Column(Modifier.align(Alignment.CenterStart).padding(start = 16.dp, end = if (width > 280.dp) 154.dp else 113.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph(if (favorite) Mark.HEART else Mark.PIN, accent, 15.dp)
                Spacer(Modifier.width(6.dp))
                Small(if (favorite) "我的收藏集" else "置顶歌单", accent, lines = 1)
            }
            Spacer(Modifier.height(5.dp))
            Strong(title, 23, Color.White)
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(play, modifier = Modifier.size(42.dp).background(Color.White, CircleShape)) {
                    if (empty) Glyph(Mark.ADD, ink, 20.dp, if (favorite) "从本机打开音频" else "向" + title + "添加歌曲")
                    else Glyph(Mark.PLAY, ink, 20.dp, "播放" + title)
                }
                Spacer(Modifier.width(8.dp))
                Small(caption, Color.White, lines = 1)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CoverTile(
    title: String, detail: String, art: Track?, round: Boolean, open: () -> Unit,
    play: () -> Unit, hold: (() -> Unit)? = null, pinned: Boolean = false
) {
    Column(Modifier.width(111.dp)) {
        Box(Modifier.size(111.dp).clip(if (round) CircleShape else RoundedCornerShape(17.dp))
            .combinedClickable(onClick = open, onLongClick = hold)) {
            if (art == null) AlbumPrint(title.hashCode(), Modifier.fillMaxSize()) else Cover(art, 111.dp)
            if (pinned) Glyph(Mark.PIN, Color.White, 16.dp, "已置顶",
                Modifier.padding(6.dp).background(Navy.copy(.76f), CircleShape).padding(4.dp))
            Box(Modifier.align(Alignment.BottomEnd).size(46.dp).clickable(onClick = play),
                contentAlignment = Alignment.Center) {
                Glyph(Mark.PLAY, Color.White, 15.dp, "播放" + title,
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
    state: LazyListState, doors: MusicDoors, opened: (MusicView) -> Unit, play: PlaySelection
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
    var findSaved by rememberSaveable { mutableStateOf(false) }
    val snap by produceState(MusicHomeSnapshot(), revision) {
        try { value = ListeningLibrary.home(c) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = "暂时无法读取音乐收藏，请稍后重试" }
    }
    val featured = remember(snap) { snap.mixes.filter { it.mix.pinned } }
    val mixes = remember(snap) { snap.mixes.filterNot { it.mix.pinned } }
    val firstUse = snap.added.isEmpty() && snap.recent.isEmpty() && snap.mixes.isEmpty() && snap.liked == 0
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
        item("search") { Box(Modifier.padding(horizontal = 18.dp)) { DeskSearch(doors) { findSaved = true } } }
        item("highlight") {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val width = if (featured.isEmpty()) maxWidth - 36.dp else (maxWidth * .72f).coerceIn(255.dp, 370.dp)
                LazyRow(contentPadding = PaddingValues(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    item("likes") {
                        FeaturedRecord("我喜欢", if (snap.liked == 0) "打开音频" else snap.liked.toString() + " 首",
                            snap.likesCover, width, true, snap.liked == 0,
                            { opened(MusicView.FAVORITES) }, {
                                if (snap.liked == 0) doors.files()
                                else work {
                                    val songs = ListeningLibrary.entries(c, MusicView.FAVORITES).map { it.track }
                                    if (songs.isNotEmpty()) play(songs, null) else opened(MusicView.FAVORITES)
                                }
                            })
                    }
                    items(featured, key = { it.mix.id }) { it ->
                        val m = it.mix
                        FeaturedRecord(m.title, if (m.size == 0) "选歌" else m.size.toString() + " 首",
                            it.cover, width, false, m.size == 0,
                            { mix = m }, { listen(m) }, { hold(m) })
                    }
                }
            }
        }
        if (issue.isNotEmpty()) item("error") { Box(Modifier.padding(horizontal = 18.dp)) { Notice(issue, true) } }
        item("actions") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 13.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf(Triple(Mark.FOLDER, "手机文件", { opened(MusicView.LOCAL) }),
                    Triple(Mark.LIBRARY, "手机歌单", doors.mixes),
                    Triple(Mark.CLOCK, "最近常听", { opened(MusicView.FREQUENT) }),
                    Triple(Mark.SERVER, "飞牛播放", doors.nas)).forEach { (mark, title, action) ->
                    Column(Modifier.weight(1f).clip(Corners).clickable { action() }.padding(vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Glyph(mark, Tide, 22.dp)
                        Spacer(Modifier.height(6.dp))
                        Strong(title, 13)
                    }
                }
            }
        }
        if (firstUse) item("welcome") {
            Column(Modifier.padding(horizontal = 18.dp)) {
                Section("开始听歌")
                PanelBox(pad = 15) {
                    Strong("从自己的音乐开始", 17)
                    Small("选择音频即可播放。授权一个文件夹，曲库会按专辑、歌手和流派整理。", lines = 3)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(doors.files) { Text("选音频") }
                        OutlinedButton(doors.folders) { Text("选文件夹") }
                    }
                }
            }
        }
        for (section in plan.order.filterNot(plan.hidden::contains)) {
            when (section) {
                ShelfSection.MIXES -> if (mixes.isNotEmpty()) item(section.name) {
                    Ribbon(section.title, doors.mixes) {
                        items(mixes, key = { it.mix.id }) { tile ->
                            val m = tile.mix
                            CoverTile(m.title, m.size.toString() + " 首", tile.cover, false,
                                { mix = m }, { listen(m) }, { hold(m) })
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
                ShelfSection.RECENT, ShelfSection.ADDED -> {
                    val recent = section == ShelfSection.RECENT
                    val songs = if (recent) snap.recent else snap.added
                    if (songs.isNotEmpty()) item(section.name) {
                        Ribbon(section.title, { opened(if (recent) MusicView.RECENT else MusicView.NEW) }) {
                            items(songs, key = { it.key }) { t ->
                                CoverTile(t.name, t.artist.ifBlank { t.provider }, t, false,
                                    { song = t }, { play(songs, t) }, { song = t })
                            }
                        }
                    }
                }
            }
        }
        item("manage") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 15.dp).horizontalScroll(rememberScrollState())) {
                TextButton(doors.folders) { Text("文件夹与空间") }
                TextButton({ opened(MusicView.COPIED) }) { Text("离线副本") }
                if (doors.online) {
                    TextButton({ doors.choose(1) }) { Text("服务器收藏") }
                    TextButton({ doors.choose(2) }) { Text("入库任务") }
                }
            }
        }
    }
    if (findSaved) SavedCollection(snap, close = { findSaved = false },
        openMix = { findSaved = false; mix = it }, openGroup = { findSaved = false; record = it },
        likes = { findSaved = false; opened(MusicView.FAVORITES) })
    mix?.let { LocalMixEditor(it, { mix = null }, play) }
    song?.let { t -> TrackSheet(t, { song = null }) { play(listOf(t), t) } }
    record?.let { b ->
        val songs by produceState<List<Track>?>(null, b.id) {
            try { value = ListeningLibrary.group(c, b.id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = "读取收藏失败"; record = null }
        }
        songs?.let { GroupDetails(LibraryGroup(b.id, b.title, "", it), { record = null }, play) }
    }
    menu?.let { option ->
        AlertDialog(onDismissRequest = { menu = null }, title = { Text(option.title) },
            text = { Text(if (option.remove == null) "置顶歌单和「我喜欢」并排显示，取消后回到我的歌单。"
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
private fun Ribbon(name: String, open: () -> Unit, label: String = "全部", content: LazyListScope.() -> Unit) {
    Column {
        Box(Modifier.padding(horizontal = 18.dp)) { Section(name, label, open) }
        LazyRow(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SavedCollection(snap: MusicHomeSnapshot, close: () -> Unit, openMix: (Mix) -> Unit,
    openGroup: (MusicBookmark) -> Unit, likes: () -> Unit) {
    var term by rememberSaveable { mutableStateOf("") }
    val query = term.trim()
    val mixes = remember(snap, query) { snap.mixes.filter { it.mix.title.contains(query, true) } }
    val saved = remember(snap, query) {
        snap.saved.filter { it.title.contains(query, true) || it.cover.artist.contains(query, true) }
    }
    val liked = "我喜欢".contains(query, true)
    LibrarySheet("查找收藏", close, "在本机查找，包括已隐藏的分区") {
        OutlinedTextField(term, { term = it.take(80) }, Modifier.fillMaxWidth().testTag("saved-filter"),
            placeholder = { Text("歌单、收藏专辑或关注歌手") }, shape = Corners, singleLine = true)
        LazyColumn(Modifier.weight(1f).testTag("saved-results"), contentPadding = PaddingValues(vertical = 10.dp)) {
            if (liked) item {
                SavedRow("我喜欢", snap.liked.toString() + " 首", snap.likesCover, false, likes)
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
