package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import site.litzs.pulse.rss.*

// Keep positions in this session only. Never retain a query or a copy of the article text.
private data class TimelinePlace(val id: String?, val index: Int, val offset: Int)

@Composable
internal fun rememberTimeline(
    session: ReaderSession, filter: InboxFilter, brief: Boolean, rows: List<Story>, firstStory: Int,
): LazyListState {
    val savedPlaces = remember(session) { linkedMapOf<InboxFilter, TimelinePlace>() }
    // A drill-down within a search is reversible. Discard its positions as soon as the text changes.
    val searchPlaces = remember(session, filter.query) { linkedMapOf<InboxFilter, TimelinePlace>() }
    val places = if (filter.query.isEmpty()) savedPlaces else searchPlaces
    val scope = filter.copy(query = "")
    val list = remember(session, filter, brief) {
        val place = if (brief) null else places[scope]
        if (place == null) LazyListState() else {
            val match = if (place.id == null) -1 else rows.indexOfFirst { it.entry.id == place.id }
            val index = if (match >= 0) match + firstStory
                else place.index.coerceAtMost((rows.size + firstStory - 1).coerceAtLeast(0))
            LazyListState(index, if (match >= 0 || place.index == 0) place.offset else 0)
        }
    }
    DisposableEffect(list) {
        onDispose {
            if (!brief) {
                val index = list.firstVisibleItemIndex
                val key = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
                val id = key?.takeIf { it.startsWith("story-") }?.removePrefix("story-")
                places.remove(scope)
                places[scope] = TimelinePlace(id, index, list.firstVisibleItemScrollOffset)
                if (places.size > 12) places.remove(places.keys.first())
            }
        }
    }
    return list
}

// The unread view can lose several entries while the reader is open. Prefer the following
// surviving article, then the previous one. Never fall through to an unrelated result.
internal fun readingReturnId(id: String, order: List<String>, rows: List<Story>): String? {
    if (rows.isEmpty()) return null
    val remaining = rows.mapTo(hashSetOf()) { it.entry.id }
    if (id in remaining) return id
    val start = order.indexOf(id)
    if (start < 0) return null
    for (i in start + 1 until order.size) if (order[i] in remaining) return order[i]
    for (i in start - 1 downTo 0) if (order[i] in remaining) return order[i]
    return null
}

@Composable
internal fun StopReaderSync(stop: () -> Unit) {
    IconButton(stop, Modifier.semantics { contentDescription = "取消同步" }) {
        Box(Modifier.size(22.dp).border(2.dp, Tide, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(9.dp).background(Tide, RoundedCornerShape(2.dp)))
        }
    }
}

@Composable
internal fun ReaderInboxSearch(
    query: String, scope: String?, change: (String) -> Unit, cancel: () -> Unit, stopSync: (() -> Unit)?,
) {
    val focus = LocalFocusManager.current
    val field = remember { FocusRequester() }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        TextField(
            value = query, onValueChange = { change(it.take(160)) },
            modifier = Modifier.weight(1f).focusRequester(field).testTag("rss-inbox-search"),
            singleLine = true,
            placeholder = { Text(scope?.let { "在「$it」中搜索" } ?: "搜索标题、来源和摘要",
                maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Glyph(Mark.SEARCH, Tide, 19.dp, "搜索文章") },
            trailingIcon = if (query.isEmpty()) null else ({
                IconButton({ change(""); field.requestFocus() }) { Glyph(Mark.CLOSE, Quiet, 17.dp, "清空关键词") }
            }),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            shape = RoundedCornerShape(20.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Paper, unfocusedContainerColor = Paper,
                focusedTextColor = Navy, unfocusedTextColor = Navy, cursorColor = Tide,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ),
        )
        if (stopSync != null) StopReaderSync(stopSync)
        TextButton(cancel, Modifier.semantics { contentDescription = "关闭搜索" }) { Text("取消", color = Tide) }
    }
    LaunchedEffect(field) { field.requestFocus() }
}
