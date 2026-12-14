package site.litzs.pulse.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.digest

internal suspend fun localSongs(c:Context,uris:List<Uri>)=withContext(Dispatchers.IO) {
    val resolver=c.contentResolver
    uris.distinct().take(1000).mapNotNull { uri ->
        ensureActive()
        if (uri.scheme!="content") return@mapNotNull null
        runCatching {
            runCatching { resolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if(it.moveToFirst()) it.getString(0) else null
            }?.substringBeforeLast('.')?.take(160).orEmpty().ifBlank { "本地音频" }
            Track(digest(uri.toString()),name,"","","本机",0,"song","","",0,"",uri.toString())
        }.getOrNull()
    }
}

private fun clockText(value:Long):String {
    val time=value.coerceAtLeast(0)/1000
    return if(time<3600) "%d:%02d".format(time/60,time%60)
    else "%d:%02d:%02d".format(time/3600,time/60%60,time%60)
}

@Composable
internal fun PlayActions(t:Track, play:()->Unit, done:()->Unit) {
    val c=LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Button(play,Modifier.weight(1f)) { Text("立即播放") }
        FilledTonalButton({ LitzPlayer.queueNext(c,t); done() },Modifier.weight(1f)) { Text("下一首播") }
    }
}

@Composable
internal fun PlayerStrip(open:()->Unit) {
    val c=LocalContext.current
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val song=deck.track ?: return
    Column(Modifier.padding(horizontal=15.dp,vertical=5.dp).fillMaxWidth()
        .clip(RoundedCornerShape(23.dp)).background(Navy).clickable(onClick=open)) {
        Row(Modifier.padding(start=10.dp,end=7.dp,top=7.dp,bottom=7.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            Cover(song,43.dp)
            Column(Modifier.weight(1f)) {
                Strong(song.name,15,Color.White)
                Small(when {
                    deck.error.isNotBlank() -> deck.error
                    deck.loading -> "正在缓冲"
                    deck.ended -> "播放结束"
                    else -> song.artist.ifBlank { song.provider }+"  ·  "+clockText(deck.position)
                },if(deck.error.isEmpty()) Cloud else Apricot,lines=1)
            }
            Tool(if(deck.playing || deck.loading)Mark.PAUSE else Mark.PLAY,
                if(deck.playing || deck.loading)"暂停" else "继续播放",Navy,Foam) { LitzPlayer.toggle(c) }
            Tool(Mark.NEXT,"下一首",Color.White,Navy) { LitzPlayer.next(c,1) }
        }
        Box(Modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(.12f))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth((if(deck.duration>0) deck.position.toFloat()/deck.duration else 0f)
                .coerceIn(0f,1f)).background(Foam))
        }
    }
}

