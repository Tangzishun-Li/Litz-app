package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.readerTitle

@Composable
internal fun ConfirmFetch(
    index: FeedIndex, target: FeedAction, visible: Set<Long>, enabled: Boolean,
    close: () -> Unit, send: (FeedAction) -> Unit,
) {
    val group = target.path.substringAfter("category/", "").toLongOrNull()
    val affected = index.feeds.filter {
        !it.disabled && (group == null || it.categoryId == group) && (target.path != "errors" || it.errors > 0)
    }
    val hidden = affected.count { it.id !in visible }
    AlertDialog(
        onDismissRequest = close,
        title = { Strong(target.label, 20, lines = 3) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("将请求服务器抓取 " + affected.size + " 个启用中的订阅源。")
                if (hidden > 0) Notice("其中 " + hidden + " 个源不在当前列表。搜索、折叠与筛选不会缩小抓取范围。", true)
                affected.take(5).forEach { Small(it.title, Print) }
                if (affected.size > 5) Small("另有 " + (affected.size - 5) + " 个源")
                Small("只想更新未读数和服务状态，可取消后点右上角的刷新图标。", lines = 4)
            }
        },
        confirmButton = {
            TextButton({ send(target) }, enabled = enabled && index.allows(target)) { Text("确认抓取") }
        },
        dismissButton = { TextButton(close) { Text("取消") } },
    )
}

@Composable
internal fun RetrySources(
    index: FeedIndex, matches: List<Feed>, enabled: Boolean, close: () -> Unit, send: (FeedAction) -> Unit,
) {
    val sources = matches.filter { it.errors > 0 && !it.disabled }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    val ids = sources.map { it.id }.filter { it in selected }
    val action = FeedAction("selected", "重试选中源", selected = ids)
    LibrarySheet("选择重试范围", close, "只列出当前筛选中的异常源，最多选 8 个") {
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(sources, key = { it.id }) { feed ->
                val checked = feed.id in ids
                val allowed = enabled && (checked || ids.size < 8)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(if (checked) SoftSea else Panel)
                        .toggleable(checked, enabled = allowed, role = Role.Checkbox) {
                            selected = if (checked) selected - feed.id else selected + feed.id
                        }.padding(vertical = 10.dp, horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Strong(feed.readerTitle, lines = 2)
                        Small("抓取失败 " + feed.errors + " 次  ·  " + minuteTime(checkedAt(feed.checked)), Copper)
                        if (feed.failureCode.isNotEmpty()) Small(sourceProblem(feed.failureCode), lines = 2)
                    }
                    Checkbox(checked, onCheckedChange = null, enabled = allowed)
                }
            }
            if (sources.isEmpty()) item { Notice("没有仍需重试的异常源") }
        }
        Small("逐个提交。若连接中断，会保留已返回的结果并停止后续请求。", lines = 3)
        Button({ send(action) }, Modifier.fillMaxWidth().padding(vertical = 10.dp),
            enabled = enabled && index.allows(action)) {
            Text("重试选中源（" + ids.size + "）")
        }
    }
}

