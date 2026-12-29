package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Local parsing only. Never resolve a supplied URL and never send tracking IDs. */
internal fun neteasePlaylistId(paste: String): String? {
    val input = paste.trim()
    val valid = Regex("[1-9][0-9]{0,19}")
    if (valid.matches(input)) return input
    if (input.length > 2048) return null
    val raw = Regex("""https?://[^\s<>"“”]+""", RegexOption.IGNORE_CASE).find(input)?.value
        ?.trimEnd('。', '，', '、', '）', ')', '】', ',', '.', ']') ?: return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (url.host !in setOf("music.163.com", "y.music.163.com", "m.music.163.com") ||
        url.username.isNotEmpty() || url.password.isNotEmpty() || url.port !in setOf(80, 443)) return null
    val link = if (url.encodedPath == "/" && url.encodedFragment?.startsWith("/playlist?") == true)
        ("https://music.163.com" + url.encodedFragment).toHttpUrlOrNull() ?: return null else url
    if (link.encodedPath.trimEnd('/') !in setOf("/playlist", "/m/playlist")) return null
    return link.queryParameterValues("id").singleOrNull()?.takeIf(valid::matches)
}

internal val Track.neteaseLikes: Boolean get() {
    val n = name.replace(" ", "")
    return n.endsWith("喜欢的音乐") || n.endsWith("喜歡的音樂") ||
        n in setOf("我喜欢", "喜欢的歌曲", "我喜欢的歌曲", "我的红心歌曲", "红心音乐", "红心歌曲",
            "紅心音樂", "紅心歌曲", "我喜歡的歌曲", "LikedSongs")
}

internal data class AccountCard(
    val title: String, val key: String? = null, val publicId: String? = null, val count: Int = 0,
    val scope: String? = null, val heartKey: String? = null,
)

internal class NeteaseLoginRequired : Exception()

