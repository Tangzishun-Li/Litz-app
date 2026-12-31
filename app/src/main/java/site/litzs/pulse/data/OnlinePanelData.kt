package site.litzs.pulse.data

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.net.InetAddress

internal enum class OnlinePanel(val title: String, val route: String) {
    FLEET("1S-UI", "fleet"),
    LOGAN("LoganOS", "logan"),
}

// Page-local projections only. Do not save origin, server names, or upstream responses.
internal sealed interface OnlinePanelResult
internal sealed interface LoganTarget

internal enum class PanelIssue : OnlinePanelResult, LoganTarget {
    PAIRING, ACCESS, UNCONFIGURED, UNREACHABLE, INVALID, TUNNEL, DEVICE_DENIED, NAS_UNREACHABLE,
}

internal class FleetReport(val at: Long, val servers: List<FleetServer>) : OnlinePanelResult

internal class FleetServer(
    val id: Long, val name: String, val online: Boolean, val lastSeen: Long?, val os: String?,
    val uptime: Long?, val cpu: Double?, val memoryUsed: Long?, val memoryTotal: Long?,
    val diskUsed: Long?, val diskTotal: Long?, val sent: Double?, val received: Double?,
)

internal class LoganReport(
    val now: Long, val at: Long?, val uptime: Long?, val cpu: Double?, val memory: Double?,
    val temperature: Double?, val received: Double?, val sent: Double?, val ramUsed: Long?,
    val ramTotal: Long?, val disks: List<LoganDisk>, val docker: LoganContainers?,
) : OnlinePanelResult

internal class LoganDisk(
    val label: String, val mounted: Boolean, val readOnly: Boolean, val used: Long?, val total: Long?,
)

internal class LoganContainers(
    val at: Long, val partial: Boolean, val total: Int, val running: Int, val alerts: Int,
)

internal class LoganOrigin private constructor(val root: String, val address: InetAddress) : LoganTarget {
    companion object {
        private val pattern = Regex("http://100[.]([0-9]{1,3})[.]([0-9]{1,3})[.]([0-9]{1,3}):8092")

        fun parse(value: String): LoganOrigin {
            val match = requireNotNull(pattern.matchEntire(value))
            val octets = match.groupValues.drop(1).map {
                it.toInt().also { byte -> require(byte in 0..255 && byte.toString() == it) }
            }
            require(octets.first() in 64..127)
            val bytes = byteArrayOf(100, octets[0].toByte(), octets[1].toByte(), octets[2].toByte())
            return LoganOrigin("$value/", InetAddress.getByAddress(bytes))
        }
    }
}

internal object PanelParser {
    private const val MAX_TIME = 253402300799L
    private val serverFields = setOf("id", "name", "online", "lastSeen", "os", "uptime", "cpu",
        "memoryUsed", "memoryTotal", "diskUsed", "diskTotal", "sent", "received")

    fun fleet(raw: String): FleetReport = document(raw) {
        var at: Long? = null
        var servers: List<FleetServer>? = null
        fields { key ->
            when (key) {
                "version" -> require(integer() == 1L)
                "at" -> at = timestamp()
                "servers" -> servers = rows(128) { server() }
                else -> error("Unknown fleet field")
            }
        }.also { require("version" in it) }
        val rows = requireNotNull(servers)
        val clock = requireNotNull(at)
        require(rows.distinctBy { it.id }.size == rows.size)
        require(rows.all { !it.online || (it.lastSeen != null && clock - it.lastSeen in -30..120) })
        FleetReport(clock, rows)
    }

    private fun JsonReader.server(): FleetServer {
        var id: Long? = null
        var name: String? = null
        var online: Boolean? = null
        var lastSeen: Long? = null
        var os: String? = null
        var uptime: Long? = null
        var cpu: Double? = null
        var memoryUsed: Long? = null
        var memoryTotal: Long? = null
        var diskUsed: Long? = null
        var diskTotal: Long? = null
        var sent: Double? = null
        var received: Double? = null
        val keys = fields { key ->
            when (key) {
                "id" -> id = integer().also { require(it > 0) }
                "name" -> name = label(80)
                "online" -> online = boolean()
                "lastSeen" -> lastSeen = optional { timestamp() }
                "os" -> os = optional { label(100) }
                "uptime" -> uptime = optional { integer() }
                "cpu" -> cpu = optional { percent() }
                "memoryUsed" -> memoryUsed = optional { integer() }
                "memoryTotal" -> memoryTotal = optional { integer() }
                "diskUsed" -> diskUsed = optional { integer() }
                "diskTotal" -> diskTotal = optional { integer() }
                "sent" -> sent = optional { rate() }
                "received" -> received = optional { rate() }
                else -> error("Unknown server field")
            }
        }
        require(keys == serverFields)
        return FleetServer(requireNotNull(id), requireNotNull(name), requireNotNull(online), lastSeen,
            os, uptime, cpu, memoryUsed, memoryTotal, diskUsed, diskTotal, sent, received)
    }

    fun origin(raw: String): LoganOrigin = document(raw) {
        var origin: LoganOrigin? = null
        fields { key ->
            when (key) {
                "version" -> require(integer() == 1L)
                "origin" -> origin = LoganOrigin.parse(label(40))
                else -> error("Unknown origin field")
            }
        }.also { require("version" in it) }
        requireNotNull(origin)
    }

