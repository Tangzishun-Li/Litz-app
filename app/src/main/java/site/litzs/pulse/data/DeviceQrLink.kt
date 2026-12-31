package site.litzs.pulse.data

import android.content.Context
import android.os.SystemClock
import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

private const val PREFIX = "litz-device:1:"
private const val CONFIRM = "/desktop/qr/confirm"
private const val RESPONSE_LIMIT = 4096L
private const val RESCAN = "二维码已失效，请重新扫码。"
private const val CHANGED = "手机绑定或模块已变化，请重新扫码。"
private const val INVALID = "电脑授权回执不匹配，请在设备列表核对。"

/** Screen-local capability. No data-class copy, saved state, URL, receipt or desktop secret. */
internal class DeviceQrScan internal constructor(
    internal val id: String,
    val platform: String,
    val check: String,
    val ttl: Int,
    val expiresAtElapsedMs: Long,
    val supported: Set<MacGrant>,
    val bookRequests: Boolean,
) {
    override fun toString() = "DeviceQrScan(private)"
}

internal class DeviceQrDecision(
    val action: String,
    val id: String,
    val grants: Set<MacGrant> = emptySet(),
    val booksOnly: Boolean = false,
    val deadline: Long = Long.MAX_VALUE,
) {
    fun body(): ByteArray {
        val message = JSONObject().put("v", 1).put("action", action).put("id", id)
        if (action == "approve") {
            message.put("grants", JSONArray(grants.sortedBy { it.ordinal }.map { it.wire }))
            if (booksOnly) message.put("booksOnly", true)
        }
        return message.toString().toByteArray(Charsets.UTF_8)
    }
}

internal class DeviceQrReply(
    val status: String,
    val id: String,
    val platform: String? = null,
    val check: String? = null,
    val ttl: Int? = null,
    val grants: List<String>? = null,
    val booksOnly: Boolean? = null,
) {
    fun matches(request: DeviceQrDecision): Boolean {
        if (id != request.id) return false
        if (request.action == "scan") return status == "scanned" && grants == null && booksOnly == null &&
            platform in setOf("windows", "macos", "linux") && check?.matches(Regex("[0-9]{6}")) == true &&
            ttl != null && ttl in 1..120
        if (platform != null || check != null || ttl != null) return false
        return when (request.action) {
            "deny" -> status == "denied" && grants == null && booksOnly == null
            "approve" -> status == "approved" && (if (request.booksOnly) booksOnly == true else booksOnly == null) &&
                grants != null && grants.size == request.grants.size &&
                grants.toSet() == request.grants.mapTo(mutableSetOf()) { it.wire }
            else -> false
        }
    }
}

internal fun MacGrant.allowedByModule(enabled: (Part) -> Boolean): Boolean = enabled(when (this) {
    MacGrant.USAGE -> Part.AI
    MacGrant.NETEASE -> Part.MUSIC
    MacGrant.UNREAD -> Part.RSS
    MacGrant.MONITOR, MacGrant.DETAILS, MacGrant.FLOW, MacGrant.PROCESSES, MacGrant.OPS, MacGrant.NAS -> Part.DEVICES
})

