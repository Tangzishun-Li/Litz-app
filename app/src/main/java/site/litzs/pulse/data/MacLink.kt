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

private val TICKET_ID = Regex("[0-9a-f]{32}")

internal fun strictInt(value: Any?): Long? = when (value) {
    is Int -> value.toLong()
    is Long -> value
    else -> null
}

internal enum class MacTicketOutcome { PENDING, GONE, UNKNOWN }

/** State responses omit the displayed code; only the ticket extension can locate it. */
internal fun macTicketOutcome(issued: MacStatus, latest: MacStatus): MacTicketOutcome {
    val ticket = issued.ticketId
    val pendingIds = latest.pendingIds
    if (pendingIds != null && ticket != null) {
        return if (ticket in pendingIds) MacTicketOutcome.PENDING else MacTicketOutcome.GONE
    }
    if (pendingIds == null) {
        if (ticket != null) return MacTicketOutcome.UNKNOWN
        return when {
            latest.pending == 0 -> MacTicketOutcome.GONE
            latest.pending == 1 && latest.expiresAt == issued.expiresAt -> MacTicketOutcome.PENDING
            else -> MacTicketOutcome.UNKNOWN
        }
    }
    return if (latest.pending == 0) MacTicketOutcome.GONE else MacTicketOutcome.UNKNOWN
}

internal class MacStatusCheck(
    val outcome: MacTicketOutcome,
    val status: MacStatus,
)

/** Keep the displayed code only while the server still confirms its ticket. */
internal fun macCheckTicket(held: MacStatus, latest: MacStatus): MacStatusCheck {
    val outcome = macTicketOutcome(held, latest)
    if (outcome == MacTicketOutcome.GONE) return MacStatusCheck(outcome, latest)
    return MacStatusCheck(
        outcome,
        MacStatus(
            enabled = latest.enabled,
            expiresAt = held.expiresAt,
            code = held.code,
            grants = held.grants,
            devices = latest.devices,
            pending = latest.pending,
            legacy = latest.legacy,
            supported = latest.supported,
            unsupported = latest.unsupported,
            ticketId = held.ticketId,
            pendingIds = latest.pendingIds,
            bookRequests = latest.bookRequests,
            pairMusic = latest.pairMusic,
            issuedMusic = held.issuedMusic,
        ),
    )
}

internal enum class MacAction(val wire: String) {
    STATUS("status"), ISSUE("issue"), CANCEL("cancel"), REVOKE("revoke"), DEVICES("devices")
}

internal enum class MacGrant(val wire: String, val title: String) {
    MONITOR("monitor", "设备负载"),
    USAGE("usage", "AI 额度"),
    UNREAD("unread", "RSS 未读"),
    NETEASE("netease", "网易云读取"),
    DETAILS("details", "设备资源与趋势（需设备负载）"),
    FLOW("flow", "主机今日与累计流量（需设备负载）"),
    PROCESSES("processes", "按需读取进程占用（需设备负载）"),
    OPS("ops", "巡检与备份记录"),
    NAS("nas", "NAS 线路与容器");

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
        get() = when {
            legacy -> "旧绑定 · 保留原有只读范围"
            grants.isEmpty() -> "已配对 · 无数据读取权限"
            else -> grants.joinToString("、") { it.title }
        }
}

internal val MacGrant.requiresMonitor: Boolean
    get() = this == MacGrant.FLOW || this == MacGrant.DETAILS || this == MacGrant.PROCESSES

internal fun Set<MacGrant>.hasGrantDependencies() = MacGrant.MONITOR in this || none { it.requiresMonitor }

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
    val supported: Set<MacGrant> = MacGrant.entries.toSet() - MacGrant.FLOW,
    val unsupported: Set<String> = setOf("nodes"),
    val revoked: Boolean? = null,
    val revokedFor: String? = null,
    val ticketId: String? = null,
    val pendingIds: Set<String>? = null,
    val cancelled: Int? = null,
    val bookRequests: Boolean = false,
    // A status may suggest selections. Only a separate, matching issue receipt confirms a ticket.
    val pairDefaults: Set<MacGrant> = emptySet(),
    val pairMusic: Boolean = false,
    val issuedMusic: Boolean = false,
)
internal class MacLinkFailure(val hint: String) : Exception()

