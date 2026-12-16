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

import androidx.compose.foundation.text.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag

private class SearchFrame(val page:MusicPage,val state:LazyListState=LazyListState())

@Composable
internal fun MusicFinder(pairing:Pairing?,close:()->Unit,version:Track?=null,
                         initial:Pair<MusicScope,MusicPage>?=null,cloudPlaylists:Boolean=false,
                         play:(List<Track>,Track?)->Unit) {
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
        version != null -> "选择版本"
        cloudPlaylists && zone == MusicScope.ONLINE && type == SongKind.MIX &&
            Track.origins.keys.elementAt(source) == "netease" -> "搜索网易云歌单"
        else -> "搜索音乐"
    }
    val songs=remember(rows,version) {if(version==null)rows else musicVersionOrder(version,rows)}
    fun task(run:suspend ()->Unit) {
        if(busy)return
        focus.clearFocus()
        issue="";busy=true
        scope.launch {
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
            pages[zone]=listOf(SearchFrame(result))
            filter=if(zone==MusicScope.ONLINE && type==SongKind.ARTIST && result.groups.any {it.kind==type})type else null
        }
    }
    fun up() {
        if(stack.size>1 && !busy) {pages[zone]=stack.dropLast(1);issue="";filter=null}
        else close()
    }
    fun open(group:MusicGroup) {
        task {
            val result=withContext(Dispatchers.IO){group.open()}
            pages[zone]=stack+SearchFrame(result)
            filter=null
        }
    }
    fun switch(t:Track,keep:Boolean) {
        candidate=null
        val now=LitzPlayer.state.value
        if(now.currentId!=current || now.track?.key!=version?.key) {
            issue="当前曲目已经改变，请返回播放器重新选择"
            return
        }
        LitzPlayer.replaceTrack(c,t,if(keep)now.position else 0)
        close()
    }
    LaunchedEffect(Unit){if(version!=null)submit()}
    LibrarySheet(if(nested)page?.heading?:title else title,::up,
        if(version!=null)"当前 · "+version.name+"  "+version.artist
        else if(nested)zone.label+"  ·  点击返回上一层" else "仅在点搜索后向选定的服务发送关键词") {
        if(nested) {
            TextButton(::up,enabled=!busy){Glyph(Mark.BACK,Tide,18.dp);Text("返回 "+(stack.getOrNull(stack.size-2)?.page?.heading?.take(14)?:"搜索结果"))}
        } else {
            Options(zones.map {it.label},zone.ordinal){i->
                if(!busy){zone=zones[i];issue="";filter=null}
            }
            OutlinedTextField(term,{term=it.take(72)},Modifier.fillMaxWidth().testTag("music-finder-query"),
                singleLine=true,shape=Corners,placeholder={Text("歌名、歌手、专辑或歌单")},
                trailingIcon={Tool(Mark.SEARCH,"在"+zone.label+"搜索",Color.White,Navy,::submit)},
                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),keyboardActions=KeyboardActions(onSearch={submit()}))
            if(zone==MusicScope.ONLINE) {
                if(version==null)Options(SongKind.entries.map {it.label},type.ordinal){if(!busy)type=SongKind.entries[it]}
                Options(Track.origins.values.toList(),source){if(!busy)source=it}
                if(type==SongKind.ARTIST)Small("在线歌手按本次歌曲结果和平台归类。选择平台后请点搜索。",lines=2)
            }else if(zone==MusicScope.NAS) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Small("使用当前飞牛连接",modifier=Modifier.weight(1f))
                    TextButton({setup=true},enabled=!busy){Text("连接设置")}
                }
            }
        }
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(issue.isNotBlank())Notice(issue,true)
        if(frame==null || page==null){
            if(!busy && issue.isBlank())PanelBox(color=SoftSea,pad=17) {
                Strong(when(zone) {MusicScope.PHONE->"从手机开始";MusicScope.NAS->"搜索自己的曲库";else->"按平台发现音乐"},18,Tide)
                Small(when(zone) {
                    MusicScope.PHONE->"手机文件、离线副本和本机歌单都能搜。留空可浏览全部。"
                    MusicScope.NAS->"支持按歌手打开专辑，再进入歌曲。未连接时仍可切回手机查看结果。"
                    MusicScope.ONLINE->"搜索之前可以更换平台与类型。切换到这里不会自动发送关键词。"
                },lines=4)
            }
        }else{
            if(groups.isNotEmpty()){
                val types=listOf(null)+SongKind.entries.filter {if(it==SongKind.TRACK)songs.isNotEmpty() else it in categories}
                Options(types.map {it?.label?:"全部"},types.indexOf(filter).coerceAtLeast(0)){i->
                    filter=types[i];scope.launch {frame.state.scrollToItem(0)}
                }
            }
            LazyColumn(Modifier.weight(1f),state=frame.state,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                item {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Small((if(nested)zone.label else page.heading.ifBlank {"手机"})+"  ·  "+songs.size+" 首",modifier=Modifier.weight(1f))
                        if(version==null && songs.isNotEmpty()) {
                            TextButton({save=true}){Text("存为歌单")}
                            FilledTonalButton({play(songs,null)}){Text("播放全部")}
                        }
                    }
                }
                if(page.size==0)item {Small(if(version!=null)"这里没有匹配版本，可换一个范围或关键词。" else "没有找到匹配的曲目或歌单。")}
                categories.forEach { (category,items)->
                    if(filter==null || filter==category) {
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
                if(filter==null || filter==SongKind.TRACK) {
                    if(songs.isNotEmpty() && groups.isNotEmpty())item {Strong("歌曲",16,Tide)}
                    itemsIndexed(songs) {_,t->
                        val same=version!=null && version.key==t.key
                        Row(Modifier.fillMaxWidth().clip(Corners).clickable(enabled=!busy && !same){
                            if(version==null)play(songs,t) else candidate=t
                        }.padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            Cover(if(zone==MusicScope.PHONE)t.copy(cover="") else t,47.dp)
                            Column(Modifier.weight(1f)) {
                                Strong(t.name,16,if(same)Tide else Print)
                                Small(t.subtitle,lines=2)
                                if(t.soundInfo().isNotBlank())Small(t.soundInfo(),Tide,lines=1)
                            }
                            if(version!=null)Small(when {
                                same->"当前"
                                t.sameRecording(version)->"可接续"
                                else->"核对版本"
                            },if(same || t.sameRecording(version))Tide else Copper)
                            else IconButton({detail=t}){Glyph(Mark.MORE,Tide,19.dp,"歌曲详情")}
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
    if(setup)MusicPreferences {setup=false}
    if(save)SaveMix(songs,{save=false})
    detail?.let {t->TrackSheet(t,{detail=null}){play(songs,t)}}
    candidate?.let {t->
        val matched=version!=null && version.sameRecording(t)
        AlertDialog(onDismissRequest={candidate=null},title={Text(if(matched)"接续这个版本？" else "请核对歌手和时长")},
            text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Strong(t.name);Small(t.subtitle,lines=3);Small(t.soundInfo())
                Small(if(matched)"保留队列和当前进度，也可以从头听。"
                    else "歌手、标题或时长存在差异，或资料不完整。只替换当前这一项，从头播放。",lines=4)
            }},confirmButton={TextButton({switch(t,matched)}){Text(if(matched)"继续原进度" else "确认从头听")}},
            dismissButton={Row{
                TextButton({candidate=null}){Text("取消")}
                if(matched)TextButton({switch(t,false)}){Text("从头听")}
            }})
    }
}
