package site.litzs.pulse.reader

import android.content.Context
import java.io.File
import kotlinx.coroutines.*
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.Volume

internal data class ChapterFlag(val number:Int,val cached:Boolean,val replacement:String,val warning:String="") {
    fun caption()=listOfNotNull(
        if(cached)"已缓存" else warning.ifEmpty {"未缓存"},
        if(replacement.isNotBlank())"本章换源 · "+replacement.take(30) else null
    ).joinToString("   ")
}

internal object ChapterProjection {
    /** One directory snapshot per table. Composing a row never touches the disk or a site. */
    suspend fun snapshot(c:Context,v:Volume):Map<String,ChapterFlag> = withContext(Dispatchers.IO) {
        if(!v.online)return@withContext emptyMap()
        val info=Serials.exclusive(v.id){Serials.exportIndex(c,v)}
        val files=ReaderStore.folder(c,v.id).list()?.toHashSet().orEmpty()
        val sites=Sources.list(c).associateBy { it.id }
        val result=HashMap<String,ChapterFlag>()
        val problems=HashMap<String,String>()
        info.getJSONArray("chapters").objects().forEachIndexed { index,row->
            ensureActive()
            val effective=Editions.effective(row)
            val alt=effective!==row
            val id=if(alt)effective.field("site") else info.field("site")
            val warning=problems.getOrPut(id){
                val source=sites[id]
                when {
                    source==null -> "原书源已移除"
                    !source.enabled -> "书源已停用"
                    ReadingStep.BODY.scripted(source) && !RuleAccess.granted(c,source)->"正文脚本未授权"
                    else->""
                }
            }
            val images=effective.optJSONArray("images")
            val name=if(alt)effective.field("name").ifBlank {sites[id]?.name?:"其他版本"} else ""
            fun add(src:String){result[src]=ChapterFlag(index,src in files,name,warning)}
            if(v.comic && images!=null && images.length()>0){
                for(i in 0 until images.length())add("web-"+digest(images.getString(i)))
            }else add(Editions.fileKey(effective))
        }
        result
    }

    suspend fun characters(c:Context,v:Volume,index:Int):Int=withContext(Dispatchers.IO){
        val leaf=v.pages[index]
        val text=if(v.online){
            require(leaf.src.matches(Regex("web-[0-9a-f]{32}")) && !v.comic)
            val f=File(ReaderStore.folder(c,v.id),leaf.src)
            require(f.length() in 1..2_000_000){"请先缓存本章"}
            f.readText()
        }else ReaderStore.content(c,v,index)
        var i=0
        var n=0
        while(i<text.length) {
            val code=text.codePointAt(i)
            if(!Character.isWhitespace(code))n++
            i+=Character.charCount(code)
        }
        n
    }
}
