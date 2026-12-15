package site.litzs.pulse.reader

import android.content.Context
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.Volume

/**
 * Re-splitting adds display headings and newlines. Locate points by their order in the
 * original non-whitespace UTF-16 stream. Never count synthetic headings twice. Keep
 * only a handful of raw parts when moving many bookmarks and highlights.
 */
internal class TextReflow(private val c:Context,private val old:Volume,private val fresh:Volume){
    private val before=LongArray(old.pages.size+1)
    private val after=LongArray(fresh.pages.size+1)
    private class Section(val text:ChapterText,val omit:Int){
        val positions=IntArray(text.body.length-omit+1).apply {
            for(k in 1..lastIndex)this[k]=this[k-1]+if(text.body[k+omit-1].isWhitespace())0 else 1
        }
        fun ordinal(point:Int)=positions[(point-omit).coerceIn(positions.indices)].toLong()
        fun index(wanted:Long):Int {
            var a=0;var b=positions.lastIndex
            while(a<b){
                val mid=(a+b+1) ushr 1
                if(positions[mid]<=wanted)a=mid else b=mid-1
            }
            return (omit+a).coerceAtMost(text.body.length)
        }
    }
    private val parts=android.util.LruCache<String,Section>(5)
    private fun part(v:Volume,i:Int):Section{
        val id=v.pages[i].src
        return parts.get(id)?:run {
            val input=ChapterInput.load(c,v,i)
            val text=ChapterText(i,listOf(input.title)+input.raw)
            Section(text,if(input.duplicate)0 else input.title.length+1).also { parts.put(id,it) }
        }
    }
    suspend fun prepare(){
        suspend fun measure(v:Volume,out:LongArray){
            val folder=ReaderStore.folder(c,v.id)
            v.pages.forEachIndexed {i,leaf->
                currentCoroutineContext().ensureActive()
                require(leaf.src.matches(PART))
                val file=File(folder,leaf.src)
                require(file.isFile && file.length()<=2_000_000){"缺少原始章节，请先恢复图书"}
                out[i+1]=out[i]+file.readText().count { !it.isWhitespace() }
            }
        }
        measure(old,before)
        measure(fresh,after)
    }
    private fun target(pos:Long):Long=if(before.last()==after.last())pos else
        (pos.toDouble()*after.last()/before.last().coerceAtLeast(1)).toLong()
    private fun section(offset:Long)=after.binarySearch(offset).let {if(it<0)-it-2 else it}.coerceIn(fresh.pages.indices)
    fun chapter(i:Int)=section(target(before[i.coerceIn(old.pages.indices)]))
    fun map(p:Pointer,quote:String=""):Pointer{
        val oldSection=p.section.coerceIn(old.pages.indices)
        val src=part(old,oldSection)
        val range=src.text.range(p.cfi)
        val start=range?.first?:0
        val absolute=target(before[oldSection]+src.ordinal(start))
        var ch=section(absolute)
        var dest=part(fresh,ch)
        var at=if(range==null && absolute==after[ch])0 else dest.index(absolute-after[ch])
        var end=if(range!=null && ',' in p.cfi)dest.index(
            target(before[oldSection]+src.ordinal(range.last+1))-after[ch]) else at
        // Older bookmarks may only have text. Search a small neighbourhood, keeping the
        // closest occurrence if boilerplate or the same paragraph appears more than once.
        val anchor=quote.trim().take(160)
        if(anchor.isNotEmpty() && !dest.text.body.startsWith(anchor,at)){
            val anchorKey=anchor.take(44)
            val candidates=(maxOf(0,ch-4)..minOf(fresh.pages.lastIndex,ch+4))
                .sortedBy {kotlin.math.abs(it-ch)}
            for(i in candidates){
                val sample=part(fresh,i)
                val str=sample.text.body
                val from=if(ch==i)at else 0
                val pos=listOf(str.indexOf(anchorKey,from),str.lastIndexOf(anchorKey,from))
                    .filter {it>=0}.minByOrNull {kotlin.math.abs(it-from)}?:continue
                dest=sample;ch=i;at=pos
                end=if(quote.isNotBlank() && str.startsWith(quote,pos))at+quote.length else at+anchorKey.length
                break
            }
        }else if(anchor.isNotEmpty() && end<=at)end=minOf(at+quote.length,dest.text.body.length)
        val cfi=dest.text.cfi(at,maxOf(at,end))
        return p.copy(section=ch,title=fresh.pages[ch].title,cfi=cfi,offset=0,counter="")
    }
    companion object {private val PART=Regex("part-[0-9a-f]+")}
}
