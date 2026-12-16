package site.litzs.pulse.reader.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.compose.runtime.*
import java.net.Inet4Address
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import site.litzs.pulse.reader.NativePage

internal class ReadingCast {
    var showing by mutableStateOf(false)
    var start by mutableStateOf(false)
    var controls by mutableStateOf(true)
    var issue by mutableStateOf("")
    var server by mutableStateOf<PageLink?>(null)
    var active by mutableStateOf(false)
    var nativePage by mutableStateOf<NativePage?>(null)
    var request = 0L
    var web by mutableStateOf<WebPage?>(null)
    data class WebPage(val section: Int, val cfi: String, val body: String, val pictures: List<String>)

    fun open() {
        issue = ""
        showing = true
    }

    fun stop() {
        server?.close()
        server = null
        active = false
        showing = false
        start = false
        web = null
        request++
    }
}

// Listen for a physical Wi-Fi or ethernet link, even when the default route is a VPN.
// Unregister as soon as the cast sheet and its session are closed.
internal fun readingLinks(context: Context): Flow<ReadingAddress?> = callbackFlow {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    if (cm == null) { trySend(null); close(); return@callbackFlow }
    val filter = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
    val observer = object : ConnectivityManager.NetworkCallback() {
        private val networks = linkedMapOf<Network, ReadingAddress>()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val link = linkProperties.linkAddresses.firstOrNull {
                val ip = it.address
                ip is Inet4Address && ip.isSiteLocalAddress && it.prefixLength in 8..32
            }
            if (link == null) networks.remove(network)
            else networks[network] = ReadingAddress(link.address as Inet4Address, link.prefixLength, network.networkHandle)
            trySend(networks.values.firstOrNull())
        }
        override fun onLost(network: Network) {
            networks.remove(network)
            trySend(networks.values.firstOrNull())
        }
    }
    try {
        cm.registerNetworkCallback(filter, observer)
    } catch (_: RuntimeException) {
        trySend(null)
        close()
        return@callbackFlow
    }
    awaitClose { runCatching { cm.unregisterNetworkCallback(observer) } }
}.distinctUntilChanged()
