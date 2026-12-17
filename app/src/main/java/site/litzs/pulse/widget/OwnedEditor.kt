package site.litzs.pulse.widget

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

@Composable
private fun OwnedPreview(data: OwnedSnapshot, selected: List<String>?) {
    val c = LocalContext.current
    val now = ownedClock(data.nodes)
    val face = OwnedCards.face(data, selected, now)
    val bitmap = remember(face) { Board.render(c, 320f, 144f, 520000) { owned(face) } }
    Image(
        bitmap.asImageBitmap(), face.description,
        Modifier.fillMaxWidth().aspectRatio(320f / 144), contentScale = ContentScale.Fit,
    )
}

@Composable
internal fun OwnedWidgetEntry(target: Int = 0, shortcut: Boolean = false) {
    val c = LocalContext.current
    val data = rememberOwned()
    val revision by WidgetListChanges.revision.collectAsState()
    var edit by remember(target, data.owner) { mutableStateOf(false) }
    val selection = remember(revision, target, data.owner, data.nodes) {
        if (target > 0) OwnedCards.selection(c, target, data.owner) else data.nodes.take(2).map { it.id }
    }
    val title = "自有节点 · 双行流量"
    val ready = data.nodes.isNotEmpty()
    val hint = when {
        !ready -> "到节点管理查询自有节点"
        target == 0 -> "对比两台节点的今日用量"
        selection == null -> "请选择要显示的节点"
        selection.isEmpty() -> "跟随前两台"
        else -> "按所选顺序显示"
    }
    val button = if (!ready) "去查看" else if (target > 0) "编辑这张" else "添加"
    fun open() {
        if (ready) edit = true else c.startActivity(OwnedCards.open(c, true))
    }
    if (shortcut) Shortcut(Mark.TRAFFIC, title, hint, Tide, SoftSea, button) { open() }
    else PanelBox(pad = 12) {
        OwnedPreview(data, selection)
        Row(
            Modifier.fillMaxWidth().padding(top = 7.dp, start = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Strong(title, 16, lines = 2)
                Small(hint)
            }
            FilledTonalButton(onClick = { open() }) { Text(button) }
        }
    }
    if (edit && ready) OwnedEditor(data, target) { edit = false }
}

@Composable
internal fun OwnedEditor(data: OwnedSnapshot, target: Int, manage: Boolean = false, dismiss: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by WidgetListChanges.revision.collectAsState()
    val ids = remember(revision, manage) { if (manage) OwnedCards.ids(c).sorted() else emptyList() }
    var widget by remember(target, data.owner, ids) {
        mutableIntStateOf(ids.firstOrNull { OwnedCards.selection(c, it, data.owner) == null } ?: target)
    }
    var selected by remember(data.owner, widget) {
        mutableStateOf(OwnedCards.selection(c, widget, data.owner) ?: data.nodes.take(2).map { it.id })
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val missing = selected.any { id -> data.nodes.none { it.id == id } }
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = Paper,
        title = { Strong("自有节点桌面卡", 20) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ids.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(widget == 0, { widget = 0 }, label = { Text("新增") })
                        ids.forEachIndexed { index, id ->
                            FilterChip(widget == id, { widget = id }, label = { Text("桌面卡 " + (index + 1)) })
                        }
                    }
                }
                OwnedPreview(data, selected)
                Small("按选择顺序显示，最多两台。条形长度对比当日合计。桌面上的人可以看到别名和用量。", lines = 4)
                Row(
                    Modifier.fillMaxWidth().clickable { selected = emptyList() }.heightIn(min = 44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Strong("跟随前两台", 15, Tide, Modifier.weight(1f))
                    if (selected.isEmpty()) Glyph(Mark.DONE, Tide, 19.dp, "已选中")
                }
                data.nodes.forEach { node ->
                    val rank = selected.indexOf(node.id)
                    val enabled = rank >= 0 || selected.size < 2
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = enabled) {
                            selected = if (rank >= 0) selected - node.id else selected + node.id
                        }.heightIn(min = 44.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Strong(node.label, 16, if (enabled) Print else Quiet, Modifier.weight(1f), lines = 2)
                        if (rank >= 0) Box(
                            Modifier.size(26.dp).background(if (rank == 0) Foam else Lilac, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) { Strong((rank + 1).toString(), 14, Navy) }
                    }
                }
                if (selected.size == 2) TextButton(onClick = { selected = selected.reversed() }) {
                    Text("交换节点顺序")
                }
                if (missing) Small("有节点缺少采样。可保留原配置，或先选「跟随前两台」再重新选择。", Copper, lines = 4)
                if (error.isNotBlank()) Small(error, Copper, lines = 4)
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && !missing,
                onClick = {
                    val selection = selected
                    val id = widget
                    if (id == 0) {
                        if (runCatching { OwnedCards.pin(c, data.owner, selection) }.getOrDefault(false)) {
                            Toast.makeText(c, "请在桌面确认添加", Toast.LENGTH_SHORT).show()
                            dismiss()
                        } else error = "长按桌面空白处，从「小组件 → Litz」添加自有节点卡，再回这里配置。"
                    } else {
                        busy = true
                        scope.launch {
                            if (OwnedCards.configure(c, id, data.owner, selection)) {
                                OwnedCards.redraw(c)
                                dismiss()
                            } else error = "节点或桌面卡已变化，请重新选择。"
                            busy = false
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Navy, contentColor = Color.White),
            ) { Text(if (widget > 0) "保存" else "添加到桌面") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