    // The original site also sends shortcuts, peer details and pairing state. Skip those
    // immediately. Never interpret a link or an action from the NAS response.
    fun nas(raw: String): LoganReport = document(raw) {
        var now: Long? = null
        var at: Long? = null
        var uptime: Long? = null
        var sample = emptyList<Double?>()
        var used: Long? = null
        var total: Long? = null
        var disks = emptyList<LoganDisk>()
        var docker: LoganContainers? = null
        fields { key ->
            when (key) {
                "now" -> now = timestamp()
                "at" -> at = optional { timestamp() }
                "uptime" -> uptime = optional { integer() }
                "reading" -> sample = optional {
                    var index = 0
                    rows(32) {
                        when (index++) {
                            0, 1, 2, 3, 5, 6 -> optional { number() }
                            else -> {
                                skipValue()
                                null
                            }
                        }
                    }
                }.orEmpty()
                "ram" -> optional {
                    fields {
                        when (it) {
                            "usada" -> used = optional { integer() }
                            "total" -> total = optional { integer() }
                            else -> skipValue()
                        }
                    }
                }
                "disks" -> disks = optional { rows(3) { disk() } }.orEmpty()
                "docker" -> docker = optional { containers() }
                else -> skipValue()
            }
        }
        require(sample.isEmpty() || sample.size >= 7)
        require(disks.distinctBy { it.label }.size == disks.size)
        val clock = requireNotNull(now)
        val sampleAt = at?.takeIf { sample.firstOrNull() == it.toDouble() }
        val visible = sample.takeIf { sampleAt != null && clock - sampleAt in 0..30 }.orEmpty()
        LoganReport(clock, sampleAt, uptime, visible.getOrNull(1)?.takeIf { it in 0.0..100.0 },
            visible.getOrNull(2)?.takeIf { it in 0.0..100.0 }, visible.getOrNull(3),
            visible.getOrNull(5)?.takeIf { it >= 0 }, visible.getOrNull(6)?.takeIf { it >= 0 },
            used, total, disks.sortedBy { it.label == "系统分区" }, docker)
    }

    private fun JsonReader.disk(): LoganDisk {
        var diskName: String? = null
        var present: Boolean? = null
        var readOnly = false
        var used: Long? = null
        var total: Long? = null
        fields {
            when (it) {
                "ponto" -> diskName = when (label(8)) {
                    "/" -> "系统分区"
                    "/vol1" -> "存储空间 1"
                    "/vol2" -> "存储空间 2"
                    else -> error("Unknown disk")
                }
                "presente" -> present = boolean()
                "ro" -> readOnly = optional { boolean() } ?: false
                "usado" -> used = optional { integer() }
                "total" -> total = optional { integer() }
                else -> skipValue()
            }
        }
        return LoganDisk(requireNotNull(diskName), requireNotNull(present), readOnly, used, total)
    }

    private fun JsonReader.containers(): LoganContainers {
        var at: Long? = null
        var partial: Boolean? = null
        var total = 0
        var running = 0
        var alerts = 0
        fields {
            when (it) {
                "at" -> at = timestamp()
                "partial" -> partial = boolean()
                "items" -> {
                    beginArray()
                    while (hasNext()) {
                        require(++total <= 500)
                        fields { key ->
                            when (key) {
                                "state" -> if (label(20) == "running") running++
                                "hot" -> if (boolean()) alerts++
                                else -> skipValue()
                            }
                        }.also { keys -> require("state" in keys && "hot" in keys) }
                    }
                    endArray()
                }
                else -> skipValue()
            }
        }.also { require("items" in it) }
        return LoganContainers(requireNotNull(at), requireNotNull(partial), total, running, alerts)
    }

    private fun <T> document(raw: String, read: JsonReader.() -> T): T = try {
        JsonReader(StringReader(raw)).use { input ->
            val data = input.read()
            require(input.peek() == JsonToken.END_DOCUMENT)
            data
        }
    } catch (_: IOException) {
        throw IllegalArgumentException("Invalid panel data")
    }

    private fun JsonReader.fields(read: (String) -> Unit): Set<String> {
        beginObject()
        val seen = mutableSetOf<String>()
        while (hasNext()) {
            val key = nextName()
            require(seen.size < 64 && key.length <= 64 && seen.add(key))
            read(key)
        }
        endObject()
        return seen
    }

    private fun <T> JsonReader.rows(limit: Int, read: JsonReader.() -> T): List<T> {
        beginArray()
        val rows = mutableListOf<T>()
        while (hasNext()) {
            require(rows.size < limit)
            rows.add(read())
        }
        endArray()
        return rows
    }

    private fun <T> JsonReader.optional(read: JsonReader.() -> T): T? {
        if (peek() != JsonToken.NULL) return read()
        nextNull()
        return null
    }

    private fun JsonReader.boolean(): Boolean {
        require(peek() == JsonToken.BOOLEAN)
        return nextBoolean()
    }

    private fun JsonReader.label(limit: Int): String {
        require(peek() == JsonToken.STRING)
        return nextString().also { value ->
            require(value.isNotBlank() && value.length <= limit &&
                value.none { it.isISOControl() || it.category == CharCategory.FORMAT })
        }
    }

    private fun JsonReader.integer(): Long {
        require(peek() == JsonToken.NUMBER)
        return nextString().toLong().also { require(it >= 0) }
    }

    private fun JsonReader.timestamp() = integer().also { require(it in 1..MAX_TIME) }
    private fun JsonReader.number(): Double {
        require(peek() == JsonToken.NUMBER)
        return nextString().toDouble().also { require(it.isFinite()) }
    }
    private fun JsonReader.percent() = number().also { require(it in 0.0..100.0) }
    private fun JsonReader.rate() = number().also { require(it >= 0.0) }
}
