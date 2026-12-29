package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

private val DockInk = Color(0xff455a71)
private val FocusInk = Color(0xff00574e)

@Composable
internal fun Dock(selected: Destination, open: (Destination) -> Unit) = Dock(selected, null, null, open)

/** The rail, focus and glass all follow the same page or predictive-back progress. */
@Composable
internal fun Dock(current: Destination, slide: TabMotion?, back: ReturnMotion?, open: (Destination) -> Unit) {
    val roots = LocalDock.current
    if (roots.isEmpty()) return
    val from = roots.indexOf(current).coerceAtLeast(0)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val returning = back?.active == true
    val target = if (returning) 0 else slide?.preview?.let { roots.indexOf(it) }?.takeIf { it >= 0 } ?: from
    val delta = if (!returning && roots.size == 2 && target != from && slide != null)
        adjacentTab(0, slide.side, rtl) else ringOffset(from, target, roots.size)
    val direction = if (rtl) -1f else 1f
    val frame = remember(back, slide, delta, returning) {
        derivedStateOf { dockFrame(delta, (if (returning) back?.fraction else slide?.distance) ?: 0f) }
    }
    val labelHeight = with(LocalDensity.current) { 17.sp.toDp().coerceAtLeast(17.dp) }
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp), contentAlignment = Alignment.Center) {
        BoxWithConstraints(
            Modifier.widthIn(max = 600.dp).fillMaxWidth().height(51.dp + labelHeight)
                .testTag("litz-dock").selectableGroup()
                .shadow(2.dp, CircleShape, clip = true, ambientColor = Quiet, spotColor = Print)
                .glassRail(),
            contentAlignment = Alignment.Center,
        ) {
            val slots = minOf(roots.size, 5)
            val cell = (maxWidth - 8.dp).coerceAtLeast(0.dp) / (if (slots < 4) 3 else 5)
            val left = -((slots - 1) / 2)
            val right = slots / 2
            GlassFocus(cell, direction, frame)
            // Keep a partial incoming icon only during motion. At rest every destination
            // occurs at most once, even with just Home and Settings enabled.
            for (offset in (left + minOf(0, delta))..(right + maxOf(0, delta))) {
                val dest = roots[Math.floorMod(from + offset, roots.size)]
                val live = offset in left..right
                // An incoming copy on a short ring must never own a second touch target.
                key(dest, live) {
                    val on = offset == 0
                    val input = if (live)
                        Modifier.testTag("dock-" + dest.name).clip(CircleShape)
                            .selectable(selected = on, role = Role.Tab) { if (!on) open(dest) }
                    else Modifier.clearAndSetSemantics { }
                    Column(
                        Modifier.width(cell).fillMaxHeight().graphicsLayer {
                            val position = offset - frame.value.travel
                            translationX = position * size.width * direction
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                            alpha = (1f - maxOf(left - position, position - right, 0f)).coerceIn(0f, 1f)
                        }.then(input),
                        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        DockContent(dest, offset, if (on || offset == delta) frame else null)
                    }
                }
            }
        }
    }
}

