package site.litzs.pulse.data

import org.json.JSONArray
import org.json.JSONObject

internal data class NasSong(
    val number: Int,
    val name: String,
    val artist: String,
    val album: String,
    val format: String,
    val bytes: Long,
) {
    val description
        get() = listOf(artist, album).filter { it.isNotBlank() }.joinToString(" · ")

    val keyword
        get() = listOf(name, artist).joinToString(" ").trim().take(72)
}

internal data class NasInventory(
    val paired: Boolean,
    val capable: Boolean,
    val seen: Long,
    val updated: Long,
    val state: String,
    val issue: String,
    val total: Int,
    val size: Long,
    val received: Int,
    val skipped: Int,
    val partial: Boolean,
    val matches: Int,
    val more: Boolean,
    val songs: List<NasSong>,
) {
    val running
        get() = state == "pending" || state == "scanning"

    val message
        get() =
            when {
                !paired -> "请先在音乐库连接飞牛接收端。"
                !capable -> "接收端尚未就绪。请使用 3.1 接收端，允许手动扫描，等待一次连接。"
                state == "pending" -> "等待飞牛领取扫描请求，通常在一分钟内开始。"
                state == "scanning" -> "扫描中，已收到 " + received + " 首。扫描完成前仍显示上次的曲库。"
                issue == "empty" -> "这次没有找到音频，已保留旧目录。请检查挂载。"
                issue == "source" -> "未能完成扫描，请检查 NAS 目录和网络。"
                issue == "timeout" -> "上次扫描已超时，检查飞牛是否在线后再试。"
                updated == 0L -> "尚未扫描。仅按你的操作读取已挂载的音乐目录。"
                total == 0 -> "没有找到音频。请检查 library 和 existing 的挂载。"
                partial -> "本次只同步前 20,000 首。"
                skipped > 0 -> "已跳过 " + skipped + " 个无法读取的条目。"
                else -> ""
            }

    companion object {
        fun parse(d: JSONObject): NasInventory {
            val items = d.optJSONArray("items") ?: JSONArray()
            return NasInventory(
                d.optBoolean("paired"),
                d.optBoolean("capable"),
                d.optLong("seen"),
                d.optLong("updated"),
                d.optString("state"),
                d.optString("detail"),
                d.optInt("count"),
                d.optLong("size"),
                d.optInt("received"),
                d.optInt("skipped"),
                d.optBoolean("truncated"),
                d.optInt("matches"),
                d.optBoolean("more"),
                List(items.length()) { i ->
                    val song = items.getJSONObject(i)
                    NasSong(
                        song.getInt("pos"),
                        song.getString("name"),
                        song.optString("artist"),
                        song.optString("album"),
                        song.getString("format"),
                        song.getLong("bytes"),
                    )
                },
            )
        }
    }
}

internal data class SongGroup(val id: String, val title: String, val count: Int, val revision: String = "")

internal data class SongGroups(
    val lists: List<SongGroup>,
    val selected: String,
    val added: Int,
    val more: Boolean,
    val tracks: List<Track>,
) {
    val current
        get() = lists.firstOrNull { it.id == selected }

    companion object {
        fun parse(d: JSONObject): SongGroups {
            val groups = d.optJSONArray("lists") ?: JSONArray()
            return SongGroups(
                List(groups.length()) { i ->
                    val g = groups.getJSONObject(i)
                    SongGroup(g.getString("id"),g.getString("title"),g.getInt("count"),
                        if(g.optString("id")==d.optString("selected"))d.optString("revision") else "")
                },
                d.optString("selected"),
                d.optInt("added"),
                d.optBoolean("more"),
                Track.parse(d),
            )
        }
    }
}

internal fun interface ShelfRequest {
    suspend fun send(path: String, body: JSONObject): JSONObject
}

internal suspend fun ShelfRequest.nas(op: String, q: String, order: Int, page: Int): NasInventory {
    val by = listOf("title", "artist", "album", "size")
    val data =
        JSONObject().put("op", op).put("q", q.take(80)).put("sort", by[order]).put("page", page)
    return NasInventory.parse(send("/music/catalog", data))
}

internal suspend fun ShelfRequest.lists(
    op: String,
    list: String,
    title: String,
    page: Int,
    keys: List<String>,
    base: String = "",
): SongGroups {
    val data =
        JSONObject()
            .put("op", op)
            .put("list", list)
            .put("title", title)
            .put("page", page)
            .put("keys", JSONArray(keys))
    if(base.isNotBlank() && op!="list")data.put("base",base)
    return SongGroups.parse(send("/music/playlists", data))
}

/** A playlist is paginated on the wire. Never silently play only the first page. */
internal suspend fun ShelfRequest.wholePlaylist(list:SongGroup, initial:SongGroups?, page:Int):List<Track> {
    val tracks=linkedMapOf<String,Track>()
    var cursor=0
    require(list.count in 1..1000)
    while (cursor < 100) {
        val part=if(cursor==page && initial?.selected==list.id) initial else
            lists("list",list.id,"",cursor,emptyList())
        require(part.selected==list.id && part.current?.count==list.count &&
            (list.revision.isBlank() || part.current?.revision==list.revision)) { "歌单已改变，请刷新重试" }
        val before=tracks.size
        part.tracks.filter { it.song }.forEach { tracks[it.key]=it }
        if (!part.more) break
        require(tracks.size>before) { "未能读取整张歌单" }
        cursor++
    }
    require(tracks.size==list.count) { "歌单已改变，请刷新重试" }
    return tracks.values.toList()
}

/** Refer to immutable positions in a verified snapshot. No track identifiers, links or
 * arbitrary inserts can be smuggled into this operation. The wire cap stays 4 KiB. */
internal suspend fun ShelfRequest.revise(list:SongGroup,original:List<Track>,tracks:List<Track>):SongGroups {
    require(list.revision.matches(Regex("[a-f0-9]{64}"))){"请先升级自托管服务器，再编辑顺序"}
    require(original.size==list.count && original.size<=1000)
    val byId=original.mapIndexed {i,t->t.key to i}.toMap()
    require(byId.size==original.size && tracks.distinctBy {it.key}.size==tracks.size)
    val buf=java.nio.ByteBuffer.allocate(2*tracks.size)
    tracks.forEach {buf.putShort(byId.getValue(it.key).toShort())}
    val data=JSONObject().put("op","revise").put("list",list.id).put("base",list.revision)
        .put("order",android.util.Base64.encodeToString(buf.array(),android.util.Base64.NO_WRAP))
    val result=SongGroups.parse(send("/music/playlists",data))
    require(result.selected==list.id && result.current?.count==tracks.size && result.current?.revision?.isNotEmpty()==true)
    return result
}
