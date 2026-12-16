// Adapted from Read You · Litz ReaderCompanion.kt, Timeline.kt and BriefRanking.kt by the Read You and Litz contributors.
// https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53
// GPL-3.0-only. Modified 2026-12-16 for Litz: support explicit requests from one verified FreshRSS login; never send notes, URLs or local text for ranking.
package site.litzs.pulse.rss

import kotlin.math.abs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import site.litzs.pulse.data.PulseServiceError
import site.litzs.pulse.data.RssEntry

internal enum class ReaderPriority(val label: String, val minutes: Int) {
    Urgent("紧急", 5), Normal("普通", 30), Quiet("轻量", 180), Off("仅收录", 360);
    val code get() = name.lowercase()
}

internal data class ReaderTopics(
    val more: String = "", val less: String = "", val until: Long = 0,
    val rankSources: Set<String> = emptySet(), val applied: Boolean = false,
    val rules: Map<Long, Pair<Kind, ReaderPriority>> = emptyMap(),
) {
    override fun toString() = "ReaderTopics(private)"
}

internal data class BulletinStory(
    val title: String, val source: String, val link: String, val summary: String, val outside: Boolean,
) {
    override fun toString() = "BulletinStory(private)"
}
internal data class ReaderBulletin(val time: Long, val stale: Boolean, val items: List<BulletinStory>)

internal data class ResolvedSubscription(val entry: ReaderSource, val waiting: Boolean, val stale: Boolean)

/** The companion's score contract uses decimal item numbers and an explicit allow-list.
 * The opaque key used in the local database and in every Reader API call stays unchanged.
 */
internal fun publicScores(
    owner: String, allowed: Set<String>, rows: List<RssEntry>, votes: List<InterestEvent>, now: Long,
): Map<String, Int> {
    val candidates = rows.filter { "feed/" + it.feed in allowed }.take(400)
    if (candidates.isEmpty()) return emptyMap()
    return buildMap {
        for ((item, score) in InterestEngine.score(owner, candidates, votes, now)) {
            if (abs(score) < 5) continue
            val raw = item.id
            val id = when {
                raw.matches(Regex("tag:google[.]com,2005:reader/item/[0-9a-fA-F]{16}")) ->
                    raw.substringAfterLast('/').toLongOrNull(16)
                raw.matches(Regex("[1-9][0-9]{0,18}")) -> raw.toLongOrNull()
                else -> null
            }
            if (id != null && id > 0) put(id.toString(), score)
        }
    }
}

internal class ReaderCompanion(
    private val login: ReaderLogin, private val exchange: suspend (Request) -> String,
) {
    init { require(login.service == ReaderService.Fresh) }
    private val base = login.endpoint.removeSuffix("/api/greader.php") + "/reader-v1/"

    private suspend fun request(path: String, data: JSONObject? = null): JSONObject {
        val features = JSONObject(exchange(Request.Builder().url(base + "capabilities").build()))
        if (features.optInt("reader") != 1) throw PulseServiceError("此 FreshRSS 站点未启用阅读助手")
        val request = Request.Builder().url(base + path).header("Authorization", "GoogleLogin auth=" + login.auth)
        if (data != null) request.post(data.toString().toRequestBody("application/json".toMediaType()))
        return JSONObject(exchange(request.build()))
    }

    suspend fun topics(change: JSONObject? = null): ReaderTopics {
        val raw = request("profile", change)
        val list = raw.getJSONObject("feeds")
        val rules = buildMap {
            for (key in list.keys()) {
                val id = key.removePrefix("feed/").toLongOrNull()?.takeIf { it > 0 } ?: continue
                val item = list.getJSONObject(key)
                val kind = Kind.parse(item.optString("kind")) ?: continue
                val priority = ReaderPriority.entries.find { it.code == item.optString("priority") } ?: continue
                put(id, kind to priority)
            }
        }
        val streams = raw.optJSONArray("rankSources")
        val allowed = if (streams == null) emptySet() else (0 until streams.length()).map { streams.getString(it) }
            .filter { it.matches(Regex("feed/[1-9][0-9]{0,18}")) }.toSet()
        return ReaderTopics(raw.optString("more").take(320), raw.optString("less").take(320),
            raw.optLong("until"), allowed, raw.optBoolean("applied"), rules)
    }

    suspend fun setTopics(more: String, less: String, days: Int): ReaderTopics {
        require(days in InterestEngine.durations)
        return topics(JSONObject().put("more", more.trim().take(320)).put("less", less.trim().take(320)).put("days", days))
    }

    suspend fun setRule(feed: Long, kind: Kind, priority: ReaderPriority): ReaderTopics {
        require(feed > 0)
        val patch = JSONObject().put("id", feed.toString()).put("kind", kind.code).put("priority", priority.code)
        return topics(JSONObject().put("feed", patch))
    }

    suspend fun resolve(platform: String, input: String, name: String): ResolvedSubscription {
        require(platform in setOf("bili", "youtube", "github", "commits"))
        val raw = request("resolve", JSONObject().put("platform", platform)
            .put("value", input.trim().take(512)).put("name", name.trim().take(128)))
        val url = httpsSource(raw.getString("url"))
        require(url.isNotBlank())
        return ResolvedSubscription(ReaderSource(raw.getString("title").take(256), url),
            raw.optBoolean("waiting"), raw.optBoolean("stale"))
    }

    // Called only for a fresh user confirmation. No automatic generation, metered fallback or background use.
    suspend fun generate(shelf: ReaderShelf, allowScores: Boolean): ReaderBulletin {
        val scores = if (allowScores) publicScores(login.id, topics().rankSources, shelf.rows.map { it.entry },
            shelf.votes, System.currentTimeMillis()) else emptyMap()
        val raw = request("brief", JSONObject().put("format", "reader3").put("scores", JSONObject(scores)))
        val list = raw.getJSONArray("items")
        val items = buildList {
            for (i in 0 until minOf(50, list.length())) {
                val row = list.getJSONObject(i)
                val link = articleUrl(row.optString("link"))
                if (link.isEmpty()) continue
                add(BulletinStory(row.getString("title").take(240), row.optString("source").take(160),
                    link, row.optString("summary").take(2400), row.optBoolean("outside")))
            }
        }
        return ReaderBulletin(raw.getLong("at"), raw.optBoolean("stale"), items)
    }
}
