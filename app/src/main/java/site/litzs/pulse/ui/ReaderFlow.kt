package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.Feed
import site.litzs.pulse.rss.*

internal fun nextReaderFeed(shelf: ReaderShelf, filter: InboxFilter): Feed? {
    val source = shelf.directory.feeds.find { it.id == filter.source } ?: return null
    if (filter.query.isNotBlank() || filter.mode !in setOf(ViewMode.All, ViewMode.Unread)) return null
    val current = shelf.assigned[source.id] ?: source.defaultKind()
    val unread = if (filter.mode == ViewMode.Unread) shelf.rows.filter { it.entry.unread }
        .mapTo(hashSetOf()) { it.entry.feed } else null
    return shelf.directory.feeds.dropWhile { it.id != source.id }.drop(1).firstOrNull {
        !it.disabled && (shelf.assigned[it.id] ?: it.defaultKind()) == current &&
            (unread == null || it.id in unread)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderListSurface(
    modifier: Modifier, list: LazyListState, busy: Boolean, refresh: () -> Unit,
    hint: String?, advance: () -> Unit, content: @Composable () -> Unit,
) {
    var pull by remember(list, hint) { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 86.dp.toPx() }
    val onAdvance by rememberUpdatedState(advance)
    val gesture = remember(list, hint, threshold) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (hint != null && source == NestedScrollSource.UserInput)
                    pull = if (!list.canScrollForward && available.y < 0) pull - available.y else 0f
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (hint != null && pull >= threshold && !list.canScrollForward) onAdvance()
                pull = 0f
                return Velocity.Zero
            }
        }
    }
    Column(modifier) {
        PullToRefreshBox(isRefreshing = busy, onRefresh = refresh,
            modifier = Modifier.weight(1f).fillMaxWidth().nestedScroll(gesture)) { content() }
        if (hint != null && pull > 0f)
            Small((if (pull >= threshold) "松开" else "继续上拉") + hint, Tide,
                Modifier.align(Alignment.CenterHorizontally).padding(6.dp), lines = 2)
    }
}
