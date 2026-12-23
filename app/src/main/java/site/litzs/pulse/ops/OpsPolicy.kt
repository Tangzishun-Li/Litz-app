package site.litzs.pulse.ops

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

/**
 * Pure rules shared by the phone data layer, workers and JVM tests.
 *
 * Keeping time-window, staleness, account-scope and notification-state decisions here means
 * they can be checked without Android services or a live server.
 */
internal object OpsPolicy {
    const val STALE_SECONDS = 5400L
    const val LEGACY_NOTIFY_CHANNEL = "ops"
    const val FAULT_NOTIFY_CHANNEL = "ops_fault"
    const val RETENTION_SECONDS = 30L * 24L * 60L * 60L
    const val HISTORY_LIMIT = 720
    const val MAX_RESPONSE_BYTES = 512 * 1024
    const val EVENT_PAGE_LIMIT = 100
    const val EVENT_PAGE_CAP = 50
    val HOSTS = listOf("ca", "gz", "seoul", "tw", "west", "nas")

    /**
     * A disabled legacy channel always wins: the optional high channel must never
     * revive notifications the user explicitly turned off. A disabled high channel
     * falls back to the legacy default channel when that channel is still enabled.
     */
    fun notifyChannel(highPriority: Boolean, legacyAllowed: Boolean, highAllowed: Boolean): String? =
        when {
            !legacyAllowed -> null
            highPriority && !highAllowed -> null
            highPriority -> FAULT_NOTIFY_CHANNEL
            else -> LEGACY_NOTIFY_CHANNEL
        }

    fun validatePrefs(prefs: OpsPrefs): OpsPrefs {
        require(prefs.intervalMin in 15..1440) { "巡检间隔需在 15 到 1440 分钟之间" }
        require(prefs.repeatMin == 0 || prefs.repeatMin in 30..10080) {
            "持续提醒间隔需为 0 或 30 到 10080 分钟"
        }
        require(prefs.quietStart in -1..1439 && prefs.quietEnd in -1..1439) { "静默时间超出范围" }
        require(prefs.offlineStart in -1..1439 && prefs.offlineEnd in -1..1439) {
            "预期离线时间超出范围"
        }
        return prefs
    }

    /** Daily minute window in the phone's local timezone; either -1 disables it. */
    fun insideWindow(nowSeconds: Long, start: Int, end: Int, zone: ZoneId): Boolean {
        if (start < 0 || end < 0 || start == end) return false
        val time = Instant.ofEpochSecond(nowSeconds).atZone(zone).toLocalTime()
        val second = time.hour * 3600 + time.minute * 60 + time.second
        val from = start * 60
        val to = end * 60
        return if (from < to) second >= from && second < to else second >= from || second < to
    }

