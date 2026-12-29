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
    val selective: Boolean = false,
    val mirrorSupported: Boolean = false,
    val mirroring: Boolean = false,
    val preparing: Boolean = false,
    val review: Int = 0,
    val mirrorBound: Boolean = false,
    val mirrorAudio: Boolean? = null,
) {
    val mayRepairSelection get() = selective && state in setOf("off", "active") &&
        !queuePaused && issue.isEmpty() && catalog?.usable == true && catalog.capable &&
        catalog.online && !catalog.busy && audit != null && audit.proof.isNotEmpty() &&
        audit.items.isNotEmpty()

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
            val selective = data.opt("selective") == true
            fun count(field: String) = data.getInt(field).also { require(it in 0..3000) }
            val mirrorSupported = data.opt("mirrorSupported") == true
            val mirrorBound = data.opt("mirrorBound") == true
            val mirrorAudio = data.opt("mirrorAudio") as? Boolean
            val mirroring = data.opt("mirroring") == true
            val preparing = data.opt("preparing") == true
            require(!mirroring || (mirrorSupported && state != "off"))
            require(!preparing || mirroring)
            if (state == "off") return FollowState(state, revision, paused, issue,
                added = if (selective && data.has("added")) count("added") else 0,
                catalog = catalog, audit = audit, selective = selective, mirrorSupported = mirrorSupported,
                mirrorBound = mirrorBound, mirrorAudio = mirrorAudio)
            fun stamp(field: String) = data.getLong(field).also { require(it in 1..253402300799L) }
            return FollowState(state, revision, paused, issue, count("baseline"), stamp("checked"),
                stamp("success"), count("added"), count("skipped"), count("pending"), catalog, audit, selective,
                mirrorSupported, mirroring, preparing, if (data.has("review")) count("review") else 0,
                mirrorBound, mirrorAudio)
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

internal data class BackupItem(
    val key: String, val name: String, val artist: String, val reason: String, val detail: String,
) {
    val eligible get() = when (reason) {
        "missing", "removed" -> detail.isEmpty()
        "failed" -> detail in setOf("unavailable", "storage", "invalid", "timeout", "engine", "unknown")
        else -> false
    }
    override fun toString() = "BackupItem($reason)"

    companion object {
        private val trackKey = Regex("[0-9a-f]{24}")
        fun parse(row: JSONObject): BackupItem {
            fun text(field: String, limit: Int): String {
                val value = row.get(field) as String
                require(value.codePointCount(0, value.length) <= limit)
                return value.filterNot(Char::isISOControl).trim()
            }
            val key = row.get("key") as String
            require(trackKey.matches(key))
            return BackupItem(key, text("name", 80), text("artist", 64),
                row.get("reason") as String, row.get("detail") as String)
        }
    }
}

internal data class BackupAudit(
    val total: Int, val found: Int, val queued: Int, val missing: Int, val failed: Int,
    val removed: Int, val verify: Int, val manual: Int, val deferred: Int, val proof: String,
    val examples: List<String>,
    val items: List<BackupItem> = emptyList(),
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
            val total = count("total")
            val items = if (j.has("items")) {
                val rows = j.getJSONArray("items")
                require(rows.length() == total)
                List(total) { BackupItem.parse(rows.getJSONObject(it)) }
            } else emptyList()
            val result = BackupAudit(total, count("found"), count("queued"), count("missing"),
                count("failed"), count("removed"), count("verify"), count("manual"), count("deferred"),
                proof, examples, items)
            with(result) {
                require(total > 0 && total == found + queued + fill + verify + manual + deferred)
                if (items.isNotEmpty()) {
                    require(items.map { it.key }.toSet().size == total)
                    val counts = items.groupingBy { it.reason }.eachCount()
                    require(counts == mapOf("found" to found, "queued" to queued, "missing" to missing,
                        "failed" to failed, "removed" to removed, "verify" to verify,
                        "manual" to manual, "deferred" to deferred).filterValues { it != 0 })
                }
            }
            return result
        }
    }
}
