package site.litzs.pulse.data

import android.content.Context
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Only a playback endpoint and its own credentials. Never serialize a device
 * identity, an edit grant, pairing history or general application preferences. */
internal class MusicSetupCode private constructor(
    private val relay: NasProfile?,
    private val home: NasProfile?,
) {
    val relayAddress get() = relay?.url?.toString()?.trimEnd('/')
    val homeAddress get() = home?.url?.toString()?.trimEnd('/')
    val localHttp get() = home?.url?.isHttps == false
    val method get() = (relay ?: requireNotNull(home)).token()
    val hasBoth get() = relay != null && home != null

    /** The calling screen provides a separate confirmation for a plain LAN
     * endpoint. A QR cannot silently opt in to HTTP, pairing or write access. */
    suspend fun install(
        c: Context,
        includeHome: Boolean,
        revision: Long,
        verify: suspend (NasProfile) -> Unit = { NasMusic(it).verify() },
    ): NasProfile = withContext(Dispatchers.IO) {
        require(relay != null || !localHttp || includeHome)
        val targets = listOfNotNull(relay, home?.takeIf { includeHome || relay == null })
        check(targets.isNotEmpty())
        check(Part.MUSIC.enabled(c))
        MusicRoutes.ensureNetwork(c)
        for (p in targets) {
            ensureActive()
            if (NasAccess.changes.value != revision) throw NasError("连接已变动，请重新扫码")
            if (p.mode == NasRoute.HOME && !p.url.isHttps && !MusicRoutes.wifi(c))
                throw NasError("请先连接可信家庭网络，或只保存服务器中转")
            verify(p)
        }
        ensureActive()
        check(Part.MUSIC.enabled(c))
        NasAccess.installVerified(c, targets, revision)
    }

    companion object {
        private const val HEADER = "LITZ-MUSIC/1|"
        private val safe = Regex("[A-Za-z0-9_-]*")
        private fun unpack(value: String): String {
            require(safe.matches(value))
            val bytes = Base64.getUrlDecoder().decode(value)
            return try {
                require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value)
                bytes.decodeToString(throwOnInvalidSequence = true)
            } finally { bytes.fill(0) }
        }

        // Fail closed, without exposing QR contents in exceptions or UI errors.
        fun decode(raw: String): MusicSetupCode? {
            if (raw.length !in 20..2200 || !raw.startsWith(HEADER)) return null
            return try {
                val fields = raw.substring(HEADER.length).split('|', limit = 6)
                require(fields.size == 5)
                val (edge, lan, user, key, gate) = fields.map(::unpack)
                require(edge.isNotEmpty() || lan.isNotEmpty())
                require(user == user.trim() && key.isNotBlank())
                require(edge.isNotEmpty() == gate.isNotEmpty())
                fun profile(address: String, route: NasRoute): NasProfile? {
                    if (address.isEmpty()) return null
                    require(address.startsWith("https://") || address.startsWith("http://"))
                    require(address.none { it.isWhitespace() || it.isISOControl() || it in '\u202a'..'\u202e' })
                    val isHttp = address.startsWith("http://")
                    val p = NasProfile(route, address, user, key,
                        if (route == NasRoute.RELAY) gate else "", route == NasRoute.HOME && isHttp)
                    // Display exactly the destination that will receive the request.
                    require(p.url.toString().trimEnd('/') == address.trimEnd('/'))
                    return p
                }
                MusicSetupCode(profile(edge, NasRoute.RELAY), profile(lan, NasRoute.HOME))
            } catch (_: Exception) { null }
        }
    }
}
