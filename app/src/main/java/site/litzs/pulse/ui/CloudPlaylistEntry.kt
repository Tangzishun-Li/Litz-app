package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun CloudPlaylistEntry(
    pairing: Pairing?, close: () -> Unit, play: (List<Track>, Track?) -> Unit,
    account: AccountLibrary? = null, likesFirst: Boolean = false,
) {
    if (pairing == null) {
        var saved by remember { mutableStateOf(false) }
        if (saved) ListeningShelf(MusicView.FAVORITES, close, play)
        else AlertDialog(onDismissRequest = close,
            title = { Text(if (likesFirst) "网易云红心歌单" else "网易云歌单") },
            text = { Text("在设置里连接服务器，再授权网易云即可打开个人歌单。本机收藏单独保存在曲库里。") },
            confirmButton = { TextButton({ saved = true }) { Text("查看本机收藏") } },
            dismissButton = { TextButton(close) { Text("返回") } })
        return
    }
    val c = LocalContext.current.applicationContext
    val revision by ServiceProfile.revision.collectAsState()
    var publicSearch by remember(pairing, revision) { mutableStateOf(false) }
    if (account == null && !Seoul.supports(pairing)) {
        if (likesFirst && !publicSearch) AlertDialog(onDismissRequest = close,
            title = { Text("网易云红心歌单") },
            text = { Text("当前连接不支持个人歌单。请连接支持网易云授权的服务，或搜索公开歌单。") },
            confirmButton = { TextButton({ publicSearch = true }) { Text("搜索公开歌单") } },
            dismissButton = { TextButton(close) { Text("返回") } })
        else MusicFinder(pairing, close, cloudPlaylists = true, play = play)
        return
    }
    if (publicSearch) {
        MusicFinder(pairing, { publicSearch = false }, cloudPlaylists = true, play = play)
        return
    }
    val api = account ?: remember(pairing, revision) { AccountLibrary(c, pairing) }
    val auth = remember(pairing, revision, account) {
        if (account == null) NeteaseLink.paired(c, pairing) else null
    }
    key(api, revision) {
        CloudPlaylistBrowser(api, close, search = { publicSearch = true }, link = auth, likesFirst = likesFirst,
            queued = { keys -> InboxMonitor.submitted(c, pairing, keys) }, play = play)
    }
}

private fun cloudProblem(error: Exception): String = when (error) {
    is CloudAccountChanged -> "授权或歌单已变更，请刷新网易云歌单"
    is CloudDirectoryEmpty -> "暂未读到网易云歌单，仍显示上次内容"
    is PulseServiceError -> if (error.message.orEmpty().contains("HTTP 400") ||
        error.message.orEmpty().contains("HTTP 404")) "请更新服务器的音乐组件，再读取网易云歌单"
        else error.message ?: "暂时无法读取歌单"
    is java.io.IOException -> "连接暂时中断，已加载的歌曲仍可选择"
    else -> "歌单返回内容不完整，请重新读取"
}

