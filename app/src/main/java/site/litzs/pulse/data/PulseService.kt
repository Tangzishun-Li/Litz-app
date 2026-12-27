package site.litzs.pulse.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import site.litzs.pulse.widget.SourceSchedule

data class Pairing(
    val url: String,
    val token: String,
    val rustdesk: String,
    val rustdeskServer: String = "",
    val rustdeskKey: String = "",
) {
    fun encoded(): String =
        JSONObject()
            .put("url", url)
            .put("token", token)
            .put("rustdesk", rustdesk)
            .put("rustdesk_server", rustdeskServer)
            .put("rustdesk_key", rustdeskKey)
            .toString()

    companion object {
        fun fromFields(
            address: String,
            enteredToken: String,
            device: String,
            server: String,
            publicKey: String,
            previous: Pairing? = null,
        ): Pairing {
            val url = runCatching { address.trim().toHttpUrl() }.getOrNull()
            require(
                url != null &&
                    url.isHttps &&
                    url.username.isEmpty() &&
                    url.password.isEmpty() &&
                    url.query == null &&
                    url.fragment == null
            ) {
                "请输入完整的 HTTPS 监控服务地址"
            }
            val old = previous?.url?.toHttpUrl()
            val same =
                old != null &&
                    old.scheme == url.scheme &&
                    old.host == url.host &&
                    old.port == url.port
            val token = enteredToken.trim().ifEmpty { if (same) previous?.token.orEmpty() else "" }
            require(token.isNotBlank() && token.length <= 512 && token.all { it.code in 33..126 }) {
                "请输入这个监控服务的访问令牌"
            }
            val (id, host, key) = desktopFields(device, server, publicKey)
            return Pairing(url.toString().trimEnd('/'), token, id, host, key)
        }

        internal fun desktopFields(device: String, server: String, publicKey: String): Triple<String,String,String> {
            val id = device.trim().replace(" ", "")
            require(id.isEmpty() || id.matches(Regex("[0-9]{6,16}"))) { "RustDesk ID 应为 6–16 位数字" }
            val host = server.trim()
            val key = publicKey.trim()
            require(host.isEmpty() == key.isEmpty()) { "自定义 RustDesk 服务器和公钥需一起填写" }
            if (host.isNotEmpty()) {
                require(
                    host.matches(Regex("[A-Za-z0-9.-]+(:[0-9]{1,5})?")) &&
                        (':' !in host || host.substringAfter(':').toInt() in 1..65535)
                ) {
                    "RustDesk 服务器格式无效"
                }
                require(
                    runCatching { java.util.Base64.getDecoder().decode(key).size }.getOrNull() == 32
                ) {
                    "RustDesk 公钥格式无效"
                }
            }
            return Triple(id,host,key)
        }

        fun parse(raw: String): Pairing {
            val j = JSONObject(raw)
            return fromFields(
                j.getString("url"),
                j.getString("token"),
                j.optString("rustdesk"),
                j.optString("rustdesk_server"),
                j.optString("rustdesk_key"),
            )
        }
    }
}

data class PcMetrics(
    val id: String,
    val at: Long,
    val cpu: Double,
    val used: Long,
    val total: Long,
) {
    val memoryPercent: Int
        get() = kotlin.math.round(100.0 * used / total).toInt()

    companion object {
        fun parse(j: JSONObject): PcMetrics? {
            val id = j.optString("id")
            val at = j.optLong("measured_at")
            val cpu = j.optDouble("cpu")
            val used = j.optLong("used_bytes", -1)
            val total = j.optLong("total_bytes")
            if (
                !id.matches(Regex("[0-9]{6,16}")) ||
                    at <= 0 ||
                    cpu !in 0.0..100.0 ||
                    total <= 0 ||
                    used !in 0..total
            )
                return null
            return PcMetrics(id, at, cpu, used, total)
        }
    }
}

