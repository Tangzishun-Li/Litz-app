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
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.digest

internal suspend fun localSongs(c:Context,uris:List<Uri>)=PhoneAudio.readDocuments(c,uris)

internal fun clockText(value:Long):String {
    val time=value.coerceAtLeast(0)/1000
    return if(time<3600) "%d:%02d".format(time/60,time%60)
    else "%d:%02d:%02d".format(time/3600,time/60%60,time%60)
}

@Composable
internal fun PlayActions(t:Track, play:()->Unit, done:()->Unit) {
    val c=LocalContext.current
    var issue by remember(t.key){mutableStateOf("")}
    fun add(next:Boolean) {
        val result=LitzPlayer.append(c,listOf(t),next)
        if(result.accepted)done() else issue=result.hint
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Button(play){Text("立即播放")}
        FilledTonalButton({add(true)}){Text("下一首播")}
        TextButton({add(false)}){Text("加到队尾")}
    }
    if(issue.isNotBlank())Small(issue,Copper)
}

// One original sleeve for untitled and local documents. A stationary label sits
// over the record. Only the grooves and the reflected highlight rotate.
@Composable
private fun Sleeve(t:Track,playing:Boolean,bounds:SleeveBounds,setTone:(Color)->Unit) {
    val app=LocalContext.current.applicationContext
    val artScope=rememberCoroutineScope()
    var angleAtPause by remember(t.key) { mutableFloatStateOf(0f) }
    val poster by key(t.key) {
        produceState<java.io.File?>(PhoneAudio.cached(t),t.key) {
            value=if(t.phoneAudio || t.onNas)PhoneAudio.playingArt(app,t) else null
        }
    }
    val spinning=playing && poster==null && t.cover.isBlank()
    val spin=if(spinning) {
        val start=remember(t.key){angleAtPause}
        val transition=rememberInfiniteTransition(label="播放唱片")
        val angle=transition.animateFloat(start,start+360f,
            infiniteRepeatable(tween(18_000,easing=LinearEasing)),label="唱片角度")
        DisposableEffect(t.key) { onDispose {angleAtPause=angle.value%360f} }
        angle
    } else rememberUpdatedState(angleAtPause)
    val tint=when(Math.floorMod(t.key.hashCode(),3)){
        0 -> Color(0xfff1bfa2)
        1 -> Color(0xffacd4c4)
        else -> Color(0xffb7c8e1)
    }
    Box(Modifier.padding(8.dp).sizeIn(maxWidth=345.dp,maxHeight=345.dp).aspectRatio(1f)
        .shadow(10.dp,RoundedCornerShape(26.dp)).background(tint,RoundedCornerShape(26.dp))
        .clip(RoundedCornerShape(26.dp)).onGloballyPositioned(bounds::placed),contentAlignment=Alignment.Center) {
        val edition=t.album.ifBlank{t.name}.hashCode()
        val angle by animateFloatAsState(if(playing)12f else -4f,tween(550),label="唱臂")
        Canvas(Modifier.matchParentSize()){
            drawRect(Brush.linearGradient(listOf(Color.White.copy(.50f),tint,Color.Black.copy(.07f))))
            val u=size.minDimension/320f
            repeat(9){i->
                drawLine(Navy.copy(.055f),Offset((12+i*7)*u,0f),Offset(0f,(12+i*7)*u),2*u)
            }
            val r=size.minDimension*.414f
            drawCircle(Navy.copy(.10f),r+2*u,Offset(size.width*.46f,size.height*.516f))
            drawCircle(Navy.copy(.22f),r,Offset(size.width*.46f,size.height*.51f))
            repeat(4) { i->drawCircle(Navy.copy(.43f),2.1f*u,Offset((265+i*9)*u,292*u)) }
        }
        Box(Modifier.fillMaxSize().padding(end=22.dp),contentAlignment=Alignment.Center) {
        Canvas(Modifier.fillMaxSize(.885f).aspectRatio(1f).graphicsLayer { rotationZ=spin.value }) {
            val radius=size.minDimension*.5f
            drawCircle(Color(0xff17283d),radius)
            repeat(14) { i ->
                drawCircle(Color.White.copy(if (i%3==0) .12f else .055f),radius*(.48f+i*.037f),style=Stroke(1.dp.toPx()))
            }
            drawCircle(Brush.sweepGradient(listOf(Color.Transparent,Color.White.copy(.17f),Color.Transparent,
                Color.Transparent,Color.White.copy(.08f),Color.Transparent)),radius)
            drawCircle(tint,radius*.406f)
            drawCircle(Color.White.copy(.55f),radius*.38f)
        }
        Box(Modifier.fillMaxWidth(.32f).aspectRatio(1f).clip(CircleShape),contentAlignment=Alignment.Center) {
            AlbumPrint(edition,Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize()){drawCircle(Foam,size.width*.038f);drawCircle(Navy,size.width*.026f)}
        }
        }
        Canvas(Modifier.fillMaxSize()) {
            val u=size.minDimension/320f
            val gold=Color(0xffe6bb7e)
            val pin=Offset(283*u,50*u)
            withTransform({
                rotate(angle,pin)
            }) {
                val bend=Offset(279*u,166*u)
                val tip=Offset(254*u,202*u)
                val shadow=Offset(2*u,3*u)
                drawLine(Navy.copy(.14f),pin+shadow,bend+shadow,8*u,StrokeCap.Round)
                drawLine(Navy.copy(.14f),bend+shadow,tip+shadow,8*u,StrokeCap.Round)
                drawLine(Navy,pin,bend,7*u,StrokeCap.Round)
                drawLine(Navy,bend,tip,7*u,StrokeCap.Round)
                drawLine(Foam,pin,bend,3.7f*u,StrokeCap.Round)
                drawLine(Foam,bend,tip,3.7f*u,StrokeCap.Round)
                drawLine(gold,Offset(264*u,188*u),tip,11*u,StrokeCap.Round)
                drawCircle(Navy,16*u,pin)
                drawCircle(gold,10*u,pin)
                drawCircle(Navy,4*u,pin)
            }
        }
        val art:Any?=poster?:t.cover.takeIf {it.startsWith("https://")}
        if(art!=null) {
            val request=remember(art) {coil.request.ImageRequest.Builder(app)
                .data(art).allowHardware(false).build()}
            AsyncImage(request,null,Modifier.fillMaxSize(),contentScale=ContentScale.Crop,
                onSuccess={image->
                    val picture=(image.result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    if(picture!=null)artScope.launch {
                        val sampled=withContext(Dispatchers.Default){runCatching {artworkTone(picture)}.getOrNull()}
                        if(isActive && sampled!=null)setTone(sampled)
                    }
                })
        }
    }
}

@Composable
internal fun SkipButton(by: Int, ink: Color = Navy, edge: Dp = 52.dp, action: () -> Unit) {
    IconButton(action,Modifier.size(edge)) {
        Canvas(Modifier.size(24.dp).semantics { contentDescription=if(by<0)"上一首" else "下一首" }
            .graphicsLayer { scaleX=if(by<0)-1f else 1f }) {
            val u=size.width/24
            val triangle=Path().apply {
                moveTo(4*u,4*u);lineTo(16*u,12*u);lineTo(4*u,20*u);close()
            }
            drawPath(triangle,ink)
            drawLine(ink,Offset(19*u,5*u),Offset(19*u,19*u),3*u,StrokeCap.Round)
        }
    }
}

@Composable
internal fun PlayerRoom(pairing:Pairing?,initialPage:Int=0,close:()->Unit) {
    val c=LocalContext.current
    val deck by LitzPlayer.state.collectAsStateWithLifecycle()
    val t=deck.track
    if (t==null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    var page by rememberSaveable { mutableIntStateOf(initialPage.coerceIn(0,2)) }
    var versions by remember(deck.currentId) { mutableStateOf(false) }
    var details by remember(deck.currentId) { mutableStateOf(false) }
    val rev by ListeningLibrary.catalogRevision.collectAsStateWithLifecycle()
    var liked by remember(t.key) { mutableStateOf<Boolean?>(null) }
    var savingLike by remember(t.key) { mutableStateOf(false) }
    LaunchedEffect(t.key, rev, savingLike) {
        if (!savingLike) {
            try { liked = ListeningLibrary.lookup(c,t.key)?.liked == true }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { liked = null }
        }
    }
    val scope=rememberCoroutineScope()
    var timer by rememberSaveable { mutableStateOf(false) }
    var controls by remember {mutableStateOf(false)}
    val activePath by LitzPlayer.route.collectAsStateWithLifecycle()
    var customTimer by remember {mutableStateOf(false)}
    var minutesText by remember {mutableStateOf("25")}
    var drag by remember(deck.currentId) { mutableStateOf<Float?>(null) }
    val playing=deck.playing || deck.loading
    val total=deck.duration.coerceAtLeast(1)
    val pos = (drag?.toLong() ?: deck.position).coerceIn(0, deck.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    val motion=remember(scope){ ReturnMotion(scope) }
    val bounds=remember { SleeveBounds() }
    val edition=t.album.ifBlank {t.name}.hashCode()
    val tint=remember(t.key){ mutableStateOf(sleeveTone(edition)) }
    val ordinal=remember(deck.shuffled,deck.index){if(deck.shuffled.isEmpty())deck.index else deck.shuffled.indexOf(deck.ids[deck.index])}
    fun exitPage() { if (page==0) close() else page=0 }
    fun up() { motion.complete(::exitPage) }
    PlayerStage(motion,page,!versions && !details && !controls && !timer && !customTimer,
        ::exitPage,tint.value,bounds) {
            val compact=maxHeight<610.dp
            val landscape=maxWidth>maxHeight && maxWidth>540.dp
            @Composable fun Centerpiece(modifier:Modifier) {
                Box(modifier,contentAlignment=Alignment.Center) {
                    if (page!=0 && motion.active) {
                        key(t.key, "preview") { Sleeve(t,false,bounds){tint.value=it} }
                    }
                    Crossfade(page,animationSpec=tween(170),label="播放内容") { section ->
                        val nested=section!=0 && section==page
                        Box(Modifier.fillMaxSize().graphicsLayer {
                            if(nested) {
                                val frame=returnFrame(motion.fraction,motion.edge,false)
                                translationX=frame.x*size.width
                                translationY=frame.y*size.height
                                scaleX=frame.scale
                                scaleY=frame.scale
                                alpha=1f-motion.fraction
                            }
                        },contentAlignment=Alignment.Center) {
                            when(section) {
                                0 -> Box(Modifier.fillMaxSize().testTag("player-cover")
                                    .recordDrag(motion,{LitzPlayer.next(c,-1)},{LitzPlayer.next(c,1)},
                                        {page=1},::exitPage).clickable(onClickLabel="显示歌词"){page=1},
                                    contentAlignment=Alignment.Center) {
                                    key(t.key) { Sleeve(t,deck.playing,bounds){tint.value=it} }
                                }
                                1 -> key(t.key) { SongWords(t,pairing,deck.position) }
                                else -> QueueList(deck) { page=0 }
                            }
                        }
                    }
                }
            }
            @Composable fun Controls(modifier:Modifier) {
                Column(modifier,horizontalAlignment=Alignment.CenterHorizontally) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
                        Text(t.name,Modifier.weight(1f,fill=false).clickable{details=true},fontSize=if(compact)18.sp else 23.sp,
                            fontWeight=androidx.compose.ui.text.font.FontWeight.Bold,color=Print,maxLines=1,
                            overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        IconButton({
                            savingLike = true
                            scope.launch {
                                try {
                                    val wasLiked = liked ?: (ListeningLibrary.lookup(c,t.key)?.liked == true)
                                    ListeningLibrary.like(c,t,!wasLiked)
                                    liked = !wasLiked
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) {
                                    android.widget.Toast.makeText(c,"保存喜欢时出错，请重试",android.widget.Toast.LENGTH_SHORT).show()
                                } finally { savingLike = false }
                            }
                        }, Modifier.size(42.dp), enabled = !savingLike) {
                            Glyph(Mark.HEART, if (liked == true) Copper else Quiet, 21.dp,
                                if (liked == true) "取消喜欢" else "喜欢")
                        }
                    }
                    Small(listOfNotNull(t.artist.takeIf(String::isNotBlank),if(t.onNas)activePath?.label?:"飞牛" else t.provider)
                        .joinToString("  ·  "),modifier=Modifier.padding(top=3.dp),lines=1)
                    if(deck.error.isNotEmpty()) {
                        val offerVersion=deck.failure in setOf(PlaybackIssue.TRACK,PlaybackIssue.POSITION,PlaybackIssue.LOCAL)
                        Text(deck.error+(if(offerVersion)"  ·  选版本" else "  ·  设置"),
                            Modifier.clickable {if(offerVersion)versions=true else controls=true},color=Copper,fontSize=13.sp,maxLines=3)
                    }
                    else if (deck.loading) Small("正在缓冲",Tide)
                    Spacer(Modifier.height(if(compact) 1.dp else 10.dp))
                    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                        if(deck.duration>0 && deck.seekable) Slider(value=pos.coerceAtMost(total).toFloat(),onValueChange={drag=it},
                            modifier=Modifier.fillMaxWidth().semantics { contentDescription="播放进度" },
                            enabled=deck.duration>0, valueRange=0f..total.toFloat(),
                            onValueChangeFinished={ drag?.let { LitzPlayer.seek(c,it.toLong()) };drag=null },
                            colors=SliderDefaults.colors(thumbColor=Tide,activeTrackColor=Tide,inactiveTrackColor=Line))
                        else if(!deck.loading)Small(if(deck.duration==0L)"时长未知" else "当前音频不支持定位",Quiet)
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Small((if(drag!=null)"定位至 " else "")+clockText(pos),Tide)
                        Small(if(deck.duration>0)clockText(total) else "--:--")
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical=if(compact) 2.dp else 12.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceEvenly) {
                        SkipButton(-1) { LitzPlayer.next(c,-1) }
                        Box(Modifier.size(if(compact)54.dp else 70.dp).clip(CircleShape).background(Navy)
                            .clickable { LitzPlayer.toggle(c) },contentAlignment=Alignment.Center) {
                            Glyph(if(playing)Mark.PAUSE else Mark.PLAY,Foam,29.dp,
                                if(playing)"暂停播放" else if(deck.error.isBlank())"播放" else if(deck.failure==PlaybackIssue.POSITION)"从头播放" else "重试播放")
                        }
                        SkipButton(1) { LitzPlayer.next(c,1) }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton({LitzPlayer.changeMode(c)}) { Text(deck.mode.label,color=Tide) }
                        TextButton({versions=true},modifier=Modifier.defaultMinSize(minWidth=44.dp),
                        contentPadding=PaddingValues(horizontal=4.dp)){Text("版本")}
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
                    Spacer(Modifier.width(48.dp))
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
                        Small((ordinal+1).toString()+"  /  "+deck.songs.size,Tide)
                    }
                    IconButton({
                        if(!chooseSoundOutput(c)) android.widget.Toast.makeText(c,
                            "请在系统声音设置中选择输出设备",android.widget.Toast.LENGTH_SHORT).show()
                    }) { Glyph(Mark.HEADSET,Tide,21.dp,"选择音频输出") }
                    Box {
                        IconButton({ timer=true }) { Glyph(Mark.CLOCK,if(deck.stopAt>0 || deck.stopAfter)Tide else Print,22.dp,"定时停止") }
                        DropdownMenu(timer,{timer=false}) {
                            DropdownMenuItem(text={Text("歌曲详情与离线")},onClick={timer=false;details=true})
                            DropdownMenuItem(text={Text("播放与网络设置")},onClick={timer=false;controls=true})
                            if(LitzPlayer.service!=null) {
                                DropdownMenuItem(text={Text("播完这首暂停")},onClick={timer=false;LitzPlayer.sleep(-1)})
                                DropdownMenuItem(text={Text("自定义分钟")},onClick={timer=false;customTimer=true})
                            }
                            if (LitzPlayer.service!=null) listOf(15,30,45,60,90,0).forEach { minutes ->
                                DropdownMenuItem(text={Text(if(minutes==0)"取消定时" else minutes.toString()+" 分钟后暂停")},
                                    onClick={timer=false;LitzPlayer.sleep(minutes)})
                            }
                            DropdownMenuItem(text={Text("停止并清空队列",color=Copper)},
                                onClick={timer=false;LitzPlayer.stop(c,true); close()})
                        }
                    }
                }
                if(deck.stopAfter) Small("播完这首暂停",Tide,Modifier.align(Alignment.CenterHorizontally))
                if(versions)MusicFinder(pairing,{versions=false},t){_,_->}
                if(details)TrackSheet(t,{details=false}){if(!deck.playing)LitzPlayer.toggle(c)}
                if(controls)MusicPreferences {controls=false}
                if(customTimer)AlertDialog(onDismissRequest={customTimer=false},title={Text("定时暂停")},
                text={OutlinedTextField(minutesText,{minutesText=it.filter(Char::isDigit).take(3)},
                    singleLine=true,label={Text("1 至 720 分钟")},keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType=androidx.compose.ui.text.input.KeyboardType.Number))},
                confirmButton={TextButton({LitzPlayer.sleep(minutesText.toInt());customTimer=false},
                    enabled=(minutesText.toIntOrNull()?:0) in 1..720){Text("开始倒计时")}},
                dismissButton={TextButton({customTimer=false}){Text("取消")}})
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

@Composable
private fun QueueList(deck:Deck,show:()->Unit) {
    val c=LocalContext.current
    val order=remember(deck.ids,deck.shuffled) {deck.playbackIndices()}
    val position=remember(order,deck.index){order.indexOf(deck.index).coerceAtLeast(0)}
    val state=rememberLazyListState((position-2).coerceAtLeast(0))
    val scope=rememberCoroutineScope()
    val undo by LitzPlayer.canUndo.collectAsStateWithLifecycle()
    var handoff by remember {mutableStateOf(false)}
    if(handoff)QueueHandoff {handoff=false}
    var save by remember {mutableStateOf(false)}
    if(save)SaveMix(remember(order,deck.songs){order.map(deck.songs::get)},{save=false})
    var dragging by remember {mutableLongStateOf(0L)}
    var y by remember {mutableFloatStateOf(0f)}
    var target by remember {mutableIntStateOf(-1)}
    fun finish(apply:Boolean) {
        val from=order.indexOf(deck.ids.indexOf(dragging))
        if(apply && target>=0 && from>=0)LitzPlayer.relocate(c,from,target)
        dragging=0L;target=-1
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
            TextButton({scope.launch {state.animateScrollToItem(position)}}){Text("当前曲目")}
            TextButton({LitzPlayer.undo(c)},enabled=undo){Text("撤销")}
            TextButton({save=true}){Text("存为歌单")}
            TextButton({handoff=true}){Text("续播交接")}
            Small("长按序号拖动",Quiet)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f),state=state,verticalArrangement=Arrangement.spacedBy(6.dp)) {
            itemsIndexed(order,key={_,i->deck.ids[i]}) {slot,i->
                val t=deck.songs[i]
                val id=deck.ids[i]
                Row(Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(17.dp))
                    .background(when {slot==target->SoftOrange; i==deck.index || dragging==id->SoftSea;else->Panel})
                    .clickable { LitzPlayer.go(c,i);show() }.padding(top=6.dp,bottom=6.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(44.dp).semantics {contentDescription="拖动排序 "+t.name}
                        .pointerInput(id,deck.ids,order){
                            detectDragGesturesAfterLongPress(
                                onDragStart={start->
                                    val info=state.layoutInfo.visibleItemsInfo.firstOrNull {it.key==id}
                                    y=(info?.offset?:0)+start.y
                                    dragging=id;target=slot
                                },onDragCancel={finish(false)},onDragEnd={finish(true)}
                            ) {change,amount->
                                change.consume()
                                val height=state.layoutInfo.viewportEndOffset.toFloat()
                                y=(y+amount.y).coerceIn(0f,height)
                                val delta=when {y<52f->-45f;y>height-52f->45f;else->0f}
                                if(delta!=0f)scope.launch {state.scrollBy(delta)}
                                state.layoutInfo.visibleItemsInfo.minByOrNull {k->kotlin.math.abs(k.offset+k.size/2f-y)}
                                    ?.let {target=it.index}
                            }
                        },contentAlignment=Alignment.Center) {Small((slot+1).toString(),Tide,lines=1)}
                    Cover(t,38.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(t.name,15,if(i==deck.index)Tide else Print)
                        Small(t.artist.ifEmpty { t.provider },lines=1)
                    }
                    if(i!=deck.index) IconButton({LitzPlayer.relocate(c,slot,if(slot<position)position else position+1)}) {
                        Glyph(Mark.NEXT,Tide,18.dp,"移到下一首")
                    }
                    IconButton({LitzPlayer.remove(c,i)}) { Glyph(Mark.CLOSE,Quiet,17.dp,"从队列移除") }
                }
            }
        }
    }
}

