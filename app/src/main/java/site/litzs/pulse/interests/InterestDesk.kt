package site.litzs.pulse.interests

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.ui.*

internal fun Long.whenImported(): String =
    Instant.ofEpochSecond(this).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

@Composable
internal fun InterestDesk(
    active: Boolean,
    shared: String?,
    consumed: () -> Unit,
    openRss: () -> Unit = {},
    initialRepository: HomeUpdateTarget.Repository? = null,
    onRepositoryOpen: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val model = remember(scope) { InterestDeskState(context, scope) }
    var topics by remember { mutableStateOf(false) }
    val canPlan = Part.BLOG in LocalParts.current
    if (active && canPlan && topics) TopicDesk { topics = false }
    LaunchedEffect(canPlan) { if (!canPlan) topics = false }
    LaunchedEffect(active) {
        if (active && model.gallery == null) model.load()
    }
    LaunchedEffect(active, shared, model.gallery != null) {
        if (active && shared != null && model.gallery != null) {
            model.cancel()
            model.openAdd(0)
            model.pasted = shared
            consumed()
        }
    }
    val gallery = model.gallery
    var repositoryHandled by remember(initialRepository) { mutableStateOf(false) }
    if (active && initialRepository != null && !repositoryHandled &&
        (shared != null || (model.busy.isEmpty() && (gallery != null || model.failed)))) {
        LaunchedEffect(initialRepository) {
            repositoryHandled = true
            // Sharing takes precedence. A stale shortcut must never switch spaces or open another version.
            if (shared == null && !model.failed && model.overlay == null && model.briefDocument == null) {
                model.gallery?.atlas?.active?.homeRepository(initialRepository)?.let(model::details)
            }
            onRepositoryOpen()
        }
    }
    val sheet = model.overlay
    if (active && gallery != null && sheet != null) InterestSheet(model, gallery, sheet)
    Column(Modifier.fillMaxSize().testTag("interests-desk").semantics { paneTitle = "收藏夹" }
        .padding(horizontal = 18.dp)) {
        if (gallery == null) {
            Spacer(Modifier.height(8.dp))
            OperationLine(model)
            if (model.failed) TextButton(onClick = model::load) { Text("重新读取") }
            return@Column
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val cabinet = gallery.atlas.active
            Strong("${cabinet.name}  ·  ${cabinet.entries.size} 条收藏", 15, modifier = Modifier.weight(1f))
            Tool(Mark.CLOCK, "来源与空间", Plum, SoftPlum) {
                model.hint("")
                model.overlay = Overlay.REPORT
            }
            Tool(Mark.ADD, "添加收藏", Panel, Navy) { model.openAdd() }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp).clip(CircleShape).background(Panel).padding(4.dp)) {
            Shelf.entries.forEach { view ->
                val chosen = model.shelf == view
                val tint by animateColorAsState(if (chosen) Navy else Panel, label = "兴趣分页")
                Row(Modifier.weight(1f).clip(CircleShape).background(tint)
                    .selectable(selected = chosen, role = Role.Tab) {
                        if (!chosen) {
                            model.cancel()
                            model.hint("")
                            model.shelf = view
                        }
                    }.heightIn(min = 42.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Strong(view.label, 14, if (chosen) Panel else Quiet)
                }
            }
        }
        if (model.overlay == null) OperationLine(model)
        val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        holder.SaveableStateProvider(gallery.atlas.current.toString() + "-" + model.shelf.name) {
            when (model.shelf) {
                Shelf.SAVED -> SavedShelf(model, gallery, if (canPlan) ({ topics = true }) else null)
                Shelf.EXPLORE -> DiscoverShelf(model, gallery.index, openRss)
                Shelf.NEWS -> NewsShelf(model, gallery.atlas.active)
                Shelf.TIME -> YearsShelf(model, gallery)
            }
        }
    }
    model.briefDocument?.let { document ->
        BriefDesk(
            document,
            close = { model.closeBrief() },
            accountCurrent = { BriefSource.isCurrentAccount(context, document.account) },
            onAtlasChanged = { model.adoptBrief(it) },
        )
    }
}

