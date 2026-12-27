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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderMenu(
    name: String, unread: Int, actions: ReaderActions, close: () -> Unit,
    settings: () -> Unit, accounts: () -> Unit, history: () -> Unit, outbox: () -> Unit, mark: () -> Unit,
) {
    LibrarySheet("阅读选项", close, "Read You · Litz") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 22.dp)) {
            Shortcut(Mark.SETTINGS, "阅读偏好", "排版、滑动手势、导入 Read You 设置", Tide, SoftSea, click = settings)
            Shortcut(Mark.DEVICE, "阅读账号", name + " · 切换或直连 FreshRSS", click = accounts)
            Shortcut(Mark.HEART, "偏好记录", "查看本机简报依据，随时移除", Plum, SoftPlum, click = history)
            if (actions.session.writable && !actions.session.localOnly) {
                Shortcut(Mark.CLOCK, "待同步标记", "查看失败的操作，按文章重试", Copper, SoftOrange, click = outbox)
            }
            if (actions.session.writable) {
                if (unread > 0) Shortcut(Mark.DONE, "将当前列表标为已读", "仅这 " + unread + " 篇未读文章，需确认",
                    Tide, SoftSea, click = mark)
            }
            Notice(if (actions.session.localOnly) "同步直接访问已选择的来源，所有标记只保存在本机。"
                else "同步仅读取已收录的文章。手动修改的已读和星标会写回当前账号，颜色、分区和偏好默认只保存在本机。")
        }
    }
}

@Composable
internal fun ReaderSources(
    shelf: ReaderShelf, filter: InboxFilter, close: () -> Unit, choose: (InboxFilter) -> Unit,
) {
    var term by remember { mutableStateOf("") }
    val rows = shelf.rows
    val counts = remember(rows) { rows.groupingBy { it.entry.feed }.eachCount() }
    val folders = remember(shelf.directory) { shelf.directory.feeds.groupBy { it.categoryId } }
    LibrarySheet("订阅范围", close, "可查看单个分类或订阅源") {
        OutlinedTextField(term, { term = it.take(160) }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("查找分类和来源") }, leadingIcon = { Glyph(Mark.SEARCH, Quiet, 18.dp) },
            shape = RoundedCornerShape(18.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 10.dp)) {
            item {
                Shortcut(Mark.RSS, "所有订阅", "本机 " + rows.size + " 篇", Tide, SoftSea) {
                    choose(filter.copy(source = null, folder = null, kind = null))
                }
            }
            for (category in shelf.directory.categories) {
                val feeds = folders[category.id].orEmpty().filter {
                    it.matchesReaderTitle(term.trim()) || category.title.contains(term.trim(), true)
                }
                if (feeds.isEmpty()) continue
                item(key = "folder-" + category.id) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Paper).clickable {
                        choose(filter.copy(folder = category.id, source = null, kind = null))
                    }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Strong(category.title, 16, Navy, Modifier.weight(1f))
                        Small(if (filter.folder == category.id) "当前分类" else "查看此分类", Tide)
                    }
                }
                items(feeds, key = { it.id }) { source ->
                    Row(Modifier.fillMaxWidth().clickable {
                        choose(filter.copy(source = source.id, folder = null, kind = null))
                    }.padding(horizontal = 18.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Strong(source.readerTitle, 15, if (source.id == filter.source) Tide else Print, Modifier.weight(1f))
                        Small((counts[source.id] ?: 0).toString() + " 篇")
                        Glyph(Mark.NEXT, Quiet, 16.dp)
                    }
                }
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
            Small(row.sourceLabel + " · 单篇选择优先，来源设置只影响本机。", lines = 3)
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
                    Small("说明保存在本机。留空按整篇文章判断，填写后只参考你写下的话题。服务器简报可按次选择是否使用评分。", lines = 4)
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
    LibrarySheet("偏好记录", close, "仅保存在本机 · 到期停止推荐") {
        if (votes.isEmpty()) Notice("还没有偏好记录。长按文章可以表达兴趣或减少这类推荐。")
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
    LibrarySheet("待同步标记", close, "只重试选中的文章") {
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
