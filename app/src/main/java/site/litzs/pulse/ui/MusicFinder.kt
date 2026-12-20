package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

private class SearchFrame(val page:MusicPage,val state:LazyListState=LazyListState())

@Composable
internal fun MusicFinder(pairing:Pairing?,close:()->Unit,version:Track?=null,
                         initial:Pair<MusicScope,MusicPage>?=null,cloudPlaylists:Boolean=false,
                         play:(List<Track>,Track?)->Unit) {
    val profiles by NasAccess.changes.collectAsStateWithLifecycle()
    key(pairing, profiles) {
        FinderPage(pairing, close, version, initial, cloudPlaylists, profiles, play)
    }
}

@Composable
private fun FinderPage(pairing: Pairing?, close: () -> Unit, version: Track?,
                       initial: Pair<MusicScope, MusicPage>?, cloudPlaylists: Boolean, profiles: Long,
                       play: PlaySelection) {
    val c=LocalContext.current
    val focus=LocalFocusManager.current
    val scope=rememberCoroutineScope()
    val finder=remember(pairing) {SongSearch(c){q,key->MusicApi.search(pairing,q.term,q.provider,q.kind.api,key)}}
    val pages=remember {mutableStateMapOf<MusicScope,List<SearchFrame>>().apply {
        initial?.let {put(it.first,listOf(SearchFrame(it.second)))}
    }}
    var zone by remember {mutableStateOf(initial?.first ?: if (cloudPlaylists && pairing != null) MusicScope.ONLINE else MusicScope.PHONE)}
    val zones=MusicScope.entries.filter {it!=MusicScope.ONLINE || pairing!=null}
    var term by remember {mutableStateOf(version?.name.orEmpty().take(72))}
    var type by remember {mutableStateOf(if (cloudPlaylists) SongKind.MIX else SongKind.TRACK)}
    var source by remember {mutableIntStateOf(if (cloudPlaylists) Track.origins.keys.indexOf("netease").coerceAtLeast(0) else 0)}
    var filter by remember {mutableStateOf<SongKind?>(null)}
    var busy by remember {mutableStateOf(false)}
    var issue by remember {mutableStateOf("")}
    var providers by remember { mutableStateOf(false) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    fun dismiss() {
        searchJob?.cancel()
        close()
    }
    var detail by remember {mutableStateOf<Track?>(null)}
    var candidate by remember {mutableStateOf<Track?>(null)}
    var save by remember {mutableStateOf(false)}
    var setup by remember {mutableStateOf(false)}
    val stack=pages[zone].orEmpty()
    val frame=stack.lastOrNull()
    val page=frame?.page
    val nested=stack.size>1 || initial!=null
    val current=remember {LitzPlayer.state.value.currentId}
    val rows=page?.songs.orEmpty()
    val groups=page?.groups.orEmpty()
    val categories=remember(groups){groups.groupBy {it.kind}}
    val title=when {
        version != null -> "切换音源"
        cloudPlaylists && zone == MusicScope.ONLINE && type == SongKind.MIX &&
            Track.origins.keys.elementAt(source) == "netease" -> "搜索网易云歌单"
        else -> "搜索音乐"
    }
    val songs = remember(rows, version) {
        if (version == null) rows
        else musicVersionOrder(version, rows).filterNot { it.key == version.key }
    }
    val hasNas by produceState<Boolean?>(null, profiles, version != null) {
        if (version != null) value = withContext(Dispatchers.IO) {
            runCatching { NasAccess.read(c) != null }.getOrDefault(false)
        }
    }
    fun task(run:suspend ()->Unit) {
        if(busy)return
        focus.clearFocus()
        issue="";busy=true
        searchJob=scope.launch {
            try{run()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){issue=when(e){
                is NasError->e.hint
                is MixConflict->e.message.orEmpty()
                else->when(zone) {
                    MusicScope.NAS->"飞牛暂时不可达，可检查直连或中转设置"
                    MusicScope.ONLINE->connectionMessage(e)
                    MusicScope.PHONE->"读取手机曲库时遇到问题，请重新授权或刷新索引"
                }
            }}
            finally{busy=false}
        }
    }
    fun submit() {
        if(zone!=MusicScope.PHONE && term.isBlank()){issue="请先填写关键词";return}
        val query=SongQuery(term.trim(),zone,type,Track.origins.keys.elementAt(source))
        task {
            val result=finder.submit(query)
            currentCoroutineContext().ensureActive()
            if (NasAccess.changes.value != profiles) return@task
            pages[zone]=listOf(SearchFrame(result))
            filter=if(zone==MusicScope.ONLINE && type==SongKind.ARTIST && result.groups.any {it.kind==type})type else null
        }
    }
    fun up() {
        if(stack.size>1 && !busy) {pages[zone]=stack.dropLast(1);issue="";filter=null}
        else dismiss()
    }
    fun open(group:MusicGroup) {
        task {
            val result=withContext(Dispatchers.IO){group.open()}
            if (NasAccess.changes.value != profiles) return@task
            pages[zone]=stack+SearchFrame(result)
            filter=null
        }
    }
    fun switch(t: Track, keep: Boolean) {
        val now = LitzPlayer.state.value
        candidate = null
        val option = now.switchOption(current, version, t)
        when {
            option == SwitchOption.EXPIRED || profiles != NasAccess.changes.value || !Part.MUSIC.enabled(c) ->
                issue = "播放项或曲库已改变，请重新选择"
            keep && option != SwitchOption.CONTINUE ->
                issue = "当前进度已超出可接续范围，请重新核对版本"
            else -> {
                LitzPlayer.replaceTrack(c, t, if (keep) now.position else 0L)
                dismiss()
            }
        }
    }
    LaunchedEffect(Unit){if(version!=null)submit()}
    LibrarySheet(if(nested)page?.heading?:title else title,::up,
        if(version!=null) "只替换当前一项，歌单保持不变"
        else if(nested)zone.label+"  ·  点击返回上一层" else "仅在点搜索后向选定的服务发送关键词") {
        if(nested) {
            TextButton(::up,enabled=!busy){Glyph(Mark.BACK,Tide,18.dp);Text("返回 "+(stack.getOrNull(stack.size-2)?.page?.heading?.take(14)?:"搜索结果"))}
        } else {
            Options(zones.map {it.label},zone.ordinal){i->
                if(!busy){zone=zones[i];issue="";filter=null}
            }
            OutlinedTextField(term,{
                if (!busy && it != term) {
                    term=it.take(72)
                    pages.clear()
                    filter=null
                    issue=""
                }
            },Modifier.fillMaxWidth().testTag("music-finder-query"),
                singleLine=true,readOnly=busy,shape=Corners,placeholder={Text("歌名、歌手、专辑或歌单")},
                trailingIcon={Tool(Mark.SEARCH,if (zone==MusicScope.ONLINE) "在线搜索" else "在"+zone.label+"搜索",Color.White,Navy,::submit)},
                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),keyboardActions=KeyboardActions(onSearch={submit()}))
            if(zone==MusicScope.ONLINE) {
                if(version==null)Options(SongKind.entries.map {it.label},type.ordinal){ index ->
                    if(!busy && type != SongKind.entries[index]) {
                        type=SongKind.entries[index]
                        pages.remove(MusicScope.ONLINE)
                        filter=null
                    }
                }
                Box {
                    TextButton({providers=true}, enabled=!busy) {
                        Text("平台  ·  " + Track.origins.values.elementAt(source))
                        Glyph(Mark.DOWN,Tide,16.dp,"切换在线平台",Modifier.padding(start=8.dp))
                    }
                    DropdownMenu(providers, {providers=false}) {
                        Track.origins.values.forEachIndexed { index, label ->
                            DropdownMenuItem({Text(label)}, {
                                providers=false
                                if (source != index) {
                                    source=index
                                    pages.remove(MusicScope.ONLINE)
                                    filter=null
                                    issue=""
                                }
                            }, trailingIcon={if(source==index)Glyph(Mark.DONE,Tide,18.dp,"已选平台")})
                        }
                    }
                }
                if(type==SongKind.ARTIST)Small("在线歌手按本次歌曲结果和平台归类。选择平台后请点搜索。",lines=2)
            }else if(zone==MusicScope.NAS) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Small(if (hasNas == false) "尚未连接飞牛" else "使用当前飞牛连接",modifier=Modifier.weight(1f))
                    TextButton({setup=true},enabled=!busy){Text("连接设置")}
                }
            }
        }
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(issue.isNotBlank())Notice(issue,true)
        if(frame==null || page==null){
            if (!busy && issue.isBlank() && version != null) {
                val destination = if (zone==MusicScope.ONLINE) Track.origins.values.elementAt(source) else zone.label
                if (zone != MusicScope.NAS || hasNas == true) {
                    Button(::submit, Modifier.fillMaxWidth().padding(vertical=12.dp),
                        enabled=term.isNotBlank() || zone==MusicScope.PHONE) { Text("在" + destination + "查找版本") }
                    if (zone!=MusicScope.PHONE) Small("确认搜索后才会向所选来源发送关键词。")
                }
            } else if(!busy && issue.isBlank())PanelBox(color=SoftSea,pad=17) {
                Strong(when(zone) {MusicScope.PHONE->"从手机开始";MusicScope.NAS->"搜索自己的曲库";else->"按平台发现音乐"},18,Tide)
                Small(when(zone) {
                    MusicScope.PHONE->"手机文件、离线副本和本机歌单都能搜。留空可浏览全部。"
                    MusicScope.NAS->"支持按歌手打开专辑，再进入歌曲。未连接时仍可切回手机查看结果。"
                    MusicScope.ONLINE->"搜索之前可以更换平台与类型。切换到这里不会自动发送关键词。"
                },lines=4)
            }
        }else{
            val choices = if (version != null && songs.isNotEmpty() && filter == null) SongKind.TRACK else filter
            if(groups.isNotEmpty()){
                val kinds = SongKind.entries.filter { if (it == SongKind.TRACK) songs.isNotEmpty() else it in categories }
                val types: List<SongKind?> = if (version != null && songs.isNotEmpty()) kinds else listOf(null) + kinds
                Options(types.map {it?.label?:"全部"},types.indexOf(choices).coerceAtLeast(0)){i->
                    filter=types[i];scope.launch {frame.state.scrollToItem(0)}
                }
            }
            LazyColumn(Modifier.weight(1f),state=frame.state,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                if (version != null) {
                    item { CurrentRecording(version) }
                    if (songs.isEmpty()) item {
                        Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                            Strong("这里暂时没有其他版本", 17)
                            if (zone == MusicScope.PHONE && term.isNotBlank() && !nested && !busy) {
                                if (hasNas == true) ListeningLink(Mark.SERVER, "在飞牛搜索") {
                                    zone = MusicScope.NAS; filter = null; submit()
                                } else if (hasNas == false) ListeningLink(Mark.SERVER, "连接飞牛") { setup = true }
                                if (pairing != null) {
                                    val platform = Track.origins.values.elementAt(source)
                                    ListeningLink(Mark.SEARCH, "在" + platform + "搜索") {
                                        zone = MusicScope.ONLINE; filter = null; submit()
                                    }
                                } else Small("配对服务器后还可搜索在线音源。", lines = 2)
                            } else Small("可切换音源或调整关键词。")
                        }
                    } else if (choices == SongKind.TRACK) item {
                        Strong("可选版本  " + songs.size, 16, Tide, Modifier.padding(top = 8.dp))
                    }
                } else {
                    item {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Small((if(nested)zone.label else page.heading.ifBlank {"手机"})+"  ·  "+songs.size+" 首",modifier=Modifier.weight(1f))
                            if(songs.isNotEmpty()) {
                                TextButton({save=true}){Text("存为歌单")}
                                FilledTonalButton({play(songs,null)}){Text("播放全部")}
                            }
                        }
                    }
                    if(page.size==0)item { Small("没有找到匹配的曲目或歌单。") }
                }
                categories.forEach { (category,items)->
                    if(choices==null || choices==category) {
                        item {
                            Section(category.label+"  ·  "+items.size,if(filter==null && items.size>2)"显示全部" else "") {
                                filter=category;scope.launch {frame.state.scrollToItem(0)}
                            }
                        }
                        items(if(filter==null && songs.isNotEmpty())items.take(2) else items) {g->
                            Row(Modifier.fillMaxWidth().clip(Corners).background(SoftSea)
                                .clickable(enabled=!busy){open(g)}.padding(13.dp),verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                Glyph(if(category==SongKind.ARTIST)Mark.HEADSET else Mark.LIBRARY,Tide,21.dp)
                                Column(Modifier.weight(1f)) {
                                    Strong(g.title,16,Tide)
                                    Small(listOf(zone.label,g.by).filter {it.isNotBlank()}.joinToString(" · "),lines=1)
                                }
                                if(g.count>0)Small(g.count.toString()+if(category==SongKind.ARTIST && zone==MusicScope.NAS)" 张" else " 首",Tide)
                            }
                        }
                    }
                }
                if(choices==null || choices==SongKind.TRACK) {
                    if(version==null && songs.isNotEmpty() && groups.isNotEmpty())item {Strong("歌曲",16,Tide)}
                    itemsIndexed(songs) {_,t->
                        Row(Modifier.fillMaxWidth().clip(Corners).clickable(enabled=!busy){
                            if(version==null)play(songs,t) else candidate=t
                        }.padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            Cover(if(zone==MusicScope.PHONE)t.copy(cover="") else t,47.dp)
                            Column(Modifier.weight(1f)) {
                                Strong(t.name,16)
                                Small(t.subtitle,lines=2)
                                if(t.soundInfo().isNotBlank())Small(t.soundInfo(),Tide,lines=1)
                            }
                            if (version != null) {
                                val match = remember(t, version) { version.compatibleWith(t) }
                                Small(if (match) "资料匹配" else "核对版本", if (match) Tide else Copper)
                            } else IconButton({detail=t}){Glyph(Mark.MORE,Tide,19.dp,"歌曲详情")}
                        }
                    }
                    page.more?.let {next->
                        item {TextButton({task {
                            val result=withContext(Dispatchers.IO){page.append(next())}
                            pages[zone]=stack.dropLast(1)+SearchFrame(result,frame.state)
                        }},enabled=!busy){Text("再加载一页")}}
                    }
                }
            }
        }
    }
    if(setup)MusicPreferences(pairing=pairing) {setup=false}
    if(save)SaveMix(songs,{save=false})
    detail?.let {t->TrackSheet(t,{detail=null},artistPlay=play,pairing=pairing){play(songs,t)}}
    candidate?.let { target ->
        val live by LitzPlayer.state.collectAsStateWithLifecycle()
        val option = live.switchOption(current, version, target)
        val proposed = remember(target) { option }
        val keep = proposed == SwitchOption.CONTINUE
        val available = option != SwitchOption.EXPIRED && (!keep || option == SwitchOption.CONTINUE)
        AlertDialog(onDismissRequest={candidate=null},
            title={Text(if (keep) "保留播放位置？" else "核对录音版本")},
            text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                version?.let { old -> VersionLine("当前", old) }
                VersionLine("换为", target)
                Strong(when {
                    option==SwitchOption.EXPIRED -> "当前播放项已经改变"
                    keep && available -> "接续位置  " + clockText(live.position)
                    keep -> "进度已变化，不能继续套用原位置。"
                    version?.compatibleWith(target) != true -> "录音资料不一致或不完整，只能从头开始。"
                    live.position <= 0L || option == SwitchOption.CONTINUE -> "从歌曲开头开始"
                    else -> "当前进度不在新版时长内，只能从头开始。"
                }, 15, if (keep && available) Tide else Copper, lines=3)
                Small("只替换队列里的当前一项。其他同名歌曲和歌单保持不变。",lines=3)
            }},
            confirmButton={Button({switch(target,keep)}, enabled=available,
                colors=ButtonDefaults.buttonColors(containerColor=Navy),
                contentPadding=PaddingValues(horizontal=14.dp,vertical=10.dp)) {
                Text(if(keep)"保留位置" else "从头替换")
            }},
            dismissButton={Row {
                TextButton({candidate=null}){Text("取消")}
                if(keep)TextButton({switch(target,false)},enabled=option!=SwitchOption.EXPIRED) {Text("从头替换")}
            }})
    }
}

