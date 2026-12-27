package site.litzs.pulse.data

import java.util.Locale

/**
 * Shared freshness rules for the Android device list, workbench and quota display.
 * Missing timestamps, failed refreshes and confirmed offline hosts stay distinct;
 * an old sample is never promoted to a fresh reading or rewritten as zero.
 */
internal const val DEVICE_FRESH_SECONDS = 35L
internal const val FLEET_CACHE_MAX_AGE_SECONDS = 60L
internal const val QUOTA_DISPLAY_MAX_AGE_SECONDS = 24L * 60L * 60L
internal const val CODEX_QUOTA_MAX_AGE_SECONDS = 2L * 60L * 60L

internal enum class Freshness {
    Valid,
    Stale,
    Missing,
    Offline,
}

internal enum class RouteFreshness {
    Online,
    Offline,
    Stale,
    Missing,
}

internal val Freshness.label: String
    get() = when (this) {
        Freshness.Valid -> "有效"
        Freshness.Stale -> "过期"
        Freshness.Missing -> "未采"
        Freshness.Offline -> "确证离线"
    }

internal fun NodeSample.freshness(now: Long): Freshness {
    val declared = status?.trim()?.lowercase()
    if (declared == "missing") return Freshness.Missing
    if (declared == "offline" || (online == false && declared != "stale")) return Freshness.Offline
    if (seen <= 0L || now <= 0L) return Freshness.Missing
    if (declared == "stale") return Freshness.Stale
    if (!cpuKnown && !memoryKnown) return Freshness.Missing
    return if (now - seen in 0..DEVICE_FRESH_SECONDS) Freshness.Valid else Freshness.Stale
}

/**
 * Current time expressed on the server's clock: the fleet snapshot's
 * `now` plus elapsed time measured locally since that snapshot was received.
 * Phone wall-clock time is never mixed with server sample timestamps.
 */
internal data class FleetClock(
    val serverNow: Long,
    val elapsedSeconds: Long,
    val hasReceipt: Boolean = true,
    val cached: Boolean = false,
    val failure: String? = null,
) {
    val elapsed: Long get() = elapsedSeconds.coerceAtLeast(0L)

    val reference: Long
        get() {
            if (serverNow <= 0L) return 0L
            val delta = elapsed
            return if (delta > Long.MAX_VALUE - serverNow) Long.MAX_VALUE else serverNow + delta
        }

    val expired: Boolean get() =
        failure != null || cached || !hasReceipt || serverNow <= 0L || elapsed > FLEET_CACHE_MAX_AGE_SECONDS

    // A previous process cannot prove how many midnights have passed.
    val trafficReference: Long get() = if (hasReceipt) reference else 0L

    fun secondsToBeijingMidnight(): Long? {
        val current = trafficReference.takeIf { it > 0L } ?: return null
        return 86400L - (current % 86400L + 28800L) % 86400L
    }
}

internal fun Fleet.receiptClock(elapsedMillis: Long): FleetClock {
    val known = receivedElapsed in 1..elapsedMillis
    return FleetClock(now, if (known) (elapsedMillis - receivedElapsed) / 1000L else 0L, known, cached || !known)
}

/** Only a failure of this grant and this exact receipt can demote a live sample. */
internal data class FleetFailure(
    val authEpoch: Long, val fleetRevision: Long, val deviceRevision: Int,
    val serverNow: Long?, val receivedElapsed: Long?, val message: String,
)

internal fun SettingsState.monitorClock(
    elapsedMillis: Long,
    failed: FleetFailure?,
    deviceRevision: Int = Part.deviceRevision.value,
): FleetClock {
    val clock = fleet?.receiptClock(elapsedMillis) ?: FleetClock(0L, 0L, hasReceipt = false)
    if (fleetRevision % 2L != 0L)
        return clock.copy(failure = "监控授权未通过，请核对时间和绑定，待新采样后手动刷新")
    if (failed == null || failed.authEpoch != fleetAuthEpoch || failed.fleetRevision != fleetRevision ||
        failed.deviceRevision != deviceRevision || failed.serverNow != fleet?.now ||
        failed.receivedElapsed != fleet?.receivedElapsed) return clock
    return clock.copy(failure = failed.message)
}

