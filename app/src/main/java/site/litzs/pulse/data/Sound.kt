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
            when (detail) {
                "timeout" -> "领取超时"
                "storage" -> "飞牛目录或空间不足"
                "revoked" -> "绑定已解除"
                "engine" -> "下载引擎不可用"
                "invalid" -> "没有有效音频"
                "unavailable" -> "来源暂不可用"
                else -> "下载失败"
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

        fun parse(j: JSONObject): List<Track> {
            val arr = j.optJSONArray("items") ?: return emptyList()
            return List(arr.length()) { i ->
                val t = arr.getJSONObject(i)
                Track(
                    t.getString("key"),
                    t.getString("name"),
                    t.optString("artist"),
                    t.optString("album"),
                    t.optString("source"),
                    t.optInt("duration"),
                    t.getString("kind"),
                    t.optString("state"),
                    t.optString("detail"),
                    t.optLong("size"),
                    t.optString("cover").takeIf { it.startsWith("https://") }.orEmpty(),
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

    suspend fun control(p: Pairing?, op: String, keys: List<String>): Int {
        val data = JSONObject().put("op", op).put("keys", JSONArray(keys))
        return Station.call(p, "/music/control", data).optInt("count")
    }

}
