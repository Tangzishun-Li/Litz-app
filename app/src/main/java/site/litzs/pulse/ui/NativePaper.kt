package site.litzs.pulse.ui

import android.graphics.Color as AColor
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import io.legado.app.feature.reader.core.gesture.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.reader.*

/** A downward pull in paginated mode never steals a selection, horizontal turn or scroll. */
@Composable
internal fun BoxScope.BookmarkPull(r: ReadingSession,content:@Composable ()->Unit) {
    val enabled=r.style.pullMark && !r.book.fixed && !r.style.scrolling && !r.viewingPicture && !r.visible && !r.busy
    var value by remember{mutableFloatStateOf(0f)}
    val feedback=LocalHapticFeedback.current
    val scale=LocalDensity.current.density
    val threshold=PullBookmarkDefaults.ACTIVATION_DISTANCE_DP*scale
    Box(Modifier.fillMaxSize().pointerInput(enabled,threshold){
        if(enabled)awaitEachGesture {
            val down=awaitFirstDown(false,pass=PointerEventPass.Initial)
            val config=PullBookmarkDefaults.config(threshold)
            var dragging=false
            try {
                while(true) {
                    val event=awaitPointerEvent(PointerEventPass.Initial)
                    val p=event.changes.singleOrNull()?:break
                    val offset=p.position-down.position
                    if(p.id!=down.id||p.isConsumed||r.selection!=null||r.draft!=null)break
                    if(!dragging && offset.getDistance()<viewConfiguration.touchSlop){
                        if(!p.pressed)break
                        continue
                    }
                    if(!dragging && p.uptimeMillis-down.uptimeMillis>viewConfiguration.longPressTimeoutMillis)break
                    val drag=PullBookmarkGesture.drag(offset.x,offset.y,size.height.toFloat(),enabled,true,r.selection!=null,config)
                    val claim=PullBookmarkGesture.claim(false,drag)
                    if(!dragging && claim.isReleased)break
                    p.consume()
                    if(!p.pressed){
                        if(PullBookmarkGesture.shouldToggleOnRelease(dragging,drag))r.mark()
                        break
                    }
                    dragging=true
                    if(value<threshold && drag.isArmed)feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                    value=drag.pageOffsetPx
                }
            } finally {value=0f}
        }
    }) {content()}
    if(value>0f){
        Row(Modifier.align(Alignment.TopCenter).padding(top=10.dp).graphicsLayer{
            alpha=(value/threshold*1.7f).coerceAtMost(1f)
            translationY=(value*.18f).coerceAtMost(32*scale)
        }.background(Navy,CircleShape).padding(vertical=10.dp,horizontal=16.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)){
            Glyph(Mark.BOOKMARK,if(value>=threshold)Foam else Cloud,18.dp)
            Strong((if(value>=threshold)"松开" else "下拉") + (if(r.currentMark!=null)"移除书签" else "添加书签"),14,Ink)
        }
    }
}

