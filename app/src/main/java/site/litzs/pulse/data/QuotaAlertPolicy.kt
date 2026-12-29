package site.litzs.pulse.data

import java.security.MessageDigest

internal const val QUOTA_ALERT_DEFAULT_THRESHOLD = 20
internal const val QUOTA_ALERT_MAX_AGE_SECONDS = 24L * 60L * 60L
internal const val QUOTA_ALERT_CHANNEL = "quota_alert"

/**
 * Low-balance alerts only evaluate fresh, valid percentage windows. Missing, failed,
 * expired or unauthorized readings remain unknown and are never treated as zero.
 */
internal data class QuotaAlertPrefs(
    val enabled: Boolean = false,
    val threshold: Int = QUOTA_ALERT_DEFAULT_THRESHOLD,
) {
    fun validated(): QuotaAlertPrefs {
        require(threshold in 1..100) { "低余量阈值需在 1% 到 100% 之间" }
        return this
    }
}

internal fun validateQuotaAlertPrefs(prefs: QuotaAlertPrefs): QuotaAlertPrefs = prefs.validated()

internal data class QuotaAlertState(
    val account: String = "",
    val low: Set<String> = emptySet(),
    val noticeState: String = "none",
)

internal enum class QuotaAlertAction { NONE, POST_LOW, POST_RECOVERY, CLEAR }

internal data class QuotaAlertPlan(val action: QuotaAlertAction, val state: QuotaAlertState)

internal data class QuotaAlertScan(
    val low: Set<String>,
    val unavailable: Set<String>,
    val tracked: Set<String>,
    val measured: Set<String>,
)

internal fun quotaDigest(raw: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .toHexString()

internal fun quotaAlertAccountKey(
    pairingUrl: String?,
    token: String?,
    binding: String,
    authEpoch: Long,
): String =
    quotaDigest(
        listOf(pairingUrl.orEmpty(), token.orEmpty(), binding, authEpoch.toString())
            .joinToString("\n")
    )

internal fun quotaAlertSubscriptionHash(id: String, generation: Long = 0L): String =
    quotaDigest("sub\n$id\n$generation")

/** A transient read has no persistent URI. Each explicit import still has a distinct lifetime. */
internal fun quotaWatchKey(
    account: String, id: String, generation: Long, document: String?, documentEpoch: Long,
): String {
    val origin = if (document != null) "file\n$documentEpoch\n$document" else "app"
    return quotaDigest("$account\n${quotaAlertSubscriptionHash(id, generation)}\n$origin")
}

internal fun quotaAlertWindowKey(
    subscriptionId: String,
    label: String,
    resetsAt: Long?,
    generation: Long = 0L,
): String =
    quotaAlertSubscriptionHash(subscriptionId, generation) + ":" +
        quotaDigest("window\n$label") + ":" + quotaDigest("reset\n${resetsAt ?: 0L}")

internal fun scanQuotaAlerts(
    subscriptions: List<Subscription>,
    failures: Set<String>,
    now: Long,
    threshold: Int,
    minMeasuredAt: Long = 0L,
    maxAgeSeconds: Long = QUOTA_ALERT_MAX_AGE_SECONDS,
    generations: Map<String, Long> = emptyMap(),
): QuotaAlertScan {
    require(threshold in 1..100)
    val low = LinkedHashSet<String>()
    val unavailable = HashSet<String>()
    val tracked = HashSet<String>()
    val measuredWindows = HashSet<String>()
    for (subscription in subscriptions) {
        val generation = generations[subscription.id] ?: 0L
        val subHash = quotaAlertSubscriptionHash(subscription.id, generation)
        tracked += subHash
        val measured = subscription.measuredAt
        val age = measured?.let { now - it }
        val maxAge = minOf(maxAgeSeconds, subscription.quotaMaxAgeSeconds())
        if (
            subscription.id in failures ||
                measured == null ||
                measured <= 0L ||
                measured < minMeasuredAt ||
                now <= 0L ||
                age == null ||
                age !in 0L..maxAge
        ) {
            unavailable += subHash
            continue
        }
        if (subscription.windows.isEmpty()) {
            // Balance-only providers do not expose a percentage; do not invent zero.
            unavailable += subHash
            continue
        }
        val current =
            subscription.currentQuotaWindows(now).filter {
                it.remaining.isFinite() && it.remaining in 0.0..100.0
            }
        if (current.isEmpty()) {
            // Passing the reset boundary is not evidence of a replenished quota.
            unavailable += subHash
            continue
        }
        for (window in current) {
            val key = quotaAlertWindowKey(subscription.id, window.label, window.resetsAt, generation)
            measuredWindows += key.substringBeforeLast(':')
            if (window.remaining <= threshold) low += key
        }
    }
    return QuotaAlertScan(low, unavailable, tracked, measuredWindows)
}

/**
 * Deduplicates an active low notification across refreshes and emits one recovery when
 * fresh data no longer shows any low window. Unavailable subscriptions keep their prior
 * low state so a failed or stale refresh cannot turn into a false recovery or a false zero.
 */
internal fun planQuotaAlert(
    previous: QuotaAlertState,
    account: String,
    prefs: QuotaAlertPrefs,
    scan: QuotaAlertScan,
    canDeliver: Boolean,
    moduleEnabled: Boolean = true,
): QuotaAlertPlan {
    if (!moduleEnabled || !prefs.enabled) {
        return QuotaAlertPlan(QuotaAlertAction.CLEAR, QuotaAlertState())
    }
    val base = if (previous.account == account) previous else QuotaAlertState(account = account)
    // A hidden, disconnected or replaced account leaves the watch list silently.
    // Recovery requires a fresh reading of the SAME window label, even after reset.
    val watched = base.low.filter { it.substringBefore(':') in scan.tracked }
    val preserved = watched.filterTo(LinkedHashSet()) { it.substringBeforeLast(':') !in scan.measured }
    val low = LinkedHashSet<String>(preserved).apply { addAll(scan.low) }
    val removed = base.low.isNotEmpty() && watched.isEmpty()
    if (removed && low.isEmpty()) return QuotaAlertPlan(QuotaAlertAction.CLEAR, QuotaAlertState())
    val next = base.copy(account = account, low = low, noticeState = if (removed) "none" else base.noticeState)
    if (low.isNotEmpty()) {
        return when {
            next.noticeState == "open" || scan.low.isEmpty() -> QuotaAlertPlan(QuotaAlertAction.NONE, next)
            canDeliver ->
                QuotaAlertPlan(QuotaAlertAction.POST_LOW, next.copy(noticeState = "open"))
            else -> QuotaAlertPlan(QuotaAlertAction.NONE, next)
        }
    }
    return when (base.noticeState) {
        "open" ->
            if (canDeliver) {
                QuotaAlertPlan(QuotaAlertAction.POST_RECOVERY, next.copy(noticeState = "recovery"))
            } else {
                QuotaAlertPlan(QuotaAlertAction.NONE, next.copy(low = watched.toSet(), noticeState = "open"))
            }
        "recovery" -> QuotaAlertPlan(QuotaAlertAction.NONE, next.copy(noticeState = "recovery"))
        else -> QuotaAlertPlan(QuotaAlertAction.NONE, next.copy(noticeState = "none"))
    }
}
