package site.litzs.pulse.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.JSONObject
import site.litzs.pulse.data.*

@Composable
internal fun trackArtwork(t:Track, playing:Boolean):java.io.File? {
    if(!t.phoneAudio && !t.onNas && t.pressing.art.isEmpty())return null
    val app=LocalContext.current.applicationContext
    val session=if(t.onNas)NasAccess.changes.collectAsState().value else 0L
    val version=PhoneAudio.cacheVersion.collectAsState().value
    val browse=if(t.onNas && !playing)PhoneAudio.listVersion.collectAsState().value else 0L
    val route=if(t.onNas && playing)LitzPlayer.route.collectAsState().value else null
    // Reset the value as well as cancelling the old producer. An item in a
    // lazy list can keep its song key while the server replaces its artwork.
    return key(t,playing,session,version,browse,route) {
        val art by produceState(PhoneAudio.cached(t),t) {
            value=if(playing)PhoneAudio.playingArt(app,t) else PhoneAudio.listArt(app,t)
        }
        art
    }
}

@Composable
internal fun Cover(t: Track, size: Dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * .2f)).background(SoftOrange),
        contentAlignment = Alignment.Center,
    ) {
        AlbumPrint(t.album.ifBlank {t.name}.hashCode(),Modifier.matchParentSize())
        trackArtwork(t,playing=false)?.let {
            AsyncImage(it,null,Modifier.fillMaxSize().testTag("track-art"),contentScale=ContentScale.Crop)
        }
        if (!t.onNas && t.cover.isNotBlank() && t.pressing.art.isEmpty())
            AsyncImage(t.cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

/** Standalone hosts use the same floating handle as the main activity. */
@Composable
private fun MusicFrame(
    parent: MusicWindow?, window: MusicWindow, canShowPlayer: Boolean, preview: ReturnMotion?,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (parent != null) Column(Modifier.fillMaxSize().localReturn(preview), content = content)
    else CompositionLocalProvider(LocalMusicWindow provides window) {
        GlobalPlayback(window, root = true, musicPage = true, enabled = canShowPlayer) {
            Column(Modifier.fillMaxSize().localReturn(preview), content = content)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicDesk(settings: SettingsState, active: Boolean, account: AccountLibrary? = null) {
    val c = LocalContext.current
    val p = settings.pairing
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var tab by rememberSaveable { mutableIntStateOf(4) }
    val order=(0..6).toList()
    var facet by rememberSaveable { mutableStateOf(LibraryFacet.TRACK) }
    var previousMain by rememberSaveable { mutableIntStateOf(4) }
    val musicPages=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val session=remember(p) { SearchShelf() }
    val libraryReselected=remember { kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    var newList by remember { mutableStateOf(false) }
    var imported by remember { mutableStateOf<android.net.Uri?>(null) }
    var editing by remember { mutableStateOf<Mix?>(null) }
    val openList=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null)imported=uri
    }
    val trail=rememberNasTrail()
    var q by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableIntStateOf(0) }
    var source by rememberSaveable { mutableIntStateOf(0) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(false) }
    val types = listOf("song", "album", "playlist", "charts")
    val providers = Track.origins
    var search by remember { mutableStateOf(emptyList<Track>()) }
    var library by remember { mutableStateOf(emptyList<Track>()) }
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var queue by remember {
        mutableStateOf(
            runCatching {
                    JSONObject(
                        c.getSharedPreferences("highlights", 0).getString("music_state", null)
                            ?: "{}"
                    )
                }
                .getOrDefault(JSONObject())
        )
    }
    var expanded by remember { mutableStateOf<Track?>(null) }
    var detail by remember { mutableStateOf<List<Track>?>(null) }
    var collection by remember { mutableStateOf("") }
    var tried by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    val api = remember(p) { ShelfRequest { path, body -> Station.call(p, path, body) } }
    var shelf by rememberSaveable { mutableStateOf("") }
    var adding by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var nasOpen by rememberSaveable { mutableStateOf(false) }
    var confirmUnlink by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf<LinkCode?>(null) }
    var filter by rememberSaveable { mutableStateOf("") }
    var finder by remember {mutableStateOf(false)}
    var cloudPlaylists by rememberSaveable { mutableStateOf(false) }
    var cloudLikes by rememberSaveable { mutableStateOf(false) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var controls by remember {mutableStateOf(false)}
    if(controls)MusicPreferences(pairing=p) {controls=false}
    var mine by remember {mutableStateOf<MusicView?>(null)}
    var phoneMixes by remember {mutableStateOf(false)}
    var files by remember {mutableStateOf(false)}
    var trackInfo by remember {mutableStateOf<Track?>(null)}
    var savedFinder by rememberSaveable { mutableStateOf(false) }
    var listeningReport by rememberSaveable { mutableStateOf(false) }
    val parentWindow=LocalMusicWindow.current
    val fallback=rememberSaveable(saver=MusicWindow.saver){MusicWindow()}
    val window=parentWindow?:fallback
    val fullPlayer=window.page>=0
    fun play(tracks: List<Track>, start: Track? = null) {
        val result=LitzPlayer.play(c,tracks,start)
        if(!result.accepted){issue=result.hint;return}
        expanded = null
        if(shelf!="stream")shelf = ""
        selection = emptySet()
        window.expand()
    }
    val localPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            if (uris.size>QueueIds.LIMIT){issue=QueueChange.FULL.hint;return@launch}
            val tracks = localSongs(c,uris)
            if (tracks.isEmpty()) issue = "无法打开所选音频，请确认文件可读"
            else play(tracks)
        }
    }
    LaunchedEffect(active, parentWindow) { if(active && parentWindow == null) LitzPlayer.restore(c) }
    LaunchedEffect(active, p) { if (active && account == null) CloudAudioRoute.warm(c, p) }
    val nas = queue.optJSONObject("nas")
    var revision by remember { mutableIntStateOf(0) }
    val paused = queue.optBoolean("paused")
    val connected=nas!=null && System.currentTimeMillis()/1000-nas.optLong("seen")<=120
    var review by remember {mutableStateOf<Track?>(null)}
    var links by remember {mutableStateOf(emptyMap<String,Track>())}
    var retry by remember {mutableStateOf(emptyList<String>())}
    val receipts by DownloadReview.revision.collectAsState()
    val policy by InboxMonitor.revision.collectAsState()
    val nasVersion by NasAccess.changes.collectAsState()
    var revisit by remember { mutableIntStateOf(0) }
    var tracking by remember(tab,library,nasVersion,policy,revisit) {mutableStateOf(emptyMap<String,ReceiptState>())}
    LaunchedEffect(tab,library,active,controls,review,fullPlayer,revision,receipts,nasVersion) {
        if(tab!=3 || !active)links=emptyMap()
        else if(!controls && !fullPlayer && review==null) {
            links=try {DownloadReview.indexed(c,library)}
                catch(e:CancellationException){throw e}
                catch(_:Exception){emptyMap()}
        }
    }
    LaunchedEffect(tab,library,active,controls,review,fullPlayer,nasVersion,policy,revisit,owner) {
        if(tab!=3 || !active || controls || fullPlayer || review!=null || library.isEmpty())return@LaunchedEffect
        if(!InboxMonitor.enabled(c) && revisit==0)return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            for (interval in listOf(0L,12_000L,30_000L,60_000L)) {
                delay(interval)
                if(!InboxMonitor.enabled(c))break
                val profile=withContext(Dispatchers.IO){runCatching{NasAccess.browse(c)}.getOrNull()}?:break
                val client=NasMusic(profile)
                val known=DownloadReview.indexed(c,library)
                val pending=library.filter { it.state=="done" && it.key !in known && tracking[it.key]?.retry!=false }
                if(pending.isEmpty())break
                for(t in pending) {
                    ensureActive()
                    val result=try { DownloadReview.automatic(c,client,t) }
                        catch(e:CancellationException){throw e}
                        catch(_:Exception){ReceiptState.UNREACHABLE}
                    tracking=tracking+(t.key to result)
                    if(result in setOf(ReceiptState.UNREACHABLE,ReceiptState.WIFI,ReceiptState.AUTH,ReceiptState.PAUSED))break
                    delay(250)
                }
            }
        }
    }
    val counts = queue.optJSONObject("counts")
    val status = rememberHighlight(Part.MUSIC)
    val displayed =
        if(tab>=4)emptyList()
        else if (tab == 0) detail ?: search
        else
            library.filter {
                (it.name + " " + it.artist + " " + it.album).contains(filter.trim(), true)
            }
    val accountRevision by ServiceProfile.revision.collectAsState()
    var queueSelection by remember(p, tab, accountRevision) { mutableStateOf<List<Track>?>(null) }
    val copies = rememberCloudCopies(tab == 1 || queueSelection != null)
    fun playRows(rows: List<Track>, first: Track? = null, fromNas: Boolean = false) {
        if (tab != 1) return play(rows, first)
        val position = rows.indexOfFirst { it === first }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.key == first?.key }
        if (first != null && position < 0) {
            issue = "收藏已更新，请重新选择歌曲"
            return
        }
        val queueRows = cloudPlayback(rows, copies)
        if (fromNas && first != null) queueRows[position] = copies?.match(first)?.copy() ?: return
        play(queueRows, queueRows.getOrNull(position))
    }
    val sections=order.map {key(it){rememberLazyListState()}}
    val state=sections[order.indexOf(tab)]
    fun execute(task: suspend () -> Unit) {
        if (busy) return
        focus.clearFocus()
        scope.launch {
            busy = true
            issue = ""
            info = ""
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = connectionMessage(e)
            } finally {
                busy = false
            }
        }
    }
    fun selectTab(i: Int) {
        if(i==tab) {
            when (tab) {
                5 -> libraryReselected.tryEmit(Unit)
                6 -> session.state.requestScrollToItem(0)
                else -> scope.launch { state.animateScrollToItem(0) }
            }
            return
        }
        if (tab >= 4 && i < 4) previousMain=tab
        tab = i
        page = 0
        selection = emptySet()
        filter = ""
        issue = ""
        info = ""
        detail = null
        collection = ""
    }
    fun loadSearch(detailItem: Track? = null) {
        if (detailItem == null && kind != 3 && q.isBlank()) {
            issue = "输入歌名、歌手或专辑名"
            return
        }
        val category = types[kind]
        val route = providers.keys.elementAt(source)
        val keyword = q.trim()
        val atTab = tab
        execute {
            val songs = MusicApi.search(p, keyword, route, category, detailItem?.key)
            if (atTab == tab) {
                selection = emptySet()
                if (detailItem != null) {
                    detail = songs
                    collection = detailItem.name
                } else {
                    search = songs
                    tried = true
                    detail = null
                    collection = ""
                }
                sections[order.indexOf(0)].scrollToItem(0)
            }
        }
    }
    fun operation(op: String, keys: List<String>, quality: String? = null) {
        execute {
            val number = MusicApi.control(p, op, keys, quality)
            if(number>0 && op in setOf("queue","retry","cancel")) {
                try { InboxMonitor.submitted(c.applicationContext,p,keys,op=="cancel") }
                catch(e:CancellationException){throw e}
                catch(_:Exception){issue="任务已提交，可在已写入中手动核对"}
            }
            info =
                when (op) {
                    "queue" ->
                        if (number == 0) "已在任务或入库记录中"
                        else {
                            val label = when {
                                quality == null -> ""
                                quality == MUSIC_QUALITY_AUTO -> "（自动档）"
                                else -> "（" + musicQualityLabel(quality) + "）"
                            }
                            "已添加 " + number + " 首" + label + "，" +
                                (if (nas == null) "请连接飞牛" else "等待飞牛接收")
                        }
                    "pause" -> "已暂停领取，正在下载的任务允许完成"
                    "resume" -> "已恢复任务领取"
                    "save" -> "已收藏"
                    "forget" -> "已取消收藏"
                    "cancel" -> "已撤销任务"
                    else -> if(number>0)"已重新排队 "+number+" 首" else "这批任务已经处理，无需重复提交"
                }
            selection = emptySet()
            revision++
        }
    }
    fun one(op: String, t: Track) = operation(op, listOf(t.key))
    LaunchedEffect(tab, page, active, p, revision, owner, nasOpen) {
        library = if (tab == 2 && page == 0) Track.parse(queue) else emptyList()
        more = false
        if (active && p != null && (tab in 1..3 || nasOpen))
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive && Part.MUSIC.enabled(c)) {
                    try {
                        val group =
                            when (tab) {
                                1 -> "saved"
                                3 -> "done"
                                else -> "queue"
                            }
                        val data =
                            if (group == "queue" && page == 0) Station.call(p, "/music/status")
                            else
                                Station.call(
                                    p,
                                    "/music/library",
                                    JSONObject().put("group", group).put("page", page),
                                )
                        queue = data
                        if (tab in 1..3) {
                            library = Track.parse(data)
                            more = data.optBoolean("more")
                        }
                        if (group == "queue" && page == 0) Highlights.music(c, data)
                        if (issue.startsWith("队列状态")) issue = ""
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (issue.isBlank()) issue = "队列状态暂不可用，" + connectionMessage(e)
                    }
                    delay(if (tab == 2 || nasOpen) 10_000 else 60_000)
                }
            }
    }
    fun returnToMusic() {
        if(detail!=null){detail=null;selection=emptySet();collection=""}
        else selectTab(if(tab<4)previousMain else 4)
    }
    val tabReturn = rememberLocalReturn(active && tab != 4, tab to (detail != null), ::returnToMusic)
    LaunchedEffect(p) { if(p==null && tab<4)selectTab(4) }
    val doors=MusicDoors(
        choose={selectTab(it)},
        search={session.change(it);selectTab(6)},
        browse={facet=it;selectTab(5)},
        settings={controls=true},
        files={localPicker.launch(arrayOf("audio/*"))},
        folders={files=true},
        mixes={phoneMixes=true},
        newMix={newList=true},
        importMix={openList.launch(arrayOf("*/*"))},
        nas={shelf="stream"},
        cloud={cloudLikes=false;cloudPlaylists=true},
        manage={managing=true},
        library={mine=it},
        cloudLikes={cloudLikes=true;cloudPlaylists=true},
        connect={nasOpen=true},
        remote={adding=emptyList();shelf=if(it)"nas" else "lists"},
        online=p!=null,
    )
    MusicFrame(parentWindow, window, selection.isEmpty(), tabReturn) {
        MusicNavigation(tab,doors,::returnToMusic)
        if(tab>=4) {
            if(info.isNotEmpty() || issue.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=18.dp),verticalAlignment=Alignment.CenterVertically){
                    Small(issue.ifBlank {info},if(issue.isBlank())Tide else Copper,Modifier.weight(1f),lines=3)
                    IconButton({info="";issue=""}) {Glyph(Mark.CLOSE,Quiet,18.dp,"关闭提示")}
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                musicPages.SaveableStateProvider(tab) {
                    when(tab) {
                        4 -> MusicHome(state,doors,::play, pairing = p)
                        5 -> MusicLibrary(doors,facet,{facet=it},::play,active,libraryReselected, pairing = p) { savedFinder = true }
                        6 -> MusicSearch(p,session,doors,::play,{expanded=it},{finder=true})
                    }
                }
            }
        } else LazyColumn(
            Modifier.weight(1f),
            state = state,
            contentPadding = screenPadding,
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            if(tab==2)item {
                Box(
                    Modifier.fillMaxWidth().clip(Corners).background(Color(0xfff5dfd1)).clickable {
                        nasOpen = true
                    }
                ) {
                    Vinyl(
                        Modifier.align(Alignment.CenterEnd)
                            .offset(x = 21.dp, y = 13.dp)
                            .size(119.dp)
                    )
                    FilledTonalButton(
                        onClick={shelf="stream"},
                        modifier=Modifier.align(Alignment.CenterEnd).padding(end=10.dp),
                        colors=ButtonDefaults.filledTonalButtonColors(containerColor=Foam,contentColor=Navy),
                        contentPadding=PaddingValues(horizontal=12.dp,vertical=10.dp)
                    ) {
                        Glyph(Mark.PLAY,Navy,17.dp)
                        Spacer(Modifier.width(4.dp))
                        Text("飞牛播放")
                    }
                    Column(Modifier.fillMaxWidth().padding(start=17.dp,end=128.dp,top=15.dp,bottom=15.dp)) {
                        Caption(if (nas == null) "飞牛 NAS" else nas.optString("name"), Copper)
                        Strong(
                            if (nas == null) "连接接收端"
                            else if (issue.startsWith("队列状态")) "上次记录"
                            else if (paused) "已暂停领取" else status.note.ifBlank { "查看接收端" },
                            21,
                            Print,
                            Modifier.fillMaxWidth(),
                        )
                        Small(
                            "写入 " +
                                (counts?.optInt("done") ?: 0) +
                                "   ·   等待 " +
                                (counts?.optInt("waiting") ?: 0) +
                                "   ·   失败 " +
                                (counts?.optInt("failed") ?: 0),
                            Print,
                        )
                    }
                }
            }
            if(tab==1 || tab==3)item {
                MusicShelfLinks { nasTab ->
                    if (!busy) {
                        adding = emptyList()
                        shelf = if (nasTab) "nas" else "lists"
                    }
                }
            }
            if (tab == 0 && detail == null) {
                item {
                    Options(listOf("单曲", "专辑", "歌单", "榜单"), kind) {
                        if (!busy) {
                            kind = it
                            tried = false
                            search = emptyList()
                            selection = emptySet()
                            if (it == 3) loadSearch()
                        }
                    }
                }
                if (kind != 3) {
                    item {
                        OutlinedTextField(
                            q,
                            { q = it.take(72) },
                            Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("在线发现 · 搜索歌手或作品") },
                            trailingIcon = {
                                Tool(Mark.SEARCH, "搜索", Color.White, Navy) { loadSearch() }
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { loadSearch() }),
                            shape = RoundedCornerShape(18.dp),
                        )
                    }
                    item {
                        Options(providers.values.toList(), source) {
                            if (!busy) {
                                source = it
                                selection = emptySet()
                                if (q.isNotBlank()) loadSearch()
                            }
                        }
                    }
                } else item { Section("平台榜单", "重新载入") { loadSearch() } }
            } else if (tab == 0) {
                item {
                    Section(collection, "返回列表") {
                        detail = null
                        selection = emptySet()
                    }
                }
            } else if (tab == 2) {
                item {
                    val failed=library.filter {it.state=="failed"}
                    val waiting=counts?.optInt("waiting")?:0
                    val activeJobs=counts?.optInt("working")?:0
                    PanelBox(color=SoftSea,pad=15) {
                        Strong(when {paused->"已暂停接新任务";!connected->"等待飞牛上线";else->"接收端已连接"},17,Tide)
                        Small("待领取 "+waiting+"  ·  处理中 "+activeJobs+"  ·  本页失败 "+failed.size)
                        Small(if(paused)"暂停期间已领取的任务仍会完成。"
                            else if(InboxMonitor.enabled(c))"写入后自动等待索引。多个版本由你选择。" else "断开后保留任务。已写入的歌曲可单独核对曲库。",lines=2)
                        if(failed.isNotEmpty()) {
                            if(failed.any {it.detail=="storage"})Small("请先检查飞牛剩余空间和音乐目录写权限。",Copper)
                            TextButton(onClick={retry=failed.map {it.key}.distinct()},enabled=!busy){Text("重试本页失败任务")}
                        }
                    }
                }
                item {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilledTonalButton(
                            enabled = !busy,
                            onClick = { operation(if (paused) "resume" else "pause", emptyList()) },
                        ) {
                            Text(if (paused) "继续领取" else "暂停领取")
                        }
                        TextButton(enabled = !busy, onClick = { revision++ }) { Text("更新进度") }
                    }
                }
            } else if(tab!=4)
                item {
                    if(tab==3) PanelBox(color=SoftSea,pad=14) {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Strong("飞牛入库",17,Tide,Modifier.weight(1f))
                            TextButton({controls=true}) {Text("设置")}
                            if(InboxMonitor.enabled(c))TextButton({revisit++}){Text("重新核对")}
                        }
                        Small("本页可播放 "+links.size+" / "+library.size+"  ·  "+
                            if(!InboxMonitor.enabled(c))"点按单曲核对"
                            else tracking.values.firstOrNull { it==ReceiptState.AUTH || it==ReceiptState.UNREACHABLE || it==ReceiptState.WIFI }?.label
                                ?: "仅自动关联唯一匹配的录音")
                    }
                    OutlinedTextField(
                        filter,
                        { filter = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("筛选本页作品") },
                        leadingIcon = { Glyph(Mark.SEARCH, Quiet, 20.dp) },
                        shape = RoundedCornerShape(17.dp),
                    )
                }
            if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (info.isNotBlank()) item { Notice(info) }
            if (issue.isNotBlank()) item { Notice(issue, true) }
            if (tab!=4 && displayed.isEmpty() && !busy)
                item {
                    PanelBox {
                        val title =
                            when (tab) {
                                0 -> if (tried || detail != null) "没有找到可用结果" else "从喜欢的作品开始"
                                1 -> "暂无匹配收藏"
                                2 -> "暂无排队任务"
                                else -> "没有匹配的入库记录"
                            }
                        Strong(title, 17)
                        Spacer(Modifier.height(7.dp))
                        Small(
                            when (tab) {
                                0 -> "点曲目播放，点菜单收藏、加入歌单或交给飞牛。加号可选本地音频。在线可播放范围由来源决定。"
                                1 -> "在单曲、专辑或歌单的菜单中选择收藏。"
                                2 -> "飞牛离线时服务器保留任务，重新连接后继续。"
                                else -> "这里显示接收端确认写入本地曲库的记录。"
                            },
                            lines = 5,
                        )
                    }
                }
            if (tab in 0..1 && displayed.any { it.song })
                item {
                    Section(
                        displayed.size.toString() + " 项",
                        if (selection.isEmpty()) "批量选择" else "清空选择",
                    ) {
                        selection =
                            if (selection.isEmpty())
                                displayed.filter { it.song }.take(100).map { it.key }.toSet()
                            else emptySet()
                    }
                }
            if(tab==3 && displayed.isNotEmpty())item {
                Small("点未关联曲目核对索引。已关联的直接从飞牛播放，菜单里也能打开原在线版本。",lines=3)
            }
            if(tab==3 && displayed.any {it.key in links})item {
                FilledTonalButton({play(displayed.mapNotNull {links[it.key]})}){Text("播放本页已关联歌曲")}
            }
            if (tab!=3 && displayed.any { it.song }) item {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    FilledTonalButton(onClick={
                        playRows(if(selection.isEmpty()) displayed else displayed.filter { it.key in selection })
                    }) {
                        Glyph(Mark.PLAY,Tide,17.dp)
                        Text(if (selection.isEmpty()) "  播放本页" else "  播放所选")
                    }
                    Spacer(Modifier.width(12.dp))
                    Small("点歌名播放，点右侧菜单管理")
                }
            }
            items(displayed, key = { it.key }) { t ->
                val on = t.key in selection
                val multi = selection.isNotEmpty() && t.song
                fun toggle() {
                    selection =
                        if (on) selection - t.key
                        else if (selection.size < 100) selection + t.key else selection
                }
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(19.dp))
                        .background(if (on) SoftBlue else Panel)
                        .clickable {
                            when {
                                multi -> toggle()
                                t.state=="done" && tab!=1 -> {
                                    val song=links[t.key]
                                    if(song==null)review=t else play(displayed.mapNotNull {links[it.key]},song)
                                }
                                t.song -> playRows(displayed,t)
                                else -> {
                                    if (tab != 0) selectTab(0)
                                    loadSearch(t)
                                }
                            }
                        }
                        .padding(11.dp),
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(t, 49.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name, 15)
                        Small(t.subtitle, lines = 1)
                        val text =
                            when (t.state) {
                                "waiting" -> when {paused->"待领取 · 已暂停";!connected->"待领取 · 等待上线";else->"排队中"}
                                "working" -> "已领取 · 飞牛下载中"
                                "failed" -> t.issue
                                "done" -> when {
                                    copies?.preferred(t)?.matched != null -> "已核对同曲 · 可择快播放"
                                    links[t.key]!=null || copies?.preferred(t) != null -> "已关联 · 飞牛播放"
                                    else -> tracking[t.key]?.label ?: ("已写入 · 待核对  "+audioBytes(t.bytes))
                                }
                                "saved" -> when {
                                    copies?.preferred(t)?.matched != null -> "已核对同曲 · 可择快播放"
                                    copies?.preferred(t) != null -> "飞牛播放"
                                    else -> t.length
                                }
                                else -> t.length
                            }
                        if (text.isNotEmpty())
                            Small(text, if (t.state == "failed") Copper else Tide, lines = 1)
                        val quality = t.qualitySummary
                        if (quality.isNotBlank())
                            Small(
                                quality,
                                if (musicQualityDowngraded(t.quality, t.actualQuality)) Copper else Tide,
                                lines = 2,
                            )
                    }
                    if (multi) Checkbox(on, { toggle() })
                    else Tool(Mark.MORE, "曲目操作", Print, Paper) { expanded = t }
                }
            }
            if (tab in 1..3 && (more || page > 0))
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(
                            enabled = page > 0,
                            onClick = {
                                page--
                                selection = emptySet()
                            },
                        ) {
                            Text("上一页")
                        }
                        TextButton(
                            enabled = more,
                            onClick = {
                                page++
                                selection = emptySet()
                            },
                        ) {
                            Text("下一页")
                        }
                    }
                }
        }
        if (selection.isNotEmpty())
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                FilledTonalButton(
                    enabled = !busy,
                    onClick = {
                        adding = ArrayList(selection)
                        shelf = "lists"
                    },
                ) {
                    Text("加入歌单")
                }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                    onClick = {
                        val known = (if (tab == 1) library else detail ?: search).associateBy { it.key }
                        val chosen = selection.mapNotNull { known[it] }
                        if (chosen.size == selection.size) queueSelection = chosen
                        else issue = "列表已变化，请重新选择歌曲"
                    },
                ) {
                    Text("交给飞牛  ·  " + selection.size + " 首")
                }
            }
    }
    if(managing) MusicManagement(doors, { listeningReport = true }) { managing=false }
    queueSelection?.let { chosen ->
        val keys = chosen.filter { it.song && it.source == "netease" }.map { it.key }.distinct()
        val probe: suspend () -> MusicQualitySupport? = {
            if (account != null) account.qualities(keys)
            else if (p != null) MusicApi.qualities(p, keys)
            else null
        }
        CloudQueueDialog(chosen, emptySet(), copies, busy, { queueSelection = null }, probe) { songs, quality ->
            queueSelection = null
            operation("queue", songs.map { it.key }, quality)
        }
    }
    if(cloudPlaylists) key(p) {
        CloudPlaylistEntry(p, { cloudPlaylists=false }, ::play, account, cloudLikes)
    }
    if (shelf == "stream")
        NasListening(close = { shelf="" },trail=trail, pairing = p, play = ::play)
    else if (shelf.isNotEmpty()) {
        fun close() {
            shelf = ""
            adding = emptyList()
        }
        fun findOther(text: String) {
            close()
            selectTab(0)
            kind = 0
            q = text
            source = 0
            loadSearch()
        }
        ModalBottomSheet(
            onDismissRequest = { close() },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Paper,
        ) {
            if (shelf == "nas") NasPanel(api, { close() }) { findOther(it) }
            else
                PlaylistsPanel(
                    api,
                    p,
                    adding,
                    { close() },
                    { notice ->
                        close()
                        selection = emptySet()
                        info = notice
                        scope.launch { state.scrollToItem(0) }
                    },
                    { keys ->
                        close()
                        selectTab(2)
                        operation("queue", keys)
                    },
                        { findOther(it) },
                        play = { songs, track -> play(songs,track) },
                )
        }
    }
    if (nasOpen)
        ModalBottomSheet(onDismissRequest = { nasOpen = false }, containerColor = Panel) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 22.dp, end = 22.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Strong("飞牛接收端", 22)
                if (nas == null) {
                    Text("1. 将配套安装包解压到飞牛，在 Docker 中创建 Compose 项目。")
                    Text("2. 生成一次性配对码，填入 config/pair.txt，启动项目。")
                    Text("3. 绑定成功后清空配对码。文件会存到项目下的 library 目录。")
                    Button(
                        enabled = !busy,
                        onClick = {
                            nasOpen = false
                            execute { code = Station.pair(p, "nas", "飞牛 NAS") }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("生成飞牛配对码")
                    }
                } else {
                    Notice(
                        "上次联系  " +
                            minuteTime(nas.optLong("seen")) +
                            "   ·   " +
                            if (paused) "已暂停" else "允许领取"
                    )
                    Button(
                        onClick = {
                            nasOpen = false
                            operation(if (paused) "resume" else "pause", emptyList())
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (paused) "恢复领取" else "暂停领取")
                    }
                    TextButton(onClick = { confirmUnlink = true }) {
                        Text("解除接收端绑定", color = Copper)
                    }
                }
            }
        }
    if (confirmUnlink && nas != null)
        AlertDialog(
            onDismissRequest = { confirmUnlink = false },
            title = { Strong("解除飞牛绑定？", 19) },
            text = { Text("旧接收端将失去权限。未完成任务会被标记为失败，已保存的文件不受影响。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmUnlink = false
                        nasOpen = false
                        execute {
                            Station.remove(p, nas.getString("id"))
                            revision++
                        }
                    }
                ) {
                    Text("解除绑定", color = Copper)
                }
            },
            dismissButton = { TextButton(onClick = { confirmUnlink = false }) { Text("取消") } },
        )
    code?.let {
        PairCodeView(it, "飞牛一次性配对码", "请将此码填入飞牛项目的 config/pair.txt。成功后可以清空该文件。") {
            code = null
            revision++
        }
    }
    expanded?.let { t ->
        ModalBottomSheet(onDismissRequest = { expanded = null }, containerColor = Panel) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(t, 68.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name, 18, lines = 2)
                        Small(t.subtitle)
                        val quality = t.qualitySummary
                        if (quality.isNotBlank()) Small(quality, Tide, lines = 3)
                    }
                }
                if (t.song) {
                    if (tab == 1 && copies?.match(t) != null) {
                        FilledTonalButton({
                            expanded = null
                            playRows(displayed.ifEmpty { listOf(t) }, t, fromNas = true)
                        }) { Text("从飞牛播放") }
                    }
                    if(t.state=="done"){
                        FilledTonalButton({expanded=null;review=t}){Text("核对飞牛曲库与版本")}
                        Small("原在线版本",Tide)
                    } else if (tab == 1 && t.source == "netease") {
                        FilledTonalButton({ expanded = null; review = t }) { Text("查找飞牛副本") }
                        if (copies?.match(t) != null) Small("原在线版本", Tide)
                    }
                    PlayActions(t, { play(displayed.ifEmpty { listOf(t) },t) }) { expanded=null }
                    TextButton({trackInfo=t;expanded=null}){Text("详情、喜欢与手机歌单")}
                    FilledTonalButton(
                        onClick = {
                            expanded = null
                            adding = listOf(t.key)
                            shelf = "lists"
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("加入歌单")
                    }
                }
                if (t.song && t.state !in setOf("done", "waiting", "working", "failed") && copies?.match(t) == null)
                    Button(
                        onClick = {
                            expanded = null
                            queueSelection = listOf(t)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("交给飞牛下载")
                    }
                if (!t.song)
                    Button(
                        onClick = {
                            expanded = null
                            selectTab(0)
                            loadSearch(t)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("查看曲目")
                    }
                if (t.state == "failed")
                    Button(
                        onClick = {
                            expanded = null
                            one("retry", t)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("重试下载")
                    }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            expanded = null
                            one(if (tab == 1) "forget" else "save", t)
                        }
                    ) {
                        Text(if (tab == 1) "取消收藏" else "收藏")
                    }
                    if (t.state in setOf("failed", "waiting"))
                        TextButton(
                            onClick = {
                                expanded = null
                                one("cancel", t)
                            }
                        ) {
                            Text("撤销任务")
                        }
                    else if (t.song)
                        TextButton(
                            onClick = {
                                expanded = null
                                selectTab(0)
                                kind = 0
                                q = t.name
                                source = 0
                                loadSearch()
                            }
                        ) {
                            Text("换源搜索")
                        }
                }
            }
        }
    }
    if(retry.isNotEmpty())AlertDialog(onDismissRequest={retry=emptyList()},
        title={Text("重试 "+retry.size+" 个失败任务？")},
        text={Text("只重试这一页仍在失败状态的任务。飞牛未上线时由服务器保留。")},
        confirmButton={TextButton({operation("retry",retry);retry=emptyList()},enabled=!busy){Text("重新排队")}},
        dismissButton={TextButton({retry=emptyList()}){Text("取消")}})
    review?.let {t->
        key(nasVersion, accountRevision) {
            val linked = if (tab == 3) links[t.key] else copies?.verified(t)
            DownloadReviewSheet(t, linked, { review = null }, { value ->
                if (tab == 3) links = if (value == null) links - t.key else links + (t.key to value)
            }) { s -> review = null; play(listOf(s), s) }
        }
    }
    if(newList)SaveMix(emptyList(),{newList=false}){newList=false;editing=it}
    imported?.let { uri->MixImportPanel(uri,{imported=null}){editing=it} }
    editing?.let { mix->LocalMixEditor(mix,{editing=null},::play) }
    if(files)MusicFolders {files=false}
    mine?.let {category->ListeningShelf(category,{mine=null},::play,pairing=p)}
    if(phoneMixes)PhoneMixes({phoneMixes=false},::play)
    if(savedFinder) SavedFinder({ savedFinder=false }, ::play, pairing = p) { savedFinder=false; mine=MusicView.FAVORITES }
    if(listeningReport) ListeningReportSheet { listeningReport=false }
    trackInfo?.let {t->TrackSheet(t,{trackInfo=null},artistPlay=::play,pairing=p){play(listOf(t),t)}}
    if(finder)MusicFinder(p,{finder=false},play=::play)
    if (parentWindow==null && fullPlayer && active) PlayerRoom(p,window.page,window::close)
}
