package site.litzs.pulse.data

import android.content.Context
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** The durable state contains opaque identity/window keys, times, and percentage counters only. */
internal class QuotaWatchStore(private val app: Context) {
    private val prefs = app.getSharedPreferences("quota_alert_prefs", Context.MODE_PRIVATE)
    private val legacy = app.getSharedPreferences("quota_alert_state", Context.MODE_PRIVATE)

    val defaults get() = QuotaAlertPrefs(
        enabled = prefs.getBoolean("enabled", false),
        threshold = prefs.getInt("threshold", QUOTA_ALERT_DEFAULT_THRESHOLD)
            .takeIf { it in 1..100 } ?: QUOTA_ALERT_DEFAULT_THRESHOLD,
    )
    val enabled get() = prefs.getBoolean("watching", false) || defaults.enabled
    val configured get() = prefs.contains("watches") || defaults.enabled
    val minimum get() = prefs.getLong("auth_changed_at", 0L)

    fun reset(defaults: QuotaAlertPrefs, minimum: Long = this.minimum) {
        prefs.edit().remove("watches").remove("watching")
            .putBoolean("enabled", defaults.enabled)
            .putInt("threshold", defaults.threshold)
            .putLong("auth_changed_at", minimum)
            .apply()
        legacy.edit().remove("state").apply()
    }

    fun read(): Map<String, QuotaWatch> {
        val raw = prefs.getString("watches", null) ?: return emptyMap()
        val saved = JSONObject(raw)
        return saved.keys().asSequence().associateWith { saved.getJSONObject(it).watch() }
    }

    /** Migrate the previous blanket opt-in once, only for existing visible percentage accounts. */
    fun migrate(account: String, meters: Collection<QuotaMeter>): Map<String, QuotaWatch> {
        val old = defaults
        if (!old.enabled) return emptyMap()
        val prior = legacy.getString("state", null)?.let { raw ->
            runCatching { JSONObject(raw).lowState() }.getOrNull()
        } ?: QuotaAlertState()
        if (prior.account.isNotEmpty() && prior.account != account) return emptyMap()
        return meters.filter { it.visible && it.subscription.windows.isNotEmpty() }.associate { meter ->
            val prefix = quotaAlertSubscriptionHash(meter.subscription.id, meter.generation) + ":"
            val low = prior.low.filterTo(mutableSetOf()) { it.startsWith(prefix) }
            val held = if (low.isEmpty()) QuotaAlertState() else prior.copy(low = low)
            meter.key to QuotaWatch(version = UUID.randomUUID().toString(), low = old.threshold, lowState = held)
        }
    }

    fun write(watches: Map<String, QuotaWatch>, active: Boolean): Boolean {
        val raw = if (watches.isEmpty()) null else JSONObject().apply {
            watches.forEach { (key, watch) -> put(key, watch.json()) }
        }.toString()
        val migrating = defaults.enabled
        if (!migrating && raw == prefs.getString("watches", null) && active == enabled) return false
        prefs.edit().putString("watches", raw).putBoolean("watching", active)
            .putBoolean("enabled", false).apply()
        if (migrating) legacy.edit().remove("state").apply()
        return true
    }
}

private fun QuotaUsage.json() = JSONObject()
    .put("target", target).put("since", since).put("used", used).put("done", done)
    .put("previous", previous?.let {
        JSONObject().put("at", it.at).put("remaining", it.remaining).put("reset", it.reset)
    })

private fun JSONObject.usage() = QuotaUsage(
    target = getInt("target").also { require(it in 1..100) },
    since = getLong("since"),
    used = getDouble("used").also { require(it.isFinite() && it >= 0.0) },
    done = getBoolean("done"),
    previous = optJSONObject("previous")?.let {
        QuotaSample(
            it.getLong("at"),
            it.getDouble("remaining").also { value -> require(value in 0.0..100.0) },
            it.optLong("reset").takeIf { reset -> reset > 0L },
        )
    },
)

private fun QuotaWatch.json() = JSONObject()
    .put("version", version).put("window", windowHash)
    .put("paused", paused).put("capture", captureVersion)
    .put("captureSince", captureSince).put("captureFailed", captureFailed)
    .put("disabledDailySentOn", disabledDailySentOn)
    .put("task", task?.json()).put("daily", daily?.json()).put("threshold", low)
    .put("account", lowState.account).put("notice", lowState.noticeState)
    .put("low", JSONArray(lowState.low.sorted()))

private fun JSONObject.lowState(): QuotaAlertState {
    val keys = optJSONArray("low") ?: JSONArray()
    return QuotaAlertState(
        account = optString("account", ""),
        low = (0 until keys.length()).mapNotNull { keys.optString(it).takeIf(String::isNotBlank) }.toSet(),
        noticeState = optString("notice", "none").takeIf { it == "open" || it == "recovery" } ?: "none",
    )
}

private fun JSONObject.watch() = QuotaWatch(
    version = getString("version"),
    windowHash = getString("window"),
    paused = optBoolean("paused"),
    captureVersion = optString("capture", ""),
    captureSince = optLong("captureSince"),
    captureFailed = optBoolean("captureFailed"),
    disabledDailySentOn = optLong("disabledDailySentOn").takeIf { it > 0L },
    task = optJSONObject("task")?.usage(),
    daily = optJSONObject("daily")?.usage(),
    low = optInt("threshold").takeIf { it in 1..100 },
    lowState = lowState(),
)
