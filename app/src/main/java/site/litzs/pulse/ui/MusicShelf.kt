package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun MusicShelfLinks(open: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        listOf(false, true).forEach { nas ->
            Row(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(19.dp))
                    .background(Panel)
                    .clickable { open(nas) }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Badge(
                    if (nas) Mark.SERVER else Mark.LIBRARY,
                    if (nas) Tide else Plum,
                    if (nas) SoftSea else SoftPlum,
                    34.dp,
                )
                Strong(if (nas) "飞牛曲库" else "服务器歌单", 15, modifier = Modifier.weight(1f))
                Glyph(Mark.NEXT, Quiet, 13.dp)
            }
        }
    }
}

@Composable
private fun PanelHeading(name: String, busy: Boolean, back: () -> Unit, refresh: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Tool(Mark.BACK, "返回", Print, Panel, back)
        Strong(name, 21, modifier = Modifier.weight(1f))
        if (busy) CircularProgressIndicator(Modifier.size(23.dp), strokeWidth = 2.dp)
        else Tool(Mark.REFRESH, "重新读取", Print, Panel, refresh)
    }
}

@Composable
internal fun PageTurns(page: Int, more: Boolean, busy: Boolean, go: (Int) -> Unit) {
    if (page == 0 && !more) return
    Row(
        Modifier.fillMaxWidth().padding(bottom = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(enabled = page > 0 && !busy, onClick = { go(page - 1) }) { Text("上一页") }
        Small("第 " + (page + 1) + " 页")
        TextButton(enabled = more && !busy, onClick = { go(page + 1) }) { Text("下一页") }
    }
}

@Composable
internal fun NasPanel(api: ShelfRequest, back: () -> Unit, search: (String) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val scroll = rememberLazyListState()
    var value by remember { mutableStateOf<NasInventory?>(null) }
    var order by rememberSaveable { mutableIntStateOf(0) }
    var draft by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var action by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf<NasSong?>(null) }
    val v = value
    suspend fun fetch(op: String = "list", to: Int = page, sort: Int = order, q: String = filter) {
        if (busy) return
        busy = true
        try {
            val next = api.nas(op, q, sort, to)
            issue = ""
            value = next
            order = sort
            filter = q
            page = to
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = connectionMessage(e)
        } finally {
            busy = false
        }
    }
    fun load(op: String = "list", to: Int = page, sort: Int = order, q: String = filter) {
        focus.clearFocus()
        scope.launch {
            fetch(op, to, sort, q)
            scroll.scrollToItem(0)
        }
    }
    LaunchedEffect(api, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            fetch()
            while (isActive) {
                delay(if (value?.running == true) 7000L else 30000L)
                if (value?.running == true || value?.let { it.paired && !it.capable } == true)
                    fetch()
            }
        }
    }
    Column(
        Modifier.fillMaxWidth().fillMaxHeight(.92f).imePadding().padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PanelHeading("飞牛曲库", busy, back, { load() })
        LazyColumn(
            state = scroll,
            contentPadding = PaddingValues(bottom = 27.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (issue.isNotBlank()) item { Notice(issue, true) }
            if (v == null && issue.isNotBlank())
                item {
                    PanelBox {
                        Strong("暂时无法读取服务器的曲库索引", 17, lines = 2)
                        Spacer(Modifier.height(7.dp))
                        Small("请检查手机网络后重试。飞牛上的文件不会因为手机断连而被移除。", lines = 4)
                        TextButton(onClick = { load() }, enabled = !busy) { Text("重新连接") }
                    }
                }
            if (v != null) {
                item {
                    PanelBox(color = Navy) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Glyph(Mark.SERVER, Foam, 18.dp)
                            Caption(
                                if (v.paired && v.seen > 0) "飞牛上次连接  " + conciseTime(v.seen)
                                else "飞牛 NAS",
                                Cloud,
                            )
                        }
                        Spacer(Modifier.height(9.dp))
                        Strong(
                            if (v.updated > 0) v.total.toString() + " 首  ·  " + volume(v.size)
                            else "本地音乐目录",
                            25,
                            Color.White,
                        )
                        if (v.updated > 0) Small("上次扫描  " + conciseTime(v.updated), Foam)
                        if (v.message.isNotEmpty()) {
                            Spacer(Modifier.height(5.dp))
                            Small(v.message, Color.White, lines = 5)
                        }
                        if (v.running) {
                            Spacer(Modifier.height(15.dp))
                            LinearProgressIndicator(
                                Modifier.fillMaxWidth(),
                                color = Foam,
                                trackColor = Quiet,
                            )
                        }
                        if (v.paired && (v.capable || v.updated > 0 || v.running)) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (v.running)
                                    TextButton(onClick = { load("cancel", 0) }, enabled = !busy) {
                                        Text("取消本次扫描", color = Apricot)
                                    }
                                else {
                                    if (v.capable)
                                        FilledTonalButton(
                                            onClick = { action = "scan" },
                                            enabled = !busy,
                                        ) {
                                            Text(if (v.updated > 0) "重新扫描" else "扫描曲库")
                                        }
                                    if (v.updated > 0)
                                        TextButton(
                                            onClick = { action = "clear" },
                                            enabled = !busy,
                                        ) {
                                            Text("清除索引", color = Apricot)
                                        }
                                }
                            }
                        }
                    }
                }
                if (v.total > 0) {
                    item {
                        OutlinedTextField(
                            draft,
                            { draft = it.take(80) },
                            singleLine = true,
                            shape = RoundedCornerShape(19.dp),
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("歌名、歌手、专辑或格式") },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions =
                                KeyboardActions(onSearch = { load(to = 0, q = draft.trim()) }),
                            trailingIcon = {
                                Tool(Mark.SEARCH, "搜索曲库", Color.White, Navy) {
                                    load(to = 0, q = draft.trim())
                                }
                            },
                        )
                    }
                    item {
                        Options(listOf("歌名", "歌手", "专辑", "大小"), order) {
                            if (!busy) load(to = 0, sort = it)
                        }
                    }
                    item {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Small(
                                if (filter.isEmpty()) "共 " + v.total + " 首"
                                else "匹配 " + v.matches + " 首",
                                modifier = Modifier.weight(1f),
                            )
                            if (filter.isNotEmpty())
                                TextButton(
                                    onClick = {
                                        draft = ""
                                        load(to = 0, q = "")
                                    }
                                ) {
                                    Text("显示全部")
                                }
                        }
                    }
                    items(v.songs, key = { it.number }) { t ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Panel)
                                .clickable { pick = t }
                                .padding(13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(11.dp),
                        ) {
                            Vinyl(Modifier.size(42.dp), if (t.number % 2 == 0) Foam else Apricot)
                            Column(Modifier.weight(1f)) {
                                Strong(t.name, 15, lines = 2)
                                if (t.description.isNotEmpty()) Small(t.description, lines = 1)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Caption(t.format.uppercase(), Tide)
                                Small(volume(t.bytes))
                            }
                        }
                    }
                    item { PageTurns(page, v.more, busy) { load(to = it) } }
                }
                item { Small("这里只展示文件资料。点一首歌可到各平台查找对应版本。音频保留在飞牛。", lines = 4) }
            }
        }
    }
    if (action.isNotEmpty()) {
        val scan = action == "scan"
        AlertDialog(
            onDismissRequest = { action = "" },
            title = { Strong(if (scan) "扫描挂载的音乐目录？" else "清除服务器的曲库索引？", 19) },
            text = {
                Text(
                    if (scan)
                        "飞牛只读扫描下载目录与手动挂载的已有音乐目录，最多 20,000 首。歌名、歌手、专辑、格式和大小会保存在服务器。若缺失标签，会用文件名识别。音频和目录路径留在飞牛。这次扫描不会自动重复。"
                    else "服务器保存的曲目信息将被清除。飞牛文件、下载回执和歌单会保留。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val op = action
                        action = ""
                        draft = ""
                        load(op, 0, q = "")
                    }
                ) {
                    Text(if (scan) "同意并扫描一次" else "清除索引", color = if (scan) Tide else Copper)
                }
            },
            dismissButton = { TextButton(onClick = { action = "" }) { Text("取消") } },
        )
    }
    pick?.let { t ->
        AlertDialog(
            onDismissRequest = { pick = null },
            title = { Strong(t.name, 19, lines = 3) },
            text = {
                Column {
                    Text(t.description)
                    Small(t.format.uppercase() + "  ·  " + volume(t.bytes))
                    Spacer(Modifier.height(13.dp))
                    Small("点「查找其他版本」会把歌名和歌手用于在线音乐搜索。", lines = 4)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pick = null
                        search(t.keyword)
                    }
                ) {
                    Text("查找其他版本")
                }
            },
            dismissButton = { TextButton(onClick = { pick = null }) { Text("返回") } },
        )
    }
}

