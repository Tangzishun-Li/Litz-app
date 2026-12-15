package site.litzs.pulse.reader

import android.content.Context
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class SiteFilter(val title: String) {
    ALL("全部状态"), AVAILABLE("可用"), OFF("已停用"), ISSUE("待检查"), COMIC("漫画"), OPDS("OPDS"), LOGIN("已登录"), SEARCH("可搜索"), ASK("搜索待授权"), DISCOVERY("含发现")
}
internal enum class SiteOrder(val title: String) {
    SAVED("保存顺序"), NAME("按名称"), LAST("最近更新"), SPEED("上次响应")
}

internal class SourceIndex(val sites: List<ReadingSource> = emptyList(), c: Context? = null, val includeBatches:Boolean=true) {
    val pool = (sites + Catalog.guten).distinctBy { it.id }
    val byId = pool.associateBy { it.id }
    val participation = pool.associate { it.id to it.participation(c) }
    val batches: Map<Long,SourceBatch> = if (!includeBatches || c==null) emptyMap() else runCatching {
        val root=RuleStore(c).snapshot()
        root.optJSONArray("subscriptions")?.objects().orEmpty().map { item ->
            val id=item.getLong("id")
            SourceBatch(id,item.field("name"),root.obj("sync-"+id).memberIds().intersect(byId.keys))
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
    val groups = sites.flatMap { it.groups }.distinct()
    val ungrouped = sites.any { it.groups.isEmpty() }

    fun filter(query: String, kind: SiteFilter, group: String?, sort: SiteOrder): List<ReadingSource> {
        val hits = when {
            kind == SiteFilter.ALL && group == null && query.isBlank() -> sites
            else -> sites.filter { site ->
                (group == null || (if (group.isEmpty()) site.groups.isEmpty() else group in site.groups)) &&
                    site.matchesQuery(query) && when(kind) {
                        SiteFilter.ALL -> true
                        SiteFilter.AVAILABLE -> site.enabled && canRun(site)
                        SiteFilter.OFF -> !site.enabled
                        SiteFilter.ISSUE -> !canRun(site)
                        SiteFilter.COMIC -> site.comic
                        SiteFilter.OPDS -> site.mode == "opds"
                        SiteFilter.LOGIN -> site.id in loggedIn
                        SiteFilter.SEARCH -> participation[site.id]==Participation.READY
                        SiteFilter.ASK -> participation[site.id]==Participation.ASK
                        SiteFilter.DISCOVERY -> site.discover.isNotEmpty() && site.raw.optBoolean("enabledExplore",true)
                    }
            }
        }
        return when(sort) {
            SiteOrder.SAVED -> hits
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
) {
    suspend fun apply(c: Context, snapshot: SourceIndex, selection: Set<String>) = withContext(Dispatchers.IO) {
        val originals=snapshot.sites.filter { it.id in selection }.associateBy { it.id }
        val names=group?.split(Regex("[,，;；\\n]"))?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val list=synchronized(Sources) {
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
                    else -> site.modified {
                        explore?.let { put("enabledExplore",it) }
                    enabled?.let { put("enabled",it) }
                        if (group != null) {
                            val combined = (if (append) site.groups + names else names).distinct().joinToString(",")
                            require(combined.length<=512) { "分组内容过长" }
                            put("bookSourceGroup",combined)
                        }
                    }
                }
            }
            val ordered = if(position!=null) {
                require(!remove && selection.size==1)
                val copy=next.toMutableList()
                val source=copy.removeAt(copy.indexOfFirst { it.id in selection })
                copy.add(position.coerceIn(0,copy.size),source)
                copy
            } else next
            Sources.change(c,ordered,if (remove) selection else emptySet())
        }
        SourceIndex(list,c)
    }
}

internal object SourceTiming {
    fun read(c:Context,site:ReadingSource)=c.getSharedPreferences("source_timing",0).getLong(site.id,0)
    fun record(c:Context,site:ReadingSource,millis:Long) {
        c.getSharedPreferences("source_timing",0).edit().putLong(site.id,millis.coerceAtLeast(1)).apply()
    }
}
