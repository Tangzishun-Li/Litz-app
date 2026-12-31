package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import site.litzs.pulse.data.Feed
import site.litzs.pulse.rss.*

@Composable
private fun ReaderMenuItem(
    mark: Mark, label: String, modifier: Modifier = Modifier, detail: String = "",
    description: String = label, open: () -> Unit,
) {
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .semantics { contentDescription = description }.clickable(onClick = open)
        .heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Glyph(mark, Quiet, 20.dp)
        Text(label, Modifier.weight(1f), color = Navy, fontSize = 16.sp, lineHeight = 23.sp)
        if (detail.isNotBlank()) Text(detail, Modifier.weight(.75f, fill = false),
            color = Quiet, fontSize = 14.sp, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ReaderMenu(
    name: String, unread: Int, totals: String, actions: ReaderActions, oldest: Boolean?, close: () -> Unit,
    sync: () -> Unit, reminders: () -> Unit, sort: () -> Unit, profile: () -> Unit,
    settings: () -> Unit, accounts: () -> Unit, history: () -> Unit, outbox: () -> Unit, mark: () -> Unit,
) {
    LibrarySheet("阅读选项", close, totals) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            if (actions.updating == null) ReaderMenuItem(Mark.REFRESH, "同步文章", open = sync)
            else ReaderMenuItem(Mark.CLOSE, "取消同步", open = sync)
            ReaderMenuItem(Mark.CLOCK, "自动刷新与频道提醒", Modifier.testTag("rss-refresh-alerts"), open = reminders)
            if (oldest != null) ReaderMenuItem(Mark.SORT, "文章排序", detail = if (oldest) "最早优先" else "最新优先",
                description = if (oldest) "最早优先，切换为最新优先" else "最新优先，切换为最早优先", open = sort)
            HorizontalDivider(Modifier.padding(vertical = 5.dp), color = Line)
            ReaderMenuItem(Mark.SETTINGS, "阅读偏好", open = settings)
            ReaderMenuItem(Mark.HEART, "偏好记录", open = history)
            ReaderMenuItem(Mark.EDIT, "个人资料", open = profile)
            ReaderMenuItem(Mark.DEVICE, "阅读账号", detail = name, open = accounts)
            if (actions.session.writable && (!actions.session.localOnly || unread > 0)) {
                HorizontalDivider(Modifier.padding(vertical = 5.dp), color = Line)
                if (!actions.session.localOnly) ReaderMenuItem(Mark.CLOCK, "待同步标记", open = outbox)
                if (unread > 0) ReaderMenuItem(Mark.DONE, "将当前列表标为已读", detail = "$unread 篇未读", open = mark)
            }
        }
    }
}

