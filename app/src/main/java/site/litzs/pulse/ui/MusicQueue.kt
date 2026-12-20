package site.litzs.pulse.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import kotlin.math.abs
import kotlin.math.roundToInt

@Stable
internal class QueueBrowser {
    var searching by mutableStateOf(false)
    var drag by mutableStateOf<QueueDrag?>(null)
    fun reset() { searching = false; drag = null }
    fun back(): Boolean {
        if (drag == null && !searching) return false
        reset()
        return true
    }
}

/** Indices refer to the visible permutation captured on pickup, never to a recording key. */
internal class QueueDrag(val from: Int, val height: Int, val grab: Float, start: Float) {
    var y by mutableFloatStateOf(start)
    var target by mutableIntStateOf(from)
    fun update(state: LazyListState) {
        val middle = y - grab + height / 2f
        val nearest = state.layoutInfo.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - middle) } ?: return
        val delta = middle - nearest.offset - nearest.size / 2f
        if (nearest.index > target && delta >= 0 || nearest.index < target && delta <= 0) target = nearest.index
    }

    fun shift(slot: Int): Int = when {
        slot > from && slot <= target -> -1
        slot < from && slot >= target -> 1
        else -> 0
    }
}

private suspend fun LazyListState.follow(slot: Int) {
    val view = layoutInfo
    val row = view.visibleItemsInfo.firstOrNull { it.index == slot }
    if (row != null && row.offset >= 0 &&
        row.offset + row.size <= view.viewportEndOffset &&
        (row.offset <= view.viewportEndOffset * .7f || !canScrollForward)) return
    val first = (slot - if (view.visibleItemsInfo.size >= 4) 1 else 0).coerceAtLeast(0)
    if (abs(firstVisibleItemIndex - first) > 12) scrollToItem(first) else animateScrollToItem(first)
}

