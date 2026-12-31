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
        val required = with(LocalDensity.current) { (10 * count.length).sp.toDp() } + 24.dp
        if (maxWidth < required) Glyph(Mark.GRID, style.accent, 20.dp)
        else Row(Modifier.background(style.accent.copy(alpha = .09f), RoundedCornerShape(12.dp))
            .padding(horizontal = 6.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(count, color = style.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Glyph(Mark.DOWN, style.accent, 12.dp)
        }
    }
}

@Composable
internal fun ReadingQueueSheet(
    queue: List<Story>, position: Int, close: () -> Unit, select: (String) -> Unit,
) {
    LibrarySheet("阅读列表", close, "${position + 1} / ${queue.size}") {
        val list = rememberLazyListState(initialFirstVisibleItemIndex = position)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("rss-queue"), state = list) {
            itemsIndexed(queue, key = { _, story -> story.entry.id }) { index, story ->
                val current = index == position
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(if (current) SoftSea else Panel)
                    .testTag("rss-queue-row").semantics { selected = current }
                    .clickable(onClickLabel = if (current) "继续阅读" else "阅读此篇") { select(story.entry.id) }
                    .padding(horizontal = 12.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text((index + 1).toString(), Modifier.widthIn(min = 24.dp),
                        color = if (current) Tide else Quiet, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (current) Text("在读", color = Tide, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            if (story.entry.unread) Box(Modifier.size(7.dp).background(Tide, CircleShape)
                                .semantics { contentDescription = "未读" })
                            Text(story.sourceLabel, Modifier.weight(1f), color = if (current) Tide else Quiet,
                                fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (story.entry.starred) Icon(Icons.Filled.Star, "已加星标", Modifier.size(17.dp), Copper)
                        }
                        Text(story.articleLabel, color = Navy, fontSize = 17.sp, lineHeight = 24.sp,
                            fontWeight = if (current || story.entry.unread) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
                if (!current && index + 1 != position) HorizontalDivider(Modifier.padding(start = 48.dp), color = Line)
            }
        }
    }
}