internal fun Cabinet.homeRepository(target: HomeUpdateTarget.Repository): Keepsake? {
    if (github != target.space || target.key.isBlank() || target.tag.isBlank()) return null
    return entries.singleOrNull { it.key == target.key }?.takeIf {
        it.origin == Origin.GITHUB && it.tracking && !it.unavailable && it.edition?.tag == target.tag
    }
}

@Composable
internal fun OperationLine(state: InterestDeskState) {
    when {
        state.busy.isNotBlank() -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), color = Tide, strokeWidth = 2.dp)
            Small(state.busy, modifier = Modifier.weight(1f).padding(start = 12.dp))
            if (state.gallery != null) TextButton(onClick = state::cancel) { Text("取消") }
        }
        state.notice.isNotBlank() -> Row(Modifier.fillMaxWidth().padding(bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp)).background(if (state.failed) SoftOrange else SoftSea)
            .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Small(state.notice, if (state.failed) Copper else Tide, Modifier.weight(1f), 5)
            IconButton(onClick = { state.hint("") }) { Glyph(Mark.CLOSE, Print, 17.dp, "关闭提示") }
        }
    }
}

@Composable
private fun SavedShelf(model: InterestDeskState, gallery: Gallery, plan: (() -> Unit)?) {
    val cabinet = gallery.atlas.active
    val filter = model.filter
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    val rows by produceState(initialValue = cabinet.entries, gallery, filter) {
        if (filter.query.isNotEmpty()) delay(135)
        value = withContext(Dispatchers.Default) { filter.apply(cabinet.entries) }
    }
    LaunchedEffect(filter) { if (filter != Browse()) list.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize().testTag("interest-list"), state = list,
        contentPadding = PaddingValues(bottom = 30.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (plan != null && filter == Browse()) item {
            Shortcut(Mark.EDIT, "选题工作台", "从 GitHub 星标和项目雷达挑选下期内容", Tide, SoftSea, click = plan)
        }
        if (cabinet.entries.isEmpty()) {
            item {
                AtlasCover("从一条收藏开始", "把项目、视频和笔记放进同一段记忆", "开始导入") { model.openAdd() }
            }
            item { Section("选择来源") }
            item { Shortcut(Mark.GRID, "GitHub Stars", "按加星时间同步公开项目", Lime, SoftBlue) { model.openAdd(1) } }
            item { Shortcut(Mark.PLAY, "B 站收藏", "读取公开收藏夹，或导入自己的文件", Tide, SoftSea) { model.openAdd(2) } }
            item { Shortcut(Mark.NOTE, "小红书与分享", "粘贴笔记、视频或仓库链接", Copper, SoftOrange) { model.openAdd() } }
            item { Small("只有点选公开查询才会联网。分享和清单先在本机预览，确认后保存。", lines = 3) }
            return@LazyColumn
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                OutlinedTextField(filter.query, { model.filter = filter.copy(query = it.take(100)) },
                    Modifier.weight(1f).testTag("interest-query"), singleLine = true,
                    leadingIcon = { Glyph(Mark.SEARCH, Quiet, 18.dp) },
                    placeholder = { Small("搜标题、作者、语言、专题") },
                    shape = RoundedCornerShape(19.dp))
                Tool(Mark.SORT, "筛选与排序", Panel, Navy) {
                    focus.clearFocus()
                    model.overlay = Overlay.FILTER
                }
            }
        }
        if (filter != Browse()) item {
            val text = listOfNotNull(filter.origin?.label, filter.theme.takeIf { it.isNotEmpty() },
                filter.year?.let { if (it == 0) "日期不明" else "${it} 年" },
                filter.month?.let { "$it 月" },
                if (filter.excludedThemes.isNotEmpty()) "已排除隐藏主题" else null,
                if (filter.unavailableOnly) "失效或不可见" else null,
                if (filter.byImport) "按导入" else "按收藏", if (filter.recentFirst) "最新在前" else "早期在前")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Small(text.joinToString(" · "), Plum, Modifier.weight(1f))
                TextButton(onClick = { focus.clearFocus(); model.filter = Browse() }) { Text("清除") }
            }
        }
        if (cabinet.limited) item {
            Small("仅依据可见收藏 · 查看来源缺口", Copper, Modifier.fillMaxWidth().clickable {
                model.overlay = Overlay.REPORT
            }.padding(vertical = 6.dp))
        }
        if (filter == Browse() && gallery.topics.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                gallery.topics.take(12).forEach { topic ->
                    Box(Modifier.clip(CircleShape).background(SoftPlum).clickable {
                        model.filter = filter.copy(theme = topic)
                    }.padding(horizontal = 14.dp, vertical = 10.dp)) { Strong(topic, 13, Plum) }
                }
            }
        }
        item { Section("${rows.size} 条收藏", "管理来源") { model.overlay = Overlay.REPORT } }
        if (rows.isEmpty()) item { Notice("没有匹配的收藏。可以清除筛选，或试试作者、仓库名和收藏夹名称。") }
        items(rows, key = { it.key }) { item ->
            KeepsakeTile(item) {
                focus.clearFocus()
                model.details(item)
            }
        }
    }
}

