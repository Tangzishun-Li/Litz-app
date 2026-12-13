package site.litzs.pulse.data

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal data class RecoveredProfile(
    val routes: ServiceRoutes,
    val labels: Map<String, String>,
    val defaults: Map<String, String>,
) {
    companion object {
        private fun text(obj: JSONObject?, key: String, max: Int): String? =
            (obj?.opt(key) as? String)?.trim()?.takeIf { value ->
                value.length in 1..max && value.none { it.isISOControl() || it in '\u202a'..'\u202e' }
            }

        fun labels(obj: JSONObject?): Map<String, String> = listOf("pc","linux","windows","seoul")
            .mapNotNull { k -> text(obj, k, 48)?.let { k to it } }.toMap()

        /** Never accept a replacement monitor, a redirect, or an arbitrary settings object. */
        fun read(hub: String, fetch: (ServiceRoutes, Boolean) -> JSONObject): RecoveredProfile {
            val original = ServiceRoutes.from(hub)
            require(original.hub == hub)
            val a = fetch(original, false)
            require(a.optInt("version") == 1)
            val service = ServiceRoutes.from(hub, ServiceRoutes.endpoint(a.getString("edge")))
            val b = fetch(service, true)
            require(b.optInt("version") == 1 && ServiceRoutes.endpoint(b.getString("hub")) == hub)
            val values = b.optJSONObject("defaults")
            val defaults = buildMap {
                text(values, "pc", 64)?.let { put("pc", it) }
                text(values, "blog", 1024)?.let { value ->
                    runCatching { ServiceRoutes.endpoint(value) }.getOrNull()?.let { put("blog", it) }
                }
                text(values, "relay", 1024)?.let { value ->
                    val parsed = value.replaceFirst(Regex("^ws(s?)://"),"http$1://").toHttpUrlOrNull()
                    if ((value.startsWith("ws://") || value.startsWith("wss://")) && parsed != null &&
                        parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.fragment == null &&
                        parsed.query == null && value.none { it.isWhitespace() || it == '\\' || it == '@' })
                        put("relay", value)
                }
            }
            return RecoveredProfile(service, labels(b.optJSONObject("labels")), defaults)
        }
    }
}

/** A missing route is recoverable. It never invalidates a local binding or blocks the library. */
internal object ConnectionRecovery {
    private val mutex = Mutex()
    private var nextAttempt = 0L
    val busy = MutableStateFlow(false)

    suspend fun restore(
        repo: SettingsRepository,
        manual: Boolean = false,
        fetch: (ServiceRoutes, Boolean) -> JSONObject = PhoneIdentity::profile,
    ): Boolean {
        if (ServiceProfile.routes.ready) return true
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (ServiceProfile.routes.ready) return@withLock true
                if (!manual && SystemClock.elapsedRealtime() < nextAttempt) return@withLock false
                try {
                    val saved = repo.current().pairing ?: return@withLock false
                    if (saved.token != "device-signature" || !repo.registered()) return@withLock false
                    busy.value = true
                    val profile = RecoveredProfile.read(saved.url, fetch)
                    if (repo.current().pairing != saved || !repo.registered()) return@withLock false
                    ServiceProfile.recover(profile)
                    nextAttempt = 0L
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Avoid a retry storm when the phone is offline. The user can retry immediately.
                    nextAttempt = SystemClock.elapsedRealtime() + 45_000
                    false
                } finally {
                    busy.value = false
                }
            }
        }
    }
}
