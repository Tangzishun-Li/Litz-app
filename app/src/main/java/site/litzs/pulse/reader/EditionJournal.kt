package site.litzs.pulse.reader

import android.content.Context
import android.util.AtomicFile
import java.io.File
import org.json.*
import site.litzs.pulse.data.*

/**
 * Switching changes the active edition, not the book identity. Keep old chapter files
 * available. A pre-image covers serial.json, the shelf index, progress and notes together.
 * Interrupted transactions are replayed locally on the next open, without a network call.
 */
internal object EditionJournal {
    private val aliasKey=Regex("edition-[0-9a-f]{32}")
    private fun pending(c:Context,id:String)=File(ReaderStore.folder(c,id),"edition-pending.json")
    private fun capture(c:Context,v:Volume,info:JSONObject):JSONObject {
        val p=ReaderStore.prefs(c)
        val durations=JSONObject()
        val prefix=v.id+"chapter-"
        p.all.forEach { (key,value)->if(key.startsWith(prefix) && value is Long)durations.put(key.removePrefix(prefix),value) }
        return JSONObject().put("info",info).put("id",v.id).put("title",v.title).put("author",v.author)
            .put("kind",v.kind).put("at",v.at).put("cover",v.cover).put("page",v.page)
            .put("percent",v.percent).put("location",v.location).put("offset",v.offset)
            .put("new",v.newChapters).put("failed",v.failed).put("durations",durations)
            .put("notes",JSONArray().apply {Notebook.all(c,v).forEach {put(it.json())}})
    }
    private fun notes(snapshot:JSONObject)=snapshot.getJSONArray("notes").objects().map {Jot.read(it)}
    private fun pages(info:JSONObject,v:Volume)=Serials.indexed(info,v.comic).also {require(it.size in 1..30000){"新目录为空或超过限制"}}
    private fun alias(info:JSONObject)="edition-"+digest("serial:"+info.field("site")+"|"+info.field("book"))
    fun remember(c:Context,info:JSONObject,id:String) {
        val p=ReaderStore.prefs(c)
        p.edit().putString(alias(info),id).putString(id+"origin",info.field("name")).apply()
    }
    fun resolve(c:Context,id:String):String {
        val ref=ReaderStore.prefs(c).getString("edition-"+id,null) ?:return id
        if(ref==id || !ref.matches(Regex("[0-9a-f]{32}")) || ReaderStore.meta(c,id).isFile)return id
        return runCatching {
            val v=ReaderStore.load(c,ref)
            if(alias(Serials.exportIndex(c,v))=="edition-"+id)ref else id
        }.getOrDefault(id)
    }

    @Suppress("ApplySharedPref")
    private fun put(c:Context,v:Volume,row:JSONObject) {
        val info=row.getJSONObject("info")
        val changed=v.copy(pages=pages(info,v))
        val dir=ReaderStore.folder(c,v.id)
        BookFiles.atomic(File(dir,"serial.json"),info.toString().toByteArray())
        ReaderStore.write(c,changed)
        val p=ReaderStore.prefs(c)
        val id=v.id
        val edit=p.edit()
        // The same preferences also hold the integer edition-spacing-ms setting.
        // Replay must remove only chapter durations and aliases belonging to this book.
        p.all.forEach { (key,value)->
            if(key.startsWith(id+"chapter-") || (value==id && aliasKey.matches(key))) edit.remove(key)
        }
        val times=row.obj("durations")
        times.keys().forEach { key->edit.putLong(id+"chapter-"+key,times.getLong(key)) }
        Notebook.save(c,changed,notes(row))
        check(edit.putInt(id+"page",row.getInt("page")).putInt(id+"offset",row.optInt("offset"))
            .putString(id+"location",row.field("location")).putInt(id+"percent",row.optInt("percent",-1))
            .putInt(id+"new",row.optInt("new")).putString(id+"origin",info.field("name"))
            .putString(alias(info),id).putBoolean(id+"updateFailed",row.optBoolean("failed")).commit())
    }
    /** Called under the ReaderStore catalog lock. */
    fun recover(c:Context,id:String) {
        val f=pending(c,id)
        if(!f.isFile)return
        val row=JSONObject(AtomicFile(f).readFully().decodeToString())
        check(row.getString("id")==id)
        val v=Volume(id,row.getString("title"),row.field("author"),row.getString("kind"),row.optLong("at"),
            emptyList(),row.field("cover"))
        put(c,v,row)
        check(f.delete())
    }
    private fun commit(c:Context,v:Volume,prior:JSONObject,next:JSONObject,undoFile:File?=null,
                       validate:()->Unit={}):Volume =
        synchronized(ReaderStore) {
            val journal=pending(c,v.id)
            val bytes=prior.toString().toByteArray()
            validate()
            BookFiles.atomic(journal,bytes)
            try {
                put(c,v,next)
                if(undoFile!=null)BookFiles.atomic(undoFile,bytes)
                check(journal.delete())
            } catch(e:Exception) {
                recover(c,v.id)
                throw e
            }
            ReaderStore.rev.value++
            ReaderStore.load(c,v.id)
        }