/** Byte counters from one host, unrelated to subscription / owned-node usage. */
data class HostTraffic(
    val rxBytes: Long?,
    val txBytes: Long?,
    val since: Long?,
    val rxToday: Long?,
    val txToday: Long?,
) {
    fun current(seen: Long, now: Long): Boolean =
        since != null && since in 1 until seen && seen <= now &&
            (since + 28800L) / 86400L == (now + 28800L) / 86400L

    companion object {
        fun parse(obj: JSONObject): HostTraffic {
            fun count(name: String): Long? = when (val value = obj.opt(name)) {
                is Int -> value.toLong().takeIf { it >= 0 }
                is Long -> value.takeIf { it >= 0 }
                else -> null
            }
            val rx = count("rxBytes")
            val tx = count("txBytes")
            return HostTraffic(
                rx, tx, count("since")?.takeIf { it in 1L..253402300799L },
                count("rxToday")?.takeIf { rx != null && it <= rx },
                count("txToday")?.takeIf { tx != null && it <= tx },
            )
        }
    }
}

data class NodeSample(
    val seen: Long,
    val cpu: Double,
    val cores: Int,
    val memory: Double,
    val memoryGb: Double,
    val disk: Double,
    val diskGb: Double,
    val rx: Double,
    val tx: Double,
    val uptime: Long,
    val history: List<Float>,
    val online: Boolean? = null,
    val status: String? = null,
    val cpuKnown: Boolean = true,
    val memoryKnown: Boolean = true,
    val diskKnown: Boolean = true,
    val coresKnown: Boolean = true,
    val memoryGbKnown: Boolean = true,
    val diskGbKnown: Boolean = true,
    val rxKnown: Boolean = true,
    val txKnown: Boolean = true,
    val uptimeKnown: Boolean = true,
    val traffic: HostTraffic? = null,
) {
    val hasObservation: Boolean
        get() = seen > 0L || online != null || status != null ||
            cpuKnown || memoryKnown || diskKnown || coresKnown || memoryGbKnown ||
            diskGbKnown || rxKnown || txKnown || uptimeKnown

    companion object {
        private fun number(j: JSONObject, vararg keys: String): Double? =
            keys.firstNotNullOfOrNull { key ->
                (j.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
            }

        private fun whole(j: JSONObject, vararg keys: String): Long? =
            keys.firstNotNullOfOrNull { key ->
                val value = j.opt(key) as? Number ?: return@firstNotNullOfOrNull null
                value.toLong().takeIf { it >= 0L && value.toDouble() == it.toDouble() }
            }

        fun parse(j: JSONObject): NodeSample {
            // Linux inspection load is a five-minute factor, never a CPU percentage.
            val cpu = number(j, "cpu", "cpu_percent", "cpuPercent")?.takeIf { it <= 100.0 }
            val memory = number(j, "memory", "memory_percent", "memoryPercent")?.takeIf { it <= 100.0 }
            val disk = number(j, "disk", "disk_percent", "diskPercent")?.takeIf { it <= 100.0 }
            val cores = whole(j, "cores", "cpu_count", "cpuCount")?.takeIf { it <= 100000L }
            val memoryGb = number(j, "memory_gb", "memoryGb")?.takeIf { it <= 1e7 }
            val diskGb = number(j, "disk_gb", "diskGb")?.takeIf { it <= 1e10 }
            val rx = number(j, "rx", "rx_kibps", "rxKiBps")?.takeIf { it <= 1e12 }
            val tx = number(j, "tx", "tx_kibps", "txKiBps")?.takeIf { it <= 1e12 }
            val uptime = whole(j, "uptime", "uptime_seconds", "uptimeSeconds")?.takeIf { it <= 1_000_000_000_000L }
            val seen = whole(
                j, "seen", "measured_at", "measuredAt", "collected_at", "collectedAt"
            )?.takeIf { it in 1..253402300799L } ?: 0L
            val h = j.optJSONArray("history")
            val history = sortedMapOf<Long, Float>()
            if (h != null) {
                for (i in (h.length() - 72).coerceAtLeast(0) until h.length()) {
                    val point = h.optJSONArray(i) ?: continue
                    if (point.length() != 2) continue
                    val stamp = point.opt(0)
                    if (stamp !is Int && stamp !is Long) continue
                    val at = (stamp as Number).toLong()
                    val pct = (point.opt(1) as? Number)?.toDouble() ?: continue
                    if (at > 0 && at in (seen - 900)..seen && pct in 0.0..100.0) history[at] = pct.toFloat()
                }
            }
            val online = j.opt("online") as? Boolean
            val status =
                j.optString("status", "").trim().lowercase()
                    .takeIf { it in setOf("valid", "stale", "missing", "offline") }
            return NodeSample(
                seen = seen,
                cpu = cpu ?: 0.0,
                cores = cores?.toInt() ?: 0,
                memory = memory ?: 0.0,
                memoryGb = memoryGb ?: 0.0,
                disk = disk ?: 0.0,
                diskGb = diskGb ?: 0.0,
                rx = rx ?: 0.0,
                tx = tx ?: 0.0,
                uptime = uptime ?: 0L,
                history = history.values.toList(),
                traffic = j.optJSONObject("traffic")?.takeIf { seen > 0L }?.let { HostTraffic.parse(it) },
                online = online,
                status = status,
                cpuKnown = cpu != null,
                memoryKnown = memory != null,
                diskKnown = disk != null,
                coresKnown = cores != null,
                memoryGbKnown = memoryGb != null,
                diskGbKnown = diskGb != null,
                rxKnown = rx != null,
                txKnown = tx != null,
                uptimeKnown = uptime != null,
            )
        }
    }
}

data class DesktopRoute(
    val id: String,
    val server: String,
    val key: String,
    val online: Boolean?,
    val checked: Long,
    val lastOnline: Long,
) {
    fun statusAt(now: Long): Boolean? = online.takeIf { checked > 0 && now - checked in 0..35 }

    companion object {
        fun parse(json: JSONObject): DesktopRoute? {
            val id = json.optString("id")
            val server = json.optString("server")
            val key = json.optString("key")
            if (
                !id.matches(Regex("[0-9]{6,16}")) ||
                    !server.matches(Regex("[A-Za-z0-9.-]+(:[0-9]{1,5})?")) ||
                    runCatching { java.util.Base64.getDecoder().decode(key).size }.getOrNull() != 32
            )
                return null
            return DesktopRoute(
                id,
                server,
                key,
                json.opt("online") as? Boolean,
                json.optLong("checked"),
                json.optLong("last_online"),
            )
        }
    }
}

data class Fleet(
    val now: Long,
    val nodes: Map<String, NodeSample?>,
    val desktop: DesktopRoute? = null,
    val pcMetrics: PcMetrics? = null,
    val linked: Map<String, LinkedNode> = emptyMap(),
    val hubMissing: Boolean = false,
    val localMissing: Boolean = false,
    // Attached by SettingsRepository only. Never accept a remote clock receipt.
    val receivedElapsed: Long = 0L,
    val cached: Boolean = false,
) {
    val partial: Boolean
        get() = hubMissing || localMissing

    fun live(node: NodeSample?, elapsedSeconds: Long = 0L) =
        sampleFreshness(node, elapsedSeconds) == Freshness.Valid

    companion object {
        fun parse(raw: String): Fleet = fromJson(JSONObject(raw))

        internal fun fromJson(j: JSONObject): Fleet {
            val nodes = j.optJSONObject("nodes") ?: JSONObject()
            val now = j.optLong("now", 0L).takeIf { it > 0L } ?: 0L
            val linked =
                runCatching { parseLinks(j.optJSONObject("linked")) }.getOrDefault(emptyMap())
            return Fleet(
                now,
                (listOf("pc", "windows", "linux", "seoul") +
                        linked.keys)
                    .associateWith { id ->
                        nodes.optJSONObject(id)?.let { obj ->
                            runCatching { NodeSample.parse(obj) }.getOrNull()
                        }
                    },
                j.optJSONObject("desktop")?.let { runCatching { DesktopRoute.parse(it) }.getOrNull() },
                j.optJSONObject("pc_metrics")?.let { runCatching { PcMetrics.parse(it) }.getOrNull() },
                linked,
                j.optBoolean("hub_missing", false),
                j.optBoolean("local_missing", false),
            )
        }
    }
}

data class Feed(
    val id: Long,
    val title: String,
    val checked: String,
    val errors: Int,
    val disabled: Boolean,
    val categoryId: Long = 0,
    val unread: Int? = null,
    val entries: Int? = null,
    val kind: String = "rss",
    val period: Int = 3600,
    val failureCode: String = "",
    val newest: Long? = null,
)

data class FeedCategory(val id: Long, val title: String, val canRename: Boolean = false)

data class FeedReport(
    val at: Long,
    val target: String,
    val updated: Int?,
    val added: Int,
    val failed: Int,
    val error: Boolean,
    val duplicate: Boolean = false,
    val changed: Boolean = false,
    val failureCode: String = "",
)

data class FeedIndex(
    val feeds: List<Feed>,
    val categories: List<FeedCategory>,
    val busy: Boolean,
    val report: FeedReport?,
    val layers: List<ServiceLayer> = emptyList(),
    val pipeline: Pipeline? = null,
    val feedUnavailable: Boolean = false,
    val capabilities: Set<String>? = null,
    val account: String? = null,
    val problems: Set<String> = emptySet(),
    val syncedAt: Long = 0,
    val cached: Boolean = false,
    val session: Long? = null,
    val route: String? = null,
) {
    internal fun readableBy(c: android.content.Context): Boolean =
        Part.READ_YOU.enabled(c) && supports("inbox") && !feedUnavailable &&
            route == SourceSchedule.scope() && !route.isNullOrEmpty() && account == SourceSchedule.account(c)

    internal fun belongsTo(c: android.content.Context): Boolean =
        Part.RSS.enabled(c) && (session == null || session == RssRequests.generation.value) &&
            (route == null || route == SourceSchedule.scope()) &&
            ((feedUnavailable && account == null && feeds.isEmpty()) || account == SourceSchedule.account(c))

    // A previously scoped route must not lend its authorizations to a legacy response.
    internal fun forKnownAccount(previous: String?): FeedIndex {
        if (previous == null || account != null || feedUnavailable) return this
        return FeedIndex(emptyList(), emptyList(), false, null,
            layers = listOf(ServiceLayer("freshrss", false, "account", 0, "")),
            feedUnavailable = true, capabilities = emptySet(), problems = setOf("account"))
    }

    // Never infer new write or article permissions from an older server.
    fun supports(feature: String) = when (feature) {
        "preview", "renameCategory", "inbox", "articleFlags" ->
            account != null && capabilities?.contains(feature) == true
        else -> capabilities?.contains(feature) ?: (feature in setOf(
            "refresh", "single", "group", "retry", "rename", "move", "pause", "youtube", "bili"))
    }
}

data class FeedAction(
    val path: String, val label: String, val title: String = "",
    val selected: List<Long> = emptyList(),
)

class PulseServiceError(
    message: String,
    val transient: Boolean = false,
    val fleetDenied: Boolean = false,
) : IOException(message)

internal fun connectionMessage(e: Exception): String =
    when (e) {
        is PulseServiceError,
        is IllegalArgumentException -> e.localizedMessage ?: "连接失败"
        is java.net.UnknownHostException -> "无法解析服务地址，请检查网络"
        is java.net.SocketTimeoutException -> "服务响应超时"
        is java.net.ConnectException -> "暂时连不上监控服务"
        is javax.net.ssl.SSLException -> "无法建立安全连接，请检查服务地址与证书"
        is IOException -> "连接已中断，请稍后重试"
        else -> "服务响应格式异常"
    }

object PulseService {
    private val http =
        OkHttpClient.Builder()
            .callTimeout(7, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()

    private val actionHttp =
        http
            .newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .retryOnConnectionFailure(false)
            .build()

    private suspend fun call(profile: Pairing, path: String, post: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val signed = if (!ServiceProfile.routes.ready && path == "/nodes" && !post) {
                PhoneIdentity.legacyNodes(profile)
            } else {
                require(profile.url == PhoneIdentity.HUB)
                PhoneIdentity.request(profile.url, path, if (post) byteArrayOf() else null)
            }
            val client = if (post) actionHttp else http
            client.newCall(signed).execute().use {
                if (!it.isSuccessful) {
                    val code =
                        runCatching { JSONObject(it.body?.string().orEmpty()).optString("code") }
                            .getOrNull()
                    throw PulseServiceError(
                        when (code) {
                            "pc_unreachable",
                            "pc_timeout" -> "电脑未在时限内返回采样"
                            "invalid_metrics" -> "电脑未返回可用的 CPU 或内存计数器"
                            "monitor_unconfigured",
                            "target_mismatch" -> "服务器采样通道尚未绑定这个设备 ID"
                            "worker_unavailable" -> "服务器采样服务暂未响应"
                            else ->
                                when (it.code) {
                                    401,
                                    403 -> "请求未通过验证，请检查系统时间或在连接设置中重新绑定"
                                    409 -> "已有抓取请求正在提交"
                                    502 -> "上游服务暂时无法响应"
                                    else -> "服务返回 HTTP ${it.code}"
                                }
                        },
                        transient = it.code in 500..599 || it.code == 408 || it.code == 429,
                        fleetDenied = path == "/nodes" && (it.code == 401 || it.code == 403),
                    )
                }
                it.body?.string().orEmpty()
            }
        }

    suspend fun requestSample(profile: Pairing, id: String): String {
        require(id.matches(Regex("[0-9]{6,16}"))) { "尚未取得已绑定的电脑 ID" }
        val job = JSONObject(call(profile, "/pc/refresh/$id", post = true)).getString("id")
        require(job.matches(Regex("[a-f0-9]{32}"))) { "采样服务返回无效请求编号" }
        return job
    }

    suspend fun sampleStatus(profile: Pairing, job: String): String =
        JSONObject(call(profile, "/pc/requests/$job")).getString("status")

    suspend fun nodes(profile: Pairing, allowPartial: Boolean = true): String =
        nodes(profile, ServiceProfile.routes, allowPartial)

    internal suspend fun nodes(profile: Pairing, routes: ServiceRoutes, allowPartial: Boolean = true): String {
        check(routes == ServiceProfile.routes)
        if (!Seoul.supports(profile)) return call(profile, "/nodes")
        return nodesFrom(
            allowPartial = allowPartial,
            fetchLocal = { Seoul.readNode(profile, routes) },
            fetchNodes = { call(profile, "/nodes") },
        )
    }

    /**
     * Partial snapshots must never invent a server clock from the phone wall
     * clock. The local node response's HTTP Date is the only server-time
     * anchor; without it `now` is explicitly unknown (0). The sample's own
     * `seen` value is never copied into `now`.
     */
    internal suspend fun nodesFrom(
        allowPartial: Boolean,
        fetchLocal: suspend () -> NodeRead?,
        fetchNodes: suspend () -> String,
    ): String = coroutineScope {
        val local =
            async(Dispatchers.IO) {
                try {
                    val read = fetchLocal() ?: return@async null
                    val sample = JSONObject(read.raw)
                    require(NodeSample.parse(sample).hasObservation)
                    read.serverNow?.takeIf { it > 0L } to sample
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PulseServiceError) {
                    if (e.fleetDenied) throw e
                    null
                } catch (_: Exception) {
                    null
                }
            }
        val result =
            try {
                JSONObject(fetchNodes())
            } catch (e: IOException) {
                val localRead = local.await()
                if (!allowPartial || (e is PulseServiceError && !e.transient) || localRead == null) throw e
                JSONObject()
                    .put("now", localRead?.first ?: 0L)
                    .put("nodes", JSONObject())
                    .put("hub_missing", true)
            }
        val localSample = local.await()?.second
        if (localSample == null) {
            result.put("local_missing", true)
            // Seoul/local source is unavailable; its linked map must not be
            // inferred from the main service response.
            result.remove("linked")
            val linkedId = Regex("n[a-f0-9]{16}")
            result.optJSONObject("nodes")?.let { nodes ->
                for (key in nodes.keys().asSequence().toList()) {
                    if (key.matches(linkedId)) nodes.remove(key)
                }
            }
        }
        localSample?.let { seoul ->
            val nodes = result.getJSONObject("nodes")
            (seoul.remove("labels") as? JSONObject)?.let { result.put("labels", it) }
            val linked = seoul.remove("linked") as? JSONObject
            if (linked == null) {
                // Missing/malformed linked is unknown, not an explicit empty
                // unbind. Merge preserves the last confirmed local mapping.
                result.remove("linked")
                val linkedId = Regex("n[a-f0-9]{16}")
                for (key in nodes.keys().asSequence().toList()) {
                    if (key.matches(linkedId)) nodes.remove(key)
                }
            } else {
                val linkedIds = parseLinks(linked).keys
                val linkedId = Regex("n[a-f0-9]{16}")
                for (key in nodes.keys().asSequence().toList()) {
                    if (key.matches(linkedId) && key !in linkedIds) nodes.remove(key)
                }
                linkedIds.forEach { id ->
                    val value = linked.optJSONObject(id)?.remove("sample")
                    if (value is JSONObject) nodes.put(id, value)
                }
                result.put("linked", linked)
            }
            nodes.put("seoul", seoul)
        }
        result.toString()
    }

    // Both parts can verify the gateway's identity. A reader lookup never updates a maintenance
    // report, requests a refresh, or borrows a previous account's capabilities.
    private fun rememberReader(c: android.content.Context, index: FeedIndex) {
        c.getSharedPreferences("highlights", 0).edit().putString("reader_gateway", JSONObject()
            .put("route", index.route).put("account", index.account)
            .put("inbox", index.supports("inbox")).put("flags", index.supports("articleFlags")).toString()).apply()
    }

    internal fun readerIndex(c: android.content.Context): FeedIndex? {
        if (!Part.READ_YOU.enabled(c)) return null
        val prefs = c.getSharedPreferences("highlights", 0)
        val raw = prefs.getString("reader_gateway", null)
        return runCatching {
            val saved = if (raw == null) {
                // An upgraded client can read offline before its first connection.
                val old = JSONObject(prefs.getString("feed_state", null) ?: return null)
                parseFeeds(old).copy(route = old.optString("_route"))
            } else {
                val info = JSONObject(raw)
                val features = buildSet {
                    if (info.optBoolean("inbox")) add("inbox")
                    if (info.optBoolean("flags")) add("articleFlags")
                }
                FeedIndex(emptyList(), emptyList(), false, null, capabilities = features,
                    account = info.optString("account"), route = info.optString("route"))
            }
            saved.takeIf { it.readableBy(c) }
        }.getOrNull()
    }

    internal suspend fun readerFeeds(profile: Pairing, ctx: android.content.Context, ticket: Long): FeedIndex =
        readDirectory(profile, ctx, ticket, true)

    suspend fun feeds(
        profile: Pairing, ctx: android.content.Context, ticket: Long = RssRequests.generation.value,
    ): FeedIndex = readDirectory(profile, ctx, ticket, false)

    private suspend fun readDirectory(
        profile: Pairing, ctx: android.content.Context, ticket: Long, reader: Boolean,
    ): FeedIndex {
        val route = SourceSchedule.scope()
        val data = JSONObject(RssRequests.call(ctx, profile, "/rss", ticket = ticket, reader = reader))
        val parsed = parseFeeds(data)
        currentCoroutineContext().ensureActive()
        return synchronized(RssRequests) {
            val active = if (reader) RssRequests.reading.active(ctx, ticket) else RssRequests.active(ctx, ticket)
            if (!active || route != SourceSchedule.scope())
                throw CancellationException("RSS 连接已变更")
            val index = parsed.forKnownAccount(SourceSchedule.account(ctx))
            if ("account" in index.problems && index.feedUnavailable &&
                (cachedFeeds(ctx) != null || readerIndex(ctx) != null))
                RssIntegration.accountChanged(ctx)
            if (index.account != null) SourceSchedule.bind(ctx, index.account)
            val current = index.copy(session = RssRequests.generation.value, route = route)
            if (!index.feedUnavailable) rememberReader(ctx, current)
            if (reader) return@synchronized current.copy(syncedAt = System.currentTimeMillis() / 1000)
            if (index.feedUnavailable) {
                val saved = cachedFeeds(ctx)?.takeIf { it.account == index.account }
                current.copy(feeds = saved?.feeds.orEmpty(), categories = saved?.categories.orEmpty(),
                    syncedAt = saved?.syncedAt ?: 0, cached = saved != null)
            } else {
                val now = System.currentTimeMillis() / 1000
                data.put("busy", false).put("_syncedAt", now).put("_route", route)
                ctx.getSharedPreferences("highlights", 0).edit().putString("feed_state", data.toString()).apply()
                current.copy(syncedAt = now)
            }
        }
    }

    internal fun cachedFeeds(c: android.content.Context): FeedIndex? {
        if (!Part.RSS.enabled(c)) return null
        return runCatching {
            val data = JSONObject(c.getSharedPreferences("highlights", 0).getString("feed_state", null)
                ?: return null)
            if (data.has("_route") && data.optString("_route") != SourceSchedule.scope()) return null
            val saved = parseFeeds(data)
            if (saved.account != SourceSchedule.account(c)) return null
            saved.copy(cached = true, session = RssRequests.generation.value, route = SourceSchedule.scope(),
                syncedAt = data.optLong("_syncedAt", Highlights.get(c, Part.RSS).at))
        }.getOrNull()
    }

    // Legacy gateways may attach a raw error string. Never display an upstream exception or URL.
    private fun failureCode(row: JSONObject) = row.optString("reason", row.optString("code")).lowercase()
        .takeIf { it in setOf("auth", "network", "timeout", "tls", "format", "parse", "limited",
            "upstream", "401", "403", "404", "429") }.orEmpty()

    internal fun parseFeeds(data: JSONObject): FeedIndex {
        val rows = data.getJSONArray("feeds")
        val categories = data.optJSONArray("categories")
        val groups =
            List(categories?.length() ?: 0) { i ->
                    val c = categories!!.getJSONObject(i)
                    val title = c.getString("title")
                    FeedCategory(
                        c.getLong("id"),
                        if (title == "Uncategorized" || title.isBlank()) "未分类" else title,
                        c.optBoolean("canRename"),
                    )
                }
                .distinctBy { it.id }
        val ids = groups.map { it.id }.toSet()
        val feeds =
            List(rows.length()) { i ->
                    val f = rows.getJSONObject(i)
                    Feed(
                        f.getLong("id"),
                        f.getString("title"),
                        f.optString("checked"),
                        f.optInt("errors"),
                        f.optBoolean("disabled"),
                        f.optLong("categoryId").takeIf { it in ids } ?: 0L,
                        f.optInt("unread", -1).takeIf { it >= 0 },
                        f.optInt("entries", -1).takeIf { it >= 0 },
                        f.optString("kind", "rss"),
                        f.optInt("period", 3600),
                        failureCode(f),
                        f.optLong("newest").takeIf { it in 1..253402300799L },
                    )
                }
                .distinctBy { it.id }
                .sortedWith(
                    compareByDescending<Feed> { it.errors > 0 }
                        .thenByDescending { it.unread ?: 0 }
                        .thenBy { it.title }
                )
        val result =
            data.optJSONObject("result")?.let {
                FeedReport(
                    it.optLong("at").takeIf { at -> at in 1..253402300799L } ?: 0,
                    it.optString("target"),
                    it.optInt("checked", it.optInt("updated", -1)).takeIf { n -> n >= 0 },
                    it.optInt("added"),
                    it.optInt("failed"),
                    it.optBoolean("error"),
                    it.optBoolean("duplicate"),
                    it.optBoolean("changed"),
                    failureCode(it),
                )
            }
        return FeedIndex(
            feeds,
            if (feeds.any { it.categoryId == 0L } && 0L !in ids) groups + FeedCategory(0, "未分类")
            else groups,
            data.optBoolean("busy"),
            result,
            parseLayers(data),
            parsePipeline(data),
            data.optBoolean("feedUnavailable"),
            data.optJSONArray("capabilities")?.let { a ->
                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }.toSet()
            },
            data.optString("account").takeIf { it.matches(Regex("[a-f0-9]{64}")) },
            data.optJSONArray("problems")?.let { a ->
                (0 until a.length()).map { a.optString(it) }.toSet()
            }.orEmpty(),
        )
    }

    internal suspend fun refresh(
        ctx: android.content.Context, profile: Pairing, index: FeedIndex, action: FeedAction, ticket: Long,
    ) {
        if (action.path == "selected" || !index.allows(action) || !index.belongsTo(ctx))
            throw PulseServiceError("订阅或权限已变化，请重新读取状态")
        val path = when {
            action.path == "all" -> "/rss/refresh"
            action.path == "errors" || action.path.startsWith("category/") || action.path.toLongOrNull() != null ->
                "/rss/refresh/" + action.path
            else -> "/rss/" + action.path
        }
        val body = JSONObject()
        index.account?.let { body.put("account", it) }
        if (action.title.isNotBlank()) body.put("title", action.title)
        RssRequests.call(ctx, profile, path, body.takeIf { it.length() > 0 }, ticket, emptyPost = true)
    }
}