    fun silentAt(prefs: OpsPrefs, nowSeconds: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        insideWindow(nowSeconds, prefs.quietStart, prefs.quietEnd, zone)

    fun expectedOfflineAt(
        prefs: OpsPrefs,
        nowSeconds: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = insideWindow(nowSeconds, prefs.offlineStart, prefs.offlineEnd, zone)

    /** Estimate server time from local elapsed time and expire an old successful report. */
    fun effectiveSummary(summary: OpsSummary, elapsedSeconds: Long): OpsSummary {
        val delta = elapsedSeconds.coerceAtLeast(0L)
        val now = summary.now + delta
        val stale = summary.latest?.let { now - it.checked > STALE_SECONDS } == true
        return summary.copy(now = now, state = if (stale) "stale" else summary.state)
    }

    fun eventKey(host: String, code: String, service: String?, group: String?): String =
        "$host|$code|${service.orEmpty()}|${group.orEmpty()}"

    fun eventKey(event: OpsEvent): String =
        eventKey(event.host, event.code, event.service, event.group)

    fun accountKey(edge: String, pairingUrl: String, token: String): String {
        fun lengthBytes(value: String) = byteArrayOf(
            (value.length ushr 24).toByte(), (value.length ushr 16).toByte(),
            (value.length ushr 8).toByte(), value.length.toByte(),
        )
        val raw = lengthBytes(edge) + edge.toByteArray(Charsets.UTF_8) +
            lengthBytes(pairingUrl) + pairingUrl.toByteArray(Charsets.UTF_8) +
            token.toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(raw)
            .joinToString("") { "%02x".format(it) }
    }

    fun trimHistory(points: List<OpsPoint>, nowSeconds: Long): List<OpsPoint> {
        val cutoff = nowSeconds - RETENTION_SECONDS
        return points.filter { it.checked >= cutoff }
            .sortedBy { it.checked }
            .distinctBy { it.checked }
            .takeLast(HISTORY_LIMIT)
    }
}

internal data class OpsEventState(
    val initialized: Boolean = false,
    val cursor: Long = 0L,
    val active: Map<String, OpsEvent> = emptyMap(),
    val notified: Map<String, Long> = emptyMap(),
    val recovered: Map<String, OpsEvent> = emptyMap(),
    val noticeState: String = "none",
    val lastNoticeAt: Long = 0L,
)

internal enum class OpsNoticeAction { NONE, POST_OPEN, POST_RECOVERY, CANCEL }

internal data class OpsNoticePlan(val action: OpsNoticeAction, val state: OpsEventState)

/** First successful summary seeds current opens without replaying old notifications. */
internal fun initialEventState(summary: OpsSummary): OpsEventState {
    val active = LinkedHashMap<String, OpsEvent>()
    summary.events.filter { it.phase == "open" }
        .sortedBy { it.seq }
        .forEach { active[OpsPolicy.eventKey(it)] = it }
    val newest = summary.events.maxOfOrNull { it.seq } ?: 0L
    return OpsEventState(
        initialized = true,
        cursor = maxOf(summary.cursor, newest, 0L),
        active = active,
    )
}

/** Apply a persisted event page in seq order, preserving brief open/recover transitions. */
internal fun OpsEventState.applyEvents(events: List<OpsEvent>): OpsEventState {
    var nextCursor = this.cursor
    val nextActive = LinkedHashMap(this.active)
    val nextNotified = LinkedHashMap(this.notified)
    val nextRecovered = LinkedHashMap(this.recovered)
    for (event in events) {
        if (event.seq <= nextCursor) continue
        val key = OpsPolicy.eventKey(event)
        if (event.phase == "open") {
            val previous = nextActive[key]
            nextActive[key] = event
            nextRecovered.remove(key)
            if (previous == null || previous.seq != event.seq) nextNotified.remove(key)
        } else if (event.phase == "recovered") {
            val wasActive = nextActive.remove(key) != null
            val wasNotified = nextNotified.remove(key) != null
            if (wasActive || wasNotified) nextRecovered[key] = event
        }
        nextCursor = event.seq
    }
    return copy(
        cursor = nextCursor,
        active = nextActive,
        notified = nextNotified,
        recovered = nextRecovered,
    )
}

internal fun OpsEventState.withoutNotices(): OpsEventState =
    copy(notified = emptyMap(), recovered = emptyMap(), noticeState = "none", lastNoticeAt = 0L)

/**
 * Decide one coalesced notification update from persisted event state.
 *
 * Stale open/recover events are held back only inside the expected-offline window, and the
 * notified marker is cleared so an ongoing stale report alerts again after that window ends.
 */
internal fun planNotice(
    state: OpsEventState,
    prefs: OpsPrefs,
    nowWall: Long,
    canDeliver: Boolean,
    quiet: Boolean,
    expectedOffline: Boolean,
): OpsNoticePlan {
    var notified = state.notified
    var recovered = state.recovered
    if (expectedOffline) {
        val staleKeys = state.active.values.filter { it.code == "stale" }
            .map { OpsPolicy.eventKey(it) }.toSet()
        if (staleKeys.isNotEmpty()) notified = notified - staleKeys
        recovered = recovered.filterValues { it.code != "stale" }
    }
    val working = state.copy(notified = notified, recovered = recovered)
    if (!prefs.enabled || !prefs.notify || !canDeliver || quiet) {
        return OpsNoticePlan(OpsNoticeAction.NONE, working)
    }

    val alertActive = state.active.filterValues { !(expectedOffline && it.code == "stale") }
    val newOpen = alertActive.filter { (key, event) -> notified[key] != event.seq }
    val repeatDue =
        alertActive.isNotEmpty() &&
            prefs.repeatMin > 0 &&
            notified.isNotEmpty() &&
            nowWall - state.lastNoticeAt >= prefs.repeatMin.toLong() * 60L
    if (newOpen.isNotEmpty() || repeatDue) {
        val next = notified.toMutableMap()
        alertActive.forEach { (key, event) -> next[key] = event.seq }
        return OpsNoticePlan(
            OpsNoticeAction.POST_OPEN,
            working.copy(notified = next, noticeState = "open", lastNoticeAt = nowWall),
        )
    }
    if (alertActive.isEmpty() && recovered.isNotEmpty()) {
        return OpsNoticePlan(
            OpsNoticeAction.POST_RECOVERY,
            working.copy(recovered = emptyMap(), noticeState = "recovery"),
        )
    }
    if (alertActive.isEmpty() && recovered.isEmpty()) {
        if (state.noticeState == "open") {
            return OpsNoticePlan(OpsNoticeAction.CANCEL, working.copy(noticeState = "none"))
        }
        return OpsNoticePlan(OpsNoticeAction.NONE, working)
    }
    return OpsNoticePlan(OpsNoticeAction.NONE, working)
}
