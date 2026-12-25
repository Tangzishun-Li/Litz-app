package site.litzs.pulse.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal enum class MacAction(val wire: String) {
    STATUS("status"), ISSUE("issue"), CANCEL("cancel"), REVOKE("revoke"), DEVICES("devices")
}

internal enum class MacGrant(val wire: String, val title: String) {
    MONITOR("monitor", "设备负载"),
    USAGE("usage", "AI 额度"),
    UNREAD("unread", "RSS 未读"),
    NETEASE("netease", "网易云读取");

    companion object {
        fun parse(value: String): MacGrant? = entries.firstOrNull { it.wire == value }
    }
}

internal class MacDevice(
    val device: String,
    val grants: Set<MacGrant>,
    val legacy: Boolean,
) {
    val label: String
        get() = if (legacy) "旧绑定 · 保留原有只读范围" else grants.joinToString("、") { it.title }
}

// Deliberately no generated toString or serializable/saved state. The desktop gets
// its own credential directly from the server, never a copy of the phone's key.
internal class MacStatus(
    val enabled: Boolean,
    val expiresAt: Long,
    val code: String? = null,
    val grants: Set<MacGrant> = emptySet(),
    val devices: List<MacDevice> = emptyList(),
    val pending: Int = 0,
    val legacy: Boolean = false,
    val supported: Set<MacGrant> = MacGrant.entries.toSet(),
    val unsupported: Set<String> = setOf("nodes"),
    val revoked: Boolean? = null,
    val revokedFor: String? = null,
)
internal class MacLinkFailure(val hint: String) : Exception()

