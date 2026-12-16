package site.litzs.pulse.reader

import android.content.Context
import androidx.work.*
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.RuleSubType
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Part

internal class RulePlan(
    val owner: RuleSub?,
    val document: RuleDocument,
    val choices: List<RuleChoice>,
    val missing: Int,
    val knownGroups:List<String> = emptyList(),
    val automaticRules:List<SourceGroupRule> = emptyList(),
) {
    var conflicts: Set<String> = emptySet()
    var takeOver = false
    // Prepared in the same IO job as the preview, even for very large subscription lists.
    val selected = choices.filter { row ->
        val site=row.item.site
        if(owner==null && site!=null)row.selected && when(site.participation(null)) {
            Participation.READY, Participation.DISCOVER -> true
            else -> false
        } else row.selected
    }.map { it.item.id }.toSet()
    val counts = choices.groupingBy { it.status }.eachCount()
    val visible = RuleRows(choices)
    val groups=choices.asSequence().flatMap {it.item.site?.groups.orEmpty().asSequence()}.groupingBy {it}.eachCount()
    val ungrouped=choices.count {it.item.site?.groups?.isEmpty()==true}

    fun filter(term:String,status:RuleStatus?,group:String?,picked:Set<String>?) =
        filter(term,status,if(group==null)emptySet() else setOf(group),picked)

    fun filter(term:String,status:RuleStatus?,groups:Set<String>,picked:Set<String>?):RuleRows {
        val word=term.trim()
        if(word.isBlank() && status==null && groups.isEmpty() && picked==null)return visible
        return RuleRows(choices.filter { row->
            val item=row.item
            val names=item.site?.groups.orEmpty()
            (status==null || status==row.status) && (picked==null || item.id in picked) &&
                (groups.isEmpty() || if(names.isEmpty())"" in groups else names.any { it in groups }) &&
                (word.isBlank() || item.name.contains(word,true) || item.group.contains(word,true) ||
                    item.site?.host?.contains(word,true)==true)
        })
    }

    // Existing entries may have a locally assigned identifier different from the manifest's.
    fun importedIds(selected:Set<String>)=choices.asSequence().filter {it.item.id in selected}
        .map {it.old?.id ?: it.item.id}.toCollection(linkedSetOf())

    suspend fun previewGroups(picked:Set<String>,options:KeepOptions,takeOwnership:Boolean):GroupReport {
        val importing=choices.asSequence().filter {
            it.item.site!=null && it.item.id in picked && (takeOwnership || it.old==null || it.old.id !in conflicts)
        }.map {ReadingSource(it.merged(options))}
        return SourceGrouping(automaticRules).inspect(importing)
    }
}

internal class RuleRows(val rows: List<RuleChoice>) {
    val ids = rows.mapTo(linkedSetOf()) { it.item.id }
    val compatible = rows.filter { it.item.problem.isEmpty() }.mapTo(linkedSetOf()) { it.item.id }
}

internal class RuleLog(val at: Long, val changed: Int, val needsReview: Int, val failed: Boolean,
    val linked:Int=0, val searchable:Int=0, val undo:Boolean=false)

internal object RuleImport {
    private fun checkOwner(root: JSONObject, sub: RuleSub?, scheduled: Boolean = false) {
        if (sub == null) return
        val latest = root.optJSONArray("subscriptions")?.objects()?.firstOrNull { it.optLong("id")==sub.id }
        require(latest != null && latest.field("url")==sub.url && latest.optInt("type")==sub.type &&
            (!scheduled || latest.optBoolean("autoUpdate"))) { "订阅有变化，请重新打开" }
    }

    private fun sync(root: JSONObject, sub: RuleSub?) = root.obj("sync-"+sub?.id)
    private fun signature(obj: JSONObject) = digest(obj.toString())
    private fun key(item: RuleItem) = item.site?.let { it.mode+"\n"+it.url } ?: item.id

