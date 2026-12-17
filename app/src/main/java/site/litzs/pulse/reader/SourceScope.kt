package site.litzs.pulse.reader

import android.content.Context
import io.legado.app.data.entities.RuleSub
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/** Independent gates. A content transform should never prevent a static title search. */
internal enum class ReadingStep(val label: String) {
    SEARCH("搜索"), DISCOVER("发现"), INFO("详情"), TOC("目录"), BODY("正文");

    fun problem(site: ReadingSource): String {
        if (site.host.isEmpty() || site.structuralProblem.startsWith("地址")) return "地址无效或含登录信息"
        if (site.mode != "legado") return ""
        if (site.raw.optInt("bookSourceType") !in setOf(0,2)) return "仅支持小说或漫画规则"
        return when (this) {
            SEARCH -> when {
                site.search.isBlank() -> "缺少搜索入口"
                site.ruleSearch.field("bookList").isEmpty() -> "缺少搜索列表规则"
                site.ruleSearch.field("name").isEmpty() -> "缺少书名规则"
                else -> ""
            }
            DISCOVER -> when {
                !site.raw.optBoolean("enabledExplore",true) -> "已关闭发现"
                site.discover.isEmpty() -> "缺少发现入口"
                site.raw.obj("ruleExplore").field("bookList").isBlank() &&
                    site.ruleSearch.field("bookList").isBlank() -> "缺少发现列表规则"
                else -> ""
            }
            INFO -> ""
            TOC -> if (site.ruleToc.field("chapterList").isBlank()) "缺少目录规则" else ""
            BODY -> if (site.ruleContent.field("content").isBlank()) "缺少正文规则" else ""
        }
    }

    fun scripted(site: ReadingSource): Boolean = this in site.scriptedSteps

    fun requireReady(c: Context, site: ReadingSource) {
        require(site.enabled) { "书源未启用" }
        val issue = problem(site)
        require(issue.isEmpty()) { issue }
        if (scripted(site) && !RuleAccess.granted(c,site)) throw StepApproval(site,this)
    }
}

internal class StepApproval(val site: ReadingSource, val step: ReadingStep) :
    IllegalStateException(step.label + "需要授权隔离脚本")

internal enum class Participation(val label: String) {
    READY("参与"), OFF("已停用"), DISCOVER("仅发现"), ASK("待授权"), MISSING("缺规则")
}

internal fun ReadingSource.participation(c: Context?): Participation = when {
    !enabled -> Participation.OFF
    search.isBlank() && mode=="legado" && ReadingStep.DISCOVER.problem(this).isEmpty() -> Participation.DISCOVER
    ReadingStep.SEARCH.problem(this).isNotEmpty() -> Participation.MISSING
    ReadingStep.SEARCH.scripted(this) && (c==null || !RuleAccess.granted(c,this)) -> Participation.ASK
    else -> Participation.READY
}

/** Membership is independent of the single auto-update owner. Old 5.1 records are read in place. */
internal fun JSONObject.memberIds(): Set<String> = buildSet {
    addAll(obj("applied").keys().asSequence().toList())
    optJSONArray("members")?.let { ids -> repeat(ids.length()) { add(ids.getString(it)) } }
}

internal data class SourceBatch(val id: Long, val title: String, val ids: Set<String>)
internal data class SearchScope(
    val groups: Set<String> = emptySet(),
    val batches: Set<Long> = emptySet(),
    val sites: Set<String> = emptySet(),
    val all: Boolean = false,
) {
    val empty get() = !all && groups.isEmpty() && batches.isEmpty() && sites.isEmpty()
    fun select(index: SourceIndex): Set<String> {
        if (all) return index.sites.mapTo(linkedSetOf()) { it.id }
        val ids=sites.toMutableSet()
        batches.forEach {ids.addAll(index.batches[it]?.ids.orEmpty())}
        groups.forEach {ids.addAll(index.groupIds[it].orEmpty())}
        // Always preserve the user's source order, even when selecting groups in reverse.
        return index.pool.asSequence().map {it.id}.filter {it in ids}.toCollection(linkedSetOf())
    }
    fun repeatedLinks(index:SourceIndex):Int {
        if(batches.size<2)return 0
        val ids=hashSetOf<String>()
        return batches.sumOf {id->index.batches[id]?.ids.orEmpty().count {!ids.add(it)}}
    }
    fun stale(index: SourceIndex) = !all && (empty || sites.any { it !in index.byId } ||
        groups.any { it !in index.groupIds } || batches.any { index.batches[it]?.ids.isNullOrEmpty() })
    fun title(index: SourceIndex): String {
        if (all) return "全部书源"
        if (empty) return "未选书源"
        return (groups + batches.map { index.batches[it]?.title ?: "已移除订阅" } +
            sites.take(2).map { index.byId[it]?.name ?: "已移除书源" }).take(2).joinToString("、") +
            if (groups.size + batches.size + sites.size > 2) " 等" else ""
    }
    fun encode() = JSONObject().put("all",all).put("groups",JSONArray(groups.toList()))
        .put("subscriptions",JSONArray(batches.toList())).put("sites",JSONArray(sites.toList())).toString()
    companion object {
        fun decode(value: String): SearchScope {
            val o=JSONObject(value)
            fun values(k:String) = o.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) }.toSet() }
            return SearchScope(values("groups"),values("subscriptions").map { it.toLong() }.toSet(),
                values("sites"),o.optBoolean("all"))
        }
        fun from(sub: RuleSub) = SearchScope(batches=setOf(sub.id))
        fun linked(selection:Set<Long>,history:Map<Long,RuleLog>) =
            SearchScope(batches=selection.filterTo(linkedSetOf()) {(history[it]?.linked ?: 0)>0})
        fun single(site: ReadingSource) = SearchScope(sites=setOf(site.id))
        fun default(index: SourceIndex) = if (index.sites.isEmpty()) single(Catalog.guten) else SearchScope(all=true)
    }
}

