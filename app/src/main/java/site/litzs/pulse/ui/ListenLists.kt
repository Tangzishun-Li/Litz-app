package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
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
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.theme.WenKai

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONObject


private fun issueText(e:Exception)=when(e) {
    is MixConflict->e.message.orEmpty()
    is SecurityException->"授权已失效，请重新选择文件夹或原文件"
    is IllegalArgumentException,is IllegalStateException->e.message?.take(95)?.takeUnless {it.contains("://")}.orEmpty().ifBlank {"检查音频或歌单"}
    is NasError->e.hint
    is StreamRestricted->"仅允许在 Wi-Fi 或有线网络中播放"
    else->"暂时无法读取，请检查网络、文件权限或剩余空间"
}

@Composable
internal fun SaveMix(tracks:List<Track>,close:()->Unit,done:(Mix)->Unit={close()}) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var saving by remember {mutableStateOf(false)}
    var issue by remember {mutableStateOf("")}
    val lists by produceState(emptyList<Mix>()){value=ListeningLibrary.mixes(c)}
    fun save(m:Mix?) {
        if(saving)return
        saving=true
        scope.launch {
            try {
                val songs=(m?.let {ListeningLibrary.tracks(c,it)}?:emptyList())+tracks
                done(ListeningLibrary.save(c,m?.title?:name,songs,m))
            }catch(e:CancellationException){throw e}
            catch(e:Exception){issue=issueText(e)}
            finally {saving=false}
        }
    }
    LibrarySheet("保存到手机歌单",close,"共 "+tracks.size+" 项 · 保留顺序与重复曲目") {
        Row(verticalAlignment=Alignment.CenterVertically) {
            OutlinedTextField(name,{name=it.take(80)},Modifier.weight(1f),label={Text("新歌单名称")},singleLine=true,shape=Corners)
            TextButton({save(null)},enabled=name.isNotBlank() && !saving){Text("新建")}
        }
        if(issue.isNotBlank())Notice(issue,true)
        if(tracks.isNotEmpty())LazyColumn(Modifier.weight(1f)) {
            items(lists,key={it.id}){m->
                Row(Modifier.fillMaxWidth().clickable(enabled=!saving){save(m)}.padding(vertical=11.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {Strong(m.title,16);Small(m.size.toString()+" 项 · 仅追加")}
                    Glyph(Mark.ADD,Tide,22.dp)
                }
            }
        }
    }
}

