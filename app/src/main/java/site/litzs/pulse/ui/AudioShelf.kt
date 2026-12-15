package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

private data class EpisodeList(val mix:Mix,val tracks:List<Track>,val continueAt:Int?,val offset:Long)

@Composable
internal fun AudioShelf(close:()->Unit) {
    val c=LocalContext.current
    if(!AudioBooks.enabled(c)) {
        LibrarySheet("有声书",close){Notice("启用音乐库后可在这里按集续听。")}
        return
    }
    val scope=rememberCoroutineScope()
    val revision by AudioBooks.revision.collectAsState()
    val marked=remember(revision){AudioBooks.ids(c)}
    var picking by remember {mutableStateOf(marked.isEmpty())}
    var current by remember {mutableStateOf<EpisodeList?>(null)}
    var removing by remember {mutableStateOf<Mix?>(null)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    var reload by remember {mutableIntStateOf(0)}
    val lists by produceState<List<Mix>?>(null,reload) {
        try {value=ListeningLibrary.mixes(c)}
        catch(e:CancellationException){throw e}
        catch(_:Exception){error="暂时无法读取手机歌单，请重试";value=emptyList()}
    }
    fun up() {
        error=""
        when {
            current!=null->current=null
            picking && marked.isNotEmpty()->picking=false
            else->close()
        }
    }
    fun start(edition:EpisodeList,i:Int,ms:Long) {
        val change=LitzPlayer.listen(c,edition.mix,edition.tracks,i,ms)
        if(change.accepted)close() else error=change.hint
    }
    fun open(m:Mix,play:Boolean) {
        if(busy)return
        busy=true
        error=""
        scope.launch {
            try {
                val point=AudioBooks.point(c,m.id)?.takeUnless {it.finished}
                val edition=withContext(Dispatchers.IO){
                    val items=ListeningLibrary.tracks(c,m)
                    EpisodeList(m,items,point?.resolve(m,items),point?.position?:0)
                }
                if(edition.tracks.isEmpty())error="这本有声书还没有章节。请先在音乐库添加曲目。"
                else if(point!=null && edition.continueAt==null) {
                    current=edition
                    error="歌单已修改，原录音被移除或有重复。请重新选集。"
                } else if(play)start(edition,edition.continueAt?:0,edition.offset)
                else current=edition
            }catch(e:CancellationException){throw e}
            catch(_:MixConflict){error="歌单有改动，已更新列表，请重新选择";reload++}
            catch(_:Exception){error="暂时无法读取这份歌单，请重试"}
            finally{busy=false}
        }
    }
    val edition=current
    val all=lists
    val visible=remember(all,picking,marked){all.orEmpty().filter {picking || it.id in marked}}
    LibrarySheet(edition?.mix?.title?:if(picking)"从手机歌单选择" else "有声书",::up,
        when {edition!=null->"共 "+edition.tracks.size+" 集 · 选集后顺序播放"
            picking->"指定一张歌单作为一本书"
            else->"共 "+visible.size+" 本 · 续听位置保存在本机"}) {
        if(all==null || busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(error.isNotBlank())Notice(error,true)
        if(edition!=null) {
            EpisodePicker(edition,::up){i,ms->start(edition,i,ms)}
            return@LibrarySheet
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Strong(if(picking)"手机歌单" else "我的有声书",17,Tide,Modifier.weight(1f))
            TextButton({error="";picking=!picking;reload++}){Text(if(picking)"查看已添加" else "添加歌单")}
        }
        if(picking)Small("先在音乐库把本机、飞牛或在线音频存为手机歌单。加入书房不会复制文件。",lines=3)
        else Small("续听将替换当前队列，可在音乐库撤销。编辑播放队列会暂停记录本书进度。",lines=3)
        if(all!=null && visible.isEmpty()) {
            Notice(if(picking)"还没有手机歌单。请到音乐库，在播放队列里选择「存为歌单」。"
                else "还没有有声书。用右上角的「添加歌单」选择想听的作品。")
            if(error.isNotBlank())TextButton({error="";reload++}){Text("重试")}
        }
        key(picking) {
            LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(vertical=10.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                items(visible,key={it.id}){m->
                    val included=m.id in marked
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Paper).padding(14.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            AlbumPrint(m.title.hashCode(),Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)))
                            Column(Modifier.weight(1f)) {
                                Strong(m.title,17,lines=2)
                                val point=remember(m,revision,edition){AudioBooks.point(c,m.id)}
                                val status=when {
                                    picking && included->"已加入"
                                    picking || point==null->""
                                    point.version!=m.version->"歌单有改动"
                                    point.finished->"已听完"
                                    else->"第 "+(point.episode+1)+" 集 · "+point.elapsed
                                }
                                Small(listOf(m.size.toString()+" 集",status).filter {it.isNotEmpty()}.joinToString("  ·  "),lines=2)
                            }
                            if(picking)TextButton({
                                AudioBooks.mark(c,m.id,true)
                                picking=false
                                error=""
                            },enabled=!included && m.size>0){Text(if(included)"已添加" else "加入")}
                        }
                        if(!picking) {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top=6.dp),
                                horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                ContinueBook(m,busy){open(m,true)}
                                TextButton({open(m,false)},enabled=!busy && m.size>0){Text("选集")}
                                TextButton({removing=m},enabled=!busy){Text("移出书房")}
                            }
                        }
                    }
                }
            }
        }
    }
    removing?.let {mix->
        AlertDialog(onDismissRequest={removing=null},title={Text("移出「"+mix.title+"」？")},
            text={Text("将清除这本书的本机续听位置，保留手机歌单、原始音频和正在播放的队列。")},
            confirmButton={TextButton({AudioBooks.mark(c,mix.id,false);removing=null}){Text("确认移出")}},
            dismissButton={TextButton({removing=null}){Text("取消")}})
    }
}

