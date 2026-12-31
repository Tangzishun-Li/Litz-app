package site.litzs.pulse.data

import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/** Keep the external window off Litz's own screens, including the permission and account pages. */
internal object FloatingLyricsVisibility : Application.ActivityLifecycleCallbacks {
    private var started = 0
    private val active = MutableStateFlow(false)
    val visible = active.asStateFlow()

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(this)

    override fun onActivityStarted(activity: Activity) {
        started++
        active.value = true
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
        active.value = started > 0
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

internal data class FloatingPlayback(val id: Long, val track: Track)

internal fun Deck.floatingPlayback(): FloatingPlayback? {
    if (!playing || loading || ended || dismissed || bookMix != null) return null
    val song = track?.takeIf { it.song } ?: return null
    return FloatingPlayback(currentId ?: return null, song)
}

/** Owned exclusively by the live Media3 session; never starts an independent service. */
internal class FloatingLyricsController(
    private val app: Context,
    scope: CoroutineScope,
    private val playhead: (Long) -> Long?,
) {
    private val foreground = FloatingLyricsVisibility.visible
    private var window: FloatingLyricsWindow? = null
    private var screenOff = false
    private val privacy by lazy { MusicRoutes.prefs(app) }
    private val power by lazy { app.getSystemService(PowerManager::class.java) }
    private val lock by lazy { app.getSystemService(KeyguardManager::class.java) }

    private val worker = scope.launch {
        val options = MutableStateFlow(FloatingLyricsOptions())
        try {
            FloatingLyricsPrefs.observe(app).onEach {
                options.value = it
                if (!it.enabled) hide()
            }.map { it.enabled }.distinctUntilChanged().collectLatest { enabled ->
                if (!enabled) return@collectLatest
                try {
                    playback().collectLatest { song ->
                        if (song != null) {
                            // Avoid attaching a window during short activity recreation gaps.
                            delay(180)
                            if (canShow() && LitzPlayer.state.value.floatingPlayback() == song)
                                display(song, options)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    // Keep listening for a fresh opt-in if an OEM window service disappears.
                    FloatingLyricsPrefs.update(app) { it.copy(enabled = false) }
                } finally {
                    release()
                }
            }
        } finally {
            release()
        }
    }

    private fun playback(): Flow<FloatingPlayback?> = combine(
        LitzPlayer.state, foreground, Part.revision, changes(),
    ) { deck, visible, _, _ ->
        if (visible || !deck.playing || !canShow()) null else deck.floatingPlayback()
    }.distinctUntilChanged().onEach {
        // A cancelled provider request may take a while to unwind. Clear its old text first.
        hide()
    }

    private fun canShow(): Boolean {
        if (foreground.value || screenOff || !Part.MUSIC.enabled(app) ||
            privacy.getBoolean("hide-song", false) || power?.isInteractive != true ||
            lock?.isKeyguardLocked != false || lock?.isDeviceLocked != false) return false
        if (FloatingLyricsPrefs.permitted(app)) return true
        FloatingLyricsPrefs.update(app) { it.copy(enabled = false) }
        return false
    }

    private fun changes(): Flow<Unit> = callbackFlow {
        screenOff = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOff = intent.action == Intent.ACTION_SCREEN_OFF
                if (screenOff) hide()
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == null || key == "hide-song") {
                if (prefs.getBoolean("hide-song", false)) hide()
                trySend(Unit)
            }
        }
        val ops = app.getSystemService(AppOpsManager::class.java)
        val changed = AppOpsManager.OnOpChangedListener { _, _ -> trySend(Unit) }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        privacy.registerOnSharedPreferenceChangeListener(listener)
        val watching = try {
            ops?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.packageName, changed)
            ops != null
        } catch (_: RuntimeException) {
            // The playback sampler still rechecks permission on every update.
            false
        }
        trySend(Unit)
        awaitClose {
            privacy.unregisterOnSharedPreferenceChangeListener(listener)
            if (watching) runCatching { ops?.stopWatchingMode(changed) }
            runCatching { app.unregisterReceiver(receiver) }
        }
    }.conflate()

    private suspend fun display(song: FloatingPlayback, options: StateFlow<FloatingLyricsOptions>) {
        combine(FloatingLyricsFeed.observe(app, song.track), LitzPlayer.state, options) { lyrics, deck, style ->
            if (style.enabled && deck.floatingPlayback() == song) lyrics to style else null
        }.collectLatest { frame ->
            val sheet = frame?.first
            if (frame == null || sheet == null) {
                hide()
                return@collectLatest
            }
            val style = frame.second
            // The service already samples at 500 ms. Wake in between only at a real lyric
            // boundary, and always read the decoder clock again after seeks or buffering.
            while (true) {
                val position = playhead(song.id)
                if (position == null || !canShow() || !options.value.enabled ||
                    LitzPlayer.state.value.floatingPlayback() != song) {
                    hide()
                    return@collectLatest
                }
                val line = sheet.at(position, style.translation)
                if (line == null) hide() else draw(line, style)
                val wait = sheet.nextDelayMs(position) ?: return@collectLatest
                if (wait > 500L) return@collectLatest
                delay(wait.coerceAtLeast(16L))
            }
        }
    }

    private fun draw(line: FloatingLine, style: FloatingLyricsOptions) {
        val target = window ?: FloatingLyricsWindow(app).also { window = it }
        // Only the window knows whether the last line survived a display reconfiguration.
        if (!target.render(line, style) && canShow()) {
            FloatingLyricsPrefs.update(app) { it.copy(enabled = false) }
        }
    }

    private fun hide() {
        window?.hide()
    }

    private fun release() {
        window?.close()
        window = null
    }

    fun close() {
        worker.cancel()
        release()
    }
}
