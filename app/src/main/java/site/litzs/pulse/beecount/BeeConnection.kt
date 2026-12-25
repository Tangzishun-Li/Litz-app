package site.litzs.pulse.beecount

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** The optional browser URL and the only endpoint authorized to receive a PAT are separate. */
internal class BeeConnection private constructor(
    val service: String,
    val endpoint: HttpUrl,
    val privateRoute: BeePrivateRoute?,
    val customWebsite: String,
    val web: HttpUrl?,
    val token: String,
    val identity: String,
) {
    companion object {
        private fun https(address: String, reason: BeeProblem, root: Boolean): HttpUrl {
            val raw = address.trim()
            beeCheck(raw.length in 9..1024 && raw.startsWith("https://", true) &&
                raw.none { it.isWhitespace() || it.isISOControl() || it in "\\?#@%|" } &&
                !raw.contains("bcmcp_", ignoreCase = true) &&
                raw.drop(8).substringBefore('/').isNotEmpty() &&
                raw.split('/').none { it == ".." || it == "." }, reason)
            val path = if (root) raw.trimEnd('/').removeSuffix("/api/v1/mcp").trimEnd('/') + "/" else raw
            val url = path.toHttpUrlOrNull() ?: throw BeeFailure(reason)
            beeCheck(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null && '%' !in url.encodedPath &&
                url.toString().length <= 1024, reason)
            return url
        }

        // When the API is behind a login gateway the user can still open their own web console.
        // Never use Location, response data, a bearer token or a private address as a fallback.
        fun browser(address: String, website: String): HttpUrl? = when {
            website.isNotBlank() -> https(website, BeeProblem.WEBSITE, root = false)
            address.trim().startsWith("https://", true) -> https(address, BeeProblem.ADDRESS, root = true)
            else -> null
        }

        fun of(
            address: String, token: String, website: String = "", identity: String = UUID.randomUUID().toString(),
        ): BeeConnection {
            val direct = if (address.trim().startsWith("LITZBEE", true) || '|' in address)
                BeePrivateRoute.parse(address) else null
            val base = if (direct == null) https(address, BeeProblem.ADDRESS, root = true) else null
            val web = browser(address, website)
            val endpoint = direct?.endpoint ?: checkNotNull(base).newBuilder().addPathSegments("api/v1/mcp").build()
            beeCheck(token.startsWith("bcmcp_") && token.length in 14..1024 &&
                token.all { it.code in 33..126 }, BeeProblem.TOKEN)
            return BeeConnection(base?.toString() ?: address, endpoint, direct,
                if (website.isBlank()) "" else checkNotNull(web).toString(), web, token, identity)
        }
    }
}

/** Minimal encrypted recovery marker, never a queue of replayable writes. */
internal data class Pending(
    val key: String, val ledgerId: String, val ledgerTitle: String, val currency: String,
    val kind: EntryType, val amount: String, val instant: Instant, val zone: ZoneId = ZoneOffset.UTC,
    val ownerId: String? = null,
    val operation: String = "",
) {
    constructor(preview: Preview) : this(
        preview.key, preview.ledger.id, preview.ledger.name, preview.ledger.currency,
        preview.draft.type, preview.amount.toPlainString(), preview.instant, preview.zone,
        requireNotNull(preview.ledger.ownerId),
    )

    fun vaultJson(): JSONObject = JSONObject()
        .put("key", key).put("ledger", ledgerId).put("title", ledgerTitle)
        .put("kind", kind.name).put("currency", currency).put("amount", amount)
        .put("time", instant.toString()).put("zone", zone.id).put("owner_user_id", ownerId)
        .put("operation", operation)

    companion object {
        // An older marker is still a write lock. Never infer the original owner from a fresh response.
        fun fromVault(data: JSONObject) = Pending(
            data.getString("key"), data.getString("ledger"), data.getString("title"), data.getString("currency"),
            EntryType.valueOf(data.getString("kind")), data.getString("amount"), Instant.parse(data.getString("time")),
            ZoneId.of(data.optString("zone", "Z")), data.ownerId(), data.optString("operation", ""),
        )
    }
}

internal class SavedBee(val connection: BeeConnection, val pending: Pending? = null)

internal interface BeeStore {
    suspend fun read(): SavedBee?
    suspend fun replace(connection: BeeConnection)
    suspend fun lock(connection: BeeConnection, pending: Pending)
    suspend fun resolve(connection: BeeConnection, key: String)
    suspend fun remove()
}

internal class BeeLease(private val enabled: () -> Boolean) {
    @Volatile private var stopped = false
    private val calls = mutableSetOf<Call>()

    fun checkActive() = beeCheck(!stopped && enabled(), BeeProblem.STOPPED)

    @Synchronized
    fun attach(call: Call) {
        checkActive()
        calls.add(call)
    }

    @Synchronized
    fun detach(call: Call) {
        calls.remove(call)
    }

    @Synchronized
    fun cancel() {
        stopped = true
        calls.forEach { it.cancel() }
        calls.clear()
    }
}