    fun history(c:Context,subscriptions:List<RuleSub>?=null,snapshot:JSONObject=RuleStore(c).snapshot()):Map<Long,RuleLog> {
        val sites=Sources.list(c).associateBy { it.id }
        val flags=sites.mapValues { it.value.participation(c) }
        val all=subscriptions ?: snapshot.optJSONArray("subscriptions")?.objects().orEmpty().map {RuleStore.decode(it)}
        return all.associate { sub ->
            val row=sync(snapshot,sub)
            val ids=if(sub.type==RuleSubType.BOOK_SOURCE || sub.type==RuleSubType.AUTO)
                row.memberIds().intersect(sites.keys) else emptySet()
            sub.id to RuleLog(row.optLong("at"),row.optInt("changed"),row.optInt("review"),row.optBoolean("failed"),
                ids.size,ids.count { flags[it]==Participation.READY },row.has("undo"))
        }
    }

    fun local(root: JSONObject, kind: String): List<RuleItem> =
        root.optJSONArray(kind)?.objects().orEmpty().map { RuleItem.from(it,kind) }

    private fun existing(c: Context, root: JSONObject, kind: String): List<RuleItem> =
        if (kind=="books") Sources.list(c).map { RuleItem.from(it.raw,kind,it) }
        else local(root,kind)

    fun preview(c: Context, sub: RuleSub?, doc: RuleDocument): RulePlan {
        // Local files and pasted book sources must work without opening the subscription vault.
        val books=doc.type==RuleSubType.BOOK_SOURCE
        val root = if(sub==null && books) JSONObject() else RuleStore(c).snapshot()
        checkOwner(root,sub)
        val index = existing(c,root,ruleKey(doc.type)).associateBy(::key)
        val saved = sync(root,sub).obj("applied")
        val choices = doc.items.map { item ->
            val old = index[key(item)]
            val status = when {
                old == null -> RuleStatus.NEW
                saved.has(old.id) && saved.field(old.id) != signature(old.raw) -> RuleStatus.EDITED
                item.stamp > old.stamp -> RuleStatus.UPDATE
                saved.has(old.id) && item.stamp == 0L && old.stamp == 0L &&
                    signature(RuleChoice(item,old,RuleStatus.UPDATE).merged(KeepOptions())) != signature(old.raw) ->
                    RuleStatus.UPDATE
                else -> RuleStatus.EXISTING
            }
            RuleChoice(item,old,status)
        }
        val available = choices.mapNotNull { it.old?.id }.toSet()
        val members=sync(root,sub).memberIds()
        val groups=if(books)index.values.flatMap { it.site?.groups.orEmpty() }.distinct() else emptyList()
        val automatic=if(books)SourceGrouping.load(c) else emptyList()
        return RulePlan(sub,doc,choices,members.count { it !in available },groups,automatic).apply {
            if (sub!=null && doc.type==RuleSubType.BOOK_SOURCE) {
                val owned=root.keys().asSequence().filter { it.startsWith("sync-") && it!="sync-"+sub.id }
                    .flatMap { root.obj(it).obj("applied").keys().asSequence() }.toSet()
                conflicts=available.intersect(owned)
            }
        }
    }