@Composable
internal fun KeepsakeTile(item: Keepsake, caption: String? = null, click: () -> Unit) {
    val (tint, shade, glyph) = when (item.origin) {
        Origin.GITHUB -> Triple(Lime, SoftBlue, Mark.GRID)
        Origin.BILI -> Triple(Tide, SoftSea, Mark.PLAY)
        Origin.RED -> Triple(Copper, SoftOrange, Mark.NOTE)
    }
    PanelBox(pad = 14, click = click) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Badge(glyph, tint, shade, 39.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Small(item.origin.label + if (item.by.isNotBlank()) "   /   " + item.by else "", tint, lines = 1)
                Strong(item.displayTitle, 16, lines = 2)
                if (item.note.ifBlank { item.caption }.isNotEmpty())
                    Small(item.note.ifBlank { item.caption }, lines = 2)
                Small(caption ?: if (item.unavailable) "来源失效或不再可见 · 已保留" else
                    listOf(item.topics.firstOrNull() ?: item.theme, item.saved?.toString() ?: "收藏日期未知")
                        .joinToString("  ·  "), if (item.unavailable) Copper else Quiet, lines = 2)
            }
            if (item.tracking) Glyph(Mark.PIN, Plum, 18.dp, "已关注动态")
        }
    }
}

/** A hand-drawn stack of index cards for the collection, discovery and history headers. */
@Composable
internal fun AtlasCover(title: String, subtitle: String, action: String, click: () -> Unit) {
    PanelBox(color = Navy, pad = 18, click = click) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Strong(title, 21, Panel, lines = 2)
                Small(subtitle, Cloud, lines = 4)
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Strong(action, 14, Foam)
                    Glyph(Mark.NEXT, Foam, 15.dp)
                }
            }
            Canvas(Modifier.size(92.dp)) {
                val w = size.width
                val h = w * .74f
                val left = w * .20f
                val top = w * .13f
                listOf(Lilac, Apricot, Foam).forEachIndexed { i, color ->
                    rotate(-22f + i * 17f) {
                        drawRoundRect(color, Offset(left, top), Size(.60f * w, h),
                            androidx.compose.ui.geometry.CornerRadius(.075f * w))
                        if (i == 2) {
                            val path = Path().apply {
                                moveTo(.28f*w,.54f*w)
                                lineTo(.42f*w,.39f*w)
                                lineTo(.51f*w,.48f*w)
                                lineTo(.60f*w,.41f*w)
                                lineTo(.72f*w,.54f*w)
                                close()
                            }
                            drawPath(path, Tide)
                            drawCircle(Navy, .045f*w, Offset(.62f*w,.30f*w))
                            for (y in listOf(.64f,.72f)) drawLine(Navy, Offset(.30f*w,y*w),
                                Offset((if (y < .7f) .65f else .50f)*w,y*w), .025f*w, StrokeCap.Round)
                        }
                    }
                }
                drawCircle(Panel, w*.037f, Offset(w*.91f, w*.17f), style = Stroke(width = w*.015f))
            }
        }
    }
}
