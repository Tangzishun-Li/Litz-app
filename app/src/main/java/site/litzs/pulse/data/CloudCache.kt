package site.litzs.pulse.data

import android.content.Context
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val NETEASE_FAVORITES = "网易云收藏"

internal class CloudAccountChanged : IOException("网易云授权或歌单已变更，请重新打开歌单")
internal class CloudDirectoryEmpty : IOException("暂未读到网易云歌单，仍显示上次内容")
internal val CLOUD_SCOPE = Regex("[0-9a-f]{32}")

internal data class CloudIndex(
    val cards: List<Track>, val scope: String, val heart: String?, val at: Long,
) {
    fun card(row: Track) = AccountCard(if (row.key == heart) NETEASE_FAVORITES else row.name,
        key = row.key, count = row.duration, scope = scope, heartKey = heart)

    fun includes(card: AccountCard) =
        scope == card.scope && heart == card.heartKey && cards.any { it.key == card.key }
}

internal data class CloudSongsPage(val rows: List<Track>, val total: Int, val at: Long) {
    val complete get() = rows.size == total && at > 0L
}

/**
 * A single active generation, shared by the player and the browser. Never hold the disk lock
 * during a network call. A stale response cannot update memory or disk after an account change.
 */
internal class CloudCache(
    private val disk: PlaylistVault? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val active: () -> Boolean = { true },
) {
    val catalog = MutableStateFlow<CloudIndex?>(null)
    val hearts = MutableStateFlow<Set<String>>(emptySet())
    val indexLock = Mutex()
    private val pageLocks = Array(8) { Mutex() }
    fun pageLock(key: String) = pageLocks[(key.hashCode() and Int.MAX_VALUE) % pageLocks.size]
    private val retained = LinkedHashMap<String, CloudSongsPage>(4, .75f, true)
    private var loaded = false
    @Volatile private var changing = false
    @Volatile private var epoch = 0L
    private var checkedHearts = 0L
    private val session = java.util.UUID.randomUUID().toString()

    fun returnMarker(ticket: Long): String {
        verify(ticket)
        return session + "/" + ticket
    }

    // A rotation can restore a personal card only from the same in-memory
    // account generation. Never put playlist IDs, titles or shared URLs in a Bundle.
    fun cardMarker(card: AccountCard?): String? {
        if (card?.key == null || !active() || changing || catalog.value?.includes(card) != true) return null
        return site.litzs.pulse.reader.digest(session + "/" + epoch + "/" + card.key)
    }

    fun restoreCard(marker: String): AccountCard? {
        val index = catalog.value ?: return null
        return index.cards.asSequence().map(index::card).firstOrNull { cardMarker(it) == marker }
    }

    fun time() = now()
    fun fresh(stamp: Long, window: Long = 60_000L) = stamp > 0 && time() - stamp in 0L until window
    fun ticket() = epoch.also { verify(it) }
    fun verify(ticket: Long) {
        if (!active() || changing || ticket != epoch) throw CloudAccountChanged()
    }

    private suspend fun <T> access(body: () -> T): T = withContext(Dispatchers.IO) {
        diskLock.withLock { ensureActive(); body() }
    }

    // Eviction, a corrupt file or a full disk must not disable online listening.
    private fun <T> optional(body: () -> T): T? = try { body() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }

    suspend fun restore(): CloudIndex? = access {
        verify(epoch)
        if (!loaded) {
            val index = optional { disk?.index() }
            loaded = true
            if (index != null) catalog.value = index
        }
        catalog.value
    }

    private fun clear() {
        if (disk != null) CloudAudioRoute.forget()
        epoch++
        loaded = true
        catalog.value = null
        retained.clear()
        hearts.value = emptySet()
        checkedHearts = 0
        disk?.erase()
    }

    suspend fun reject(ticket: Long) = access {
        verify(ticket)
        clear()
    }

    /** Even an uncertain reply may have committed a switch. Discard before sending credentials. */
    suspend fun <T> reauthorize(change: suspend () -> T): T {
        var claimed = false
        try {
            access {
                verify(epoch)
                clear()
                changing = true
                claimed = true
            }
            return change()
        } finally {
            if (claimed) withContext(NonCancellable) { diskLock.withLock { changing = false } }
        }
    }

    suspend fun accept(ticket: Long, next: CloudIndex) = access {
        verify(ticket)
        val previous = catalog.value
        // The upstream empty_or_signed_out response is ambiguous. With the same verified
        // generation it cannot erase the last working snapshot or prove an unbind.
        if (previous != null && previous.cards.isNotEmpty() && next.cards.isEmpty() &&
            previous.scope == next.scope && next.scope.isNotEmpty()) throw CloudDirectoryEmpty()
        if (previous != null && (previous.scope != next.scope || previous.heart != next.heart ||
                next.scope.isEmpty() && next.heart == null && previous.cards.isNotEmpty())) clear()
        else if (previous == null && next.scope.isEmpty()) disk?.erase()
        val keep = next.cards.mapTo(hashSetOf()) { it.key }
        retained.keys.retainAll(keep)
        if (next.scope.isNotEmpty() && next.cards.isNotEmpty()) optional { disk?.store(next) }
        catalog.value = next
        loaded = true
    }

    private fun remember(key: String, page: CloudSongsPage) {
        retained[key] = page
        if (retained.size > 4) retained.remove(retained.keys.first())
        if (key == catalog.value?.heart) hearts.value = page.rows.mapTo(hashSetOf()) { it.key }
    }

    fun checkCard(ticket: Long, card: AccountCard) {
        verify(ticket)
        if (card.key != null && card.scope != null) {
            val index = catalog.value
            if (index == null || !index.includes(card)) {
                throw CloudAccountChanged()
            }
        }
    }

    suspend fun page(ticket: Long, card: AccountCard): CloudSongsPage? = access {
        checkCard(ticket, card)
        val key = card.key ?: return@access null
        val scope = card.scope ?: return@access null
        retained[key] ?: if (scope.isEmpty()) null else
            optional { disk?.songs(scope, key) }?.also { remember(key, it) }
    }

    suspend fun accept(ticket: Long, card: AccountCard, page: CloudSongsPage) = access {
        checkCard(ticket, card)
        require(page.complete)
        val key = card.key ?: return@access
        val index = catalog.value ?: return@access
        if (card.scope == null) return@access
        if (index.scope.isNotEmpty()) optional { disk?.store(index, key, page) }
        remember(key, page)
    }

    /** Bound passive refreshes even if a player repeatedly opens during a network outage. */
    suspend fun shouldSync(): Boolean = access {
        verify(epoch)
        if (fresh(checkedHearts, 60_000L)) false
        else { checkedHearts = time(); true }
    }

    companion object {
        private val diskLock = Mutex()
        @Volatile private var current: Pair<ServiceRoutes, CloudCache>? = null
        @Synchronized fun device(c: Context): CloudCache {
            val routes = ServiceProfile.routes
            current?.takeIf { it.first == routes }?.let { return it.second }
            val app = c.applicationContext
            lateinit var cache: CloudCache
            cache = CloudCache(PlaylistVault(app, routes.hub + "\n" + routes.edge)) {
                routes.ready && ServiceProfile.routes == routes && current?.second === cache && Part.MUSIC.enabled(app)
            }
            current = routes to cache
            return cache
        }

        @Synchronized private fun forget(cache: CloudCache) {
            if (current?.second === cache) current = null
        }

        suspend fun unpair(c: Context) {
            val cache = device(c)
            withContext(NonCancellable) {
                cache.access {
                    try { cache.clear() }
                    finally { forget(cache) }
                }
            }
        }
    }
}
