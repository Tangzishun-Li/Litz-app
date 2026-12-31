package site.litzs.pulse.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal fun interface OnlinePanelSource {
    suspend fun read(): OnlinePanelResult
    suspend fun website(): LoganTarget = PanelIssue.ACCESS
    fun canLaunch(origin: LoganOrigin): Boolean = false
}

private class PanelRejection(val issue: PanelIssue) : Exception()

/** Two fixed signed reads. The only direct request is an unsigned, device-local NAS read. */
internal class OnlinePanelLink(
    private val panel: OnlinePanel,
    private val current: suspend () -> Boolean,
    private val edge: () -> Call,
    private val launchAllowed: (LoganOrigin) -> Boolean = { false },
    private val direct: (LoganOrigin) -> Call?,
) : OnlinePanelSource {
    private suspend fun checkAccess() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw PanelRejection(PanelIssue.ACCESS)
        currentCoroutineContext().ensureActive()
    }

    private suspend fun signedRead(): String {
        checkAccess()
        val response = await(edge(), if (panel == OnlinePanel.FLEET) 256 * 1024L else 4096L)
        checkAccess()
        return response
    }

    override suspend fun read(): OnlinePanelResult = withContext(Dispatchers.IO) {
        var nas = false
        try {
            val raw = signedRead()
            val result = when (panel) {
                OnlinePanel.FLEET -> PanelParser.fleet(raw)
                OnlinePanel.LOGAN -> {
                    val origin = PanelParser.origin(raw)
                    nas = true
                    val call = direct(origin) ?: throw PanelRejection(PanelIssue.TUNNEL)
                    checkAccess()
                    PanelParser.nas(await(call, 1024 * 1024L, local = true))
                }
            }
            checkAccess()
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: PanelRejection) {
            e.issue
        } catch (_: IOException) {
            if (nas) PanelIssue.NAS_UNREACHABLE else PanelIssue.UNREACHABLE
        } catch (_: Exception) {
            PanelIssue.INVALID
        }
    }

    // A site launch needs a fresh grant. Never keep an old address in a card or a saved state.
    override suspend fun website(): LoganTarget = withContext(Dispatchers.IO) {
        if (panel != OnlinePanel.LOGAN) return@withContext PanelIssue.ACCESS
        try {
            val origin = PanelParser.origin(signedRead())
            if (canLaunch(origin)) origin else PanelIssue.TUNNEL
        } catch (e: CancellationException) {
            throw e
        } catch (e: PanelRejection) {
            e.issue
        } catch (_: IOException) {
            PanelIssue.UNREACHABLE
        } catch (_: Exception) {
            PanelIssue.INVALID
        }
    }

    override fun canLaunch(origin: LoganOrigin) = panel == OnlinePanel.LOGAN && launchAllowed(origin)

    companion object {
        fun from(context: Context, settings: SettingsState, panel: OnlinePanel): OnlinePanelLink? {
            val pair = settings.pairing ?: return null
            if (settings.localOnly || !settings.servicesReady || !Seoul.supports(pair)) return null
            val app = context.applicationContext
            val repo = SettingsRepository(app)
            val routes = ServiceProfile.routes
            val binding = ServiceProfile.bindingRevision.value
            val module = Part.deviceRevision.value
            val epoch = settings.fleetAuthEpoch
            fun active() = Part.DEVICES.enabled(app) && module == Part.deviceRevision.value &&
                binding == ServiceProfile.bindingRevision.value && routes == ServiceProfile.routes &&
                pair.url.trimEnd('/') == routes.hub
            return OnlinePanelLink(
                panel,
                current = {
                    active() && repo.registered() && repo.current().let {
                        it.servicesReady && !it.localOnly && it.pairing == pair && it.fleetAuthEpoch == epoch
                    } && active()
                },
                edge = { Seoul.panelCall(routes, panel) },
                launchAllowed = { origin -> active() && tunnel(app, origin) != null },
                direct = { origin -> tunnel(app, origin)?.let { nasCall(it, origin) } },
            )
        }

        // A carrier may also use shared address space. A literal address alone isn't a
        // reason to send HTTP over cellular/Wi-Fi. Pin the socket to the active overlay VPN.
        private fun tunnel(context: Context, origin: LoganOrigin): Network? {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = cm.activeNetwork ?: return null
            if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
                return null
            val link = cm.getLinkProperties(network) ?: return null
            if (link.linkAddresses.none { local ->
                    val bytes = local.address.address
                    bytes.size == 4 && bytes[0].toInt() == 100 && bytes[1].toInt() in 64..127
                }) return null
            // Split tunnels can exclude this peer. A full-tunnel VPN can also own the default route.
            val route = link.routes.filter { it.matches(origin.address) }
                .maxByOrNull { it.destination.prefixLength } ?: return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                route.type != RouteInfo.RTN_UNICAST) return null
            return network
        }

        internal fun nasRequest(origin: LoganOrigin): Request = Request.Builder()
            .url(origin.root + "api/nas?period=1h")
            .cacheControl(CacheControl.Builder().noStore().noCache().build())
            .get().build()

        private fun nasCall(network: Network, origin: LoganOrigin): Call = OkHttpClient.Builder()
            .socketFactory(network.socketFactory)
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .callTimeout(10, TimeUnit.SECONDS)
            .build().newCall(nasRequest(origin))

        private suspend fun await(call: Call, limit: Long, local: Boolean = false): String =
            suspendCancellableCoroutine { wait ->
                wait.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        wait.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                require(it.request.url == call.request().url && it.priorResponse == null &&
                                    it.cacheResponse == null && !it.isRedirect)
                                if (it.code != 200) throw PanelRejection(when {
                                    it.code == 401 || it.code == 403 ->
                                        if (local) PanelIssue.DEVICE_DENIED else PanelIssue.ACCESS
                                    local -> PanelIssue.NAS_UNREACHABLE
                                    it.code == 404 || it.code == 405 || it.code == 501 -> PanelIssue.UNCONFIGURED
                                    else -> PanelIssue.UNREACHABLE
                                })
                                val body = it.body
                                val mime = body.contentType()
                                require(mime?.type == "application" && mime.subtype == "json")
                                require(body.contentLength() <= limit)
                                val source = body.source()
                                require(!source.request(limit + 1))
                                source.readByteArray().decodeToString(throwOnInvalidSequence = true)
                            }
                        }
                        wait.resumeWith(result)
                    }
                })
            }
    }
}
