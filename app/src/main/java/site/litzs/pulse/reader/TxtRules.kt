// SPDX-License-Identifier: GPL-3.0-only
// Adapted by Litz on 2026-12-15 from HapeLee/legado-with-MD3 at c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// data/entities/TxtTocRule.kt and model/localBook/TxtTocRuleSelector.kt.
// Use bounded, line-oriented RE2/J, JSON storage and stable local ids instead of Room.
package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import com.google.re2j.Pattern
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.BookFiles.readLimited

internal data class TxtTocRule(
    val name:String,
    val chapterRule:String,
    val volumeRule:String="",
    val example:String="",
    val enable:Boolean=true,
    val id:Long=UUID.randomUUID().mostSignificantBits.and(Long.MAX_VALUE)
){
    val key get()=chapterRule to volumeRule
    fun json(position:Int)=JSONObject().put("name",name).put("id",id).put("chapterRule",chapterRule)
        .put("volumeRule",volumeRule).put("example",example).put("enable",enable).put("serialNumber",position)
    fun check():TxtTocRule{
        require(name.isNotBlank() && name.length<=100){"规则名称需为 1 至 100 字"}
        require(chapterRule.isNotBlank() && example.length<=1500){"请填写分章表达式，示例限 1500 字"}
        for(expr in listOf(chapterRule,volumeRule).filter {it.isNotBlank()}){
            require(expr.length<=800){"每条表达式最多 800 字"}
            val regex=runCatching {Pattern.compile(expr)}.getOrElse {error("表达式不支持，请检查括号或反向引用")}
            require(!regex.matcher("").find()){"表达式不能匹配空行"}
        }
        return this
    }
}
internal class RuleReadback(val rules:List<TxtTocRule>,val total:Int,val skipped:Int,val duplicate:Int)
internal object TxtRules {
    private const val CAP=1024*1024
    const val MAX=192
    private val pref="txt_dividers_52"
    fun defaults()=TextIndex.presets.drop(1).map {(name,expr)->TxtTocRule(name,expr)}
    fun parse(input:String):RuleReadback {
        require(input.toByteArray().size<=CAP){"单次导入限 1 MB"}
        val raw=input.trim().removePrefix("\uFEFF").trim()
        val arr=if(raw.startsWith("[")) JSONArray(raw) else JSONArray().put(JSONObject(raw))
        require(arr.length()<=500){"单次最多预览 500 条规则"}
        val seen=hashSetOf<Pair<String,String>>()
        val ids=hashSetOf<Long>()
        var skipped=0;var duplicate=0
        val rules=mutableListOf<Pair<Int,TxtTocRule>>()
        for(i in 0 until arr.length()) {
            val item=arr.optJSONObject(i)
            if(item==null){skipped++;continue}
            val rule=runCatching {
                val generated=TxtTocRule(item.field("name").ifBlank {"分章规则 "+(i+1)},
                    item.field("chapterRule").ifBlank {item.field("rule")},item.field("volumeRule"),
                    item.field("example"),item.optBoolean("enable",true)).check()
                val id=item.optLong("id",generated.id)
                if(id<=0 || !ids.add(id)) generated else generated.copy(id=id)
            }.getOrNull()
            if(rule==null){skipped++;continue}
            if(!seen.add(rule.key)){duplicate++;continue}
            rules.add(item.optInt("serialNumber",i) to rule)
        }
        return RuleReadback(rules.sortedBy {it.first}.map {it.second},arr.length(),skipped,duplicate)
    }
    fun export(items:List<TxtTocRule>)=JSONArray(items.mapIndexed {n,rule->rule.json(n)})
    private fun prefs(c:Context)=c.getSharedPreferences(pref,0)
    fun saved(c:Context):List<TxtTocRule> = parse(prefs(c).getString("rules","[]")?:"[]").rules
    fun archive(c:Context)=export(saved(c))
    @Synchronized fun save(c:Context,old:List<TxtTocRule>,items:List<TxtTocRule>){
        require(items.size<=MAX){"规则库最多 192 条，请减少选择"}
        require(items.distinctBy {it.key}.size==items.size && items.distinctBy {it.id}.size==items.size){"相同规则已经存在"}
        items.forEach {it.check()}
        val encoded=export(items).toString()
        require(encoded.toByteArray().size<=CAP){"规则库超过 1 MB，请减少选择"}
        require(old==saved(c)){"规则库已经改变，请返回重新打开"}
        check(prefs(c).edit().putString("rules",encoded).commit()){"本机存储暂不可用"}
    }
    fun combine(old:List<TxtTocRule>,fresh:List<TxtTocRule>):List<TxtTocRule>{
        val ids=old.mapTo(hashSetOf()) {it.id}
        val keys=old.mapTo(hashSetOf()) {it.key}
        return old+fresh.filter {keys.add(it.key)}.map {
            if(ids.add(it.id))it else it.copy(id=UUID.randomUUID().leastSignificantBits.and(Long.MAX_VALUE))
        }
    }
    @Synchronized fun merge(c:Context,array:JSONArray){
        val current=saved(c)
        val next=combine(current,parse(array.toString()).rules)
        if(next!=current)save(c,current,next)
    }
    suspend fun read(c:Context,input:String="",file:Uri?=null)=withContext(Dispatchers.IO){
        val text=when{
            file!=null->requireNotNull(c.contentResolver.openInputStream(file)).use {ReaderStore.decodeText(it.readLimited(CAP))}
            input.trim().startsWith("http",true)->{
                val url=RuleLinks.parse(input).url
                require(url.startsWith("https://")){"目录规则地址请用 HTTPS，也可以保存文件后导入"}
                BookNet.document(c,null,url,cap=CAP).text
            }
            else->input
        }
        parse(text)
    }

    /** Legado uses two distant chapter-like matches to reject isolated keywords. On ties
     * the earlier rule wins. Score the same trimmed lines as our actual indexer. */
    suspend fun select(rules:List<TxtTocRule>,sample:String):Pair<TxtTocRule,Int>?=withContext(Dispatchers.Default) {
        val lines=buildList {
            var offset=0
            sample.take(128*1024).lineSequence().forEach {line->
                val text=line.trim().removePrefix("\uFEFF")
                if(text.length in 1..150)add(offset to text)
                offset+=line.length+1
            }
        }
        var best:Pair<TxtTocRule,Int>?=null
        for(rule in rules.filter {it.enable}.asReversed()){
            ensureActive()
            val regex=runCatching {Pattern.compile(rule.chapterRule)}.getOrNull()?:continue
            var end=-1
            var matches=0
            for((start,text) in lines) {
                if(end>=0 && start-end<=1000)continue
                val hit=regex.matcher(text)
                if(hit.find() && hit.start()<hit.end()) {matches++;end=start+hit.end()}
            }
            if(matches>=2 && matches>=(best?.second?:0))best=rule to matches
        }
        best
    }
}
