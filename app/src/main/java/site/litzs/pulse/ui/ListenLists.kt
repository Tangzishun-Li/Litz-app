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
    var busy by remember {mutableStateOf(false)}
    var discard by remember {mutableStateOf(false)}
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
    val items=remember(deck,term,editing){
        if(editing || term.isBlank())deck.songs.indices.toList()
        else deck.songs.indices.filter {(deck.songs[it].name+" "+deck.songs[it].subtitle).contains(term,true)}
    }
    LaunchedEffect(version) {
        busy=true
        try {
            mix=ListeningLibrary.mixes(c).first {it.id==mix.id}
            original=ListeningLibrary.tracks(c,mix)
            deck=Deck(original)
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
                original=deck.songs;editing=false;dirty=false;picked=emptySet();issue=""
            }catch(e:CancellationException){throw e}
            catch(e:Exception){issue=issueText(e)}
            finally{busy=false}
        }
    }
    val audioRevision by AudioBooks.revision.collectAsState()
    val attached=remember(mix.id,audioRevision){mix.id in AudioBooks.ids(c)}
    fun up(){if(dirty)discard=true else if(editing){editing=false;picked=emptySet()}else close()}
    LibrarySheet(if(editing)"编辑手机歌单" else mix.title,::up,"手机 · "+deck.songs.size+" 项 · 版本 "+mix.version) {
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(issue.isNotBlank())Notice(issue,true)
        if(editing)OutlinedTextField(name,{name=it.take(80);dirty=true},Modifier.fillMaxWidth(),enabled=!busy,label={Text("歌单名称")},singleLine=true)
        else if(deck.songs.size>8)OutlinedTextField(term,{term=it.take(80)},Modifier.fillMaxWidth(),placeholder={Text("筛选歌曲、专辑、歌手")},singleLine=true)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)){
            if(editing) {
                FilledTonalButton(::save,enabled=!busy && name.isNotBlank()){Text("保存")}
                TextButton({picked=if(picked.size==deck.ids.size)emptySet() else deck.ids.toSet()}){Text(if(picked.size==deck.ids.size)"取消全选" else "全选")}
                TextButton({
                    deck=Deck(deck.songs.filterIndexed {i,_->deck.ids[i] !in picked})
                    dirty=true;picked=emptySet()
                },enabled=!busy && picked.isNotEmpty()){Text("移除 "+picked.size)}
                TextButton({version++},enabled=!busy){Text("重新加载")}
            } else {
                Button({play(deck.songs,null)},enabled=deck.track!=null){Text("播放全部")}
                TextButton({issue=LitzPlayer.append(c,deck.songs).hint},enabled=deck.track!=null){Text("加到队尾")}
                TextButton({editing=true;term=""},enabled=!busy){Text("编辑")}
                if(!attached && AudioBooks.enabled(c))TextButton({AudioBooks.mark(c,mix.id,true)},
                    enabled=!busy && deck.track!=null){Text("放入有声书")}
            }
            TextButton({copy=true},enabled=chosen.isNotEmpty()){Text("另存"+if(picked.isNotEmpty())"选中" else "副本")}
        }
        if(attached && AudioBooks.enabled(c) && !editing)Small("已放入书房的有声书组。在书房里可以按集续听或移出。",Tide,lines=3)
        if(editing)Small("长按序号拖动排序。移除只影响这份歌单，保存前可以放弃改动。",lines=3)
        if(!busy && items.isEmpty())Small("这里还没有曲目，在歌曲详情或播放队列中可添加。")
        // Compose can ask for a key from the previous measurement while a removal
        // is being animated. Capture the same immutable edition as the row indices.
        val visible=deck
        LazyColumn(Modifier.weight(1f),state=state,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            items(items,key={visible.ids[it]}) {i->
                val t=visible.songs[i]
                val id=visible.ids[i]
                fun toggle(){picked=if(id in picked)picked-id else picked+id}
                Row(Modifier.fillMaxWidth().animateItem()
                    .background(if(target==i)SoftOrange else if(id in picked)SoftSea else Panel,RoundedCornerShape(14.dp))
                    .clickable(enabled=!busy){if(editing)toggle() else play(visible.songs,t)}.padding(vertical=5.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    if(editing) {
                        Box(Modifier.size(45.dp).pointerInput(id,visible.ids,busy) {
                            detectDragGesturesAfterLongPress(onDragStart={start->
                                val at=state.layoutInfo.visibleItemsInfo.firstOrNull {it.key==id}
                                y=(at?.offset?:0)+start.y;target=i
                            },onDragCancel={target=-1},onDragEnd={
                                if(!busy && deck===visible && target in visible.ids.indices && target!=i) {deck=visible.move(i,target);dirty=true}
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
                    } else Cover(t,43.dp)
                    Column(Modifier.weight(1f).padding(horizontal=8.dp)) {
                        Strong(t.name,16);Small(t.subtitle,lines=1)
                    }
                    if(editing)Checkbox(id in picked,{toggle()})
                    else IconButton({selected=t}){Glyph(Mark.MORE,Tide,18.dp,"歌曲详情")}
                }
            }
        }
    }
    if(copy)SaveMix(chosen,{copy=false})
    if(discard)AlertDialog(onDismissRequest={discard=false},title={Text("放弃本次编辑？")},
        confirmButton={TextButton({discard=false;dirty=false;editing=false;picked=emptySet();name=mix.title;deck=Deck(original)}){Text("放弃")}},
        dismissButton={TextButton({discard=false}){Text("继续编辑")}})
    selected?.let {t->TrackSheet(t,{selected=null}) {play(deck.songs,t)}}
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
internal fun TrackSheet(t:Track,close:()->Unit,play:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val rev by ListeningLibrary.revision.collectAsState()
    val song by produceState<CollectionEntry?>(null,t.key,rev){value=ListeningLibrary.lookup(c,t.key)}
    val history by produceState<TrackHistory?>(null,t.key,rev){value=ListeningLibrary.history(c,t)}
    var save by remember {mutableStateOf(false)}
    var delete by remember {mutableStateOf(false)}
    var copying by remember {mutableStateOf(false)}
    var job by remember {mutableStateOf<Job?>(null)}
    var issue by remember {mutableStateOf("")}
    val liked=song?.liked==true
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
                    Strong(t.name,20,lines=2);Small(t.subtitle,lines=3)
                    Small(listOf(t.length,if(t.bytes>0)audioBytes(t.bytes) else "").filter {it.isNotBlank()}.joinToString(" · "),Tide)
                }
                IconButton({work {ListeningLibrary.like(c,t,!liked)}}){Glyph(Mark.HEART,if(liked)Copper else Quiet,21.dp,if(liked)"取消喜欢" else "喜欢")}
            }
            PlayActions(t,{close();play()},close)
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
    if(save)SaveMix(listOf(t),{save=false}){save=false;issue="已保存到「"+it.title+"」"}
    if(delete)AlertDialog(onDismissRequest={delete=false},title={Text("清除离线副本？")},
        text={Text("不会删除手机原文件或飞牛曲库里的音乐。")},
        confirmButton={TextButton({delete=false;work {PhoneAudio.clear(c,t);issue="已清除手机副本"}}){Text("清除")}},
        dismissButton={TextButton({delete=false}){Text("取消")}})
}

@Composable
internal fun ListeningShelf(initial:MusicView,close:()->Unit,play:(List<Track>,Track?)->Unit) {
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
            Button({play(tracks,null)},enabled=tracks.isNotEmpty()){Text("播放全部")}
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
                Row(Modifier.fillMaxWidth().clickable {play(tracks,t)}.padding(vertical=8.dp),
                    horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Cover(t,46.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name,16)
                        Small(listOfNotNull(t.artist.ifBlank {t.provider},
                            if(item.offline)"已离线" else if(t.onNas)"飞牛" else if(t.phoneAudio)"文件" else "在线",
                            if(view==MusicView.FREQUENT)heardText(item.millis) else t.length).joinToString(" · "),lines=1)
                    }
                    IconButton({selected=t}){Glyph(Mark.MORE,Tide,19.dp,"详情 "+t.name)}
                }
            }
        }
    }
    if(mix)SaveMix(tracks,{mix=false})
    if(folders)MusicFolders {folders=false}
    selected?.let {t->TrackSheet(t,{selected=null}){play(tracks,t)}}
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
    LibrarySheet("文件夹与空间",close,"只读取你授权的媒体和同名 LRC 歌词") {
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            item {
                PanelBox(color=SoftSea,pad=16) {
                    Small("离线副本",Tide)
                    Strong(space?.let {audioBytes(it.copies)}?:"…",26,Tide)
                    Small("封面缓存 "+audioBytes(space?.covers?:0)+"  ·  可用 "+audioBytes(space?.free?:0))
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

@Composable
internal fun ListeningHome(open:(MusicView)->Unit,mixes:()->Unit,folders:()->Unit,player:()->Unit,
                           play:(List<Track>,Track?)->Unit) {
    val c=LocalContext.current
    val rev by ListeningLibrary.revision.collectAsState()
    val recent by produceState(emptyList<CollectionEntry>(),rev){value=ListeningLibrary.entries(c,MusicView.RECENT,limit=10)}
    val localLists by produceState(emptyList<Mix>(),rev){value=ListeningLibrary.mixes(c)}
    var chosenMix by remember {mutableStateOf<Mix?>(null)}
    chosenMix?.let {m->LocalMixEditor(m,{chosenMix=null},play)}
    val current by LitzPlayer.state.collectAsState()
    val song=current.track
    if(song!=null){
        Row(Modifier.fillMaxWidth().clip(Corners).background(Navy).clickable(onClick=player).padding(16.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            Cover(song,68.dp)
            Column(Modifier.weight(1f)) {
                Small(if(current.playing)"正在播放" else "继续听",Foam)
                Strong(song.name,20,Color.White)
                Small(song.subtitle,Cloud,lines=1)
            }
            Tool(if(current.playing)Mark.PAUSE else Mark.PLAY,"控制播放",Navy,Foam){LitzPlayer.toggle(c)}
        }
        Spacer(Modifier.height(11.dp))
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf(Triple(Mark.HEART,"我喜欢",{open(MusicView.FAVORITES)}),
            Triple(Mark.LIBRARY,"手机歌单",mixes),
            Triple(Mark.FOLDER,"手机文件",{open(MusicView.LOCAL)}),
            Triple(Mark.CLOCK,"最近常听",{open(MusicView.FREQUENT)})).forEachIndexed {i,(icon,label,click)->
            Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(Panel).clickable{click()}
                .padding(vertical=12.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                Glyph(icon,when(i){0->Copper;1->Plum;else->Tide},22.dp)
                Spacer(Modifier.height(5.dp))
                Text(label,fontSize=13.sp,color=Print,maxLines=1)
            }
        }
    }
    Spacer(Modifier.height(5.dp))
    if(localLists.isNotEmpty()) {
        Section("我的歌单","全部",mixes)
        LazyRow(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            items(localLists.take(10),key={it.id}) {list->
                Row(Modifier.width(175.dp).clip(RoundedCornerShape(16.dp)).background(Panel)
                    .clickable {chosenMix=list}.padding(10.dp),
                    horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Box(Modifier.size(52.dp).clip(RoundedCornerShape(11.dp)),contentAlignment=Alignment.Center) {
                        AlbumPrint(list.title.hashCode(),Modifier.fillMaxSize())
                        Box(Modifier.fillMaxSize().background(Navy.copy(.26f)))
                        Glyph(if(list.pinned)Mark.HEART else Mark.MUSIC,Color.White,20.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Strong(list.title,15,lines=1)
                        Small(list.size.toString()+" 首",lines=1)
                    }
                }
            }
        }
    }
    if(recent.isNotEmpty()) {
        Section("最近听过","全部"){open(MusicView.RECENT)}
        val songs=remember(recent){recent.map {it.track}}
        LazyRow(horizontalArrangement=Arrangement.spacedBy(11.dp)) {
            items(songs,key={it.key}){t->
                Column(Modifier.width(98.dp).clickable {play(songs,t)}) {
                    Cover(t,98.dp);Spacer(Modifier.height(5.dp))
                    Strong(t.name,14);Small(t.artist.ifBlank {t.provider},lines=1)
                }
            }
        }
    } else {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            TextButton({open(MusicView.NEW)},modifier=Modifier.weight(1f)){Text("最近添加")}
            TextButton(folders){Text("授权文件夹与管理空间")}
        }
    }
}
