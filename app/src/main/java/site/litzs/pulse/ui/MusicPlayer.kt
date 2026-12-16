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
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.Lifecycle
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
    val poster by key(t.key,t.pressing.art) {
        produceState<java.io.File?>(PhoneAudio.cached(t),t.key) {
            value=if(t.phoneAudio || t.onNas || t.pressing.art.isNotEmpty())PhoneAudio.playingArt(app,t) else null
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
    Box(Modifier.padding(5.dp).sizeIn(maxWidth=480.dp,maxHeight=480.dp).aspectRatio(1f)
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

/** Keep short titles large. Fit modest overflow before starting a marquee for long names. */
@Composable
private fun PlaybackTitle(name: String, compact: Boolean) {
    val measurer = rememberTextMeasurer()
    val style = LocalTextStyle.current.copy(color = Print, fontWeight = FontWeight.Bold)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = constraints.maxWidth
        val size = remember(name, compact, width, style, measurer) {
            val sizes = if (compact) listOf(21, 20, 19) else listOf(26, 24, 22)
            sizes.firstOrNull { candidate ->
                measurer.measure(name, style.copy(fontSize = candidate.sp), softWrap = false,
                    maxLines = 1).size.width <= width
            } ?: sizes.last()
        }
        Text(name, Modifier.basicMarquee(), style = style, fontSize = size.sp,
            lineHeight = if (compact) 27.sp else 33.sp, maxLines = 1)
    }
}

@Composable
private fun FavoriteGlyph(liked: Boolean) {
    if (!liked) {
        Glyph(Mark.HEART, Quiet, 25.dp, "喜欢")
        return
    }
    Canvas(Modifier.size(26.dp).semantics { contentDescription = "取消喜欢" }) {
        val u = size.minDimension / 24f
        val heart = Path().apply {
            moveTo(12*u, 21*u)
            cubicTo(-5*u, 11*u, 4*u, -2*u, 12*u, 7*u)
            cubicTo(20*u, -2*u, 29*u, 11*u, 12*u, 21*u)
            this.close()
        }
        drawPath(heart, Copper)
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
    var queueParent by rememberSaveable { mutableIntStateOf(0) }
    val lyricState = key(deck.currentId) { rememberSaveableStateHolder() }
    var focusWords by rememberSaveable { mutableStateOf(false) }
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
    var options by rememberSaveable { mutableStateOf(false) }
    var controls by remember {mutableStateOf(false)}
    var confirmClear by remember { mutableStateOf(false) }
    val activePath by LitzPlayer.route.collectAsStateWithLifecycle()
    val sound by LitzPlayer.format.collectAsStateWithLifecycle()
    var timer by rememberSaveable { mutableStateOf(false) }
    var preview by remember(deck.currentId, activePath, deck.duration, deck.seekable, deck.error) {
        mutableStateOf<SeekPreview?>(null)
    }
    val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var peaks by remember(t.key, t.document, deck.duration) { mutableStateOf<FloatArray?>(null) }
    var analyzed by remember(t.key, t.document, deck.duration) { mutableStateOf(false) }
    val mayAnalyze = phase == Lifecycle.State.RESUMED && deck.seekable && deck.error.isBlank() && !deck.loading && page != 2 && !focusWords
    LaunchedEffect(t.key, t.document, deck.duration, mayAnalyze) {
        if (mayAnalyze && !analyzed) {
            delay(1400)
            val result = MusicWaveform.load(c.applicationContext, t, deck.duration)
            ensureActive()
            peaks = result
            analyzed = true
        }
    }
    val playing=(deck.playing || deck.loading) && deck.error.isBlank()
    val pos=deck.position
    val motion=remember(scope){ ReturnMotion(scope) }
    val bounds=remember { SleeveBounds() }
    val edition=t.album.ifBlank {t.name}.hashCode()
    val tint=remember(t.key, t.cover, t.pressing.art, edition){ mutableStateOf(sleeveTone(edition)) }
    val ordinal=remember(deck.shuffled,deck.index){if(deck.shuffled.isEmpty())deck.index else deck.shuffled.indexOf(deck.ids[deck.index])}
    val browser = remember { QueueBrowser() }
    fun leaveQueue() {
        browser.reset()
        page = queueParent
    }
    fun exitPage() {
        when {
            focusWords -> focusWords = false
            page == 2 -> if (!browser.back()) leaveQueue()
            page == 0 -> close()
            else -> page = 0
        }
    }
    fun up() { motion.complete(::exitPage) }
    PlayerStage(motion,page,!versions && !details && !controls && !options && !timer && !confirmClear,
        ::exitPage,tint.value,bounds) {
            val compact=maxHeight<675.dp || maxWidth<340.dp
            val largeText=androidx.compose.ui.platform.LocalDensity.current.fontScale>1.3f
            val short=maxHeight<536.dp || (largeText && maxHeight<700.dp)
            val controlLimit=maxHeight * .61f
            val landscape=maxWidth>maxHeight && maxWidth>540.dp
            @Composable fun Centerpiece(modifier:Modifier) {
                Box(modifier,contentAlignment=Alignment.Center) {
                    if (page!=0 && motion.active && (page!=2 || queueParent==0)) {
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
                                0 -> {
                                    var rise by remember(deck.currentId) { mutableFloatStateOf(0f) }
                                    val lift by animateFloatAsState(rise, if (rise > 0f) snap() else tween(170),
                                        label = "上滑看词")
                                    Box(Modifier.fillMaxSize().testTag("player-cover")
                                        .recordDrag(motion, { LitzPlayer.next(c,-1) }, { LitzPlayer.next(c,1) },
                                            { page=1 }, ::exitPage) { rise=it }
                                        .clickable(onClickLabel="显示歌词"){page=1},
                                        contentAlignment=Alignment.Center) {
                                        Box(Modifier.graphicsLayer {
                                            scaleX = 1f - lift * .065f
                                            scaleY = scaleX
                                            translationY = -12.dp.toPx() * lift
                                        }) {
                                            key(t.key) { Sleeve(t,deck.playing,bounds){tint.value=it} }
                                        }
                                        if (rise > 0f) Surface(Modifier.align(Alignment.BottomCenter),
                                            color=Navy, shape=CircleShape) {
                                            Strong(if (rise>=1f) "松开查看歌词" else "上滑查看歌词", 14, Color.White,
                                                Modifier.padding(horizontal=18.dp, vertical=8.dp))
                                        }
                                    }
                                }
                                1 -> lyricState.SaveableStateProvider(checkNotNull(deck.currentId)) {
                                    SongWords(t, pairing, deck, focusWords, preview?.takeUnless { it.cancel }?.target) {
                                        focusWords = !focusWords
                                    }
                                }
                                else -> QueueList(deck, browser, compact, ::leaveQueue)
                            }
                        }
                    }
                }
            }
            @Composable fun Controls(modifier: Modifier) {
                val gap = if (compact) 0.dp else 4.dp
                Column(modifier) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                            .testTag("player-song-details").clickable(onClickLabel = "歌曲详情") { details=true }
                            .padding(vertical = 4.dp)) {
                            PlaybackTitle(t.name, compact)
                            val credit = listOf(t.artist, t.album.takeUnless { it == t.name }.orEmpty())
                                .filter { it.isNotBlank() }.joinToString("  ·  ")
                            if (credit.isNotBlank()) Text(credit, fontSize = 16.sp, color = Quiet, maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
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
                        }, Modifier.size(48.dp), enabled = !savingLike) {
                            FavoriteGlyph(liked == true)
                        }
                    }
                    if (deck.error.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        PlaybackRecovery(deck, { versions=true }, { controls=true })
                    } else {
                        Row(Modifier.fillMaxWidth().padding(top = gap), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val actual = sound?.takeIf { it.key == t.key }
                            val from = actual?.route?.takeIf { it.isNotBlank() }
                                ?: if (t.onNas) activePath?.label ?: "飞牛" else t.provider.ifBlank { "当前音源" }
                            SourceButton(from, { versions=true })
                            val codec = actual?.codec
                            if (!codec.isNullOrBlank()) Strong(codec, 14, Quiet, Modifier.weight(1f))
                        }
                        MusicSeek(deck, activePath, peaks, preview) { preview = it }
                    }
                    Transport(deck, compact)
                    QueuePeek(deck, compact) { queueParent = page; page = 2 }
                }
            }
            Column(Modifier.fillMaxSize().padding(horizontal=if (compact) 12.dp else 18.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 2.dp else 7.dp),
                    verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.SpaceBetween) {
                    IconButton(onClick = ::up, modifier = Modifier.background(Color.White.copy(.6f), CircleShape)) {
                        Glyph(if (page == 0) Mark.DOWN else Mark.BACK, Print, 22.dp,
                            when {
                                page == 0 -> "收起播放器"
                                focusWords -> "退出全屏歌词"
                                page == 2 && queueParent == 1 -> "返回歌词"
                                else -> "返回封面"
                            })
                    }
                    when {
                        focusWords -> Box(Modifier.weight(1f).padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center) { Strong(t.name, 18) }
                        page == 2 -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Strong("播放队列", 19)
                            Small((ordinal+1).toString()+" / "+deck.songs.size+"  ·  "+deck.mode.label,Tide)
                        }
                        else -> PlayerTabs(page) { page=it }
                    }
                    Box {
                        IconButton({ options=true }, modifier = Modifier.background(Color.White.copy(.6f), CircleShape)) {
                            val scheduled = deck.stopAt > 0 || deck.stopAfter
                            Glyph(if (scheduled) Mark.CLOCK else Mark.MORE, if (scheduled) Tide else Print,
                                23.dp, "播放选项")
                        }
                        DropdownMenu(options, { options=false }) {
                            fun select(action: () -> Unit) { options=false; action() }
                            DropdownMenuItem({ Text("歌曲详情与离线") }, { select { details=true } },
                                leadingIcon = { Glyph(Mark.NOTE, Tide, 20.dp) })
                            DropdownMenuItem({ Text("查找其他版本") }, { select { versions=true } },
                                leadingIcon = { Glyph(Mark.SEARCH, Tide, 20.dp) })
                            if (LitzPlayer.service != null) DropdownMenuItem({ Text("定时停止") },
                                { select { timer=true } }, leadingIcon = { Glyph(Mark.CLOCK, Tide, 20.dp) })
                            DropdownMenuItem({ Text("播放与网络设置") }, { select { controls=true } },
                                leadingIcon = { Glyph(Mark.SETTINGS, Tide, 20.dp) })
                            DropdownMenuItem({ Text("停止并清空队列", color=Copper) }, { select { confirmClear=true } },
                                leadingIcon = { Glyph(Mark.CLOSE, Copper, 19.dp) })
                        }
                    }
                }
                if (confirmClear) AlertDialog(onDismissRequest = { confirmClear=false },
                    title = { Text("停止并清空队列？") },
                    text = { Text("将清除 " + deck.songs.size + " 个播放位置和续播进度。歌单与文件会保留。") },
                    confirmButton = { TextButton({ confirmClear=false; LitzPlayer.stop(c,true); close() }) {
                        Text("停止并清空", color=Copper)
                    } }, dismissButton = { TextButton({ confirmClear=false }) { Text("取消") } })
                if(versions)key(deck.currentId, pairing) { MusicFinder(pairing,{versions=false},t){_,_->} }
                if(details)TrackSheet(t,{details=false}){if(!playing)deck.toggleHere(c)}
                if(controls)MusicPreferences {controls=false}
                if (timer) PlaybackTimer(deck) { timer=false }
                if(deck.stopAt>0) Small(clockText(deck.stopAt-SystemClock.elapsedRealtime())+" 后暂停",Tide,Modifier.align(Alignment.CenterHorizontally))
                if (page == 2) {
                    Centerpiece(Modifier.fillMaxWidth().weight(1f))
                    val slim = compact || browser.searching
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(18.dp))
                        .background(Color.White.copy(.74f)).padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable(onClick=::leaveQueue)
                            .padding(3.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (!slim) Cover(t, 48.dp)
                            Column(Modifier.weight(1f)) {
                                Strong(t.name, if (slim) 15 else 17)
                                if (slim) Small(deck.error.ifBlank {
                                    (if (playing) "播放中" else "已暂停") + "  ·  " + clockText(pos)
                                }, if (deck.error.isBlank()) Tide else Copper, lines = 1)
                                else Small(t.artist.ifBlank { t.provider }, lines = 1)
                            }
                            if (!slim) Strong(if (queueParent == 1) "回到歌词" else "回到封面", 14, Tide,
                                Modifier.padding(end = 6.dp))
                        }
                        if (slim) {
                            SkipButton(-1, edge = 46.dp) { LitzPlayer.next(c,-1) }
                            FilledIconButton({deck.toggleHere(c)}, colors=IconButtonDefaults.filledIconButtonColors(containerColor=Navy)) {
                                Glyph(if(playing) Mark.PAUSE else Mark.PLAY, Color.White, 21.dp, deck.transportLabel)
                            }
                            SkipButton(1, edge = 46.dp) { LitzPlayer.next(c,1) }
                        }
                    }
                    if (!slim) {
                        if (deck.error.isNotBlank()) PlaybackRecovery(deck, { versions=true }, { controls=true })
                        else MusicSeek(deck, activePath, peaks, preview) { preview=it }
                        Transport(deck, compact = true, allowModeChange = browser.drag == null)
                        Spacer(Modifier.height(8.dp))
                    }
                } else if (page==1 && focusWords) {
                    Centerpiece(Modifier.fillMaxWidth().weight(1f))
                    Row(Modifier.fillMaxWidth().padding(bottom=6.dp), verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.SpaceEvenly) {
                        Small(clockText(pos),Tide)
                        SkipButton(-1) { LitzPlayer.next(c,-1) }
                        FilledIconButton({deck.toggleHere(c)}, Modifier.size(52.dp),
                            colors=IconButtonDefaults.filledIconButtonColors(containerColor=Navy)) {
                            Glyph(if(playing)Mark.PAUSE else Mark.PLAY,Color.White,22.dp,deck.transportLabel)
                        }
                        SkipButton(1) { LitzPlayer.next(c,1) }
                        Small(clockText(deck.duration))
                    }
                } else if(landscape) Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically) {
                    Centerpiece(Modifier.weight(1f).fillMaxHeight())
                    Controls(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp))
                } else {
                    Centerpiece(Modifier.weight(1f).fillMaxWidth().padding(vertical=if(compact)2.dp else 7.dp))
                    val limit = if (short) Modifier.heightIn(max = controlLimit)
                        .verticalScroll(rememberScrollState()) else Modifier
                    Controls(Modifier.fillMaxWidth().then(limit).padding(horizontal=5.dp))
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
    var follow by remember {mutableStateOf(InboxMonitor.enabled(c))}
    var sleeves by remember {mutableStateOf(prefs.getBoolean("showNasArt",true))}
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
            MusicSetupButton { nas=true }
            Shortcut(Mark.SERVER,"飞牛播放连接","选择家庭直连或服务器中转，管理曲库权限"){nas=true}
            BookSwitch("读取飞牛列表封面",sleeves,"浏览时从已连接的曲库读取当前可见的封面。关闭后列表只用本机图片。"){
                sleeves=it;prefs.edit().putBoolean("showNasArt",it).apply()
            }
            BookSwitch("自动核对飞牛入库",follow,"后台仅跟进本机提交的任务，最长一天。打开已写入页时也会核对当前页。只关联唯一且可读的录音，关闭后仍可手动核对。"){
                follow=it; InboxMonitor.toggle(c,it)
            }
            Shortcut(Mark.CLOCK,"跨设备续播","预览或交接加密队列，不传账号与路径"){handoff=true}
            BookSwitch("记录听歌",record,"关闭后暂停新增听歌时长与最近听过，仍保留继续播放所需的队列。"){
                record=it;prefs.edit().putBoolean("record",it).apply()
            }
            BookSwitch("隐藏桌面曲名",privacy,"所有播放卡隐藏曲名、歌手、封面与歌词。"){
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