@Composable
private fun DockContent(dest: Destination, offset: Int, frame: State<DockFrame>?) {
    // Crossfade the two endpoint glyphs in their layers. Read text colour at draw time
    // and keep the same type metrics through the handoff, including a cancelled swipe.
    val lift = if (frame == null) Modifier else Modifier.graphicsLayer {
        val focus = frame.value.focus(offset)
        scaleX = 1f + .15f * focus
        scaleY = scaleX
        translationY = -2.dp.toPx() * focus
    }
    Box(Modifier.size(38.dp, 26.dp).then(lift), contentAlignment = Alignment.Center) {
        Glyph(dest.dockMark, DockInk, 22.dp)
        if (frame != null) Glyph(dest.dockMark, FocusInk, 22.dp, modifier = Modifier.graphicsLayer {
            alpha = frame.value.focus(offset)
            compositingStrategy = CompositingStrategy.ModulateAlpha
        })
    }
    Spacer(Modifier.height(2.dp))
    BasicText(
        text = if (dest == Destination.AI) "AI 订阅" else dest.dockName,
        style = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
        color = { if (frame == null) DockInk else lerp(DockInk, FocusInk, frame.value.focus(offset)) },
        maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

// The dock has its own paper backdrop. A fixed pool of light is visible through both
// translucent surfaces, without sampling the page or running a blur during a swipe.
private fun Modifier.glassRail() = drawWithCache {
    if (size.minDimension <= 0f) return@drawWithCache onDrawBehind { }
    val radius = CornerRadius(size.minDimension / 2f)
    val surface = Brush.verticalGradient(
        0f to Color(0xcfffffff), .47f to Color(0x63f9fdff),
        .88f to Color(0x256a96bb), 1f to Color(0x93f9ffff),
    )
    val pool = Brush.radialGradient(
        colors = listOf(Foam.copy(alpha = .44f), Foam.copy(alpha = 0f)),
        center = Offset(size.width * .5f, size.height * .86f),
        radius = minOf(size.height * 1.4f, size.width * .32f),
    )
    val rim = Brush.verticalGradient(
        0f to Color.White, .52f to Color(0x8affffff), .91f to Color(0x3366849c), 1f to Color.White,
    )
    val line = Stroke(2.dp.toPx())
    onDrawBehind {
        drawRoundRect(surface, cornerRadius = radius)
        drawRoundRect(pool, cornerRadius = radius)
        drawRoundRect(rim, cornerRadius = radius, style = line)
    }
}

@Composable
private fun GlassFocus(cell: Dp, direction: Float, frame: State<DockFrame>) {
    Box(
        Modifier.width(minOf(cell + 2.dp, 96.dp)).fillMaxHeight().padding(vertical = 4.dp)
            .testTag("dock-lens").graphicsLayer {
                val lens = frame.value
                translationX = direction * cell.toPx() * lens.lensShift
                scaleX = 1f + .78f * lens.stretch
                scaleY = 1f - .22f * lens.stretch
                shape = CircleShape
                clip = true
            }.glassBubble(),
    ) {
        // Light on the front face lags behind the moving rim on either swipe direction.
        Spacer(Modifier.matchParentSize().graphicsLayer {
            translationX = -direction * size.width * frame.value.lensShift * .52f
        }.drawWithCache {
            if (size.minDimension <= 0f) return@drawWithCache onDrawBehind { }
            val sheen = Brush.verticalGradient(listOf(Color(0xcfffffff), Color(0x15ffffff)),
                endY = size.height * .47f)
            val top = Offset(-size.width * .16f, -size.height * .63f)
            val oval = Size(size.width * 1.18f, size.height * 1.1f)
            onDrawBehind { drawOval(sheen, topLeft = top, size = oval) }
        })
    }
}

private fun Modifier.glassBubble() = drawWithCache {
    val d = size.minDimension
    if (d <= 0f) return@drawWithCache onDrawBehind { }
    val radius = CornerRadius(d / 2f)
    val body = Brush.verticalGradient(
        0f to Color(0xb6faffff), .37f to Color(0x5cbcefe8), .65f to Color(0x3961dbc2),
        .9f to Color(0x6d2bb19e), 1f to Color(0xbaf6ffff),
    )
    val bevel = Brush.linearGradient(
        0f to Color.White, .32f to Color(0x8895dfd6), .61f to Color(0xeaffffff),
        .87f to Color(0x64277577), 1f to Color(0xcdffffff),
    )
    val rim = Stroke(2.6.dp.toPx())
    val glint = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round)
    val inset = d * .07f
    val arc = Size(d - 2 * inset, d - 2 * inset)
    onDrawBehind {
        drawRoundRect(body, cornerRadius = radius)
        drawRoundRect(bevel, cornerRadius = radius, style = rim)
        drawArc(Color.White, 208f, 49f, false, Offset(inset, inset), arc, style = glint)
        drawArc(Color(0xc5ffffff), 27f, 43f, false,
            Offset(size.width - d + inset, size.height - d + inset), arc, style = glint)
    }
}
