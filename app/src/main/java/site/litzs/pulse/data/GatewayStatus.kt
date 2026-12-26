package site.litzs.pulse.data

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

// Page-local objects only. Do not serialize readings, names or searches to saved state.
internal sealed interface GatewayResult

internal enum class GatewayIssue : GatewayResult {
    UNVERIFIED, CONFIGURATION, UNSUPPORTED, DISABLED, OFFLINE, INVALID,
}

// An age of 90 whole seconds is still valid.
private const val EXPIRES_AFTER_SECONDS = 91L

internal class GatewayStatus(
    val now: Long,
    val name: String,
    val mode: String,
    val selected: String,
    val routes: List<GatewayRoute>,
    val snapshot: GatewaySnapshot?,
    val stale: Boolean,
) : GatewayResult {
    val current = routes.firstOrNull { it.id == selected && it.online }

    // Losing the selected route hides live data without changing the sample's own age.
    val snapshotLifetimeSeconds: Long
        get() = if (snapshot == null || snapshot.capturedAt > now) 0L
        else (EXPIRES_AFTER_SECONDS - (now - snapshot.capturedAt)).coerceAtLeast(0L)

    val remainingSeconds: Long
        get() = if (stale || current == null) 0L else snapshotLifetimeSeconds

    fun olderThan(previous: GatewayStatus): Boolean =
        olderThan(previous.now, previous.snapshot?.capturedAt)

    fun olderThan(serverTime: Long, capturedAt: Long?): Boolean =
        now < serverTime || (snapshot != null && capturedAt != null && snapshot.capturedAt < capturedAt)
}

// Owned by one mounted gateway panel. Only timestamps outlive the status tab.
internal class GatewayTiming(val elapsedRealtime: () -> Long) {
    private var serverTime = 0L
    private var receivedAt = 0L
    private var snapshotServerTime = 0L
    private var capturedAt: Long? = null

    val routesUntil: Long get() = receivedAt + EXPIRES_AFTER_SECONDS * 1000L
    var snapshotUntil = 0L
        private set

    fun clear() {
        serverTime = 0L
        receivedAt = 0L
        snapshotServerTime = 0L
        capturedAt = null
        snapshotUntil = 0L
    }

    fun accept(status: GatewayStatus): Boolean {
        if (status.olderThan(serverTime, capturedAt)) return false
        if (status.now > serverTime) {
            serverTime = status.now
            receivedAt = elapsedRealtime()
        }
        // A route-only response does not erase the last valid collection time.
        // A future timestamp cannot establish a new collection watermark.
        val at = status.snapshot?.capturedAt ?: return true
        if (at > status.now) return true
        // Compare with the last snapshot, not an intervening route-only reply.
        // Repeating either timestamp can shorten the lifetime but never extend it.
        val deadline = receivedAt + status.snapshotLifetimeSeconds * 1000L
        snapshotUntil = if (status.now == snapshotServerTime || at == capturedAt)
            minOf(snapshotUntil, deadline) else deadline
        snapshotServerTime = status.now
        capturedAt = at
        return true
    }
}

internal class GatewayRoute(
    val id: String, val name: String, val online: Boolean, val rttMs: Long,
    val lossPercent: Double, val lastSeen: Long, val local: Boolean,
)

internal class GatewaySnapshot(
    val capturedAt: Long, val total: Int, val partial: Boolean, val containers: List<GatewayContainer>,
)

internal class GatewayContainer(
    val name: String, val state: String, val health: String?, val cpu: Double?,
    val memory: ULong?, val memoryLimit: ULong?, val startedAt: Long?,
    val restarts: ULong?, val rx: ULong?, val tx: ULong?,
) {
    val running get() = state == "running"
    val warning get() = health == "unhealthy" || state == "restarting" || state == "dead" || state == "unknown"
}

internal object GatewayParser {
    private val routeId = Regex("[a-z][a-z0-9_-]{0,31}")
    private val containerName = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
    private val states = setOf("created", "restarting", "running", "removing", "paused", "exited", "dead", "unknown")
    private val modes = setOf("auto", "latency", "speed", "stable", "manual")

