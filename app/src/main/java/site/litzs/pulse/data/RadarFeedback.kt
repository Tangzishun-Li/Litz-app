package site.litzs.pulse.data

import android.content.Context
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import org.json.JSONObject
import site.litzs.pulse.interests.InterestVault
import site.litzs.pulse.interests.TopicSources
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.widget.SourceSchedule

private val revisionPattern = Regex("[0-9a-f]{64}")
internal const val MAX_RADAR_CHANGES = 8
internal const val MAX_RADAR_NOTE = 240

internal class RadarProfile(
    val version: String, val levels: Map<String, Int>, val suggested: String, val feedbackV2: Boolean = false,
) {
    override fun toString() = "RadarProfile(private)"
}

/** Keep the same id, version and payload until a signed-in user explicitly starts over. */
internal sealed class RadarEvent(val base: RadarProfile) {
    val id = UUID.randomUUID().toString()
    final override fun toString() = "RadarEvent(private)"
}

internal class RadarVote(
    base: RadarProfile, val topic: String, val rating: Int? = null, val signal: String? = null,
) : RadarEvent(base) {
    val previous = base.levels.getValue(topic)
    val expected = when (signal) {
        null -> requireNotNull(rating)
        "like" -> previous + 1
        "dislike" -> previous - 1
        else -> throw IllegalArgumentException()
    }
    init {
        require((rating == null) != (signal == null) && expected in 1..10 && previous != expected)
    }
}

// Python's isprintable() excludes Unicode categories C and Z except the ordinary space.
private val nonPrinting = Regex("""(?! )[\p{C}\p{Z}]""")
internal fun validRadarNote(value: String): Boolean =
    value.codePointCount(0, value.length) <= MAX_RADAR_NOTE && !nonPrinting.containsMatchIn(value.replace('\n', ' '))

internal class RadarBatch(base: RadarProfile, changes: Map<String, Int>, note: String) : RadarEvent(base) {
    val changes = changes.toMap()
    val note = note.trim()
    init {
        require(base.feedbackV2 && this.changes.size <= MAX_RADAR_CHANGES && validRadarNote(this.note))
        require(this.changes.isNotEmpty() || this.note.isNotEmpty())
        require(this.changes.all { (name, score) ->
            name in base.levels && score in 1..10 && score != base.levels[name]
        })
    }

    fun noteDigest() = if (note.isEmpty()) "" else MessageDigest.getInstance("SHA-256")
        .digest(note.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

internal class RadarChanged : Exception()
internal class RadarNotPaired : Exception()
internal class RadarTooLarge : Exception()

/** A foreground-only reader session. Never include click history, account URLs or private project notes. */
internal class RadarFeedback(
    context: Context, private val account: String, private val repo: String,
    private val pairing: Pairing? = null, private val transport: Call.Factory? = null,
) {
    private val app = context.applicationContext
    private val owner = SourceSchedule.account(app)
    private val binding = SourceSchedule.bindingRevision.value
    private val selection = ReaderSchedule.accountsChanged.value
    private val service = ServiceProfile.revision.value
    private val space = InterestVault.spaceRevision.value
    private val ticket = RssRequests.reading.generation.value

    private fun checkActive() {
        if (!RssRequests.reading.active(app, ticket) || !Part.INTERESTS.enabled(app) ||
            selection != ReaderSchedule.accountsChanged.value || binding != SourceSchedule.bindingRevision.value ||
            service != ServiceProfile.revision.value || space != InterestVault.spaceRevision.value ||
            SourceSchedule.account(app) != owner || !BriefSource.isCurrentAccount(app, account) ||
            !BriefSource.isGatewayAccount(app, account)) throw RadarChanged()
    }

    suspend fun submit(vote: RadarEvent? = null): RadarProfile = withContext(Dispatchers.IO) {
        require(TopicSources.repo(repo) == repo)
        if (owner == null || !revisionPattern.matches(owner) || !BriefSource.isGatewayAccount(app, account))
            throw RadarNotPaired()
        checkActive()
        val profile = pairing ?: SettingsRepository(app).current().pairing ?: throw RadarNotPaired()
        val request = JSONObject().put("account", owner).put("repo", repo)
        if (vote != null) request.put("version", vote.base.version).put("eventId", vote.id)
        when (vote) {
            null -> request.put("action", "read")
            is RadarVote -> {
                request.put("action", "rate").put("topic", vote.topic)
                if (vote.rating != null) request.put("rating", vote.rating) else request.put("signal", vote.signal)
            }
            is RadarBatch -> {
                request.put("action", "feedback").put("changes", JSONObject(vote.changes))
                if (vote.note.isNotEmpty()) request.put("note", vote.note)
            }
        }
        if (request.toString().toByteArray(Charsets.UTF_8).size > 4096) throw RadarTooLarge()
        val raw = RssRequests.radar(app, profile, ticket, request, transport, ::checkActive)
        val result = decodeRadarProfile(JSONObject(raw), owner, repo, vote)
        checkActive()
        result
    }
}

private fun readLevels(topics: JSONObject, size: IntRange): Map<String, Int> {
    require(topics.length() in size)
    return topics.keys().asSequence().associateWith { name ->
        require(name.codePointCount(0, name.length) in 1..64 && name == name.trim() && !nonPrinting.containsMatchIn(name))
        (topics.get(name) as Int).also { require(it in 1..10) }
    }
}

internal fun decodeRadarProfile(data: JSONObject, owner: String, repo: String, vote: RadarEvent?): RadarProfile {
    require(data.get("schema") == 1 && data.get("account") == owner && data.get("repo") == repo)
    val version = data.get("version") as String
    require(revisionPattern.matches(version))
    val levels = readLevels(data.getJSONObject("levels"), 1..64)
    val suggested = data.get("suggested") as String
    require(suggested.isEmpty() || suggested in levels)
    val feedbackV2 = data.has("feedbackV2") && (data.get("feedbackV2") as Boolean)
    require(!data.has("note"))
    if (vote !is RadarVote) require(!data.has("rating") && !data.has("previous") && !data.has("topic"))
    if (vote !is RadarBatch) require(!data.has("changes") && !data.has("previousLevels") && !data.has("noteSha256"))
    if (vote != null) require(version != vote.base.version && data.get("eventId") == vote.id)
    when (vote) {
        null -> require(!data.has("eventId"))
        is RadarVote -> {
            require(data.get("topic") == vote.topic && data.get("previous") == vote.previous && data.get("rating") == vote.expected)
            require(levels == vote.base.levels + (vote.topic to vote.expected))
        }
        is RadarBatch -> {
            val count = vote.changes.size
            require(feedbackV2 && data.get("noteSha256") == vote.noteDigest())
            require(readLevels(data.getJSONObject("changes"), count..count) == vote.changes)
            require(readLevels(data.getJSONObject("previousLevels"), count..count) ==
                vote.base.levels.filterKeys { it in vote.changes })
            require(levels == vote.base.levels + vote.changes)
        }
    }
    return RadarProfile(version, levels, suggested, feedbackV2)
}