// One original sleeve for untitled and local documents. A stationary label sits
// over the record. Only the grooves and the reflected highlight rotate.
@Composable
private fun Sleeve(t:Track,playing:Boolean) {
    val app=LocalContext.current.applicationContext
    val picture by produceState<android.graphics.Bitmap?>(null,t.key) {
        value=null
        if (t.onNas && t.nasCover.isNotEmpty()) value=withContext(Dispatchers.IO) {
            try { NasAccess.resolve(app,t).cover(t) }
            catch (e:CancellationException) { throw e }
            catch (_:Exception) { null }
        }
    }
    val spin=remember(t.key) { Animatable(0f) }
    LaunchedEffect(t.key,playing) {
        if(playing) while (isActive) {
            spin.animateTo(360f,tween(((360f-spin.value)*50).toInt().coerceAtLeast(1),easing=LinearEasing))
            spin.snapTo(0f)
        }
    }
    val tint=when(Math.floorMod(t.key.hashCode(),3)){
        0 -> Color(0xfff1bfa2)
        1 -> Color(0xffacd4c4)
        else -> Color(0xffb7c8e1)
    }
    Box(Modifier.padding(8.dp).sizeIn(maxWidth=345.dp,maxHeight=345.dp).aspectRatio(1f)
        .shadow(10.dp,RoundedCornerShape(26.dp)).background(tint,RoundedCornerShape(26.dp))
        .clip(RoundedCornerShape(26.dp)),contentAlignment=Alignment.Center) {
        Canvas(Modifier.fillMaxSize(.83f).graphicsLayer { rotationZ=spin.value }) {
            val radius=size.minDimension*.5f
            drawCircle(Color(0xff17283d),radius)
            repeat(14) { i ->
                drawCircle(Color.White.copy(if (i%3==0) .12f else .055f),radius*(.48f+i*.037f),style=Stroke(1.dp.toPx()))
            }
            drawCircle(Brush.sweepGradient(listOf(Color.Transparent,Color.White.copy(.17f),Color.Transparent,
                Color.Transparent,Color.White.copy(.08f),Color.Transparent)),radius)
            drawCircle(tint,radius*.37f)
            drawCircle(Navy,radius*.048f)
        }
        picture?.let { bitmap ->
            Image(bitmap.asImageBitmap(),t.name,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        }
        if(t.cover.isNotEmpty()) AsyncImage(t.cover,t.name,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
    }
}

@Composable
private fun SkipButton(by:Int,action:()->Unit) {
    IconButton(action,Modifier.size(52.dp)) {
        Canvas(Modifier.size(24.dp).semantics { contentDescription=if(by<0)"上一首" else "下一首" }
            .graphicsLayer { scaleX=if(by<0)-1f else 1f }) {
            val u=size.width/24
            val triangle=Path().apply {
                moveTo(4*u,4*u);lineTo(16*u,12*u);lineTo(4*u,20*u);close()
            }
            drawPath(triangle,Navy)
            drawLine(Navy,Offset(19*u,5*u),Offset(19*u,19*u),3*u,StrokeCap.Round)
        }
    }
}

@Composable
internal fun PlayerRoom(pairing:Pairing?,close:()->Unit) {
    val c=LocalContext.current
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val t=deck.track
    if (t==null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var timer by rememberSaveable { mutableStateOf(false) }
    var drag by remember(t.key) { mutableStateOf<Float?>(null) }
    val playing=deck.playing || deck.loading
    val total=deck.duration.coerceAtLeast(1)
    val pos = (drag?.toLong() ?: deck.position).coerceIn(0, deck.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    fun up() { if (page==0) close() else page=0 }
    Dialog(onDismissRequest=::up,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        PanelSystemBars(lightTop = true)
        BoxWithConstraints(Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color(0xffe4efe9),Paper,Color(0xfff8f3ed))))
            .windowInsetsPadding(WindowInsets.safeDrawing)) {
            val compact=maxHeight<610.dp
            val landscape=maxWidth>maxHeight && maxWidth>540.dp
            @Composable fun Centerpiece(modifier:Modifier) {
                Box(modifier,contentAlignment=Alignment.Center) {
                    Crossfade(page,label="播放内容") { section ->
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            when(section) {
                                0 -> Sleeve(t,deck.playing)
                                1 -> SongWords(t,pairing,deck.position)
                                else -> QueueList(deck) { page=0 }
                            }
                        }
                    }
                }
            }
            @Composable fun Controls(modifier:Modifier) {
                Column(modifier,horizontalAlignment=Alignment.CenterHorizontally) {
                    Strong(t.name,if(compact)18 else 23,lines=1)
                    Small(t.subtitle,modifier=Modifier.padding(top=3.dp),lines=1)
                    if(deck.error.isNotEmpty()) Small(deck.error,Copper)
                    else if (deck.loading) Small("正在缓冲",Tide)
                    Spacer(Modifier.height(if(compact) 1.dp else 10.dp))
                    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                        Slider(value=pos.coerceAtMost(total).toFloat(),onValueChange={drag=it},
                            modifier=Modifier.fillMaxWidth().semantics { contentDescription="播放进度" },
                            enabled=deck.duration>0, valueRange=0f..total.toFloat(),
                            onValueChangeFinished={ drag?.let { LitzPlayer.seek(c,it.toLong()) };drag=null },
                            colors=SliderDefaults.colors(thumbColor=Tide,activeTrackColor=Tide,inactiveTrackColor=Line))
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Small(clockText(pos),Tide)
                        Small(if(deck.duration>0)clockText(total) else "--:--")
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical=if(compact) 2.dp else 12.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceEvenly) {
                        SkipButton(-1) { LitzPlayer.next(c,-1) }
                        Box(Modifier.size(if(compact)54.dp else 70.dp).clip(CircleShape).background(Navy)
                            .clickable { LitzPlayer.toggle(c) },contentAlignment=Alignment.Center) {
                            Glyph(if(playing)Mark.PAUSE else Mark.PLAY,Foam,29.dp,
                                if(playing)"暂停播放" else if(deck.error.isBlank())"播放" else "重试播放")
                        }
                        SkipButton(1) { LitzPlayer.next(c,1) }
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton({LitzPlayer.changeMode(c)}) { Text(deck.mode.label,color=Tide) }
                        TextButton({page=if(page==1)0 else 1}) { Text(if(page==1)"封面" else "歌词") }
                        TextButton({page=if(page==2)0 else 2}) { Text(if(page==2)"封面" else "队列 "+deck.songs.size) }
                    }
                }
            }
            Column(Modifier.fillMaxSize().padding(horizontal=18.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    IconButton(onClick=::up) {
                        Glyph(if(page==0)Mark.DOWN else Mark.BACK,Print,22.dp,
                            if(page==0)"收起播放器" else "返回封面")
                    }
                    Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                        Strong(when {
                            page == 1 -> "歌词"
                            page == 2 -> "播放队列"
                            deck.error.isNotBlank() -> "播放中断"
                            deck.loading -> "正在加载"
                            deck.playing -> "正在播放"
                            deck.duration > 0 && deck.position >= deck.duration -> "已播完"
                            deck.position > 0 -> "已暂停"
                            else -> "准备播放"
                        },16)
                        Small((deck.index+1).toString()+"  /  "+deck.songs.size,Tide)
                    }
                    Box {
                        IconButton({ timer=true }) { Glyph(Mark.CLOCK,if(deck.stopAt>0)Tide else Print,22.dp,"定时停止") }
                        DropdownMenu(timer,{timer=false}) {
                            if (LitzPlayer.service!=null) listOf(15,30,45,60,90,0).forEach { minutes ->
                                DropdownMenuItem(text={Text(if(minutes==0)"取消定时" else minutes.toString()+" 分钟后暂停")},
                                    onClick={timer=false;LitzPlayer.sleep(minutes)})
                            }
                            DropdownMenuItem(text={Text("停止并清空队列",color=Copper)},
                                onClick={timer=false;LitzPlayer.stop(c,true); close()})
                        }
                    }
                }
                if(deck.stopAt>0) Small(clockText(deck.stopAt-SystemClock.elapsedRealtime())+" 后暂停",Tide,Modifier.align(Alignment.CenterHorizontally))
                if(landscape) Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically) {
                    Centerpiece(Modifier.weight(1f).fillMaxHeight())
                    Controls(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp))
                } else {
                    Centerpiece(Modifier.weight(1f).fillMaxWidth().padding(vertical=if(compact)6.dp else 16.dp))
                    Controls(Modifier.fillMaxWidth().padding(horizontal=4.dp))
                }
            }
        }
    }
}

