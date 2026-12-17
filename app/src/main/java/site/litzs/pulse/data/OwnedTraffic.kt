package site.litzs.pulse.data

import android.content.Context
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import org.json.JSONObject
import site.litzs.pulse.widget.OwnedCards
import site.litzs.pulse.widget.RefreshPlan

internal data class OwnedSnapshot(
    val owner: String = "",
    val nodes: List<OwnedNode> = emptyList(),
    val checked: Long = 0,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal fun ownedScope(routes: ServiceRoutes, phone: String, token: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(listOf(routes.hub, routes.edge, phone, token).joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it) }

/** Separate from paid subscriptions. Never accepts a URL or sends a subscription to the gateway. */
internal object OwnedTraffic {
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES)
            .callTimeout(9, TimeUnit.SECONDS).build()
    }
    private val mutable = MutableStateFlow(OwnedSnapshot())
    val state = mutable.asStateFlow()
    private val guard = Mutex()
    private var generation = 0L
    private var pending: Call? = null

    private fun cache(c: Context) = LocalSecret(c, "owned-traffic-v1")
    fun installed(c: Context) = ServiceProfile.routes.ready && cache(c).exists()

    private suspend fun owner(c: Context, routes: ServiceRoutes): String {
        if (!Part.TRAFFIC.enabled(c) || !routes.ready) return ""
        val repo = SettingsRepository(c)
        val pairing = repo.current().pairing ?: return ""
        if (!Seoul.supports(pairing) || !repo.registered() || routes != ServiceProfile.routes) return ""
        return ownedScope(routes, PhoneIdentity.fingerprint(), pairing.token)
    }

    private fun reset() {
        generation++
        pending?.cancel()
        pending = null
        mutable.value = OwnedSnapshot()
    }

    suspend fun stop(c: Context, forget: Boolean = false): Unit = withContext(Dispatchers.IO) {
        val removed = guard.withLock {
            reset()
            val remove = forget && cache(c).exists()
            if (remove) runCatching { cache(c).save(null) }
            remove
        }
        OwnedCards.redraw(c)
        if (removed && !TrafficStore.installed(c)) RefreshPlan.TRAFFIC.schedule(c)
    }

    suspend fun load(c: Context): OwnedSnapshot = withContext(Dispatchers.IO) {
        guard.withLock {
            val scope = try {
                owner(c, ServiceProfile.routes)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ""
            }
            if (scope == mutable.value.owner) return@withLock mutable.value
            reset()
            if (scope.isEmpty()) return@withLock mutable.value
            val now = System.currentTimeMillis() / 1000
            val saved = runCatching {
                val json = JSONObject(cache(c).load() ?: return@runCatching null)
                if (json.optString("scope") != scope) return@runCatching null
                OwnedSnapshot(scope, parseOwned(json, now), json.getLong("checked").coerceIn(0, now))
            }.getOrNull()
            (saved ?: OwnedSnapshot(scope)).also { mutable.value = it }
        }
    }

    private suspend fun fetch(call: Call): List<OwnedNode>? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        when (it.code) {
                            401, 403, 404 -> emptyList()
                            200 -> {
                                val source = it.body.source()
                                require(!source.request(32_769))
                                parseOwned(JSONObject(source.readUtf8()), System.currentTimeMillis() / 1000)
                            }
                            else -> null
                        }
                    }
                }.getOrNull()
                continuation.resume(result)
            }
        })
    }

    /** Only one in-flight read, even when the page and the scheduled worker open together. */
    suspend fun refresh(
        c: Context,
        expected: String,
        factory: Call.Factory = client,
    ): Unit = withContext(Dispatchers.IO) {
        if (expected.isBlank()) return@withContext
        try {
            query(c, expected, factory)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            guard.withLock {
                if (mutable.value.owner == expected && pending == null) {
                    mutable.value = mutable.value.copy(failed = true, loading = false)
                }
            }
        }
    }

    private suspend fun query(c: Context, expected: String, factory: Call.Factory) {
        val routes = ServiceProfile.routes
        val ticket = guard.withLock {
            if (pending != null || mutable.value.owner != expected || owner(c, routes) != expected) {
                return
            }
            val call = factory.newCall(PhoneIdentity.request(routes.edge, "/traffic/owned"))
            pending = call
            mutable.value = mutable.value.copy(loading = true)
            generation to call
        }
        try {
            val nodes = fetch(ticket.second)
            val changed = guard.withLock {
                currentCoroutineContext().ensureActive()
                if (generation != ticket.first || owner(c, routes) != expected || !Part.TRAFFIC.enabled(c)) return
                currentCoroutineContext().ensureActive()
                val previous = mutable.value
                val now = System.currentTimeMillis() / 1000
                if (nodes != null) {
                    val saved = nodes.takeIf { it.isNotEmpty() }?.let {
                        ownedJson(it).put("scope", expected).put("checked", now).toString()
                    }
                    cache(c).save(saved)
                }
                mutable.value = OwnedSnapshot(expected, nodes ?: previous.nodes, now, failed = nodes == null)
                previous.nodes.isEmpty() != mutable.value.nodes.isEmpty()
            }
            withContext(NonCancellable) {
                OwnedCards.redraw(c)
                // Removing an optional gateway feature must never cancel a running subscription poll.
                if (changed && !TrafficStore.installed(c)) RefreshPlan.TRAFFIC.schedule(c)
            }
        } finally {
            withContext(NonCancellable) {
                guard.withLock {
                    if (pending === ticket.second) {
                        pending = null
                        mutable.value = mutable.value.copy(loading = false)
                    }
                }
            }
        }
    }
}
