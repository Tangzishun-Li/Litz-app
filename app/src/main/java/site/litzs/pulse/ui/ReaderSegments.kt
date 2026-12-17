package site.litzs.pulse.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One continuous, visibly tinted track per setting. Wrap long groups instead of hiding choices offscreen. */
@Composable
internal fun ReaderSegments(
    labels: List<String>, chosen: Int, modifier: Modifier = Modifier, select: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < .4f
    val rail = RoundedCornerShape(23.dp)
    val thumb = RoundedCornerShape(19.dp)
    BoxWithConstraints(modifier.fillMaxWidth().clip(rail).background(colors.surfaceContainerHighest)
        .border(1.dp, colors.outlineVariant.copy(alpha = .72f), rail).padding(4.dp)) {
        val room = maxWidth.value / LocalDensity.current.fontScale
        val capacity = when {
            labels.size <= 3 -> 3
            room >= 300f -> 4
            else -> 3
        }
        val rows = (labels.size + capacity - 1) / capacity
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(rows) { row ->
                // Balance long groups so a final option never spans an entire row by itself.
                val start = row * (labels.size / rows) + minOf(row, labels.size % rows)
                val count = labels.size / rows + if (row < labels.size % rows) 1 else 0
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (index in start until start + count) {
                        val active = chosen == index
                        val background by animateColorAsState(
                            if (active) (if (dark) Foam else Navy) else colors.surfaceContainerHighest,
                            label = "阅读选项底色")
                        val ink by animateColorAsState(
                            if (active) (if (dark) Navy else Panel) else colors.onSurface,
                            label = "阅读选项文字")
                        Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp)
                            .clip(thumb).background(background)
                            .selectable(active, role = Role.RadioButton) { select(index) }
                            .padding(horizontal = 4.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center) {
                            Text(labels[index], color = ink, textAlign = TextAlign.Center, fontSize = 14.sp,
                                lineHeight = 20.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}