/** Wake only at changes to a bitmap's status, independently of network polling. */
internal fun Fleet.nextStatusDelayMillis(elapsedMillis: Long): Long? {
    val clock = receiptClock(elapsedMillis)
    if (clock.expired) return null
    var boundary = FLEET_CACHE_MAX_AGE_SECONDS + 1
    fun include(at: Long) {
        if (at <= 0L) return
        val age = now - at
        if (age in 0..DEVICE_FRESH_SECONDS) {
            val atSecond = DEVICE_FRESH_SECONDS + 1 - age
            if (atSecond > clock.elapsed) boundary = minOf(boundary, atSecond)
        }
    }
    for (node in nodes.values) node?.let { include(it.seen) }
    desktop?.let { include(it.checked) }
    return boundary * 1000L - (elapsedMillis - receivedElapsed)
}

internal fun Fleet.sourceMissing(id: String): Boolean =
    if (id == "seoul" || id in linked) localMissing else hubMissing

internal fun Fleet.clockAt(elapsedSeconds: Long = 0L): FleetClock =
    FleetClock(now, elapsedSeconds.coerceAtLeast(0L))

internal fun Fleet.sampleFreshness(
    node: NodeSample?,
    elapsedSeconds: Long = 0L,
): Freshness = node?.freshness(clockAt(elapsedSeconds).reference) ?: Freshness.Missing

/**
 * Save decisions keep a monotonic server-time high-water mark. Older reports
 * are rejected; equal/unknown times may merge data but never refresh the UI
 * receipt or claim a fresh reading.
 */
internal enum class FleetSaveResult {
    Rejected,
    Accepted,
    Advanced,
}

internal val FleetSaveResult.applied: Boolean
    get() = this != FleetSaveResult.Rejected

/**
 * A network action may only commit while its module is still enabled and the
 * exact profile, installation binding, and authorization epoch captured before
 * the request are unchanged. A disable/re-enable cycle changes the epoch or the
 * action attempt and therefore cannot resurrect the old request.
 */
internal fun fleetSaveCommitAllowed(
    moduleEnabled: Boolean,
    expectedProfile: Pairing,
    currentProfile: Pairing?,
    expectedScope: QuotaScope?,
    currentPairing: Pairing?,
    currentBinding: String?,
    currentAuthEpoch: Long,
    expectedRevision: Int? = null,
    currentRevision: Int = 0,
    attemptActive: Boolean = true,
): Boolean =
    moduleEnabled &&
        attemptActive &&
        (expectedRevision == null || expectedRevision == currentRevision) &&
        (expectedRevision == null ||
            expectedScope?.moduleRevision == null ||
            expectedRevision == expectedScope.moduleRevision) &&
        currentProfile == expectedProfile &&
        (expectedScope == null ||
            expectedScope.sameAccount(currentPairing, currentBinding, currentAuthEpoch))

internal fun fleetSaveResult(incomingNow: Long, previousHighWater: Long): FleetSaveResult {
    val incoming = incomingNow.coerceAtLeast(0L)
    val previous = previousHighWater.coerceAtLeast(0L)
    return when {
        incoming > 0L && incoming < previous -> FleetSaveResult.Rejected
        incoming > 0L && incoming > previous -> FleetSaveResult.Advanced
        else -> FleetSaveResult.Accepted
    }
}

internal enum class FleetReceiptEffect {
    Keep,
    ClearFresh,
    RefreshFresh,
}

internal fun FleetSaveResult.receiptEffect(incomingNow: Long): FleetReceiptEffect =
    when {
        this == FleetSaveResult.Advanced && incomingNow > 0L -> FleetReceiptEffect.RefreshFresh
        this == FleetSaveResult.Accepted && incomingNow <= 0L -> FleetReceiptEffect.ClearFresh
        else -> FleetReceiptEffect.Keep
    }

internal fun serverTimeFromHttpDate(value: String?): Long? {
    val header = value?.trim().orEmpty()
    if (header.isEmpty()) return null
    return runCatching {
            java.time.ZonedDateTime.parse(
                header,
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME,
            ).toEpochSecond()
        }
        .getOrNull()
        ?.takeIf { it > 0L }
}

/**
 * Device-detail resource rows. Missing legacy fields stay explicit instead of
 * being rendered as zero cores, zero capacity or zero uptime; a value that was
 * actually sampled as zero remains a real zero.
 */
internal fun NodeSample.resourceDetails(): List<Pair<String, String>> =
    listOf(
        "处理器" to if (coresKnown) "$cores 核" else "未提供",
        "内存占用" to memoryDetail(),
        "磁盘占用" to diskDetail(),
        "持续运行" to if (uptimeKnown) uptimeDetail() else "未提供",
    )

