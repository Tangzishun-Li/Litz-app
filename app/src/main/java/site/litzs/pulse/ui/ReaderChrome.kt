package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import site.litzs.pulse.rss.ViewMode

@Composable
internal fun ReaderMasthead(
    title: String, ready: Boolean, embedded: Boolean, back: (() -> Unit)?,
    browse: () -> Unit, search: (() -> Unit)?, menu: () -> Unit,
    backLabel: String? = null,
) {
    // Reserve the space for actions even when a long feed name wraps.
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
        .padding(start = if (back == null) 18.dp else 4.dp, end = 6.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) {
            Glyph(Mark.BACK, Navy, 21.dp, backLabel ?: if (embedded) "返回上页" else "返回订阅维护")
        }
        BoxWithConstraints(Modifier.weight(1f).testTag("rss-navigation").clip(RoundedCornerShape(10.dp))
            .clickable(enabled = ready, onClickLabel = "阅读导航", role = Role.Button, onClick = browse)
            .heightIn(min = 48.dp).padding(end = 4.dp), contentAlignment = Alignment.CenterStart) {
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val arrow = 16.dp
            val gap = 5.dp
            val slot = arrow + gap
            val regular = LocalTextStyle.current.copy(color = Navy, fontWeight = FontWeight.Bold,
                fontSize = 26.sp, lineHeight = 34.sp)
            fun widthOf(style: TextStyle) = with(density) {
                measurer.measure(title, style, softWrap = false, maxLines = 1).size.width.toDp()
            }
            val regularWidth = if (title.length <= 7) widthOf(regular) else Dp.Infinity
            val compact = regularWidth + slot > maxWidth
            val style = if (compact) regular.copy(fontSize = 21.sp, lineHeight = 28.sp) else regular
            // Remote names can be thousands of characters. Only measure a short label
            // on one line for the chevron, and let the constrained Text handle long feeds.
            val textWidth = when {
                !compact -> regularWidth
                title.length <= 64 -> widthOf(style)
                else -> Dp.Infinity
            }
            val showArrow = if (textWidth <= maxWidth) textWidth + slot <= maxWidth
                else maxWidth >= slot + with(density) { style.fontSize.toDp() * 2f }

            // Give the paragraph the full remaining width, including room for glyph rounding.
            Text(title, Modifier.fillMaxWidth().padding(end = if (showArrow) slot else 0.dp, top = 6.dp, bottom = 6.dp),
                style = style, maxLines = if (title.length <= 4) 4 else 2, overflow = TextOverflow.Ellipsis)
            if (showArrow) {
                val start = (textWidth + gap).coerceAtMost(maxWidth - arrow)
                Glyph(Mark.DOWN, Quiet, arrow, "按分类或来源筛选", Modifier.offset(x = start))
            }
        }
        if (search != null) IconButton(search, enabled = ready) { Glyph(Mark.SEARCH, Navy, 22.dp, "搜索文章") }
        IconButton(menu, Modifier.testTag("rss-options"), enabled = ready) {
            Glyph(Mark.MORE, Navy, 22.dp, "阅读选项")
        }
    }
}

@Composable
internal fun ReaderModes(current: Int, scopeUnread: Int, select: (Int) -> Unit) {
    val tabs = remember { ViewMode.entries.map { it.label } + "简报" }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        val count = when {
            scopeUnread <= 0 -> ""
            scopeUnread > 99 -> "99+"
            else -> scopeUnread.toString()
        }
        val density = LocalDensity.current
        val extra = if (count.isNotEmpty() && maxWidth >= with(density) { 308.sp.toDp() })
            with(density) { (count.length * 9 + 6).sp.toDp() } else 0.dp
        val width = ((maxWidth - extra) / tabs.size).coerceAtLeast(48.dp)
        val scroll = rememberScrollState()
        LaunchedEffect(current, scroll.maxValue) {
            if (scroll.maxValue in 1 until Int.MAX_VALUE)
                scroll.scrollTo(scroll.maxValue / tabs.lastIndex * current)
        }
        Row(Modifier.horizontalScroll(scroll).selectableGroup()) {
            tabs.forEachIndexed { i, name ->
                val on = i == current
                val badge = i == ViewMode.Unread.ordinal && extra > 0.dp
                Box(Modifier.widthIn(min = width + if (badge) extra else 0.dp).heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp)).selectable(on, role = Role.Tab) { select(i) },
                    contentAlignment = Alignment.Center) {
                    Row(Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(name, color = if (on) Navy else Quiet, fontSize = 16.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
                        if (badge) Text(count, Modifier.clearAndSetSemantics {
                            contentDescription = "$scopeUnread 篇未读"
                        }, color = Tide, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                    if (on) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp)
                        .background(Tide, CircleShape))
                }
            }
        }
    }
}

@Composable
internal fun ReaderDay(day: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(day, color = Quiet, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        HorizontalDivider(Modifier.weight(1f), color = Line)
    }
}
