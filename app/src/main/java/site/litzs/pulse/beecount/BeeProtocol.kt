package site.litzs.pulse.beecount

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Deliberately fixed. No arbitrary server-suggested tools, URLs or embedded instructions. */
internal enum class BeeTool(val method: String) {
    CONTEXT("get_bookkeeping_context"),
    MONTH("get_analytics_summary"),
    ENTRIES("list_transactions"),
    BALANCES("get_account_balances"),
    BUDGETS("list_budgets"),
    CREATE("create_transaction"),
    GET_ENTRY("get_transaction"),
    UPDATE("update_transaction"),
    DELETE("delete_transaction"),
    LEDGER("manage_ledger"),
    ACCOUNT("manage_account"),
    CATEGORY("manage_category"),
    TAG("manage_tag"),
    BUDGET("manage_budget"),
    MEMBERS("list_ledger_members"),
    ANALYZE("analyze_transactions"),
    UPLOAD("upload_attachment"),
    PLAN("preview_import"),
    PLAN_FILE("preview_import_file"),
    HISTORY("list_workflow_records"),
    RECORD("get_workflow_record"),
    IMPORT("execute_import_plan"),
    UNDO("undo_import_plan"),
    EXPORT("export_transactions"),
}

internal fun interface BeeWire {
    suspend fun send(connection: BeeConnection, frame: JSONObject, version: String?): String
}

internal class BeeHttp(private val lease: BeeLease) : BeeWire {
    companion object {
        private const val LIMIT = 3 * 1024 * 1024
        internal fun base() = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)

        internal val client = base().build()

        internal fun request(connection: BeeConnection, frame: JSONObject, version: String?): Request {
            val bytes = frame.toString().toByteArray()
            val body = object : RequestBody() {
                override fun contentType() = "application/json; charset=utf-8".toMediaType()
                override fun contentLength() = bytes.size.toLong()
                // Also prevents automatic replay after a retryable HTTP response.
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
            }
            return Request.Builder().url(connection.endpoint)
                .apply {
                    if (connection.privateRoute == null) header("Authorization", "Bearer " + connection.token)
                    else header("Connection", "close")
                }
                .header("Accept", "application/json, text/event-stream")
                .header("Cache-Control", "no-store")
                .apply { if (version != null) header("MCP-Protocol-Version", version) }
                .post(body).build()
        }

        private fun redirect(response: Response): BeeProblem {
            val location = response.header("Location") ?: return BeeProblem.REDIRECT
            val target = response.request.url.resolve(location) ?: return BeeProblem.REDIRECT
            return when {
                target.host == "cloudflareaccess.com" || target.host.endsWith(".cloudflareaccess.com") ||
                    target.encodedPath.substringBefore('?').trimEnd('/') == "/cdn-cgi/access/login" ||
                    target.encodedPath.startsWith("/cdn-cgi/access/login/") -> BeeProblem.ACCESS
                else -> BeeProblem.REDIRECT
            }
        }

        internal fun decode(response: Response, notification: Boolean): String {
            val problem = when (response.code) {
                in 300..399 -> redirect(response)
                401 -> BeeProblem.AUTH
                403 -> BeeProblem.DENIED
                429 -> BeeProblem.RATE
                in 500..599 -> BeeProblem.NETWORK
                in 200..299 -> null
                else -> BeeProblem.RESPONSE
            }
            if (problem != null) throw BeeFailure(problem)
            val body = response.body
            if (body.contentType()?.subtype == "html") throw BeeFailure(BeeProblem.WEB_PAGE)
            if (notification) return ""
            beeCheck(body.contentType()?.subtype == "json")
            beeCheck(body.contentLength() <= LIMIT, BeeProblem.TOO_LARGE)
            val out = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val chunk = ByteArray(8192)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    beeCheck(out.size() + count <= LIMIT, BeeProblem.TOO_LARGE)
                    out.write(chunk, 0, count)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    override suspend fun send(connection: BeeConnection, frame: JSONObject, version: String?): String =
        suspendCancellableCoroutine { waiting ->
            val transport = if (connection.privateRoute != null) privateBeeClient(connection, lease) else client
            val call = transport.newCall(request(connection, frame, version))
            lease.attach(call)
            waiting.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    lease.detach(call)
                    val reason = when {
                        e is SSLHandshakeException || e is SSLPeerUnverifiedException -> BeeProblem.CERTIFICATE
                        else -> try {
                            lease.checkActive()
                            BeeProblem.NETWORK
                        } catch (_: BeeFailure) {
                            BeeProblem.STOPPED
                        }
                    }
                    waiting.resumeWithException(BeeFailure(reason))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { decode(it, !frame.has("id")) }.also { lease.checkActive() }
                    } catch (e: BeeFailure) {
                        waiting.resumeWithException(e)
                        return
                    } catch (_: Exception) {
                        waiting.resumeWithException(BeeFailure(BeeProblem.NETWORK))
                        return
                    } finally {
                        lease.detach(call)
                    }
                    waiting.resume(result)
                }
            })
        }
}

