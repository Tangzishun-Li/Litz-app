package site.litzs.pulse.data

/**
 * Shared freshness rules for the Android device list, workbench and quota display.
 * Missing timestamps, failed refreshes and confirmed offline hosts stay distinct;
 * an old sample is never promoted to a fresh reading or rewritten as zero.
 */
internal const val DEVICE_FRESH_SECONDS = 35L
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
    if (declared == "offline" || online == false) return Freshness.Offline
    if (declared == "missing") return Freshness.Missing
    if (seen <= 0L || now <= 0L) return Freshness.Missing
    if (declared == "stale") return Freshness.Stale
    if (!cpuKnown && !memoryKnown) return Freshness.Missing
    return if (now - seen in 0..DEVICE_FRESH_SECONDS) Freshness.Valid else Freshness.Stale
}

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
