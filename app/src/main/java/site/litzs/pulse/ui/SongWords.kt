package site.litzs.pulse.ui

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

private enum class WordTools { MAIN, LINES, SOURCE }

/** A queue gesture must not launch another lyrics request or change playback. */
internal class LyricsPreview {
    private var lines: List<LyricLine> = emptyList()
    private var first = ""
    private var offset = 0

    fun save(version: WordsVersion?, adjustment: Int) {
        lines = version?.lines.orEmpty()
        first = if (lines.isEmpty()) version?.raw?.take(180).orEmpty() else ""
        offset = adjustment
    }

    @Composable
    fun Show(position: Long, song: String) {
        val time = (position + offset).coerceIn(-1, Int.MAX_VALUE.toLong()).toInt()
        val index = LyricTimeline.index(lines, time).coerceAtLeast(0)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            lines.getOrNull(index - 1)?.let { Small(it.text, Quiet, lines = 2) }
            Strong(lines.getOrNull(index)?.text ?: first.ifBlank { song }, 21, Navy, lines = 3)
            lines.getOrNull(index + 1)?.let { Small(it.text, Quiet, lines = 2) }
        }
    }
}

@Composable
internal fun SongWords(
    t: Track, p: Pairing?, deck: Deck, focus: Boolean, preview: Long?,
    lyricsPreview: LyricsPreview, menu: Boolean, dismiss: () -> Unit,
    favorite: @Composable () -> Unit, playbackActions: @Composable () -> Unit,
) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val prefs=remember { SongLyrics.prefs(c) }
    val revision by SongLyrics.revision.collectAsStateWithLifecycle()
    val inside by SongLyrics.embedded.collectAsStateWithLifecycle()
    val nas by NasAccess.changes.collectAsStateWithLifecycle()
    var page by remember { mutableStateOf<WordsPage?>(null) }
    var choice by remember(t.key) { mutableIntStateOf(0) }
    var sub by remember(t.key) { mutableIntStateOf(-1) }
    var offset by remember(t.key,revision) { mutableIntStateOf(prefs.getInt(t.key,0)) }
    var sing by rememberSaveable { mutableStateOf(prefs.getBoolean("sing-view",false)) }
    var adjust by remember { mutableStateOf(false) }
    var tools by remember(menu) { mutableStateOf(WordTools.MAIN) }
    var retry by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf(false) }
    fun change(n:Int) {
        offset=n.coerceIn(-30000,30000)
        prefs.edit().putInt(t.key,offset).apply()
        site.litzs.pulse.widget.RecordCards.refresh(c)
    }
    fun install(uri:android.net.Uri?) {
        problem=""
        scope.launch {
            try { SongLyrics.replace(c,t,uri); choice=0; sub=-1 }
            catch(e:CancellationException){throw e}
            catch(_:Exception){problem="无法读取歌词，请选择 768 KB 以内的 LRC、YRC、TTML 或文本文件"}
        }
    }
    val pickFile=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null)install(uri)
    }
    LaunchedEffect(t.key,retry,revision,inside?.takeIf { it.first==t.key },nas) {
        page=try { SongLyrics.page(c,t,p,retry>0) }
        catch(e:CancellationException){throw e}
        catch(_:Exception){WordsPage(failed=true)}
        val versions=page?.versions.orEmpty()
        choice=SongLyrics.preferred(c,t,versions)
        sub=SongLyrics.secondary(c,t,versions)
    }
    val all=page?.versions.orEmpty()
    fun companionLine(which:Int) {
        sub=which
        dismiss()
        prefs.edit().putString("sub:"+t.key,all.getOrNull(which)?.label ?: which.toString()).apply()
    }
    val primary=all.getOrNull(choice) ?: all.firstOrNull()
    SideEffect { lyricsPreview.save(primary, offset) }
    val lines=primary?.lines.orEmpty()
    val translated=remember(lines) { lines.any { it.translation.isNotBlank() } }
    val phonetic=remember(lines) { lines.any { it.phonetic.isNotBlank() } }
    val timed=remember(all,primary) { all.indices.filter { all[it]!=primary && all[it].lines.isNotEmpty() } }
    val companion = if (sub == -1) timed.firstOrNull { all[it].label.startsWith("译词") } ?: -1 else sub
    val paired by produceState<Map<Int,String>>(emptyMap(),primary,companion,all) {
        value=emptyMap()
        val other=all.getOrNull(companion)
        if(other!=null && other!=primary) value=withContext(Dispatchers.Default) { LyricTimeline.pair(lines,other.lines) }
    }
    if (removing) AlertDialog(onDismissRequest={removing=false}, title={Text("移除手选歌词？")},
        text={Text("只清除这首歌在 Litz 里导入的副本，保留原文件。")},
        confirmButton={TextButton({removing=false;install(null)}){ Text("移除副本") }},
        dismissButton={TextButton({removing=false}){Text("取消")}})
    Column(Modifier.fillMaxSize().testTag("player-lyrics")) {
        if (menu) {
            val section = when (tools) {
                WordTools.MAIN -> null
                WordTools.LINES -> "歌词与翻译"
                WordTools.SOURCE -> "选择主歌词"
            }
            val back: (() -> Unit)? = when (tools) {
                WordTools.MAIN -> null
                WordTools.LINES -> { { tools = WordTools.MAIN } }
                WordTools.SOURCE -> { { tools = WordTools.LINES } }
            }
            PlayerOptions(t, dismiss, favorite, section, back) {
                when (tools) {
                    WordTools.MAIN -> {
                        LyricShortcuts(lines.isNotEmpty(), sing,
                            mode = {
                                sing = !sing
                                prefs.edit().putBoolean("sing-view", sing).apply()
                                dismiss()
                            },
                            adjust = { adjust = true; dismiss() },
                            lines = { tools = WordTools.LINES })
                        playbackActions()
                    }
                    WordTools.LINES -> {
                        if (primary != null) OptionGroup {
                            PlayerOption(Mark.MUSIC, "主歌词 · " + primary.label, enabled = all.size > 1) {
                                tools = WordTools.SOURCE
                            }
                        }
                        if (translated || phonetic || timed.isNotEmpty()) OptionGroup {
                            @Composable fun Choice(i: Int, label: String) {
                                PlayerOption(Mark.READ, label, selected = sub == i) { companionLine(i) }
                            }
                            Choice(-1, "自动匹配译文")
                            if (translated) Choice(-2, "副行 · 翻译")
                            if (phonetic) Choice(-3, "副行 · 音译")
                            timed.forEach { i -> Choice(i, "副行 · " + all[i].label) }
                            Choice(-4, "关闭副行")
                        }
                        OptionGroup {
                            PlayerOption(Mark.FOLDER, "导入本机歌词") {
                                dismiss()
                                pickFile.launch(arrayOf("*/*"))
                            }
                            if (page?.custom == true) PlayerOption(Mark.CLOSE, "移除手选歌词", danger = true) {
                                dismiss()
                                removing = true
                            }
                            PlayerOption(Mark.MUSIC, if (page?.instrumental == true) "恢复查词" else "标为纯音乐") {
                                dismiss()
                                SongLyrics.instrumental(c, t, page?.instrumental != true)
                            }
                            if (page?.instrumental != true) PlayerOption(Mark.REFRESH, "重新读取") {
                                retry++
                                dismiss()
                            }
                        }
                    }
                    WordTools.SOURCE -> OptionGroup {
                        all.forEachIndexed { i, item ->
                            PlayerOption(Mark.MUSIC, item.label, selected = choice == i) {
                                choice = i
                                sub = -1
                                SongLyrics.select(c, t, item)
                                site.litzs.pulse.widget.RecordCards.refresh(c)
                                dismiss()
                            }
                        }
                    }
                }
            }
        }
        if (adjust) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Strong(when {
                offset > 0 -> "提前 " + offset + " ms"
                offset < 0 -> "延后 " + -offset + " ms"
                else -> "未偏移"
            }, 15, Tide)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton({ change(offset - 200) }) { Text("晚 0.2 秒") }
                TextButton({ change(0) }) { Text("复位") }
                TextButton({ change(offset + 200) }) { Text("早 0.2 秒") }
                IconButton({ adjust = false }) { Glyph(Mark.DONE, Tide, 22.dp, "完成校准") }
            }
        }
        if (problem.isNotBlank()) Small(problem,Copper,lines=3)
        if (sub>=0 && paired.isEmpty() && lines.isNotEmpty()) Small("暂无时间匹配的副行，可在歌词选项中单独查看。")
        when {
            page==null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            primary==null -> Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                Column(Modifier.verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally) {
                    Strong(when { page?.instrumental==true -> "纯音乐"; page?.failed==true -> "歌词暂时无法读取"; else -> "还没有歌词" },20)
                    if(page?.instrumental==true) TextButton({SongLyrics.instrumental(c,t,false)}) { Text("恢复查词") }
                    else {
                        Small("支持 LRC、YRC、TTML 与纯文本")
                        Row {
                            TextButton({retry++}){Text("重新读取")}
                            FilledTonalButton({pickFile.launch(arrayOf("*/*"))}){Text("从文件导入")}
                        }
                    }
                }
            }
            else -> key(t.key,choice) {
                TimedLyrics(primary.raw,deck.position.coerceIn(0,Int.MAX_VALUE.toLong()).toInt(),deck.seekable && deck.error.isBlank(),
                    large=true,adjust=offset,parsed=lines,playing=deck.playing,focus=focus,sing=sing,
                    secondary=sub,paired=paired,preview=preview) {
                    val live = LitzPlayer.state.value
                    if (live.currentId == deck.currentId && live.seekable && live.error.isBlank()) LitzPlayer.seek(c,it.toLong())
                }
            }
        }
    }
}

