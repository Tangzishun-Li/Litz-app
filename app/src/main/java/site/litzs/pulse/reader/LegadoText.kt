package site.litzs.pulse.reader

import android.content.Context
import io.legado.app.feature.reader.core.selection.*
import io.legado.app.feature.reader.core.semantic.ReaderSemanticLocation
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import io.legado.app.feature.reader.core.gesture.ReaderTapActionGrid
import io.legado.app.feature.reader.core.layout.*
import io.legado.app.feature.reader.core.model.*
import java.io.File
import kotlinx.coroutines.*
import site.litzs.pulse.R
import site.litzs.pulse.data.*

internal const val DEFAULT_GRID = "2,10,1,2,0,1,2,7,1"
internal val tapNames = linkedMapOf(1 to "下一页",2 to "上一页",0 to "菜单",7 to "书签",10 to "目录",
    3 to "下一章",4 to "上一章",11 to "搜索",-1 to "无动作")
internal fun gridValues(raw:String):List<Int> {
    val v=raw.split(',').mapNotNull { it.toIntOrNull() }
    return v.takeIf { it.size==9 && 0 in it && it.all(tapNames::containsKey) }
        ?: DEFAULT_GRID.split(',').map(String::toInt)
}
internal fun actionGrid(raw:String):ReaderTapActionGrid = gridValues(raw).let{
    ReaderTapActionGrid.fromLegacyValues(it[0],it[1],it[2],it[3],it[4],it[5],it[6],it[7],it[8])
}

internal sealed interface NativeMove {
    data class To(val point:Pointer,val hit:Boolean=false):NativeMove
    data class By(val delta:Int):NativeMove
    data class Fraction(val index:Int,val part:Float):NativeMove
}

/**
 * Use precisely the h2, p and br sequence used by BookFiles.html. Keep offsets in UTF-16,
 * matching DOM Range. A CFI remains valid after switching between Android and reflow layout.
 */
internal class ChapterText(val index:Int, val paragraphs:List<String>,
    private val original:ChapterText?=null, private val map:Projection?=null,
    private val order:ParagraphOrder?=null) {
    val body=paragraphs.joinToString("\n")
    private val starts=IntArray(paragraphs.size).apply {
        for(i in 1 until size)this[i]=this[i-1]+paragraphs[i-1].length+1
    }
    fun start(line:Int)=starts[line]
    fun line(offset:Int):Int = starts.binarySearch(offset.coerceIn(0,body.length)).let{if(it<0)-it-2 else it}
    private fun segment(value:Int):String {
        val offset=value.coerceIn(0,body.length)
        val i=line(offset)
        return "/"+(2*(i+1))+"/1:"+(offset-starts[i])
    }
    fun cfi(from:Int,end:Int=from):String {
        if(original!=null && order!=null){
            fun origin(n:Int):Int {
                val l=line(n)
                val raw=order.source(l).coerceIn(original.paragraphs.indices)
                return original.start(raw)+(n-start(l)).coerceIn(0,original.paragraphs[raw].length)
            }
            return original.cfi(origin(from),origin(end))
        }
        if(original!=null && map!=null)return original.cfi(map.source(from),map.source(end))
        val path="/6/"+(2*(index+1))+"!/4"
        return "epubcfi("+path+(if(end<=from)segment(from) else ","+segment(from)+","+segment(end))+")"
    }
    fun range(cfi:String):IntRange? {
        if(original!=null && order!=null){
            fun placed(n:Int):Int{
                val raw=original.line(n)
                val i=order.display(raw).coerceIn(paragraphs.indices)
                return start(i)+(n-original.start(raw)).coerceIn(0,paragraphs[i].length)
            }
            val range=original.range(cfi)?:return null
            val a=placed(range.first)
            return a..maxOf(a,placed(range.last))
        }
        if(original!=null && map!=null){
            val raw=original.range(cfi)?:return null
            val a=map.display(raw.first)
            return a until maxOf(a+1,map.display(raw.last+1))
        }
        if(!cfi.startsWith("epubcfi(")||'!' !in cfi)return null
        val parts=cfi.substringAfter('!').removeSuffix(")").split(',')
        fun position(path:String):Int? {
            val m=ref.find(path)?:return null
            val i=((m.groupValues[1].toIntOrNull()?:return null)/2-1).coerceIn(0,paragraphs.lastIndex)
            return starts[i]+(m.groupValues[2].toIntOrNull()?:0).coerceIn(0,paragraphs[i].length)
        }
        if(parts.size==3){
            val a=position(parts[0]+parts[1])?:return null
            val b=position(parts[0]+parts[2])?:a+1
            return a until b.coerceAtLeast(a+1)
        }
        val a=position(parts.first())?:return null
        return a..a
    }
    companion object {
        private val ref=Regex("""^/4/(\d+)(?:/1)?(?::(\d+))?""")
        fun read(ctx:Context,v:Volume,i:Int):ChapterText {
            val input=ChapterInput.load(ctx,v,i)
            val order=input.change(ReadingCleanup.plan(ctx,v))
            val rawLines=input.raw
            val rawText=if(order==null)rawLines.joinToString("\n") else input.text(order)
            val title=ReadingCleanup.trace(ctx,v,input.title,true,mapping=true)
            val clean=ReadingCleanup.trace(ctx,v,rawText,false,mapping=true)
            val source=ChapterText(i,listOf(input.title)+rawLines)
            val edited=if(order==null)source else ChapterText(i,listOf(input.title)+rawText.split('\n'),source,order=order)
            if(title.same && clean.same)return edited
            val mapped=title.join(clean,input.title.length)
            return ChapterText(i,mapped.value.split('\n'),edited,mapped)
        }
    }
}

