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
            if (state == "off") return FollowState(state, revision, paused, issue)
            fun count(field: String) = data.getInt(field).also { require(it in 0..3000) }
            fun stamp(field: String) = data.getLong(field).also { require(it in 1..253402300799L) }
            return FollowState(state, revision, paused, issue, count("baseline"), stamp("checked"),
                stamp("success"), count("added"), count("skipped"), count("pending"))
        }
    }
}