/** BeeCount Cloud 1.11.0 uses FastMCP stateless HTTP in single JSON response mode. */
internal class BeeProtocol(private val connection: BeeConnection, private val wire: BeeWire) {
    private var negotiated: String? = null
    private val counter = AtomicLong()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        if (negotiated != null) return@withContext
        val result = rpc("initialize", JSONObject().put("protocolVersion", "2025-06-18")
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "Litz").put("version", "1")))
        val version = result.optString("protocolVersion")
        beeCheck(version in setOf("2025-03-26", "2025-06-18", "2025-11-25"))
        beeCheck(result.optJSONObject("capabilities")?.has("tools") == true)
        wire.send(connection, JSONObject().put("jsonrpc", "2.0")
            .put("method", "notifications/initialized"), version)
        negotiated = version
    }

    private suspend fun rpc(method: String, params: JSONObject): JSONObject {
        val id = counter.incrementAndGet()
        val frame = JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("method", method).put("params", params)
        val raw = wire.send(connection, frame, negotiated)
        val response = try { JSONObject(raw) } catch (_: Exception) { throw BeeFailure(BeeProblem.RESPONSE) }
        beeCheck(response.optString("jsonrpc") == "2.0" && response.optLong("id", -1) == id)
        if (response.has("error")) throw failure(response.optJSONObject("error")?.optString("message").orEmpty())
        return response.optJSONObject("result") ?: throw BeeFailure(BeeProblem.RESPONSE)
    }

    suspend fun invoke(tool: BeeTool, arguments: JSONObject): Any = withContext(Dispatchers.IO) {
        beeCheck(negotiated != null)
        val result = rpc("tools/call", JSONObject().put("name", tool.method).put("arguments", arguments))
        payload(result)
    }

    // Resource paths are constructed locally. Do not follow a service-provided URL.
    suspend fun resource(group: String, id: String): JSONObject = withContext(Dispatchers.IO) {
        beeCheck(negotiated != null && group in setOf("exports", "attachments") && beeSafeId(id))
        val uri = "beecount://$group/$id"
        val values = rpc("resources/read", JSONObject().put("uri", uri)).getJSONArray("contents")
        beeCheck(values.length() == 1 && values.getJSONObject(0).getString("uri") == uri)
        values.getJSONObject(0)
    }

    companion object {
        private fun failure(message: String): BeeFailure = BeeFailure(when {
            message.contains("Ledger not found", true) || message.contains("ledger_not_found", true) ||
                message.contains("Ambiguous ledger identifier", true) -> BeeProblem.LEDGER_UNAVAILABLE
            "CURSOR_INVALIDATED" in message || "REVISION_CONFLICT" in message -> BeeProblem.CHANGED
            message.contains("required scope", true) || message.contains("insufficient ledger role", true) ||
                message.contains("permission denied", true) -> BeeProblem.DENIED
            else -> BeeProblem.RESPONSE
        })

        internal fun payload(result: JSONObject): Any {
            val content = result.optJSONArray("content")
            val structured = result.optJSONObject("structuredContent")
            if (result.optBoolean("isError")) {
                val message = buildString {
                    appendLine(structured?.optString("status").orEmpty())
                    appendLine(structured?.optString("message").orEmpty())
                    if (content != null) for (i in 0 until content.length()) {
                        appendLine(content.optJSONObject(i)?.optString("text").orEmpty())
                    }
                }
                throw failure(message)
            }
            if (structured != null) {
                return if (structured.length() == 1 && structured.has("result")) {
                    structured.opt("result") ?: throw BeeFailure(BeeProblem.RESPONSE)
                } else structured
            }
            val count = content?.length() ?: 0
            beeCheck(count > 0)
            return try {
                val rows = JSONArray()
                for (i in 0 until count) {
                    val item = content!!.getJSONObject(i)
                    beeCheck(item.optString("type") == "text")
                    val value = JSONTokener(item.getString("text")).nextValue()
                    beeCheck(value is JSONObject || value is JSONArray)
                    rows.put(value)
                }
                if (count == 1) rows.get(0) else rows
            } catch (_: Exception) {
                throw BeeFailure(BeeProblem.RESPONSE)
            }
        }
    }
}

internal suspend fun <T> beeIo(block: suspend () -> T): T = withContext(Dispatchers.IO) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: BeeFailure) {
        throw e
    } catch (_: Exception) {
        throw BeeFailure(BeeProblem.RESPONSE)
    }
}
