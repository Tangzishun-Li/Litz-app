package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        n in setOf("我喜欢", "喜欢的歌曲", "我喜欢的歌曲", "我的红心歌曲", "LikedSongs")
}

internal data class AccountCard(val title: String, val key: String? = null, val publicId: String? = null, val count: Int = 0)

internal class AccountLibrary(
    private val request: suspend (JSONObject) -> JSONObject,
    private val control: suspend (String, List<String>) -> Int,
    private val followRequest: (suspend (JSONObject) -> JSONObject)? = null,
    val issueNasCode: (suspend () -> LinkCode)? = null,
) {
    constructor(c: Context, p: Pairing?) : this(
        { data ->
            check(Part.MUSIC.enabled(c))
            withContext(Dispatchers.IO) { JSONObject(Seoul.playlists(p, data.toString())) }
        },
        { op, keys ->
            check(Part.MUSIC.enabled(c))
            MusicApi.control(p, op, keys)
        },
        followRequest = { data ->
            check(Part.MUSIC.enabled(c))
            val result = Seoul.followPlaylist(p, data.toString())
            currentCoroutineContext().ensureActive()
            check(Part.MUSIC.enabled(c))
            JSONObject(result)
        },
        issueNasCode = {
            check(Part.MUSIC.enabled(c))
            Station.pair(p, "nas", "飞牛 NAS")
        },
    )
    private fun args(op: String) = JSONObject().put("kind", "account_playlists")
        .put("source", "netease").put("op", op)
    private val key = Regex("[a-f0-9]{24}")

    val supportsFollow get() = followRequest != null

    suspend fun follow(card: AccountCard, op: String = "state", revision: String? = null): FollowState {
        require(card.key != null && key.matches(card.key) && card.publicId == null)
        require(op in setOf("state", "start", "check", "pause", "resume", "stop"))
        val input = JSONObject().put("op", op).put("key", card.key)
        if (op != "state") {
            require(revision != null && revision.matches(Regex("[a-f0-9]{32}")))
            input.put("revision", revision)
        }
        val body = checkNotNull(followRequest).invoke(input)
        currentCoroutineContext().ensureActive()
        return FollowState.parse(body)
    }

    suspend fun lists(): List<Track> {
        val body = request(args("lists"))
        require(body.optString("state") in setOf("ready", "empty_or_signed_out"))
        val lists = Track.parse(body)
        require(lists.size <= 50 && lists.all { it.source == "netease" && it.kind == "playlist" && key.matches(it.key) })
        return lists.distinctBy { it.key }.sortedByDescending { it.neteaseLikes }
    }

    suspend fun tracks(card: AccountCard, page: (List<Track>, Int) -> Unit) {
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
            val obj = request(next)
            currentCoroutineContext().ensureActive()
            if (size < 0) size = obj.getInt("total")
            require(size in 0..3000 && obj.getInt("total") == size && obj.getInt("offset") == tracks.size)
            val batch = withContext(Dispatchers.Default) { Track.parse(obj) }
            require(batch.size == minOf(120, size - tracks.size) && batch.all {
                it.song && it.source == "netease" && key.matches(it.key)
            })
            tracks.addAll(batch)
            val token = obj.optString("cursor")
            if (tracks.size < size) {
                require(token.matches(Regex("[0-9a-f]{32}")) && (cursor.isEmpty() || cursor == token))
            } else require(token.isEmpty())
            page(tracks.toList(), size)
            if (tracks.size == size) return
            cursor = token
            next = args("more").put("cursor", cursor).put("offset", tracks.size)
        }
    }

    suspend fun act(op: String, selection: List<Track>): Int {
        require(op == "save" || op == "queue")
        require(selection.size in 1..100 && selection.all {
            key.matches(it.key) && it.source == "netease" && (it.song || (op == "save" && it.kind == "playlist"))
        })
        return control(op, selection.map { it.key }.distinct())
    }
}