internal class MacLink(
    val edge: String,
    private val canRequestBooks: Boolean = true,
    private val send: suspend (String) -> String,
) {
    init { require(edge == ServiceRoutes.endpoint(edge)) }
    // The desktop client deliberately never guesses an unfamiliar proxy path.
    val canIssue = edge.toHttpUrl().encodedPath == "/pulse-edge"
    @Volatile private var musicOffer: Set<MacGrant>? = null

    suspend fun request(
        action: MacAction,
        grants: Set<MacGrant> = emptySet(),
        device: String? = null,
        replaceId: String? = null,
        ticketId: String? = null,
        booksOnly: Boolean = false,
        pairMusic: Boolean = false,
    ): MacStatus {
        require(!pairMusic || action == MacAction.ISSUE && !booksOnly && MacGrant.NETEASE in grants &&
            musicOffer?.containsAll(grants) == true)
        require(!booksOnly || canRequestBooks && action == MacAction.ISSUE && grants.isEmpty())
        require(action != MacAction.ISSUE || booksOnly || grants.isNotEmpty())
        require(action != MacAction.ISSUE || canIssue)
        require(replaceId == null || action == MacAction.ISSUE)
        require(ticketId == null || action == MacAction.CANCEL)
        require(replaceId == null || replaceId.matches(TICKET_ID))
        require(ticketId == null || ticketId.matches(TICKET_ID))
        val requested = grants.toSortedSet(compareBy { it.ordinal })
        require(action != MacAction.ISSUE || requested.hasGrantDependencies())
        require(action != MacAction.REVOKE ||
            (device != null && (device == "legacy" || device.matches(Regex("[0-9a-f]{16}")))))
        val body = JSONObject().put("v", 2).put("action", action.wire)
        if (action == MacAction.ISSUE) {
            body.put("grants", JSONArray(requested.map { it.wire }))
            if (booksOnly) body.put("booksOnly", true)
            if (pairMusic) body.put("pairMusic", true)
            if (replaceId != null) body.put("replaceId", replaceId)
        }
        if (action == MacAction.CANCEL && ticketId != null) body.put("ticketId", ticketId)
        if (action == MacAction.REVOKE) body.put("device", device)
        try {
            val raw = send(body.toString())
            require(raw.length <= 131_072)
            val reply = JSONObject(raw)
            if (strictInt(reply.opt("v")) != 2L) {
                throw MacLinkFailure(
                    "服务器不支持按设备选择授权，请先更新服务器；不会降级为全量授权。",
                )
            }
            return when (action) {
                MacAction.STATUS -> parseStatus(reply).also { status ->
                    musicOffer = if (status.pairMusic) status.supported.filterTo(mutableSetOf()) {
                        it.wire !in status.unsupported
                    } else null
                }
                MacAction.DEVICES -> {
                    val devices = parseDevices(reply)
                    MacStatus(devices.isNotEmpty(), 0, devices = devices)
                }
                MacAction.ISSUE -> {
                    // Issuance has a single grants array. Extra capabilities may be
                    // advertised, but a book-only receipt cannot grant extra categories.
                    if (booksOnly) {
                        if (reply.opt("booksOnly") != true || reply.opt("bookRequests") != true ||
                            reply.keys().asSequence().any { it.endsWith("Grants") }
                        ) throw MacLinkFailure("服务器未确认只申请书籍，未接受本次配对码。")
                    } else if (reply.has("booksOnly")) {
                        throw MacLinkFailure("配对码类型与选择不符，请刷新后重新核对。")
                    }
                    val confirmedMusic = optionalMusic(reply)
                    if (confirmedMusic != pairMusic || reply.keys().asSequence().any { it.endsWith("Grants") })
                        throw MacLinkFailure("服务器确认的权限与选择不符，未接受本次配对码。")
                    parseIssue(reply, requested, confirmedMusic)
                }
                MacAction.CANCEL -> parseCancel(reply)
                MacAction.REVOKE -> parseRevoke(reply, device!!)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: MacLinkFailure) {
            if (action == MacAction.STATUS) musicOffer = null
            throw e
        } catch (e: java.io.IOException) {
            throw e
        } catch (_: Exception) {
            if (action == MacAction.STATUS) musicOffer = null
            throw MacLinkFailure("服务器返回的授权结果不符合当前协议，未修改本机状态。")
        }
    }

    private fun statusFields(reply: JSONObject): Triple<Boolean, Long, Set<MacGrant>> {
        val enabled = reply.get("enabled") as? Boolean
            ?: throw MacLinkFailure("服务器返回的授权状态无效，未修改本机状态。")
        val expiry = strictInt(reply.opt("expiresAt"))
            ?: throw MacLinkFailure("服务器返回的授权期限无效，未修改本机状态。")
        val ends = expiry
        if (ends !in 0L..253402300799L) {
            throw MacLinkFailure("服务器返回的授权期限超出范围，未修改本机状态。")
        }
        val supported = combinedGrants(reply, "supported", "extraSupported")
        val unsupported = parseStrings(reply.optJSONArray("unsupported"))
        return Triple(enabled, ends, supported)
    }

    private fun optionalMusic(reply: JSONObject): Boolean {
        if (!reply.has("pairMusic")) return false
        return reply.opt("pairMusic") as? Boolean
            ?: throw MacLinkFailure("服务器返回的电脑音乐授权标记无效。")
    }

    private fun parseStatus(reply: JSONObject): MacStatus {
        val (enabled, ends, supported) = statusFields(reply)
        val devices = parseDevices(reply)
        val pendingLong = strictInt(reply.opt("pending"))
            ?: throw MacLinkFailure("服务器返回的待用授权数量无效，未修改本机状态。")
        if (pendingLong !in 0L..49L) {
            throw MacLinkFailure("服务器返回的待用授权数量无效，未修改本机状态。")
        }
        val pending = pendingLong.toInt()
        val pendingIds = parsePendingIds(reply, pending)
        val legacy = reply.opt("legacy") as? Boolean
            ?: throw MacLinkFailure("服务器返回的旧绑定标记无效，未修改本机状态。")
        val unsupported = parseStrings(reply.optJSONArray("unsupported"))
        if (devices.any { d -> d.grants.any { it !in supported } }) {
            throw MacLinkFailure("服务器返回的设备授权超出声明范围，未修改本机状态。")
        }
        val defaults = if (reply.has("pairDefaults")) parseGrantArray(reply.optJSONArray("pairDefaults"))
            else emptySet()
        val music = optionalMusic(reply)
        if (!defaults.hasGrantDependencies() || defaults.any { it !in supported || it.wire in unsupported } ||
            music && (MacGrant.NETEASE !in supported || MacGrant.NETEASE.wire in unsupported))
            throw MacLinkFailure("服务器建议的授权类别与可用范围不符，请刷新核对。")
        return MacStatus(enabled, ends, devices = devices, pending = pending, legacy = legacy,
            supported = supported, unsupported = unsupported, pendingIds = pendingIds,
            pairDefaults = defaults, pairMusic = music,
            bookRequests = canRequestBooks && reply.opt("bookRequests") == true)
    }

    private fun parseIssue(reply: JSONObject, requested: Set<MacGrant>, music: Boolean): MacStatus {
        val code = reply.get("code") as? String
            ?: throw MacLinkFailure("服务器未返回有效配对码。")
        if (!code.matches(Regex("[A-Z2-7]{20}"))) {
            throw MacLinkFailure("服务器返回的配对码格式无效。")
        }
        val expiry = strictInt(reply.opt("expiresAt"))
            ?: throw MacLinkFailure("服务器返回的配对码期限无效。")
        val ends = expiry
        val now = System.currentTimeMillis() / 1000L
        if (ends !in (now + 1)..253402300799L) {
            throw MacLinkFailure("服务器返回的配对码期限无效。")
        }
        val returned = parseGrantArray(reply.optJSONArray("grants"))
        if (returned != requested) {
            throw MacLinkFailure("服务器返回的授权类别与选择不一致，未生成配对码。")
        }
        val supported = combinedGrants(reply, "supported", "extraSupported")
        val unsupported = parseStrings(reply.optJSONArray("unsupported"))
        if (!returned.all { it in supported && it.wire !in unsupported }) {
            throw MacLinkFailure("服务器返回的授权类别不受支持。")
        }
        val ticketId = parseIssueTicketId(reply)
        return MacStatus(false, ends, code, returned, pending = 1,
            supported = supported, unsupported = unsupported, ticketId = ticketId,
            issuedMusic = music,
            bookRequests = canRequestBooks && reply.opt("bookRequests") == true)
    }

    private fun parseCancel(reply: JSONObject): MacStatus {
        if (strictInt(reply.opt("v")) != 2L || !reply.has("cancelled")) {
            throw MacLinkFailure("服务器未确认作废配对码。")
        }
        val count = strictInt(reply.opt("cancelled"))
            ?: throw MacLinkFailure("服务器未确认作废配对码数量。")
        if (count !in 0L..48L) {
            throw MacLinkFailure("服务器未确认作废配对码。")
        }
        return MacStatus(false, 0, cancelled = count.toInt())
    }

    private fun parseIssueTicketId(reply: JSONObject): String? {
        if (!reply.has("ticketId")) return null
        val value = reply.opt("ticketId") as? String
            ?: throw MacLinkFailure("服务器返回的配对票据编号无效。")
        if (!value.matches(TICKET_ID)) {
            throw MacLinkFailure("服务器返回的配对票据编号无效。")
        }
        return value
    }

    private fun parsePendingIds(reply: JSONObject, pending: Int): Set<String>? {
        if (!reply.has("pendingIds")) return null
        val array = reply.optJSONArray("pendingIds")
            ?: throw MacLinkFailure("服务器返回的待用票据列表无效，未修改本机状态。")
        if (array.length() > 32 || array.length() > pending) {
            throw MacLinkFailure("服务器返回的待用票据列表无效，未修改本机状态。")
        }
        val result = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val value = array.opt(i) as? String
                ?: throw MacLinkFailure("服务器返回的待用票据编号无效。")
            if (!value.matches(TICKET_ID) || !result.add(value)) {
                throw MacLinkFailure("服务器返回的待用票据编号无效。")
            }
        }
        return result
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
            val grants = combinedGrants(row, "grants", "extraGrants")
            if (MacGrant.FLOW in grants && (legacy || MacGrant.MONITOR !in grants)) {
                throw MacLinkFailure("服务器返回的主机流量授权不完整。")
            }
            result += MacDevice(name, grants, legacy)
        }
        return result
    }

    private fun combinedGrants(obj: JSONObject, base: String, extra: String): Set<MacGrant> {
        val grants = parseGrantArray(obj.optJSONArray(base))
        val extensions = if (obj.has(extra)) parseGrantArray(obj.optJSONArray(extra)) else emptySet()
        if (extensions.any { it in grants }) throw MacLinkFailure("服务器返回了重复的授权类别。")
        val key = if (base == "supported") "sampleSupported" else "sampleGrants"
        val samples = if (obj.has(key)) parseGrantArray(obj.optJSONArray(key)) else emptySet()
        if (MacGrant.FLOW in grants || MacGrant.FLOW in extensions || samples.any { it != MacGrant.FLOW }) {
            throw MacLinkFailure("服务器返回的主机流量授权类别无效。")
        }
        return grants + extensions + samples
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
        fun from(settings: SettingsState, bookAccess: DesktopBookAccess? = null): MacLink? {
            val routes = ServiceProfile.routes
            val binding = ServiceProfile.bindingRevision.value
            if (!settings.servicesReady || !Seoul.supports(settings.pairing)) return null
            return MacLink(routes.edge, canRequestBooks = bookAccess != null) { json ->
                withContext(Dispatchers.IO) {
                    fun checkOwner() = check(ServiceProfile.routes == routes && ServiceProfile.bindingRevision.value == binding)
                    checkOwner()
                    val checkBooks = if (JSONObject(json).opt("booksOnly") == true)
                        requireNotNull(bookAccess) else null
                    checkBooks?.checkOwner()
                    val signed = PhoneIdentity.request(routes.edge, "/desktop/link", json.toByteArray())
                    checkOwner()
                    checkBooks?.checkOwner()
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
                    checkOwner()
                    checkBooks?.checkOwner()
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
                404, 405, 501 -> throw MacLinkFailure("此服务器尚不支持电脑配对，请先更新服务器。")
                409 -> throw MacLinkFailure(
                    "当前待用配对码已失效、已使用或被替换；未修改其他待用码，请刷新授权状态核对。",
                )
                429 -> throw MacLinkFailure("操作过于频繁，请稍等再试。")
                else -> throw MacLinkFailure("未收到配对状态，请稍后重新查询。")
            }
            val source = checkNotNull(it.body?.source())
            require(!source.request(131_073))
            source.readUtf8()
        }
    }
}