    private data class Passage(val offset:Int=0,val cfi:String="")

    // Native pages store a CFI with a zero pixel offset. Resolve it against the old chapter
    // before matching the passage, then rebuild it with the new chapter and paragraph indices.
    private class PassageMap(c:Context,old:Volume,new:Volume,from:Int,to:Int,val alignment:TocAlignment) {
        private val fixed=old.fixed
        private val a=if(fixed)null else runCatching {ChapterText.read(c,old,from)}.getOrNull()
        private val b=if(fixed)null else runCatching {ChapterText.read(c,new,to)}.getOrNull()
        fun move(offset:Int,cfi:String,progress:Boolean=false):Passage {
            if(fixed)return Passage(offset)
            if(a==null || b==null)return Passage()
            val range=a.range(cfi)
            val at=range?.first?:offset
            val target=alignment.alignOffset(a.body,b.body,at) ?: if(progress && range!=null) {
                (at.toLong()*b.body.length/a.body.length.coerceAtLeast(1)).toInt()
            } else return Passage()
            if(range==null)return Passage(target)
            val length=range.last-range.first+1
            val end=if(',' in cfi && length>0 && b.body.regionMatches(target,a.body,at,length))
                target+length else target
            return Passage(target,b.cfi(target,end))
        }
    }
    private fun remapDurations(old:JSONObject,remap:(Int)->Int?):JSONObject {
        val result=JSONObject()
        old.keys().forEach {key->
            val i=key.toIntOrNull()?:return@forEach
            val target=remap(i)?.toString() ?: return@forEach
            result.put(target,result.optLong(target)+old.optLong(key))
        }
        return result
    }
    fun install(c:Context,v:Volume,before:JSONObject,after:JSONObject,from:Int,
                targetChapter:Int,preserveSections:Boolean,undoFile:File?=null,validate:()->Unit={}):Volume {
        val prior=capture(c,v,before)
        val changed=v.copy(pages=pages(after,v))
        val record=Editions.effective(Editions.entry(after,targetChapter))
        val first=record.optJSONArray("images")?.optString(0).orEmpty()
        val key=if(first.isNotBlank())"web-"+digest(first) else Editions.fileKey(record)
        val target=changed.pages.indexOfFirst {it.src==key}
        require(target>=0){"目标章节已变化"}
        val titles=TocAlignment(v.pages.map {it.title},changed.pages.map {it.title})
        val byUrl=changed.pages.withIndex().associate {it.value.src to it.index}
        fun map(old:Int):Int? {
            if(old==from)return target
            val item=v.pages.getOrNull(old)?:return null
            return byUrl[item.src] ?: if(preserveSections && !v.comic)old else titles.target(old)
        }
        val passages=PassageMap(c,v,changed,from,target,titles)
        val progress=if(from==v.page)passages.move(v.offset,v.location,progress=true) else Passage()
        val next=JSONObject(prior.toString()).put("info",after).put("page",target)
            .put("offset",progress.offset).put("location",progress.cfi).put("percent",-1)
            .put("durations",remapDurations(prior.obj("durations"),::map))
            .put("new",if(preserveSections)v.newChapters else 0).put("failed",preserveSections && v.failed)
        val updated=notes(prior).map {note->
            val point=note.point
            val i=map(point.section)
            if(i==null) note.copy(point=point.copy(section=-1,cfi="",title=point.title.ifBlank {"原版笔记"}))
            else {
                val same=v.pages[point.section].src==changed.pages[i].src
                val moved=when {
                    point.section==from->passages.move(point.offset,point.cfi)
                    same->Passage(point.offset,if(point.section==i)point.cfi else "")
                    else->Passage()
                }
                note.copy(point=point.copy(section=i,percent=i*100/changed.pages.size,
                    title=changed.pages[i].title,cfi=moved.cfi,offset=moved.offset))
            }
        }
        next.put("notes",JSONArray().apply {updated.forEach {put(it.json())}})
        return commit(c,v,prior,next,undoFile,validate)
    }

    fun restore(c:Context,v:Volume,before:JSONObject,saved:JSONObject):Volume {
        require(saved.field("id")==v.id)
        val prior=capture(c,v,before)
        val old=pages(saved.getJSONObject("info"),v)
        val previous=notes(saved).associateBy {it.id}
        val titles=TocAlignment(v.pages.map {it.title},old.map {it.title})
        // Keep edits and additions since the switch. A deleted note stays deleted.
        val merged=notes(prior).map {now->
            val point=previous[now.id]?.point?:now.point.copy(section=titles.target(now.point.section)?:-1,cfi="")
            now.copy(point=point)
        }
        saved.put("notes",JSONArray().apply {merged.forEach {put(it.json())}})
        val times=saved.obj("durations")
        val back=remapDurations(prior.obj("durations"),titles::target)
        back.keys().forEach {k->times.put(k,maxOf(times.optLong(k),back.optLong(k)))}
        return commit(c,v,prior,saved)
    }
}
