package site.litzs.pulse.interests

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.YearMonth
import site.litzs.pulse.ui.*

private val pageSpacing = Arrangement.spacedBy(10.dp)
private val bottom = PaddingValues(bottom = 28.dp)

@Composable
internal fun DiscoverShelf(state: InterestDeskState, cabinet: Cabinet) {
    val results = state.found
    val known = remember(cabinet.entries) { cabinet.entries.associateBy { it.key } }
    val ids = remember(cabinet.entries) { cabinet.entries.mapNotNull { row -> row.identified?.let { it to row } }.toMap() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = bottom, verticalArrangement = pageSpacing) {
        item {
            Section("探索开源项目")
            Small("仅在点搜索时将关键词发给 GitHub。不会附带你的收藏、备注或兴趣分析。", lines = 3)
        }
        item {
            OutlinedTextField(state.search, { state.search = it.take(100) },
                Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("项目关键词") }, placeholder = { Small("例如 self-hosted music") },
                trailingIcon = {
                    IconButton(enabled = state.search.isNotBlank() && state.busy.isEmpty(), onClick = state::discover) {
                        Glyph(Mark.SEARCH, Lime, 22.dp, "搜索公开项目")
                    }
                }, shape = RoundedCornerShape(19.dp))
        }
        item {
            Options(listOf("星标最多", "最近推送"), if (state.latest) 1 else 0) { state.latest = it == 1 }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("家庭影音" to "media server", "自托管" to "self-hosted", "阅读" to "epub reader",
                    "音乐" to "music player", "效率" to "productivity").forEach { (topic, term) ->
                    Box(Modifier.clip(CircleShape).background(SoftBlue).clickable { state.search = term }
                        .padding(horizontal = 14.dp, vertical = 10.dp)) { Strong(topic, 13, Lime) }
                }
            }
        }
        item {
            Button(onClick = state::discover, modifier = Modifier.fillMaxWidth(),
                enabled = state.search.isNotBlank() && state.busy.isEmpty()) { Text("搜索 GitHub") }
        }
        if (results == null) {
            item { Notice("选择一个关键词，找到喜欢的仓库后可以收藏到本机、追踪正式版本。不会修改 GitHub 上的 Star。") }
        } else {
            item { Section(state.foundLabel) }
            if (results.isEmpty()) item { Small("没有匹配项目，换个关键词试试。") }
            items(results.distinctBy { it.key }, key = { it.key }) { item ->
                val previous = item.identified?.let(ids::get) ?: known[item.key]
                KeepsakeTile(item, listOfNotNull(item.language.takeIf(String::isNotEmpty), "${item.stars} Stars",
                    if (previous != null) "已收藏" else "查看详情").joinToString("  ·  ")) {
                    state.details(previous ?: item)
                }
            }
        }
    }
}

@Composable
internal fun NewsShelf(state: InterestDeskState, cabinet: Cabinet) {
    val watched = cabinet.entries.filter { it.tracking }.sortedWith(
        compareByDescending<Keepsake> { it.edition?.unseen == true }.thenByDescending { it.edition?.day })
    val news = watched.count { it.edition?.unseen == true }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = bottom, verticalArrangement = pageSpacing) {
        if (watched.isEmpty()) {
            item {
                AtlasCover("把发版留在这里", "打开一个 GitHub 项目，开启“跟踪正式版本”。", "去发现") {
                    state.shelf = Shelf.EXPLORE
                }
            }
            if (cabinet.entries.any { it.origin == Origin.GITHUB })
                item { Shortcut(Mark.BOOKMARK, "从收藏中挑选", "查看已保存的仓库") {
                    state.browse(Browse(origin = Origin.GITHUB))
                } }
        } else {
            item {
                PanelBox(color = Navy, pad = 17) {
                    Strong("$news 个新版本", 22, Panel)
                    Small("追踪 ${watched.size} / 12  ·  " +
                        (cabinet.lastChecked?.let { "上次检查 " + it.whenImported() } ?: "尚未检查"), Cloud, lines = 3)
                    if (cabinet.updateInfo.isNotBlank()) Small(cabinet.updateInfo, Apricot, lines = 4)
                    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = state::refresh, enabled = state.busy.isBlank() && watched.any { !it.unavailable },
                            colors = ButtonDefaults.buttonColors(containerColor = Foam, contentColor = Navy)) {
                            Text("检查动态")
                        }
                        if (news > 0) TextButton(onClick = state::markRead) { Text("全部已读", color = Panel) }
                    }
                }
            }
            items(watched, key = { it.key }) { item ->
                val release = item.edition
                PanelBox(pad = 15, click = { state.details(item) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Strong(item.title, 15, modifier = Modifier.weight(1f), lines = 2)
                        if (release?.unseen == true) Tag("新版本", Tide, SoftSea)
                    }
                    if (release != null) {
                        Spacer(Modifier.height(7.dp))
                        Strong(release.label.ifBlank { release.tag }, 19, Lime, lines = 2)
                        Small(listOfNotNull(release.tag, release.day?.toString()).joinToString("  ·  "))
                    } else Small("尚无版本记录")
                    if (item.unavailable) Small("已暂停检查 · 上次同步未见此项目", Copper)
                }
            }
        }
        item { Small("检查时仅查询已选项目的最新正式版。第一次只记下当前版本，之后同一版本不会重复提醒。关闭页面后不轮询。", lines = 5) }
    }
}