@Composable
internal fun QueueList(deck: Deck, browser: QueueBrowser, compact: Boolean, show: () -> Unit) {
    val c = LocalContext.current
    val directionality = androidx.compose.ui.platform.LocalLayoutDirection.current
    val order = remember(deck.ids, deck.shuffled) { deck.playbackIndices() }
    val currentDeck by rememberUpdatedState(deck)
    val position = remember(order, deck.index) { order.indexOf(deck.index).coerceAtLeast(0) }
    val state = rememberLazyListState((position - 1).coerceAtLeast(0))
    val undo by LitzPlayer.canUndo.collectAsStateWithLifecycle()
    var handoff by remember { mutableStateOf(false) }
    var save by remember { mutableStateOf(false) }
    if (handoff) QueueHandoff { handoff = false }
    if (save) SaveMix(remember(order, deck.songs) { order.map(deck.songs::get) }, { save = false })
    var browsing by remember { mutableStateOf(false) }
    var center by remember { mutableIntStateOf(0) }
    var locate by remember { mutableStateOf<Long?>(null) }
    var warning by remember { mutableStateOf("") }
    val dragging = browser.drag
    val searching = browser.searching
    val drag = dragging?.takeIf { it.from in order.indices && it.target in order.indices }
    val direction by remember(position, state) {
        derivedStateOf {
            val rows = state.layoutInfo.visibleItemsInfo
            when {
                position < (rows.firstOrNull()?.index ?: 0) -> "↑ "
                position > (rows.lastOrNull()?.index ?: 0) -> "↓ "
                else -> ""
            }
        }
    }
    LaunchedEffect(state) {
        state.interactionSource.interactions.collect { if (it is DragInteraction.Start) browsing = true }
    }
    LaunchedEffect(position, browsing, center, searching, dragging) {
        if (!browsing && !searching && dragging == null) state.follow(position)
    }
    LaunchedEffect(locate, searching) {
        val id = locate ?: return@LaunchedEffect
        if (!searching) {
            val slot = order.indexOf(deck.ids.indexOf(id))
            if (slot >= 0) state.scrollToItem(slot)
            else warning = "这项已从队列移除"
        }
    }
    val edge = with(LocalDensity.current) { 58.dp.toPx() }
    LaunchedEffect(drag) {
        if (drag == null) return@LaunchedEffect
        var dwell = 0
        while (isActive) {
            delay(16)
            val end = state.layoutInfo.viewportEndOffset.toFloat()
            val band = minOf(edge, end / 3f)
            if (band <= 0f) continue
            val speed = when {
                drag.y < band -> (drag.y - band) / band
                drag.y > end - band -> (drag.y + band - end) / band
                else -> 0f
            }
            if (speed == 0f) { dwell = 0; continue }
            if (++dwell >= 6 && browser.drag === drag) {
                state.scrollBy(speed.coerceIn(-1f, 1f) * edge * .16f)
                drag.update(state)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (searching) {
            QueueSearch(deck, order, { browser.searching = false }, { id ->
                locate = id
                browser.searching = false
            }) { index ->
                browser.reset()
                LitzPlayer.go(c, index)
                show()
            }
            return@Column
        }
        var more by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(19.dp))
            .background(Panel).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly) {
            IconButton({ locate = null; browsing = true; browser.searching = true }, Modifier.size(48.dp),
                enabled = drag == null) {
                Glyph(Mark.SEARCH, Tide, 21.dp, "搜索队列")
            }
            IconButton({ locate = null; browsing = false; center++ },
                Modifier.size(48.dp).testTag("queue-current"),
                enabled = drag == null) {
                Glyph(Mark.TARGET, Tide, 20.dp, direction + if (browsing) "回到当前" else "当前曲目")
            }
            if (compact) ModeButton(deck, enabled = drag == null)
            if (undo) TextButton({ LitzPlayer.undo(c) },
                Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), enabled = drag == null,
                contentPadding = PaddingValues(horizontal = 6.dp)) { Text("撤销") }
            Box {
                IconButton({ more = true }, Modifier.size(48.dp).testTag("queue-save"),
                    enabled = drag == null) {
                    Glyph(Mark.BOOKMARK, Tide, 20.dp, "保存")
                }
                DropdownMenu(more, { more = false }) {
                    DropdownMenuItem({ Text("存为歌单") }, { more = false; save = true })
                    DropdownMenuItem({ Text("续播交接") }, { more = false; handoff = true })
                }
            }
        }
        // Keep this one-line status slot composed at all times. Showing it only
        // during a drag shifts the list under the finger after pickup and makes
        // QueueDrag.grab/target coordinates stale.
        Small(when {
            warning.isNotEmpty() -> warning
            drag != null -> "移至第 " + (drag.target + 1) + " 项  ·  松手确认，返回取消"
            else -> "长按序号拖动  ·  只调整播放队列"
        }, if (warning.isNotEmpty()) Copper else Quiet,
            Modifier.fillMaxWidth().heightIn(min = 24.dp).padding(bottom = 6.dp), lines = 1)
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
            // Own the gesture on the viewport so scrolling the picked row off screen does not end the drag.
            LazyColumn(Modifier.fillMaxSize().testTag("queue-list").pointerInput(deck.ids, deck.shuffled, browser, directionality) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val handle = if (directionality == LayoutDirection.Ltr) down.position.x else size.width - down.position.x
                    if (handle > 48.dp.toPx()) return@awaitEachGesture
                    val pressed = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    val base = currentDeck
                    val baseOrder = base.playbackIndices()
                    val y = pressed.position.y
                    val row = state.layoutInfo.visibleItemsInfo.firstOrNull {
                        y >= it.offset && y < it.offset + it.size
                    } ?: return@awaitEachGesture
                    if (row.index !in baseOrder.indices || row.key != base.ids[baseOrder[row.index]]) return@awaitEachGesture
                    val picked = QueueDrag(row.index, row.size, y - row.offset, y)
                    val baseIds = base.ids
                    val baseShuffled = base.shuffled
                    warning = ""
                    browsing = true
                    browser.drag = picked
                    try {
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed) break
                            change.consume()
                            if (browser.drag !== picked) break
                            picked.y = change.position.y
                            picked.update(state)
                            if (!change.pressed) {
                                val live = LitzPlayer.state.value
                                if (picked.target == picked.from) {
                                    warning = ""
                                } else if (live.ids == baseIds && live.shuffled == baseShuffled) {
                                    LitzPlayer.relocate(c, picked.from, picked.target)
                                } else warning = "队列已更新，请重新拖动"
                                break
                            }
                        }
                    } finally {
                        if (browser.drag === picked) browser.drag = null
                    }
                }
            }, state = state, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                itemsIndexed(order, key = { _, i -> deck.ids[i] }) { slot, i ->
                    val shift by animateFloatAsState((drag?.shift(slot) ?: 0).toFloat(),
                        tween(if (drag == null) 0 else 135), label = "队列让位")
                    val id = deck.ids[i]
                    val hidden = drag?.from == slot
                    QueueRow(deck.songs[i], slot, order.lastIndex, i == deck.index, id == locate, Modifier
                        .testTag("queue-slot-$slot").graphicsLayer {
                            alpha = if (hidden) 0f else 1f
                            translationY = shift * ((drag?.height ?: 0) + 5.dp.toPx())
                        }, drag == null, onPlay = {
                            val index = LitzPlayer.state.value.ids.indexOf(id)
                            if (index >= 0) { LitzPlayer.go(c, index); show() }
                        }, onMove = { by ->
                            val live = LitzPlayer.state.value
                            val ids = live.shuffled.ifEmpty { live.ids }
                            val from = ids.indexOf(id)
                            if (from >= 0) {
                                locate = null
                                browsing = true
                                LitzPlayer.relocate(c, from, if (by == null) ids.lastIndex else from + by)
                            }
                        }, onNext = {
                            val live = LitzPlayer.state.value
                            val ids = live.shuffled.ifEmpty { live.ids }
                            val from = ids.indexOf(id)
                            val at = ids.indexOf(live.currentId)
                            if (from >= 0 && at >= 0 && from != at)
                                LitzPlayer.relocate(c, from, if (from < at) at else at + 1)
                        }, onRemove = { LitzPlayer.remove(c, LitzPlayer.state.value.ids.indexOf(id)) })
                }
            }
            if (drag != null) {
                val i = order[drag.from]
                Surface(Modifier.fillMaxWidth().offset { IntOffset(0, (drag.y - drag.grab).roundToInt()) }
                    .testTag("queue-drag"), color = Navy, shape = RoundedCornerShape(16.dp), shadowElevation = 9.dp) {
                    Row(Modifier.height(with(LocalDensity.current) { drag.height.toDp() }).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Strong((drag.target + 1).toString(), 15, Apricot)
                        Cover(deck.songs[i], 38.dp)
                        Strong(deck.songs[i].name, 16, Foam, Modifier.weight(1f))
                        Small("正在排序", Cloud)
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(t: Track, slot: Int, last: Int, current: Boolean, located: Boolean, modifier: Modifier,
    enabled: Boolean, onPlay: () -> Unit, onMove: (Int?) -> Unit, onNext: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(when { current -> SoftSea; located -> SoftOrange; else -> Panel })
        .clickable(enabled = enabled, onClick = onPlay).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).clickable(enabled = enabled,
            onClickLabel = "调整顺序") { menu = true }.semantics { contentDescription = "拖动排序 " + t.name },
            contentAlignment = Alignment.Center) {
            Small((slot + 1).toString(), Tide, lines = 1)
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("上移一项") }, { menu = false; onMove(-1) }, enabled = slot > 0)
                DropdownMenuItem({ Text("下移一项") }, { menu = false; onMove(1) }, enabled = slot < last)
                DropdownMenuItem({ Text("移到末尾") }, { menu = false; onMove(null) }, enabled = slot < last)
            }
        }
        Cover(t, 38.dp)
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Strong(t.name, 15, if (current) Tide else Print)
            Small((when { current -> "当前  ·  "; located -> "找到  ·  "; else -> "" }) + t.artist.ifEmpty { t.provider }, lines = 1)
        }
        if (!current) IconButton(onNext, enabled = enabled) { Glyph(Mark.NEXT, Tide, 18.dp, "移到下一首") }
        IconButton(onRemove, enabled = enabled) { Glyph(Mark.CLOSE, Quiet, 17.dp, "从队列移除") }
    }
}

