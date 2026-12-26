package site.litzs.pulse.data

import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import okhttp3.Request
import okhttp3.Response

internal val deliveryId = Regex("[a-z][a-z0-9_-]{0,31}")

internal enum class Transfer(val header: String) {
    AUDIO("X-Litz-Route"), COVER("X-Litz-Cover-Route"), SAVE("X-Litz-Route"), BOOK("X-Litz-Book-Route");

    fun route(values: List<String>): String? = values.singleOrNull()?.takeIf {
        deliveryId.matches(it) && (it != "fallback" || this == AUDIO || this == SAVE)
    }

    fun route(request: Request, response: Response): String? {
        if (response.code !in listOf(200, 206) || !request.url.isHttps || response.request.url != request.url ||
            response.priorResponse != null || response.cacheResponse != null) return null
        if (this != BOOK && (request.method != "POST" || request.header("X-Litz-Gate").isNullOrBlank())) return null
        return route(response.headers.values(header))
    }
}

/** Memory only. A ticket belongs to one operation, never to a URL, a cache key or a song title. */
internal class DeliveryLedger {
    class Ticket(val kind: Transfer, val profile: Long, val nas: Long, val modules: Int)
    private var playing: Pair<String, String>? = null
    private val tickets = mutableMapOf<Transfer, Ticket>()
    private val observed = mutableMapOf<Transfer, Pair<String, Long>>()

    @Synchronized fun select(entry: String?, key: String?, restart: Boolean = false) {
        val next = if (entry == null || key == null) null else entry to key
        if (!restart && playing == next) return
        playing = next
        clear(Transfer.AUDIO)
        clear(Transfer.COVER)
    }

    @Synchronized fun clear(kind: Transfer) {
        tickets.remove(kind)
        observed.remove(kind)
    }

    @Synchronized fun reset() {
        tickets.clear()
        observed.clear()
    }

    @Synchronized fun begin(kind: Transfer, key: String? = null, entry: String? = null): Ticket? {
        if (kind == Transfer.AUDIO && (entry == null || key == null || playing != (entry to key))) return null
        if (kind == Transfer.COVER && (key == null || key != playing?.second)) return null
        clear(kind)
        return Ticket(kind, ServiceProfile.revision.value, NasAccess.changes.value, Part.revision.value).also { tickets[kind] = it }
    }

    private fun current(ticket: Ticket) = tickets[ticket.kind] === ticket &&
        ticket.profile == ServiceProfile.revision.value && ticket.modules == Part.revision.value &&
        (ticket.kind == Transfer.BOOK || ticket.nas == NasAccess.changes.value)

    @Synchronized fun record(ticket: Ticket?, route: String?, now: Long = SystemClock.elapsedRealtime()) {
        if (ticket == null || !current(ticket)) return
        observed.remove(ticket.kind)
        if (route != null && ticket.kind.route(listOf(route)) != null) observed[ticket.kind] = route to now
    }

    @Synchronized fun actual(kind: Transfer, now: Long = SystemClock.elapsedRealtime()): String? {
        val ticket = tickets[kind] ?: return null
        val (code, at) = observed[kind] ?: return null
        return code.takeIf { current(ticket) && now - at in 0..90_000L }
    }
}

internal val deliveryEvidence = DeliveryLedger()

internal class DeliveryStream(val ticket: DeliveryLedger.Ticket, val flac: Boolean)

/** Below the read buffer. A cache validation open, FLAC range probe or prefetch is not playback. */
@androidx.media3.common.util.UnstableApi
internal class DeliveryAudioSource(private val http: HttpDataSource) : DataSource by http {
    private var pending: DeliveryLedger.Ticket? = null

    override fun open(dataSpec: DataSpec): Long {
        pending = null
        val stream = dataSpec.customData as? DeliveryStream
        if (stream != null) deliveryEvidence.record(stream.ticket, null)
        val length = http.open(dataSpec)
        if (stream != null && dataSpec.httpMethod == DataSpec.HTTP_METHOD_POST &&
            dataSpec.uri.scheme == "https" && http.uri == dataSpec.uri &&
            dataSpec.uri.lastPathSegment == "stream.view" && dataSpec.uri.query == null &&
            !dataSpec.httpRequestHeaders["X-Litz-Gate"].isNullOrBlank() &&
            !(stream.flac && dataSpec.position == 0L && dataSpec.length == FlacLead.WINDOW.toLong()) &&
            http.responseCode in listOf(200, 206)) pending = stream.ticket
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = http.read(buffer, offset, length)
        if (count > 0) pending?.let { ticket ->
            pending = null
            fun values(name: String) = http.responseHeaders.entries
                .filter { it.key.equals(name, true) }.flatMap { it.value }
            val mime = values("Content-Type").singleOrNull()?.substringBefore(';')?.trim()?.lowercase()
            if (mime?.startsWith("audio/") == true || mime == "application/octet-stream")
                deliveryEvidence.record(ticket, Transfer.AUDIO.route(values(Transfer.AUDIO.header)))
        }
        return count
    }

    override fun close() {
        pending = null
        http.close()
    }
}
