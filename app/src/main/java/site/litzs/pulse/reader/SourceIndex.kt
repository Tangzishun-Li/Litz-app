package site.litzs.pulse.reader

import android.content.Context
import io.legado.app.data.entities.RuleSubType
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.Part

internal enum class SiteFilter(val title: String) {
    ALL("全部状态"), AVAILABLE("已启用且规则就绪"), OFF("已停用"), ISSUE("待检查"), COMIC("漫画"), OPDS("OPDS"), LOGIN("已登录"), SEARCH("可搜索"), ASK("搜索待授权"), DISCOVERY("已开启发现"), HIDDEN_DISCOVERY("已关闭发现"), ON("已启用"),
    NEED_LOGIN("可登录 · 未连接"), DUPLICATE("同名或同站")
}
internal enum class SiteOrder(val title: String) {
    SAVED("保存顺序"), NAME("按名称"), LAST("最近更新"), SPEED("上次响应"), HOST("按网址"), ENABLED("按启用状态")
}

internal class SourceIndex(val sites: List<ReadingSource> = emptyList(), c: Context? = null, val includeBatches:Boolean=true) {
    val pool = (sites + Catalog.guten).distinctBy { it.id }
    val byId = pool.associateBy { it.id }
    val participation = pool.associate { it.id to it.participation(c) }
    val batches: Map<Long,SourceBatch> = if (!includeBatches || c==null) emptyMap() else runCatching {
        val root=RuleStore(c).snapshot()
        val local=sites.mapTo(hashSetOf()) {it.id}
        root.optJSONArray("subscriptions")?.objects().orEmpty().mapNotNull { item ->
            val type=item.optInt("type",RuleSubType.BOOK_SOURCE)
            if(type!=RuleSubType.BOOK_SOURCE && type!=RuleSubType.AUTO)return@mapNotNull null
            val id=item.getLong("id")
            SourceBatch(id,item.field("name"),root.obj("sync-"+id).memberIds().intersect(local))
        }.filter { it.ids.isNotEmpty() }.associateBy { it.id }
    }.getOrDefault(emptyMap())
    private val loggedIn=sites.filter { c!=null && (if(it.mode=="opds") CatalogAccess.saved(c,it)
        else SourceSession.connected(c,it)) }.mapTo(hashSetOf()) { it.id }
    val latency=sites.associate { it.id to (c?.let { ctx -> SourceTiming.read(ctx,it) } ?: 0L) }
    private val runnable = sites.filter { RuleAccess.ready(c,it) }.mapTo(hashSetOf()) { it.id }
    val enabled = sites.filter { it.enabled && it.id in runnable }
    fun canRun(site: ReadingSource) = site.id in runnable
    val libraries = pool.filter { it.enabled && (participation[it.id]==Participation.READY ||
        (it.discover.isNotEmpty() && ReadingStep.DISCOVER.problem(it).isEmpty())) }
    val groupIds=buildMap<String,MutableSet<String>> {
        for(site in sites)for(group in site.groups)getOrPut(group){linkedSetOf()}.add(site.id)
    }
    val groups = groupIds.keys.toList()
    val ungroupedCount = sites.count { it.groups.isEmpty() }
    val ungrouped = ungroupedCount > 0
    private val repeats by lazy {
        val names=sites.groupingBy {it.name.trim().lowercase()}.eachCount()
        val domains=sites.groupingBy {it.host.lowercase()}.eachCount()
        sites.filter { (names[it.name.trim().lowercase()]?:0)>1 ||
            (it.host.isNotEmpty() && (domains[it.host.lowercase()]?:0)>1) }.mapTo(hashSetOf()){it.id}
    }

    fun filter(query: String, kind: SiteFilter, group: String?, sort: SiteOrder) =
        filter(query,kind,if(group==null) emptySet() else setOf(group),sort)

    fun filter(query: String, kind: SiteFilter, groups: Set<String>, sort: SiteOrder): List<ReadingSource> {
        val hits = when {
            kind == SiteFilter.ALL && groups.isEmpty() && query.isBlank() -> sites
            else -> sites.filter { site ->
                (groups.isEmpty() || (if (site.groups.isEmpty()) "" in groups else site.groups.any { it in groups })) &&
                    site.matchesQuery(query) && when(kind) {
                        SiteFilter.ALL -> true
                        SiteFilter.AVAILABLE -> site.enabled && canRun(site)
                        SiteFilter.OFF -> !site.enabled
                        SiteFilter.ISSUE -> !canRun(site)
                        SiteFilter.COMIC -> site.comic
                        SiteFilter.OPDS -> site.mode == "opds"
                        SiteFilter.LOGIN -> site.id in loggedIn
                        SiteFilter.NEED_LOGIN -> site.id !in loggedIn && (site.mode=="opds" || site.raw.field("loginUrl").isNotBlank())
                        SiteFilter.ON -> site.enabled
                        SiteFilter.DUPLICATE -> site.id in repeats
                        SiteFilter.HIDDEN_DISCOVERY -> site.discover.isNotEmpty() && !site.raw.optBoolean("enabledExplore",true)
                        SiteFilter.SEARCH -> participation[site.id]==Participation.READY
                        SiteFilter.ASK -> participation[site.id]==Participation.ASK
                        SiteFilter.DISCOVERY -> site.discover.isNotEmpty() && site.raw.optBoolean("enabledExplore",true)
                    }
            }
        }
        return when(sort) {
            SiteOrder.SAVED -> hits
            SiteOrder.HOST -> hits.sortedWith(compareBy<ReadingSource> {it.host}.thenBy {it.url.substringBefore('?')})
            SiteOrder.ENABLED -> hits.sortedByDescending {it.enabled}
            SiteOrder.SPEED -> hits.sortedBy { latency[it.id]?.takeIf { n -> n>0 } ?: Long.MAX_VALUE }
            SiteOrder.LAST -> hits.sortedByDescending { it.raw.optLong("lastUpdateTime") }
            SiteOrder.NAME -> {
                val collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
                hits.sortedWith { a,b -> collator.compare(a.name,b.name) }
            }
        }
    }
}

