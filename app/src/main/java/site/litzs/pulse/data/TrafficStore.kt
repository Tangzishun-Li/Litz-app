package site.litzs.pulse.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.widget.RefreshPlan

internal class DuplicateAddress : Exception()

internal fun copySensitive(c: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras =
        PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    c.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

internal object TrafficStore {
    val rows = MutableStateFlow<List<TrafficLine>?>(null)
    val checking = MutableStateFlow(emptySet<String>())
    private val network by lazy { TrafficNetwork() }
    private val disk = Mutex()
    private val requests = mutableMapOf<String, Job>()

    private fun publish(c: Context, items: List<StoredTraffic>) {
        val safe = items.map { it.line }
        rows.value = safe
        val now = System.currentTimeMillis() / 1000
        val cards = safe.map { TrafficSummary(it) }
        val gl =
            Glimpse(
                title = cards.firstOrNull()?.label.orEmpty(),
                at = cards.firstOrNull()?.at ?: 0L,
                a = safe.size,
                b = safe.count { it.due(now) },
                c = safe.count { it.hasError },
                traffic = cards,
            )
        Highlights.put(c, Part.TRAFFIC, gl)
    }

    fun installed(c: Context) = TrafficVault(c).exists()

    suspend fun rescheduleAlerts(c: Context) = withContext(Dispatchers.IO) {
        disk.withLock {
            if (!Part.TRAFFIC.enabled(c)) return@withLock
            val work = androidx.work.WorkManager.getInstance(c)
            TrafficVault(c).load().forEach {
                work.cancelAllWorkByTag("traffic-reminder-" + it.line.id)
                TrafficAlerts.arm(c, it.line)
            }
        }
    }

    suspend fun load(c: Context) =
        withContext(Dispatchers.IO) {
            if (!Part.TRAFFIC.enabled(c)) return@withContext
            disk.withLock {
                val list = TrafficVault(c).load()
                publish(c, list)
                list.forEach { TrafficAlerts.arm(c, it.line) }
            }
        }

    private suspend fun change(c: Context, alter: (List<StoredTraffic>) -> List<StoredTraffic>) =
        withContext(Dispatchers.IO) {
            disk.withLock {
                check(Part.TRAFFIC.enabled(c))
                val vault = TrafficVault(c)
                val old = vault.load()
                val updated = alter(old)
                if (updated === old) return@withLock
                vault.save(updated)
                publish(c, updated)
                val before = old.associate { it.line.id to it.line }
                val after = updated.associate { it.line.id to it.line }
                (before.keys - after.keys).forEach {
                    TrafficAlerts.clear(c, it)
                    site.litzs.pulse.widget.ShelfCards.forgetAccount(c, it)
                }
                after.forEach { (id, row) ->
                    val prev = before[id]
                    if (
                        prev == null ||
                            row.leadDays != prev.leadDays ||
                            row.expires != prev.expires
                    ) {
                        TrafficAlerts.clear(c, id)
                        TrafficAlerts.arm(c, row)
                    }
                }
                if (old.isEmpty() || updated.isEmpty()) RefreshPlan.TRAFFIC.schedule(c)
            }
        }

    suspend fun save(
        c: Context,
        id: String?,
        name: String,
        raw: String,
        route: TrafficRoute,
        days: Int,
        manualExpiry: Long? = null,
        client: TrafficClient = TrafficClient.CLASH,
    ): String {
        val key = id ?: UUID.randomUUID().toString()
        val label = name.trim()
        require(
            label.isNotBlank() &&
                label.length <= 36 &&
                "://" !in label &&
                '?' !in label &&
                label.none { it.isISOControl() }
        )
        require(manualExpiry==null || manualExpiry in 1L..253402300799L)
        require(days in listOf(0, 1, 3, 7, 14))
        change(c) { items ->
            val existing = items.firstOrNull { it.line.id == id }
            check(id == null || existing != null)
            val url = raw.trim().ifEmpty { existing?.address.orEmpty() }
            val parsed = requireNotNull(subscriptionAddress(url))
            if (route == TrafficRoute.SEOUL) require(parsed.port in listOf(443, 8443))
            if (items.any { it.line.id != id && subscriptionAddress(it.address) == parsed })
                throw DuplicateAddress()
            val row =
                if (url == existing?.address)
                    existing.line.copy(label = label, route = route, leadDays = days)
                else TrafficLine(key, label, route, days)
            val entry = StoredTraffic(row.copy(manualExpiry=manualExpiry,client=client), url)
            if (existing == null) items + entry
            else items.map { if (it.line.id == id) entry else it }
        }
        // A changed URL or route must not keep an older lookup in progress.
        stop(key)
        return key
    }

    suspend fun first(c: Context, id: String) =
        change(c) { items -> items.sortedByDescending { it.line.id == id } }

    suspend fun delete(c: Context, id: String) {
        stop(id)
        change(c) { items -> items.filterNot { it.line.id == id } }
    }

    suspend fun forAlert(c: Context, id: String): TrafficLine? =
        withContext(Dispatchers.IO) {
            disk.withLock { TrafficVault(c).load().firstOrNull { it.line.id == id }?.line }
        }

    internal suspend fun backup(c:Context):org.json.JSONArray=withContext(Dispatchers.IO) {
        disk.withLock { org.json.JSONArray(TrafficVault(c).load().map { it.json() }) }
    }

    internal fun validateTransfer(j:org.json.JSONObject):StoredTraffic{
        val item=StoredTraffic.parse(j)
        require(item.line.id.matches(Regex("[a-f0-9-]{36}")) && item.line.leadDays in setOf(0,1,3,7,14))
        require(item.line.label.length in 1..36 && "://" !in item.line.label && '?' !in item.line.label && item.line.label.none{it.isISOControl()})
        require(subscriptionAddress(item.address)!=null)
        require(item.line.usage.expire?.let{it in 0L..253402300799L}!=false)
        return item
    }

    internal suspend fun restoreTransferred(c:Context,items:List<StoredTraffic>){
        if(items.isEmpty())return
        withContext(Dispatchers.IO){
            disk.withLock{
                val vault=TrafficVault(c)
                val previous=vault.load()
                val existing=previous.map{subscriptionAddress(it.address)}.toMutableSet()
                val ids=previous.map{it.line.id}.toMutableSet()
                // A new server is a different trust boundary. Restored links start in phone-only mode.
                val incoming=items.filter{ids.add(it.line.id)&&existing.add(subscriptionAddress(it.address))}.map{
                    StoredTraffic(it.line.copy(route=TrafficRoute.PHONE),it.address)
                }
                if(incoming.isNotEmpty())vault.save(previous+incoming)
                if(Part.TRAFFIC.enabled(c)){
                    publish(c,previous+incoming)
                    incoming.forEach{TrafficAlerts.arm(c,it.line)}
                    RefreshPlan.TRAFFIC.schedule(c)
                }
            }
        }
    }

    suspend fun copy(c: Context, id: String) {
        val text =
            withContext(Dispatchers.IO) {
                disk.withLock { TrafficVault(c).load().first { it.line.id == id }.address }
            }
        check(Part.TRAFFIC.enabled(c))
        copySensitive(c, "订阅链接", text)
    }

    private fun stop(id: String) =
        synchronized(requests) {
            requests.remove(id)?.cancel()
            checking.update { it - id }
        }

    fun cancelAll() =
        synchronized(requests) {
            requests.values.toList().forEach { it.cancel() }
            requests.clear()
            checking.value = emptySet()
        }

    suspend fun poll(c: Context, only: String? = null, olderThan: Long? = null) =
        withContext(Dispatchers.IO) {
            if (!Part.TRAFFIC.enabled(c)) return@withContext
            val profile = SettingsRepository(c).current().pairing
            val ids =
                disk.withLock {
                    TrafficVault(c)
                        .load()
                        .filter { olderThan == null || it.line.attempt < olderThan }
                        .map { it.line.id }
                        .filter { only == null || only == it }
                }
            for (group in ids.chunked(2)) {
                if (!Part.TRAFFIC.enabled(c)) break
                supervisorScope {
                    group
                        .map { id ->
                            async {
                                val job = currentCoroutineContext().job
                                synchronized(requests) {
                                    if (requests.containsKey(id)) return@async
                                    requests[id] = job
                                    checking.update { it + id }
                                }
                                try {
                                    val entry =
                                        disk.withLock {
                                            TrafficVault(c).load().find { it.line.id == id }
                                        } ?: return@async
                                    val reply =
                                        network.read(entry.address, entry.line.route, profile, entry.line.client) {
                                            Part.TRAFFIC.enabled(c)
                                        }
                                    currentCoroutineContext().ensureActive()
                                    if (
                                        !Part.TRAFFIC.enabled(c) ||
                                            SettingsRepository(c).current().pairing != profile
                                    )
                                        return@async
                                    val now = System.currentTimeMillis() / 1000
                                    change(c) { items ->
                                        val saved =
                                            items.firstOrNull { it.line.id == id }
                                                ?: return@change items
                                        if (
                                            saved.address != entry.address ||
                                                saved.line.route != entry.line.route || saved.line.client!=entry.line.client
                                        )
                                            return@change items
                                        val next =
                                            saved.line.copy(
                                                usage = reply.usage ?: saved.line.usage,
                                                attempt = now,
                                                state = reply.state,
                                                checked =
                                                    if (reply.usage != null) now
                                                    else saved.line.checked,
                                                via = reply.route,
                                            )
                                        items.map {
                                            if (it.line.id != id) it
                                            else StoredTraffic(next, it.address)
                                        }
                                    }
                                } finally {
                                    synchronized(requests) {
                                        if (requests[id] === job) {
                                            requests.remove(id)
                                            checking.update { it - id }
                                        }
                                    }
                                }
                            }
                        }
                        .forEach {
                            try {
                                it.await()
                            } catch (e: CancellationException) {
                                currentCoroutineContext().ensureActive()
                            }
                        }
                }
            }
        }
}