@Composable
internal fun LocalMixEditor(initial:Mix,close:()->Unit,play:(List<Track>,Track?)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var mix by remember {mutableStateOf(initial)}
    var name by remember {mutableStateOf(mix.title)}
    var original by remember {mutableStateOf(emptyList<Track>())}
    var deck by remember {mutableStateOf(Deck())}
    var issue by remember {mutableStateOf("")}
    var editing by remember {mutableStateOf(false)}
    var dirty by remember {mutableStateOf(false)}
    var undo by remember {mutableStateOf<Deck?>(null)}
    var busy by remember {mutableStateOf(false)}
    var discard by remember {mutableStateOf(false)}
    var picking by remember {mutableStateOf(false)}
    var copy by remember {mutableStateOf(false)}
    var picked by remember {mutableStateOf(setOf<Long>())}
    var selected by remember {mutableStateOf<Track?>(null)}
    var term by remember {mutableStateOf("")}
    var version by remember {mutableIntStateOf(0)}
    val state=rememberLazyListState()
    var target by remember {mutableIntStateOf(-1)}
    var y by remember {mutableFloatStateOf(0f)}
    val chosen=remember(deck,picked) {
        if(picked.isEmpty())deck.songs else deck.songs.filterIndexed {i,_->deck.ids[i] in picked}
    }
    val items=remember(deck,term,editing) {
        val text = term.trim()
        if(editing || text.isBlank())deck.songs.indices.toList()
        else deck.songs.indices.filter { i ->
            val t = deck.songs[i]
            t.name.contains(text,true) || t.artist.contains(text,true) || t.album.contains(text,true)
        }
    }
    val filtered = !editing && term.isNotBlank()
    val batch = remember(deck, items, filtered) {
        if (filtered) items.map(deck.songs::get) else deck.songs
    }
    val duration = remember(batch) { batch.sumOf { it.duration.coerceAtLeast(0).toLong() } }
    // An identical ordered list has an unambiguous occurrence even if a song appears twice.
    val current by remember(deck.songs, items) {
        val songs = deck.songs
        LitzPlayer.state.map { it.songs to it.index }.distinctUntilChanged().map { (active, index) ->
            when {
                active.size == songs.size && songs.indices.all { songs[it].key == active[it].key } -> index
                active.size == batch.size && batch.indices.all { batch[it].key == active[it].key } ->
                    items.getOrNull(index) ?: -1
                else -> -1
            }
        }
    }.collectAsStateWithLifecycle(-1)
    val matchesState = rememberLazyListState()
    val listState = if (filtered) matchesState else state
    LaunchedEffect(term) { if (filtered) matchesState.scrollToItem(0) }
    LaunchedEffect(version) {
        busy=true
        try {
            mix=ListeningLibrary.mixes(c).first {it.id==mix.id}
            original=ListeningLibrary.tracks(c,mix)
            deck=Deck(original)
            undo=null
            name=mix.title
            picked=emptySet();dirty=false;issue=""
        }catch(e:CancellationException){throw e}
        catch(e:Exception){issue=issueText(e)}
        finally{busy=false}
    }
    fun save() {
        busy=true
        scope.launch {
            try {
                mix=ListeningLibrary.save(c,name,deck.songs,mix)
                original=deck.songs;undo=null;editing=false;dirty=false;picked=emptySet();issue=""
            }catch(e:CancellationException){throw e}
            catch(e:Exception){issue=issueText(e)}
            finally{busy=false}
        }
    }
    val audioRevision by AudioBooks.revision.collectAsState()
    val attached=remember(mix.id,audioRevision){mix.id in AudioBooks.ids(c)}
    fun up(){if(dirty)discard=true else if(editing){editing=false;picked=emptySet()}else if(filtered) term="" else close()}
    LibrarySheet(if(editing)"编辑手机歌单" else mix.title,::up,"手机 · "+deck.songs.size+" 项 · 版本 "+mix.version) {
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(issue.isNotBlank())Notice(issue,true)
        if(editing)OutlinedTextField(name,{name=it.take(80);dirty=true},Modifier.fillMaxWidth(),enabled=!busy,label={Text("歌单名称")},singleLine=true)
        else if(deck.songs.size>8)OutlinedTextField(term,{term=it.take(80)},Modifier.fillMaxWidth().testTag("mix-filter"),
            placeholder={Text("筛选歌曲、专辑、歌手")},singleLine=true,
            trailingIcon = { if (term.isNotEmpty()) IconButton({ term = "" }) { Glyph(Mark.CLOSE, Tide, 18.dp, "清空歌单筛选") } })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)){
            if(editing) {
                FilledTonalButton(::save,enabled=!busy && name.isNotBlank()){Text("保存")}
                TextButton({picked=if(picked.size==deck.ids.size)emptySet() else deck.ids.toSet()}){Text(if(picked.size==deck.ids.size)"取消全选" else "全选")}
                TextButton({
                    undo=deck
                    val retained=deck.ids.indices.filter {deck.ids[it] !in picked}
                    deck=deck.copy(songs=retained.map(deck.songs::get),ids=retained.map(deck.ids::get),index=0)
                    dirty=true;picked=emptySet()
                },enabled=!busy && picked.isNotEmpty()){Text("移除 "+picked.size)}
                if(undo!=null) TextButton({
                    undo?.let {deck=it}
                    undo=null;picked=emptySet()
                },enabled=!busy){Text("撤销移除")}
                TextButton({picking=true},enabled=!busy && deck.songs.size<QueueIds.LIMIT){Text("添加歌曲")}
                TextButton({version++},enabled=!busy){Text("重新加载")}
            } else {
                Button({play(batch,null)},enabled=batch.isNotEmpty()){Text(if(filtered) "播放匹配项" else "播放全部")}
                TextButton({editing=true;term=""},enabled=!busy){Text("编辑")}
                TextButton({issue=LitzPlayer.append(c,batch,true).hint},enabled=batch.isNotEmpty()){Text("下一首播")}
                TextButton({issue=LitzPlayer.append(c,batch).hint},enabled=batch.isNotEmpty()){Text("加到队尾")}
                OfflineButton(batch)
                TextButton({picking=true},enabled=!busy && deck.songs.size<QueueIds.LIMIT){Text("添加歌曲")}
                if(!attached && AudioBooks.enabled(c))TextButton({AudioBooks.mark(c,mix.id,true)},
                    enabled=!busy && deck.track!=null){Text("放入有声书")}
            }
            TextButton({copy=true},enabled=if(filtered) batch.isNotEmpty() else chosen.isNotEmpty()) {
                Text("另存"+when { filtered -> "匹配项"; picked.isNotEmpty() -> "选中"; else -> "副本" })
            }
        }
        if (!editing && deck.songs.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val summary = if (filtered) "匹配 " + items.size + " 项  ·  仅对结果操作" else "按歌单顺序"
            Small(summary + if (duration > 0) "  ·  " + clockText(duration * 1000L) else "", Quiet, Modifier.weight(1f))
            val slot = items.indexOf(current)
            if (slot >= 0) TextButton({ scope.launch { listState.scrollToItem(slot) } }) { Text("定位第 " + (current + 1) + " 项") }
        }
        if(attached && AudioBooks.enabled(c) && !editing)Small("已放入书房的有声书组。在书房里可以按集续听或移出。",Tide,lines=3)
        if(editing)Small("长按序号拖动排序。移除只影响这份歌单，保存前可以放弃改动。",lines=3)
        if(!busy && items.isEmpty()) {
            if(deck.songs.isEmpty())PanelBox {
                Strong("挑几首喜欢的音乐",18)
                Small("添加后点保存，或者在歌曲详情与队列中加入这张歌单。",lines=3)
                FilledTonalButton({picking=true}) {Text("从曲库选择")}
            } else Small("没有找到匹配的曲目")
        }
        // Compose can ask for a key from the previous measurement while a removal
        // is being animated. Capture the same immutable edition as the row indices.
        val visible=deck
        LazyColumn(Modifier.weight(1f),state=listState,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            items(items,key={visible.ids[it]}) {i->
                val t=visible.songs[i]
                val id=visible.ids[i]
                fun toggle(){picked=if(id in picked)picked-id else picked+id}
                val active = !editing && i == current
                Row(Modifier.fillMaxWidth().animateItem().testTag("mix-slot-$i")
                    .background(if(target==i)SoftOrange else if(id in picked || active)SoftSea else Panel,RoundedCornerShape(14.dp))
                    .clickable(enabled=!busy){if(editing)toggle() else play(batch,t)}.padding(vertical=5.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    if(editing) {
                        Box(Modifier.size(45.dp).pointerInput(id,visible.ids,busy) {
                            detectDragGesturesAfterLongPress(onDragStart={start->
                                val at=state.layoutInfo.visibleItemsInfo.firstOrNull {it.key==id}
                                y=(at?.offset?:0)+start.y;target=i
                            },onDragCancel={target=-1},onDragEnd={
                                if(!busy && deck===visible && target in visible.ids.indices && target!=i) {deck=visible.move(i,target);undo=null;dirty=true}
                                target=-1
                            }){change,amount->
                                change.consume()
                                val end=state.layoutInfo.viewportEndOffset.toFloat()
                                y=(y+amount.y).coerceIn(0f,end)
                                val delta=when{y<55f->-44f;y>end-55f->44f;else->0f}
                                if(delta!=0f)scope.launch {state.scrollBy(delta)}
                                state.layoutInfo.visibleItemsInfo.minByOrNull {k->abs(k.offset+k.size/2f-y)}?.let {target=it.index}
                            }
                        },contentAlignment=Alignment.Center) {Small((i+1).toString(),Tide)}
                    } else {
                        Small((i+1).toString(), if (active) Tide else Quiet, Modifier.width(38.dp), lines = 1)
                        Cover(t,43.dp)
                    }
                    Column(Modifier.weight(1f).padding(horizontal=8.dp)) {
                        Strong(t.name,16,if (active) Tide else Print)
                        Small((if (active) "当前  ·  " else "") + t.subtitle,lines=1)
                    }
                    if (!editing) Small(t.length, lines = 1)
                    if(editing)Checkbox(id in picked,{toggle()})
                    else IconButton({selected=t}){Glyph(Mark.MORE,Tide,18.dp,"歌曲详情")}
                }
            }
        }
    }
    if(picking)AddFromCatalog(QueueIds.LIMIT-deck.songs.size,{picking=false}){ batch->
        picking=false
        val next=deck.insert(batch,false)
        if(next==null)issue=QueueChange.FULL.hint
        else {
            val start=deck.songs.size
            term="";editing=true;deck=next;undo=null;dirty=true;picked=emptySet()
            scope.launch {state.scrollToItem(start)}
        }
    }
    if(copy)SaveMix(if(filtered) batch else chosen,{copy=false})
    if(discard)AlertDialog(onDismissRequest={discard=false},title={Text("放弃本次编辑？")},
        confirmButton={TextButton({discard=false;dirty=false;editing=false;picked=emptySet();name=mix.title;undo=null;deck=Deck(original)}){Text("放弃")}},
        dismissButton={TextButton({discard=false}){Text("继续编辑")}})
    selected?.let {t->TrackSheet(t,{selected=null},artistPlay=play) {play(batch,t)}}
}

