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
import site.litzs.pulse.reader.cast.BrowserProgress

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
    val follow = resumed && !r.busy && !r.visible && r.page == null && r.draft == null &&
        r.selection == null && !r.cast.showing && r.changeAt < 0 && !r.previewing
    LaunchedEffect(r, follow) {
        if (follow) {
            r.rememberFollowedPage()
            BrowserProgress.changes.collect { r.receiveBrowserPosition() }
        }
    }
    DisposableEffect(r, owner) {
        val ctx=r.context
        val power=ctx.getSystemService(android.os.PowerManager::class.java)
        val lock=ctx.getSystemService(android.app.KeyguardManager::class.java)
        val clock=ReadingClock {chapter,duration->Notebook.log(ctx,r.book,chapter,duration)}
        fun reading()=resumed && !r.busy && r.error.isBlank() && r.pendingSection<0 &&
            r.page==null && r.draft==null && !r.visible && r.filterSeed==null &&
            r.changeAt<0 && r.external.isEmpty() && r.footnote==null
        fun observe(paused:Boolean=false) {
            val eligible=!paused && reading() && power?.isInteractive!=false && lock?.isKeyguardLocked!=true
            clock.sample(SystemClock.elapsedRealtime(),if(eligible)r.position.section else null)
        }
        val screen=object:android.content.BroadcastReceiver(){
            override fun onReceive(c:android.content.Context?,event:android.content.Intent?){
                observe(event?.action==android.content.Intent.ACTION_SCREEN_OFF)
            }
        }
        val filter=android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
            addAction(android.content.Intent.ACTION_SCREEN_ON)
        }
        androidx.core.content.ContextCompat.registerReceiver(ctx,screen,filter,androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        val job=r.scope.launch {
            while(isActive){delay(10000);if(resumed && r.paced)r.updatePace();observe()}
        }
        val pager=r.scope.launch {
            snapshotFlow { r.position.section to reading() }.collect {observe()}
        }
        val obs=LifecycleEventObserver { _,event->
            when(event){
                Lifecycle.Event.ON_RESUME->{resumed=true;if(r.paced)r.updatePace();observe()}
                Lifecycle.Event.ON_PAUSE->{
                    resumed=false
                    observe(true)
                    r.persist(true)
                }
                Lifecycle.Event.ON_STOP->{resumed=false;observe(true)}
                else->Unit
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose {
            owner.lifecycle.removeObserver(obs)
            r.editions.clear()
            ctx.unregisterReceiver(screen)
            observe(true)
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
    DisposableEffect(style.portrait, a) {
        val old = a.requestedOrientation
        if (style.portrait)
            a.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { if (style.portrait) a.requestedOrientation = old }
    }
    val casting = r.cast.server != null
    DisposableEffect(style.brightness, style.awake, a, resumed, r.auto, casting) {
        val w = a.window
        val old = w.attributes.screenBrightness
        val kept = w.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        if (resumed) {
            if (style.brightness >= 0)
                w.attributes =
                    w.attributes.apply {
                        screenBrightness = style.brightness.coerceAtLeast(1) / 100f
                    }
            if (style.awake || r.auto || casting) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
