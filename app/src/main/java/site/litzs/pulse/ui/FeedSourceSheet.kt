package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.readerTitle
import site.litzs.pulse.widget.SourceRule
import site.litzs.pulse.widget.caption

internal fun Feed.platform() = when (kind) {
    "youtube" -> "YouTube"
    "bili" -> "哔哩哔哩"
    else -> "RSS"
}

internal fun Feed.status(rule: SourceRule?): String {
    val at = checkedAt(checked)
    val state = when {
        disabled -> "已暂停"
        errors > 0 -> "抓取失败 " + errors + " 次"
        period == 0 && newest != null -> "最新文章 " + minuteTime(newest)
        period == 0 -> "由 FreshRSS 更新"
        at == null -> "暂无抓取记录"
        System.currentTimeMillis() / 1000 - at > maxOf(7200L, period * 3L) -> "长时间未更新"
        else -> minuteTime(at)
    }
    val plan = if (rule != null) "单源 · " + rule.clock.caption() + if (rule.notify) " · 提醒" else ""
        else entries?.let { it.toString() + " 条" }
    return listOfNotNull(platform().takeIf { kind != "rss" }, state, plan).joinToString("  ·  ")
}

@Composable
internal fun FeedSourceSheet(
    index: FeedIndex, feed: Feed, rule: SourceRule?, writable: Boolean, canPreview: Boolean,
    close: () -> Unit, preview: () -> Unit, plan: (() -> Unit)?, send: (FeedAction) -> Unit,
) {
    var editing by remember(feed.id) { mutableStateOf("") }
    val category = index.categories.firstOrNull { it.id == feed.categoryId }?.title ?: "未分类"
    val groups = index.categories.filter { it.id > 0 }
    fun back() { if (editing.isEmpty()) close() else editing = "" }
    LibrarySheet(feed.readerTitle, ::back, feed.platform() + "  ·  " + category) {
        if (editing == "move") {
            var search by remember { mutableStateOf("") }
            TextButton({ back() }) { Text("返回订阅详情") }
            OutlinedTextField(search, { search = it.take(100) }, Modifier.fillMaxWidth(),
                singleLine = true, label = { Text("查找目标分类") })
            val visible = groups.filter { it.title.contains(search.trim(), ignoreCase = true) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                if (visible.isEmpty()) item { Notice("没有匹配的分类") }
                items(visible, key = { it.id }) { group ->
                    val action = FeedAction("move/" + feed.id + "/" + group.id, "移动到「" + group.title + "」")
                    TextButton({ send(action) }, Modifier.fillMaxWidth(), enabled = writable && index.allows(action)) {
                        Text(group.title + if (group.id == feed.categoryId) "  ·  当前" else "")
                    }
                }
            }
        } else if (editing == "rename") {
            var name by remember { mutableStateOf(feed.title.take(48)) }
            val action = FeedAction("rename/" + feed.id, "修改名称", name.trim())
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it.take(48) }, Modifier.fillMaxWidth(),
                    label = { Text("订阅源名称") }, singleLine = true, isError = !validFeedName(name))
                Small("保存到 FreshRSS，同账号的其他阅读器同步后也会显示新名称。", lines = 4)
                Button({ send(action) }, Modifier.fillMaxWidth(), enabled = writable && index.allows(action)) {
                    Text("保存名称")
                }
                TextButton({ back() }) { Text("返回订阅详情") }
            }
        } else {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                PanelBox(color = Paper, pad = 14) {
                    Strong((feed.unread?.let { "未读 " + it } ?: "未读数未知") +
                        (feed.entries?.let { "  ·  共 " + it + " 条" } ?: ""), 17)
                    if (feed.newest != null) Small("最新文章 " + minuteTime(feed.newest))
                    val last = checkedAt(feed.checked)
                    Small(when {
                        feed.period > 0 -> "最近抓取 " + minuteTime(last) + "  ·  约每 " +
                            (feed.period / 60).coerceAtLeast(1) + " 分钟"
                        last != null -> "最近抓取 " + minuteTime(last)
                        else -> "由 FreshRSS 自动抓取，服务器未提供抓取时间"
                    }, lines = 3)
                    if (rule != null) {
                        Spacer(Modifier.height(6.dp))
                        Small("单源计划  ·  " + rule.clock.caption() + when {
                            rule.clock.manual -> ""
                            rule.grab -> "  ·  请求抓取"
                            else -> "  ·  仅读取"
                        } + if (rule.notify) "  ·  提醒" else "", Tide, lines = 3)
                        if (!rule.clock.manual) Small("下次计划 " + minuteTime(rule.next))
                    }
                }
                when {
                    feed.disabled -> Notice("此源已暂停，恢复前不会派发单源抓取任务。")
                    feed.errors > 0 -> Notice("抓取失败 " + feed.errors + " 次 · " +
                        sourceProblem(feed.failureCode), true)
                }
                if (canPreview) {
                    Button(preview, Modifier.fillMaxWidth()) {
                        Glyph(Mark.READ, Ink, 18.dp)
                        Spacer(Modifier.width(6.dp))
                        Text("预览文章")
                    }
                    Small("只读订阅中的内容，不标记已读，不请求原文站点。", lines = 3)
                }
                if (index.supports("single")) {
                    val action = FeedAction(feed.id.toString(), "抓取「" + feed.title + "」")
                    FilledTonalButton({ send(action) }, Modifier.fillMaxWidth(),
                        enabled = writable && index.allows(action)) { Text("现在抓取此源") }
                }
                if (plan != null) OutlinedButton(plan, Modifier.fillMaxWidth()) {
                    Glyph(Mark.CLOCK, Tide, 18.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("单源刷新与提醒")
                }
                if (index.supports("rename")) FilledTonalButton({ editing = "rename" },
                    Modifier.fillMaxWidth(), enabled = writable) { Text("修改名称") }
                if (index.supports("move")) FilledTonalButton({ editing = "move" },
                    Modifier.fillMaxWidth(), enabled = writable && groups.any { it.id != feed.categoryId }) {
                    Text("移动到其他分类")
                }
                if (index.supports("pause")) {
                    val name = if (feed.disabled) "恢复自动抓取" else "暂停自动抓取"
                    val action = FeedAction((if (feed.disabled) "resume/" else "pause/") + feed.id, name)
                    TextButton({ send(action) }, Modifier.fillMaxWidth(), enabled = writable && index.allows(action)) {
                        Text(name)
                    }
                }
            }
        }
    }
}