@Composable
internal fun YearsShelf(state: InterestDeskState, gallery: Gallery) {
    val cabinet = gallery.atlas.active
    val dates = gallery.dates
    LazyColumn(Modifier.fillMaxSize().testTag("interest-history"), contentPadding = bottom, verticalArrangement = pageSpacing) {
        item {
            PanelBox(color = Navy, pad = 18) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Strong("近十二个月", 17, Panel, Modifier.weight(1f))
                    Strong("${dates.monthly.sum()} 条", 19, Foam)
                }
                Small("按收藏日期  ·  点柱形查看月份", Cloud, lines = 2)
                MonthChart(dates.monthly) { month ->
                    state.browse(Browse(year = month.year, month = month.monthValue))
                }
                Small("全部历史  ·  日期可用 ${dates.dated} 条  ·  日期未知或异常 ${dates.missing} 条", Cloud, lines = 3)
            }
        }
        if (cabinet.limited) item {
            Notice("仅依据已读到的收藏。缺页或不可见的内容不会被认作兴趣下降。", true)
        }
        item {
            Section("兴趣变化", "分析设置") { state.overlay = Overlay.PROFILE }
            Small("按不同收藏日、跨月与跨年记录估计。点开主题可查看依据。", lines = 3)
        }
        if (!cabinet.analyze) item { Notice("分析已关闭。收藏与日期仍可检索。") }
        else if (dates.portraits.isEmpty()) item {
            Notice("暂无能判断主题的带日期收藏。导入带收藏时间和标题的清单后再来看看。")
        }
        items(dates.portraits, key = { "theme:" + it.topic }) { item ->
            PanelBox(pad = 15, click = {
                state.portrait = item
                state.overlay = Overlay.SUBJECT
            }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Strong(item.topic, 18, modifier = Modifier.weight(1f), lines = 2)
                    Tag(item.label, Plum, SoftPlum)
                }
                Spacer(Modifier.height(8.dp))
                Small("近 30 天 ${item.recent} 条  ·  涉及 ${item.years} 年  ·  ${item.days} 个收藏日", lines = 2)
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f).height(5.dp).clip(CircleShape).background(Paper)) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(item.confidence / 100f).background(Tide))
                    }
                    Small("置信度 ${item.confidence} / 100", Tide)
                }
            }
        }
        if (dates.memories.isNotEmpty()) {
            item { Section(if (dates.anniversary) "那年今日" else "旧日回顾") }
            items(dates.memories, key = { it.key }) { saved -> KeepsakeTile(saved) { state.details(saved) } }
        }
    }
}

@Composable
private fun MonthChart(values: List<Int>, show: (YearMonth) -> Unit) {
    var picked by remember(values) { mutableIntStateOf(values.lastIndex) }
    val now = YearMonth.now()
    val peak = values.maxOrNull()?.coerceAtLeast(1) ?: 1
    Row(Modifier.padding(top = 12.dp).fillMaxWidth().height(86.dp), verticalAlignment = Alignment.Bottom) {
        values.forEachIndexed { i, count ->
            val label = now.minusMonths((values.lastIndex - i).toLong()).toString()
            Box(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = "$label 收藏 $count 条" }
                .clickable { picked = i }.padding(horizontal = 3.dp), contentAlignment = Alignment.BottomCenter) {
                Box(Modifier.fillMaxWidth().height((4 + 76f * count / peak).dp).clip(RoundedCornerShape(6.dp))
                    .background(if (i == picked) Apricot else if (count == 0) Quiet else Foam))
            }
        }
    }
    val month = now.minusMonths((values.lastIndex - picked).toLong())
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Strong("$month  /  ${values[picked]} 条", 14, Apricot, Modifier.weight(1f).padding(vertical = 9.dp))
        if (values[picked] > 0) TextButton(onClick = { show(month) }) { Text("查看本月", color = Foam) }
    }
}