@Composable
internal fun TimedLyrics(raw: String?, position: Int, ready: Boolean, large: Boolean = false, adjust: Int = 0,
    parsed: List<LyricLine>? = null, playing:Boolean=false, focus:Boolean=false, sing:Boolean=false,
    secondary:Int=-2, paired:Map<Int,String> = emptyMap(), preview:Long? = null, seek: (Int) -> Unit) {
    fun companionLine(line: LyricLine) = when (secondary) {
        -1 -> line.translation.ifBlank { paired[line.at].orEmpty() }.ifBlank { line.phonetic }
        -2 -> line.translation
        -3 -> line.phonetic
        -4 -> ""
        else -> paired[line.at].orEmpty()
    }
    val lines=parsed ?: remember(raw) { LyricTimeline.parse(raw.orEmpty()) }
    val time=(position.toLong()+adjust).coerceIn(-1,Int.MAX_VALUE.toLong()).toInt()
    val active=LyricTimeline.index(lines,time)
    val state=rememberLazyListState()
    var manual by rememberSaveable(raw) {mutableStateOf(false)}
    val dragging by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if(dragging)manual=true }
    BoxWithConstraints(if(large)Modifier.fillMaxSize() else Modifier.fillMaxWidth().heightIn(max=230.dp)) {
        val viewport = if (large && constraints.hasBoundedHeight) constraints.maxHeight else 0
        val bottom = if (viewport > 0) maxHeight * .54f else 8.dp
        LaunchedEffect(active, manual, raw, focus, sing, viewport, secondary, paired) {
            if (manual || active < 0) return@LaunchedEffect
            val target = if (large) active else (active - 1).coerceAtLeast(0)
            // Fit the current line AND its translation. Leave room above it for the previous phrase.
            val visible = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
            val height = visible?.size ?: (viewport * .20f).toInt()
            val anchor = -((viewport - height).coerceAtLeast(0) * .44f).toInt()
            if (visible == null || kotlin.math.abs(target - state.firstVisibleItemIndex) > 12)
                state.scrollToItem(target, anchor)
            else state.animateScrollToItem(target, anchor)
        }
        if(lines.isEmpty()) {
            Text(raw.orEmpty(),Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                color=Print,fontSize=if(focus)24.sp else 18.sp,lineHeight=if(focus)39.sp else 30.sp)
        } else LazyColumn(state = state,
            modifier=if(large)Modifier.fillMaxSize().testTag("lyric-lines").fadeLyrics(state) else Modifier.fillMaxWidth().heightIn(max=198.dp),
            contentPadding=PaddingValues(top=6.dp,bottom=bottom)) {
            itemsIndexed(lines) { index,line ->
                val current=index==active
                val main=if(large && line.translation.isNotEmpty())line.text.substringBefore('\n') else line.text
                val sub=companionLine(line)
                val size=when { !large->15;sing && focus->32;sing->26;focus->25;else->22 }
                val ink by animateColorAsState(when {
                    current -> if (large) Navy else Tide
                    !large -> Print
                    sing -> Quiet.copy(.64f)
                    else -> Quiet.copy(.83f)
                },tween(220),label="歌词明暗")
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .semantics { selected = current }
                    .clickable(enabled=ready, onClickLabel = "播放这一句") {manual=false;seek((line.at-adjust).coerceAtLeast(0))}
                    .heightIn(min = if (large) 48.dp else 0.dp)
                    .padding(horizontal=10.dp,vertical=if(focus)12.dp else if(large)10.dp else 6.dp)) {
                    if(current && line.cues.isNotEmpty()) {
                        HighlightedLine(line,main,time,playing,ink,size,focus)
                    } else Text(main,color=ink,fontSize=size.sp,fontWeight=if(current || sing)FontWeight.Bold else FontWeight.Medium,
                        lineHeight=(size+if(focus)12 else 8).sp)
                    if(sub.isNotBlank() && sub!=main) Text(sub,Modifier.fillMaxWidth().padding(top=5.dp),
                        color=if(current)Tide else Quiet.copy(.9f),
                        fontWeight=if(current)FontWeight.SemiBold else FontWeight.Normal,
                        fontSize=if(focus)18.sp else if(large)16.sp else 14.sp,
                        lineHeight=if(focus)27.sp else if(large)24.sp else 21.sp)
                }
            }
        }
        // Show the proposed line separately. Do not move the user's reading anchor until commit.
        if (preview != null && lines.isNotEmpty()) {
            val moment = (preview + adjust).coerceIn(-1, Int.MAX_VALUE.toLong()).toInt()
            val target = lines.getOrNull(LyricTimeline.index(lines, moment))
            Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("lyric-preview"),
                color = Navy, shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(horizontal = 15.dp, vertical = 9.dp)) {
                    Small("定位预览  ·  " + clockText(preview), Apricot, lines = 1)
                    Strong(target?.text?.substringBefore('\n') ?: "前奏", 16, Color.White, lines = 2)
                    val sub = target?.let(::companionLine)
                    if (!sub.isNullOrBlank()) Small(sub, Cloud, lines = 1)
                }
            }
        } else if (manual && lines.isNotEmpty()) FilledTonalButton({manual=false},Modifier.align(Alignment.BottomEnd)) {
            Text("回到当前")
        }
    }
}


