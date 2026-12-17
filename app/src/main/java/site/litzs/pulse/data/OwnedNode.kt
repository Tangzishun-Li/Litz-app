package site.litzs.pulse.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private val businessZone = ZoneId.of("Asia/Shanghai")
private val stamp = DateTimeFormatter.ofPattern("MM/dd HH:mm", Locale.ROOT).withZone(businessZone)
private val nodeId = Regex("[a-z0-9-]{1,32}")
private val alias = Regex("""[\p{L}\p{M}\p{N}\p{So} ·_()（）\-–—]{1,40}""")

internal data class OwnedNode(
    val id: String,
    val label: String,
    val at: Long,
    val day: String,
    val upload: Long,
    val download: Long,
    val monthUpload: Long? = null,
    val monthDownload: Long? = null,
    val rx: Long? = null,
    val tx: Long? = null,
    val users: Long? = null,
) {
    private val sample = Instant.ofEpochSecond(at).atZone(businessZone)
    val sampled: String get() = stamp.format(sample)
    val total: Long get() = checkNotNull(TrafficUsage(upload, download).used)
    val expires: Long get() = minOf(at + 301, sample.toLocalDate().plusDays(1).atStartOfDay(businessZone).toEpochSecond())

    fun fresh(now: Long) = day == sample.toLocalDate().toString() && now >= at && now < expires

    fun age(now: Long): String = when {
        !fresh(now) -> "已过期"
        now - at < 60 -> "刚刚"
        else -> ((now - at) / 60).toString() + " 分钟前"
    }

    fun json() = JSONObject()
        .put("id", id).put("label", label).put("at", at).put("day", day)
        .put("upload", upload).put("download", download)
        .put("monthUpload", monthUpload).put("monthDownload", monthDownload)
        .put("rx", rx).put("tx", tx).put("users", users)
}

internal fun validOwnedIds(ids: List<String>) =
    ids.size <= 2 && ids.distinct().size == ids.size && ids.all { nodeId.matches(it) }

// An explicit selection never falls through to another node when one disappears.
internal fun ownedRows(nodes: List<OwnedNode>, ids: List<String>): List<OwnedNode?> = when {
    !validOwnedIds(ids) -> emptyList()
    ids.isEmpty() -> nodes.take(2)
    else -> ids.map { id -> nodes.find { it.id == id } }
}

private fun JSONObject.count(key: String): Long? {
    val value = opt(key)
    if (value !is Long && value !is Int) return null
    return (value as Number).toLong().takeIf { it >= 0 }
}

private fun parseOwnedNode(data: JSONObject, now: Long): OwnedNode? {
    val id = (data.opt("id") as? String)?.takeIf(nodeId::matches) ?: return null
    val label = (data.opt("label") as? String)?.trim()?.takeIf(alias::matches) ?: return null
    val at = data.count("at")?.takeIf { it in 1..now } ?: return null
    val day = data.opt("day") as? String ?: return null
    if (day != Instant.ofEpochSecond(at).atZone(businessZone).toLocalDate().toString()) return null
    return OwnedNode(
        id, label, at, day, data.count("upload") ?: return null, data.count("download") ?: return null,
        data.count("monthUpload"), data.count("monthDownload"), data.count("rx"), data.count("tx"), data.count("users"),
    )
}

internal fun parseOwned(data: JSONObject, now: Long): List<OwnedNode> {
    require(data.count("version") == 1L)
    val array = data.getJSONArray("nodes")
    require(array.length() <= 8)
    val nodes = (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let { parseOwnedNode(it, now) } }
    val counts = nodes.groupingBy { it.id }.eachCount()
    // A damaged or ambiguous row must not block other sources or look like an empty response.
    return nodes.filter { counts[it.id] == 1 }.also { require(array.length() == 0 || it.isNotEmpty()) }
}

internal fun ownedJson(nodes: List<OwnedNode>) =
    JSONObject().put("version", 1).put("nodes", JSONArray().apply { nodes.forEach { put(it.json()) } })
