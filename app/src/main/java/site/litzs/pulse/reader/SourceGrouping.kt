package site.litzs.pulse.reader

import android.content.Context
import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Part

private val separators = Regex("[,，;；\n]")
internal fun sourceGroupNames(value:String):List<String> {
    require(value.length<=512) { "分组超过 512 字，已保留原分组。请先缩短名称" }
    return value.split(separators).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}

internal fun Collection<String>.checkedSourceGroups():String =
    distinct().joinToString(",").also { require(it.length<=512) { "分组超过 512 字，请减少要加入的组。未截断原分组。" } }

internal enum class SourceField(val label:String) {
    NAME("名称"), HOST("域名"), ADDRESS("地址"), KIND("类型");

    fun read(site:ReadingSource) = when(this) {
        NAME -> site.name
        HOST -> site.host
        ADDRESS -> site.groupingAddress
        KIND -> site.kind
    }
}

internal data class SourceGroupRule(
    val field:SourceField=SourceField.NAME, val expression:String="", val group:String="",
)

internal data class GroupMatch(val count:Int,val samples:List<String>)
internal data class GroupReport(val results:List<GroupMatch>,val matches:Int,val changed:Int)

/** Additive only. A rule cannot read another rule's output, headers or login parameters. */
internal class SourceGrouping(input:List<SourceGroupRule>) {
    companion object {
        const val MAX_RULES=20
        const val MAX_LENGTH=160
        private const val KEY="rules"
        private fun prefs(c:Context)=c.getSharedPreferences("reading_source_groups",Context.MODE_PRIVATE)

        fun load(c:Context):List<SourceGroupRule> {
            val raw=prefs(c).getString(KEY,null) ?: return emptyList()
            return try {
                val rows=JSONArray(raw)
                require(rows.length()<=MAX_RULES)
                List(rows.length()) { i ->
                    val row=rows.getJSONObject(i)
                    SourceGroupRule(SourceField.valueOf(row.getString("field")),row.getString("expression"),row.getString("group"))
                }
            } catch (_:Exception) {
                error("无法读取自动分组规则，原设置已保留")
            }
        }

        // Bound compilation as well as input size. RE2/J does the actual matching.
        private val repeatedGroup=Regex("""\)\s*[*+?{]""")
        private val repetition=Regex("""\{(\d+)(?:,(\d*))?\}""")
        private fun compile(index:Int,rule:SourceGroupRule):Pattern {
            val label="第 "+(index+1)+" 条"
            require(rule.group.length in 1..64 && !separators.containsMatchIn(rule.group) &&
                rule.group.none { it.isISOControl() }) { label+"请填写一个分组名，最多 64 字" }
            val value=rule.expression
            require(value.isNotBlank()) { label+"请填写正则表达式" }
            require(value.length<=MAX_LENGTH && value.count { it=='(' }<=8 && value.count { it=='|' }<=16 &&
                !repeatedGroup.containsMatchIn(value) && repetition.findAll(value).all { match ->
                    match.groupValues.drop(1).all { it.isEmpty() || (it.toIntOrNull() ?: Int.MAX_VALUE)<=32 }
                }) { label+"表达式过于复杂，请缩短或拆分。请勿重复括号组，计数上限为 32" }
            val pattern=try { Pattern.compile(value,Pattern.CASE_INSENSITIVE) }
                catch (_:PatternSyntaxException) { error(label+"正则无效，请使用 RE2 语法，不支持回溯引用和环视") }
            require(!pattern.matcher("").find()) { label+"能匹配空内容，请限定关键词" }
            return pattern
        }
    }

    val rules=input.map { it.copy(group=it.group.trim()) }.also {
        require(it.size<=MAX_RULES) { "最多保存 "+MAX_RULES+" 条自动分组规则" }
        require(it.distinct().size==it.size) { "有重复规则，请合并后重试" }
    }
    private val patterns=rules.mapIndexed { i,rule -> compile(i,rule) }

    private fun groupsFor(site:ReadingSource,hit:(Int)->Unit):String? {
        val extra=linkedSetOf<String>()
        for(i in rules.indices) {
            val rule=rules[i]
            if(patterns[i].matcher(rule.field.read(site)).find()) {
                hit(i)
                extra.add(rule.group)
            }
        }
        if(extra.isEmpty())return null
        val current=sourceGroupNames(site.raw.field("bookSourceGroup"))
        if(current.containsAll(extra))return null
        return (current+extra).checkedSourceGroups()
    }

    // Only called on a fresh import copy, before subscription signatures and undo are saved.
    fun assign(imported:JSONObject) {
        if(rules.isEmpty())return
        groupsFor(ReadingSource(imported)) {}?.let { imported.put("bookSourceGroup",it) }
    }

    suspend fun preview(sites:List<ReadingSource>):SourceGroupPreview {
        val changes=linkedMapOf<String,String>()
        val report=inspect(sites.asSequence()) {id,groups->changes[id]=groups}
        return SourceGroupPreview(this,sites,report,changes)
    }

    // Import previews stream the effective rows, without retaining a second copy of the manifest.
    suspend fun inspect(sites:Sequence<ReadingSource>,change:(String,String)->Unit={_,_->}):GroupReport {
        val counts=IntArray(rules.size)
        val samples=List(rules.size) { mutableListOf<String>() }
        var matches=0
        var changed=0
        for(site in sites) {
            currentCoroutineContext().ensureActive()
            var found=false
            val groups=groupsFor(site) { i->
                counts[i]++
                if(samples[i].size<3)samples[i].add(site.name.take(36))
                found=true
            }
            if(found)matches++
            if(groups!=null) {
                changed++
                change(site.id,groups)
            }
        }
        return GroupReport(rules.indices.map { GroupMatch(counts[it],samples[it]) },matches,changed)
    }

    internal fun save(c:Context) {
        check(Part.READER.enabled(c)) { "阅读模块已关闭" }
        val json=JSONArray()
        for(rule in rules)json.put(JSONObject().put("field",rule.field.name)
            .put("expression",rule.expression).put("group",rule.group))
        val editor=prefs(c).edit()
        if(rules.isEmpty())editor.remove(KEY) else editor.putString(KEY,json.toString())
        check(editor.commit()) { "自动分组设置保存失败，请检查存储后重试" }
    }
}

internal class SourceGroupPreview(
    private val grouping:SourceGrouping, private val snapshot:List<ReadingSource>,
    private val report:GroupReport, private val changes:Map<String,String>,
) {
    val results get()=report.results
    val matches get()=report.matches
    val changed get()=report.changed

    fun save(c:Context,applyExisting:Boolean)=synchronized(Sources) {
        check(Part.READER.enabled(c)) { "阅读模块已关闭" }
        if(!applyExisting || changes.isEmpty())return@synchronized grouping.save(c)
        val now=Sources.list(c)
        require(now===snapshot || now.size==snapshot.size && now.indices.all {
            now[it]===snapshot[it] || now[it].raw.toString()==snapshot[it].raw.toString()
        }) { "书源已变动，请重新预览" }
        val next=now.map { site->
            val groups=changes[site.id] ?: return@map site
            ReadingSource(JSONObject(site.raw.toString()).put("bookSourceGroup",groups))
        }
        grouping.save(c)
        try { Sources.change(c,next) }
        catch (_:Exception) { error("规则已保存，现有书源整理失败。请检查存储后重试") }
        Unit
    }
}