internal enum class SwitchOption { EXPIRED, START, CONTINUE }

private fun Track.compatibleWith(other: Track): Boolean {
    val first = pressing.recordingId
    val second = other.pressing.recordingId
    if (first.isNotBlank() && second.isNotBlank() && first != second) return false
    return originalLabel.title.isNotBlank() && sameRecording(other)
}

internal fun Deck.switchOption(entry: Long?, source: Track?, target: Track): SwitchOption {
    val selected = track
    if (entry == null || entry != currentId || selected == null || selected.key != source?.key ||
        target.key == selected.key || !target.song) return SwitchOption.EXPIRED
    if (ended || position <= 0 || position >= target.duration * 1000L || !selected.compatibleWith(target))
        return SwitchOption.START
    return SwitchOption.CONTINUE
}

@Composable
private fun CurrentRecording(song: Track) {
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth().padding(top = 10.dp).clip(Corners).background(SoftSea).padding(13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Cover(song, 54.dp)
        Column(Modifier.weight(1f)) {
            Strong("当前版本  ·  " + clockText(deck.position), 14, Tide)
            Strong(song.name, 17, lines = 2)
            Small(song.subtitle, lines = 2)
        }
    }
}

@Composable
private fun VersionLine(title: String, t: Track) {
    Column(Modifier.fillMaxWidth()) {
        Strong(title + "  ·  " + t.provider + "  " + t.length, 15, Tide)
        Strong(t.name, 17, lines=2)
        val credit = listOf(t.artist,t.album).filter { it.isNotBlank() }.joinToString(" · ")
        if (credit.isNotEmpty()) Small(credit,lines=2)
    }
}