internal fun monitorBytes(count: Long?): String {
    if (count == null || count < 0) return "未记录"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")
    var size = count.toDouble()
    var index = 0
    while (size >= 1024.0 && index < units.lastIndex) {
        size /= 1024.0
        index++
    }
    return String.format(Locale.ROOT, "%.1f %s", size, units[index])
}

internal fun NodeSample.trafficDetails(now: Long): List<Pair<String, String>> {
    val totals = traffic
    val day = totals?.takeIf { it.current(seen, now) }
    return listOf(
        "今日接收" to monitorBytes(day?.rxToday),
        "今日发送" to monitorBytes(day?.txToday),
        "累计接收" to monitorBytes(totals?.rxBytes),
        "累计发送" to monitorBytes(totals?.txBytes),
    )
}

internal fun flowStart(at: Long): String =
    java.time.Instant.ofEpochSecond(at).atOffset(java.time.ZoneOffset.ofHours(8))
        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT))

private fun NodeSample.memoryDetail(): String =
    when {
        memoryKnown && memoryGbKnown ->
            String.format(
                Locale.ROOT,
                "%.2f / %.2f GiB",
                memory * memoryGb / 100.0,
                memoryGb,
            )
        memoryKnown -> String.format(Locale.ROOT, "%.1f%% · 总量未提供", memory)
        memoryGbKnown -> String.format(Locale.ROOT, "总量 %.2f GiB · 占比未提供", memoryGb)
        else -> "未提供"
    }

private fun NodeSample.diskDetail(): String =
    when {
        diskKnown && diskGbKnown ->
            String.format(
                Locale.ROOT,
                "%.1f / %.1f GiB",
                disk * diskGb / 100.0,
                diskGb,
            )
        diskKnown -> String.format(Locale.ROOT, "%.1f%% · 总量未提供", disk)
        diskGbKnown -> String.format(Locale.ROOT, "总量 %.1f GiB · 占比未提供", diskGb)
        else -> "未提供"
    }

private fun NodeSample.uptimeDetail(): String =
    "${uptime / 86400} 天 ${uptime / 3600 % 24} 小时 ${uptime / 60 % 60} 分钟"

internal fun DesktopRoute.freshness(now: Long): RouteFreshness {
    if (checked <= 0L || now <= 0L || online == null) return RouteFreshness.Missing
    if (now - checked !in 0..DEVICE_FRESH_SECONDS) return RouteFreshness.Stale
    return if (online) RouteFreshness.Online else RouteFreshness.Offline
}

internal fun Subscription.quotaMaxAgeSeconds(): Long =
    if (id == AiProvider.CODEX.id) CODEX_QUOTA_MAX_AGE_SECONDS else QUOTA_DISPLAY_MAX_AGE_SECONDS

internal data class QuotaReading(
    val freshness: Freshness,
    val failed: Boolean,
    val measuredAt: Long?,
    val maxAgeSeconds: Long,
    val ageSeconds: Long?,
    val windows: List<QuotaWindow>,
) {
    fun reason(): String =
        when (freshness) {
            Freshness.Stale ->
                if (ageSeconds != null && ageSeconds > maxAgeSeconds) {
                    "距上次采样已超过 ${maxAgeSeconds / 3600} 小时"
                } else {
                    "采样时间无效"
                }
            Freshness.Missing ->
                if (measuredAt == null || measuredAt <= 0L) "缺少采样时间" else "缺少有效读数"
            Freshness.Valid, Freshness.Offline -> ""
        }
}

internal fun Subscription.quotaReading(now: Long, failed: Boolean = false): QuotaReading {
    val measured = measuredAt
    val maxAge = quotaMaxAgeSeconds()
    val age = measured?.let { now - it }
    val hasReading = windows.any { it.remaining in 0.0..100.0 } || balance.isNotBlank()
    val freshness =
        when {
            measured == null || measured <= 0L || now <= 0L -> Freshness.Missing
            age == null || age !in 0L..maxAge -> Freshness.Stale
            !hasReading -> Freshness.Missing
            else -> Freshness.Valid
        }
    val windows = if (freshness == Freshness.Valid) currentQuotaWindows(now) else emptyList()
    return QuotaReading(freshness, failed, measured, maxAge, age, windows)
}

internal fun Subscription.quotaFreshness(now: Long): Freshness = quotaReading(now).freshness

/** Windows that may be shown on pages and widget card faces for this reading. */
internal fun Subscription.quotaCardWindows(
    now: Long,
    failed: Boolean = false,
): List<QuotaWindow> = quotaReading(now, failed).windows

internal fun quotaBalancePrefix(failed: Boolean, fresh: Boolean): String =
    if (failed || !fresh) "上次余额" else "余额"
