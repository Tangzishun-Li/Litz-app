package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import site.litzs.pulse.rss.*

@Composable
internal fun ReadingQueueButton(
    position: Int, total: Int, style: ReadingStyle, modifier: Modifier, show: () -> Unit,
) {
    val count = "${position + 1}/$total"
    BoxWithConstraints(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clip(RoundedCornerShape(16.dp))
        .semantics {
            contentDescription = "阅读列表"
            stateDescription = "第 ${position + 1} 篇，共 $total 篇"
        }
        .clickable(role = Role.Button, onClick = show), contentAlignment = Alignment.Center) {
        val countWidth = with(LocalDensity.current) { (10 * count.length).sp.toDp() }
        val showChevron = maxWidth >= countWidth + 22.dp
        if (maxWidth < countWidth + 6.dp) Glyph(Mark.GRID, style.accent, 20.dp)
        else Row(Modifier.padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(count, color = style.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1)
            if (showChevron) Glyph(Mark.DOWN, style.accent, 13.dp)
        }
    }
}

@Composable
internal fun ReadingQueueSheet(
    queue: List<Story>, position: Int, close: () -> Unit, select: (String) -> Unit,
) {
    LibrarySheet("阅读列表", close, "${position + 1} / ${queue.size}") {
        val list = rememberLazyListState(initialFirstVisibleItemIndex = position)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("rss-queue"), state = list,
            contentPadding = PaddingValues(bottom = 18.dp)) {
            itemsIndexed(queue, key = { _, story -> story.entry.id }) { index, story ->
                val current = index == position
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if (current) Tide.copy(alpha = .075f) else Panel)
                    .testTag("rss-queue-row").semantics { selected = current }
                    .clickable(onClickLabel = if (current) "继续阅读" else "阅读此篇") { select(story.entry.id) }
                    .padding(horizontal = 10.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.widthIn(min = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Text((index + 1).toString(), color = if (current) Tide else Quiet, fontSize = 15.sp,
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                            lineHeight = 24.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                        if (story.entry.unread) Box(Modifier.size(7.dp).background(Tide, CircleShape)
                            .semantics { contentDescription = "未读" })
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(story.articleLabel, color = Navy, fontSize = 17.sp, lineHeight = 24.sp,
                            fontWeight = if (current || story.entry.unread) FontWeight.SemiBold else FontWeight.Normal)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (current) Text("在读", color = Tide, fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp, lineHeight = 20.sp)
                            Text(story.sourceLabel, Modifier.weight(1f), color = Quiet,
                                fontSize = 14.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (story.entry.starred) Icon(Icons.Filled.Star, "已加星标", Modifier.size(17.dp), Copper)
                        }
                    }
                }
                if (!current && index + 1 != position && index < queue.lastIndex)
                    HorizontalDivider(Modifier.padding(start = 46.dp), color = Line)
            }
        }
    }
}