/** Each new scan invalidates the last. A decision can only use the exact object this link issued. */
internal class DeviceQrLink internal constructor(
    private val now: () -> Long,
    private val enabled: (Part) -> Boolean,
    private val owner: suspend (Boolean) -> Unit,
    private val status: suspend () -> MacStatus,
    private val post: suspend (DeviceQrDecision) -> DeviceQrReply,
) {
    private val gate = Mutex()
    private var active: WeakReference<DeviceQrScan>? = null

    private suspend fun <T> single(block: suspend () -> T): T {
        if (!gate.tryLock()) throw MacLinkFailure("请等待当前操作完成。")
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: MacLinkFailure) {
            throw e
        } catch (_: IOException) {
            throw MacLinkFailure("未收到电脑连接结果，请核对设备列表后再扫码。")
        } catch (_: Exception) {
            throw MacLinkFailure(INVALID)
        } finally {
            gate.unlock()
        }
    }

    private fun available(state: MacStatus): Set<MacGrant> {
        val allowed = state.supported.filterTo(mutableSetOf()) { it.allowedByModule(enabled) && it.wire !in state.unsupported }
        if (MacGrant.MONITOR !in allowed) allowed.removeAll { it.requiresMonitor }
        return Collections.unmodifiableSet(allowed)
    }

    private suspend fun exchange(request: DeviceQrDecision): DeviceQrReply {
        owner(request.booksOnly)
        currentCoroutineContext().ensureActive()
        if (now() >= request.deadline) throw MacLinkFailure(RESCAN)
        val reply = post(request)
        currentCoroutineContext().ensureActive()
        owner(request.booksOnly)
        if (!reply.matches(request)) throw MacLinkFailure(INVALID)
        return reply
    }

    suspend fun scan(raw: String): DeviceQrScan = single {
        active = null
        if (!accepts(raw)) throw MacLinkFailure("请扫描 Litz 电脑端的登录二维码。")
        val id = raw.substring(PREFIX.length)
        owner(false)
        val state = status()
        // Start the local countdown before the request. Network latency cannot extend the server TTL.
        val start = now()
        val reply = exchange(DeviceQrDecision("scan", id))
        val ttl = requireNotNull(reply.ttl)
        val expiry = start + ttl * 1000L
        if (now() >= expiry) throw MacLinkFailure(RESCAN)
        DeviceQrScan(id, requireNotNull(reply.platform), requireNotNull(reply.check), ttl, expiry,
            available(state), state.bookRequests && enabled(Part.READER)).also { active = WeakReference(it) }
    }

    private fun consume(scan: DeviceQrScan) {
        if (active?.get() !== scan) throw MacLinkFailure(RESCAN)
        // If the reply is lost there is no silent retry of a signed decision.
        active = null
        if (now() >= scan.expiresAtElapsedMs) throw MacLinkFailure(RESCAN)
    }

    suspend fun approve(scan: DeviceQrScan, grants: Set<MacGrant>, booksOnly: Boolean = false) {
        single {
            val requested = grants.toSet()
            if (booksOnly != requested.isEmpty() || !requested.hasGrantDependencies() ||
                !scan.supported.containsAll(requested) || booksOnly && !scan.bookRequests)
                throw MacLinkFailure("请核对电脑可读取的内容。")
            consume(scan)
            owner(booksOnly)
            val latest = status()
            if (!available(latest).containsAll(requested) ||
                booksOnly && (!latest.bookRequests || !enabled(Part.READER))) throw MacLinkFailure(CHANGED)
            exchange(DeviceQrDecision("approve", scan.id, requested, booksOnly, scan.expiresAtElapsedMs))
        }
    }

    suspend fun deny(scan: DeviceQrScan) {
        single {
            consume(scan)
            exchange(DeviceQrDecision("deny", scan.id, deadline = scan.expiresAtElapsedMs))
        }
    }

    companion object {
        private val format = Regex(PREFIX + "[0-9a-f]{32}")
        fun accepts(raw: String): Boolean = raw.length == PREFIX.length + 32 && format.matches(raw)

        fun from(context: Context, settings: SettingsState, bookAccess: DesktopBookAccess? = null): DeviceQrLink? {
            val routes = ServiceProfile.routes
            val binding = ServiceProfile.bindingRevision.value
            val modules = Part.revision.value
            val pairing = settings.pairing ?: return null
            val epoch = settings.fleetAuthEpoch
            val link = MacLink.from(settings, bookAccess)?.takeIf { it.canIssue && !settings.localOnly } ?: return null
            val app = context.applicationContext
            val repo = SettingsRepository(app)
            fun current() = ServiceProfile.routes === routes && ServiceProfile.bindingRevision.value == binding &&
                Part.revision.value == modules
            suspend fun owner(booksOnly: Boolean): Unit = withContext(Dispatchers.IO) {
                if (!current() || !repo.registered()) throw MacLinkFailure(CHANGED)
                val scope = repo.quotaScope()
                if (scope.pairing != pairing || scope.authEpoch != epoch || !current()) throw MacLinkFailure(CHANGED)
                if (booksOnly) (bookAccess ?: throw MacLinkFailure(CHANGED)).checkOwner()
            }
            return DeviceQrLink(SystemClock::elapsedRealtime, { it.enabled(app) }, ::owner,
                { link.request(MacAction.STATUS) }) { decision ->
                withContext(Dispatchers.IO) {
                    val request = PhoneIdentity.request(routes.edge, CONFIRM, decision.body()).newBuilder()
                        .header("Content-Type", "application/json").header("Cache-Control", "no-store")
                        .header("Accept-Encoding", "identity").build()
                    owner(decision.booksOnly)
                    val ctx = currentCoroutineContext()
                    val client = http.newBuilder().addNetworkInterceptor { chain ->
                        if (!ctx.isActive || !current() || SystemClock.elapsedRealtime() >= decision.deadline)
                            throw SignedExchangeRejected()
                        chain.proceed(chain.request())
                    }.build()
                    val call = client.signedCall(request)
                    suspendCancellableCoroutine<DeviceQrReply> { wait ->
                        wait.invokeOnCancellation { call.cancel() }
                        call.enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) = wait.resumeWith(Result.failure(e))
                            override fun onResponse(call: Call, response: Response) {
                                wait.resumeWith(runCatching { response.use { parse(it) } })
                            }
                        })
                    }
                }
            }
        }

        private val http by lazy { OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build() }

        private fun parse(response: Response): DeviceQrReply {
            require(response.priorResponse == null && response.cacheResponse == null)
            when (response.code) {
                200 -> Unit
                401 -> throw MacLinkFailure("手机签名验证失败，请检查手机绑定和系统时间。")
                403 -> throw MacLinkFailure("当前账号或所选权限不可用，请核对后重新扫码。")
                404, 405, 501 -> throw MacLinkFailure("服务器暂不支持扫码，可改用配对码。")
                409 -> throw MacLinkFailure("二维码状态或设备名额已变化，请核对设备列表。")
                410 -> throw MacLinkFailure(RESCAN)
                429 -> throw MacLinkFailure("操作过于频繁，请稍后再试。")
                else -> throw MacLinkFailure("未收到电脑授权确认，请核对设备列表后再扫码。")
            }
            val source = response.body.source()
            require(!source.request(RESPONSE_LIMIT + 1))
            return readReply(source.readByteArray().decodeToString(throwOnInvalidSequence = true))
        }

        // Strict wire types, no duplicate keys or extra capabilities. Never surface server-supplied text.
        private fun readReply(raw: String): DeviceQrReply = JsonReader(StringReader(raw)).use { input ->
            fun string(): String {
                require(input.peek() == JsonToken.STRING)
                return input.nextString()
            }
            var id: String? = null
            var status: String? = null
            var platform: String? = null
            var check: String? = null
            var ttl: Int? = null
            var grants: List<String>? = null
            var books: Boolean? = null
            val keys = mutableSetOf<String>()
            input.beginObject()
            while (input.hasNext()) {
                val key = input.nextName()
                require(keys.add(key))
                when (key) {
                    "v" -> require(input.peek() == JsonToken.NUMBER && input.nextString() == "1")
                    "id" -> id = string()
                    "status" -> status = string()
                    "platform" -> platform = string()
                    "check" -> check = string()
                    "ttl" -> {
                        require(input.peek() == JsonToken.NUMBER)
                        val value = input.nextString()
                        ttl = value.toInt().also { require(it.toString() == value) }
                    }
                    "grants" -> {
                        input.beginArray()
                        grants = buildList {
                            while (input.hasNext()) {
                                require(size < MacGrant.entries.size)
                                add(string())
                            }
                        }
                        input.endArray()
                    }
                    "booksOnly" -> {
                        require(input.peek() == JsonToken.BOOLEAN)
                        books = input.nextBoolean()
                    }
                    else -> throw MacLinkFailure(INVALID)
                }
            }
            input.endObject()
            require("v" in keys && input.peek() == JsonToken.END_DOCUMENT)
            DeviceQrReply(requireNotNull(status), requireNotNull(id), platform, check, ttl, grants, books)
        }
    }
}