    fun parse(raw: String): GatewayStatus = JsonReader(StringReader(raw)).use { reader ->
        var routes: List<GatewayRoute>? = null
        var snapshot: GatewaySnapshot? = null
        var hasSnapshot = false
        val top = reader.fields { key ->
            when (key) {
                "routes" -> routes = reader.rows(12) { route(reader) }
                "snapshot" -> {
                    hasSnapshot = true
                    if (reader.peek() == JsonToken.NULL) reader.nextNull() else snapshot = readSnapshot(reader)
                }
                else -> return@fields false
            }
            true
        }
        require(hasSnapshot && reader.peek() == JsonToken.END_DOCUMENT)
        val paths = requireNotNull(routes)
        require(paths.isNotEmpty() && paths.distinctBy { it.id }.size == paths.size)
        val selected = top.getValue("selected")
        require(selected.isEmpty() || paths.any { it.id == selected })
        val mode = top.getValue("mode")
        require(mode in modes)
        GatewayStatus(top.time("now").also { require(it > 0) }, top.label(), mode, selected,
            paths, snapshot, top.getValue("stale").toBooleanStrict())
    }

    private fun route(input: JsonReader): GatewayRoute {
        val row = input.fields()
        val id = row.getValue("id")
        val loss = row.getValue("lossPercent").toDouble()
        val rtt = row.getValue("rttMs").toLong()
        require(routeId.matches(id) && loss in 0.0..100.0 && rtt >= 0)
        return GatewayRoute(id, row.label(), row.getValue("online").toBooleanStrict(), rtt, loss,
            row.time("lastSeen"), row.getValue("local").toBooleanStrict())
    }

    private fun readSnapshot(input: JsonReader): GatewaySnapshot {
        var containers: List<GatewayContainer>? = null
        val data = input.fields { key ->
            if (key != "containers") return@fields false
            containers = input.rows(256) { container(input) }
            true
        }
        val rows = requireNotNull(containers)
        val total = data.getValue("total").toInt()
        val at = data.time("capturedAt")
        require(at > 0 && total >= rows.size && rows.distinctBy { it.name }.size == rows.size)
        return GatewaySnapshot(at, total, data.getValue("partial").toBooleanStrict() || rows.size < total, rows)
    }

    private fun container(input: JsonReader): GatewayContainer {
        val row = input.fields()
        val name = row.getValue("name")
        require(containerName.matches(name))
        val state = row.getValue("state").takeIf { it in states } ?: "unknown"
        val health = row["health"]?.let {
            if (it == "healthy" || it == "starting" || it == "unhealthy") it else "unknown"
        }
        val cpu = row["cpu"]?.toDouble()?.also { require(it.isFinite() && it >= 0.0) }
        return GatewayContainer(name, state, health, cpu, row["memory"]?.toULong(),
            row["memoryLimit"]?.toULong(), row["startedAt"]?.let { row.time("startedAt") },
            row["restarts"]?.toULong(), row["rx"]?.toULong(), row["tx"]?.toULong())
    }

    private fun Map<String, String>.time(key: String) =
        getValue(key).toLong().also { require(it in 0..253402300799L) }

    private fun Map<String, String>.label() = getValue("name").also { value ->
        require(value.isNotBlank() && value.codePointCount(0, value.length) <= 48 &&
            value.none { it.isISOControl() || it.category == CharCategory.FORMAT })
    }

    private fun <T> JsonReader.rows(limit: Int, read: () -> T): List<T> {
        beginArray()
        val rows = mutableListOf<T>()
        while (hasNext()) {
            require(rows.size < limit)
            rows += read()
        }
        endArray()
        return rows
    }

    // Keep integer tokens intact for uint64 byte counters. No coercion from strings,
    // implicit zero for absent metrics, duplicate keys or extra trailing documents.
    private fun JsonReader.fields(nested: (String) -> Boolean = { false }): Map<String, String> {
        beginObject()
        val seen = mutableSetOf<String>()
        val result = mutableMapOf<String, String>()
        while (hasNext()) {
            val key = nextName()
            require(seen.add(key))
            if (nested(key)) continue
            val expected = when (key) {
                "online", "local", "stale", "partial" -> JsonToken.BOOLEAN
                "name", "mode", "selected", "id", "state", "health" -> JsonToken.STRING
                "now", "rttMs", "lastSeen", "lossPercent", "capturedAt", "total",
                "startedAt", "restarts", "cpu", "memory", "memoryLimit", "rx", "tx" -> JsonToken.NUMBER
                else -> {
                    skipValue()
                    continue
                }
            }
            require(peek() == expected)
            result[key] = if (expected == JsonToken.BOOLEAN) nextBoolean().toString() else nextString()
        }
        endObject()
        return result
    }
}