internal class AccountLibrary(
    private val request: suspend (JSONObject) -> JSONObject,
    private val control: suspend (String, List<String>) -> Int,
    private val followRequest: (suspend (JSONObject) -> JSONObject)? = null,
    val issueNasCode: (suspend () -> LinkCode)? = null,
    val cache: CloudCache = CloudCache(),
    private val qualityProbe: (suspend () -> MusicQualitySupport?)? = null,
    private val qualityControl: (suspend (String, List<String>, String) -> Int)? = null,
    private val qualityKeysProbe: (suspend (List<String>) -> MusicQualitySupport?)? = null,
) {
    constructor(c: Context, p: Pairing?) : this(
        { data ->
            check(Part.MUSIC.enabled(c) && Seoul.supports(p))
            withContext(Dispatchers.IO) {
                val result = Seoul.playlists(p, data.toString())
                ensureActive()
                check(Part.MUSIC.enabled(c) && Seoul.supports(p))
                JSONObject(result)
            }
        },
        { op, keys ->
            check(Part.MUSIC.enabled(c))
            MusicApi.control(p, op, keys)
        },
        followRequest = { data ->
            check(Part.MUSIC.enabled(c))
            val detailed = data.opt("selective") == true || data.optString("op") == "repair_selected"
            val result = Seoul.followPlaylist(p, data.toString(), detailed)
            currentCoroutineContext().ensureActive()
            check(Part.MUSIC.enabled(c))
            withContext(Dispatchers.Default) { JSONObject(result) }
        },
        issueNasCode = {
            check(Part.MUSIC.enabled(c))
            Station.pair(p, "nas", "飞牛 NAS")
        },
        cache = CloudCache.device(c),
        qualityProbe = { MusicApi.qualities(p) },
        qualityControl = { op, keys, quality -> MusicApi.control(p, op, keys, quality) },
        qualityKeysProbe = { keys -> MusicApi.qualities(p, keys) },
    )
    private fun args(op: String) = JSONObject().put("kind", "account_playlists")
        .put("source", "netease").put("op", op)
    private val key = Regex("[a-f0-9]{24}")

    val supportsFollow get() = followRequest != null

    suspend fun follow(
        card: AccountCard, op: String = "state", revision: String? = null, proof: String? = null,
    ): FollowState {
        require(card.key != null && key.matches(card.key) && card.publicId == null)
        require(op in setOf("state", "start", "check", "pause", "resume", "stop", "scan", "inspect", "repair"))
        require((op == "repair") == (proof != null))
        val input = JSONObject().put("op", op).put("key", card.key)
        if (op != "state") {
            require(revision != null && revision.matches(Regex("[a-f0-9]{32}")))
            input.put("revision", revision)
        }
        if (proof != null) {
            require(proof.matches(Regex("[a-f0-9]{32}")))
            input.put("proof", proof)
        }
        return followCall(card, input)
    }

    /** A new consent is required even for an existing incremental subscription. */
    suspend fun mirror(card: AccountCard, state: FollowState): FollowState {
        require(state.mirrorSupported && state.mirrorBound && !state.mirroring && !state.queuePaused)
        val input = selectionInput(card, state, "mirror")
        return followCall(card, input).also {
            if (it.issue.isEmpty() && it.revision != null) require(it.state == "active" && it.mirroring)
        }
    }

    /** Deliberately separate from whole-playlist repair, which can also enable future sync. */
    suspend fun inspectSelection(card: AccountCard, state: FollowState): FollowState {
        require(state.selective)
        val input = selectionInput(card, state, "inspect").put("selective", true)
        return followCall(card, input).also {
            if (it.issue.isEmpty() && it.revision != null) require(it.selective && !it.audit?.items.isNullOrEmpty())
        }
    }

    suspend fun repairSelection(card: AccountCard, state: FollowState, keys: List<String>): FollowState {
        require(state.mayRepairSelection && keys.size in 1..100 && keys.distinct().size == keys.size)
        val audit = requireNotNull(state.audit)
        val permitted = audit.items.filter { it.eligible }.mapTo(hashSetOf()) { it.key }
        require(keys.all { it in permitted })
        val input = selectionInput(card, state, "repair_selected")
            .put("proof", audit.proof).put("keys", JSONArray(keys))
        return followCall(card, input).also {
            if (it.issue.isEmpty() && it.revision != null) {
                val reply = requireNotNull(it.audit).items.associateBy { item -> item.key }
                require(it.selective && it.added == keys.size && keys.all { key ->
                    reply[key]?.let { row -> row.reason == "queued" && row.detail == "waiting" } == true
                })
            }
        }
    }

    private fun selectionInput(card: AccountCard, state: FollowState, op: String): JSONObject {
        require(card.key != null && key.matches(card.key) && card.publicId == null)
        require(card.scope != null && CLOUD_SCOPE.matches(card.scope))
        require(state.revision != null && CLOUD_SCOPE.matches(state.revision))
        return JSONObject().put("op", op).put("key", card.key)
            .put("scope", card.scope).put("revision", state.revision)
    }

    private suspend fun followCall(card: AccountCard, input: JSONObject): FollowState {
        val ticket = cache.ticket()
        if (card.scope != null) cache.checkCard(ticket, card)
        val body = checkNotNull(followRequest).invoke(input)
        val result = withContext(Dispatchers.Default) { FollowState.parse(body) }
        cache.verify(ticket)
        if (card.scope != null) cache.checkCard(ticket, card)
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun parseIndex(body: JSONObject, scope: String): CloudIndex {
        val state = body.getString("state")
        require(state == "ready" || state == "empty_or_signed_out")
        require(body.getJSONArray("items").length() <= 50)
        val lists = Track.parse(body).distinctBy { it.key }
        require(lists.all { it.source == "netease" && it.kind == "playlist" && key.matches(it.key) })
        require((state == "ready") == lists.isNotEmpty())
        val heart = if (body.optString("heartKey").isNotBlank()) {
            body.optString("heartKey").takeIf { id -> lists.any { it.key == id } }
        } else lists.singleOrNull { it.neteaseLikes }?.key
        return CloudIndex(lists.sortedByDescending { it.key == heart }, scope, heart, cache.time())
    }

    suspend fun directory(force: Boolean = false): CloudIndex {
        val ticket = cache.ticket()
        cache.restore()
        return cache.indexLock.withLock {
            cache.verify(ticket)
            val previous = cache.catalog.value
            if (!force && previous != null && previous.cards.isNotEmpty() && cache.fresh(previous.at)) {
                return@withLock previous
            }
            val body = request(args("lists"))
            currentCoroutineContext().ensureActive()
            // A playlist ID, even the unique red-heart one, is not an authorization ID.
            // Missing generations on old gateways allow in-memory browsing only.
            val scope = body.opt("scope") as? String
            if (body.has("scope") && (scope == null || scope.isNotEmpty() && !CLOUD_SCOPE.matches(scope))) {
                cache.reject(ticket)
                throw CloudAccountChanged()
            }
            val next = if (scope == "") CloudIndex(emptyList(), "", null, cache.time())
            else try { parseIndex(body, scope.orEmpty()) }
            catch (e: Exception) {
                if (previous != null && scope.orEmpty() != previous.scope) cache.reject(ticket)
                throw e
            }
            cache.accept(ticket, next)
            next
        }
    }

    suspend fun lists(): List<Track> = directory().cards

    /** Shared links are never inserted in the personal cache. A new partial download must
     * not replace a complete playlist, even for one frame. */
    suspend fun songs(card: AccountCard, force: Boolean = false, show: (CloudSongsPage) -> Unit) {
        val ticket = cache.ticket()
        val old = cache.page(ticket, card)
        if (old != null) show(old)
        val slot = card.key ?: "public"
        cache.pageLock(slot).withLock {
            cache.checkCard(ticket, card)
            val ready = cache.page(ticket, card)
            if (ready != null && ready !== old) show(ready)
            if (!force && ready != null && cache.fresh(ready.at)) return@withLock
            download(card, ticket) { rows, total ->
                if (rows.size == total) {
                    val next = CloudSongsPage(rows, total, cache.time())
                    cache.accept(ticket, card, next)
                    cache.checkCard(ticket, card)
                    show(next)
                } else if (ready == null) show(CloudSongsPage(rows, total, 0L))
            }
        }
    }

    /** An explicit tap opens a fixed HTTPS song page. No write to the local or server library. */
    suspend fun songPage(songKey: String): String {
        require(key.matches(songKey))
        val ticket = cache.ticket()
        val index = cache.restore() ?: directory()
        val scope = index.scope
        if (scope.isEmpty()) throw NeteaseLoginRequired()
        require(CLOUD_SCOPE.matches(scope))
        val body = request(args("song").put("key", songKey).put("scope", scope))
        currentCoroutineContext().ensureActive()
        cache.verify(ticket)
        require(body.opt("scope") == scope && body.opt("key") == songKey && body.opt("songId") is String)
        val id = body.getString("songId")
        require(id.matches(Regex("[1-9][0-9]{0,18}")))
        return "https://music.163.com/song?id=" + id
    }

    /** No periodic job. Used only by a visible player or another playlist. */
    suspend fun syncHearts(force: Boolean = false) {
        val previous = cache.restore()
        if (!force && previous != null && previous.heart == null && cache.fresh(previous.at)) return
        val page = previous?.let { index ->
            index.cards.firstOrNull { it.key == index.heart }?.let { cache.page(cache.ticket(), index.card(it)) }
        }
        if (!force && page != null && cache.fresh(page.at, 300_000L)) return
        if (!force && !cache.shouldSync()) return
        val index = directory(force)
        val heart = index.cards.firstOrNull { it.key == index.heart } ?: return
        songs(index.card(heart), force = force) {}
    }

    suspend fun tracks(card: AccountCard, page: (List<Track>, Int) -> Unit) {
        download(card, cache.ticket()) { batch, count -> page(batch, count) }
    }

    private suspend fun download(card: AccountCard, ticket: Long, page: suspend (List<Track>, Int) -> Unit) {
        var next = when {
            card.key != null && key.matches(card.key) -> args("open").put("key", card.key)
            card.publicId != null && neteasePlaylistId(card.publicId) == card.publicId ->
                args("shared").put("playlist", card.publicId)
            else -> error("Invalid playlist reference")
        }
        val tracks = ArrayList<Track>()
        var cursor = ""
        var size = -1
        while (true) {
            currentCoroutineContext().ensureActive()
            cache.checkCard(ticket, card)
            val obj = request(next)
            currentCoroutineContext().ensureActive()
            cache.checkCard(ticket, card)
            // Shared requests never carry a personal scope, even if the server includes
            // one on their continuation pages. Personal pages must agree with lists.
            if (card.scope != null && (if (card.scope.isEmpty()) obj.has("scope")
                else obj.opt("scope") != card.scope)) {
                cache.reject(ticket)
                throw CloudAccountChanged()
            }
            if (size < 0) size = obj.getInt("total")
            require(size in 0..3000 && obj.getInt("total") == size && obj.getInt("offset") == tracks.size)
            require(obj.getJSONArray("items").length() <= 120)
            val batch = withContext(Dispatchers.Default) { Track.parse(obj) }
            require(batch.size == minOf(120, size - tracks.size) && batch.all {
                it.song && it.source == "netease" && key.matches(it.key)
            })
            tracks.addAll(batch)
            val token = obj.optString("cursor")
            if (tracks.size < size) {
                require(token.matches(Regex("[0-9a-f]{32}")) && (cursor.isEmpty() || cursor == token))
            } else require(token.isEmpty())
            cache.checkCard(ticket, card)
            page(tracks.toList(), size)
            if (tracks.size == size) return
            cursor = token
            next = args("more").put("cursor", cursor).put("offset", tracks.size)
        }
    }

    suspend fun qualities(keys: List<String> = emptyList()): MusicQualitySupport? =
        if (keys.isNotEmpty() && qualityKeysProbe != null) qualityKeysProbe.invoke(keys)
        else qualityProbe?.invoke()

    suspend fun act(op: String, selection: List<Track>, quality: String? = null): Int {
        require(op == "save" || op == "queue")
        require(selection.size in 1..100 && selection.all {
            key.matches(it.key) && it.source == "netease" && (it.song || (op == "save" && it.kind == "playlist"))
        })
        val keys = selection.map { it.key }.distinct()
        if (op == "queue" && quality != null && qualityControl != null) {
            return qualityControl(op, keys, quality)
        }
        return control(op, keys)
    }
}