@Composable
internal fun PhoneMixes(close:()->Unit,play:(List<Track>,Track?)->Unit) {
    val c=LocalContext.current
    val rev by ListeningLibrary.revision.collectAsState()
    val lists by produceState(emptyList<Mix>(),rev){value=ListeningLibrary.mixes(c)}
    var creating by remember {mutableStateOf(false)}
    var target by remember {mutableStateOf<Mix?>(null)}
    var deleting by remember {mutableStateOf<Mix?>(null)}
    var error by remember {mutableStateOf("")}
    val scope=rememberCoroutineScope()
    LibrarySheet("手机歌单",close,"手机上的歌单可包含本机、飞牛与在线曲目") {
        Section("共 "+lists.size+" 张","新建"){creating=true}
        if(error.isNotBlank())Small(error,Copper)
        if(lists.isEmpty())Notice("在播放队列中选「存为歌单」，可以一起保存重复曲目和当前顺序。")
        LazyColumn(Modifier.weight(1f)) {
            items(lists,key={it.id}){m->
                Row(Modifier.fillMaxWidth().clickable{target=m}.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Badge(Mark.LIBRARY,Tide,SoftSea,42.dp)
                    Column(Modifier.weight(1f).padding(start=9.dp)) {
                        Strong(m.title,17);Small((if(m.pinned)"已收藏 · " else "")+m.size+" 项")
                    }
                    IconButton({scope.launch {try {ListeningLibrary.pin(c,m)}catch(e:MixConflict){error=issueText(e)}}}){
                        Glyph(Mark.HEART,if(m.pinned)Copper else Quiet,19.dp,if(m.pinned)"取消收藏歌单" else "收藏歌单")
                    }
                    IconButton({deleting=m}){Glyph(Mark.CLOSE,Quiet,17.dp,"移除歌单")}
                }
            }
        }
    }
    if(creating)SaveMix(emptyList(),{creating=false}){created->creating=false;target=created}
    target?.let {m->LocalMixEditor(m,{target=null},play)}
    deleting?.let {m->AlertDialog(onDismissRequest={deleting=null},title={Text("移除「"+m.title+"」？")},
        text={Text("只删除这份手机歌单。音频、其他歌单和飞牛曲库不受影响。")},
        confirmButton={TextButton({scope.launch {
            try{ListeningLibrary.remove(c,m)}catch(e:MixConflict){error=issueText(e)}
            deleting=null
        }}){Text("移除")}},dismissButton={TextButton({deleting=null}){Text("取消")}})}
}

