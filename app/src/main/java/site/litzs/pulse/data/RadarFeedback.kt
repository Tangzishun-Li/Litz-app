package site.litzs.pulse.data

import android.content.Context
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

internal class RadarProfile(val version: String, val levels: Map<String, Int>, val suggested: String) {
    override fun toString() = "RadarProfile(private)"
}

internal class RadarVote(
    val base: RadarProfile, val topic: String, val rating: Int? = null, val signal: String? = null,
) {
    val id = UUID.randomUUID().toString()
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
    override fun toString() = "RadarVote(private)"
}

internal class RadarChanged : Exception()
internal class RadarNotPaired : Exception()

/** A single, foreground-only reader session. No open/click history, account URLs or draft notes. */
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

    suspend fun submit(vote: RadarVote? = null): RadarProfile = withContext(Dispatchers.IO) {
        require(TopicSources.repo(repo) == repo)
        if (owner == null || !revisionPattern.matches(owner) || !BriefSource.isGatewayAccount(app, account))
            throw RadarNotPaired()
        checkActive()
        val profile = pairing ?: SettingsRepository(app).current().pairing ?: throw RadarNotPaired()
        val request = JSONObject().put("account", owner).put("repo", repo)
            .put("action", if (vote == null) "read" else "rate")
        if (vote != null) {
            request.put("version", vote.base.version).put("eventId", vote.id).put("topic", vote.topic)
            if (vote.rating != null) request.put("rating", vote.rating) else request.put("signal", vote.signal)
        }
        val raw = RssRequests.radar(app, profile, ticket, request, transport, ::checkActive)
        val result = decodeRadarProfile(JSONObject(raw), owner, repo, vote)
        checkActive()
        result
    }
}

internal fun decodeRadarProfile(data: JSONObject, owner: String, repo: String, vote: RadarVote?): RadarProfile {
    require(data.get("schema") == 1 && data.get("account") == owner && data.get("repo") == repo)
    val version = data.get("version") as String
    require(revisionPattern.matches(version))
    val topics = data.getJSONObject("levels")
    require(topics.length() in 1..64)
    val levels = topics.keys().asSequence().associateWith { name ->
        require(name.length in 1..64 && name.isNotBlank() && name == name.trim() && name.none { it.isISOControl() })
        (topics.get(name) as Int).also { require(it in 1..10) }
    }
    val suggested = data.get("suggested") as String
    require(suggested.isEmpty() || suggested in levels)
    if (vote != null) {
        require(version != vote.base.version && data.get("eventId") == vote.id && data.get("topic") == vote.topic)
        require(data.get("previous") == vote.previous && data.get("rating") == vote.expected)
        require(levels == vote.base.levels + (vote.topic to vote.expected))
    } else require(!data.has("eventId") && !data.has("rating") && !data.has("previous") && !data.has("topic"))
    return RadarProfile(version, levels, suggested)
}