    fun apply(c: Context, plan: RulePlan, selected: Set<String>, keep: KeepOptions,
              scheduled: Boolean = false): Int {
        val kind = ruleKey(plan.document.type)
        val sub = plan.owner
        var count = 0
        val store = RuleStore(c)
        fun write(root:JSONObject) {
            checkOwner(root,sub,scheduled)
            val record = sync(root,sub)
            val saved = record.obj("applied")
            // Serialize with the ordinary editor. An item changed after preview must be rechecked.
            synchronized(Sources) {
                check(Part.READER.enabled(c)) { "阅读模块已关闭" }
                val current = existing(c,root,kind).associateBy(::key)
                val grouping=if(kind=="books") {
                    require(SourceGrouping.load(c)==plan.automaticRules) { "自动分组规则已变动，请重新预览" }
                    SourceGrouping(plan.automaticRules)
                } else null
                val localIds=if(kind=="books")Sources.list(c).mapTo(hashSetOf()) { it.id } else emptySet()
                val fresh = linkedMapOf<String,JSONObject>()
                val updates = linkedMapOf<String,JSONObject>()
                val keyName = "sync-"+sub?.id
                val members = record.memberIds().toMutableSet()
                val previous = JSONObject()
                val owners = linkedMapOf<String,String>()
                if (kind=="books" && sub!=null) {
                    root.keys().asSequence().filter { it.startsWith("sync-") }.forEach { key ->
                        val row=root.obj(key)
                        // Preserve all 5.1 associations before any ownership changes.
                        if (!row.has("members")) row.put("members",JSONArray(row.memberIds().toList()))
                        row.obj("applied").keys().forEach { owners[it]=key }
                    }
                }
                var review = plan.missing
                plan.choices.forEach { row ->
                    val item = row.item
                    val old = current[key(item)]
                    if (scheduled) {
                        if (old == null || !saved.has(old.id) || saved.field(old.id) != signature(old.raw) ||
                            row.status == RuleStatus.EDITED || item.problem.isNotBlank()) {
                            if (row.status != RuleStatus.EXISTING) review++
                            return@forEach
                        }
                        if (row.status != RuleStatus.UPDATE) return@forEach
                    } else if (item.id !in selected) return@forEach
                    require(old?.raw?.toString() == row.old?.raw?.toString()) { "本机书源刚刚有变动，请重新预览" }
                    val id=old?.id ?: item.id
                    require(old!=null || id !in localIds) { "旧书源已更改地址，请先检查本机书源" }
                    val previousOwner=owners[id]
                    val shared=previousOwner!=null && previousOwner!=keyName
                    // Connecting a second subscription must not overwrite the first one's rule.
                    val linkOnly=shared && old!=null && !plan.takeOver
                    val next = if (linkOnly) requireNotNull(old).raw else row.merged(keep).also { grouping?.assign(it) }
                    val applied = RuleItem.from(next,kind)
                    if (old != null) updates[old.id] = next else fresh[applied.id] = next
                    if (sub != null && kind=="books") {
                        val before=JSONObject().put("joined",id in members).put("after",signature(next))
                            .put("ownerBefore",previousOwner).put("ownerAfter",if (linkOnly) previousOwner else keyName)
                        if (old!=null) before.put("old",old.raw)
                        if (previousOwner!=null) before.put("sig",root.obj(previousOwner).obj("applied").field(id))
                        previous.put(id,before)
                        members.add(id)
                        if (!linkOnly) {
                            if (shared) root.obj(requireNotNull(previousOwner)).obj("applied").remove(id)
                            saved.put(applied.id, signature(next))
                        }
                    }
                }
                count = fresh.size + updates.size
                if (count > 0) {
                    if (kind=="books") {
                        if (sub!=null) {
                            record.put("members",JSONArray(members.toList()))
                            record.put("undo",store.checkpoint(sub,previous))
                        }
                        val original = Sources.list(c)
                        val kept = original.map { source -> updates[source.id]?.let(::ReadingSource) ?: source }
                        Sources.change(c,kept + fresh.values.map(::ReadingSource))
                    } else {
                        val kept = local(root,kind).map { updates[it.id] ?: it.raw }
                        root.put(kind,JSONArray(kept+fresh.values))
                    }
                }
                if (sub != null) root.put("sync-"+sub.id,record.put("at",System.currentTimeMillis())
                    .put("applied",saved).put("changed",count).put("failed",false).put("review",review))
            }
        }
        if(sub==null && kind=="books")write(JSONObject()) else store.edit(::write)
        return count
    }

