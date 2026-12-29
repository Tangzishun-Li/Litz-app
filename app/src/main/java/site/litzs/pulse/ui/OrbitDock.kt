package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import kotlin.math.abs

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
                .shadow(4.dp, CircleShape).clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0xfffbfdff), Color(0xffedf5f6), Color(0xfff9fbff))))
                .border(1.dp, Color.White.copy(alpha = .9f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            val slots = minOf(roots.size, 5)
            val cell = (maxWidth - 8.dp) / (if (slots < 4) 3 else 5)
            val left = -((slots - 1) / 2)
            val right = slots / 2
            GlassFocus(cell, Modifier.graphicsLayer {
                val lens = frame.value
                translationX = direction * cell.toPx() * lens.lensShift
                scaleX = 1f + lens.stretch
                scaleY = 1f - .22f * lens.stretch
            })
            // Keep a partial incoming icon only during motion. At rest every destination
            // occurs at most once, even with just Home and Settings enabled.
            for (offset in (left + minOf(0, delta))..(right + maxOf(0, delta))) {
                val dest = roots[Math.floorMod(from + offset, roots.size)]
                val on = offset == 0
                val input = if (offset in left..right)
                    Modifier.testTag("dock-" + dest.name).clip(CircleShape)
                        .selectable(selected = on, role = Role.Tab) { if (!on) open(dest) }
                else Modifier.clearAndSetSemantics { }
                Column(
                    Modifier.width(cell).fillMaxHeight().graphicsLayer {
                        val position = offset - frame.value.travel
                        translationX = position * size.width * direction
                        translationY = 1.dp.toPx() * abs(position).coerceAtMost(2f)
                        alpha = (1f - maxOf(left - position, position - right, 0f)).coerceIn(0f, 1f)
                    }.then(input),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    DockContent(dest, offset, frame)
                }
            }
        }
    }
}

@Composable
private fun DockContent(dest: Destination, offset: Int, frame: State<DockFrame>) {
    // Only the two changing tints need recomposition. Keep the hit target and text unscaled.
    val focus by remember(offset, frame) {
        derivedStateOf(structuralEqualityPolicy()) { frame.value.focus(offset) }
    }
    val tint = lerp(Color(0xff52677d), Color(0xff00594f), focus)
    Box(Modifier.size(38.dp, 26.dp).graphicsLayer {
        scaleX = .93f + .23f * focus
        scaleY = scaleX
        translationY = -3.dp.toPx() * focus
    }, contentAlignment = Alignment.Center) {
        Glyph(dest.dockMark, tint, 23.dp)
    }
    Spacer(Modifier.height(2.dp))
    Text(if (dest == Destination.AI) "AI 订阅" else dest.dockName,
        fontSize = 12.sp, lineHeight = 17.sp,
        fontWeight = if (offset == 0) FontWeight.Bold else FontWeight.Medium, color = tint,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun GlassFocus(cell: Dp, modifier: Modifier) {
    // Only diffuse the small colour layer. The rim and glyphs stay sharp on
    // every API level, without capturing a bitmap of the page on each frame.
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.width(cell + 14.dp).fillMaxHeight().blur(11.dp)
            .background(Brush.radialGradient(listOf(Color(0xff79daca), Color.Transparent)), CircleShape))
        Box(Modifier.width(cell).fillMaxHeight().padding(vertical = 4.dp).testTag("dock-lens")
            .clip(CircleShape)
            .background(Brush.verticalGradient(listOf(Color(0xdfffffff), Color(0x809dede0), Color(0x95c5ebe7))))
            .border(1.dp, Brush.verticalGradient(listOf(Color.White, Color(0x3391c9c4), Color.White)), CircleShape)) {
            Box(Modifier.align(Alignment.TopCenter).padding(top = 2.dp).fillMaxWidth(.47f).height(2.dp)
                .background(Color.White.copy(alpha = .9f), CircleShape))
        }
    }
}
