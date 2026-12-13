package site.litzs.pulse.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import org.json.JSONObject

internal data class TrafficReply(
    val state: LookupState,
    val route: TrafficRoute,
    val usage: TrafficUsage? = null,
)

internal class TrafficNetwork(private val client: Call.Factory = standardClient) {
    companion object {
        private val standardClient =
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(11, TimeUnit.SECONDS)
                .connectTimeout(6, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .build()
    }

    private suspend fun request(req: Request, read: (Response) -> TrafficReply): TrafficReply? =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(req)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val reply =
                            try {
                                response.use(read)
                            } catch (_: Exception) {
                                null
                            }
                        continuation.resume(reply)
                    }
                }
            )
        }

    private suspend fun direct(origin: HttpUrl, agent:TrafficClient): TrafficReply {
        var url = origin
        fun failed(state: LookupState) = TrafficReply(state, TrafficRoute.PHONE)
        repeat(3) {
            currentCoroutineContext().ensureActive()
            var next: HttpUrl? = null
            val req =
                Request.Builder()
                    .url(url)
                    .header("User-Agent", agent.agent)
                    .header("Accept", "*/*")
                    .header("Accept-Encoding", "identity")
                    .header("Connection", "close")
                    .build()
            val reply =
                request(req) { r ->
                    when {
                        r.isRedirect -> {
                            next =
                                r.header("Location")
                                    ?.let { url.resolve(it) }
                                    ?.takeIf {
                                        it.isHttps &&
                                            it.host == origin.host &&
                                            it.port == origin.port &&
                                            subscriptionAddress(it.toString()) != null
                                    }
                            failed(LookupState.REDIRECT)
                        }
                        r.code == 429 -> failed(LookupState.LIMITED)
                        r.code == 401 -> failed(LookupState.AUTH)
                        r.code == 403 -> failed(LookupState.DENIED)
                        r.code == 404 || r.code == 410 -> failed(LookupState.GONE)
                        !r.isSuccessful -> failed(LookupState.UNAVAILABLE)
                        else -> {
                            // Discard the subscription payload. The header is sufficient.
                            val u = TrafficUsage.parse(r.headers("Subscription-Userinfo") +
                                r.headers("Subscription-User-Info") + r.headers("X-Subscription-Userinfo"))
                            if (u == null) failed(LookupState.MISSING)
                            else TrafficReply(LookupState.OK, TrafficRoute.PHONE, u)
                        }
                    }
                } ?: return failed(LookupState.UNAVAILABLE)
            url = next ?: return reply
        }
        return failed(LookupState.REDIRECT)
    }

    private suspend fun relay(url: HttpUrl, p: Pairing?): TrafficReply {
        fun failed(state: LookupState) = TrafficReply(state, TrafficRoute.SEOUL)
        if (!Seoul.supports(p)) return failed(LookupState.UNAVAILABLE)
        val body = JSONObject().put("url", url.toString()).toString().toByteArray()
        if (body.size > 4096 || url.port !in listOf(443, 8443))
            return failed(LookupState.UNSUPPORTED)
        val req = PhoneIdentity.request(PhoneIdentity.EDGE, "/traffic/query", body)
        return request(req) { r ->
            if (!r.isSuccessful) return@request failed(LookupState.UNAVAILABLE)
            val response = JSONObject(r.peekBody(1536).string())
            val state = LookupState.parse(response.optString("status"))
            val usage = response.optJSONObject("usage")
            if (state == LookupState.OK && usage != null) {
                val u =
                    TrafficUsage.parse(
                        listOf("upload", "download", "total", "expire").mapNotNull { key ->
                            if (usage.has(key)) key + "=" + usage.optString(key) else null
                        }
                    )
                if (u != null) TrafficReply(LookupState.OK, TrafficRoute.SEOUL, u)
                else failed(LookupState.MISSING)
            } else
                failed(
                    if (state == LookupState.OK || state == LookupState.NONE)
                        LookupState.UNAVAILABLE
                    else state
                )
        } ?: failed(LookupState.UNAVAILABLE)
    }

    suspend fun read(
        raw: String,
        route: TrafficRoute,
        p: Pairing?,
        agent: TrafficClient = TrafficClient.CLASH,
        enabled: () -> Boolean,
    ): TrafficReply {
        val url = subscriptionAddress(raw) ?: return TrafficReply(LookupState.UNSUPPORTED, route)
        var source = if (route == TrafficRoute.SEOUL) TrafficRoute.SEOUL else TrafficRoute.PHONE
        return try {
            if (!enabled()) throw CancellationException()
            if (route == TrafficRoute.SEOUL) return relay(url, p)
            val first = direct(url,agent)
            if (
                route == TrafficRoute.PHONE ||
                    !Seoul.supports(p) || first.state in listOf(LookupState.OK, LookupState.LIMITED, LookupState.AUTH, LookupState.GONE) ||
                    url.port !in listOf(443, 8443)
            )
                return first
            currentCoroutineContext().ensureActive()
            if (!enabled()) throw CancellationException()
            source = TrafficRoute.SEOUL
            val backup = relay(url, p)
            if (first.state in listOf(LookupState.MISSING,LookupState.DENIED) && backup.state != LookupState.OK) first
            else backup
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            TrafficReply(LookupState.UNAVAILABLE, source)
        }
    }
}