@Composable
private fun QueueList(deck:Deck,show:()->Unit) {
    val c=LocalContext.current
    val state=rememberLazyListState((deck.index-2).coerceAtLeast(0))
    LazyColumn(Modifier.fillMaxSize(),state=state,verticalArrangement=Arrangement.spacedBy(6.dp)) {
        itemsIndexed(deck.songs,key={_,t->t.key}) { i,t ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp))
                .background(if(i==deck.index)SoftSea else Panel)
                .clickable { LitzPlayer.go(c,i);show() }.padding(start=11.dp,top=6.dp,bottom=6.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Small((i+1).toString(),Tide)
                Cover(t,38.dp)
                Column(Modifier.weight(1f)) {
                    Strong(t.name,15,if(i==deck.index)Tide else Print)
                    Small(t.artist.ifEmpty { t.provider },lines=1)
                }
                if(i!=deck.index) IconButton({ LitzPlayer.queueNext(c,t) }) { Glyph(Mark.NEXT,Tide,18.dp,"移到下一首") }
                IconButton({LitzPlayer.remove(c,i)}) { Glyph(Mark.CLOSE,Quiet,17.dp,"从队列移除") }
            }
        }
    }
}

@Composable
private fun SongWords(t:Track,p:Pairing?,position:Long) {
    val c=LocalContext.current
    var lyric by remember(t.key) { mutableStateOf<String?>(null) }
    var retry by remember(t.key) { mutableIntStateOf(0) }
    var failed by remember(t.key) { mutableStateOf(false) }
    LaunchedEffect(t.key,retry) {
        failed=false
        lyric=null
        lyric=try {
            when {
                !Part.MUSIC.enabled(c) -> ""
                t.onNas -> withContext(Dispatchers.IO) { NasAccess.resolve(c,t).lyrics(t) }
                t.document.isNotEmpty() -> ""
                else -> Station.call(p,"/music/lyric/"+t.key).optString("lyric").trim()
            }.ifEmpty { "暂无歌词" }
        } catch(e:CancellationException) { throw e }
          catch(_:Exception) { failed=true; "歌词加载失败" }
    }
    Column(horizontalAlignment=Alignment.CenterHorizontally) {
        TimedLyrics(lyric,position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),true,
            large=true) { LitzPlayer.seek(c,it.toLong()) }
        if(failed) TextButton({retry++}) { Text("重试") }
    }
}
