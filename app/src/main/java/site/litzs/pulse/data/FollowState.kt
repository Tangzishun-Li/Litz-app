package site.litzs.pulse.data

import org.json.JSONObject

/** No provider credentials, NAS identifiers or raw error messages in the UI state. */
internal data class FollowState(
    val state: String,
    val revision: String? = null,
    val queuePaused: Boolean = false,
    val issue: String = "",
    val baseline: Int = 0,
    val checked: Long = 0,
    val success: Long = 0,
    val added: Int = 0,
    val skipped: Int = 0,
    val pending: Int = 0,
    val catalog: BackupCatalog? = null,
    val audit: BackupAudit? = null,
) {
    companion object {
        fun parse(data: JSONObject): FollowState {
            val state = data.getString("state")
            if (state == "authorize" || state == "pair") return FollowState(state)
            require(state in setOf("off", "active", "paused"))
            val revision = data.getString("revision")
            require(revision.matches(Regex("[0-9a-f]{32}")))
            val paused = data.getBoolean("queuePaused")
            val issue = data.optString("issue")
            require(issue in setOf("", "account", "playlist_size", "incomplete", "unavailable"))
            val catalog = data.optJSONObject("catalog")?.let { BackupCatalog.parse(it) }
            val audit = data.optJSONObject("audit")?.let { BackupAudit.parse(it) }
            if (state == "off") return FollowState(state, revision, paused, issue, catalog = catalog, audit = audit)
            fun count(field: String) = data.getInt(field).also { require(it in 0..3000) }
            fun stamp(field: String) = data.getLong(field).also { require(it in 1..253402300799L) }
            return FollowState(state, revision, paused, issue, count("baseline"), stamp("checked"),
                stamp("success"), count("added"), count("skipped"), count("pending"), catalog, audit)
        }
    }
}

internal data class BackupCatalog(
    val state: String, val usable: Boolean, val updated: Long, val received: Int, val detail: String,
    val capable: Boolean, val online: Boolean, val skipped: Int, val truncated: Boolean,
) {
    val busy get() = state == "pending" || state == "scanning"

    companion object {
        fun parse(j: JSONObject): BackupCatalog {
            val state = j.getString("state")
            require(state in setOf("idle", "pending", "scanning", "failed"))
            return BackupCatalog(state, j.getBoolean("usable"),
                j.getLong("updated").also { require(it in 0..253402300799L) },
                j.getInt("received").also { require(it in 0..20000) }, j.optString("detail"),
                j.getBoolean("capable"), j.getBoolean("online"),
                j.getInt("skipped").also { require(it in 0..10000000) }, j.getBoolean("truncated"))
        }
    }
}

internal data class BackupAudit(
    val total: Int, val found: Int, val queued: Int, val missing: Int, val failed: Int,
    val removed: Int, val verify: Int, val manual: Int, val deferred: Int, val proof: String,
    val examples: List<String>,
) {
    val fill get() = missing + failed + removed

    companion object {
        fun parse(j: JSONObject): BackupAudit {
            fun count(field: String) = j.getInt(field).also { require(it in 0..3000) }
            val proof = j.getString("proof")
            require(proof.isEmpty() || proof.matches(Regex("[a-f0-9]{32}")))
            val list = j.getJSONArray("examples")
            require(list.length() <= 6)
            val examples = List(list.length()) { index ->
                val row = list.getJSONObject(index)
                val reason = when (row.getString("reason")) {
                    "failed" -> "失败"
                    "removed" -> "未找到原文件"
                    "verify" -> "待复查"
                    "manual" -> "需确认"
                    else -> "未找到"
                }
                val artist = row.optString("artist").take(64)
                reason + "  ·  " + row.getString("name").take(80) + if (artist.isBlank()) "" else " — " + artist
            }
            val result = BackupAudit(count("total"), count("found"), count("queued"), count("missing"),
                count("failed"), count("removed"), count("verify"), count("manual"), count("deferred"),
                proof, examples)
            with(result) {
                require(total > 0 && total == found + queued + fill + verify + manual + deferred)
            }
            return result
        }
    }
}
