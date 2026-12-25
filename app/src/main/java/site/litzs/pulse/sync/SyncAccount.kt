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
    /**
     * Effective server grants for this device. null is the legacy binding whose
     * documented compatibility covers all nine kinds; an explicit empty set grants nothing.
     */
    val serverGrants: Set<String>? = null,
) {
    init {
        require(syncAddress(endpoint) == endpoint && device.matches(deviceId))
        require(vault.matches(Regex("[0-9a-f]{32}")) && token.matches(Regex("[A-Za-z0-9_-]{43}")))
        require(grants.all { (kind, scope) -> kind in syncKinds && scope.isNotEmpty() })
        require(serverGrants == null || serverGrants.all { it in syncKinds })
        SyncCipher(secret)
    }

    fun withAccess(scopes: Map<String, String>, active: Boolean) =
        SyncAccount(endpoint, device, owner, vault, token, secret, scopes.toMap(),
            active && scopes.isNotEmpty(), serverGrants)

    fun withServerGrants(next: Set<String>?) =
        SyncAccount(endpoint, device, owner, vault, token, secret, grants, running, next)

    fun allowsServer(kind: String): Boolean = serverGrants?.contains(kind) ?: true

    fun relay() = HttpsRelay(endpoint, token)
}

internal class SyncDevice(
    val device: String,
    val owner: Boolean,
    val grants: Set<String> = emptySet(),
    val legacy: Boolean = false,
)
internal class SyncInvite(
    val code: String,
    val expires: Long,
    val grants: Set<String> = emptySet(),
)
internal class StagedKey(val endpoint: String, val secret: String)

private const val SYNC_V2_REQUIRED =
    "服务器不支持按设备选择同步授权，请先更新服务器；不会降级为全量授权。"

private fun normalizedSyncGrants(values: Set<String>): Set<String> {
    require(values.all { it in syncKinds })
    return values.toSortedSet()
}

private fun JSONObject.requireV2(): JSONObject {
    if (optInt("v", 0) != 2) throw SyncFault(SYNC_V2_REQUIRED, true)
    return this
}

private fun JSONObject.grantSet(): Set<String> {
    val array = optJSONArray("grants") ?: throw SyncFault(SYNC_V2_REQUIRED, true)
    val values = LinkedHashSet<String>()
    for (i in 0 until array.length()) {
        val value = array.opt(i) as? String ?: throw SyncFault(SYNC_V2_REQUIRED, true)
        if (value !in syncKinds || !values.add(value)) throw SyncFault(SYNC_V2_REQUIRED, true)
    }
    return values
}

private fun grantArray(values: Set<String>) = org.json.JSONArray(values.sorted())

private suspend fun <T> scopedCall(block: suspend () -> T): T = try {
    block()
} catch (e: SyncFault) {
    if (e.stop && e.hint.contains("协议版本")) throw SyncFault(SYNC_V2_REQUIRED, true)
    throw e
}

internal object SyncPairing {
    suspend fun join(
        endpoint: String, code: String, secret: String,
        grants: Set<String> = emptySet(),
        relay: SyncRelay = HttpsRelay(endpoint, null),
    ): SyncAccount = scopedCall {
        val address = syncAddress(endpoint)
        require(code.matches(syncCode))
        val proof = SyncCipher(secret).check()
        // Every v2 pairing, including O-/R-, must select its grants explicitly.
        val requested = normalizedSyncGrants(grants)
        val body = JSONObject().put("v", 2).put("code", code).put("check", proof)
            .put("grants", grantArray(requested))
        val result = relay.post("pair", body).requireV2()
        if (result.grantSet() != requested) {
            throw SyncFault("服务器返回的授权类别与请求不一致，未保存连接。", true)
        }
        val owner = result.get("owner") as Boolean
        require(owner == !code.startsWith("M-"))
        SyncAccount(address, result.get("device") as String, owner, result.get("vault") as String,
            result.get("token") as String, secret, serverGrants = requested)
    }

    suspend fun list(
        account: SyncAccount,
        relay: SyncRelay = account.relay(),
    ): List<SyncDevice> = scopedCall {
        // v2 devices exposes every device's grant tuple. Until the server restricts
        // it to owners, members must not query other devices' permissions.
        require(account.owner)
        val reply = relay.post("devices", JSONObject().put("v", 2)).requireV2()
        val devices = reply.optJSONArray("devices")
            ?: throw SyncFault(SYNC_V2_REQUIRED, true)
        require(devices.length() in 1..256)
        return@scopedCall List(devices.length()) { i ->
            val row = devices.optJSONObject(i) ?: throw SyncFault(SYNC_V2_REQUIRED, true)
            val name = row.optString("device")
            if (!name.matches(deviceId)) throw SyncFault(SYNC_V2_REQUIRED, true)
            val grants = row.grantSet()
            val legacy = row.opt("legacy") as? Boolean ?: throw SyncFault(SYNC_V2_REQUIRED, true)
            if (legacy && grants != syncKinds.keys) throw SyncFault(SYNC_V2_REQUIRED, true)
            SyncDevice(name, row.get("owner") as Boolean, grants, legacy)
        }.also { rows ->
            require(rows.map { it.device }.distinct().size == rows.size)
            require(rows.any { it.device == account.device && it.owner == account.owner })
        }
    }

