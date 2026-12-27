package site.litzs.pulse.data

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

internal enum class DeliveryIssue : GatewayResult { EMPTY, OLDER, UNREADABLE }

internal class GatewayDelivery(val services: List<DeliveryService>) : GatewayResult

internal class DeliveryRoute(
    val id: String, val state: String, val expires: Long, val online: Boolean?,
    val rtt: Long?, val kbps: Long?, val reads: Long, val bytes: Long,
    val delivered: Long, val busy: Boolean, val streams: Long,
) {
    fun expired(now: Long) = state == "expired" || expires in 1..now
    fun available(now: Long) = state == "active" && !expired(now) && online == true && !busy && streams == 0L
}

internal class DeliveryService(
    val service: String, val revision: Long, val expires: Long, val observed: Long, val startedMs: Long,
    val selected: String, val last: String, val lastAt: Long, val from: String, val to: String,
    val reason: String, val switched: Long, val routes: List<DeliveryRoute>, val fallback: DeliveryRoute?,
) {
    fun stale(now: Long) = now - observed !in 0..90
    fun candidates(now: Long): List<String> =
        if (revision == 0L || stale(now) || expires <= now) emptyList()
        else routes.filter { it.available(now) }.map { it.id }

    fun recommendation(now: Long) = selected.takeIf { it in candidates(now) }
}

/** Only retain high-water marks, scoped to the current binding. No snapshot on disk. */
internal class DeliveryOrder {
    private class Mark(val revision: Long, val at: Long, val expires: Long, val active: Map<String, Long>)
    private val marks = mutableMapOf<String, Mark>()

    @Synchronized fun accept(snapshot: GatewayDelivery): Boolean {
        val next = mutableMapOf<String, Mark>()
        for (row in snapshot.services) {
            val previous = marks[row.service]
            val active = row.routes.filter { it.state == "active" }.associate { it.id to it.expires }
            if (previous != null) {
                if (row.revision < previous.revision || row.observed < previous.at) return false
                if (row.revision == previous.revision && row.revision > 0 &&
                    (row.expires != previous.expires || active.any { previous.active[it.key] != it.value })) return false
            }
            next[row.service] = Mark(row.revision, row.observed, row.expires, active)
        }
        marks.putAll(next)
        return true
    }
}

internal object DeliveryParser {
    private const val TIME = 253402300799L
    private val states = setOf("active", "testing", "draining", "revoked", "expired")
    private val reasons = setOf("", "initial", "policy", "failover", "unavailable", "recovered")

    // Hold only typed, known fields until the version has been read. JSON member order is immaterial.
    private class Fields(reader: JsonReader, level: Int) {
        val values = mutableMapOf<String, String>()
        var rows: List<Fields>? = null
        var fallback: Fields? = null

        init {
            reader.beginObject()
            val seen = mutableSetOf<String>()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(seen.add(key))
                if (level == 0 && key == "services" || level == 1 && key == "routes") {
                    reader.beginArray()
                    val result = mutableListOf<Fields>()
                    while (reader.hasNext()) {
                        require(result.size < (if (level == 0) 4 else 12))
                        result += Fields(reader, level + 1)
                    }
                    reader.endArray()
                    rows = result
                    continue
                }
                if (level == 1 && key == "fallback") {
                    fallback = Fields(reader, 2)
                    continue
                }
                val type = when (key) {
                    "version", "revision", "observedAt", "startedAtMs", "expiresAt", "lastDeliveredAt",
                    "switchedAt", "rttMs", "kbps", "reads", "bytes", "deliveredBytes", "activeStreams" -> JsonToken.NUMBER
                    "service", "selected", "lastDelivered", "switchFrom", "switchTo", "switchReason",
                    "id", "state" -> JsonToken.STRING
                    "online", "busy" -> JsonToken.BOOLEAN
                    else -> {
                        reader.skipValue()
                        continue
                    }
                }
                require(reader.peek() == type)
                values[key] = if (type == JsonToken.BOOLEAN) reader.nextBoolean().toString() else reader.nextString()
            }
            reader.endObject()
        }

        fun get(key: String) = values.getValue(key)
        fun number(key: String, max: Long = Long.MAX_VALUE) = get(key).toLong().also { require(it in 0..max) }
        fun code(key: String) = get(key).also { require(it.isEmpty() || deliveryId.matches(it)) }

        fun route(v2: Boolean, old: Boolean = false): DeliveryRoute {
            val id = code("id")
            require(id.isNotEmpty() && (id == "fallback") == old)
            val state = if (old || !v2) "" else get("state").also { require(it in states) }
            return DeliveryRoute(id, state, if (old || !v2) 0 else number("expiresAt", TIME),
                if (old) null else get("online").toBooleanStrict(), if (old) null else number("rttMs"),
                if (old) null else number("kbps"), number("reads"), number("bytes"), number("deliveredBytes"),
                get("busy").toBooleanStrict(), number("activeStreams"))
        }

        fun service(v2: Boolean): DeliveryService {
            val name = get("service")
            require(name in listOf("music", "books", "files") || v2 && name == "covers")
            val at = number("observedAt", TIME)
            val start = number("startedAtMs", at * 1000 + 999)
            require(at > 0 && start > 0)
            val revision = if (v2) number("revision") else 0L
            val expires = if (v2) number("expiresAt", TIME) else 0L
            require((revision == 0L) == (expires == 0L))
            val last = if (v2) code("lastDelivered") else ""
            val lastAt = if (v2) number("lastDeliveredAt", at) else 0L
            require((lastAt == 0L) == last.isEmpty())
            val selected = code("selected")
            val from = code("switchFrom")
            val to = code("switchTo")
            val reason = get("switchReason")
            val switched = number("switchedAt", at)
            require(reason in reasons)
            if (switched == 0L) require(from.isEmpty() && to.isEmpty() && reason.isEmpty())
            else require(to.isNotEmpty() && from != to && reason.isNotEmpty() &&
                (from.isNotEmpty() || reason == "initial") && (v2 || to == selected))
            val paths = requireNotNull(rows).map { it.route(v2) }
            require(paths.distinctBy { it.id }.size == paths.size && (selected.isEmpty() || paths.any { it.id == selected }))
            require(name == "music" || fallback == null && "fallback" !in listOf(last, from, to))
            return DeliveryService(name, revision, expires, at, start, selected, last, lastAt, from, to,
                reason, switched, paths, fallback?.route(v2, old = true))
        }
    }

    fun parse(raw: String): GatewayDelivery = JsonReader(StringReader(raw)).use { reader ->
        val root = Fields(reader, 0)
        val version = root.number("version", 2)
        require(version >= 1 && reader.peek() == JsonToken.END_DOCUMENT)
        val services = requireNotNull(root.rows).map { it.service(version == 2L) }
        require(services.isNotEmpty() && services.distinctBy { it.service }.size == services.size)
        GatewayDelivery(services)
    }
}
