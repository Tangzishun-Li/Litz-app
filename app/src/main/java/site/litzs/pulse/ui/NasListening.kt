package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

internal fun playbackIssue(e: Exception) = when (e) {
    is NasError -> e.hint
    is StreamRestricted -> "请先连接 Wi-Fi 或有线网络，再重新读取"
    is java.net.UnknownHostException -> "找不到这个地址，请检查家庭网络或中转域名"
    is javax.net.ssl.SSLException -> "未通过 HTTPS 证书验证，请检查域名和证书"
    is IllegalArgumentException -> "请核对地址和必填项。地址里不能有密码、参数或片段"
    else -> "未能连接飞牛，请检查 Navidrome 服务、网络和接口地址"
}

@Composable
private fun NasSettings(current: NasProfile?, connected: (NasProfile) -> Unit, removed: (NasRoute) -> Unit) {
    val c = LocalContext.current.applicationContext
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(current?.mode ?: NasAccess.route(c)) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember(mode) { mutableStateOf("") }
    var saved by remember(mode) { mutableStateOf<NasProfile?>(null) }
    var endpoint by remember(mode) { mutableStateOf("") }
    var useKey by remember(mode) { mutableStateOf(mode==NasRoute.RELAY) }
    var account by remember(mode) { mutableStateOf("") }
    var credential by remember(mode) { mutableStateOf("") }
    var gate by remember(mode) { mutableStateOf("") }
    var lan by remember(mode,endpoint) { mutableStateOf(false) }
    var erase by remember(mode) { mutableStateOf(false) }
    LaunchedEffect(mode) {
        try {
            saved=withContext(Dispatchers.IO) { NasAccess.read(c,mode) }
            saved?.let { p ->
                endpoint=p.url.toString().trimEnd('/')
                useKey=p.useKey
                account=p.account
            }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { msg="无法读取本机连接，请重新填写" }
    }
    fun connect(known: NasProfile?) {
        if (busy) return
        busy=true
        msg=""
        focus.clearFocus()
        scope.launch {
            try {
                val p=known ?: NasProfile(mode,endpoint.trim(),if(useKey) "" else account.trim(),
                    credential,if(mode==NasRoute.RELAY) gate.trim() else "",lan)
                NasMusic(p).verify()
                val profile=withContext(Dispatchers.IO) {
                    val verified=p.renew(NasAccess.read(c,p.mode))
                    NasAccess.select(c,verified)
                    NasAccess.browse(c) ?: verified
                }
                connected(profile)
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { msg=playbackIssue(e) }
              finally { busy=false }
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=32.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        MusicSetupButton(!busy,connected)
        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            for (route in NasRoute.entries) {
                FilterChip(mode==route,{mode=route},{Text(route.label)},enabled=!busy)
            }
        }
        val relay=mode==NasRoute.RELAY
        PanelBox(color=if(relay) SoftPlum else SoftSea,pad=16) {
            Strong(if(relay) "外出时听家里的歌" else "在同一网络下播放",17)
            Small(if(relay) "飞牛主动连接你选择的中转服务器。只填音乐专用的 HTTPS 地址和中转访问码。"
                else "将飞牛音乐目录只读挂载到 Navidrome。用它的独立音乐账号，勿填飞牛管理员密码。",
                Print,lines=4)
        }
        saved?.let { p ->
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Strong("已保存  ·  "+p.token(),15)
                    Small("地址与凭据只保存在手机上",lines=2)
                }
                TextButton({erase=true},enabled=!busy) { Text("移除") }
                FilledTonalButton({connect(p)},enabled=!busy) { Text("使用此连接") }
            }
            DirectOrRelay(p)
            HorizontalDivider(color=Line)
            Small("更换地址时请重新输入凭据，原连接在新地址验证成功前保留。",lines=3)
        }
        OutlinedTextField(endpoint,{endpoint=it.take(512)},Modifier.fillMaxWidth(),singleLine=true,
            enabled=!busy,label={Text(if(relay)"中转地址" else "Navidrome 根地址")},
            placeholder={Text(if(relay)"https://music.example.org" else "http://192.168.1.20:4533")},
            shape=RoundedCornerShape(16.dp))
        if (!relay && endpoint.trim().startsWith("http://",true)) {
            BookSwitch("仅在可信家庭网络使用 HTTP",lan,"HTTP 不加密，仅允许私有网络 IPv4 和普通音乐账号。推荐 HTTPS。") {
                if (!busy) { lan=it; if(it) useKey=false }
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FilterChip(!useKey,{useKey=false;credential=""},{Text("普通音乐账号")},enabled=!busy)
            FilterChip(useKey,{useKey=true;credential=""},{Text("API 密钥")},enabled=!busy && !lan)
        }
        if (!useKey) OutlinedTextField(account,{account=it.take(160)},Modifier.fillMaxWidth(),
            label={Text("音乐用户名")},singleLine=true,enabled=!busy,shape=RoundedCornerShape(16.dp))
        PasswordField(credential,if(useKey) "Navidrome API 密钥" else "音乐账号密码",!busy) { credential=it.take(1024) }
        if (relay) PasswordField(gate,"中转访问码",!busy) { gate=it.take(128) }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (msg.isNotBlank()) Notice(msg,true)
        Button({connect(null)},Modifier.fillMaxWidth(),enabled=!busy && endpoint.isNotBlank() &&
            credential.isNotBlank() && (useKey || account.isNotBlank()) && (!relay || gate.isNotBlank())) {
            Text("测试连接并保存")
        }
        Small("下载接收端与播放账户分开管理。移除连接不会删除 NAS 上的音乐。",lines=3)
    }
    if (erase) AlertDialog(onDismissRequest={erase=false},title={Text("移除"+mode.label+"？")},
        text={Text("清除此连接的本机凭据。使用它播放的队列将停止，你可以随时重新添加。")},
        confirmButton={TextButton({
            erase=false
            scope.launch {
                if (LitzPlayer.state.value.songs.any { it.document.startsWith("litz-nas:"+saved?.identity+":") })
                    LitzPlayer.stop(c)
                withContext(Dispatchers.IO) { NasAccess.forget(c,mode) }
                saved=null;endpoint="";account="";credential="";gate=""
                removed(mode)
            }
        }) { Text("移除连接") }},
        dismissButton={TextButton({erase=false}) { Text("取消") }})
}

@Composable
internal fun NasListening(close: () -> Unit, trail:NasTrail=rememberNasTrail(), pairing:Pairing?=null, play: (List<Track>,Track?) -> Unit) {
    val c=LocalContext.current.applicationContext
    var active by remember { mutableStateOf<NasProfile?>(null) }
    var editing by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var section by remember { mutableStateOf(NasList.TRACKS) }
    var detail by remember { mutableStateOf<NasGroup?>(null) }
    var artist by remember {mutableStateOf<NasGroup?>(null)}
    var savingList by remember {mutableStateOf<List<Track>?>(null)}
    var scanning by remember {mutableStateOf(false)}
    var menu by remember {mutableStateOf<Track?>(null)}
    var groupPage by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var version by remember { mutableIntStateOf(0) }

    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val focus=LocalFocusManager.current
    val p=active
    val group=detail
    val address=NasRoutePage(section,group,artist,page,groupPage,search)
    var content by remember(p?.identity,address,version) {
        mutableStateOf(p?.let { trail.preview(it.identity,address,NasAccess.changes.value,android.os.SystemClock.elapsedRealtime()) })
    }
    var redirected by remember(address,version) { mutableStateOf<Pair<String,NasPage>?>(null) }
    fun select(value:NasProfile?) {
        val old=trail.read(value?.identity.orEmpty())
        section=old.section
        detail=old.group
        artist=old.artist
        page=old.page
        groupPage=old.parent
        query=old.term
        search=old.term
        active=value
    }
    val entries=content
    // A route owns its list and initial position together. Avoid scrolling the old,
    // empty list while Compose is replacing it with an album or its parent.
    val scroll = remember(p?.identity, address, version, if (section == NasList.TRACKS) entries != null else entries) {
        val position = entries?.let { trail.place(address,it) } ?: (0 to 0)
        LazyListState(position.first, position.second)
    }
    if(entries!=null && p!=null) DisposableEffect(scroll, entries) {
        onDispose {
            trail.keep(p.identity,address,entries,scroll.firstVisibleItemIndex,scroll.firstVisibleItemScrollOffset)
        }
    }
    val scope=rememberCoroutineScope()
    fun up() {
        when {
            editing && p!=null -> scope.launch {
                val profile=withContext(Dispatchers.IO) {runCatching {NasAccess.browse(c)}.getOrNull()}
                if(profile?.identity!=p.identity)select(profile)
                editing=profile==null
                version++
            }
            group!=null && p!=null -> { detail=artist;artist=null;page=if(detail==null)groupPage else 0 }
            else -> close()
        }
    }
    LaunchedEffect(Unit) {
        select(withContext(Dispatchers.IO) { runCatching { NasAccess.browse(c) }.getOrNull() })
        editing=active==null
        ready=true
    }
    LaunchedEffect(p,editing,address,version) {
        if (p==null || editing || !Part.MUSIC.enabled(c)) return@LaunchedEffect
        error="";message=""
        trail.visit(p.identity,address)
        val revision=NasAccess.changes.value
        if (section==NasList.SEARCH && search.isEmpty()) return@LaunchedEffect
        if (section == NasList.TRACKS && content != null && version == 0) return@LaunchedEffect
        busy=true
        try {
            val cached=redirected?.takeIf {it.first==p.identity}
            redirected=null
            if(cached!=null)content=cached.second
            else {
                val (served,result)=NasAccess.page(c,NasMusic(p),section,page,search,group)
                if(!isActive)return@LaunchedEffect
                if(served.profile.identity!=p.identity) {
                    trail.read(served.profile.identity)
                    trail.rememberPage(served.profile.identity, address, revision, android.os.SystemClock.elapsedRealtime(), result)
                    redirected=served.profile.identity to result
                    active=served.profile
                } else {
                    trail.rememberPage(p.identity,address,revision,android.os.SystemClock.elapsedRealtime(),result)
                    content=result
                }
            }
        } catch(e:CancellationException) { throw e }
          catch(e:Exception) {
              trail.rememberPage(p.identity,address,revision,0,null)
              content=null
              error=playbackIssue(e)
          }
          finally { busy=false }
    }
    fun submit() {
        if (query.isBlank()) return
        focus.clearFocus()
        search=query.trim()
        page=0
        version++
    }
    LibrarySheet(if(editing) "连接飞牛播放" else "飞牛播放",::up,
        if(editing) "Navidrome  ·  独立播放账号" else p?.mode?.label.orEmpty(),
        initiallyFull = true,
        headerActions = {
            if (ready && !editing && p != null) {
                IconButton({ PhoneAudio.retryListArt();version++ }, enabled = !busy) { Glyph(Mark.REFRESH, Tide, 21.dp, "刷新当前列表") }
                IconButton({ scanning = true }) { Glyph(Mark.LIBRARY,Tide,22.dp,"收录飞牛曲库") }
                IconButton({ editing = true }) { Glyph(Mark.SETTINGS,Tide,22.dp,"切换飞牛播放连接") }
            }
        }) {
        if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (editing || p==null) NasSettings(p,{ value ->
            select(value)
            editing=false;version++
        },{ if (p?.mode==it) select(null) })
        else Column(Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                if (group!=null) {
                    IconButton({up()}) { Glyph(Mark.BACK,Tide,22.dp,"返回专辑或歌单列表") }
                    Column(Modifier.weight(1f)) {
                        Strong(group.title,17)
                        Small(group.by.ifBlank { "曲目" }+"  ·  "+group.count+if(group.performer)" 张专辑" else " 首")
                    }
                } else {
                    NasSections(section) { item ->
                        section = item
                        page = 0
                        groupPage = 0
                        version = 0
                    }
                }
            }
            if (section==NasList.SEARCH && group==null) {
                OutlinedTextField(query,{query=it.take(128)},Modifier.fillMaxWidth(),singleLine=true,
                    placeholder={Text("按歌曲、歌手或专辑搜索")},
                    keyboardActions=KeyboardActions(onSearch={submit()}),
                    keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
                    trailingIcon={IconButton({submit()}) { Glyph(Mark.SEARCH,Tide,21.dp,"搜索飞牛曲库") }},
                    shape=RoundedCornerShape(16.dp))
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) {
                Notice(error,true)
                TextButton({version++}) { Text("重新读取") }
            }
            val rows=content
            if (rows != null && section == NasList.TRACKS && group == null) {
                if (message.isNotEmpty()) Small(message, Tide, lines = 2)
                key(p.identity, address, version) {
                    NasFlatTracks(p, rows, scroll, extend = { larger ->
                        trail.rememberPage(p.identity, address, NasAccess.changes.value,
                            android.os.SystemClock.elapsedRealtime(), larger)
                        content = larger
                    }, play, save = { savingList = it }, actions = { menu = it })
                }
            } else {
                if (rows!=null && rows.tracks.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Strong(if(rows.total>rows.tracks.size) "共 "+rows.total+" 首" else rows.tracks.size.toString()+" 首",16,
                            modifier=Modifier.weight(1f))
                        OfflineButton(rows.tracks,compact=true)
                        IconButton({savingList=rows.tracks}){Glyph(Mark.BOOKMARK,Tide,19.dp,"复制到手机歌单")}
                        IconButton({message=LitzPlayer.append(c,rows.tracks).hint}){Glyph(Mark.ADD,Tide,20.dp,"加到队尾")}
                        Button({if(rows.tracks.size>QueueIds.LIMIT)message=QueueChange.FULL.hint else play(rows.tracks,null)}) {
                            Text(if (page>0 || rows.more) "播放本页" else "播放全部")
                        }
                    }
                    if (message.isNotEmpty()) Small(message,Tide)
                }
                if (rows == null) Spacer(Modifier.weight(1f)) else key(scroll) {
                    LazyColumn(Modifier.weight(1f).testTag("nas-recordings"),state=scroll,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        if (rows.groups.isEmpty() && rows.tracks.isEmpty())
                            item { Notice(if(section==NasList.SEARCH) "没有匹配的歌，换个关键词试试" else "还没有内容，在 Navidrome 扫描曲库后再来查看。") }
                        items(rows.groups) { record ->
                            Row(Modifier.fillMaxWidth().clip(Corners).background(Paper)
                                .clickable {
                                if(group?.performer==true)artist=group else groupPage=page
                                page=0;detail=record
                            }.padding(12.dp),
                                verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(11.dp)) {
                                NasArtwork(p,record)
                                Column(Modifier.weight(1f)) {
                                    Strong(record.title,16)
                                    Small(listOf(if(record.album)"专辑" else if(record.performer)"" else "歌单",record.by,record.count.toString()+if(record.performer)" 张专辑" else " 首").filter { it.isNotBlank() }.joinToString("  ·  "))
                                }
                                Glyph(Mark.NEXT,Tide,17.dp)
                            }
                        }
                        itemsIndexed(rows.tracks,key={i,t->i.toString()+":"+t.key}) { i,t ->
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable {
                                if(rows.tracks.size>QueueIds.LIMIT)message=QueueChange.FULL.hint else play(rows.tracks,t)
                            }.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                Box(contentAlignment=Alignment.BottomEnd) {
                                    Cover(t,42.dp)
                                    Small((i+1).toString().padStart(2,'0'),Paper,Modifier
                                        .background(Navy.copy(alpha=.78f),RoundedCornerShape(5.dp))
                                        .padding(horizontal=3.dp))
                                }
                                Column(Modifier.weight(1f)) { Strong(t.name,16);Small(t.subtitle,lines=1) }
                                Small(t.length)
                            IconButton({menu=t}){Glyph(Mark.MORE,Quiet,18.dp,"曲目操作 "+t.name)}
                                IconButton({
                                    val result=LitzPlayer.queueNext(c,t)
                                    message=if(result.accepted)result.hint+" · "+t.name else result.hint
                                }) { Glyph(Mark.ADD,Tide,21.dp,"下一首播 "+t.name) }
                            }
                        }
                        if (page > 0 || rows.more) item { PageTurns(page,rows.more,busy) { page=it } }
                    }
                }
            }
        }
    }
    if(scanning && p!=null)NasCollection(p,content?.tracks.orEmpty()){scanning=false}
    savingList?.let {tracks->SaveMix(tracks,{savingList=null}){m->savingList=null;message="已复制到「"+m.title+"」"}}
    if(p!=null)menu?.let {song->NasTrackActions(p,song,section==NasList.FAVORITES && group==null,
        close={menu=null},done={msg->message=msg;menu=null},pairing=pairing)}
}