    suspend fun invite(
        account: SyncAccount,
        grants: Set<String>,
        relay: SyncRelay = account.relay(),
    ): SyncInvite = scopedCall {
        require(account.owner)
        val requested = normalizedSyncGrants(grants)
        val json = relay.post(
            "invite",
            JSONObject().put("v", 2).put("grants", grantArray(requested)),
        ).requireV2()
        if (json.grantSet() != requested) {
            throw SyncFault("服务器返回的邀请授权类别与请求不一致，未展示邀请码。", true)
        }
        val code = json.get("code") as String
        val ends = json.number("expires")
        require(code.startsWith("M-") && code.matches(syncCode) && ends > System.currentTimeMillis() / 1000)
        return@scopedCall SyncInvite(code, ends, requested)
    }

    /**
     * Read current device grant row from v2 devices. Owners receive all rows and
     * members only their own row. Legacy rows keep nine-kind compatibility; a
     * non-legacy row with missing grants fails closed as empty.
     */
    suspend fun selfDevice(
        account: SyncAccount,
        relay: SyncRelay = account.relay(),
    ): SyncDevice = scopedCall {
        val reply = relay.post("devices", JSONObject().put("v", 2)).requireV2()
        val array = reply.optJSONArray("devices") ?: throw SyncFault(SYNC_V2_REQUIRED, true)
        if (array.length() !in 1..256) throw SyncFault(SYNC_V2_REQUIRED, true)
        val rows = ArrayList<SyncDevice>(array.length())
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: throw SyncFault(SYNC_V2_REQUIRED, true)
            val name = row.optString("device")
            if (!name.matches(deviceId)) throw SyncFault(SYNC_V2_REQUIRED, true)
            val owner = row.opt("owner") as? Boolean ?: throw SyncFault(SYNC_V2_REQUIRED, true)
            val legacy = row.opt("legacy") as? Boolean ?: false
            val raw = row.optJSONArray("grants")
            val values = LinkedHashSet<String>()
            if (raw != null) {
                for (j in 0 until raw.length()) {
                    val value = raw.opt(j) as? String ?: throw SyncFault(SYNC_V2_REQUIRED, true)
                    if (value !in syncKinds || !values.add(value)) {
                        throw SyncFault(SYNC_V2_REQUIRED, true)
                    }
                }
            }
            rows += SyncDevice(name, owner, values, legacy)
        }
        if (rows.map { it.device }.distinct().size != rows.size) {
            throw SyncFault(SYNC_V2_REQUIRED, true)
        }
        val self = rows.singleOrNull { it.device == account.device }
            ?: throw SyncFault(SYNC_V2_REQUIRED, true)
        if (self.owner != account.owner) throw SyncFault(SYNC_V2_REQUIRED, true)
        if (!account.owner && rows.any { it.device != account.device }) {
            throw SyncFault(SYNC_V2_REQUIRED, true)
        }
        self
    }

    suspend fun cancel(
        account: SyncAccount,
        relay: SyncRelay = account.relay(),
    ): Boolean = scopedCall {
        require(account.owner)
        val json = relay.post("cancel", JSONObject().put("v", 2)).requireV2()
        json.get("cancelled") as? Boolean ?: throw SyncFault(SYNC_V2_REQUIRED, true)
    }

    suspend fun revoke(
        account: SyncAccount,
        target: String,
        relay: SyncRelay = account.relay(),
    ): Boolean = scopedCall {
        require((account.owner || target == account.device) && target.matches(deviceId))
        val json = relay.post(
            "revoke",
            JSONObject().put("v", 2).put("device", target),
        ).requireV2()
        if (json.optString("device") != target) throw SyncFault(SYNC_V2_REQUIRED, true)
        json.get("revoked") as? Boolean ?: throw SyncFault(SYNC_V2_REQUIRED, true)
    }
}

internal class SyncAccountStore(context: Context) {
    private val local = LocalSecret(context, "sync-session-v1")
    private val staging = LocalSecret(context, "sync-recovery-v1")

    fun load(): SyncAccount? {
        val raw = JSONObject(local.load() ?: return null)
        val approvals = raw.getJSONObject("grants")
        val grants = approvals.keys().asSequence().associateWith { approvals.get(it) as String }
        val serverGrants = if (raw.has("serverGrants") && !raw.isNull("serverGrants")) {
            val array = raw.optJSONArray("serverGrants")
                ?: throw IllegalArgumentException("serverGrants")
            LinkedHashSet<String>().also { values ->
                for (i in 0 until array.length()) {
                    val value = array.opt(i) as? String ?: throw IllegalArgumentException("serverGrants")
                    require(value in syncKinds && values.add(value))
                }
            }
        } else null
        return SyncAccount(
            raw.get("base") as String, raw.get("device") as String, raw.get("owner") as Boolean,
            raw.get("vault") as String, raw.get("token") as String, raw.get("secret") as String,
            grants, raw.get("running") as Boolean, serverGrants,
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
                .put("grants", JSONObject(it.grants)).put("running", it.running)
                .also { obj ->
                    it.serverGrants?.let { values ->
                        obj.put("serverGrants", org.json.JSONArray(values.sorted()))
                    }
                }.toString()
        })
    }

    fun clearStaged() = staging.save(null)
}
