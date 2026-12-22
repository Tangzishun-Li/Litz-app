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
)

private fun quotaDigest(raw: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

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

internal fun quotaAlertSubscriptionHash(id: String): String = quotaDigest("sub\n$id")

internal fun quotaAlertWindowKey(
    subscriptionId: String,
    label: String,
    resetsAt: Long?,
): String =
    quotaAlertSubscriptionHash(subscriptionId) + ":" +
        quotaDigest("window\n$label\n${resetsAt ?: 0L}")

internal fun scanQuotaAlerts(
    subscriptions: List<Subscription>,
    failures: Set<String>,
    now: Long,
    threshold: Int,
    minMeasuredAt: Long = 0L,
    maxAgeSeconds: Long = QUOTA_ALERT_MAX_AGE_SECONDS,
): QuotaAlertScan {
    require(threshold in 1..100)
    val low = LinkedHashSet<String>()
    val unavailable = HashSet<String>()
    for (subscription in subscriptions) {
        val subHash = quotaAlertSubscriptionHash(subscription.id)
        val measured = subscription.measuredAt
        val age = measured?.let { now - it }
        if (
            subscription.id in failures ||
                measured == null ||
                measured < minMeasuredAt ||
                age == null ||
                age !in 0..maxAgeSeconds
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
            if (window.remaining <= threshold) {
                low += quotaAlertWindowKey(subscription.id, window.label, window.resetsAt)
            }
        }
    }
    return QuotaAlertScan(low = low, unavailable = unavailable)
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
    val preserved =
        base.low.filterTo(LinkedHashSet()) { key ->
            scan.unavailable.any { subHash -> key.startsWith("$subHash:") }
        }
    val low = LinkedHashSet<String>(preserved).apply { addAll(scan.low) }
    val next = base.copy(account = account, low = low)
    if (low.isNotEmpty()) {
        return when {
            base.noticeState == "open" -> QuotaAlertPlan(QuotaAlertAction.NONE, next)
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
                QuotaAlertPlan(QuotaAlertAction.NONE, next.copy(noticeState = "open"))
            }
        "recovery" -> QuotaAlertPlan(QuotaAlertAction.NONE, next.copy(noticeState = "recovery"))
        else -> QuotaAlertPlan(QuotaAlertAction.NONE, next.copy(noticeState = "none"))
    }
}
