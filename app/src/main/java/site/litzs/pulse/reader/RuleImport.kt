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
) {
    // Prepared in the same IO job as the preview, even for very large subscription lists.
    val selected = choices.filter { it.selected }.map { it.item.id }.toSet()
    val counts = choices.groupingBy { it.status }.eachCount()
    val visible = RuleRows(choices)
}

internal class RuleRows(val rows: List<RuleChoice>) {
    val ids = rows.mapTo(linkedSetOf()) { it.item.id }
    val compatible = rows.filter { it.item.problem.isEmpty() }.mapTo(linkedSetOf()) { it.item.id }
}

internal class RuleLog(val at: Long, val changed: Int, val needsReview: Int, val failed: Boolean)

internal object RuleImport {
    private fun checkOwner(root: JSONObject, sub: RuleSub?, scheduled: Boolean = false) {
        if (sub == null) return
        val latest = root.optJSONArray("subscriptions")?.objects()?.firstOrNull { it.optLong("id")==sub.id }
        require(latest != null && latest.field("url")==sub.url && latest.optInt("type")==sub.type &&
            (!scheduled || latest.optBoolean("autoUpdate"))) { "订阅有变化，请重新打开" }
    }

    private fun sync(root: JSONObject, sub: RuleSub?) = root.obj("sync-"+sub?.id)
    private fun signature(obj: JSONObject) = digest(obj.toString())
    private fun key(item: RuleItem) = item.site?.url ?: item.id

    fun history(c: Context, subscriptions: List<RuleSub>): Map<Long,RuleLog> {
        val snapshot=RuleStore(c).snapshot()
        return subscriptions.associate { sub ->
            val row=sync(snapshot,sub)
            sub.id to RuleLog(row.optLong("at"),row.optInt("changed"),row.optInt("review"),row.optBoolean("failed"))
        }
    }

    fun local(root: JSONObject, kind: String): List<RuleItem> =
        root.optJSONArray(kind)?.objects().orEmpty().map { RuleItem.from(it,kind) }

    private fun existing(c: Context, root: JSONObject, kind: String): List<RuleItem> =
        if (kind=="books") Sources.list(c).filter { it.mode=="legado" }.map { RuleItem.from(it.raw,kind,it) }
        else local(root,kind)

    fun preview(c: Context, sub: RuleSub?, doc: RuleDocument): RulePlan {
        val root = RuleStore(c).snapshot()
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
        return RulePlan(sub,doc,choices,saved.keys().asSequence().count { it !in available })
    }

    fun apply(c: Context, plan: RulePlan, selected: Set<String>, keep: KeepOptions,
              scheduled: Boolean = false): Int {
        val kind = ruleKey(plan.document.type)
        val sub = plan.owner
        var count = 0
        val store = RuleStore(c)
        store.edit { root ->
            checkOwner(root,sub,scheduled)
            val record = sync(root,sub)
            val saved = record.obj("applied")
            // Serialize with the ordinary editor. An item changed after preview must be rechecked.
            synchronized(Sources) {
                check(Part.READER.enabled(c)) { "阅读模块已关闭" }
                val current = existing(c,root,kind).associateBy(::key)
                val fresh = linkedMapOf<String,JSONObject>()
                val updates = linkedMapOf<String,JSONObject>()
                val otherOwners = if (kind=="books" && sub != null)
                    root.keys().asSequence().filter { it.startsWith("sync-") && it != "sync-"+sub.id }
                        .mapNotNull { root.optJSONObject(it)?.optJSONObject("applied") }.toList()
                    else emptyList()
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
                    val next = row.merged(keep)
                    val applied = RuleItem.from(next,kind)
                    if (old != null) updates[old.id] = next else fresh[applied.id] = next
                    if (sub != null && kind=="books") {
                        // Manual import from a different subscription transfers update ownership.
                        otherOwners.forEach { it.remove(applied.id) }
                        saved.put(applied.id, signature(next))
                    }
                }
                count = fresh.size + updates.size
                if (count > 0) {
                    if (kind=="books") {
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
