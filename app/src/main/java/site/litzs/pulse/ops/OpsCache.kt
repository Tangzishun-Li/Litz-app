package site.litzs.pulse.ops

import org.json.JSONArray
import org.json.JSONObject

internal data class OpsCacheData(
    val summaryRaw: String? = null,
    val fetchedAtWall: Long = 0L,
    val histories: Map<String, String> = emptyMap(),
    val eventState: OpsEventState = OpsEventState(),
)

/** Account-guard around the device-only encrypted payload. */
internal class OpsCache(private val port: OpsVaultPort) {
    fun load(account: String): OpsCacheData? {
        if (account.isEmpty()) return null
        val raw = port.read() ?: return null
        val envelope =
            try {
                OpsCacheCodec.decode(raw)
            } catch (_: Exception) {
                port.clear()
                return null
            }
        if (envelope.first != account) return null
        return envelope.second
    }

    fun save(account: String, data: OpsCacheData) {
        require(account.isNotEmpty())
        port.write(OpsCacheCodec.encode(account, data))
    }

    fun clear() = port.clear()
}

internal object OpsCacheCodec {
    private const val VERSION = 1

    fun encode(account: String, data: OpsCacheData): String {
        val histories = JSONObject()
        for ((id, raw) in data.histories) {
            if (id in OpsPolicy.HOSTS) histories.put(id, raw)
        }
        val notified = JSONObject()
        for ((key, seq) in data.eventState.notified) notified.put(key, seq)
        val active = JSONArray()
        for (event in data.eventState.active.values) active.put(OpsProtocol.encodeEvent(event))
        val recovered = JSONArray()
        for (event in data.eventState.recovered.values) recovered.put(OpsProtocol.encodeEvent(event))
        return JSONObject()
            .put("v", VERSION)
            .put("account", account)
            .put("summary", data.summaryRaw ?: JSONObject.NULL)
            .put("fetched", data.fetchedAtWall)
            .put("histories", histories)
            .put("initialized", data.eventState.initialized)
            .put("cursor", data.eventState.cursor)
            .put("active", active)
            .put("notified", notified)
            .put("recovered", recovered)
            .put("notice", data.eventState.noticeState)
            .put("lastNotice", data.eventState.lastNoticeAt)
            .toString()
    }

    fun decode(raw: String): Pair<String, OpsCacheData> {
        val o = JSONObject(raw)
        require(o.optInt("v", -1) == VERSION) { "不支持的缓存版本" }
        val account = o.optString("account", "")
        require(account.isNotEmpty()) { "缓存账号缺失" }
        val summaryRaw = if (o.has("summary") && !o.isNull("summary")) {
            val value = o.get("summary")
            require(value is String) { "缓存摘要类型无效" }
            value as String
        } else {
            null
        }
        val fetched = o.optLong("fetched", 0L)
        require(fetched >= 0) { "缓存时间无效" }
        val histories = LinkedHashMap<String, String>()
        val historiesObject = o.optJSONObject("histories")
        if (historiesObject != null) {
            for (key in historiesObject.keys()) {
                require(key in OpsPolicy.HOSTS) { "缓存主机无效" }
                val value = historiesObject.get(key)
                require(value is String) { "缓存历史类型无效" }
                histories[key] = value as String
            }
        }
        val active = LinkedHashMap<String, OpsEvent>()
        val activeArray = o.optJSONArray("active") ?: JSONArray()
        for (i in 0 until activeArray.length()) {
            val item = activeArray.get(i)
            require(item is JSONObject) { "缓存事件类型无效" }
            val event = OpsProtocol.parseCachedEvent(item as JSONObject)
            active[OpsPolicy.eventKey(event)] = event
        }
        val notified = LinkedHashMap<String, Long>()
        val notifiedObject = o.optJSONObject("notified")
        if (notifiedObject != null) {
            for (key in notifiedObject.keys()) {
                val value = notifiedObject.get(key)
                require(value is Int || value is Long) { "缓存提醒标记无效" }
                val seq = (value as Number).toLong()
                require(seq >= 0) { "缓存提醒标记无效" }
                notified[key] = seq
            }
        }
        val recovered = LinkedHashMap<String, OpsEvent>()
        val recoveredArray = o.optJSONArray("recovered") ?: JSONArray()
        for (i in 0 until recoveredArray.length()) {
            val item = recoveredArray.get(i)
            require(item is JSONObject) { "缓存恢复事件类型无效" }
            val event = OpsProtocol.parseCachedEvent(item as JSONObject)
            require(event.phase == "recovered") { "缓存恢复阶段无效" }
            recovered[OpsPolicy.eventKey(event)] = event
        }
        val notice = o.optString("notice", "none")
        require(notice == "none" || notice == "open" || notice == "recovery") { "缓存提醒状态无效" }
        val initial = o.optBoolean("initialized", false)
        val cursor = o.optLong("cursor", 0L)
        require(cursor >= 0) { "缓存游标无效" }
        val lastNotice = o.optLong("lastNotice", 0L)
        require(lastNotice >= 0) { "缓存提醒时间无效" }
        val state = OpsEventState(
            initialized = initial,
            cursor = cursor,
            active = active,
            notified = notified,
            recovered = recovered,
            noticeState = notice,
            lastNoticeAt = lastNotice,
        )
        return account to OpsCacheData(summaryRaw, fetched, histories, state)
    }
}