@Composable
private fun SongWords(t:Track,p:Pairing?,position:Long) {
    val c=LocalContext.current
    var versions by remember(t.key){mutableStateOf<List<Pair<String,String>>?>(null)}
    var choice by remember(t.key){mutableIntStateOf(0)}
    var retry by remember(t.key){mutableIntStateOf(0)}
    var failed by remember(t.key){mutableStateOf(false)}
    val prefs=remember {c.getSharedPreferences("lyric-offsets",0)}
    var offset by remember(t.key) {mutableIntStateOf(prefs.getInt(t.key,0))}
    var adjusting by remember(t.key) {mutableStateOf(false)}
    var language by remember(t.key){mutableStateOf(false)}
    LaunchedEffect(t.key,retry) {
        failed=false;versions=null;choice=0
        versions=try {
            when {
                !Part.MUSIC.enabled(c)->emptyList()
                t.onNas->withContext(Dispatchers.IO) {NasAccess.resolve(c,t).lyricVersions(t)}
                t.phoneAudio->PhoneAudio.lyrics(c,t).takeIf {it.isNotBlank()}?.let { listOf("本机 LRC" to it) }.orEmpty()
                t.document.isNotEmpty()->emptyList()
                else->{
                    val response=Station.call(p,"/music/lyric/"+t.key)
                    listOf("原词" to "lyric","译词" to "translation","音译" to "romanization").mapNotNull { (name,key)->
                        response.optString(key).trim().takeIf {it.isNotBlank()}?.let {name to it}
                    }.distinctBy {it.second}
                }
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){failed=true;emptyList()}
    }
    fun change(n:Int){offset=n.coerceIn(-30000,30000);prefs.edit().putInt(t.key,offset).apply()}
    val data=versions
    val current=data?.getOrNull(choice)
    val text=current?.second?:when {data==null->null;failed->"歌词加载失败";else->"暂无歌词"}
    val lines by key(t.key,choice,text) {
        produceState<List<LyricLine>?>(null) {
            value=withContext(Dispatchers.Default) { LyricTimeline.parse(text.orEmpty()) }
        }
    }
    val hasCues=lines?.isNotEmpty()==true
    Column(Modifier.fillMaxSize().testTag("player-lyrics"),horizontalAlignment=Alignment.CenterHorizontally) {
        if(failed)TextButton({retry++}){Text("重试")}
        if(current!=null && lines!=null)Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            if((data?.size?:0)>1)Box {
                TextButton({language=true}){Text(current.first)}
                DropdownMenu(language,{language=false}) {
                    data.orEmpty().forEachIndexed {i,item->DropdownMenuItem(text={Text(item.first)},onClick={choice=i;language=false})}
                }
            }
            if(hasCues){
                TextButton({adjusting=!adjusting}){Text(if(offset==0)"校准歌词" else (if(offset>0)"提前 " else "延后 ")+kotlin.math.abs(offset)+" ms")}
                if(adjusting) {
                    TextButton({change(offset-200)}){Text("晚 0.2 秒")}
                    TextButton({change(offset+200)}){Text("早 0.2 秒")}
                    TextButton({change(0)}){Text("复位")}
                }
            } else Small("纯文本歌词")
        }
        key(t.key,choice) {
            if(lines==null)LinearProgressIndicator(Modifier.fillMaxWidth())
            else TimedLyrics(text,position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),true,large=true,adjust=offset,parsed=lines) {
                LitzPlayer.seek(c,it.toLong())
            }
        }
    }
}