@Composable
internal fun ReaderSources(
    shelf: ReaderShelf, filter: InboxFilter, close: () -> Unit, navigate: ((Int) -> Unit)? = null,
    choose: (InboxFilter) -> Unit,
) {
    var term by remember { mutableStateOf("") }
    val rows = shelf.rows
    val library = navigate != null
    val counts = remember(rows, library) {
        rows.asSequence().filter { !library || it.entry.unread }.groupingBy { it.entry.feed }.eachCount()
    }
    val folders = remember(shelf.directory, library) {
        val feeds = shelf.directory.feeds
        (if (library) feeds.sortedBy { it.libraryOrder() } else feeds).groupBy { it.categoryId }
    }
    val categories = remember(shelf.directory, folders, library) {
        if (!library) shelf.directory.categories else shelf.directory.categories.sortedBy {
            folders[it.id]?.firstOrNull()?.libraryOrder() ?: Int.MAX_VALUE
        }
    }
    val folded = remember { mutableStateMapOf<Long, Boolean>() }
    LibrarySheet(if (library) "阅读导航" else "订阅范围", close) {
        if (navigate != null) ReaderHubBar(0, compact = true, select = navigate)
        OutlinedTextField(term, { term = it.take(160) }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("查找分类和来源") }, leadingIcon = { Glyph(Mark.SEARCH, Quiet, 18.dp) },
            shape = RoundedCornerShape(18.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("rss-sources"), contentPadding = PaddingValues(vertical = 10.dp)) {
            if (term.isBlank() || !library) item {
                val total = if (library) counts.values.sum().toString() + " 未读" else "本机 " + rows.size + " 篇"
                Shortcut(Mark.RSS, "所有订阅", total, Tide, SoftSea) {
                    choose(filter.copy(source = null, folder = null, kind = null))
                }
                if (library) ReaderKinds(filter.kind) { kind ->
                    choose(filter.copy(source = null, kind = kind))
                }
            }
            var matched = false
            for (category in categories) {
                val feeds = folders[category.id].orEmpty().filter {
                    it.matchesReaderTitle(term.trim()) || category.title.contains(term.trim(), true)
                }
                if (feeds.isEmpty()) continue
                matched = true
                val collapsed = library && term.isBlank() && folded[category.id] == true
                item(key = "folder-" + category.id) {
                    val active = filter.folder == category.id
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (active) SoftSea else Paper),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (library && term.isBlank()) IconButton({ folded[category.id] = !collapsed }) {
                            Glyph(if (collapsed) Mark.NEXT else Mark.DOWN, Quiet, 16.dp,
                                (if (collapsed) "展开" else "收起") + category.title)
                        }
                        Row(Modifier.weight(1f).heightIn(min = 48.dp).semantics { selected = active }
                            .clickable { choose(filter.copy(folder = category.id, source = null, kind = null)) }
                            .padding(start = if (library && term.isBlank()) 0.dp else 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Strong(category.title.ifBlank { "未分类" }, 16, Navy, Modifier.weight(1f), lines = 2)
                            if (library) {
                                val count = folders[category.id].orEmpty().sumOf { counts[it.id] ?: 0 }
                                if (count > 0) Text("$count 未读", color = Tide, fontSize = 14.sp)
                            } else Small(if (active) "当前分类" else "查看此分类", Tide)
                        }
                    }
                }
                if (collapsed) continue
                items(feeds, key = { it.id }) { source ->
                    val active = source.id == filter.source
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { selected = active }.clickable {
                        choose(filter.copy(source = source.id, folder = null, kind = null))
                    }.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (library) Glyph(if (active) Mark.DONE else Mark.RSS, if (active) Tide else Quiet, 17.dp)
                        Strong(source.readerTitle, 16, if (active) Tide else Print, Modifier.weight(1f), lines = 2)
                        val count = counts[source.id] ?: 0
                        if (!library) {
                            Small("$count 篇")
                            Glyph(Mark.NEXT, Quiet, 16.dp)
                        } else if (count > 0) Text("$count", color = Tide, fontSize = 15.sp,
                            modifier = Modifier.semantics { contentDescription = "$count 篇未读" })
                    }
                }
            }
            if (!matched && term.isNotBlank()) item {
                Text("没有匹配的订阅", Modifier.padding(16.dp), color = Quiet)
            }
        }
    }
}

private fun Feed.libraryOrder() = when {
    BriefSource.isBriefFeed(title) -> 0
    isDailyReaderSource(title) -> 1
    else -> 2
}

@Composable
private fun ReaderKinds(kind: Kind?, set: (Kind?) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        (listOf(null) + Kind.entries).forEach { value ->
            val on = kind == value
            Box(Modifier.clip(CircleShape).background(if (on) SoftSea else Panel).semantics { selected = on }
                .clickable { set(value) }.heightIn(min = 46.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center) {
                Strong(value?.label ?: "全分区", 15, if (on) Tide else Quiet)
            }
        }
    }
}

@Composable
internal fun StoryMenu(
    row: Story, shelf: ReaderShelf, actions: ReaderActions, close: () -> Unit, source: () -> Unit,
) {
    val entry = row.entry
    var feedback by remember { mutableStateOf<Boolean?>(null) }
    val vote = shelf.votes.find { it.articleId == entry.id }
    LibrarySheet("文章操作", close, row.sourceLabel) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Strong(row.articleLabel, 19, lines = 3)
            if (actions.session.writable) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton({ actions.toggle(row, SwipeAction.Read); close() }, Modifier.weight(1f)) {
                        Text(if (entry.unread) "标为已读" else "标为未读")
                    }
                    FilledTonalButton({ actions.toggle(row, SwipeAction.Star); close() }, Modifier.weight(1f)) {
                        Text(if (entry.starred) "取消星标" else "加星标")
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton({ feedback = true }, Modifier.weight(1f)) { Text("感兴趣") }
                OutlinedButton({ feedback = false }, Modifier.weight(1f)) { Text("不感兴趣") }
            }
            if (vote != null) Section(if (vote.positive) "已感兴趣" else "已减少推荐", "撤回偏好") {
                actions.work { forget(entry.id) }
            }
            HorizontalDivider(color = Line)
            Strong("单篇分区", 15)
            Options(listOf("随来源") + Kind.entries.map { it.label }, (row.section?.ordinal ?: -1) + 1) { i ->
                actions.work { section(entry.id, Kind.entries.getOrNull(i - 1)) }
            }
            Strong("颜色标记", 15)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (marker in Marker.entries) {
                    val on = row.marker == marker
                    Column(Modifier.clip(RoundedCornerShape(16.dp)).clickable {
                        actions.work { mark(entry.id, if (on) null else marker) }
                    }.padding(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(34.dp).background(Color(marker.light), CircleShape),
                            contentAlignment = Alignment.Center) {
                            if (on) Glyph(Mark.DONE, Panel, 19.dp, "已选" + marker.label)
                        }
                        Small(marker.label, Color(marker.light))
                    }
                }
                TextButton({ actions.work { mark(entry.id, null) } }) { Text("清除") }
            }
            HorizontalDivider(color = Line)
            Section("来源分区", "查看此源") { source() }
            Options(listOf("自动") + Kind.entries.map { it.label }, (shelf.assigned[entry.feed]?.ordinal ?: -1) + 1) { i ->
                actions.work { assign(entry.feed, Kind.entries.getOrNull(i - 1)) }
            }
        }
    }
    feedback?.let { positive ->
        var note by remember { mutableStateOf(vote?.focus.orEmpty()) }
        var index by remember { mutableIntStateOf(InterestEngine.durations.indexOf(shelf.style.voteDays)) }
        AlertDialog({ feedback = null }, title = { Text(if (positive) "多读这类文章" else "减少这类文章") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(note, { note = it.take(240) }, Modifier.fillMaxWidth(),
                        label = { Text("关注的话题（选填）") }, maxLines = 4)
                    Strong("保留时间", 14)
                    Options(InterestEngine.durations.map { it.toString() + " 天" }, index) { index = it }
                }
            },
            confirmButton = {
                TextButton({
                    actions.work { this.vote(entry.id, note, positive, InterestEngine.durations[index]) }
                    feedback = null
                    close()
                }) { Text("保存偏好") }
            }, dismissButton = { TextButton({ feedback = null }) { Text("取消") } })
    }
}

