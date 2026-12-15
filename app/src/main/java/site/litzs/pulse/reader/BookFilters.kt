package site.litzs.pulse.reader

import android.content.Context
import com.google.re2j.Pattern
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.Volume
import java.util.UUID

internal data class BookFilter(
    val name:String,val match:String,val to:String="",val regex:Boolean=false,
    val heading:Boolean=false,val body:Boolean=true,val id:String=UUID.randomUUID().toString()
) {
    fun json()=JSONObject().put("name",name).put("pattern",match).put("replacement",to)
        .put("isRegex",regex).put("scopeTitle",heading).put("scopeContent",body).put("key",id)
    fun checked():BookFilter {
        require(name.isNotBlank() && name.length<=96 && id.matches(Regex("[0-9a-f-]{36}")))
        require(heading || body)
        require(ReadingCleanup.problem(json()).isEmpty()){"表达式不能包含空匹配，请检查长度与 RE2 语法"}
        return this
    }
    companion object {
        fun read(o:JSONObject)=BookFilter(o.field("name"),o.getString("pattern"),o.optString("replacement"),
            o.optBoolean("isRegex"),o.optBoolean("scopeTitle"),o.optBoolean("scopeContent",true),o.getString("key")).checked()
    }
}

internal data class FilterPlan(
    val enabled:Boolean=true,val own:List<BookFilter> = emptyList(),val blocked:Set<String> = emptySet(),
    val priority:List<String> = emptyList(),val plainTitle:Boolean=false,val split:Boolean=false,val ruby:Boolean=false,
    val hideTitle:Boolean=true,val fixes:Map<String,ChapterFix> = emptyMap()
) {
    fun json()=JSONObject().put("enabled",enabled).put("local",JSONArray(own.map {it.json()}))
        .put("blocked",JSONArray(blocked.toList())).put("priority",JSONArray(priority))
        .put("plainTitle",plainTitle).put("split",split).put("ruby",ruby).put("hideTitle",hideTitle)
        .put("fixes",JSONObject().apply {fixes.forEach { (id,fix)->put(id,fix.json()) }})
    fun checked():FilterPlan {
        require(own.size<=160 && own.distinctBy {it.id}.size==own.size && priority.size<=2500 && blocked.size<=2500)
        own.forEach { it.checked() }
        require(fixes.size<=512)
        fixes.forEach { (id,fix)->require(id.matches(Regex("[0-9a-f]{32}")));fix.checked() }
        require(json().toString().toByteArray().size<=192*1024)
        return this
    }
    fun save(c:Context,id:String) {
        val edit=ReaderStore.prefs(c).edit()
        if(this==FilterPlan())edit.remove(id+"filters")
        else edit.putString(id+"filters",checked().json().toString())
        edit.apply()
        ReadingCleanup.clear()
    }
    companion object {
        fun read(o:JSONObject):FilterPlan {
            fun ids(key:String):List<String>{
                val a=o.optJSONArray(key)?:return emptyList()
                require(a.length()<=2500)
                return List(a.length()){a.getString(it)}.filter { it.matches(Regex("[a-f0-9-]{32,36}")) }.distinct()
            }
            val list=o.optJSONArray("local")?:JSONArray()
            require(list.length()<=160)
            return FilterPlan(o.optBoolean("enabled",true),list.objects().map {BookFilter.read(it)},
                ids("blocked").toSet(),ids("priority"),o.optBoolean("plainTitle"),o.optBoolean("split"),o.optBoolean("ruby"),
                o.optBoolean("hideTitle",true),ChapterFix.all(o.optJSONObject("fixes"))).checked()
        }
        fun load(c:Context,id:String)=ReaderStore.prefs(c).getString(id+"filters",null)?.let {
            runCatching {read(JSONObject(it))}.getOrNull()
        }?:FilterPlan()
    }
}

/** A monotonically increasing boundary map to unmodified source characters.
 * Identity is represented by null. Only changed native chapters need arrays. */