internal class MacLink(
    val edge: String,
    private val send: suspend (String) -> String,
) {
    init { require(edge == ServiceRoutes.endpoint(edge)) }
    // The desktop client deliberately never guesses an unfamiliar proxy path.
    val canIssue = edge.toHttpUrl().encodedPath == "/pulse-edge"

    suspend fun request(
        action: MacAction,
        grants: Set<MacGrant> = emptySet(),
        device: String? = null,
    ): MacStatus {
        require(action != MacAction.ISSUE || canIssue)
        val requested = grants.toSortedSet(compareBy { it.ordinal })
        require(action != MacAction.ISSUE || requested.all { it in MacGrant.entries })
        require(action != MacAction.REVOKE ||
            (device != null && (device == "legacy" || device.matches(Regex("[0-9a-f]{16}")))))
        val body = JSONObject().put("v", 2).put("action", action.wire)
        if (action == MacAction.ISSUE) {
            body.put("grants", JSONArray(requested.map { it.wire }))
        }
        if (action == MacAction.REVOKE) body.put("device", device)
        try {
            val raw = send(body.toString())
            require(raw.length <= 131_072)
            val reply = JSONObject(raw)
            if (reply.optInt("v", 0) != 2) {
                throw MacLinkFailure(
                    "服务器不支持按设备选择授权，请先更新服务器；不会降级为全量授权。",
                )
            }
            return when (action) {
                MacAction.STATUS -> parseStatus(reply)
                MacAction.DEVICES -> {
                    val devices = parseDevices(reply)
                    MacStatus(devices.isNotEmpty(), 0, devices = devices)
                }
                MacAction.ISSUE -> parseIssue(reply, requested)
                MacAction.CANCEL -> parseCancel(reply)
                MacAction.REVOKE -> parseRevoke(reply, device!!)
            }
        } catch (e: MacLinkFailure) {
            throw e
        } catch (e: java.io.IOException) {
            throw e
        } catch (_: Exception) {
            throw MacLinkFailure("服务器返回的授权结果不符合当前协议，未修改本机状态。")
        }
    }

    private fun statusFields(reply: JSONObject): Triple<Boolean, Long, Set<MacGrant>> {
        val enabled = reply.get("enabled") as? Boolean
            ?: throw MacLinkFailure("服务器返回的授权状态无效，未修改本机状态。")
        val expiry = reply.get("expiresAt") as? Number
            ?: throw MacLinkFailure("服务器返回的授权期限无效，未修改本机状态。")
        val ends = expiry.toLong()
        if (ends !in 0L..253402300799L) {
            throw MacLinkFailure("服务器返回的授权期限超出范围，未修改本机状态。")
        }
        val supported = parseGrantArray(reply.optJSONArray("supported"))
        val unsupported = parseStrings(reply.optJSONArray("unsupported"))
        return Triple(enabled, ends, supported)
    }

    private fun parseStatus(reply: JSONObject): MacStatus {
        val (enabled, ends, supported) = statusFields(reply)
        val devices = parseDevices(reply)
        val pendingValue = reply.opt("pending")
        val pending = (pendingValue as? Number)?.toInt()
            ?: throw MacLinkFailure("服务器返回的待用授权数量无效，未修改本机状态。")
        if (pending !in 0..16) throw MacLinkFailure("服务器返回的待用授权数量无效，未修改本机状态。")
        val legacy = reply.opt("legacy") as? Boolean
            ?: throw MacLinkFailure("服务器返回的旧绑定标记无效，未修改本机状态。")
        val unsupported = parseStrings(reply.optJSONArray("unsupported"))
        if (devices.any { d -> d.grants.any { it !in supported } }) {
            throw MacLinkFailure("服务器返回的设备授权超出声明范围，未修改本机状态。")
        }
        return MacStatus(enabled, ends, devices = devices, pending = pending, legacy = legacy,
            supported = supported, unsupported = unsupported)
    }

    private fun parseIssue(reply: JSONObject, requested: Set<MacGrant>): MacStatus {
        val code = reply.get("code") as? String
            ?: throw MacLinkFailure("服务器未返回有效配对码。")
        if (!code.matches(Regex("[A-Z2-7]{20}"))) {
            throw MacLinkFailure("服务器返回的配对码格式无效。")
        }
        val expiry = reply.get("expiresAt") as? Number
            ?: throw MacLinkFailure("服务器返回的配对码期限无效。")
        val ends = expiry.toLong()
        val now = System.currentTimeMillis() / 1000L
        if (ends !in (now + 1)..253402300799L) {
            throw MacLinkFailure("服务器返回的配对码期限无效。")
        }
        val returned = parseGrantArray(reply.optJSONArray("grants"))
        if (returned != requested) {
            throw MacLinkFailure("服务器返回的授权类别与选择不一致，未生成配对码。")
        }
        val supported = parseGrantArray(reply.optJSONArray("supported"))
        val unsupported = parseStrings(reply.optJSONArray("unsupported"))
        if (!returned.all { it in supported }) {
            throw MacLinkFailure("服务器返回的授权类别不受支持。")
        }
        return MacStatus(false, ends, code, returned, pending = 1,
            supported = supported, unsupported = unsupported)
    }

    private fun parseCancel(reply: JSONObject): MacStatus {
        if (reply.opt("v") !is Number || (reply.get("v") as Number).toInt() != 2 || !reply.has("cancelled")) {
            throw MacLinkFailure("服务器未确认作废配对码。")
        }
        if (reply.get("cancelled") !is Boolean) {
            throw MacLinkFailure("服务器未确认作废配对码。")
        }
        return MacStatus(false, 0)
    }

    private fun parseRevoke(reply: JSONObject, device: String): MacStatus {
        if (reply.optString("device") != device) {
            throw MacLinkFailure("服务器确认的撤销设备与本机请求不一致。")
        }
        val revoked = reply.get("revoked") as? Boolean
            ?: throw MacLinkFailure("服务器未确认撤销结果。")
        return MacStatus(false, 0, revoked = revoked, revokedFor = device)
    }

    private fun parseDevices(reply: JSONObject): List<MacDevice> {
        val array = reply.optJSONArray("devices")
            ?: throw MacLinkFailure("服务器未返回设备授权列表。")
        if (array.length() > 32) throw MacLinkFailure("服务器返回的设备授权列表过长。")
        val result = ArrayList<MacDevice>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i)
                ?: throw MacLinkFailure("服务器返回的设备授权条目无效。")
            val name = row.opt("device") as? String
                ?: throw MacLinkFailure("服务器返回的设备编号无效。")
            val legacy = row.opt("legacy") as? Boolean
                ?: throw MacLinkFailure("服务器返回的设备旧绑定标记无效。")
            if (!(name == "legacy" && legacy) && !name.matches(Regex("[0-9a-f]{16}"))) {
                throw MacLinkFailure("服务器返回的设备编号格式无效。")
            }
            if (!seen.add(name)) throw MacLinkFailure("服务器返回了重复的设备编号。")
            val grants = parseGrantArray(row.optJSONArray("grants"))
            result += MacDevice(name, grants, legacy)
        }
        return result
    }

    private fun parseGrantArray(array: JSONArray?): Set<MacGrant> {
        if (array == null) throw MacLinkFailure("服务器未返回授权类别列表。")
        val result = LinkedHashSet<MacGrant>()
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val wire = array.opt(i) as? String
                ?: throw MacLinkFailure("服务器返回的授权类别格式无效。")
            if (!seen.add(wire)) throw MacLinkFailure("服务器返回了重复的授权类别。")
            val grant = MacGrant.parse(wire)
                ?: throw MacLinkFailure("服务器返回了未知或未支持的授权类别。")
            result += grant
        }
        return result
    }

    private fun parseStrings(array: JSONArray?): Set<String> {
        if (array == null) throw MacLinkFailure("服务器未返回能力清单。")
        val result = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val value = array.opt(i) as? String
                ?: throw MacLinkFailure("服务器返回的能力清单格式无效。")
            result += value
        }
        return result
    }

    companion object {
        fun from(settings: SettingsState): MacLink? {
            val routes = ServiceProfile.routes
            if (!settings.servicesReady || !Seoul.supports(settings.pairing)) return null
            return MacLink(routes.edge) { json ->
                withContext(Dispatchers.IO) {
                    check(ServiceProfile.routes == routes)
                    val signed = PhoneIdentity.request(routes.edge, "/desktop/link", json.toByteArray())
                    val response = suspendCancellableCoroutine<String> { wait ->
                        val call = Seoul.desktopCall(signed)
                        wait.invokeOnCancellation { call.cancel() }
                        call.enqueue(object : Callback {
                            override fun onFailure(call: Call, e: java.io.IOException) {
                                wait.resumeWith(Result.failure(e))
                            }

                            override fun onResponse(call: Call, response: Response) {
                                wait.resumeWith(runCatching { parse(response) })
                            }
                        })
                    }
                    check(ServiceProfile.routes == routes)
                    response
                }
            }
        }

        private fun parse(response: Response): String = response.use {
            when (it.code) {
                200 -> Unit
                400 -> throw MacLinkFailure(
                    "服务器拒绝或尚未支持按设备选择授权，请先更新服务器并核对所选类别；不会降级为全量授权。",
                )
                401, 403 -> throw MacLinkFailure("手机授权未通过。请检查连接设置和手机时间。")
                404, 405, 501 -> throw MacLinkFailure("此服务器尚不支持连接 Mac，请先更新服务器。")
                429 -> throw MacLinkFailure("操作过于频繁，请稍等再试。")
                else -> throw MacLinkFailure("未收到配对状态，请稍后重新查询。")
            }
            val source = checkNotNull(it.body?.source())
            require(!source.request(131_073))
            source.readUtf8()
        }
    }
}