    fun rollback(c: Context, sub:RuleSub):Int {
        val store=RuleStore(c)
        var count=0
        store.edit { root ->
            checkOwner(root,sub)
            check(Part.READER.enabled(c))
            val record=sync(root,sub)
            val backup=store.previous(sub,record.field("undo"))
            synchronized(Sources) {
                val original=Sources.list(c)
                val sites=original.associateBy { it.id }.toMutableMap()
                val members=record.memberIds().toMutableSet()
                val owners=mutableMapOf<String,String>()
                val shared=hashSetOf<String>()
                root.keys().asSequence().filter { it.startsWith("sync-") }.forEach { key ->
                    val row=root.obj(key)
                    row.obj("applied").keys().forEach { owners[it]=key }
                    if (key!="sync-"+sub.id) shared.addAll(row.memberIds())
                }
                val remove=mutableSetOf<String>()
                backup.keys().forEach { id ->
                    val row=backup.getJSONObject(id)
                    val now=sites[id]
                    require(now!=null && signature(now.raw)==row.field("after") &&
                        owners[id]==row.field("ownerAfter")) { "这批书源后来有改动，已保留现状" }
                    val old=row.optJSONObject("old")
                    if(old!=null) sites[id]=ReadingSource(old)
                    else if(id !in shared) { sites.remove(id); remove.add(id) }
                    if(!row.optBoolean("joined")) members.remove(id)
                    record.obj("applied").remove(id)
                    val key=row.field("ownerBefore")
                    if(key.isNotBlank() && root.has(key)) root.obj(key).obj("applied").put(id,row.field("sig"))
                    count++
                }
                record.put("members",JSONArray(members.toList())).put("changed",0)
                    .put("review",0).put("failed",false).put("at",System.currentTimeMillis()).remove("undo")
                Sources.change(c,sites.values.toList(),remove)
                // Do not reinstate any revoked permissions.
                store.discard(sub.id)
            }
        }
        return count
    }

    fun manage(c: Context, row: RuleItem, remove: Boolean) {
        require(row.kind=="rss" || row.kind=="replace")
        RuleStore(c).edit { root ->
            val values = local(root,row.kind).mapNotNull { item ->
                if (item.id != row.id) item.raw
                else if (remove) null
                else item.raw.put(if (row.kind=="replace") "isEnabled" else "enabled",!item.enabled)
            }
            root.put(row.kind,JSONArray(values))
        }
    }

    fun failure(c: Context, sub: RuleSub) {
        RuleStore(c).edit { root ->
            checkOwner(root,sub)
            root.put("sync-"+sub.id,sync(root,sub).put("failed",true))
        }
    }
}

internal object RuleScheduler {
    fun schedule(c: Context, requested: Boolean = RuleStore(c).all.any { it.autoUpdate }) {
        val manager = WorkManager.getInstance(c)
        if (!requested || !Part.READER.enabled(c)) manager.cancelUniqueWork("reading_rule_subscriptions")
        else manager.enqueueUniquePeriodicWork("reading_rule_subscriptions",ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RuleUpdateWorker>(24,TimeUnit.HOURS)
                .setInitialDelay(24,TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true).build()).addTag("part-READER").build())
    }
}

class RuleUpdateWorker(context: Context, params: WorkerParameters): CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val c = applicationContext
        if (!Part.READER.enabled(c)) return@withContext Result.success()
        val subs = runCatching { RuleStore(c).all }.getOrElse { return@withContext Result.failure() }
        for (sub in subs.filter { it.autoUpdate && it.type == RuleSubType.BOOK_SOURCE }) {
            ensureActive()
            if (!Part.READER.enabled(c) || isStopped) break
            try {
                if (RuleStore(c).findByUrl(sub.url) != sub) continue
                val plan = RuleImport.preview(c,sub,RuleLinks.read(c,sub.url,sub.type))
                ensureActive()
                if (!Part.READER.enabled(c) || isStopped) break
                RuleImport.apply(c,plan,emptySet(),KeepOptions(),scheduled=true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { runCatching { RuleImport.failure(c,sub) } }
        }
        Result.success()
    }
}