internal fun audioBytes(n:Long):String=when {
    n<1024->n.toString()+" B"
    n<1024*1024->(n/1024).toString()+" KB"
    n<1024L*1024*1024->"%.1f MB".format(n/1048576.0)
    else->"%.2f GB".format(n/1073741824.0)
}
internal fun heardText(ms:Long):String = when {
    ms<60000 ->(ms/1000).toString()+" 秒"
    ms<3600000 -> (ms/60000).toString()+" 分 "+ms/1000%60+" 秒"
    else ->(ms/3600000).toString()+" 小时 "+ms/60000%60+" 分"
}

@Composable
internal fun TrackSheet(original:Track,close:()->Unit,artistPlay:PlaySelection?=null,pairing:Pairing?=null,play:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val rev by ListeningLibrary.revision.collectAsState()
    val song by produceState<CollectionEntry?>(null,original.key,rev){value=ListeningLibrary.lookup(c,original.key)}
    val t=song?.track ?: original
    var editingLabels by remember(t.key){mutableStateOf(false)}
    val history by produceState<TrackHistory?>(null,t.key,rev){value=ListeningLibrary.history(c,t)}
    var save by remember {mutableStateOf(false)}
    var delete by remember {mutableStateOf(false)}
    var copying by remember {mutableStateOf(false)}
    var job by remember {mutableStateOf<Job?>(null)}
    var issue by remember {mutableStateOf("")}
    var artist by remember { mutableStateOf<ArtistRef?>(null) }
    val settingsPairing by remember(c) { SettingsRepository(c).settings.map { it.pairing }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = null)
    val activePairing = pairing ?: settingsPairing
    val favorite = rememberCloudFavorite(activePairing, t)
    val available=song?.offline==true
    fun work(block:suspend ()->Unit) {
        if(copying)return
        copying=true;issue=""
        job=scope.launch {
            try {block()}
            catch(e:CancellationException){issue="已取消";throw e}
            catch(e:Exception){issue=issueText(e)}
            finally {copying=false}
        }
    }
    LibrarySheet("歌曲详情",close,when {
        available->"手机已保存离线副本"
        t.onNas->"飞牛曲库 · 需要连接"
        t.phoneAudio->"手机文件 · 使用系统授权"
        else->"在线版本 · 需要网络"
    }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Cover(t,68.dp)
                Column(Modifier.weight(1f).padding(horizontal=12.dp)){
                    Strong(t.name,20,lines=Int.MAX_VALUE)
                    if(t.artist.isNotBlank())ArtistCreditLinks(t.artist) { artist = ArtistRef(it) }
                    val meta=listOf(t.album,t.provider).filter {it.isNotBlank()}.joinToString(" · ")
                    if(meta.isNotBlank())Small(meta,lines=3)
                    Small(listOf(t.length,if(t.bytes>0)audioBytes(t.bytes) else "").filter {it.isNotBlank()}.joinToString(" · "),Tide)
                }
                IconButton(favorite::toggle, Modifier.semantics {
                    stateDescription = favorite.description
                    if (favorite.readOnly) contentDescription = favorite.action
                }, enabled = favorite.enabled) {
                    if (favorite.readOnly) CloudHeart(23.dp)
                    else Glyph(Mark.HEART, if (favorite.liked) Copper else Quiet, 21.dp,
                        if (favorite.liked) "取消喜欢" else "喜欢")
                }
            }
            PlayActions(t,{close();play()},close)
            val playingFormat by LitzPlayer.format.collectAsState()
            playingFormat?.takeIf { it.key==t.key }?.let { format ->
                PanelBox(color=SoftSea,pad=15) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Strong(format.qualityLabel(),20,Tide,Modifier.weight(1f),lines=2)
                        Small(format.route,Tide)
                    }
                    if(format.fields.isNotEmpty())Small(format.fields.joinToString("  ·  "),Print,lines=3)
                    Small(format.codec+"  ·  "+format.delivery+"  ·  "+if(format.seekable)"支持拖动" else "当前流无法定位",lines=3)
                }
            }
            val credits=listOfNotNull(t.pressing.year.takeIf { it.isNotBlank() },
                t.pressing.credit.takeIf { it.isNotBlank() }?.let { "专辑艺人 "+it },
                t.pressing.disc.takeIf { it.isNotBlank() }?.let { "碟 "+it },
                t.pressing.number.takeIf { it.isNotBlank() }?.let { "第 "+it+" 首" })
            if(credits.isNotEmpty())Small(credits.joinToString("  ·  "),lines=3)
            CollectionButtons(t)
            if (favorite.readOnly && favorite.local) {
                Shortcut(Mark.BOOKMARK, "移出本机收藏", "保留网易云红心", click = favorite.changeLocal)
            }
            Shortcut(Mark.EDIT,"整理歌曲资料","校对歌名、专辑和封面，保留原文件"){editingLabels=true}
            if(issue.isNotBlank())Small(issue,Tide,lines=3)
            Shortcut(Mark.LIBRARY,"加入手机歌单","保留来源，移动设备上的歌曲不会上传"){save=true}
            if(t.onNas || t.phoneAudio) {
                if(available)Shortcut(Mark.CLOSE,"清除手机副本","保留原文件、喜欢与歌单",Copper,SoftOrange){delete=true}
                else if(!copying)Shortcut(Mark.FOLDER,"保存到手机","仅保存有权使用的个人音频，优先离线播放"){
                    work { PhoneAudio.save(c,t){issue="已保存 "+audioBytes(it)};issue="已可离线播放" }
                }
                if(copying)TextButton({job?.cancel()}){Text("停止")}
            }
            history?.let {h->
                PanelBox(color=SoftSea,pad=14) {
                    Strong("听歌记录",17,Tide)
                    Small("本周 "+heardText(h.week)+"  ·  本月 "+heardText(h.month),Print)
                    Small("累计 "+heardText(h.millis),Print)
                    val peak=h.hours.maxOrNull()?.coerceAtLeast(1)?:1L
                    Row(Modifier.fillMaxWidth().height(65.dp).padding(top=7.dp),verticalAlignment=Alignment.Bottom,
                        horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                        h.hours.forEach {v->Box(Modifier.weight(1f).height((3f+v.toFloat()/peak*52f).dp)
                            .background(if(v==0L)Line else Tide,RoundedCornerShape(4.dp)))}
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        listOf("0 时","6 时","12 时","18 时","24 时").forEach {Small(it)}
                    }
                    Small("今天 "+heardText(h.hours.sum())+"  ·  仅记录实际播放时间")
                }
            }
        }
    }
    if(editingLabels) LabelEditor(t) {editingLabels=false}
    if(save)SaveMix(listOf(t),{save=false}){save=false;issue="已保存到「"+it.title+"」"}
    if(delete)AlertDialog(onDismissRequest={delete=false},title={Text("清除离线副本？")},
        text={Text("不会删除手机原文件或飞牛曲库里的音乐。")},
        confirmButton={TextButton({delete=false;work {PhoneAudio.clear(c,t);issue="已清除手机副本"}}){Text("清除")}},
        dismissButton={TextButton({delete=false}){Text("取消")}})
    artist?.let { ref ->
        ArtistTracksSheet(ref,t,activePairing,{artist=null}) { list,start->
            close()
            artistPlay?.invoke(list,start) ?: play()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtistCreditLinks(credit:String,onArtist:(String)->Unit) {
    val names=remember(credit){CreditRules.artists(credit)}
    if(names.isEmpty())return
    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        names.forEach { name ->
            Box(
                Modifier.heightIn(min=48.dp).widthIn(min=48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role=Role.Button,onClickLabel="查看歌手曲目："+name){onArtist(name)}
                    .padding(horizontal=4.dp),
                contentAlignment=Alignment.CenterStart,
            ){Text(name,color=Tide,fontSize=14.sp,lineHeight=20.sp)}
        }
    }
}

private const val ARTIST_PAGE_SIZE=20

private class ArtistSource(val target:MusicTarget) {
    var page by mutableStateOf<ArtistTracksPage?>(null)
    var error by mutableStateOf("")
    var stableId by mutableStateOf<String?>(null)
    var loadingMore by mutableStateOf(false)
    var moreError by mutableStateOf("")
    var shown by mutableIntStateOf(0)
    fun reset() {
        page=null
        error=""
        loadingMore=false
        moreError=""
        shown=0
    }
}

private data class ArtistSourceView(
    val target:MusicTarget,
    val page:ArtistTracksPage?,
    val error:String,
    val loadingMore:Boolean,
    val moreError:String,
    val shown:Int,
)

@Composable
private fun ArtistTracksSheet(
    ref:ArtistRef,current:Track?,pairing:Pairing?,close:()->Unit,play:PlaySelection,
) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val search=remember(c,pairing) { SongSearch(c){q,key->MusicApi.search(pairing,q.term,q.provider,q.kind.api,key)} }
    val sources=remember(ref.name,pairing) { mutableStateListOf(ArtistSource(MusicTarget(MusicScope.PHONE))) }
    var settled by remember(ref.name,pairing) { mutableStateOf(false) }
    val sourceOf: (MusicTarget)->ArtistSource? = { target -> sources.firstOrNull { it.target==target } }
    fun accept(hit:ArtistHit) {
        val source=sourceOf(hit.from) ?: return
        source.error=if(hit.error.isBlank())"" else "暂时不可用"
        source.page=hit.page
        if(hit.page?.stableId!=null)source.stableId=hit.page?.stableId
        source.shown=minOf(ARTIST_PAGE_SIZE,hit.page?.exact?.size ?: 0)
    }
    LaunchedEffect(ref.name,pairing) {
        settled=false
        sources.clear()
        sources.add(ArtistSource(MusicTarget(MusicScope.PHONE)))
        try {
            ArtistTracks.collect(
                listOf(MusicTarget(MusicScope.PHONE)), ref.name,
                lookup = { target,name -> search.artist(target,name) },
                show = { accept(it) },
            )
            val remote=withContext(Dispatchers.IO) {
                ArtistTracks.targets(c,pairing).filterNot { it.scope==MusicScope.PHONE }
            }
            if(remote.isNotEmpty()) {
                val added=remote.map(::ArtistSource)
                sources.addAll(added)
                ArtistTracks.collect(
                    remote, ref.name,
                    lookup = { target,name ->
                        search.artist(target,name,if(target.scope==MusicScope.NAS) ref.stableId else null)
                    },
                    show = { accept(it) },
                )
            }
            settled=true
        } catch(e:CancellationException){throw e}
        catch(_:Exception) {
            sources.forEach { source ->
                if(source.page==null && source.error.isBlank())source.error="暂时不可用"
            }
            settled=true
        }
    }
    fun retry(source:ArtistSource) {
        source.reset()
        scope.launch {
            try {
                val page=withContext(Dispatchers.IO) {
                    search.artist(source.target,ref.name,
                        if(source.target.scope==MusicScope.NAS) source.stableId ?: ref.stableId else null)
                }
                source.page=page
                if(source.target.scope==MusicScope.NAS && page.stableId!=null)source.stableId=page.stableId
                source.shown=minOf(ARTIST_PAGE_SIZE,page.exact.size)
            } catch(e:CancellationException){throw e}
            catch(_:Exception){source.error="暂时不可用"}
        }
    }
    fun showMore(source:ArtistSource) {
        val page=source.page ?: return
        source.shown=minOf(page.exact.size,source.shown+ARTIST_PAGE_SIZE)
    }
    fun loadMore(source:ArtistSource) {
        if(source.loadingMore)return
        val page=source.page ?: return
        val next=page.more ?: return
        source.loadingMore=true
        source.moreError=""
        scope.launch {
            try {
                val extra=withContext(Dispatchers.IO){next()}
                val merged=source.page?.append(extra) ?: extra
                source.page=merged
                source.shown=merged.exact.size
            } catch(e:CancellationException){throw e}
            catch(_:Exception){source.moreError="暂时不可用"}
            finally{source.loadingMore=false}
        }
    }
    val views=sources.map { s->ArtistSourceView(s.target,s.page,s.error,s.loadingMore,s.moreError,s.shown) }
    val allExact=views.flatMap { it.page?.exact.orEmpty() }.distinctBy { it.source to it.key }
    val currentExtra=current?.takeIf { track ->
        track.artistExactCredit(ref.name) && views.none { view ->
            view.page?.exact.orEmpty().any { it.key==track.key && it.source==track.source }
        }
    }
    LibrarySheet("歌手曲目",close,"按来源查看") {
        PanelBox(color=SoftSea,pad=14) {
            Strong(ref.name,19,Tide,Modifier.fillMaxWidth(),lines=Int.MAX_VALUE)
            Small("先显示手机已有曲目，再查已连接的飞牛和网易云；各来源分别显示，互不影响，只列出这次能找到的歌，不代表完整目录。",lines=3)
            if (!settled) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top=6.dp).testTag("artist-tracks-loading"))
            }
            if(allExact.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(top=5.dp),verticalAlignment=Alignment.CenterVertically) {
                    Small(allExact.size.toString()+" 首",Tide,Modifier.weight(1f),lines=1)
                    Button({play(allExact,allExact.first())},Modifier.heightIn(min=48.dp)){Text("播放全部")}
                }
            }
        }
        LazyColumn(Modifier.weight(1f).testTag("artist-tracks-list")) {
            currentExtra?.let { song ->
                item(key="artist-current") {
                    Column(Modifier.padding(top=7.dp)) {
                        Small("当前歌曲",Quiet)
                        ArtistTrackRow(song,"播放当前歌曲 "+song.name) { play(listOf(song),song) }
                    }
                }
            }
            views.forEach { view ->
                val label=view.target.title
                item(key="artist-head-"+label) {
                    Row(Modifier.fillMaxWidth().padding(top=8.dp),verticalAlignment=Alignment.CenterVertically) {
                        Strong(label,16,Tide,Modifier.weight(1f))
                        when {
                            view.error.isNotBlank() -> {
                                Small("暂时不可用",Copper)
                                TextButton(
                                    { sourceOf(view.target)?.let { retry(it) } },
                                    Modifier.heightIn(min=48.dp).semantics { contentDescription="重试"+label },
                                ){Text("重试")}
                            }
                            view.page==null -> Small("查询中…",Quiet)
                            else -> {
                                val total=view.page?.exact?.size ?: 0
                                Small(
                                    when {
                                        total>0 -> if (view.shown<total) "已显示 "+view.shown+" / "+total+" 首" else total.toString()+" 首"
                                        view.page?.possible?.isNotEmpty()==true || view.page?.more!=null -> "没有精确匹配"
                                        else -> "没有找到匹配的曲目"
                                    },
                                    Tide, lines=1,
                                )
                            }
                        }
                    }
                }
                val page=view.page
                if(page!=null && view.error.isBlank()) {
                    val shown=minOf(view.shown,page.exact.size)
                    if(page.exact.isNotEmpty()) {
                        items(page.exact.take(shown),key={"artist-exact-"+label+"-"+it.source+"-"+it.key}) { song ->
                            ArtistTrackRow(song,"播放 "+song.name) { play(page.exact,song) }
                        }
                    }
                    if(view.moreError.isNotBlank()) {
                        item(key="artist-more-error-"+label) {
                            Small("加载更多失败，请稍后重试",Copper,lines=2)
                        }
                    }
                    if(shown<page.exact.size) {
                        item(key="artist-more-local-"+label) {
                            TextButton(
                                { sourceOf(view.target)?.let { showMore(it) } },
                                Modifier.heightIn(min=48.dp),
                            ){Text("显示更多")}
                        }
                    }
                    if(page.more!=null) {
                        item(key="artist-more-remote-"+label) {
                            TextButton(
                                { sourceOf(view.target)?.let { loadMore(it) } },
                                Modifier.heightIn(min=48.dp),
                                enabled=!view.loadingMore,
                            ){Text(if(view.loadingMore)"正在加载…" else "加载更多")}
                        }
                    }
                    if(page.possible.isNotEmpty()) {
                        item(key="artist-possible-head-"+label) {
                            Column(Modifier.padding(top=5.dp)) {
                                Strong("可能匹配",15,Copper)
                                Small("名字相近，未必是同一位歌手；未混入上面的曲目。",lines=2)
                            }
                        }
                        items(page.possible,key={"artist-possible-"+label+"-"+it.source+"-"+it.key}) { song ->
                            ArtistTrackRow(song,"播放可能匹配 "+song.name){play(listOf(song),song)}
                        }
                    }
                }
                item(key="artist-gap-"+label) { Spacer(Modifier.height(6.dp)) }
            }
        }
    }
}

