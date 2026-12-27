package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.Feed
import site.litzs.pulse.data.RssSnapshot
import site.litzs.pulse.rss.ReaderPlan
import site.litzs.pulse.rss.ReaderPriority
import site.litzs.pulse.rss.SourceRule
import site.litzs.pulse.rss.matchesReaderTitle
import site.litzs.pulse.rss.readerTitle

internal enum class ReaderUnit(val label: String, val minutes: Int) {
    Minutes("分钟", 1), Hours("小时", 60), Days("天", 1440);

    fun parse(text: String): Int? {
        if (text.length !in 1..6 || text.any { it !in '0'..'9' }) return null
        return (text.toInt() * minutes).takeIf { it in ReaderPlan.MIN..ReaderPlan.MAX }
    }

    companion object {
        fun forInterval(minutes: Int) = entries.last { minutes % it.minutes == 0 }
    }
}

internal fun readerInterval(minutes: Int): String {
    if (minutes == 0) return "仅手动"
    val unit = ReaderUnit.forInterval(minutes)
    return (minutes / unit.minutes).toString() + " " + unit.label
}

@Composable
internal fun ReaderIntervalRow(title: String, value: String, modifier: Modifier = Modifier, edit: () -> Unit) {
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Paper).clickable(onClick = edit)
        .heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(Mark.CLOCK, Tide, 20.dp)
        Strong(title, 15, modifier = Modifier.weight(1f), lines = 2)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Strong(value, 14, Tide, lines = 3)
        }
        Glyph(Mark.NEXT, Quiet, 15.dp)
    }
}

@Composable
internal fun ReaderIntervalEditor(
    title: String, initial: Int?, defaultMinutes: Int? = null,
    close: () -> Unit, choose: (Int?) -> Unit,
) {
    val source = defaultMinutes != null
    val initialMinutes = initial?.takeIf { it > 0 } ?: defaultMinutes?.takeIf { it > 0 } ?: 30
    var mode by remember { mutableIntStateOf(when (initial) { null -> 0; 0 -> 1; else -> 2 }) }
    var unit by remember { mutableStateOf(ReaderUnit.forInterval(initialMinutes)) }
    var input by remember { mutableStateOf((initialMinutes / unit.minutes).toString()) }
    val value = unit.parse(input)
    val modes = listOf("跟随默认", "仅手动", "按间隔")
    val presets = ReaderPlan.presets
    AlertDialog(
        onDismissRequest = close,
        title = { Strong(title, 19, lines = 2) },
        containerColor = Panel,
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val shift = if (source) 0 else 1
                ReaderSegments(modes.drop(shift), mode - shift) { mode = it + shift }
                when (mode) {
                    0 -> Small("当前默认 · " + readerInterval(checkNotNull(defaultMinutes)) + "，以后随默认间隔一起变更。", lines = 4)
                    1 -> Small(if (source) "只在手动同步时更新，打开最新文章时也会跳过。"
                        else "不安排默认后台任务。单独设置的订阅与打开时同步可继续运行。", lines = 4)
                    else -> {
                        ReaderSegments(ReaderUnit.entries.map { it.label }, unit.ordinal) {
                            unit = ReaderUnit.entries[it]
                        }
                        OutlinedTextField(input, { input = it.take(64) }, Modifier.fillMaxWidth().testTag("rss-period-value"),
                            label = { Text("每隔") }, suffix = { Text(unit.label) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            isError = value == null, shape = RoundedCornerShape(16.dp))
                        Small(if (value == null) "请输入整数，间隔最短 15 分钟，最长 365 天。"
                            else "每 " + readerInterval(value) + " 同步一次，系统可能延后执行。",
                            if (value == null) Copper else Quiet, lines = 4)
                        Strong("推荐", 15)
                        ReaderSegments(presets.map(::readerInterval), presets.indexOfFirst { it == value }) {
                            val picked = presets[it]
                            unit = ReaderUnit.forInterval(picked)
                            input = (picked / unit.minutes).toString()
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(close) { Text("取消") } },
        confirmButton = {
            Button({
                choose(when (mode) { 0 -> null; 1 -> 0; else -> checkNotNull(value) })
            }, enabled = mode != 2 || value != null) { Text("使用此间隔") }
        },
    )
}

@Composable
internal fun ReaderIntervals(
    directory: RssSnapshot, plan: ReaderPlan, update: (ReaderPlan) -> Unit,
    alerts: Map<Long, SourceRule>?, updateRule: (Long, SourceRule) -> Unit,
    enableAlerts: () -> Unit, close: () -> Unit,
) {
    var editing by remember { mutableStateOf<Feed?>(null) }
    var term by remember { mutableStateOf("") }
    var customOnly by remember { mutableStateOf(false) }
    val groups = remember(directory) { directory.categories.associate { it.id to it.title } }
    val known = remember(directory) { directory.feeds.mapTo(hashSetOf()) { it.id } }
    val absent = plan.intervals.keys.count { it !in known }
    val selected = remember(directory, alerts) {
        directory.feeds.filter { feed -> alerts?.get(feed.id)?.let { it.notify && it.priority != ReaderPriority.Off } == true }
            .mapTo(hashSetOf()) { it.id }
    }
    val custom = if (alerts == null) plan.intervals.keys else selected
    val feeds = remember(directory, custom, customOnly, term) {
        val text = term.trim()
        directory.feeds.filter { feed ->
            (!customOnly || feed.id in custom) &&
                (feed.matchesReaderTitle(text) || groups[feed.categoryId].orEmpty().contains(text, true))
        }
    }
    val title = if (alerts == null) "按订阅设置" else "频道提醒"
    val sub = if (alerts == null) "默认 · " + readerInterval(plan.minutes)
        else if (plan.notify) "新文章提醒已开启" else "新文章提醒已关闭"
    LibrarySheet(title, close, sub, initiallyFull = true) {
        OutlinedTextField(term, { term = it.take(128) }, Modifier.fillMaxWidth().testTag("rss-period-search"),
            singleLine = true, shape = RoundedCornerShape(18.dp), placeholder = { Text("搜索订阅或分组") },
            leadingIcon = { Glyph(Mark.SEARCH, Quiet, 19.dp) },
            trailingIcon = { if (term.isNotEmpty()) IconButton({ term = "" }) { Glyph(Mark.CLOSE, Quiet, 18.dp, "清空搜索") } })
        Spacer(Modifier.height(12.dp))
        ReaderSegments(listOf("全部 " + known.size,
            if (alerts == null) "单独设置 " + (plan.intervals.size - absent) else "已选 " + selected.size),
            if (customOnly) 1 else 0) { customOnly = it == 1 }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp)) {
            if (alerts == null && absent > 0) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Small("有 " + absent + " 项不在当前订阅列表中", modifier = Modifier.weight(1f))
                    TextButton({ update(plan.copy(intervals = plan.intervals.filterKeys { it in known })) }) {
                        Text("清理失效项")
                    }
                }
            }
            if (feeds.isEmpty()) item {
                Notice(when {
                    known.isEmpty() -> "暂无来源，请先在最新文章里同步订阅。"
                    customOnly && alerts != null && selected.isEmpty() -> "尚未选择提醒频道"
                    customOnly && alerts == null && plan.intervals.size == absent -> "当前所有订阅都跟随默认间隔。"
                    else -> "未找到匹配的订阅或分组。"
                })
            }
            items(feeds, key = { it.id }) { feed ->
                val interval = plan.intervals[feed.id]
                val tag = if (alerts == null) "rss-period-" else "rss-alert-"
                val label = when {
                    alerts == null -> interval?.let(::readerInterval) ?: "跟随默认"
                    feed.id !in selected -> "关闭"
                    feed.disabled -> "已暂停"
                    (interval ?: plan.minutes) == 0 -> "仅手动"
                    alerts[feed.id]?.reminders.isNullOrEmpty() -> "同步后立即"
                    else -> "每天定时"
                }
                Row(Modifier.fillMaxWidth().testTag(tag + feed.id).clickable { editing = feed }
                    .padding(horizontal = 6.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Strong(feed.readerTitle, 16, lines = 2)
                        Small(groups[feed.categoryId].orEmpty().ifBlank { "未分类" } +
                            if (feed.disabled) " · 已暂停" else "")
                    }
                    Strong(label, 14, if (feed.id in custom) Tide else Quiet)
                    Glyph(Mark.NEXT, Quiet, 16.dp)
                }
                HorizontalDivider(color = Line)
            }
        }
        Button(close, Modifier.fillMaxWidth().padding(vertical = 10.dp)) { Text("返回并继续设置") }
    }
    editing?.let { feed ->
        if (alerts != null) ReaderChannelSettings(feed, plan, alerts[feed.id] ?: SourceRule(),
            update, { updateRule(feed.id, it) }, enableAlerts) { editing = null }
        else ReaderIntervalEditor(feed.readerTitle, plan.intervals[feed.id], plan.minutes, { editing = null }) {
            update(plan.withInterval(feed.id, it))
            editing = null
        }
    }
}

