package site.litzs.pulse.beecount

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import site.litzs.pulse.ui.*
import kotlin.math.roundToInt

internal fun LazyListScope.localGroups(ui: BeeLocalState) {
    val book = ui.book
    val counts = book.entries.groupingBy { it.kind to it.category }.eachCount()
    item {
        Notice("点分类查看明细、子分类占比和迁移选项。长按拖动同级分类或使用左右箭头排序。")
        LocalChip("补齐常用分类") {
            val groups = book.categories.toMutableList()
            beeTemplates().forEach { cat ->
                if (groups.none { it.kind == cat.kind && it.name == cat.name }) {
                    val parent = groups.find { it.kind == cat.kind && it.name == cat.parent }
                    groups.add(if (parent != null && parent.parent.isNotEmpty()) cat.copy(parent = "") else cat)
                }
            }
            ui.update(book.copy(categories = groups), "已补齐常用分类，原设置保持不变")
        }
    }
    listOf("expense" to "支出分类", "income" to "收入分类").forEach { (kind, label) ->
        val groups = book.categories.filter { it.kind == kind }
        val ordered = groups.filter { it.parent.isEmpty() }.flatMap { parent ->
            listOf(parent) + groups.filter { it.parent == parent.name }
        }
        item { Section(label, "新建") { ui.open(BeePane.Group(kind = kind)) } }
        items(ordered, key = { "category-${it.kind}-${it.name}" }) { group ->
            val siblings = groups.filter { it.parent == group.parent }
            val position = siblings.indexOf(group)
            val count = (counts[group.kind to group.name] ?: 0) + groups
                .filter { it.parent == group.name }.sumOf { counts[it.kind to it.name] ?: 0 }
            fun move(target: Int) {
                if (target !in siblings.indices || target == position) return
                val changes = siblings.reposition(position, target).iterator()
                val updated = book.categories.map {
                    if (it.kind == group.kind && it.parent == group.parent) changes.next() else it
                }
                ui.update(book.copy(categories = updated), "")
            }
            var offset by remember { mutableFloatStateOf(0f) }
            val reorder = Modifier.padding(start = if (group.parent.isEmpty()) 0.dp else 19.dp)
                .zIndex(if (offset == 0f) 0f else 1f).graphicsLayer { translationY = offset }
                .pointerInput(group, siblings) {
                    detectDragGesturesAfterLongPress(
                        onDrag = { change, delta -> change.consume(); offset += delta.y },
                        onDragCancel = { offset = 0f },
                        onDragEnd = {
                            val distance = (offset / size.height.coerceAtLeast(1)).roundToInt()
                            offset = 0f
                            move((position + distance).coerceIn(siblings.indices))
                        },
                    )
                }
            PanelBox(modifier = reorder, pad = 11, click = {
                ui.open(BeePane.Lens(category = group))
            }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Badge(beeIcons[group.icon], beeColors[group.color], beeSurfaces[group.color], 34.dp)
                    Column(Modifier.weight(1f)) {
                        Strong(group.name, 15, lines = 3)
                        Small("$count 笔")
                    }
                    if (position > 0) Tool(Mark.BACK, "向上移") { move(position - 1) }
                    if (position < siblings.lastIndex) Tool(Mark.NEXT, "向下移") { move(position + 1) }
                    Tool(Mark.EDIT, "编辑分类", bg = Paper) { ui.open(BeePane.Group(group, kind)) }
                }
            }
        }
    }
}

@Composable
internal fun LocalGroupEditor(ui: BeeLocalState, edit: BeePane.Group) {
    val book = ui.book
    val original = edit.original
    val options = book.categories.filter { it.kind == edit.kind && it != original }
    val children = options.filter { it.parent == original?.name }
    val linked = original != null && (book.entries.any { it.kind == edit.kind && it.category == original.name } ||
        book.schedules.any { it.template.kind == edit.kind && it.template.category == original.name })
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var parent by remember { mutableStateOf(original?.parent.orEmpty()) }
    var icon by remember { mutableIntStateOf(original?.icon ?: 0) }
    var color by remember { mutableIntStateOf(original?.color ?: 3) }
    var target by remember { mutableStateOf<BeeCategory?>(null) }
    LocalField(if (edit.kind == "expense") "支出分类名称" else "收入分类名称", name) { name = it }
    if (children.isEmpty()) {
        Small("父分类")
        LocalStrip {
            LocalChip("无", parent.isEmpty()) { parent = "" }
            options.filter { it.parent.isEmpty() }.forEach { cat ->
                LocalChip(cat.name, parent == cat.name, color = cat.color) { parent = cat.name }
            }
        }
    } else Small("已有子分类，请先移走子分类再降级此分类。", lines = 3)
    LocalStyle(icon, color, { icon = it }) { color = it }
    BeeAction("保存分类", Modifier.fillMaxWidth(), enabled = !ui.busy) {
        val title = name.trim()
        if (title.isEmpty() || options.any { it.name == title }) {
            ui.problem = "当前收支类型下的分类名称必须非空且唯一。"
            return@BeeAction
        }
        val replacement = BeeCategory(title, edit.kind, parent, icon, color, original?.budget ?: 0L)
        val next = when {
            original == null -> book.copy(categories = book.categories + replacement)
            else -> book.rewriteGroup(original, replacement, merge = false)
        }
        ui.update(next, "已保存分类")
    }
    if (original == null) return
    BeeAction("查看明细与迁移", Modifier.fillMaxWidth(), SoftSea, Tide) {
        ui.open(BeePane.Lens(category = original))
    }
    if (!linked && children.isEmpty()) {
        BeeAction("删除分类", Modifier.fillMaxWidth(), SoftOrange, Copper) {
            ui.confirm("确认删除「${original.name}」及其预算？") {
                ui.update(book.copy(categories = book.categories - original), "已删除分类")
            }
        }
    } else Small("已有流水、周期计划或子分类。可合并到同类型分类。", lines = 3)
    val targets = options.filter { children.isEmpty() || it.parent.isEmpty() }
    if (targets.isNotEmpty()) {
        Section("合并与迁移")
        Small("合并后会迁移相关流水、子分类和周期记账。仅保留目标分类的预算。", lines = 4)
        LocalChoices(targets, { it.label }, { it == target }, { it.color }) { target = it }
        BeeAction("合并到所选分类", Modifier.fillMaxWidth(), SoftOrange, Copper, target != null) {
            val selected = target ?: return@BeeAction
            ui.confirm("将「${original.name}」并入「${selected.name}」，原分类及其预算将被移除。") {
                ui.update(book.rewriteGroup(original, selected, true), "已迁移分类和关联流水")
            }
        }
    }
}