@Composable
internal fun ReaderVotes(votes: List<InterestEvent>, actions: ReaderActions, close: () -> Unit) {
    var clearing by remember { mutableStateOf(false) }
    LibrarySheet("偏好记录", close) {
        if (votes.isEmpty()) Notice("还没有偏好记录。")
        else Section(votes.size.toString() + " 条记录", "清空记录") { clearing = true }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp)) {
            items(votes, key = { it.articleId }) { event ->
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Strong(event.focus.ifBlank { event.heading }, 16, lines = 3)
                        Small((if (event.positive) "感兴趣" else "不感兴趣") + " · " +
                            minuteTime(event.expires / 1000) + " 到期", if (event.positive) Tide else Copper)
                    }
                    TextButton({ actions.work { forget(event.articleId) } }) { Text("移除") }
                }
                HorizontalDivider(color = Line)
            }
        }
    }
    if (clearing) AlertDialog({ clearing = false }, title = { Text("清空当前账号的喜好？") },
        text = { Text("保留星标、阅读状态和手动设置的简报主题。") },
        confirmButton = { TextButton({ actions.work { clearVotes() }; clearing = false }) { Text("确认清空") } },
        dismissButton = { TextButton({ clearing = false }) { Text("取消") } })
}

@Composable
internal fun ReaderOutbox(rows: List<Story>, actions: ReaderActions, close: () -> Unit) {
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var discard by remember { mutableStateOf<Story?>(null) }
    val ids = rows.mapTo(linkedSetOf()) { it.entry.id }
    val chosen = selected.intersect(ids)
    LibrarySheet("待同步标记", close) {
        if (rows.isEmpty()) Notice("当前账号没有待同步标记。")
        else {
            if (actions.failed) Notice(actions.message, true)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ selected = if (chosen == ids) emptySet() else ids }) {
                    Text(if (chosen == ids) "全部取消" else "全选")
                }
                Spacer(Modifier.weight(1f))
                Button({
                    actions.flush(chosen)
                }, enabled = chosen.isNotEmpty() && actions.updating == null && actions.session.writable) {
                    Text("重试选中（" + chosen.size + "）")
                }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
                items(rows, key = { it.entry.id }) { row ->
                    val entry = row.entry
                    fun toggle() {
                        selected = if (entry.id in chosen) chosen - entry.id else chosen + entry.id
                    }
                    Row(Modifier.fillMaxWidth().clickable { toggle() }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(entry.id in chosen, { toggle() }, Modifier.semantics { contentDescription = "选择文章" })
                        Column(Modifier.weight(1f)) {
                            Strong(row.articleLabel, lines = 2)
                            Small(row.sourceLabel + (if (entry.unread) " · 未读" else " · 已读") +
                                if (entry.starred) " · 星标" else " · 无星标")
                        }
                        TextButton({ discard = row }, enabled = actions.updating == null) { Text("放弃") }
                    }
                }
            }
        }
    }
    discard?.let { row ->
        AlertDialog({ discard = null }, title = { Text("放弃本机待同步操作？") },
            text = { Text("将恢复上次记录的状态。服务器可能已经收到先前的请求，重新同步可确认实际结果。") },
            confirmButton = {
                TextButton({ actions.work { this.discard(row.entry.id) }; discard = null }) { Text("确认放弃") }
            }, dismissButton = { TextButton({ discard = null }) { Text("取消") } })
    }
}
