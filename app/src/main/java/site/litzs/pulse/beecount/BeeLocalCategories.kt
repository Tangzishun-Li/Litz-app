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
    item {
        Notice("长按同级分类后上下拖动可排序，也可用左右箭头。点分类查看对应流水。")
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
                ui.flow(BeeFind(kind = group.kind, category = group.name, includeChildren = true))
            }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Badge(beeIcons[group.icon], beeColors[group.color], beeSurfaces[group.color], 34.dp)
                    Strong(group.name, 15, modifier = Modifier.weight(1f), lines = 3)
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
        LocalGrid(targets) { cat, m ->
            LocalChip(cat.label, cat == target, m, cat.color) { target = cat }
        }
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
        PanelBox(pad = 13, click = { ui.flow(BeeFind(tag = tag.name)) }) {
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
    if (original != null) BeeAction("删除标签", Modifier.fillMaxWidth(), SoftOrange, Copper) {
        ui.confirm("删除「${original.name}」并解除与流水及周期任务的关联？原流水会保留。") {
            val next = book.copy(tags = book.tags - original).mapRows { it.copy(tags = it.tags - original.name) }
            ui.update(next, "已删除标签")
        }
    }
}
