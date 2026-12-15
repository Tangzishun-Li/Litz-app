package site.litzs.pulse.reader

import android.content.Context
import com.google.re2j.Pattern
import org.json.JSONObject
import site.litzs.pulse.data.Volume

/** Processing only touches a chapter in memory, never the original or the downloaded file. */
internal object ReadingCleanup {
    private class Entry(val raw: JSONObject,val id:String="",val own:Boolean=false) {
        val regex = raw.optBoolean("isRegex",true)
        val expression = raw.getString("pattern")
        val replacement = if (raw.isNull("replacement")) "" else raw.optString("replacement")
        val include = scope("scope")
        val exclude = scope("excludeScope")
        private fun scope(key: String) = raw.field(key).split(Regex("[,，;；\\n]"))
            .map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val pattern: Pattern
        init {
            require(expression.length in 1..1024 && replacement.length <= 2048)
            require(!regex || !expression.endsWith('|') || expression.endsWith("\\|"))
            pattern = Pattern.compile(if (regex) expression else Pattern.quote(expression))
            require(!pattern.matcher("").find())
        }
        fun applies(title: String, author: String, heading: Boolean): Boolean {
            if (!raw.optBoolean(if (heading) "scopeTitle" else "scopeContent",!heading)) return false
            val ids = listOf(title,author,"$title@$author").filter { it.isNotEmpty() }
            return (include.isEmpty() || ids.any { it in include }) && ids.none { it in exclude }
        }
        private val sub=if (regex) replacement else replacement.replace("\\","\\\\").replace("$","\\$")
        fun transform(value:Projection,trace:Boolean)=value.replace(pattern,sub,trace)
    }

    fun problem(raw: JSONObject) = runCatching { Entry(raw); "" }
        .getOrDefault("表达式超长或不兼容，保留原规则但不会执行")
    private var cached = -1L
    private var entries = emptyList<Entry>()
    private data class Batch(val options:FilterPlan,val list:List<Entry>,val raw:String?)
    private val books=android.util.LruCache<String,Batch>(6)
    @Synchronized fun clear(){books.evictAll()}
    @Synchronized private fun compiled(c:Context):List<Entry>{
        val rev=RuleStore.revision.value
        if(cached!=rev){
            val items=runCatching { RuleImport.local(RuleStore(c).snapshot(),"replace") }.getOrNull()
                ?:return emptyList()
            entries=items.filter {it.enabled}.sortedBy {it.raw.optInt("order",Int.MIN_VALUE)}
                .mapNotNull { runCatching { Entry(it.raw,it.id) }.getOrNull() }
            books.evictAll()
            cached=rev
        }
        return entries
    }

    @Synchronized private fun resolve(c:Context,v:Volume,plan:FilterPlan?):Batch {
        val pool=compiled(c)
        val stored=site.litzs.pulse.data.ReaderStore.prefs(c).getString(v.id+"filters",null)
        if(plan==null)books.get(v.id)?.let { if(it.raw==stored)return it }
        val options=plan?:FilterPlan.load(c,v.id)
        val first=options.priority.withIndex().associate {it.value to it.index}
        val own=options.own.map { Entry(it.json(),it.id,true) }
        val sorted=if(first.isEmpty())own+pool else (own+pool).sortedBy { first[it.id]?:Int.MAX_VALUE }
        return Batch(options,sorted,stored).also{if(plan==null)books.put(v.id,it)}
    }

    fun plan(c:Context,v:Volume)=resolve(c,v,null).options

    private val plainHeading=Pattern.compile("""\s*[\[【（(](?:求票|求订阅|已修|加更|求月票|求收藏|更新)[^】\]）)]{0,40}[\]】）)]\s*$""")
    private val rubyText=Pattern.compile("""(?i)<(?:rt|rp)>[^<]{0,128}</(?:rt|rp)>|</?(?:ruby|rb)>""")
    private val paragraph=Pattern.compile("""([^\n]{60,}?[。！？])([^\n”])""")
    fun visible(c:Context,v:Volume,plan:FilterPlan):List<VisibleFilter>{
        val seen=HashMap<Pair<String,Boolean>,String>()
        return resolve(c,v,plan).list.distinctBy {it.id}.mapNotNull {rule->
            val title=rule.applies(v.title,v.author,true)
            val body=rule.applies(v.title,v.author,false)
            if(!body && !title)return@mapNotNull null
            val name=rule.raw.field("name")
            val key=rule.expression to rule.regex
            val conflict=if(rule.id in plan.blocked)"" else listOfNotNull(
                if(title)seen.putIfAbsent(key.first+"|title" to key.second,name) else null,
                if(body)seen.putIfAbsent(key.first+"|body" to key.second,name) else null
            ).firstOrNull().orEmpty()
            VisibleFilter(rule.id,name,rule.expression,rule.replacement,rule.own,title,body,rule.regex,conflict)
        }
    }
    fun trace(c:Context,v:Volume,input:String,heading:Boolean,plan:FilterPlan?=null,mapping:Boolean=false):Projection {
        val batch=resolve(c,v,plan)
        val opt=batch.options
        var out=Projection(input)
        if(!opt.enabled)return out
        val trace=mapping && input.length<=160_000
        if(opt.ruby)out=out.replace(rubyText,"",trace)
        if(heading && opt.plainTitle)out=out.replace(plainHeading,"",trace)
        for(rule in batch.list){
            if(rule.id in opt.blocked || !rule.applies(v.title,v.author,heading))continue
            out=runCatching {rule.transform(out,trace)}.getOrDefault(out)
        }
        if(!heading && opt.split)out=out.replace(paragraph,"$1\n$2",trace)
        return out
    }

    fun apply(c:Context,book:Volume,text:String,heading:Boolean)=trace(c,book,text,heading).value
}