@Composable
internal fun NativePaper(r:ReadingSession,afterDraw:((section:Int,page:Int)->Unit)?=null){
    var bounds by remember{mutableStateOf(IntSize.Zero)}
    val s=r.style
    val scale=LocalDensity.current.density
    val book=r.book
    // Footer labels, playback or keyboard preferences do not invalidate cached pages.
    val type=s.copy(animate=false,turnMs=110,rate=30,tap=0,tapZones="",volume=false,pageKeys=true,awake=false,brightness=-1,
        pullMark=false,heading=0,footer=false,showTime=false,showPage=false,showProgress=false,folioSize=12,rules=false)
    val layout=remember(bounds,scale,type,book){
        if(bounds.width<100||bounds.height<100)null else NativeLayout(r.context,book,type,bounds.width,bounds.height,scale)
    }
    var shown by remember {mutableStateOf<NativePage?>(null)}
    DisposableEffect(r) { onDispose { r.cast.nativePage = null } }
    var hit by remember {mutableStateOf<IntRange?>(null)}
    var drag by remember {mutableFloatStateOf(0f)}
    val shift by animateFloatAsState(drag,tween(if(drag==0f)125 else 15),label="跟随翻页")
    LaunchedEffect(layout) {
        val engine=layout?:return@LaunchedEffect
        suspend fun place(index:Int,at:Int?=null,point:Pointer?=null,fraction:Float?=null,
                          search:Boolean=false,reflow:Boolean=false){
            if(index !in 0 until r.available){
                r.auto=false
                r.message(if(index<0)"已经在首页" else if(r.restricted)r.paceBoundary else "已经到末页")
                return
            }
            val pages=try{engine.pages(index)}catch(e:java.io.FileNotFoundException){
                currentCoroutineContext().ensureActive()
                if(!book.online)throw e
                r.busy=false
                r.pendingSection=index
                r.auto=false
                return
            }
            currentCoroutineContext().ensureActive()
            val target=point?.let{pages.first().text.range(it.cfi)}
            val p=when{
                at!=null -> at
                target!=null -> pages.indexOfLast{it.first<=target.first}
                fraction!=null -> (fraction*pages.size).toInt()
                point!=null && point.offset>0 -> point.offset/(bounds.height.coerceAtLeast(1))
                else -> 0
            }.coerceIn(pages.indices)
            val page=pages[p]
            hit=if(search)target else null
            r.endSelection()
            val visible=page.pointer(book.pages.size)
            // Resizing under a search keyboard can repaginate several times. Retain the
            // passage we were reading, or each intermediate page start moves us back.
            r.position=if(reflow && point!=null && target!=null && target.first in page.span)
                point.copy(counter=visible.counter) else visible
            shown=page
            r.cast.nativePage=page
            r.busy=false
        }
        try {
            coroutineScope {
                var currentJob:Job?=launch(start=CoroutineStart.UNDISPATCHED) {
                    val anchor=r.layoutPoint
                    place(anchor.section,point=anchor,reflow=shown?.text?.index==anchor.section && !r.previewing)
                }
                for(move in r.moves) {
                    when(move) {
                        is NativeMove.By -> {
                            currentJob?.join()
                            val p=shown?:continue
                            val next=p.number+move.delta
                            when {
                                next<0->place(p.text.index-1,at=Int.MAX_VALUE)
                                next>=p.count->place(p.text.index+1,at=0)
                                else->place(p.text.index,at=next)
                            }
                        }
                        else->{
                            currentJob?.cancel()
                            currentJob=launch(start=CoroutineStart.UNDISPATCHED) {
                                when(move) {
                                    is NativeMove.To->place(move.point.section,point=move.point,search=move.hit)
                                    is NativeMove.Fraction->place(move.index,fraction=move.part)
                                    else -> Unit
                                }
                            }
                        }
                    }
                }
            }
        }catch(e:CancellationException){throw e}
        catch(_:Exception){
            r.style.let{r.set(it.copy(nativePages=false))}
            r.message("本章改用兼容排版，可在翻页设置中重新开启原生分页")
        }
    }
    val current=shown
    LaunchedEffect(current?.text?.index,layout){
        if(current!=null && layout!=null){
            delay(75)
            val i=current.text.index
            for(next in listOf(i+1,i-1)){
                if(next !in 0 until r.available)continue
                try{layout.pages(next)}catch(e:CancellationException){throw e}catch(_:Exception){}
            }
        }
    }
    LaunchedEffect(current,r.notes){
        r.nativeMark=current?.let{p->r.notes.firstOrNull{n->
            n.bookmark && n.point.section==p.text.index && p.text.range(n.point.cfi)?.first?.let{it in p.span}==true
        }?.id}
    }
    val feedback=LocalHapticFeedback.current
    val controls=Modifier.fillMaxSize().clipToBounds().onSizeChanged{bounds=it}
        .pointerInput(current){
            val p=current?:return@pointerInput
            detectTapGestures { xy->
                val elem=p.nearest(xy.x,xy.y)
                val saved=if(elem==null||r.visible||r.selection!=null||!elem.bounds.contains(xy.x,xy.y))null else
                    r.notes.firstOrNull{note->!note.bookmark && note.point.section==p.text.index &&
                        p.text.range(note.point.cfi)?.contains(elem.chapterPosition)==true}
                if(saved!=null)r.draft=saved
                else r.tap(xy.x/size.width,xy.y/size.height)
            }
        }
        .pointerInput(current){
            try{
                awaitEachGesture {
                    val down=awaitFirstDown(requireUnconsumed=false)
                    if(r.reserved(down.position.x/size.width) || r.selection!=null || r.visible)
                        return@awaitEachGesture
                    val first=awaitHorizontalTouchSlopOrCancellation(down.id){p,dx->
                        if(r.selection==null && !r.visible) {
                            drag=dx
                            p.consume()
                        }
                    }?:return@awaitEachGesture
                    val complete=horizontalDrag(first.id){change->
                        if(r.selection==null && !r.visible){
                            drag=(drag+change.positionChange().x).coerceIn(-size.width.toFloat(),size.width.toFloat())
                            change.consume()
                        }
                    }
                    if(complete && abs(drag)>=size.width*.12f)r.turn(drag<0)
                    drag=0f
                }
            }finally{drag=0f}
        }
        .pointerInput(current) {
            val page=current?:return@pointerInput
            var anchor=0
            var length=1
            fun select(range:IntRange){
                val text=page.text.body.substring(range.first,(range.last+1).coerceAtMost(page.text.body.length))
                r.selection=Jot(page.pointer(r.count,range),text)
            }
            detectDragGesturesAfterLongPress(onDragStart={at->
                page.nearest(at.x,at.y)?.let{
                    feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                    r.auto=false
                    anchor=it.chapterPosition
                    length=it.value.length
                    select(anchor until anchor+length)
                }
            }){change,_->
                val g=page.nearest(change.position.x,change.position.y)
                if(g!=null){
                    change.consume()
                    select(min(g.chapterPosition,anchor) until max(g.chapterPosition+g.value.length,anchor+length))
                }
            }
        }
    Box(controls){
        if(current==null||layout==null)return@Box
        AnimatedContent(current,Modifier.fillMaxSize().graphicsLayer {translationX=shift*.62f},
            transitionSpec={
                val forward=targetState.text.index>initialState.text.index||
                    (targetState.text.index==initialState.text.index && targetState.number>initialState.number)
                val sign=if(forward)1 else -1
                if(!s.animate || initialState.text.index==targetState.text.index && initialState.number==targetState.number)
                    EnterTransition.None togetherWith ExitTransition.None
                else (slideInHorizontally(tween(s.turnMs)){sign*it/3}+fadeIn(tween(s.turnMs))) togetherWith
                    (slideOutHorizontally(tween(s.turnMs)){-sign*it/2}+fadeOut(tween(s.turnMs)))
            },label="原生书页"){page->
                val highlights=remember(page,r.notes,r.selection,hit){
                    val list=mutableListOf<Pair<IntRange,Color>>()
                    for(n in r.notes)if(!n.bookmark && n.point.section==page.text.index)
                        page.text.range(n.point.cfi)?.let {list.add(it to Color(AColor.parseColor(Notebook.paint[n.color.coerceIn(Notebook.paint.indices)])).copy(alpha=.36f))}
                    if(page===current) {
                        r.selection?.let{page.text.range(it.point.cfi)}?.let{list.add(it to Color(0x724d88fc))}
                        hit?.let{list.add(it to Color(0x66ffc754))}
                    }
                    list
                }
                Canvas(Modifier.fillMaxSize().background(r.background).semantics{
                    contentDescription=page.text.body.substring(page.first,page.end)
                    customActions=listOf(CustomAccessibilityAction("下一页"){r.turn(true);true},CustomAccessibilityAction("上一页"){r.turn(false);true},
                        CustomAccessibilityAction("阅读设置"){r.visible=true;true})
                }){
                    for((range,color)in highlights)for(g in page.glyphs)if(g.chapterPosition in range){
                        val b=g.bounds
                        drawRect(color,Offset(b.left,b.top),Size(b.width.coerceAtLeast(1f),b.height))
                    }
                    drawIntoCanvas { canvas->
                        val c=canvas.nativeCanvas
                        for(g in page.glyphs)c.drawText(g.value,g.bounds.left+g.glyphOffsetX,g.baselinePx,
                            if(g.emphasized)layout.titlePaint else layout.paint)
                    }
                    afterDraw?.invoke(page.text.index,page.number)
                }
        }
    }
}