internal class SearchMemory(c: Context) {
    private val prefs=c.getSharedPreferences("reader_search_v2",0)
    var pinned: SearchScope?
        get() = prefs.getString("pin",null)?.let { runCatching { SearchScope.decode(it) }.getOrElse { SearchScope() } }
        set(value) { prefs.edit().putString("pin",value?.encode()).apply() }
    var rememberTerms: Boolean
        get()=prefs.getBoolean("remember",true)
        set(value) { prefs.edit().putBoolean("remember",value).apply() }
    var recent: List<String>
        get()=runCatching {
            val a=JSONArray(prefs.getString("recent","[]") ?: "[]")
            List(a.length()) { a.getString(it) }
        }.getOrDefault(emptyList())
        set(value) { prefs.edit().putString("recent",JSONArray(value.take(40)).toString()).apply() }
    fun record(term:String) {
        val text=term.trim().take(120)
        if (rememberTerms && text.isNotBlank()) recent=listOf(text)+recent.filterNot { it.equals(text,true) }
    }
    var categories: Set<String>
        get()=prefs.getStringSet("categories",emptySet()).orEmpty().toSet()
        set(value) { prefs.edit().putStringSet("categories",value.toSet()).apply() }
}

internal fun String.searchText() = Normalizer.normalize(trim(),Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).filterNot { it.isWhitespace() }

internal fun String.searchAuthor()=trim().removePrefix("作者：").removePrefix("作者:").searchText()

internal data class SearchEdition(val site: ReadingSource, val hit: ShelfHit) {
    val name=hit.title.searchText()
    val author=hit.author.searchAuthor()
    val key = if (author.isEmpty() || hit.sub) "u\u0000"+site.id+"\u0000"+hit.url
        else "w\u0000"+name+"\u0000"+author
    fun rank(q:String) = when {
        name==q -> 0
        author==q -> 1
        name.startsWith(q) -> 2
        name.contains(q) -> 3
        author.contains(q) -> 4
        else -> 5
    }
}

internal data class WorkHit(val key:String,val rank:Int,val editions:List<SearchEdition>)
internal class WorkIndex {
    private val works=linkedMapOf<String,LinkedHashMap<Pair<String,String>,SearchEdition>>()
    @Synchronized fun add(site:ReadingSource, hits:List<ShelfHit>) {
        for (hit in hits) {
            val edition=SearchEdition(site,hit)
            works.getOrPut(edition.key) { linkedMapOf() }[site.id to hit.url]=edition
        }
    }
    @Synchronized fun results(
        term:String,exact:Boolean,filter:String="",published:Map<String,SearchPage>?=null,
    ):List<WorkHit> {
        val q=term.searchText()
        val all=filter.isBlank()
        val ranks=List(6) { ArrayList<WorkHit>() }
        for ((key,values) in works) {
            val list=values.values.filter {
                (all || it.site.id==filter) && (published==null || published[it.site.id]?.listing!=null)
            }
            val rank=list.firstOrNull()?.rank(q) ?: continue
            if (exact && rank>1) continue
            ranks[rank].add(WorkHit(key,rank,list))
        }
        return ranks.flatten()
    }
}

internal data class SearchPage(
    val site: ReadingSource, val listing: Listing? = null, val number: Int = 0,
    val problem: String = "", val millis: Long = 0, val origin:String = "",
) {
    val hasNext get() = !listing?.next.isNullOrBlank()
    fun append(found:Listing, elapsed:Long):SearchPage {
        val old=listing?.items.orEmpty()
        val urls=old.mapTo(hashSetOf()) { it.url }
        val new=found.items.filter { urls.add(it.url) }
        val stop=new.isEmpty() || (site.mode!="legado" && found.next==listing?.next)
        return copy(listing=found.copy(items=old+new,next=if(stop) "" else found.next),
            number=number+1,problem="",millis=elapsed,origin="")
    }
}
