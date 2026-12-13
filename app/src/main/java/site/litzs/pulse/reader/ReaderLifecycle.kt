package site.litzs.pulse.reader

import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.*

@OptIn(FlowPreview::class)
@Composable
internal fun ReaderLifecycle(r: ReadingSession) {
    val a = LocalActivity.current as? MainActivity
    val owner = LocalLifecycleOwner.current
    val style = r.style
    var resumed by remember {
        mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    LaunchedEffect(r) {
        snapshotFlow { r.position }.drop(1).debounce(550).collect { r.persist(false) }
    }
    DisposableEffect(r, owner) {
        fun active() = resumed && !r.busy && r.error.isBlank() && r.pendingSection < 0
        var start = if (active()) SystemClock.elapsedRealtime() else -1L
        var i = r.position.section
        fun tally() {
            if (start < 0) return
            val now = SystemClock.elapsedRealtime()
            val d = (now - start) / 1000
            if (d > 0) {
                Notebook.log(r.context, r.book, i, d)
                start += d * 1000
            }
            i = r.position.section
        }
        val job =
            r.scope.launch {
                while (isActive) {
                    delay(10000)
                    tally()
                }
            }
        val pager =
            r.scope.launch {
                snapshotFlow { r.position.section to active() }
                    .collect { (section, reading) ->
                        tally()
                        if (!reading) start = -1
                        else if (start < 0) start = SystemClock.elapsedRealtime()
                        i = section
                    }
            }
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resumed = true
                    if (active()) start = SystemClock.elapsedRealtime()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    tally()
                    start = -1
                    resumed = false
                    r.persist(true)
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose {
            owner.lifecycle.removeObserver(obs)
            tally()
            pager.cancel()
            job.cancel()
            r.persist(true)
        }
    }
    LaunchedEffect(r.auto, r.page, r.draft, resumed, r.visible, style.rate) {
        if (r.auto && resumed && r.page == null && r.draft == null && !r.visible) {
            while (isActive) {
                delay(style.rate * 1000L)
                if (r.selection == null && r.footnote == null && r.external.isEmpty()) {
                    val last = r.position
                    r.turn(true)
                    delay(750)
                    if (last == r.position && r.position.section >= r.count - 1) r.auto = false
                }
            }
        }
    }
    if (a == null) return
    val keys = style.volume && r.page == null && r.draft == null && resumed
    DisposableEffect(keys, a) {
        if (keys) a.pageKey = r::turn
        onDispose { a.pageKey = null }
    }
    DisposableEffect(style.portrait, a) {
        val old = a.requestedOrientation
        if (style.portrait)
            a.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { if (style.portrait) a.requestedOrientation = old }
    }
    DisposableEffect(style.brightness, style.awake, a, resumed, r.auto) {
        val w = a.window
        val old = w.attributes.screenBrightness
        val kept = w.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        if (resumed) {
            if (style.brightness >= 0)
                w.attributes =
                    w.attributes.apply {
                        screenBrightness = style.brightness.coerceAtLeast(1) / 100f
                    }
            if (style.awake || r.auto) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (w.attributes.screenBrightness != old)
                w.attributes = w.attributes.apply { screenBrightness = old }
            if (!kept) w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(style.hideBars, r.background, a, resumed) {
        val w = a.window
        val ctl = WindowCompat.getInsetsController(w, w.decorView)
        val status = ctl.isAppearanceLightStatusBars
        val nav = ctl.isAppearanceLightNavigationBars
        val behavior = ctl.systemBarsBehavior
        if (resumed) {
            val bright = r.background.luminance() > .45f
            ctl.isAppearanceLightStatusBars = bright
            ctl.isAppearanceLightNavigationBars = bright
            if (style.hideBars) {
                ctl.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctl.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (style.hideBars) ctl.show(WindowInsetsCompat.Type.systemBars())
            ctl.isAppearanceLightStatusBars = status
            ctl.isAppearanceLightNavigationBars = nav
            ctl.systemBarsBehavior = behavior
        }
    }
}