@Composable
private fun ArtistTrackRow(song:Track,playLabel:String,play:()->Unit) {
    Row(
        Modifier.fillMaxWidth().clip(Corners).clickable(onClick=play).padding(vertical=7.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp),
    ) {
        Cover(song,46.dp)
        Column(Modifier.weight(1f)) {
            Strong(song.name,16,lines=2)
            Small(
                listOf(song.artist,song.album,song.searchSourceLabel())
                    .filter { it.isNotBlank() }.distinct().joinToString(" · "),
                lines=2,
            )
            if(song.soundInfo().isNotBlank())Small(song.soundInfo(),Tide,lines=1)
        }
        Glyph(Mark.PLAY,Tide,18.dp,playLabel)
    }
}

@Composable
internal fun ListeningShelf(initial:MusicView,close:()->Unit,play:(List<Track>,Track?)->Unit,pairing:Pairing?=null) {
    val c=LocalContext.current
    var view by remember {mutableStateOf(initial)}
    var term by remember {mutableStateOf("")}
    val rev by ListeningLibrary.revision.collectAsState()
    var selected by remember {mutableStateOf<Track?>(null)}
    var folders by remember {mutableStateOf(false)}
    var mix by remember {mutableStateOf(false)}
    val songs by produceState(emptyList<CollectionEntry>(),view,term,rev){
        if(term.isNotEmpty())delay(160)
        value=ListeningLibrary.entries(c,view,term)
    }
    val tracks=remember(songs){songs.map {it.track}}
    val copies = rememberCloudCopies(view == MusicView.FAVORITES && tracks.any { it.source == "netease" })
    fun listen(first: Track? = null) {
        val queue = cloudPlayback(tracks, copies)
        play(queue, queue.getOrNull(tracks.indexOfFirst { it === first }))
    }
    val state=rememberLazyListState()
    LaunchedEffect(view,term){state.scrollToItem(0)}
    LibrarySheet("我的音乐",close,"手机资料库 · "+songs.size+" 首") {
        LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            items(MusicView.entries,key={it.name}) {option->
                FilterChip(view==option,{view=option;term=""},label={Text(option.title)})
            }
        }
        OutlinedTextField(term,{term=it.take(100)},Modifier.fillMaxWidth(),singleLine=true,
            placeholder={Text("查歌名、专辑或歌手")},shape=RoundedCornerShape(18.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
            Button({listen()},enabled=tracks.isNotEmpty()){Text("播放全部")}
            TextButton({mix=true},enabled=tracks.isNotEmpty()){Text("存为歌单")}
            TextButton({folders=true}){Text("文件夹与空间")}
        }
        if(view==MusicView.FREQUENT)Small("按最近 30 天的有效播放时长排序",Tide)
        if(songs.isEmpty())Notice(when(view){
            MusicView.COPIED->"打开手机或飞牛的歌曲详情，点「保存到手机」后会出现在这里。"
            MusicView.LOCAL->"在「文件夹与空间」授权文件夹。原件始终由你保管。"
            MusicView.FAVORITES->"点播放页或详情里的心形按钮，收藏喜欢的歌曲。"
            else->"这里暂时没有匹配曲目。"
        })
        LazyColumn(Modifier.weight(1f),state=state) {
            items(songs,key={it.track.key}) {item->
                val t=item.track
                Row(Modifier.fillMaxWidth().clickable {listen(t)}.padding(vertical=8.dp),
                    horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Cover(t,46.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name,16)
                        Small(listOfNotNull(t.artist.ifBlank {t.provider},
                            if(item.offline)"已离线" else if(t.onNas || copies?.match(t) != null)"飞牛" else if(t.phoneAudio)"文件" else "在线",
                            if(view==MusicView.FREQUENT)heardText(item.millis) else t.length).joinToString(" · "),lines=1)
                    }
                    IconButton({selected=t}){Glyph(Mark.MORE,Tide,19.dp,"详情 "+t.name)}
                }
            }
        }
    }
    if(mix)SaveMix(tracks,{mix=false})
    if(folders)MusicFolders {folders=false}
    selected?.let {t->TrackSheet(t,{selected=null},artistPlay=play,pairing=pairing){play(tracks,t)}}
}

