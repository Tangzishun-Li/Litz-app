package site.litzs.pulse.ops

import android.content.Context

/** Local, non-secret preferences. No account payload or payload-derived value is stored here. */
internal object OpsPrefsStore {
    private const val FILE = "ops_prefs"

    fun read(context: Context): OpsPrefs {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val defaults = OpsPrefs()
        val interval = prefs.getInt("interval_min", defaults.intervalMin)
            .takeIf { it in 15..1440 } ?: defaults.intervalMin
        val repeat = prefs.getInt("repeat_min", defaults.repeatMin)
            .takeIf { it == 0 || it in 30..10080 } ?: defaults.repeatMin
        return OpsPrefs(
            enabled = prefs.getBoolean("enabled", defaults.enabled),
            card = prefs.getBoolean("card", defaults.card),
            notify = prefs.getBoolean("notify", defaults.notify),
            faultHigh = prefs.getBoolean("fault_high", defaults.faultHigh),
            intervalMin = interval,
            repeatMin = repeat,
            quietStart = prefs.getInt("quiet_start", defaults.quietStart).takeIf { it in -1..1439 }
                ?: defaults.quietStart,
            quietEnd = prefs.getInt("quiet_end", defaults.quietEnd).takeIf { it in -1..1439 }
                ?: defaults.quietEnd,
            offlineStart = prefs.getInt("offline_start", defaults.offlineStart).takeIf { it in -1..1439 }
                ?: defaults.offlineStart,
            offlineEnd = prefs.getInt("offline_end", defaults.offlineEnd).takeIf { it in -1..1439 }
                ?: defaults.offlineEnd,
        )
    }

    fun write(context: Context, prefs: OpsPrefs) {
        val valid = OpsPolicy.validatePrefs(prefs)
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", valid.enabled)
            .putBoolean("card", valid.card)
            .putBoolean("notify", valid.notify)
            .putBoolean("fault_high", valid.faultHigh)
            .putInt("interval_min", valid.intervalMin)
            .putInt("repeat_min", valid.repeatMin)
            .putInt("quiet_start", valid.quietStart)
            .putInt("quiet_end", valid.quietEnd)
            .putInt("offline_start", valid.offlineStart)
            .putInt("offline_end", valid.offlineEnd)
            .apply()
    }
}