@Composable
private fun NasArtwork(profile:NasProfile,group:NasGroup) {
    val app=LocalContext.current.applicationContext
    val session by NasAccess.changes.collectAsState()
    val cache by PhoneAudio.cacheVersion.collectAsState()
    val refresh by PhoneAudio.listVersion.collectAsState()
    key(profile.identity,group.id,group.cover,session,cache,refresh) {
        val cover by produceState<java.io.File?>(null) {
            try {value=PhoneAudio.groupArt(app,profile,group)}
            catch(e:CancellationException){throw e}
            catch(_:Exception){value=null}
        }
        Box(Modifier.size(50.dp).clip(RoundedCornerShape(if(group.performer)26.dp else 12.dp))) {
            AlbumPrint((group.id+group.title).hashCode(),Modifier.fillMaxSize())
            cover?.let {AsyncImage(it,null,Modifier.fillMaxSize().testTag("nas-group-art"),contentScale=ContentScale.Crop)}
        }
    }
}

@Composable
private fun NasCollection(p:NasProfile,page:List<Track>,close:()->Unit) {
    val c=LocalContext.current
    var preview by remember {mutableStateOf<List<Track>?>(null)}
    var imported by remember {mutableStateOf<IndexSummary?>(null)}
    var count by remember {mutableIntStateOf(0)}
    var issue by remember {mutableStateOf("")}
    var job by remember {mutableStateOf<Job?>(null)}
    var saving by remember {mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    fun readAll() {
        count=0
        issue=""
        job=scope.launch {
            try {
                val songs=NasMusic(p).inventory(c) {n->withContext(Dispatchers.Main){count=n}}
                if(songs.isEmpty())issue="未找到曲目。请检查曲库权限与索引，或从专辑页收录。" else preview=songs
            } catch(e:CancellationException){throw e}
            catch(e:Exception){ issue=playbackIssue(e) }
            finally {job=null}
        }
    }
    fun add(songs:List<Track>) {
        saving=true
        issue=""
        scope.launch {
            try { imported=ListeningLibrary.collectNas(c,p,songs) }
            catch(e:CancellationException){throw e}
            catch(_:Exception){ issue="连接或资料已变化，未能收录。请重新打开曲库。" }
            finally {saving=false}
        }
    }
    val done=imported
    val ready=preview
    AlertDialog(onDismissRequest={if(!saving)close()},title={Text("收录飞牛曲库")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            PanelBox(color=SoftSea,pad=16) {
                Strong(when {
                    done!=null->"新增 ${done.added} 首"
                    saving->"正在保存资料"
                    job!=null -> "已读 $count 首"
                    ready!=null->"确认收录 ${ready.size} 首？"
                    else->p.mode.label
                },21,Tide)
                Small(if(done!=null)"已收录 ${done.existing} 首 · 版本冲突跳过 ${done.conflict} 首"
                    else "只在手机保存曲目资料。保留已有收藏和手工修订，不下载音频，不改动飞牛。",lines=5)
            }
            if(job!=null || saving)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(done!=null)Small("回到曲库，选择「飞牛」可按歌手、专辑和单曲浏览。",lines=3)
            else if(ready!=null) {
                ready.take(4).forEach {Small(it.name+"  ·  "+it.artist,Print,lines=1)}
                if(ready.size>4)Small("另有 ${ready.size-4} 首")
            } else if(job==null) {
                Small("全部收录会按页读取当前账号可见的曲目，最多 20,000 首。中断或出错时保留原曲库。",lines=5)
                if(page.isNotEmpty())FilledTonalButton({preview=page.distinctBy {it.key};issue=""},Modifier.fillMaxWidth()){
                    Text("仅当前页 · ${page.size} 首")
                }
            }
            if(issue.isNotEmpty())Notice(issue,true)
        }
    },confirmButton={
        when {
            done!=null -> TextButton(close){Text("完成")}
            ready!=null -> Button({add(ready)},enabled=!saving){Text("确认收录")}
            job==null -> Button({readAll()}){Text("读取整库")}
        }
    },dismissButton={
        if(done==null)TextButton({job?.cancel();close()},enabled=!saving){Text(if(job==null)"取消" else "停止读取")}
    })
}

