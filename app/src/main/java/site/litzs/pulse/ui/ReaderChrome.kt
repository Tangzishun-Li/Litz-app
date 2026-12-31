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
import androidx.compose.ui.text.font.FontWeight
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
        BoxWithConstraints(Modifier.weight(1f)) {
            val density = LocalDensity.current
            val compact = title.length > 7 || maxWidth < with(density) { 140.sp.toDp() }
            val showArrow = maxWidth >= 25.dp + with(density) { 42.sp.toDp() }
            Row(Modifier.testTag("rss-navigation").clip(RoundedCornerShape(10.dp))
                .clickable(enabled = ready, onClickLabel = "阅读导航", role = Role.Button, onClick = browse)
                .heightIn(min = 48.dp).padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(title, Modifier.weight(1f, fill = false).padding(vertical = 6.dp),
                    fontWeight = FontWeight.Bold, color = Navy,
                    fontSize = if (compact) 21.sp else 26.sp, lineHeight = if (compact) 28.sp else 34.sp,
                    maxLines = if (!showArrow && title.length <= 4) 4 else 2, overflow = TextOverflow.Ellipsis)
                if (showArrow) Glyph(Mark.DOWN, Quiet, 16.dp, "按分类或来源筛选")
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