internal data class ScanSummary(val checked:Int,val missing:Int,val failed:Int,val hits:Int) {
    fun label()=buildString {
        append(if(hits>=1000)"已显示前 1000 处" else "找到 $hits 处")
        append(" · 已查 $checked 节")
        if(missing>0)append(" · $missing 节未缓存")
        if(failed>0)append(" · $failed 节读取失败")
    }
}

internal suspend fun findText(ctx: Context, v: Volume, range: IntRange, needle: String, exact: Boolean,
                              regex: Boolean = false, onHits: (List<Found>) -> Unit) = withContext(Dispatchers.IO) {
    require(needle.isNotEmpty())
    val pattern = if (regex) com.google.re2j.Pattern.compile(needle,
        if (exact) 0 else com.google.re2j.Pattern.CASE_INSENSITIVE) else null
    var total=0
    var missing=0
    var failed=0
    var checked=0
    val pending=ArrayList<Found>()
    for (i in range) {
        ensureActive()
        if (v.online && !File(ReaderStore.folder(ctx,v.id),v.pages[i].src).isFile) { missing++;continue }
        val s=try { ChapterText.read(ctx,v,i) } catch(e:CancellationException){ throw e }
            catch(_:Exception) { failed++;continue }
        checked++
        var offset=0
        val matcher=pattern?.matcher(s.body)
        val occurrences=mutableMapOf<String,Int>()
        while (total<1000 && offset < s.body.length) {
            ensureActive()
            val start: Int
            val end: Int
            if (matcher == null) {
                start=s.body.indexOf(needle,offset,ignoreCase=!exact)
                if (start < 0) break
                end=start+needle.length
            } else {
                if (!matcher.find()) break
                start=matcher.start()
                end=matcher.end()
            }
            offset=maxOf(end,start+1)
            if (end <= start || !ReaderSemanticLocation.isValidOffset(s.body,start) ||
                !ReaderSemanticLocation.isValidOffset(s.body,end)) continue
            val anchor=if (end-start<=256) s.body.substring(start,end) else ""
            val nth=occurrences[anchor] ?: 0
            occurrences[anchor]=nth+1
            val quote=s.body.substring((start-28).coerceAtLeast(0),minOf(end+45,s.body.length,start+220))
            pending.add(Found(Pointer(i,s.cfi(start,end),i*100/v.pages.size,v.pages[i].title,quote),quote,
                anchor,ReaderSearchRequest(start,end-start,nth,false),regex))
            total++
            if (pending.size>=32) {
                val hits=pending.toList()
                withContext(Dispatchers.Main){onHits(hits)}
                pending.clear()
            }
        }
        if (total>=1000) break
    }
    if (pending.isNotEmpty()) withContext(Dispatchers.Main){onHits(pending)}
    ScanSummary(checked,missing,failed,total)
}

/** Resolve against the current chapter, not the previous layout's page number. */
internal fun locateResult(src: ChapterText, hit: Found): Pointer? {
    val request = hit.anchor ?: return hit.dest
    if (hit.excerpt.isEmpty()) return hit.dest
    val original = request.directIndex
    val target = if (hit.expression && src.body.regionMatches(original,hit.excerpt,0,hit.excerpt.length))
        ReaderSearchMatch(original,hit.excerpt.length)
    else ReaderSearchMatcher.find(src.body,hit.excerpt,request) ?: return null
    return hit.dest.copy(cfi=src.cfi(target.start,target.start+target.length))
}

internal class NativePage(val text:ChapterText, val number:Int,val count:Int,
                               val glyphs:List<ReaderElement.Text>,val first:Int,val end:Int){
    val span get()=first until end
    fun pointer(total:Int,range:IntRange?=null):Pointer{
        val at=range?.first?:first
        val cfi=if(range==null)text.cfi(at) else text.cfi(at,range.last+1)
        val percent=if(number==count-1 && text.index==total-1)100 else
            ((text.index+at.toFloat()/text.body.length.coerceAtLeast(1))*100/total).toInt()
        return Pointer(text.index,cfi,percent,text.paragraphs[0],
            text.body.substring(at.coerceAtMost(text.body.length),(at+96).coerceAtMost(text.body.length)).trim(),
            0,""+(number+1)+" / "+count)
    }
    fun nearest(x:Float,y:Float)=glyphs.minByOrNull{g->
        val b=g.bounds
        val dx=x-x.coerceIn(b.left,b.right.coerceAtLeast(b.left))
        val dy=y-y.coerceIn(b.top,b.bottom.coerceAtLeast(b.top))
        dx*dx+dy*dy*5
    }
}

