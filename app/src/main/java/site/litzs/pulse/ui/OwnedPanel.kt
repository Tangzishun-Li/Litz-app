package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*

@Composable
internal fun rememberOwned(active: Boolean = false, plan: Schedule? = null): OwnedSnapshot {
    val c = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val route by ServiceProfile.revision.collectAsState()
    val revision by Part.revision.collectAsState()
    var verified by remember(c, route, revision) { mutableStateOf("") }
    val snapshot by OwnedTraffic.state.collectAsState()
    LaunchedEffect(c, lifecycle, route, revision, active, plan) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val data = OwnedTraffic.load(c)
            verified = data.owner
            if (active && data.owner.isNotEmpty() && plan != null && plan.periodSeconds > 0 &&
                System.currentTimeMillis() / 1000 - data.checked >= plan.periodSeconds && plan.canPoll(c)) {
                OwnedTraffic.refresh(c, data.owner)
            }
        }
    }
    return if (snapshot.owner == verified) snapshot else OwnedSnapshot()
}

// Re-evaluate on resume, at a minute boundary for the age label and when a row first expires.
@Composable
internal fun ownedClock(nodes: List<OwnedNode>): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var now by remember(nodes) { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(lifecycle, nodes) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                now = System.currentTimeMillis() / 1000
                val next = nodes.filter { it.fresh(now) }.minOfOrNull {
                    minOf(it.expires, it.at + ((now - it.at) / 60 + 1) * 60)
                } ?: break
                delay((next * 1000 - System.currentTimeMillis()).coerceAtLeast(100))
            }
        }
    }
    return now
}

@Composable
internal fun OwnedPanel(data: OwnedSnapshot) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var configure by remember(data.owner) { mutableStateOf(false) }
    fun refresh() {
        if (!data.loading) scope.launch { OwnedTraffic.refresh(c, data.owner) }
    }
    if (data.nodes.isEmpty()) {
        Shortcut(
            Mark.SERVER, "自有节点",
            when {
                data.loading -> "正在读取流量采样"
                data.failed -> "未能读取采样，点按重试"
                else -> "从已绑定服务查询今日用量"
            },
            Tide, SoftSea, if (data.loading) "" else "查询",
        ) { refresh() }
        return
    }
    val now = ownedClock(data.nodes)
    val peak = data.nodes.filter { it.fresh(now) && !data.failed }.maxOfOrNull { it.total } ?: 0
    PanelBox(color = Navy, pad = 16) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Strong("自有节点", 20, Color.White)
                Small("今日用量  ·  北京时间", Cloud)
            }
            Tool(Mark.WIDGET, "配置自有节点桌面卡", Color.White, Color.White.copy(alpha = .10f)) {
                configure = true
            }
            if (data.loading) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = Foam, strokeWidth = 2.dp)
                }
            } else Tool(Mark.REFRESH, "刷新自有节点", Navy, Foam) { refresh() }
        }
        Spacer(Modifier.height(6.dp))
        if (data.failed) Small("查询失败，点右上角重试。", Color.White)
        data.nodes.forEachIndexed { index, node ->
            key(data.owner, node.id) {
                if (index > 0) HorizontalDivider(color = Cloud.copy(alpha = .17f))
                OwnedRow(node, now, data.failed, peak, if (index % 2 == 0) Foam else Lilac)
            }
        }
    }
    if (configure) OwnedEditor(data, target = 0, manage = true) { configure = false }
}

@Composable
private fun OwnedRow(node: OwnedNode, now: Long, failed: Boolean, peak: Long, accent: Color) {
    val fresh = node.fresh(now) && !failed
    val tint = if (fresh) accent else Cloud
    var expanded by remember { mutableStateOf(false) }
    val title = if (fresh) volume(node.total) else "待更新"
    val toggle = if (expanded) "收起详情" else "展开详情"
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = toggle) { expanded = !expanded }.padding(vertical = 13.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Badge(Mark.SERVER, tint, tint.copy(alpha = .13f), 38.dp)
            Column(Modifier.weight(1f)) {
                Strong(node.label, 16, Color.White, lines = 2)
                Small(if (fresh) node.age(now) + "采样" else "上次 " + node.sampled, Cloud)
            }
            Strong(title, if (fresh) 22 else 15, tint)
            Glyph(Mark.DOWN, Cloud, 16.dp, toggle, Modifier.rotate(if (expanded) 180f else 0f))
        }
        if (fresh) {
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth().height(5.dp).background(Cloud.copy(alpha = .15f), CircleShape)) {
                if (peak > 0) {
                    val ratio = (node.total.toDouble() / peak).toFloat()
                    Box(Modifier.fillMaxWidth(ratio).fillMaxHeight().background(tint, CircleShape))
                }
            }
            Spacer(Modifier.height(7.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Small("↑  上行  " + volume(node.upload), Foam, Modifier.weight(1f))
                Small("↓  下行  " + volume(node.download), Lilac)
            }
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            Column(
                Modifier.fillMaxWidth().background(Color.White.copy(alpha = .07f), RoundedCornerShape(14.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Small("采样时间  " + node.sampled, Color.White)
                if (fresh) {
                    Small("本月上行  " + volume(node.monthUpload) + "    下行  " + volume(node.monthDownload), Color.White)
                    fun rate(value: Long?) = value?.let { volume(it) + "/s" } ?: "未提供"
                    Small("接收  " + rate(node.rx) + "    发送  " + rate(node.tx), Color.White)
                    Small("今日活跃账号  " + (node.users?.toString() ?: "未提供"), Color.White)
                } else Small("跨日或超过 5 分钟的读数不会计入今天。请刷新获取新采样。", Cloud, lines = 3)
            }
        }
    }
}