@Composable
internal fun MusicPreferences(close:()->Unit) {
    val c=LocalContext.current
    val prefs=remember {MusicRoutes.prefs(c)}
    var wifi by remember {mutableStateOf(MusicRoutes.onlyWifi(c))}
    var record by remember {mutableStateOf(prefs.getBoolean("record",true))}
    var privacy by remember {mutableStateOf(prefs.getBoolean("hide-song",false))}
    var nas by remember {mutableStateOf(false)}
    var folders by remember {mutableStateOf(false)}
    var handoff by remember {mutableStateOf(false)}
    if(handoff)QueueHandoff {handoff=false}
    LibrarySheet("音乐设置",close,"播放、网络与隐私") {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(13.dp)) {
            PanelBox(color=SoftSea,pad=16) {
                Strong("播放网络",17,Tide)
                BookSwitch("仅 Wi-Fi 或有线播放",wifi,"播放网络音频时生效。切到移动数据会暂停，手机文件仍可播放。") {
                    wifi=it;prefs.edit().putBoolean("wifiOnly",it).apply()
                }
            }
            Shortcut(Mark.FOLDER,"手机文件与空间","添加文件夹、重新授权、管理副本"){folders=true}
            Shortcut(Mark.SERVER,"飞牛播放连接","选择家庭直连或服务器中转，管理曲库权限"){nas=true}
            Shortcut(Mark.CLOCK,"跨设备续播","预览或交接加密队列，不传账号与路径"){handoff=true}
            BookSwitch("记录听歌",record,"关闭后暂停新增听歌时长与最近听过，仍保留继续播放所需的队列。"){
                record=it;prefs.edit().putBoolean("record",it).apply()
            }
            BookSwitch("隐藏桌面曲名",privacy,"桌面播放组件仅显示播放状态。"){
                privacy=it;prefs.edit().putBoolean("hide-song",it).apply();site.litzs.pulse.widget.PlaybackCard.redraw(c)
            }
            Small("手机队列最多 20,000 项，允许重复。服务器歌单按曲目去重，单张上限 1,000 首。",lines=3)
        }
    }
    if(folders)MusicFolders {folders=false}
    if(nas)NasListening({nas=false}) {songs,start->
        if(LitzPlayer.play(c,songs,start).accepted){nas=false;close()}
    }
}