@Composable
internal fun PlaylistsPanel(
    api: ShelfRequest,
    p: Pairing?,
    picks: List<String>,
    back: () -> Unit,
    saved: (String) -> Unit,
    queue: (List<String>) -> Unit,
    search: (String) -> Unit,
    play: ((List<Track>,Track?)->Unit)? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var ordering by remember {mutableStateOf<List<Track>?>(null)}
    var copyMix by remember {mutableStateOf<List<Track>?>(null)}
    copyMix?.let {songs->SaveMix(songs,{copyMix=null})}
    fun start(songs:List<Track>,track:Track?) {
        if(play!=null) play(songs,track) else LitzPlayer.play(context,songs,track)
    }
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    var current by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var response by remember { mutableStateOf<SongGroups?>(null) }
    var issue by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    var open by remember { mutableStateOf("") }
    val selected = response?.current
    val adding = picks.isNotEmpty()
    fun load(
        op: String = "list",
        id: String = current,
        to: Int = page,
        keys: List<String> = emptyList(),
        title: String = "",
    ) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val base=selected?.takeIf {it.id==id && op!="list"}?.revision.orEmpty()
                val out = api.lists(op, id, title, to, keys,base)
                issue = ""
                open = ""
                if (adding && op in setOf("create", "add")) {
                    saved(
                        if (out.added > 0) "已加入 " + out.current?.title + "  ·  " + out.added + " 首"
                        else "这些歌曲已在歌单里"
                    )
                    return@launch
                }
                if (to != page || out.selected != current || op == "first") scroll.scrollToItem(0)
                page = to
                current = out.selected
                response = out
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = connectionMessage(e)
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(api) { load() }
    fun close() {
        if (current.isEmpty()) back() else if (!busy) load(id = "", to = 0)
    }
    val playlistReturn = rememberLocalReturn(current.isNotEmpty(), current, ::close)
    if(selected!=null)ordering?.let {songs->
        ServerMixOrder(api,selected,songs,{ordering=null}){result->
            ordering=null;issue="";response=result;page=0;open=""
            scope.launch {scroll.scrollToItem(0)}
        }
    }
    Column(
        Modifier.fillMaxWidth().fillMaxHeight(.92f).localReturn(playlistReturn).imePadding().padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        PanelHeading(
            if (adding) "加入歌单  ·  " + picks.size + " 首" else selected?.title ?: "我的歌单",
            busy,
            { close() },
            { load() },
        )
        if (issue.isNotEmpty()) Notice(issue, true)
        LazyColumn(
            state = scroll,
            contentPadding = PaddingValues(bottom = 27.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (selected == null) {
                item {
                    PanelBox(
                        color = SoftPlum,
                        pad = 14,
                        click = {
                            draft = ""
                            editing = "create"
                        },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Badge(Mark.ADD, Plum, Color.White)
                            Column(Modifier.weight(1f)) {
                                Strong("新建歌单")
                                Small(if (adding) "新建后放入已选曲目" else "将不同平台的作品放到一起", lines = 3)
                            }
                            Glyph(Mark.NEXT, Plum, 14.dp)
                        }
                    }
                }
                items(response?.lists.orEmpty(), key = { it.id }) { g ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Panel)
                            .clickable(enabled = !busy) {
                                if (adding) load("add", g.id, 0, picks) else load(id = g.id, to = 0)
                            }
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                    ) {
                        Vinyl(
                            Modifier.size(43.dp),
                            if (g.id.first().code % 2 == 0) Lilac else Apricot,
                        )
                        Column(Modifier.weight(1f)) {
                            Strong(g.title, 16, lines = 2)
                            Small(g.count.toString() + " 首")
                        }
                        Glyph(if (adding) Mark.ADD else Mark.NEXT, Lime, 16.dp)
                    }
                }
                if (!adding) item { Small("在发现或收藏中打开曲目，点「加入歌单」。也可以批量选择后一起添加。歌单保存在服务器。", lines = 4) }
            } else {
                val tracks = response?.tracks.orEmpty()
                item {
                    PanelBox(color = Navy, pad = 15) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Vinyl(Modifier.size(57.dp), Lilac)
                            Column(Modifier.weight(1f)) {
                                Strong(selected.count.toString() + " 首", 21, Color.White)
                                Small("服务器歌单  ·  第 " + (page + 1) + " 页", Cloud)
                            }
                            TextButton(
                                onClick = {
                                    draft = selected.title
                                    editing = "rename"
                                }
                            ) {
                                Text("改名", color = Foam)
                            }
                            TextButton(onClick = { editing = "delete" }) {
                                Text("删除", color = Apricot)
                            }
                        }
                        if(tracks.isNotEmpty() && selected.revision.isNotBlank()) {
                            TextButton(onClick={
                                busy=true
                                scope.launch {
                                    try {ordering=api.wholePlaylist(selected,response,page)}
                                    catch(e:CancellationException){throw e}
                                    catch(_:Exception){issue="歌单有变化，请重新读取后再整理"}
                                    finally {busy=false}
                                }
                            },enabled=!busy){Text("拖动排序与批量管理",color=Foam)}
                        } else if(tracks.isNotEmpty())Small("升级服务器后可批量排序与移除",Cloud)
                        if (tracks.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(enabled=!busy,onClick = {
                                    busy=true
                                    scope.launch {
                                        try {
                                            val songs=api.wholePlaylist(selected,response,page)
                                            start(songs,null)
                                        } catch(e: CancellationException) { throw e }
                                          catch(_: Exception) { issue="未能读完整张歌单，请刷新重试" }
                                        finally { busy=false }
                                    }
                                }) { Text("播放全部") }
                                    IconButton({
                                        busy=true
                                        scope.launch {
                                            try {copyMix=api.wholePlaylist(selected,response,page)}
                                            catch(e:CancellationException){throw e}
                                            catch(_:Exception){issue="歌单有变化，请刷新后再复制"}
                                            finally {busy=false}
                                        }
                                    },enabled=!busy) { Glyph(Mark.COPY,Foam,20.dp,"复制到手机歌单") }
                                FilledTonalButton(
                                    onClick = { editing = "send" },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(if (selected.count > tracks.size) "本页交给飞牛" else "整张歌单交给飞牛")
                                }
                            }
                        }
                    }
                }
                if (tracks.isEmpty()) item { Small("歌单还是空的。在曲目菜单里选择「加入歌单」。", lines = 3) }
                items(tracks, key = { it.key }) { t ->
                    PanelBox(color = Panel, pad = 13) {
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                open = if (open == t.key) "" else t.key
                            },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Cover(t, 44.dp)
                            Column(Modifier.weight(1f)) {
                                Strong(t.name, 15, lines = 2)
                                Small(t.subtitle, lines = 1)
                            }
                            Glyph(if (open == t.key) Mark.DOWN else Mark.MORE, Quiet, 18.dp)
                        }
                        if (open == t.key) {
                            Spacer(Modifier.height(12.dp))
                            PlayActions(t,{ start(tracks,t) }) { open="" }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                TextButton(onClick = { queue(listOf(t.key)) }) { Text("下载") }
                                TextButton(onClick = { search(t.name) }) { Text("换源") }
                                TextButton(
                                    enabled = !busy,
                                    onClick = { load("first", to = 0, keys = listOf(t.key)) },
                                ) {
                                    Text("置顶")
                                }
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        load(
                                            "drop",
                                            to =
                                                if (tracks.size == 1) (page - 1).coerceAtLeast(0)
                                                else page,
                                            keys = listOf(t.key),
                                        )
                                    },
                                ) {
                                    Text("移除", color = Copper)
                                }
                            }
                        }
                    }
                }
                item { PageTurns(page, response?.more == true, busy) { load(to = it) } }
            }
        }
    }
    if (editing.isNotEmpty()) {
        val name = editing in setOf("rename", "create")
        val remove = editing == "delete"
        val action = editing
        AlertDialog(
            onDismissRequest = { editing = "" },
            title = {
                Strong(
                    when (action) {
                        "create" -> "新建歌单"
                        "rename" -> "修改歌单名称"
                        "delete" -> "删除这张歌单？"
                        else -> "交给飞牛下载？"
                    },
                    19,
                )
            },
            text = {
                if (name)
                    OutlinedTextField(
                        draft,
                        { draft = it.take(36) },
                        label = { Text("歌单名称") },
                        singleLine = true,
                    )
                else
                    Text(
                        if (remove) "只移除这张歌单，收藏、下载队列和飞牛文件都会保留。"
                        else "本次最多添加 " + response?.tracks?.size + " 首，已在队列或入库记录中的歌会跳过。请仅下载有权保存的作品。"
                    )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && (!name || draft.isNotBlank()),
                    onClick = {
                        editing = ""
                        if (action == "send") queue(response?.tracks.orEmpty().map { it.key })
                        else
                            load(
                                action,
                                to = if (remove) 0 else page,
                                keys = if (adding) picks else emptyList(),
                                title = draft.trim(),
                            )
                    },
                ) {
                    Text(
                        if (remove) "删除" else if (name) "保存" else "加入队列",
                        color = if (remove) Copper else Tide,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { editing = "" }) { Text("取消") } },
        )
    }
}