@Composable
internal fun MusicFolders(close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val tick by ListeningLibrary.revision.collectAsState()
    var revision by remember {mutableIntStateOf(0)}
    val roots by produceState(emptyList<Pair<String,String>>(),tick){value=ListeningLibrary.folders(c)}
    val space by produceState<MusicSpace?>(null,revision,tick){value=PhoneAudio.space(c)}
    var busy by remember {mutableStateOf(false)}
    var job by remember {mutableStateOf<Job?>(null)}
    var message by remember {mutableStateOf("")}
    var target by remember {mutableStateOf<Pair<String,String>?>(null)}
    fun run(block:suspend ()->String){
        if(busy)return
        busy=true;message="正在读取…"
        job=scope.launch {
            try {message=block()}
            catch(e:CancellationException){message="已停止，已完成的索引仍可用";throw e}
            catch(e:Exception){message=issueText(e)}
            finally {busy=false;revision++}
        }
    }
    fun scan(uri:Uri){
        run {
            val report=PhoneAudio.scan(c,uri){message="已读取 "+it+" 首"}
            report.label+" · 已索引 "+report.added+" 首，跳过 "+report.skipped+
                if(report.limited)"。已达单次扫描上限，可分选子目录" else ""
        }
    }
    val folder=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){if(it!=null)scan(it)}
    val files=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){values->
        if(values.isNotEmpty())run {"已添加 "+PhoneAudio.readDocuments(c,values).size+" 首"}
    }
    var manage by remember { mutableStateOf(false) }
    LibrarySheet("文件夹与空间",close,"读取已授权的音频和同名 LRC、YRC、TTML") {
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            item {
                PanelBox(color=SoftSea,pad=16) {
                    Small("离线副本",Tide)
                    Strong(space?.let {audioBytes(it.copies)}?:"…",26,Tide)
                    Small("封面缓存 "+audioBytes(space?.covers?:0)+"  ·  可用 "+audioBytes(space?.free?:0))
                    TextButton({manage=true}){Text("管理离线歌曲")}
                    TextButton({run {PhoneAudio.clearCovers(c);"已清理封面，原音频保持不变"}},enabled=!busy){Text("清理封面")}
                }
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button({folder.launch(null)},enabled=!busy){Text("授权文件夹")}
                    FilledTonalButton({files.launch(arrayOf("audio/*"))},enabled=!busy){Text("添加音频")}
                    if(busy)TextButton({job?.cancel()}){Text("停止")}
                }
                if(message.isNotBlank())Small(message,Tide,lines=4)
                Small("重新授权时请选回原文件夹。按需扫描子目录，不在后台轮询。移除授权后仍可使用已保存的副本。",lines=4)
            }
            items(roots,key={it.first}) {row->
                PanelBox(pad=14){
                    Strong(row.second,16)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton({scan(Uri.parse(row.first))},enabled=!busy){Text("扫描更新")}
                        TextButton({folder.launch(Uri.parse(row.first))},enabled=!busy){Text("重新授权")}
                        TextButton({target=row},enabled=!busy){Text("移除授权")}
                    }
                }
            }
        }
    }
    if(manage) OfflinePanel(null) {manage=false;run {"已刷新离线用量"}}
    target?.let {row->AlertDialog(onDismissRequest={target=null},title={Text("停止访问「"+row.second+"」？")},
        text={Text("仅移除本应用的目录访问权限，不删除原文件。其他使用同一授权的功能也可能需要重新选择目录。")},
        confirmButton={TextButton({
            target=null;run {
                val tree=Uri.parse(row.first)
                if(c.contentResolver.persistedUriPermissions.any {it.uri==tree && it.isReadPermission})
                    c.contentResolver.releasePersistableUriPermission(tree,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                ListeningLibrary.forgetFolder(c,row.first)
                "已移除授权"
            }
        }){Text("确认移除")}},dismissButton={TextButton({target=null}){Text("取消")}})}
}