internal class Projection(val value:String,private val offsets:IntArray?=null) {
    val same get()=offsets==null
    fun source(index:Int)=offsets?.get(index.coerceIn(0,value.length))?:index
    fun display(position:Int):Int {
        val a=offsets?:return position.coerceIn(0,value.length)
        var left=0
        var right=a.size
        while(left<right) {
            val mid=(left+right) ushr 1
            if(a[mid]<position)left=mid+1 else right=mid
        }
        return left.coerceAtMost(value.length)
    }
    fun replace(pattern:Pattern,sub:String,trace:Boolean):Projection {
        val matches=pattern.matcher(value)
        if(!matches.find())return this
        val result=StringBuffer()
        var out=if(trace)IntArray(value.length+1) else null
        var cursor=0
        var n=0
        do {
            val a=matches.start()
            val b=matches.end()
            if(n++>=100_000 || a==b)return this
            val before=result.length
            matches.appendReplacement(result,sub)
            val after=result.length
            if(after>2_000_000 || trace && after>160_000)return this
            if(out!=null){
                if(out.size<=after)out=out.copyOf(maxOf(after+1,out.size+out.size/2+16))
                for(i in cursor until a)out[before+i-cursor]=source(i)
                val start=before+(a-cursor)
                val width=after-start
                for(j in 0 until width)out[start+j]=source(a+((b-a).toLong()*j/width).toInt())
                out[after]=source(b)
            }
            cursor=b
        }while(matches.find())
        val last=result.length
        matches.appendTail(result)
        if(result.length>2_000_000 || trace && result.length>160_000)return this
        if(out!=null) {
            out=out.copyOf(result.length+1)
            for(i in cursor..value.length)out[last+i-cursor]=source(i)
        }
        return Projection(result.toString(),out)
    }
    fun join(body:Projection,rawHeading:Int):Projection {
        val merged=value+"\n"+body.value
        if(merged.length>160_000 || same && body.same)return Projection(merged)
        return Projection(merged,IntArray(merged.length+1){i->
            if(i<=value.length)source(i) else rawHeading+1+body.source(i-value.length-1)
        })
    }
}

internal data class VisibleFilter(val id:String,val name:String,val match:String,val to:String,
    val own:Boolean,val heading:Boolean,val body:Boolean,val regex:Boolean,val conflict:String="")

/** User edits are sparse, keyed by the exact source content. Replacing the cache
 * with another version can never apply a patch to different text. */
internal data class ChapterFix(val reverse:Boolean=false,val lines:Map<Int,String> = emptyMap()) {
    fun json()=JSONObject().put("reverse",reverse).put("lines",JSONObject().apply {
        lines.forEach { (number,text)->put(number.toString(),text) }
    })
    fun checked() {
        require(lines.size<=2500)
        require(lines.all {it.key in 0..100000 && it.value.length<=32000 && !it.value.contains('\n')})
    }
    companion object {
        fun all(data:JSONObject?):Map<String,ChapterFix>{
            if(data==null)return emptyMap()
            require(data.length()<=512)
            return data.keys().asSequence().associateWith {id->
                val item=data.getJSONObject(id)
                val edits=item.getJSONObject("lines")
                ChapterFix(item.optBoolean("reverse"),edits.keys().asSequence().associate {n->n.toInt() to edits.getString(n)})
            }
        }
    }
}

internal class ParagraphOrder(val originals:List<String>,val changes:ChapterFix,val repeated:Boolean) {
    val order=originals.indices.let {if(changes.reverse)it.reversed() else it}.toList()
    val lines=order.map {changes.lines[it]?:originals[it]}
    fun source(line:Int):Int {
        if(line==0 || line==1 && repeated)return 0
        return 1+(order.getOrNull(line-1-(if(repeated)1 else 0))?:0)
    }
    fun display(line:Int):Int {
        if(line==0)return 0
        return (if(repeated)1 else 0)+(if(changes.reverse)originals.size+1-line else line)
    }
}

internal class ChapterInput(val title:String,val content:String) {
    val duplicate=content.substringBefore('\n').trim()==title
    val body=if(duplicate)content.substringAfter('\n',"") else content
    val id by lazy {digest(title+"\n"+body)}
    val raw by lazy {body.lineSequence().map {it.trim()}.toList()}
    fun change(plan:FilterPlan):ParagraphOrder? {
        val fix=if(plan.fixes.isEmpty())null else plan.fixes[id]
        val repeat=duplicate && !plan.hideTitle
        if(fix==null && !repeat)return null
        return ParagraphOrder(raw,fix?:ChapterFix(),repeat)
    }
    fun text(order:ParagraphOrder?):String=if(order==null)body else
        (if(order.repeated)title+"\n" else "")+order.lines.joinToString("\n")
    companion object {
        fun load(c:Context,v:Volume,i:Int):ChapterInput {
            val leaf=v.pages[i]
            require(v.kind in listOf("TXT","连载") && leaf.src.matches(Regex("(?:part-|web-)[0-9a-f]+")))
            val file=java.io.File(ReaderStore.folder(c,v.id),leaf.src)
            require(file.length()<=2_000_000)
            return ChapterInput(leaf.title,file.readText())
        }
    }
}