internal fun ReadingSource.matchesQuery(q: String) =
    q.isBlank() || name.contains(q,true) || host.contains(q,true) || group.contains(q,true) || kind.contains(q,true)

/** Apply an explicit selection against the same source versions that the user saw.
 * The reading shelf and chapter cache are independent and never deleted by a source edit.
 */
internal data class SourceChanges(
    val enabled: Boolean? = null, val group: String? = null, val append: Boolean = true,
    val remove: Boolean = false,
    val position: Int? = null,
    val explore:Boolean?=null,
    val subtract:Boolean=false,
    val orderKeys:List<String>?=null,
) {
    suspend fun apply(c: Context, snapshot: SourceIndex, selection: Set<String>) = withContext(Dispatchers.IO) {
        val originals=snapshot.sites.filter { it.id in selection }.associateBy { it.id }
        val names=group?.let(::sourceGroupNames).orEmpty()
        require(group==null || names.isNotEmpty() || group.isBlank() && !append && !subtract) { "请填写分组名称" }
        val list=synchronized(Sources) {
            check(Part.READER.enabled(c)) { "阅读模块已关闭" }
            require(selection.isNotEmpty() && originals.size == selection.size) { "请重新选择书源" }
            val now=Sources.list(c)
            val current=now.associateBy { it.id }
            require(originals.all { (id,seen) ->
                val present=current[id]
                present===seen || present?.raw?.toString()==seen.raw.toString()
            }) { "书源已变更，请重新检查所选项" }
            val next=now.mapNotNull { site ->
                when {
                    site.id !in selection -> site
                    remove -> null
                    enabled==null && group==null && explore==null -> site
                    else -> {
                        val newGroups=when {
                            group==null -> null
                            !append && !subtract -> names.checkedSourceGroups().takeUnless {it==site.raw.field("bookSourceGroup")}
                            else -> {
                                val original=sourceGroupNames(site.raw.field("bookSourceGroup"))
                                val next=if(subtract)original.filterNot {it in names} else (original+names).distinct()
                                if(next==original)null else next.checkedSourceGroups()
                            }
                        }
                        val newExplore=explore?.takeUnless {it==site.raw.optBoolean("enabledExplore",true)}
                        val newEnabled=enabled?.takeUnless {it==site.enabled}
                        // Do not create a pulseId or invalidate the subscription signature for an unchanged row.
                        if(newGroups==null && newExplore==null && newEnabled==null)site else site.modified {
                            newExplore?.let { put("enabledExplore",it) }
                            newEnabled?.let { put("enabled",it) }
                            newGroups?.let { put("bookSourceGroup",it) }
                        }
                    }
                }
            }
            val ordered = when {
                orderKeys!=null -> {
                    require(!remove && position==null && orderKeys.size==selection.size && orderKeys.toSet()==selection)
                    require(now.map {it.id}==snapshot.sites.map {it.id}){"保存顺序已变，请重新排列"}
                    val updated=next.associateBy {it.id}
                    val keys=orderKeys.iterator()
                    next.map { if(it.id in selection)updated.getValue(keys.next()) else it }
                }
                position!=null -> {
                    require(!remove)
                    val group=next.filter {it.id in selection}
                    val copy=next.filterNot {it.id in selection}.toMutableList()
                    copy.addAll(position.coerceIn(0,copy.size),group)
                    copy
                }
                else->next
            }
            if(ordered==now)now else Sources.change(c,ordered,if (remove) selection else emptySet())
        }
        SourceIndex(list,c,snapshot.includeBatches)
    }
}

internal object SourceTiming {
    fun read(c:Context,site:ReadingSource)=c.getSharedPreferences("source_timing",0).getLong(site.id,0)
    fun record(c:Context,site:ReadingSource,millis:Long) {
        c.getSharedPreferences("source_timing",0).edit().putLong(site.id,millis.coerceAtLeast(1)).apply()
    }
}