@Composable
private fun ReaderChannelSettings(
    feed: Feed, plan: ReaderPlan, rule: SourceRule,
    update: (ReaderPlan) -> Unit, change: (SourceRule) -> Unit,
    enableAlerts: () -> Unit, close: () -> Unit,
) {
    var interval by remember(feed.id) { mutableStateOf(false) }
    val minutes = plan.intervals[feed.id] ?: plan.minutes
    LibrarySheet(feed.readerTitle, close, "频道提醒", initiallyFull = true) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (feed.disabled) Notice("来源已暂停")
            if (!feed.disabled || rule.notify) {
                PreferenceFlag(if (rule.priority == ReaderPriority.Off) "开启普通提醒" else "接收提醒", rule.notify) {
                    val priority = if (it && rule.priority == ReaderPriority.Off) ReaderPriority.Normal else rule.priority
                    change(rule.copy(notify = it, priority = priority))
                }
            }
            if (rule.notify && rule.priority != ReaderPriority.Off && !feed.disabled) {
                if (!plan.notify) TextButton(enableAlerts) { Text("开启新文章提醒（所有已选频道）") }
                ReaderIntervalRow("后台间隔", readerInterval(minutes)) { interval = true }
                if (minutes == 0) TextButton({ update(plan.withInterval(feed.id, ReaderPlan.REMOTE_DEFAULT)) }) {
                    Text("仅此频道每 30 分钟刷新")
                }
                val priorities = ReaderPriority.entries.filterNot { it == ReaderPriority.Off }
                ReaderSegments(priorities.map { it.label }, priorities.indexOf(rule.priority)) {
                    change(rule.copy(priority = priorities[it]))
                }
                ReaderAlertTimes(rule, plan.notify && minutes > 0, change)
            }
        }
        Button(close, Modifier.fillMaxWidth().padding(vertical = 10.dp)) { Text("返回频道列表") }
    }
    if (interval) ReaderIntervalEditor(feed.readerTitle, plan.intervals[feed.id], plan.minutes, { interval = false }) {
        update(plan.withInterval(feed.id, it))
        interval = false
    }
}
