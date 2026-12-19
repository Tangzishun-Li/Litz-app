package site.litzs.pulse.ui

import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Bind to the *current window*. Compose Dialog owns another dispatcher which would otherwise
 * consume back at dismissal. Prepare the previous page on START, including a zero-progress
 * start. AndroidX forwards platform animation events on API 34+ and ordinary presses on older
 * devices. No touch interception, keyboard priority override or second animation on commit.
 */
@Composable
internal fun FollowBack(
    motion: ReturnMotion,
    enabled: Boolean = true,
    target: Any = motion,
    start: () -> Unit = {},
    commit: () -> Unit,
) {
    val owner = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
    val layer by rememberUpdatedState(motion)
    val destination by rememberUpdatedState(target)
    val prepare by rememberUpdatedState(start)
    val finish by rememberUpdatedState(commit)
    val callback = remember(owner) {
        object : OnBackPressedCallback(enabled) {
            private var tracking: ReturnMotion? = null
            private var initial: Any? = null

            private fun valid() = tracking === layer && initial == destination && isEnabled

            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                tracking = layer
                initial = destination
                if (!layer.finishing) {
                    prepare()
                    handleOnBackProgressed(backEvent)
                }
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (valid()) layer.drag(backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT, backEvent.progress)
            }

            override fun handleOnBackCancelled() {
                tracking?.cancel()
                tracking = null
                initial = null
            }

            override fun handleOnBackPressed() {
                val gesture = tracking
                val current = gesture == null || valid()
                tracking = null
                initial = null
                if (!current || !isEnabled || layer.finishing) {
                    gesture?.cancel()
                    return
                }
                if (gesture == null) prepare()
                layer.reset()
                finish()
            }

            fun update(active: Boolean) {
                if (isEnabled != active) isEnabled = active
                if (!valid()) {
                    tracking?.reset()
                    initial = null
                }
            }
        }
    }
    SideEffect { callback.update(enabled) }
    DisposableEffect(owner, callback) {
        owner.onBackPressedDispatcher.addCallback(owner, callback)
        onDispose { callback.remove() }
    }
}

@Composable
internal fun rememberReturnMotion(target: Any = Unit): ReturnMotion {
    val scope = rememberCoroutineScope()
    val motion = remember(scope, target) { ReturnMotion(scope) }
    DisposableEffect(motion) { onDispose { motion.reset() } }
    return motion
}

/** Selection, filters and controls return within a page. Keep the underlying content in place. */
@Composable
internal fun rememberLocalReturn(enabled: Boolean, target: Any = Unit, commit: () -> Unit): ReturnMotion? {
    val motion = rememberReturnMotion(target)
    FollowBack(motion, enabled, commit = commit)
    return motion.takeIf { enabled }
}

internal fun Modifier.localReturn(motion: ReturnMotion?): Modifier {
    if (motion == null) return this
    return graphicsLayer {
        val f = motion.fraction
        translationX = motion.edge * size.width * .075f * f
        scaleX = 1f - .055f * f
        scaleY = scaleX
        alpha = 1f - .25f * f
    }
}

/** The same physical-edge geometry is used for activities and full-screen secondary windows. */
internal fun Modifier.returnLayer(motion: ReturnMotion, sheet: Boolean = false): Modifier =
    graphicsLayer {
        val f = motion.fraction
        val frame = returnFrame(f, motion.edge, false)
        translationX = size.width * frame.x * if (sheet) .12f else 1f
        translationY = size.height * if (sheet) f * (.35f + .65f * f) else frame.y
        scaleX = if (sheet) 1f - .06f * f else frame.scale
        scaleY = scaleX
        clip = frame.corners > 0f
        shape = if (clip) RoundedCornerShape(frame.corners.dp) else RectangleShape
        shadowElevation = frame.shadow.dp.toPx()
    }

/**
 * Keep the original window, secure flag, Escape handling and dismiss callback. Fade the scrim
 * independently, revealing the real parent with its scroll position and session still alive.
 */
@Composable
internal fun ReturnDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties,
    sheet: Boolean = false,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest, properties = properties) {
        val motion = rememberReturnMotion()
        FollowBack(motion, commit = onDismissRequest)
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dim = remember(window) { window?.attributes?.dimAmount ?: .32f }
        DisposableEffect(window) {
            window?.setDimAmount(0f)
            window?.setWindowAnimations(0)
            // This window belongs exclusively to the dialog and will be dismissed on disposal.
            onDispose { }
        }
        Box(Modifier.fillMaxSize().drawBehind {
            val alpha = (if (sheet) dim else .16f) * (1f - motion.fraction)
            drawRect(Color.Black.copy(alpha = alpha))
        }) {
            Box(Modifier.fillMaxSize().returnLayer(motion, sheet).testTag("litz-back-dialog")) {
                content()
            }
        }
    }
}