@Composable
internal fun FeedCategories(
    index: FeedIndex, category: Long?, writable: Boolean, close: () -> Unit,
    choose: (Long?) -> Unit, rename: (FeedAction) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val byGroup = remember(index.feeds) { index.feeds.groupBy { it.categoryId } }
    val groups = index.categories.filter { it.title.contains(search.trim(), ignoreCase = true) }
    var editing by remember { mutableStateOf<FeedCategory?>(null) }
    LibrarySheet("管理分类", close, "包含空分类 · 选择后仅查看该分类的订阅") {
        OutlinedTextField(search, { search = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("查找分类") }, shape = RoundedCornerShape(18.dp))
        TextButton({ choose(null) }) { Text("查看全部分类") }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (groups.isEmpty()) item { Notice("没有匹配的分类") }
            items(groups, key = { it.id }) { group ->
                val feeds = byGroup[group.id].orEmpty()
                val active = feeds.filterNot { it.disabled }
                val unknown = active.count { it.unread == null }
                val known = active.sumOf { (it.unread ?: 0).toLong() }
                val unread = when {
                    unknown == 0 -> "未读 " + known
                    unknown == active.size -> "未读数未知"
                    else -> "已知未读 " + known
                }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(if (category == group.id) SoftSea else Panel),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable { choose(group.id) }.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Glyph(Mark.FOLDER, Tide)
                        Column(Modifier.weight(1f)) {
                            Strong(group.title, lines = 2)
                            Small(feeds.size.toString() + " 个源  ·  " + unread +
                                "  ·  异常 " + active.count { it.errors > 0 })
                        }
                    }
                    if (group.canRename && index.supports("renameCategory")) {
                        IconButton({ editing = group }, enabled = writable) {
                            Glyph(Mark.EDIT, if (writable) Tide else Quiet, 20.dp, "重命名分类 " + group.title)
                        }
                    }
                }
            }
        }
    }
    editing?.let { group ->
        var name by remember(group.id) { mutableStateOf(group.title.take(48)) }
        val action = FeedAction("rename-category/" + group.id, "修改分类「" + group.title + "」", name.trim())
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Strong("重命名分类", 20) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(name, { name = it.take(48) }, Modifier.testTag("rss-category-name"),
                        singleLine = true, label = { Text("分类名称") },
                        isError = name != group.title && !index.validCategoryName(name))
                    Small("会同步到同账号的其他阅读器。名称须唯一，最多 48 个字符，不能含斜杠或尖括号。", lines = 5)
                }
            },
            confirmButton = {
                TextButton({ rename(action) }, enabled = writable && index.allows(action)) { Text("保存分类名称") }
            },
            dismissButton = { TextButton({ editing = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun FeedReceipts(receipts: List<FeedReceipt>, editVideo: ((FeedAction) -> Unit)?) {
    var expanded by remember(receipts) { mutableStateOf(false) }
    val counts = receipts.groupingBy { it.result }.eachCount()
    val failed = FeedResult.FAILED in counts
    val pending = FeedResult.SUBMITTED in counts || FeedResult.SKIPPED in counts
    val last = receipts.last()
    PanelBox(color = if (failed) SoftOrange else if (pending) SoftBlue else SoftSea, pad = 13) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(if (failed) Mark.ALERT else if (pending) Mark.CLOCK else Mark.NOTE,
                if (failed) Copper else Tide, 18.dp)
            Strong(if (receipts.size == 1) last.action.label else
                "本轮重试  ·  " + receipts.size + " 个源",
                15, modifier = Modifier.weight(1f), lines = 2)
            Small(minuteTime(last.at))
        }
        if (receipts.size == 1) {
            Small(last.message, Print, Modifier.padding(top = 4.dp), lines = 5)
            if (failed && last.action.path.startsWith("add/") && editVideo != null)
                TextButton({ editVideo(last.action) }) { Text("重新编辑频道") }
        } else {
            val labels = mapOf(FeedResult.CONFIRMED to "已确认", FeedResult.SUBMITTED to "待核对",
                FeedResult.FAILED to "失败", FeedResult.SKIPPED to "跳过")
            Small(labels.mapNotNull { (key, label) -> counts[key]?.let { label + " " + it } }
                .joinToString("  ·  "), Print, Modifier.padding(top = 6.dp), lines = 2)
            TextButton({ expanded = !expanded }) { Text(if (expanded) "收起结果" else "逐项查看结果") }
            if (expanded) receipts.forEach {
                Strong(labels[it.result] + "  ·  " + it.action.label, 14,
                    if (it.result == FeedResult.FAILED) Copper else Tide, lines = 2)
                Small(it.message, Print, Modifier.padding(bottom = 8.dp), lines = 5)
            }
        }
    }
}