@Composable
internal fun CloudPlaylistBrowser(api: AccountLibrary, close: () -> Unit, search: (() -> Unit)? = null,
                                  link: NeteaseLink? = null, likesFirst: Boolean = false,
                                  queued: suspend (List<String>) -> Unit = {},
                                  play: (List<Track>, Track?) -> Unit) {
    val scope = rememberCoroutineScope()
    val catalog by api.cache.catalog.collectAsState()
    val index = catalog?.cards.orEmpty()
    var refresh by remember { mutableIntStateOf(0) }
    var card by remember { mutableStateOf<AccountCard?>(null) }
    var shared by remember { mutableStateOf(false) }
    var share by remember { mutableStateOf("") }
    var help by remember { mutableStateOf(false) }
    var direct by remember { mutableStateOf(likesFirst) }
    var submitted by remember(catalog?.scope, catalog?.heart) { mutableStateOf(emptySet<String>()) }
    var loading by remember { mutableStateOf(true) }
    var issue by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val current = card?.takeIf { selected ->
        selected.publicId != null || catalog?.includes(selected) == true
    }
    var reloadSongs by remember(current) { mutableIntStateOf(0) }
    var tracksAt by remember(current) { mutableLongStateOf(0L) }
    LaunchedEffect(current, card) {
        val selected = card
        val latest = api.cache.catalog.value
        if (selected != null && selected.publicId == null && current == null &&
            latest?.includes(selected) != true) {
            card = null
            submitted = emptySet()
            note = "授权或歌单已变更，请刷新网易云歌单"
        }
    }
    fun operate(op: String, rows: List<Track>, quality: String? = null) {
        if (working) return
        note = ""
        working = true
        scope.launch {
            try {
                val ticket = api.cache.ticket()
                current?.let { api.cache.checkCard(ticket, it) }
                val count = api.act(op, rows, quality)
                ensureActive()
                api.cache.verify(ticket)
                note = if (op == "save") "已加入服务器收藏"
                else if (count > 0) {
                    val label = if (op == "queue" && quality != null)
                        "（" + (if (quality == MUSIC_QUALITY_AUTO) "自动档" else musicQualityLabel(quality)) + "）"
                    else ""
                    "已添加 " + count + " 个入库任务" + label + "，可在任务里查看"
                }
                else "已有入库记录，未重复提交。若飞牛缺歌，请在「飞牛自动入库」核对文件。"
                if (op == "queue") {
                    val keys = rows.map { it.key }.distinct()
                    submitted = submitted + keys
                    if (count > 0) try {
                        queued(keys)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { note = "任务已提交，可在管理 → 已写入中核对" }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = cloudProblem(e) }
            finally { working = false }
        }
    }
    fun back() {
        when {
            card != null -> { card = null; note = "" }
            shared -> { shared = false; share = "" }
            else -> close()
        }
    }
    fun openHeart(directory: CloudIndex) {
        if (!direct || directory.cards.isEmpty()) return
        direct = false
        val liked = directory.cards.firstOrNull { it.key == directory.heart }
        if (liked != null) card = directory.card(liked)
        else note = "未能唯一识别红心歌单，请按原名选择"
    }
    LaunchedEffect(refresh, help) {
        if (help) return@LaunchedEffect
        loading = true
        issue = ""
        try {
            api.cache.restore()?.let { openHeart(it) }
            val directory = api.directory(force = refresh > 0)
            ensureActive()
            openHeart(directory)
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = cloudProblem(e) }
        finally { loading = false }
    }
    val stamp = if (current == null) catalog?.at ?: 0L else tracksAt
    val caption = if (current == null) "自建与收藏" else "网易云音乐"
    LibrarySheet(current?.title ?: "网易云歌单", ::back,
        if (stamp > 0) caption + " · " + minuteTime(stamp / 1000) + " 更新" else caption, initiallyFull = true,
        headerActions = {
            if (current != null) IconButton({ reloadSongs++ }, enabled = !working) {
                Glyph(Mark.REFRESH, Tide, 22.dp, "刷新歌单曲目")
            }
            if (current == null && search != null) IconButton(search) {
                Glyph(Mark.SEARCH, Tide, 22.dp, "搜索公开歌单")
            }
        }) {
        if (note.isNotEmpty()) Notice(note)
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (current != null) {
            key(current) {
                CloudSongs(api, current, play, submitted, working, ::operate,
                    current.key != null && current.key == catalog?.heart, reloadSongs,
                    repaired = { keys ->
                        submitted = submitted + keys
                        queued(keys)
                    }) { tracksAt = it }
            }
        } else {
            val red = Color(0xff9a3e3d)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(SoftOrange)
                    .clickable { shared = !shared; share = "" }.padding(vertical = 13.dp, horizontal = 15.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Glyph(if (shared) Mark.CLOSE else Mark.ADD, red, 22.dp)
                    Strong(if (shared) "收起链接" else "打开分享歌单", 16, red)
                }
                TextButton({ help = true }, enabled = !working) { Text("账号授权") }
                IconButton({ refresh++ }, enabled = !loading) { Glyph(Mark.REFRESH, Tide, 22.dp, "刷新网易云歌单") }
            }
            if (shared) {
                val id = remember(share) { neteasePlaylistId(share) }
                OutlinedTextField(share, { share = it.take(2048) }, Modifier.fillMaxWidth().testTag("cloud-link"),
                    label = { Text("网易云歌单链接或编号") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    trailingIcon = {
                        IconButton(enabled = id != null, onClick = {
                            if (id != null) {
                                card = AccountCard("分享歌单", publicId = id)
                                share = ""
                                shared = false
                            }
                        }) { Glyph(Mark.NEXT, if (id != null) Tide else Quiet, 21.dp, "读取分享歌单") }
                    })
                Small(if (share.isNotBlank() && id == null) "请使用 music.163.com 的完整歌单链接或数字编号"
                    else "只提交歌单编号，访问权限由网易云决定。", modifier = Modifier.padding(vertical = 6.dp))
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            if (issue.isNotBlank()) Notice(issue, true)
            LazyColumn(Modifier.weight(1f).testTag("cloud-cards"), state = listState,
                contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (index.isEmpty() && !loading) item {
                    PanelBox(color = Paper) {
                        Glyph(Mark.HEADSET, red, 32.dp)
                        Spacer(Modifier.height(12.dp))
                        Strong("还没有读到个人歌单", 19, lines = 2)
                        Small("连接自己的网易云账号，或从分享链接打开歌单。", lines = 4)
                        Spacer(Modifier.height(10.dp))
                        FilledTonalButton({ help = true }, enabled = !working) { Text("连接网易云账号") }
                    }
                }
                itemsIndexed(index, key = { _, row -> row.key }) { _, row ->
                    val likes = row.key == catalog?.heart
                    val title = if (likes) "我喜欢的音乐" else row.name
                    val ink = if (likes) Color.White else Print
                    val brush = if (likes) Brush.linearGradient(listOf(Color(0xff823735), Color(0xffb15f47)))
                        else Brush.linearGradient(listOf(Paper, Paper))
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(brush)
                        .clickable { note = ""; direct = false; card = catalog?.card(row) }
                        .padding(start = 12.dp, top = if (likes) 18.dp else 12.dp, bottom = if (likes) 18.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box {
                            Cover(row, if (likes) 76.dp else 60.dp)
                            if (likes) Box(Modifier.align(Alignment.BottomEnd).background(Color.White, CircleShape)
                                .padding(6.dp)) { CloudHeart(20.dp) }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Strong(title, if (likes) 19 else 17, ink, lines = 2)
                            Small(listOf(if (likes) "红心收藏" else row.artist,
                                if (row.duration > 0) row.duration.toString() + " 首" else "歌单")
                                .filter { it.isNotBlank() }.joinToString(" · "), if (likes) Color.White else Quiet)
                        }
                        IconButton({ operate("save", listOf(row)) }, enabled = !working) {
                            Glyph(Mark.BOOKMARK, ink, 22.dp, "收藏歌单 " + title)
                        }
                    }
                }
                if (index.size >= 50) item {
                    Small("当前音乐服务只返回前 50 张歌单，其他歌单可用分享链接打开。", lines = 3)
                }
            }
        }
    }
    if (help && link != null) {
        NeteaseAuthorization(link, close = { help = false }, changing = {
            // A lost reply can still mean a committed change. Never keep old
            // private cards on screen if the subsequent refresh fails.
            submitted = emptySet()
            issue = ""
            note = ""
            card = null
            shared = false
            share = ""
        }, changed = { linked ->
            note = if (linked) "已验证网易云授权" else "已解除本服务的网易云授权"
            help = false
            scope.launch { listState.scrollToItem(0) }
        })
    } else if (help) AlertDialog(onDismissRequest = { help = false }, title = { Strong("连接网易云音乐", 20) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("1　打开自己服务器的 go-music-dl 管理页。首次使用先完成管理账号设置。")
                Text("2　进入设置 → 平台 Cookie → 网易云音乐，用网易云音乐扫码确认。无需向 Litz 粘贴密码或 Cookie。")
                Text("3　回到这里刷新。点红心歌单查看喜欢的歌，点书签收藏到 Litz 服务器。")
            }
        }, confirmButton = { TextButton({ help = false; refresh++ }) { Text("重新读取") } },
        dismissButton = { TextButton({ help = false }) { Text("关闭") } })
}

@Composable
private fun ColumnScope.CloudSongs(
    api: AccountLibrary, card: AccountCard, play: (List<Track>, Track?) -> Unit,
    submitted: Set<String>, busy: Boolean,
    act: (String, List<Track>, String?) -> Unit,
    fromHearts: Boolean, reload: Int, repaired: suspend (List<String>) -> Unit,
    displayedAt: (Long) -> Unit,
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val copies = rememberCloudCopies()
    var approve by remember { mutableStateOf<List<Track>?>(null) }
    val personal = api.supportsFollow && card.key != null && card.scope?.matches(CLOUD_SCOPE) == true
    var backup by remember { mutableStateOf<List<Track>?>(null) }
    var review by remember { mutableStateOf<Track?>(null) }
    var savingLike by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf(emptyList<Track>()) }
    var total by remember { mutableIntStateOf(card.count) }
    var loading by remember { mutableStateOf(true) }
    var issue by remember { mutableStateOf("") }
    var more by remember { mutableStateOf<Int?>(null) }
    var save by remember { mutableStateOf<List<Track>?>(null) }
    var selection by remember { mutableStateOf(emptySet<Int>()) }
    var picking by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var filtering by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    val hearts by api.cache.hearts.collectAsState()
    var pending by remember { mutableStateOf<CloudSongsPage?>(null) }
    // Do not silently redirect a selected index or an open action to a different recording.
    val hold by rememberUpdatedState(picking || more != null || approve != null || review != null ||
        save != null || backup != null)
    fun publish(page: CloudSongsPage) {
        rows = page.rows
        total = page.total
        displayedAt(page.at)
    }
    LaunchedEffect(hold, pending) {
        if (!hold) pending?.let { publish(it); pending = null }
    }
    LaunchedEffect(refresh, reload) {
        loading = true
        issue = ""
        try {
            api.songs(card, force = refresh > 0 || reload > 0) { next ->
                if (hold && rows.isNotEmpty()) pending = next
                else { pending = null; publish(next) }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = cloudProblem(e) }
        finally { loading = false }
    }
    LaunchedEffect(fromHearts, rows.isNotEmpty(), reload) {
        if (!fromHearts && card.key != null && rows.isNotEmpty()) api.refreshHeartsQuietly()
    }
    val visible = remember(rows, filter) {
        rows.indices.filter { i -> filter.isBlank() || rows[i].let {
            it.name.contains(filter, true) || it.artist.contains(filter, true) || it.album.contains(filter, true)
        } }
    }
    val subset = remember(rows, selection, visible, picking) {
        if (picking) selection.sorted().mapNotNull(rows::getOrNull) else visible.map { rows[it] }
    }
    fun toggle(index: Int) {
        selection = if (index in selection) selection - index else selection + index
    }
    fun listen(index: Int? = null, version: Track? = null) {
        val start = if (index == null) -1 else visible.indexOf(index).takeIf { it >= 0 } ?: return
        val queue = cloudPlayback(subset, copies)
        if (start >= 0 && version != null) queue[start] = version.copy()
        play(queue, queue.getOrNull(start))
    }
    fun like(song: Track, liked: Boolean) {
        if (savingLike || !Part.MUSIC.enabled(c)) return
        savingLike = true
        scope.launch {
            try {
                ListeningLibrary.like(c, song, !liked)
                note = if (liked) "已从本机收藏中移除（本机写入；开启收藏同步后匹配项可跨设备；网易云红心只读且不变）"
                else "已加入本机收藏（本机写入；开启收藏同步后匹配项可跨设备；网易云歌单只读且保持不变）"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { note = "未能更新本机收藏（本机写入未完成），再次点按红心重试；开启收藏同步后匹配项可跨设备；网易云红心只读且不受影响" }
            finally { savingLike = false }
        }
    }
    PlaylistFollow(api, card, chooseHistory = if (rows.isEmpty()) null else ({ picking = true }),
        chooseBackup = if (personal) ({ backup = emptyList() }) else null,
        queued = { refresh++ })
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (issue.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
        Small(issue, Copper, Modifier.weight(1f), 3)
        TextButton({ refresh++ }) { Text("重新读取") }
    }
    if (rows.isEmpty() && !loading && issue.isEmpty()) Notice("未读到歌曲，请检查歌单权限或重新连接网易云。")
    if (rows.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(18.dp)).padding(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                .clickable(enabled = subset.isNotEmpty()) { listen() }
                .testTag("cloud-play").padding(5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.size(42.dp).background(Tide, CircleShape), contentAlignment = Alignment.Center) {
                    Glyph(Mark.PLAY, Color.White, 21.dp)
                }
                Column(Modifier.weight(1f)) {
                    Strong(when {
                        picking -> "播放所选"
                        filter.isNotBlank() -> "播放结果"
                        rows.size < total -> "播放已载入"
                        else -> "播放全部"
                    }, 16)
                    Small(if (rows.size < total && !picking) rows.size.toString() + " / " + total + " 首"
                        else subset.size.toString() + " 首")
                }
            }
            IconButton(enabled = subset.isNotEmpty(), onClick = { save = subset }) {
                Glyph(Mark.BOOKMARK, Tide, 21.dp, "添加到 Litz 歌单")
            }
            IconButton({ filtering = !filtering; filter = "" }) {
                Glyph(Mark.SEARCH, Tide, 21.dp, "搜索歌单内歌曲")
            }
            IconButton({ picking = !picking; selection = emptySet() }) {
                Glyph(if (picking) Mark.CLOSE else Mark.DONE, Tide, 21.dp, if (picking) "完成多选" else "多选歌曲")
            }
        }
        if (filtering) OutlinedTextField(filter, { filter = it.take(80) }, Modifier.fillMaxWidth(),
            singleLine = true, label = { Text("歌曲、歌手或专辑") }, shape = RoundedCornerShape(15.dp))
        if (picking) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ selection = if (selection.isEmpty()) visible.toSet() else emptySet() }) {
                    Text(if (selection.isEmpty()) "全选结果" else "清空")
                }
                Spacer(Modifier.weight(1f))
                IconButton(enabled = subset.isNotEmpty(), onClick = {
                    note = LitzPlayer.append(c, cloudPlayback(subset, copies)).hint
                }) {
                    Glyph(Mark.ADD, Tide, 22.dp, "所选加到队尾")
                }
                IconButton(enabled = !busy && subset.size in 1..100, onClick = { act("save", subset, null) }) {
                    Glyph(Mark.CLOUD, Tide, 22.dp, "服务器收藏所选")
                }
                if (!personal) FilledTonalButton(enabled = !busy && subset.isNotEmpty(), onClick = { approve = subset }) {
                    Text("交给飞牛")
                }
            }
            if (personal) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ approve = subset }, Modifier.weight(1f), enabled = !busy && subset.isNotEmpty()) {
                    Text("交给飞牛")
                }
                FilledTonalButton({ backup = subset }, Modifier.weight(1f).testTag("cloud-backup-selection"),
                    enabled = !busy && subset.isNotEmpty()) { Text("核库补入") }
            }
            if (subset.size > 100) Small("服务器收藏和飞牛入库一次最多 100 首，Litz 歌单可直接保存全部。", Copper)
        }
        if (note.isNotEmpty()) Small(note, Tide)
        Small(
            "写入位置：网易云红心在网易云账号中只读，取消请在网易云操作；本机收藏本机写入本机曲库（离线可保存，失败可再次点按红心重试）；开启收藏同步后匹配项可跨设备；取消只影响所选来源。",
            Quiet, lines = 3,
        )
        if (card.count > 0 && card.count != total && !loading) {
            Small("原歌单标注 " + card.count + " 首，当前账号可读取 " + total + " 首。", Copper)
        }
        LazyColumn(Modifier.weight(1f).testTag("cloud-tracks"), contentPadding = PaddingValues(vertical = 9.dp)) {
            if (visible.isEmpty()) item { Notice("歌单内没有匹配的曲目") }
            items(visible, key = { it }) { i ->
                val song = rows[i]
                val copy = copies?.match(song)
                val liked = copies?.likes?.contains(song.key) == true
                val red = fromHearts || song.key in hearts
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(if (i in selection) SoftSea else Color.Transparent)
                    .combinedClickable(onClick = { if (picking) toggle(i) else listen(i) },
                        onLongClick = { picking = true; toggle(i) }, onLongClickLabel = "选中歌曲")
                    .padding(vertical = 7.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    Cover(song, 49.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(song.name, 17)
                        Small(listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · "), lines = 1)
                        val preferred = if (copy != null) copies?.preferred(song) else null
                        val hint = when {
                            preferred?.matched != null -> "已核对同曲 · 可择快播放"
                            preferred != null -> "飞牛播放"
                            copy != null -> "保留原音源 · 飞牛可选"
                            song.state == "done" -> "已写入 · 核对飞牛版本"
                            song.state == "failed" -> "入库未完成 · " + song.issue + " · 在任务中重试"
                            song.key in submitted || song.state in setOf("waiting", "working") -> "已有入库任务"
                            else -> ""
                        }
                        val quality = song.qualitySummary
                        val detail = listOf(hint, quality).filter { it.isNotBlank() }.joinToString(" · ")
                        if (detail.isNotEmpty()) Small(detail, Tide, lines = 2)
                    }
                    if (picking) Checkbox(i in selection, null)
                    else {
                        if (red) IconButton({ note = CLOUD_HEART_HINT },
                            Modifier.semantics { contentDescription = "已在网易云红心 " + song.name }) {
                            CloudHeart(22.dp)
                        } else IconButton({ like(song, liked) }, enabled = !savingLike && copies != null) {
                            Glyph(Mark.HEART, if (liked) Color(0xff993433) else Quiet, 20.dp,
                                (if (liked) "移出本机收藏 " else "加入本机收藏 ") + song.name,
                                Modifier.background(if (liked) SoftOrange else Color.Transparent, CircleShape).padding(7.dp))
                        }
                        IconButton({ more = i }) { Glyph(Mark.MORE, Quiet, 21.dp, "操作 " + song.name) }
                    }
                }
            }
        }
    }
    more?.let { index ->
        val song = rows.getOrNull(index) ?: return@let
        val copy = copies?.match(song)
        LibrarySheet(song.name, { more = null }, song.artist) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (copy != null) {
                    Shortcut(Mark.SERVER, "从飞牛播放", copy.subtitle) {
                        more = null
                        if (copies?.current() == true) listen(index, copy)
                    }
                    Shortcut(Mark.CLOUD, "从网易云播放", "使用歌单原音源") {
                        more = null
                        listen(index, song)
                    }
                }
                Shortcut(Mark.SEARCH, if (song.state == "done") "核对飞牛曲库与版本" else "查找飞牛副本",
                    if (song.state == "done") "只核对已写入的文件" else "选用曲库已有的录音，避免重复入库") {
                    more = null
                    review = song
                }
                if (personal) Shortcut(Mark.SERVER, "核库补入", "检查飞牛文件和旧任务，确认后只补这一首") {
                    more = null
                    backup = listOf(song)
                }
                Shortcut(Mark.PLAY, "下一首播放", "保留当前播放进度") {
                    note = LitzPlayer.queueNext(c, copies?.preferred(song) ?: song).hint
                    more = null
                }
                if ((fromHearts || song.key in hearts) && copies?.likes?.contains(song.key) == true) {
                    Shortcut(Mark.BOOKMARK, "移出本机收藏", "保留网易云红心") { more = null; like(song, true) }
                }
                Shortcut(Mark.BOOKMARK, "加入服务器收藏", "保留歌曲来源，不修改网易云账号") { more = null; act("save", listOf(song), null) }
                Shortcut(Mark.BOOKMARK, "添加到 Litz 歌单", "可以和飞牛、本地歌曲放在一起") { more = null; save = listOf(song) }
                if (copy == null && song.state != "done") Shortcut(Mark.SERVER, "交给飞牛", "先核对，再加入音频入库任务") {
                    more = null
                    approve = listOf(song)
                }
            }
        }
    }
    save?.let { selected ->
        SaveMix(selected, { save = null }) { mix -> note = "已加入「" + mix.title + "」"; save = null }
    }
    review?.let { song ->
        DownloadReviewSheet(song, copies?.verified(song), { review = null }, {}) { value ->
            review = null
            play(listOf(value), value)
        }
    }
    backup?.let { chosen ->
        SelectedBackup(api, card, chosen.takeIf { it.isNotEmpty() }, { backup = null }) { keys ->
            refresh++
            repaired(keys)
        }
    }
    approve?.let { selected ->
        val keys = selected.filter { it.song && it.source == "netease" }.map { it.key }.distinct()
        val probe: suspend () -> MusicQualitySupport? = { api.qualities(keys) }
        CloudQueueDialog(selected, submitted, copies, busy, { approve = null }, probe) { songs, quality ->
            approve = null
            act("queue", songs, quality)
        }
    }
}
