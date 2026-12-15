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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun SongWords(t: Track, p: Pairing?, deck: Deck, focus: Boolean, expand: () -> Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val prefs=remember { SongLyrics.prefs(c) }
    val revision by SongLyrics.revision.collectAsStateWithLifecycle()
    val inside by SongLyrics.embedded.collectAsStateWithLifecycle()
    val nas by NasAccess.changes.collectAsStateWithLifecycle()
    var page by remember { mutableStateOf<WordsPage?>(null) }
    var choice by rememberSaveable(t.key) { mutableIntStateOf(prefs.getInt("version:"+t.key,0)) }
    var sub by rememberSaveable(t.key) { mutableIntStateOf(-1) }
    var offset by remember(t.key) { mutableIntStateOf(prefs.getInt(t.key,0)) }
    var sing by rememberSaveable { mutableStateOf(prefs.getBoolean("sing-view",false)) }
    var adjust by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf(false) }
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
    }
    val all=page?.versions.orEmpty()
    val primary=all.getOrNull(choice) ?: all.firstOrNull()
    val lines=primary?.lines.orEmpty()
    val translated=remember(lines) { lines.any { it.translation.isNotBlank() } }
    val phonetic=remember(lines) { lines.any { it.phonetic.isNotBlank() } }
    val timed=remember(all,primary) { all.indices.filter { all[it]!=primary && all[it].lines.isNotEmpty() } }
    val companion=if(sub==-1) when {
        translated -> -2
        phonetic -> -3
        else -> timed.firstOrNull { all[it].label.startsWith("译词") } ?: -4
    } else sub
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
        val accent=ButtonDefaults.textButtonColors(contentColor=Tide)
        val neutral=ButtonDefaults.textButtonColors(contentColor=Navy)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment=Alignment.CenterVertically) {
            FilledTonalButton(expand,Modifier.heightIn(min=36.dp),
                colors=ButtonDefaults.filledTonalButtonColors(containerColor=Navy,contentColor=Color.White),
                contentPadding=PaddingValues(horizontal=15.dp,vertical=7.dp)) { Text(if(focus)"退出全屏" else "全屏") }
            if(lines.isNotEmpty()) {
                TextButton({adjust=!adjust},colors=if(adjust)accent else neutral) {
                    Text(if(offset==0)"校准歌词" else (if(offset>0)"提前 " else "延后 ")+kotlin.math.abs(offset)+" ms")
                }
                TextButton({sing=!sing;prefs.edit().putBoolean("sing-view",sing).apply()},colors=if(sing)accent else neutral) {
                    Text(if(sing)"标准模式" else "跟唱")
                }
            }
            Box {
                IconButton({menu=true}) { Glyph(Mark.MORE,Navy,20.dp,"歌词选项") }
                DropdownMenu(menu,{menu=false}) {
                    if (primary!=null) DropdownMenuItem(text={Text("当前 · "+primary.label)}, onClick={menu=false})
                    if (all.size>1) DropdownMenuItem(text={Text("选择主歌词")},onClick={menu=false;source=true})
                    if(translated || phonetic || timed.isNotEmpty()) {
                        HorizontalDivider()
                        fun label(i:Int,s:String)=s+if(companion==i)"  ·  已选" else ""
                        if(translated) DropdownMenuItem(text={Text(label(-2,"副行 · 翻译"))},onClick={sub=-2;menu=false})
                        if(phonetic) DropdownMenuItem(text={Text(label(-3,"副行 · 音译"))},onClick={sub=-3;menu=false})
                        timed.forEach { i ->
                            DropdownMenuItem(text={Text(label(i,"副行 · "+all[i].label))},onClick={sub=i;menu=false})
                        }
                        DropdownMenuItem(text={Text(label(-4,"关闭副行"))},onClick={sub=-4;menu=false})
                        HorizontalDivider()
                    }
                    DropdownMenuItem(text={Text("导入本机歌词")},onClick={menu=false;pickFile.launch(arrayOf("*/*"))})
                    if (page?.custom==true) DropdownMenuItem(text={Text("移除手选歌词")},onClick={menu=false;removing=true})
                    DropdownMenuItem(text={Text(if(page?.instrumental==true)"恢复查词" else "标为纯音乐")},onClick={
                        menu=false;SongLyrics.instrumental(c,t,page?.instrumental!=true)
                    })
                    if (page?.instrumental!=true) DropdownMenuItem(text={Text("重新读取")},onClick={retry++;menu=false})
                }
                DropdownMenu(source,{source=false}) {
                    all.forEachIndexed { i,item ->
                        DropdownMenuItem(text={Text(item.label)},onClick={choice=i;sub=-1;source=false;prefs.edit().putInt("version:"+t.key,i).apply();site.litzs.pulse.widget.RecordCards.refresh(c)})
                    }
                }
            }
        }
        if (adjust) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            TextButton({change(offset-200)}){Text("晚 0.2 秒")}
            TextButton({change(0)}){Text("复位")}
            TextButton({change(offset+200)}){Text("早 0.2 秒")}
        }
        if (problem.isNotBlank()) Small(problem,Copper,lines=3)
        if (companion>=0 && paired.isEmpty() && lines.isNotEmpty()) Small("暂无时间匹配的副行，可在歌词选项中单独查看。")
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
                TimedLyrics(primary.raw,deck.position.coerceIn(0,Int.MAX_VALUE.toLong()).toInt(),deck.seekable,
                    large=true,adjust=offset,parsed=lines,playing=deck.playing,focus=focus,sing=sing,
                    secondary=companion,paired=paired) { LitzPlayer.seek(c,it.toLong()) }
            }
        }
    }
}