private fun BeeBookData.rewriteGroup(original: BeeCategory, target: BeeCategory, merge: Boolean): BeeBookData {
    val groups = categories.mapNotNull {
        when {
            it == original -> if (merge) null else target
            it.kind == original.kind && it.parent == original.name -> it.copy(parent = target.name)
            else -> it
        }
    }
    return copy(categories = groups).mapRows {
        if (it.kind == original.kind && it.category == original.name) it.copy(category = target.name) else it
    }
}

internal fun LazyListScope.localLabels(ui: BeeLocalState) {
    val book = ui.book
    val counts = book.entries.flatMap { it.tags }.groupingBy { it }.eachCount()
    item {
        Section("标签", "新建") { ui.open(BeePane.Label()) }
        if (book.tags.isEmpty()) Small("可为一笔交易添加多个标签。点标签可查看相关的全部流水。", lines = 4)
    }
    items(book.tags, key = { "label-${it.name}" }) { tag ->
        PanelBox(pad = 13, click = { ui.open(BeePane.Lens(tag = tag)) }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Dot(beeColors[tag.color], 12)
                Strong(tag.name, 16, modifier = Modifier.weight(1f), lines = 3)
                Small("${counts[tag.name] ?: 0} 笔")
                Tool(Mark.EDIT, "编辑标签", bg = Paper) { ui.open(BeePane.Label(tag)) }
            }
        }
    }
}

@Composable
internal fun LocalTagEditor(ui: BeeLocalState, original: BeeLocalTag?) {
    val book = ui.book
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var color by remember { mutableIntStateOf(original?.color ?: 3) }
    LocalField("标签名", name) { name = it }
    LocalStyle(null, color) { color = it }
    BeeAction("保存标签", Modifier.fillMaxWidth()) {
        val title = name.trim()
        if (title.isEmpty() || book.tags.any { it != original && it.name == title }) {
            ui.problem = "请输入未使用的标签名称。"
            return@BeeAction
        }
        val tag = BeeLocalTag(title, color)
        val next = if (original == null) book.copy(tags = book.tags + tag)
        else book.copy(tags = book.tags.map { if (it == original) tag else it }).mapRows { row ->
            row.copy(tags = row.tags.map { if (it == original.name) title else it })
        }
        ui.update(next, "已保存标签")
    }
    if (original == null) return
    BeeAction("查看明细与迁移", Modifier.fillMaxWidth(), SoftSea, Tide) { ui.open(BeePane.Lens(tag = original)) }
    val targets = book.tags.filterNot { it == original }
    if (targets.isNotEmpty()) {
        var merge by remember { mutableStateOf(false) }
        var target by remember { mutableStateOf<BeeLocalTag?>(null) }
        LocalToggle("合并标签并移除原标签", merge) { merge = it }
        if (merge) {
            LocalChoices(targets, { it.name }, { it == target }, { it.color }) { target = it }
            val count = book.entries.count { original.name in it.tags }
            val rules = book.schedules.count { original.name in it.template.tags }
            BeeAction("核对合并", Modifier.fillMaxWidth(), SoftOrange, Copper, target != null) {
                val chosen = target ?: return@BeeAction
                val next = book.copy(tags = targets).mapRows { row ->
                    row.copy(tags = row.tags.map { if (it == original.name) chosen.name else it }.distinct())
                }
                ui.confirm("把「${original.name}」并入「${chosen.name}」并移除原标签。涉及 $count 笔流水和 $rules 个周期任务，重复标签只保留一个。") {
                    ui.update(next, "已合并标签并更新关联记录")
                }
            }
        }
    }
    BeeAction("删除标签", Modifier.fillMaxWidth(), SoftOrange, Copper) {
        ui.confirm("删除「${original.name}」并解除与流水及周期任务的关联？原流水会保留。") {
            val next = book.copy(tags = book.tags - original).mapRows { it.copy(tags = it.tags - original.name) }
            ui.update(next, "已删除标签")
        }
    }
}