@Composable
private fun ColumnScope.QueueSearch(deck: Deck, order: List<Int>, close: () -> Unit,
    locate: (Long) -> Unit, play: (Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    // Throw away stale search indices before rendering a new or shortened queue.
    val edition = remember(deck.songs, order) { Any() }
    val result by key(query, edition) {
        produceState<List<Int>?>(null) {
            val text = query.trim()
            if (text.isNotEmpty()) delay(100)
            value = withContext(Dispatchers.Default) {
                order.indices.filter { slot ->
                    val t = deck.songs[order[slot]]
                    t.name.contains(text, true) || t.subtitle.contains(text, true) ||
                        t.originalLabel.title.contains(text, true)
                }
            }
        }
    }
    OutlinedTextField(query, { query = it.take(80) }, Modifier.fillMaxWidth().testTag("queue-query"),
        singleLine = true, placeholder = { Text("曲名、歌手或专辑") },
        trailingIcon = { IconButton(close) { Glyph(Mark.CLOSE, Tide, 18.dp, "结束队内搜索") } })
    val found = result
    if (found == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else {
        Small(if (found.isEmpty()) "队列里没有匹配的歌曲" else "找到 " + found.size + " 项  ·  点行定位，点播放键换歌，退出搜索后排序",
            Tide, Modifier.padding(vertical = 8.dp))
        LazyColumn(Modifier.weight(1f), state = key(query) { rememberLazyListState() }) {
            items(found, key = { deck.ids[order[it]] }) { slot ->
                val i = order[slot]
                val id = deck.ids[i]
                val t = deck.songs[i]
                Row(Modifier.fillMaxWidth().testTag("queue-result-$slot")
                    .clickable(onClickLabel = "定位到完整队列") { locate(id) }
                    .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Small((slot + 1).toString(), Tide, Modifier.width(44.dp))
                    Cover(t, 42.dp)
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Strong(t.name, 16)
                        Small(t.subtitle, lines = 1)
                    }
                    if (i == deck.index) Small("当前", Tide)
                    IconButton({
                        val actual = LitzPlayer.state.value.ids.indexOf(id)
                        if (actual >= 0) play(actual)
                    }, Modifier.testTag("queue-play-$slot")) {
                        Glyph(Mark.PLAY, Tide, 19.dp, "播放队列第 " + (slot + 1) + " 项")
                    }
                }
            }
        }
    }
}