internal class NativeLayout(val context: Context, val book:Volume, val style:ReadingStyle,
                           val width:Int,val height:Int,val density:Float){
    private val font by lazy{
        when(style.family){
            0->ResourcesCompat.getFont(context,R.font.lxgw_wenkai_regular)
            1->ResourcesCompat.getFont(context,R.font.lxgw_wenkai_medium)
            3->Typeface.SERIF
            5->runCatching{Typeface.createFromFile(File(context.filesDir,"reader-font"))}.getOrNull()
            else->Typeface.SANS_SERIF
        } ?: Typeface.DEFAULT
    }
    val paint by lazy { TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply{
        typeface=font
        isFakeBoldText=this@NativeLayout.style.bold
        density=this@NativeLayout.density
        textSize=this@NativeLayout.style.size*density
        color=android.graphics.Color.parseColor(this@NativeLayout.style.stock.ink)
    } }
    val titlePaint by lazy { TextPaint(paint).apply{textSize*=this@NativeLayout.style.titleScale/100f;isFakeBoldText=true} }
    private val cache=android.util.LruCache<Int,List<NativePage>>(3)
    private val locks=List(3){kotlinx.coroutines.sync.Mutex()}
    suspend fun pages(index:Int):List<NativePage> {
        currentCoroutineContext().ensureActive()
        cache[index]?.let { return it }
        return withContext(Dispatchers.Default) {
            val mutex=locks[index%3]
            mutex.lock()
            try {
                cache[index] ?: run {
                    val src=withContext(Dispatchers.IO){ ChapterText.read(context,book,index) }
                    ensureActive()
                    measure(src).also{ensureActive();cache.put(index,it)}
                }
            } finally {mutex.unlock()}
        }
    }

    private suspend fun measure(src:ChapterText):List<NativePage>{
        val columns=if(width/density>=560)style.columns else 1
        val side=(style.side*density).coerceAtMost(width/columns*.23f)
        val top=(style.margin*density).coerceAtMost(height*.12f)
        val right=(style.rightInset*density).coerceAtMost(width/columns*.23f)
        val bottom=(style.bottomInset*density).coerceAtMost(height*.12f)
        val px=paint.textSize
        val line=px*style.line/100f
        val fm=paint.fontMetrics
        val baseline=(line-fm.ascent-fm.descent)*.5f
        val cfg=ReaderPaginationConfig(src.index,src.paragraphs.first(),width,height,side,top,right,bottom,
            line,baseline,px*style.gap/100f,px*style.spacing/25f,
            titleTopSpacingPx=px*.36f,titleBottomSpacingPx=px*style.titleGap/100f,columnCount=columns)
        val spans=ArrayList<ReaderMeasuredBlock>()
        val normal=ReaderTextStyle(paint.color,px)
        val heading=ReaderTextStyle(titlePaint.color,titlePaint.textSize,fontWeight=600)
        require(src.body.length<=80_000 && src.paragraphs.size<=12000)
        src.paragraphs.forEachIndexed { i,text->
            currentCoroutineContext().ensureActive()
            if(text.isBlank()){
                spans.add(ReaderMeasuredBlock.BlankLine(src.start(i),line*.65f,1f))
            } else {
                val title=i==0
                val brush=if(title)titlePaint else paint
                val data=FloatArray(text.length)
                brush.getTextWidths(text,data)
                val clusters=clusterGlyphs(text,data)
                var offset=src.start(i)
                val glyphs=clusters.text.mapIndexed { j,word->
                    ReaderMeasuredInlineItem.Text(word,clusters.widthsPx[j],if(title)heading else normal,
                        offset).also{offset+=word.length}
                }
                val spacing=if(title)line*1.16f*(style.titleScale/124f) else line
                val metrics=brush.fontMetrics
                val align=if(style.align&&!title)ReaderTextAlignment.JUSTIFY else ReaderTextAlignment.START
                spans.add(ReaderMeasuredBlock.InlineParagraph(glyphs,if(title)0 else style.indent,align,
                    spacing,(spacing-metrics.ascent-metrics.descent)*.5f,brush.textSize,emphasized=title,
                    indentWidthPx=if(title)0f else (style.indent*px).coerceAtMost(cfg.contentWidthPx*.45f),
                    justifyAtWordBoundaries=text.count{it==' '}>3))
            }
        }
        val raw=ReaderPaginator.paginateBlocks(spans,cfg)
        currentCoroutineContext().ensureActive()
        val pages=raw.map{it.elements.filterIsInstance<ReaderElement.Text>()}.filter{it.isNotEmpty()}
        require(pages.isNotEmpty())
        return pages.mapIndexed { n,glyphs->
            val last=pages.getOrNull(n+1)?.first()?.chapterPosition?:src.body.length
            NativePage(src,n,pages.size,glyphs,if(n==0)0 else glyphs.first().chapterPosition,last)
        }
    }
}
