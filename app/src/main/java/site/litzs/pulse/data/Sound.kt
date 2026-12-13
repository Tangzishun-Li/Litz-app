package site.litzs.pulse.data

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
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
) {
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

    private val http =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(75, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

    suspend fun preview(c: Context, track: Track): File =
        withContext(Dispatchers.IO) {
            require(track.key.matches(Regex("[a-f0-9]{24}")) && Part.MUSIC.enabled(c))
            val request = PhoneIdentity.request(PhoneIdentity.EDGE, "/music/preview/" + track.key)
            val call = http.newCall(request)
            val file = File.createTempFile("listen-", ".audio", c.cacheDir)
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw PulseServiceError("此来源暂时无法试听，请尝试其他版本")
                    val b = r.body ?: throw PulseServiceError("没有取得音频")
                    var total = 0
                    file.outputStream().use { out ->
                        val bytes = ByteArray(32768)
                        val input = b.byteStream()
                        while (true) {
                            ensureActive()
                            if (!Part.MUSIC.enabled(c)) throw CancellationException()
                            val n = input.read(bytes)
                            if (n < 0) break
                            total += n
                            require(total <= 32 * 1024 * 1024) { "超出试听大小限制" }
                            out.write(bytes, 0, n)
                        }
                    }
                    require(total > 512) { "没有可用的音频" }
                }
                file
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }
}