@Composable
internal fun TimedLyrics(raw: String?, position: Int, ready: Boolean, large: Boolean = false, adjust: Int = 0,
    parsed: List<LyricLine>? = null, playing:Boolean=false, focus:Boolean=false, sing:Boolean=false,
    secondary:Int=-2, paired:Map<Int,String> = emptyMap(), seek: (Int) -> Unit) {
    val lines=parsed ?: remember(raw) { LyricTimeline.parse(raw.orEmpty()) }
    val time=(position.toLong()+adjust).coerceIn(-1,Int.MAX_VALUE.toLong()).toInt()
    val active=LyricTimeline.index(lines,time)
    val state=rememberLazyListState()
    var manual by remember(raw) {mutableStateOf(false)}
    val dragging by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if(dragging)manual=true }
    LaunchedEffect(active,manual,raw,focus,sing) {
        if (!manual && active>=0) {
            val target=if (large) active else (active-1).coerceAtLeast(0)
            val anchor=if (large) -(state.layoutInfo.viewportSize.height * if(focus) .32f else .21f).toInt() else 0
            if (kotlin.math.abs(target-state.firstVisibleItemIndex)>12) state.scrollToItem(target,anchor)
            else state.animateScrollToItem(target,anchor)
        }
    }
    Box(if(large)Modifier.fillMaxSize() else Modifier.fillMaxWidth().heightIn(max=230.dp)) {
        if(lines.isEmpty()) {
            Text(raw.orEmpty(),Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                color=Print,fontSize=if(focus)24.sp else 18.sp,lineHeight=if(focus)39.sp else 30.sp)
        } else LazyColumn(state = state,
            modifier=if(large)Modifier.fillMaxSize() else Modifier.fillMaxWidth().heightIn(max=198.dp),
            contentPadding=PaddingValues(top=6.dp,bottom=if(large)100.dp else 8.dp)) {
            itemsIndexed(lines) { index,line ->
                val current=index==active
                val main=if(large && line.translation.isNotEmpty())line.text.substringBefore('\n') else line.text
                val sub=when (secondary) {-2->line.translation;-3->line.phonetic;else->paired[line.at].orEmpty()}
                val size=when { !large->15;sing && focus->34;sing->27;focus->26;else->20 }
                val ink by animateColorAsState(when {
                    current -> if (large) Navy else Tide
                    !large -> Print
                    sing -> Quiet.copy(.58f)
                    else -> Quiet.copy(.88f)
                },tween(220),label="歌词明暗")
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .clickable(enabled=ready) {manual=false;seek((line.at-adjust).coerceAtLeast(0))}
                    .padding(horizontal=10.dp,vertical=if(focus)12.dp else if(large)8.dp else 6.dp)) {
                    val cursor=if(current && line.cues.isNotEmpty()) wordCursor(time,playing,line) else -1
                    val content=remember(main,cursor) {
                        buildAnnotatedString {
                            append(main)
                            line.cues.getOrNull(cursor)?.let { cue ->
                                if(cue.from<cue.until && cue.until<=main.length) {
                                    addStyle(SpanStyle(color=Tide),0,cue.from)
                                    addStyle(SpanStyle(color=Copper,background=Apricot.copy(alpha=.30f)),cue.from,cue.until)
                                }
                            }
                        }
                    }
                    Text(content,color=ink,fontSize=size.sp,fontWeight=if(current || sing)FontWeight.Bold else FontWeight.Medium,
                        lineHeight=(size+if(focus)12 else 8).sp)
                    if(sub.isNotBlank() && sub!=main) Text(sub,Modifier.padding(top=5.dp),
                        color=if(current)Tide else Quiet,fontSize=if(focus)18.sp else 14.sp,lineHeight=if(focus)27.sp else 21.sp)
                }
            }
        }
        if (manual && lines.isNotEmpty()) FilledTonalButton({manual=false},Modifier.align(Alignment.BottomEnd)) {
            Text("回到当前")
        }
    }
}

/** Smooth the playhead only inside a timed line. Never invent missing timestamps. */
@Composable
private fun wordCursor(time:Int, playing:Boolean, line:LyricLine):Int {
    val cursor by produceState(line.wordAt(time),line,time,playing) {
        val start=SystemClock.elapsedRealtime()
        value=line.wordAt(time)
        if (playing) while (isActive) {
            val elapsed=SystemClock.elapsedRealtime()-start
            if(elapsed>550)break
            val at=time+elapsed.toInt()
            value=line.wordAt(at)
            val boundary=line.cues.firstOrNull { it.start>at }?.start
            val end=line.cues.getOrNull(value)?.end
            val next=minOf(boundary ?: Int.MAX_VALUE,end ?: Int.MAX_VALUE)
            if (next==Int.MAX_VALUE || next-at>550)break
            delay((next-at).coerceAtLeast(12).toLong())
        }
    }
    return cursor
}
