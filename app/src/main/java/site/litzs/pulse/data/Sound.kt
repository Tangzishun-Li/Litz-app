package site.litzs.pulse.data

import org.json.JSONArray
import org.json.JSONObject

internal data class Track(
    val key: String,
    val name: String,
    val artist: String,
    val album: String,
    val source: String,
    val duration: Int,
    val kind: String,
    val state: String,
    val detail: String,
    val bytes: Long,
    val cover: String,
    val document: String = "",
    val nasCover: String = "",
    val pressing: Pressing,
    val quality: String = "",
    val actualQuality: String = "",
    val qualityNote: String = "",
    // Only an automatic queue choice may carry an alternative. Never persisted or handed off.
    @Transient val matched: MatchedSong? = null,
    val lyricsState: String = "",
    val coverState: String = "",
) {
    // Keep the 5.1 and 5.2 JVM constructor used when seeding upgrade fixtures.
    constructor(key:String, name:String, artist:String, album:String, source:String, duration:Int,
        kind:String, state:String, detail:String, bytes:Long, cover:String, document:String="", nasCover:String=""):
        this(key,name,artist,album,source,duration,kind,state,detail,bytes,cover,document,nasCover,Pressing.Empty)

    val song
        get() = kind == "song"

    val provider
        get() = origins[source] ?: source

    val subtitle
        get() =
            listOf(artist, album.takeUnless { it == name }.orEmpty(), provider)
                .filter { it.isNotBlank() }
                .joinToString("  ·  ")

    val length
        get() =
            if (duration <= 0) ""
            else if (song) "%d:%02d".format(duration / 60, duration % 60)
            else duration.toString() + " 首"

    val issue
        get() =
            musicQualityIssue(detail) ?: when (detail) {
                "timeout" -> "领取超时"
                "storage" -> "飞牛目录或空间不足"
                "revoked" -> "绑定已解除"
                "engine" -> "下载引擎不可用"
                "invalid" -> "没有有效音频"
                "unavailable" -> "来源暂不可用"
                else -> "下载失败"
            }

    // A completed audio write alone says nothing about either companion.
    val companionIssue: String
        get() {
            if (state != "done") return ""
            fun issue(status: String, item: String) = when (status) {
                "missing" -> "缺" + item
                "failed" -> item + "保存失败"
                else -> null
            }
            return listOfNotNull(issue(lyricsState, "歌词"), issue(coverState, "封面")).joinToString(" · ")
        }

    val qualitySummary: String
        get() {
            if (quality !in MUSIC_QUALITY_VALUES || state !in setOf("waiting", "working", "failed", "done"))
                return ""
            val selected = quality
            val actual = actualQuality.takeIf { it in MUSIC_QUALITY_VALUES && it != MUSIC_QUALITY_AUTO }.orEmpty()
            if (selected != MUSIC_QUALITY_AUTO && actual.isNotEmpty() && actual != selected) {
                val selectedRank = musicQualityRank(selected)
                val actualRank = musicQualityRank(actual)
                if (actualRank in 1..3 && selectedRank in 1..3) {
                    val direction = if (actualRank > selectedRank) "已升档" else "已降档"
                    return direction + "：所选 " + musicQualityLabel(selected) +
                        "，实际 " + musicQualityLabel(actual)
                }
            }
            if (qualityNote.isNotBlank()) return qualityNote
            return when {
                selected == MUSIC_QUALITY_AUTO && actual.isNotEmpty() ->
                    "自动档：实际 " + musicQualityLabel(actual)
                selected == MUSIC_QUALITY_AUTO -> "自动档"
                actual.isNotEmpty() && actual != selected ->
                    "实际 " + musicQualityLabel(actual)
                actual.isNotEmpty() ->
                    "所选 " + musicQualityLabel(selected) + "，实际 " + musicQualityLabel(actual)
                else -> "所选 " + musicQualityLabel(selected)
            }
        }

    companion object {
        val origins =
            linkedMapOf(
                "mix" to "聚合",
                "netease" to "网易云",
                "qq" to "QQ 音乐",
                "kuwo" to "酷我",
                "kugou" to "酷狗",
                "migu" to "咪咕",
                "bilibili" to "哔哩哔哩",
                "qishui" to "汽水",
                "apple" to "Apple Music",
                "spotify" to "Spotify",
            )

        private fun companionState(value: Any?) = when (value) {
            "saved", "exists", "missing", "failed" -> value.toString()
            else -> ""
        }

        fun parse(j: JSONObject): List<Track> {
            val arr = j.optJSONArray("items") ?: return emptyList()
            return List(arr.length()) { i ->
                val t = arr.getJSONObject(i)
                Track(
                    key = t.getString("key"),
                    name = t.getString("name"),
                    artist = t.optString("artist"),
                    album = t.optString("album"),
                    source = t.optString("source"),
                    duration = t.optInt("duration"),
                    kind = t.getString("kind"),
                    state = t.optString("state"),
                    detail = t.optString("detail"),
                    bytes = t.optLong("size"),
                    cover = t.optString("cover").takeIf { it.startsWith("https://") }.orEmpty(),
                    pressing = Pressing.Empty,
                    quality = t.optString("quality").takeIf { it in MUSIC_QUALITY_VALUES }.orEmpty(),
                    actualQuality = t.optString("actualQuality").takeIf {
                        it in MUSIC_QUALITY_VALUES && it != MUSIC_QUALITY_AUTO
                    }.orEmpty(),
                    qualityNote = t.optString("qualityNote").take(160),
                    lyricsState = companionState(t.opt("lyricsState")),
                    coverState = companionState(t.opt("coverState")),
                )
            }
        }
    }
}

internal object MusicApi {
    suspend fun search(
        p: Pairing?,
        q: String,
        source: String,
        kind: String,
        key: String? = null,
    ): List<Track> {
        val request =
            JSONObject().put("q", q).put("source", source).put("kind", kind).put("key", key)
        return Track.parse(Station.call(p, "/music/search", request))
    }

    suspend fun control(p: Pairing?, op: String, keys: List<String>, quality: String? = null): Int {
        val data = JSONObject().put("op", op).put("keys", JSONArray(keys))
        if (quality != null && quality in MUSIC_QUALITY_VALUES) data.put("quality", quality)
        return Station.call(p, "/music/control", data).optInt("count")
    }

    /** Null means the server has no capability declaration (old gateway) or it is temporarily unavailable. */
    suspend fun qualities(p: Pairing?, keys: List<String> = emptyList()): MusicQualitySupport? {
        if (!Seoul.supports(p)) return null
        return try {
            val body = if (keys.isEmpty()) null else JSONObject().put("keys", JSONArray(keys.take(100)))
            MusicQualitySupport.parse(Station.call(p, "/music/qualities", body))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

}