@Composable
private fun DirectOrRelay(p:NasProfile) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var both by remember(p){mutableStateOf(false)}
    var approved by remember(p){mutableStateOf(false)}
    var selected by remember(p){mutableStateOf(MusicRoutes.preference(c))}
    var confirm by remember(p){mutableStateOf(false)}
    var edits by remember(p){mutableStateOf(MusicRoutes.editAllowed(c,p))}
    var issue by remember(p){mutableStateOf("")}
    LaunchedEffect(p){
        withContext(Dispatchers.IO) {
            val other=NasAccess.read(c,p.mode.other)
            val same=MusicRoutes.paired(c)
            withContext(Dispatchers.Main){both=other!=null;approved=same}
        }
    }
    fun route(same:Boolean,preference:RoutePreference) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if(approved!=same)MusicRoutes.pair(c,same)
                    MusicRoutes.change(c,preference)
                }
                approved=same;selected=preference
                LitzPlayer.routeChanged()
            } catch(e:CancellationException){throw e}
            catch(e:Exception){issue=playbackIssue(e)}
        }
    }
    if(both) {
        BookSwitch("直连与中转是同一曲库",approved,"核对歌曲后才可切换。取消后按每首歌加入时的连接播放。"){
            if(it)confirm=true else route(false,RoutePreference.ORIGINAL)
        }
        if(approved) {
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                RoutePreference.entries.forEach {policy->
                    FilterChip(policy==selected,{route(true,policy)},label={Text(policy.label)})
                }
            }
            Small("自动模式优先使用当前网络对应的通道，仅在网络故障时尝试另一路一次。凭据失效时请在对应通道重新连接。",lines=4)
        }
    } else Small("分别保存家庭直连和服务器中转后，可选择固定通道或自动切换。",lines=2)
    if(p.mode==NasRoute.HOME)BookSwitch("允许修改飞牛曲库",edits,
        "仅在直连时可主动加星和加入自己的歌单。每次修改单独确认，不删除音频。") {
        MusicRoutes.allowEdits(c,p,it);edits=it
    }
    if(issue.isNotBlank())Notice(issue,true)
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("确认同一曲库？")},
        text={Text("两条连接必须指向同一套 Navidrome 资料库。切换时仍各自使用自己的凭据。")},
        confirmButton={TextButton({confirm=false;route(true,RoutePreference.AUTO)}){Text("确认并启用自动切换")}},
        dismissButton={TextButton({confirm=false}){Text("取消")}})
}