@Composable
private fun ContinueBook(m:Mix,busy:Boolean,open:()->Unit){
    val c=LocalContext.current
    val stream=LitzPlayer.state.collectAsState()
    val status by remember(m) {derivedStateOf {
        val d=stream.value
        if(d.bookMix?.let {it.id==m.id && it.version==m.version}==true &&
            !d.ended && d.error.isBlank() && d.failure==PlaybackIssue.NONE) {
            when {d.loading->1;d.playing->2;else->3}
        } else 0
    }}
    val playing=status>0
    val point=remember(m,playing){AudioBooks.point(c,m.id)}
    val label=when {
        status==1->"正在准备"
        status==2->"暂停"
        playing->"继续播放"
        point==null->"开始听"
        point.finished->"重听"
        else->"续听"
    }
    FilledTonalButton({if(playing)LitzPlayer.toggle(c) else open()},
        enabled=!busy && m.size>0 && status!=1){ Text(label) }
}

@Composable
private fun ColumnScope.EpisodePicker(edition:EpisodeList,up:()->Unit,select:(Int,Long)->Unit) {
    var term by remember {mutableStateOf("")}
    val selected=edition.continueAt
    val tracks=edition.tracks
    val matches by produceState<List<Int>?>(null,term,edition) {
        value=withContext(Dispatchers.Default) {
            val text=term.trim()
            tracks.indices.filter {text.isEmpty() || (it+1).toString()==text || tracks[it].name.contains(text,true)}
        }
    }
    val visible=matches
    Row(verticalAlignment=Alignment.CenterVertically) {
        IconButton(up){Glyph(Mark.BACK,Tide,21.dp,"返回有声书")}
        OutlinedTextField(term,{term=it.take(80)},Modifier.weight(1f),singleLine=true,
            placeholder={Text("按集数或名称查找")},shape=RoundedCornerShape(18.dp))
    }
    Small("选集后将替换当前播放队列。",lines=2)
    if(visible==null)LinearProgressIndicator(Modifier.fillMaxWidth())
    else if(visible.isEmpty())Notice("没有匹配的章节")
    else key(visible) {
        val state=rememberLazyListState(if(term.isBlank())selected?:0 else 0)
        LazyColumn(Modifier.weight(1f),state=state) {
            items(visible,key={it}) {i->
                val t=tracks[i]
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(if(i==selected)SoftSea else Panel)
                    .clickable {select(i,if(i==selected)edition.offset else 0)}
                    .padding(12.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Strong((i+1).toString(),15,Tide)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name,16,lines=2)
                        Small(if(i==selected)"从上次位置续听" else t.subtitle,lines=2)
                    }
                    if(i==selected)TextButton({select(i,0)}){Text("从头听")}
                    else if(t.length.isNotBlank())Small(t.length)
                }
            }
        }
    }
}
