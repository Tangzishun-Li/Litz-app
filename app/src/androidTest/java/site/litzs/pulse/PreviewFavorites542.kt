package site.litzs.pulse

import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.AccountLibrary

/** Read-only synthetic list. Opening it can never enqueue music or reach a service. */
internal fun previewFavorites542(): AccountLibrary {
    fun item(id: Int, title: String, artist: String, type: String = "song") =
        JSONObject().put("key", id.toString(16).padStart(24, '0')).put("source", "netease")
            .put("kind", type).put("name", title).put("duration", if (type == "song") 210 else 5)
            .put("artist", artist).put("album", "在晴天")
    val playlist = item(801, "合成喜欢的音乐", "海岸乐队", "playlist")
    val rows = JSONArray().put(item(911, "银色电台", "海岸乐队"))
        .put(item(912, "树梢", "南山")).put(item(913, "风吹过船舷", "十二月的回声"))
        .put(item(914, "浅湾落日", "阿野")).put(item(915, "水岸来信", "白昼三重奏"))
    return AccountLibrary({ request ->
        when (request.getString("op")) {
            "lists" -> JSONObject().put("state", "ready").put("items", JSONArray().put(playlist))
            "open" -> {
                check(request.getString("key") == playlist.getString("key"))
                JSONObject().put("items", rows).put("total", rows.length()).put("offset", 0)
            }
            else -> error("Unexpected synthetic library request")
        }
    }, { _, _ -> error("Read-only preview") })
}
