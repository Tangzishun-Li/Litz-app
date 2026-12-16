// Adapted from Read You · Litz ArticleSwipe.kt by the Read You and Litz contributors.
// https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53
// GPL-3.0-only. Modified 2026-12-16 for Litz: respect Litz icons, scoped gestures and the Android back edge.
package site.litzs.pulse.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import site.litzs.pulse.rss.*

@Composable
internal fun ArticleSwipe(
    item: Story, style: ReadingStyle, actionOnRelease: (Story, SwipeAction) -> Unit,
    content: @Composable () -> Unit,
) {
    val left = style.left.takeUnless { it == SwipeAction.None }
    val right = style.right.takeUnless { it == SwipeAction.None }
    if (left == null && right == null) {
        content()
        return
    }
    val current by rememberUpdatedState(item)
    val onRelease by rememberUpdatedState(actionOnRelease)
    val haptic = LocalHapticFeedback.current
    val trigger = with(LocalDensity.current) { 56.dp.toPx() }
    val limit = trigger * 1.65f
    var distance by remember(item.entry.id, left, right, trigger) { mutableFloatStateOf(0f) }
    val settle by animateFloatAsState(distance, tween(if (distance == 0f) 135 else 0), label = "复位")
    val offset = if (distance != 0f) distance else settle
    val action = if (offset < 0) left else right
    val ready = abs(distance) >= trigger
    Box(
        Modifier.fillMaxWidth().clipToBounds()
            .pointerInput(item.entry.id, left, right, trigger) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        val choice = if (distance < 0) left else right
                        val commit = abs(distance) >= trigger
                        distance = 0f
                        if (commit && choice != null) onRelease(current, choice)
                    },
                    onDragCancel = { distance = 0f },
                ) { change, dx ->
                    val old = distance
                    distance = (distance + dx).coerceIn(
                        if (left == null) 0f else -limit, if (right == null) 0f else limit,
                    )
                    if (old != distance || distance != 0f) change.consume()
                    if (abs(old) < trigger && abs(distance) >= trigger)
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }
            },
    ) {
        if (action != null && abs(offset) > 0.5f) {
            val isStar = action == SwipeAction.Star
            val icon = if (isStar) Mark.BOOKMARK else if (item.entry.unread) Mark.DONE else Mark.EYE
            val text = if (isStar) {
                if (item.entry.starred) "取消星标" else "星标"
            } else if (item.entry.unread) "已读" else "未读"
            val accent = if (isStar) Copper else Tide
            val ink = if (ready) Panel else accent
            Box(
                Modifier.matchParentSize().background(if (ready) accent else if (isStar) SoftOrange else SoftSea),
                contentAlignment = if (offset > 0f) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                Column(
                    Modifier.width(with(LocalDensity.current) { abs(offset).toDp() }),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Glyph(icon, ink, 23.dp)
                    if (abs(offset) >= trigger * .9f) Text(text, color = ink, fontSize = 11.sp, maxLines = 1)
                }
            }
        }
        Box(Modifier.absoluteOffset { IntOffset(offset.roundToInt(), 0) }) { content() }
    }
}
