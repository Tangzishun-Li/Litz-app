package site.litzs.pulse.reader

import android.view.KeyEvent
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

internal val ReadingSession.acceptsPageKeys:Boolean
    get() = !visible && !cast.showing && page==null && draft==null && !busy && error.isEmpty() &&
        !viewingPicture && selection==null && footnote==null && external.isBlank() &&
        filterSeed==null && changeAt<0 && pendingSection<0 && !browsingResults && !inspecting

/** Directional keys follow the visible spread. Page and volume keys follow reading order. */
internal fun ReadingSession.handlePageKey(event:KeyEvent):Boolean {
    if(!acceptsPageKeys || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed ||
        (event.isShiftPressed && event.keyCode!=KeyEvent.KEYCODE_SPACE))return false
    val rtl=if(book.fixed)style.reverse && !style.strip else style.vertical && !style.original
    val forward=when(event.keyCode) {
        KeyEvent.KEYCODE_VOLUME_DOWN,KeyEvent.KEYCODE_VOLUME_UP->
            if(style.volume)event.keyCode==KeyEvent.KEYCODE_VOLUME_DOWN else return false
        KeyEvent.KEYCODE_PAGE_DOWN,KeyEvent.KEYCODE_DPAD_DOWN->true
        KeyEvent.KEYCODE_PAGE_UP,KeyEvent.KEYCODE_DPAD_UP->false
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

/** Own focus only while the reading surface is active. Editors and transport buttons retain theirs. */
@Composable
internal fun Modifier.readingKeys(r:ReadingSession):Modifier {
    val activity=LocalActivity.current as? MainActivity
    val view=LocalView.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active=LocalWindowInfo.current.isWindowFocused && lifecycle==Lifecycle.State.RESUMED && r.acceptsPageKeys
    val requester=remember(r){FocusRequester()}
    var focused by remember(r){mutableStateOf(false)}
    fun editing()=view.rootView.findFocus()?.onCheckIsTextEditor()==true
    LaunchedEffect(active,requester) {
        if(active && !editing())requester.requestFocus()
    }
    // Some devices deliver volume keys to Activity.onKeyDown after view dispatch.
    val volume=active && focused && r.style.volume
    DisposableEffect(activity,r,volume) {
        val turn:(Boolean)->Unit={forward->
            if(r.style.volume && r.acceptsPageKeys && !editing()) {
                r.auto=false
                r.turn(forward)
            }
        }
        if(activity!=null && volume)activity.pageKey=turn
        onDispose {if(activity!=null && activity.pageKey===turn)activity.pageKey=null}
    }
    return this.onPreviewKeyEvent {key->
        active && focused && !editing() && r.handlePageKey(key.nativeKeyEvent)
    }.focusRequester(requester).onFocusChanged {focused=it.isFocused}.focusable(enabled=active)
}
