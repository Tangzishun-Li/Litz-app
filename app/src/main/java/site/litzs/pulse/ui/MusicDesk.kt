package site.litzs.pulse.ui

import android.media.*
import androidx.activity.compose.BackHandler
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
internal fun Cover(t: Track, size: Dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * .2f)).background(SoftOrange),
        contentAlignment = Alignment.Center,
    ) {
        Vinyl(Modifier.size(size * .84f))
        if (t.cover.isNotBlank())
            AsyncImage(t.cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicDesk(settings: SettingsState, active: Boolean) {
    val c = LocalContext.current
    val p = settings.pairing
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("发现", "收藏", "任务", "已入库")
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
    val nas = queue.optJSONObject("nas")
    val paused = queue.optBoolean("paused")
    val counts = queue.optJSONObject("counts")
    val status = rememberHighlight(Part.MUSIC)
    val displayed =
        if (tab == 0) detail ?: search
        else
            library.filter {
                (it.name + " " + it.artist + " " + it.album).contains(filter.trim(), true)
            }
    val state = rememberLazyListState()
    var revision by remember { mutableIntStateOf(0) }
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
        tab = i
        page = 0
        selection = emptySet()
        filter = ""
        issue = ""
        info = ""
        detail = null
        collection = ""
        scope.launch { state.scrollToItem(0) }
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
                state.scrollToItem(0)
            }
        }
    }
    fun operation(op: String, keys: List<String>) {
        execute {
            val number = MusicApi.control(p, op, keys)
            info =
                when (op) {
                    "queue" ->
                        if (number == 0) "已在任务或入库记录中"
                        else "已添加 " + number + " 首，" + if (nas == null) "请连接飞牛" else "等待飞牛接收"
                    "pause" -> "已暂停领取，正在下载的任务允许完成"
                    "resume" -> "已恢复任务领取"
                    "save" -> "已收藏"
                    "forget" -> "已取消收藏"
                    "cancel" -> "已撤销任务"
                    else -> "已重新排队"
                }
            selection = emptySet()
            revision++
        }
    }
    fun one(op: String, t: Track) = operation(op, listOf(t.key))
    LaunchedEffect(tab, page, active, p, revision, owner, nasOpen) {
        library = if (tab == 2 && page == 0) Track.parse(queue) else emptyList()
        more = false
        if (active && p != null)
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
                        if (tab != 0) {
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
    BackHandler(enabled = detail != null && active) {
        detail = null
        selection = emptySet()
        collection = ""
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f),
            state = state,
            contentPadding = screenPadding,
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            item {
                Heading("音乐库", "服务器选曲  ·  飞牛入库") {
                    Tool(Mark.SERVER, "连接飞牛", Color.White, Navy) { nasOpen = true }
                }
            }
            item {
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
                    Column(Modifier.padding(horizontal = 19.dp, vertical = 15.dp)) {
                        Caption(if (nas == null) "飞牛 NAS" else nas.optString("name"), Copper)
                        Strong(
                            if (nas == null) "连接接收端"
                            else if (issue.startsWith("队列状态")) "上次记录"
                            else if (paused) "已暂停领取" else status.note.ifBlank { "查看接收端" },
                            21,
                            Print,
                            Modifier.fillMaxWidth(.72f),
                        )
                        Small(
                            "入库 " +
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
            item {
                MusicShelfLinks { nasTab ->
                    if (!busy) {
                        adding = emptyList()
                        shelf = if (nasTab) "nas" else "lists"
                    }
                }
            }
            item { Options(tabs, tab) { if (!busy) selectTab(it) } }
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
                            placeholder = { Text("搜索歌手或作品") },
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
            } else
                item {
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
            if (displayed.isEmpty() && !busy)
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
                                0 -> "点击曲目可试听、查看歌词、收藏或交给飞牛。来源可用性和试听范围取决于平台。请仅下载有权保存的作品。"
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
                                t.song -> expanded = t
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
                                "waiting" -> "待领取"
                                "working" -> "飞牛下载中"
                                "failed" -> t.issue
                                "done" -> "已入库  ·  %.1f MB".format(t.bytes / 1048576.0)
                                else -> t.length
                            }
                        if (text.isNotEmpty())
                            Small(text, if (t.state == "failed") Copper else Tide, lines = 1)
                    }
                    if (multi) Checkbox(on, { toggle() })
                    else Tool(Mark.MORE, "曲目操作", Print, Paper) { expanded = t }
                }
            }
            if (tab != 0 && (more || page > 0))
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
                    onClick = { operation("queue", selection.toList()) },
                ) {
                    Text("交给飞牛  ·  " + selection.size + " 首")
                }
            }
    }
    if (shelf.isNotEmpty()) {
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
                    }
                }
                if (t.song) {
                    key(t.key) { PlayerPanel(t, p) }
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
                if (t.song && t.state !in setOf("done", "waiting", "working", "failed"))
                    Button(
                        onClick = {
                            expanded = null
                            one("queue", t)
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
}

@Composable
internal fun PlayerPanel(t: Track, p: Pairing?) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val manager = remember { context.getSystemService(AudioManager::class.java) }
    var desired by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableIntStateOf(0) }
    var duration by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var lrc by remember { mutableStateOf<String?>(null) }
    var words by remember { mutableStateOf(false) }
    val player = remember(t.key) { MediaPlayer() }
    val meter = remember(t.key) {
        ListeningMeter { elapsed -> ActivityTime.heard(context.applicationContext,elapsed) }
    }
    val audioStyle = remember {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }
    val request = remember(t.key) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(audioStyle)
            .setOnAudioFocusChangeListener {
                if (it < 0 && playing) {
                    runCatching { player.pause() }
                    playing = false
                }
            }
            .build()
    }
    fun pause() {
        if (playing) runCatching { player.pause() }
        playing = false
        manager.abandonAudioFocusRequest(request)
    }
    fun start() {
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            player.start()
            playing = true
        } else error = "当前无法获得音频焦点"
    }
    DisposableEffect(t.key, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) pause()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            pause()
            player.release()
        }
    }
    LaunchedEffect(desired) {
        if (!desired) return@LaunchedEffect
        try {
            val file = MusicApi.preview(context, t)
            try {
                player.reset()
                player.setAudioAttributes(audioStyle)
                player.setOnPreparedListener {
                    duration = it.duration.coerceAtLeast(1)
                    ready = true
                    start()
                }
                player.setOnCompletionListener {
                    playing = false
                    position = duration
                    manager.abandonAudioFocusRequest(request)
                }
                player.setOnErrorListener { _, _, _ ->
                    error = "音频无法播放"
                    playing = false
                    ready = false
                    desired = false
                    true
                }
                player.setDataSource(file.absolutePath)
                player.prepareAsync()
            } finally {
                file.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = connectionMessage(e)
            desired = false
        }
    }
    LaunchedEffect(playing,player) {
        try {
            while (playing) {
                position = player.currentPosition
                meter.tick(android.os.SystemClock.elapsedRealtime(),position,player.isPlaying)
                delay(400)
            }
        } finally { meter.stop() }
    }
    LaunchedEffect(words) {
        if (words && lrc == null)
            try {
                lrc =
                    Station.call(p, "/music/lyric/" + t.key).optString("lyric").trim().ifBlank {
                        "暂无歌词"
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                lrc = "暂无歌词"
            }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Tool(if (playing) Mark.PAUSE else Mark.PLAY, "试听", Color.White, Navy) {
            error = ""
            if (!desired) desired = true
            else if (ready) {
                if (playing) pause() else start()
            }
        }
        if (ready) {
            Slider(
                position.toFloat().coerceIn(0f, duration.toFloat()),
                {
                    position = it.toInt()
                    meter.stop()
                    player.seekTo(position)
                },
                Modifier.weight(1f),
                valueRange = 0f..duration.toFloat(),
            )
            Small("%d:%02d".format(position / 60000, position / 1000 % 60))
        } else Small(if (desired) "正在准备试听…" else "试听  " + t.length, modifier = Modifier.weight(1f))
        TextButton(onClick = { words = !words }) { Text(if (words) "收起" else "歌词") }
    }
    if (error.isNotEmpty()) Small(error, Copper)
    if (words)
        TimedLyrics(lrc, position, ready) { time ->
            position = time.coerceIn(0, duration)
            player.seekTo(position)
        }
}

@Composable
internal fun TimedLyrics(raw: String?, position: Int, ready: Boolean, seek: (Int) -> Unit) {
    val lines = remember(raw) { LyricTimeline.parse(raw.orEmpty()) }
    val active = if (ready) LyricTimeline.index(lines, position) else -1
    val state = rememberLazyListState()
    LaunchedEffect(active) {
        if (active >= 0) state.animateScrollToItem((active - 1).coerceAtLeast(0))
    }
    Box(
        Modifier.fillMaxWidth()
            .heightIn(max = 230.dp)
            .background(Paper, RoundedCornerShape(16.dp))
            .padding(13.dp)
    ) {
        if (lines.isEmpty())
            Text(
                raw ?: "读取歌词中…",
                Modifier.verticalScroll(rememberScrollState()),
                color = Print,
                fontSize = 14.sp,
                lineHeight = 24.sp,
            )
        else
            LazyColumn(
                state = state,
                modifier = Modifier.fillMaxWidth().heightIn(max = 198.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                itemsIndexed(lines) { index, line ->
                    val current = index == active
                    Text(
                        line.text,
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (current) SoftSea else Color.Transparent)
                            .clickable(enabled = ready) { seek(line.at) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        color = if (current) Tide else Print,
                        fontSize = if (current) 16.sp else 14.sp,
                        lineHeight = 23.sp,
                    )
                }
            }
    }
}