@Composable
private fun NasTrackActions(p:NasProfile,t:Track,starred:Boolean,close:()->Unit,done:(String)->Unit,pairing:Pairing?=null) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val allow=MusicRoutes.editAllowed(c,p)
    var details by remember {mutableStateOf(false)}
    if(details)TrackSheet(t,{details=false},artistPlay={ list,start -> LitzPlayer.play(c,list,start) },pairing=pairing){LitzPlayer.play(c,listOf(t))}
    var confirm by remember {mutableStateOf("")}
    var list by remember {mutableStateOf<NasGroup?>(null)}
    var owned by remember {mutableStateOf<List<NasGroup>?>(null)}
    var error by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    fun run(block:suspend ()->Unit){
        if(busy)return
        busy=true;error=""
        scope.launch {
            try {block()}catch(e:CancellationException){throw e}
            catch(e:Exception){error=playbackIssue(e)}
            finally {busy=false}
        }
    }
    LibrarySheet("曲目操作",close,p.mode.label+" · "+p.token()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Strong(t.name,20)
            Small(t.subtitle+"  ·  "+t.length,lines=3)
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(error.isNotBlank())Notice(error,true)
            Shortcut(Mark.FOLDER,"歌曲详情与离线","喜欢、手机歌单和听歌记录"){details=true}
            Shortcut(Mark.PLAY,"下一首播","紧接当前歌曲播放"){done(LitzPlayer.queueNext(c,t).hint)}
            Shortcut(Mark.ADD,"加到队尾","保留现有播放位置"){done(LitzPlayer.append(c,listOf(t)).hint)}
            if(allow) {
                val label=if(starred)"从飞牛喜欢中移除" else "加入飞牛喜欢"
                Shortcut(Mark.BOOKMARK,label,"直接更改当前飞牛音乐账号的星标"){list=null;confirm=label}
                if(p.account.isNotBlank()) {
                    Shortcut(Mark.LIBRARY,"加入自己的飞牛歌单","只显示账号拥有的歌单") {
                        run { owned=NasMusic(p).browse(NasList.PLAYLISTS,0).groups.filter {it.by==p.account} }
                    }
                    if(owned?.isEmpty()==true)Small("没有当前账号拥有的可写歌单")
                    owned.orEmpty().forEach {g->
                        TextButton({list=g;confirm="加入「"+g.title+"」"}){Text(g.title+" · "+g.count+" 首")}
                    }
                } else Small("使用音乐账号连接后可以核对歌单归属")
            } else Small("当前为只读连接。要修改飞牛歌单，请先在家庭直连设置中允许写入。",lines=3)
        }
    }
    if(confirm.isNotBlank())AlertDialog(onDismissRequest={confirm=""},title={Text(confirm+"？")},
        text={Text("将修改飞牛上的「"+t.name+"」记录，手机歌单保持原样。")},
        confirmButton={TextButton({
            val target=list;confirm=""
            run {
                val api=NasMusic(p)
                if(target!=null)api.addToOwnedPlaylist(c,t,target) else api.star(c,t,!starred)
                done("飞牛已确认修改")
            }
        },enabled=!busy){Text("确认修改")}},dismissButton={TextButton({confirm=""}){Text("取消")}})
}
