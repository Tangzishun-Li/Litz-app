package site.litzs.pulse.sync

import android.content.Context
import org.json.JSONObject
import site.litzs.pulse.data.LocalSecret

internal val syncCode = Regex("[OMR]-[A-Z2-7]{26}")
private val deviceId = Regex("[0-9a-f]{16}")

internal class SyncAccount(
    val endpoint: String,
    val device: String,
    val owner: Boolean,
    val vault: String,
    val token: String,
    val secret: String,
    /** Scope is opaque and local to this installation. No permission carries across a change of account. */
    val grants: Map<String, String> = emptyMap(),
    val running: Boolean = false,
) {
    init {
        require(syncAddress(endpoint) == endpoint && device.matches(deviceId))
        require(vault.matches(Regex("[0-9a-f]{32}")) && token.matches(Regex("[A-Za-z0-9_-]{43}")))
        require(grants.all { (kind, scope) -> kind in syncKinds && scope.isNotEmpty() })
        SyncCipher(secret)
    }

    fun withAccess(scopes: Map<String, String>, active: Boolean) =
        SyncAccount(endpoint, device, owner, vault, token, secret, scopes.toMap(), active && scopes.isNotEmpty())

    fun relay() = HttpsRelay(endpoint, token)
}

internal class SyncDevice(val device: String, val owner: Boolean)
internal class SyncInvite(val code: String, val expires: Long)
internal class StagedKey(val endpoint: String, val secret: String)

internal object SyncPairing {
    suspend fun join(
        endpoint: String, code: String, secret: String,
        relay: SyncRelay = HttpsRelay(endpoint, null),
    ): SyncAccount {
        val address = syncAddress(endpoint)
        require(code.matches(syncCode))
        val proof = SyncCipher(secret).check()
        val body = JSONObject().put("code", code).put("check", proof)
        val result = relay.post("pair", body)
        val owner = result.get("owner") as Boolean
        require(owner == !code.startsWith("M-"))
        return SyncAccount(address, result.get("device") as String, owner, result.get("vault") as String,
            result.get("token") as String, secret)
    }

    suspend fun list(account: SyncAccount): List<SyncDevice> {
        val devices = account.relay().post("devices", JSONObject()).getJSONArray("devices")
        require(devices.length() in 1..256)
        return List(devices.length()) { i ->
            val row = devices.getJSONObject(i)
            val name = row.get("device") as String
            require(name.matches(deviceId))
            SyncDevice(name, row.get("owner") as Boolean)
        }.also { rows ->
            require(rows.map { it.device }.distinct().size == rows.size)
            require(rows.any { it.device == account.device && it.owner == account.owner })
        }
    }

    suspend fun invite(account: SyncAccount): SyncInvite {
        require(account.owner)
        val json = account.relay().post("invite", JSONObject())
        val code = json.get("code") as String
        val ends = json.number("expires")
        require(code.startsWith("M-") && code.matches(syncCode) && ends > System.currentTimeMillis() / 1000)
        return SyncInvite(code, ends)
    }

    suspend fun revoke(account: SyncAccount, target: String) {
        require((account.owner || target == account.device) && target.matches(deviceId))
        account.relay().post("revoke", JSONObject().put("device", target))
    }
}

internal class SyncAccountStore(context: Context) {
    private val local = LocalSecret(context, "sync-session-v1")
    private val staging = LocalSecret(context, "sync-recovery-v1")

    fun load(): SyncAccount? {
        val raw = JSONObject(local.load() ?: return null)
        val approvals = raw.getJSONObject("grants")
        val grants = approvals.keys().asSequence().associateWith { approvals.get(it) as String }
        return SyncAccount(
            raw.get("base") as String, raw.get("device") as String, raw.get("owner") as Boolean,
            raw.get("vault") as String, raw.get("token") as String, raw.get("secret") as String,
            grants, raw.get("running") as Boolean,
        )
    }

    // Persist the initial owner key BEFORE exchanging the one-shot code. If the confirmation
    // is lost, the operator's recovery code can still prove possession of this exact key.
    fun prepare(endpoint: String): String {
        val base = syncAddress(endpoint)
        val old = staging.load()?.let { JSONObject(it) }
        if (old != null) {
            if (old.get("base") != base) throw SyncFault("另一地址有待恢复密钥。请先保管好原密钥再清除。")
            return old.get("secret") as String
        }
        val key = SyncCipher.generate()
        staging.save(JSONObject().put("base", base).put("secret", key).toString())
        return key
    }

    fun staged(): StagedKey? = staging.load()?.let {
        val old = JSONObject(it)
        StagedKey(old.get("base") as String, old.get("secret") as String)
    }

    fun save(account: SyncAccount?) {
        local.save(account?.let {
            JSONObject().put("base", it.endpoint).put("device", it.device).put("owner", it.owner)
                .put("vault", it.vault).put("token", it.token).put("secret", it.secret)
                .put("grants", JSONObject(it.grants)).put("running", it.running).toString()
        })
    }

    fun clearStaged() = staging.save(null)
}