/** Limit the fade to the scrolling viewport, leaving controls and the first/last line fully opaque. */
private fun Modifier.fadeLyrics(state:LazyListState)=graphicsLayer {
    compositingStrategy=CompositingStrategy.Offscreen
}.drawWithCache {
    val width=minOf(32.dp.toPx(),size.height*.14f)
    if(width<=0f) return@drawWithCache onDrawBehind {}
    val top=Brush.verticalGradient(listOf(Color.Transparent,Color.Black),endY=width)
    val bottom=Brush.verticalGradient(listOf(Color.Black,Color.Transparent),startY=size.height-width,endY=size.height)
    onDrawWithContent {
        drawContent()
        if(state.canScrollBackward)drawRect(top,blendMode=BlendMode.DstIn)
        if(state.canScrollForward)drawRect(bottom,blendMode=BlendMode.DstIn)
    }
}

/** Only the active line repaints. Measured glyphs and paths are reused until a new cue starts.
 * Rendering stops on pause and never extrapolates a stalled player's clock beyond one sample. */
@Composable
private fun HighlightedLine(line:LyricLine,main:String,time:Int,playing:Boolean,ink:Color,size:Int,focus:Boolean) {
    val clock=remember(line) { mutableIntStateOf(time) }
    var layout by remember(main,size,focus){mutableStateOf<TextLayoutResult?>(null)}
    LaunchedEffect(line,time,playing) {
        clock.intValue=time
        if(!playing)return@LaunchedEffect
        val start=SystemClock.elapsedRealtime()
        while(isActive) {
            withFrameNanos { }
            val elapsed=SystemClock.elapsedRealtime()-start
            if(elapsed>550)break
            clock.intValue=(time+elapsed).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
    val motion=Modifier.drawWithCache {
        val text=layout
        if(text==null || text.layoutInput.text.text!=main) return@drawWithCache onDrawWithContent {drawContent()}
        var last=-2
        var complete:Path?=null
        var current:Path?=null
        var rtl=false
        onDrawWithContent {
            drawContent()
            val at=clock.intValue
            val i=line.cues.binarySearchBy(at){it.start}.let {if(it<0)-it-2 else it}
            val cue=line.cues.getOrNull(i) ?: return@onDrawWithContent
            if(cue.from !in main.indices || cue.until !in (cue.from+1)..main.length)return@onDrawWithContent
            if(last!=i) {
                complete=if(cue.from>0)text.getPathForRange(0,cue.from) else null
                current=text.getPathForRange(cue.from,cue.until)
                rtl=text.getBidiRunDirection(cue.from)==ResolvedTextDirection.Rtl
                last=i
            }
            complete?.let {path-> clipPath(path) { drawText(text,Tide) } }
            current?.let {path->
                val end=cue.end ?: line.cues.getOrNull(i+1)?.start ?: line.end
                val bounds=path.getBounds()
                val fraction=if(end!=null && end>cue.start)((at-cue.start).toFloat()/(end-cue.start)).coerceIn(0f,1f) else 0f
                clipPath(path) {
                    drawText(text,if(fraction==1f)Tide else Copper)
                    if(fraction>0f && fraction<1f) {
                        val distance=fraction*bounds.width
                        val left=if(rtl)bounds.right-distance else bounds.left
                        val right=if(rtl)bounds.right else bounds.left+distance
                        clipRect(left,bounds.top,right,bounds.bottom) { drawText(text,Tide) }
                    }
                }
            }
        }
    }
    Text(main,modifier=motion,color=ink,fontSize=size.sp,fontWeight=FontWeight.Bold,
        lineHeight=(size+if(focus)12 else 8).sp,onTextLayout={layout=it})
}
