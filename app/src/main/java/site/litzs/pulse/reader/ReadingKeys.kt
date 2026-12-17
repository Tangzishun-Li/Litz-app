package site.litzs.pulse.reader

import android.view.KeyEvent
import android.view.Window
import android.webkit.WebView
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.focusable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part

internal val ReadingSession.acceptsPageKeys:Boolean
    get() = !visible && !cast.showing && page==null && draft==null && !busy && error.isEmpty() &&
        !viewingPicture && selection==null && footnote==null && external.isBlank() &&
        filterSeed==null && changeAt<0 && pendingSection<0 && !browsingResults && !inspecting &&
        !previewing && !savingEdition

/** Take ownership before Android's volume handling and the focused document see the key.
 *  A menu can open between DOWN and UP. Only finish presses that actually started here. */
internal class ReadingKeyDispatcher {
    var onPress: ((KeyEvent) -> Boolean)? = null
    private val held = mutableMapOf<Pair<Int, Int>, Long>()

    /** Only wrap the reading window for the lifetime of the surface. Delegate all other events. */
    fun attach(window: Window): () -> Unit {
        val previous = checkNotNull(window.callback)
        val reader = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                dispatch(event) || previous.dispatchKeyEvent(event)
        }
        window.callback = reader
        return {
            if (window.callback === reader) window.callback = previous
            held.clear()
        }
    }

    fun dispatch(event: KeyEvent): Boolean {
        if (onPress == null && held.isEmpty()) return false
        val key = event.deviceId to event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            if (held[key] != event.downTime) return false
            held.remove(key)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (held[key] == event.downTime) return true
        if (event.repeatCount != 0 || event.isLongPress || event.isCanceled) return false
        held.remove(key) // The previous release may have been delivered to a different window.
        if (onPress?.invoke(event) != true) return false
        held[key] = event.downTime
        return true
    }
}

/** Directional keys follow the visible spread. Page and volume keys follow reading order. */
internal fun ReadingSession.handlePageKey(event:KeyEvent):Boolean {
    if(!acceptsPageKeys || !(event.hasNoModifiers() ||
            (event.keyCode==KeyEvent.KEYCODE_SPACE && event.hasModifiers(KeyEvent.META_SHIFT_ON))))return false
    val volume=event.keyCode==KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode==KeyEvent.KEYCODE_VOLUME_UP
    if(!(if(volume) style.volume else style.pageKeys))return false
    val rtl=if(book.fixed)style.reverse && !style.strip else style.vertical && !style.original
    val forward=when(event.keyCode) {
        KeyEvent.KEYCODE_VOLUME_DOWN,KeyEvent.KEYCODE_PAGE_DOWN,KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_NAVIGATE_NEXT->true
        KeyEvent.KEYCODE_VOLUME_UP,KeyEvent.KEYCODE_PAGE_UP,KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_NAVIGATE_PREVIOUS->false
        KeyEvent.KEYCODE_DPAD_RIGHT->!rtl
        KeyEvent.KEYCODE_DPAD_LEFT->rtl
        KeyEvent.KEYCODE_SPACE->!event.isShiftPressed
        else->return false
    }
    return when(event.action) {
        KeyEvent.ACTION_DOWN->{
            if(!event.isCanceled && event.repeatCount==0 && !event.isLongPress) {
                auto=false
                turn(forward)
            }
            true
        }
        KeyEvent.ACTION_UP->true
        else->false
    }
}

/** Touch mode can clear Compose focus, and scrolling gives focus to the embedded WebView.
 *  Both are reading states. Leave editors and focused playback controls alone. */
@Composable
internal fun Modifier.readingKeys(r:ReadingSession):Modifier {
    val activity=LocalActivity.current as? MainActivity
    val view=LocalView.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val active=Part.READER in LocalParts.current && LocalWindowInfo.current.isWindowFocused &&
        state==Lifecycle.State.RESUMED && r.acceptsPageKeys
    val requester=remember(r){FocusRequester()}
    var childFocused by remember(r){mutableStateOf(false)}
    fun available():Boolean {
        if(!active || !view.hasWindowFocus() || lifecycle.currentState!=Lifecycle.State.RESUMED ||
            !Part.READER.enabled(r.context))return false
        val target=view.rootView.findFocus()
        if(target?.onCheckIsTextEditor()==true)return false
        if(target is WebView)return !r.native && !r.book.fixed
        return !childFocused && (target==null || target===view)
    }
    LaunchedEffect(active,requester) {
        if(available() && view.rootView.findFocus() !is WebView)requester.requestFocus()
    }
    val dispatcher=activity?.pageKeys
    if(activity!=null) {
        DisposableEffect(activity) {
            val detach=activity.pageKeys.attach(activity.window)
            onDispose { detach() }
        }
    }
    if(dispatcher!=null && active) {
        DisposableEffect(dispatcher,r,view,lifecycle) {
            val press:(KeyEvent)->Boolean={available() && r.handlePageKey(it)}
            dispatcher.onPress=press
            onDispose {if(dispatcher.onPress===press)dispatcher.onPress=null}
        }
    }
    // Embedded surfaces outside MainActivity still receive Compose keyboard events.
    return this.onPreviewKeyEvent {key->
        dispatcher==null && available() && r.handlePageKey(key.nativeKeyEvent)
    }.focusRequester(requester).onFocusChanged {childFocused=it.hasFocus && !it.isFocused}.focusable(enabled=active)
}
