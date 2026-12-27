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
internal class DeliveryLedger(val binding: () -> Long = { ServiceProfile.bindingRevision.value }) {
    class Scope(val binding: Long, val modules: Int, val nas: Long, val epoch: Long, val occurrence: Long)
    class Ticket(val kind: Transfer, val scope: Scope)
    private var epoch = 0L
    private var query: Scope? = null
    private var orderBinding = -1L
    private var order = DeliveryOrder()
    private var playing: Pair<String, String>? = null
    private var playingBinding = -1L
    private var occurrence = 0L
    private val tickets = mutableMapOf<Transfer, Ticket>()
    private val observed = mutableMapOf<Transfer, Pair<String, Long>>()

    @Synchronized fun select(entry: String?, key: String?, restart: Boolean = false) {
        val next = if (entry == null || key == null) null else entry to key
        if (!restart && playing == next) return
        playing = next
        playingBinding = binding()
        occurrence++
        clear(Transfer.AUDIO)
        clear(Transfer.COVER)
    }

    @Synchronized fun clear(kind: Transfer) {
        tickets.remove(kind)
        observed.remove(kind)
    }

    @Synchronized fun reset() {
        epoch++
        query = null
        tickets.clear()
        observed.clear()
    }

    @Synchronized fun capture() = Scope(binding(), Part.revision.value, NasAccess.changes.value, epoch, occurrence)

    private fun current(scope: Scope, music: Boolean) = scope.epoch == epoch && scope.binding == binding() &&
        scope.modules == Part.revision.value && (!music || scope.nas == NasAccess.changes.value)

    @Synchronized fun startQuery(expected: Long): Scope? =
        capture().takeIf { it.binding == expected }?.also { query = it }

    @Synchronized fun finishQuery(start: Scope, result: GatewayResult, delivery: Boolean): GatewayResult {
        if (query !== start || !current(start, false))
            return if (delivery) DeliveryIssue.OLDER else GatewayIssue.INVALID
        query = null
        if (result == GatewayIssue.UNVERIFIED) reset()
        if (result is GatewayDelivery) {
            if (orderBinding != start.binding) {
                orderBinding = start.binding
                order = DeliveryOrder()
            }
            if (!order.accept(result)) return DeliveryIssue.OLDER
        }
        return result
    }

    @Synchronized fun begin(kind: Transfer, key: String? = null, entry: String? = null,
                            scope: Scope = capture()): Ticket? {
        if (!current(scope, kind != Transfer.BOOK)) return null
        if ((kind == Transfer.AUDIO || kind == Transfer.COVER) &&
            (playingBinding != scope.binding || scope.occurrence != occurrence)) return null
        if (kind == Transfer.AUDIO && (entry == null || key == null || playing != (entry to key))) return null
        if (kind == Transfer.COVER && (key == null || key != playing?.second)) return null
        clear(kind)
        return Ticket(kind, scope).also { tickets[kind] = it }
    }

    private fun current(ticket: Ticket) = tickets[ticket.kind] === ticket &&
        current(ticket.scope, ticket.kind != Transfer.BOOK)

    @Synchronized fun denied(ticket: Ticket?) {
        if (ticket != null && current(ticket)) reset()
    }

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

/** Hold a competing relay's receipt until its first audio is actually selected. */
internal class DeliveryStream(
    private val ticket: DeliveryLedger.Ticket,
    val flac: Boolean,
    hold: Boolean = false,
    private val ledger: DeliveryLedger = deliveryEvidence,
) {
    private var selected: Boolean? = if (hold) null else true
    private var pending: Pair<String?, Long>? = null

    @Synchronized fun observe(route: String?, at: Long = SystemClock.elapsedRealtime()) {
        when (selected) {
            true -> ledger.record(ticket, route, at)
            null -> pending = route to at
            false -> Unit
        }
    }

    @Synchronized fun chooseRelay(used: Boolean) {
        if (selected != null) return
        selected = used
        if (used) pending?.let { ledger.record(ticket, it.first, it.second) }
        pending = null
    }
}

/** Below the read buffer. A cache validation open, FLAC range probe or prefetch is not playback. */
@androidx.media3.common.util.UnstableApi
internal class DeliveryAudioSource(private val http: HttpDataSource) : DataSource by http {
    private var pending: DeliveryStream? = null

    // DataSource has a Java default returning an empty map. The read buffer above this
    // wrapper needs the actual validator, length, range and cache policy on every open.
    override fun getResponseHeaders(): Map<String, List<String>> = http.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        pending = null
        val stream = dataSpec.customData as? DeliveryStream
        stream?.observe(null)
        val length = http.open(dataSpec)
        if (stream != null && dataSpec.httpMethod == DataSpec.HTTP_METHOD_POST &&
            dataSpec.uri.scheme == "https" && http.uri == dataSpec.uri &&
            dataSpec.uri.lastPathSegment == "stream.view" && dataSpec.uri.query == null &&
            !dataSpec.httpRequestHeaders["X-Litz-Gate"].isNullOrBlank() &&
            !(stream.flac && dataSpec.position == 0L && dataSpec.length == FlacLead.WINDOW.toLong()) &&
            http.responseCode in listOf(200, 206)) pending = stream
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = http.read(buffer, offset, length)
        if (count > 0) pending?.let { stream ->
            pending = null
            fun values(name: String) = http.responseHeaders.entries
                .filter { it.key.equals(name, true) }.flatMap { it.value }
            val mime = values("Content-Type").singleOrNull()?.substringBefore(';')?.trim()?.lowercase()
            if (mime?.startsWith("audio/") == true || mime == "application/octet-stream")
                stream.observe(Transfer.AUDIO.route(values(Transfer.AUDIO.header)))
        }
        return count
    }

    override fun close() {
        pending = null
        http.close()
    }
}
