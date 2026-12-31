package site.litzs.pulse.data

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/** Only presentation settings live here. No song, account or on-screen text is persisted. */
internal data class FloatingLyricsOptions(
    val enabled: Boolean = false,
    val fontSp: Int = 14,
    val widthPercent: Int = 65,
    val opacity: Int = 90,
    val darkText: Boolean = false,
    val locked: Boolean = false,
    val translation: Boolean = false,
    val xFraction: Float = .5f,
    val yFraction: Float = .08f,
) {
    fun bounded() = copy(
        fontSp = fontSp.coerceIn(11, 28),
        widthPercent = widthPercent.coerceIn(35, 95),
        opacity = opacity.coerceIn(45, 100),
        xFraction = if (xFraction.isFinite()) xFraction.coerceIn(0f, 1f) else .5f,
        yFraction = if (yFraction.isFinite()) yFraction.coerceIn(0f, 1f) else .08f,
    )
}

internal data class FloatingLine(val primary: String, val secondary: String = "")

internal object FloatingLyricsPrefs {
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("floating-lyrics", Context.MODE_PRIVATE)

    fun permitted(context: Context): Boolean = try {
        Settings.canDrawOverlays(context.applicationContext)
    } catch (_: RuntimeException) {
        false
    }

    fun read(context: Context): FloatingLyricsOptions = decode(prefs(context).all)

    internal fun decode(values: Map<String, *>): FloatingLyricsOptions {
        val defaults = FloatingLyricsOptions()
        return FloatingLyricsOptions(
            enabled = values["enabled"] == true,
            fontSp = values["font"] as? Int ?: defaults.fontSp,
            widthPercent = values["width"] as? Int ?: defaults.widthPercent,
            opacity = values["opacity"] as? Int ?: defaults.opacity,
            darkText = values["darkText"] == true,
            locked = values["locked"] == true,
            translation = values["translation"] == true,
            xFraction = values["x"] as? Float ?: defaults.xFraction,
            yFraction = values["y"] as? Float ?: defaults.yFraction,
        ).bounded()
    }

    // A drag, the player settings sheet and permission revocation can all update this file.
    // Always apply just the requested change to the latest options.
    @Synchronized
    fun update(context: Context, change: (FloatingLyricsOptions) -> FloatingLyricsOptions) {
        val file = prefs(context)
        val previous = decode(file.all)
        val next = change(previous).bounded()
        if (next == previous || next.enabled && !previous.enabled && !permitted(context)) return
        file.edit()
            .putBoolean("enabled", next.enabled)
            .putInt("font", next.fontSp)
            .putInt("width", next.widthPercent)
            .putInt("opacity", next.opacity)
            .putBoolean("darkText", next.darkText)
            .putBoolean("locked", next.locked)
            .putBoolean("translation", next.translation)
            .putFloat("x", next.xFraction)
            .putFloat("y", next.yFraction)
            .apply()
    }

    fun observe(context: Context): Flow<FloatingLyricsOptions> = callbackFlow {
        val file = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(decode(file.all))
        }
        file.registerOnSharedPreferenceChangeListener(listener)
        trySend(decode(file.all))
        awaitClose { file.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().distinctUntilChanged()
}
