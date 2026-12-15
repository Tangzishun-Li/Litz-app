package site.litzs.pulse.data

import android.content.Context
import org.json.JSONObject
import site.litzs.pulse.reader.*

/** Extracted TXT segments have a random filename per import. The source digest,
 * division options and chapter identity survive a round trip to another device. */
internal object SectionKey {
    private val old=Regex("part-[a-f0-9]{12}([a-f0-9]{1,4})")
    fun stable(v:Volume,page:Int):String {
        val leaf=v.pages.getOrNull(page)?:return ""
        if(v.kind!="TXT")return leaf.src
        return "txt-"+digest(v.id+"|"+v.pages.size+"|"+page+"|"+leaf.title)
    }
    fun matches(c:Context,v:Volume,row:JSONObject):Boolean {
        val page=row.optInt("page",-1)
        val leaf=v.pages.getOrNull(page)?:return false
        val value=row.optString("section")
        if(v.kind!="TXT")return value==leaf.src
        if(TextIndex.setting(c,v)!=Division.parse(row.optJSONObject("division")))return false
        return value==stable(v,page) || value==leaf.src ||
            old.matchEntire(value)?.groupValues?.get(1)?.toIntOrNull(16)==page
    }
}

/** Compare only position fields. Neither direction is a replacement of the rest of the archive. */
internal data class ReadingLocation(
    val page:Int,val section:String,val offset:Int,val cfi:String,val percent:Int,val finished:Boolean,val at:Long
) {
    fun caption()=buildString {
        append("第 ").append(page+1).append(" 节")
        if(finished)append("  ·  已读完") else if(percent>=0)append("  ·  ").append(percent).append("%")
    }
    fun write(row:JSONObject,time:Long) {
        row.put("page",page).put("section",section).put("offset",offset).put("location",cfi)
            .put("percent",percent).put("finished",finished).put("at",time)
    }
    fun restore(c:Context,id:String,time:Long) {
        ReaderStore.prefs(c).edit().putInt(id+"page",page).putInt(id+"offset",offset)
            .putString(id+"location",cfi).putInt(id+"percent",percent).putLong(id+"at",time)
            .putBoolean(id+"finished",finished).remove(id+"tiny").apply()
    }
    companion object {
        fun of(v:Volume)=ReadingLocation(v.page,SectionKey.stable(v,v.page),v.offset,v.location,v.percent,v.finished,v.at)
        fun of(o:JSONObject)=ReadingLocation(o.optInt("page",-1),o.optString("section"),
            o.optInt("offset").coerceIn(0,50000000),o.optString("location").take(8192),
            o.optInt("percent",-1).coerceIn(-1,100),o.optBoolean("finished"),o.optLong("at").coerceIn(0,8_000_000_000))
    }
}

internal data class ProgressReview(
    val id:String,val head:String,val local:ReadingLocation,val remote:ReadingLocation?,val compatible:Boolean
) {
    val same get()=remote?.copy(at=local.at)==local
    companion object {
        fun enabled(v:Volume)=!v.secret && !v.archived && v.syncBook
        fun inspect(c:Context,v:Volume,head:String,row:JSONObject?):ProgressReview {
            if(!enabled(v))throw LibraryIssue("这本书已下架、设为私密或关闭同步")
            val local=ReadingLocation.of(v)
            if(row==null)return ProgressReview(v.id,head,local,null,true)
            require(row.getString("id")==v.id)
            val remote=ReadingLocation.of(row)
            // Do not transfer an index from a different edition. URLs stay inside
            // the decrypted index. A source switch or a TXT split can shift pages.
            val aligned=row.optString("kind")==v.kind &&
                SectionKey.matches(c,v,row) &&
                (!v.online || Serials.indexed(row.getJSONObject("serial"),v.comic).let { leaves->
                    leaves.getOrNull(local.page)?.src==local.section &&
                        leaves.getOrNull(remote.page)?.src==remote.section
                })
            val mapped=if(aligned && v.kind=="TXT")remote.copy(section=SectionKey.stable(v,remote.page)) else remote
            return ProgressReview(v.id,head,local,mapped,aligned)
        }
    }
}

/** Old editions and local alternatives can reuse the same book id. A matching
 * page number alone says nothing about where the notes belong. Resolve the
 * complete correspondence before changing any book preference. */
internal class ChapterMap private constructor(private val positions:IntArray) {
    operator fun get(index:Int)=positions.getOrNull(index)
    companion object {
        fun resolve(c:Context,v:Volume,row:JSONObject):ChapterMap? {
            if(v.kind!=row.optString("kind"))return null
            val at=row.optInt("page",-1)
            if(!v.online) {
                if(!SectionKey.matches(c,v,row))return null
                return ChapterMap(IntArray(v.pages.size){it})
            }
            val remote=Serials.indexed(row.getJSONObject("serial"),v.comic)
            if(remote.isEmpty() || remote.size>v.pages.size || at !in remote.indices ||
                remote[at].src!=row.optString("section"))return null
            if(remote.indices.all {remote[it].src==v.pages[it].src})return ChapterMap(IntArray(remote.size){it})
            val local=HashMap<String,Int>()
            v.pages.forEachIndexed {index,leaf->
                if(local.put(leaf.src,index)!=null)local[leaf.src]=-1
            }
            val seen=HashSet<Int>()
            val positions=IntArray(remote.size)
            for((index,leaf) in remote.withIndex()) {
                val destination=local[leaf.src]?:return null
                if(destination<0 || !seen.add(destination))return null
                positions[index]=destination
            }
            return ChapterMap(positions)
        }
    }
}
