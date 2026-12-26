package site.litzs.pulse.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import site.litzs.pulse.data.*

@Composable
internal fun GatewayTabs(
    status: GatewaySource, delivery: GatewaySource, connect: () -> Unit, missing: GatewayIssue, timing: GatewayTiming,
) {
    var details by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(Paper)) {
        Row(Modifier.padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!details, { details = false }, { Text("网关与容器") })
            FilterChip(details, { details = true }, { Text("业务线路") })
        }
        if (!details) GatewayPage(status, connect, missing, timing)
        else DeliveryPage(delivery, connect, timing::clear)
    }
}

@Composable
private fun DeliveryPage(source: GatewaySource, connect: () -> Unit, onRevoked: () -> Unit) {
    var request by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<GatewayResult?>(null) }
    LaunchedEffect(request) {
        val reply = source.read()
        ensureActive()
        if (reply == GatewayIssue.UNVERIFIED) onRevoked()
        result = reply
    }
    Box(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
        Heading("飞牛网关", "业务线路 · 按需读取") {
            if (result != null) Tool(Mark.REFRESH, "刷新业务线路", Color.White, Navy) {
                result = null
                request++
            }
        }
    }
    when (val value = result) {
        is GatewayDelivery -> DeliveryReport(value)
        GatewayIssue.UNVERIFIED -> GatewayError(GatewayIssue.UNVERIFIED, connect)
        else -> Box(Modifier.padding(screenPadding)) {
            Notice(when (value) {
                null -> "正在核对业务线路…"
                DeliveryIssue.EMPTY -> "尚无业务线路数据。网关和容器仍可单独查看。"
                DeliveryIssue.OLDER -> "已拒绝迟到或回退的清单，请刷新。"
                DeliveryIssue.UNREADABLE -> "业务快照暂不可读，请稍后刷新。"
                GatewayIssue.UNSUPPORTED -> "旧网关尚未提供业务线路。可返回网关与容器。"
                GatewayIssue.OFFLINE -> "暂时无法连接，恢复后请刷新。断网不会改变线路授权。"
                else -> "本次快照无法核实，请检查服务版本后刷新。"
            }, value != null && value != DeliveryIssue.EMPTY)
        }
    }
}

private val businesses = mapOf("music" to "音乐", "covers" to "封面", "books" to "书房下载", "files" to "书库副本")
private val reasons = mapOf("initial" to "首次选择", "policy" to "策略调整", "failover" to "故障切换",
    "unavailable" to "线路不可用", "recovered" to "故障恢复")

@Composable
private fun DeliveryReport(snapshot: GatewayDelivery) {
    // Expire in place, even if the wall clock is moved back. No background polling.
    val received = remember(snapshot) { System.currentTimeMillis() to SystemClock.elapsedRealtime() }
    var tick by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(snapshot) {
        while (true) {
            tick = SystemClock.elapsedRealtime()
            delay(1000L)
        }
    }
    val now = maxOf(System.currentTimeMillis(), received.first + tick - received.second) / 1000L
    val parts = LocalParts.current
    fun proof(kind: Transfer): String {
        val part = if (kind == Transfer.BOOK) Part.READER else Part.MUSIC
        if (part !in parts) return "模块已停用"
        return deliveryEvidence.actual(kind, tick) ?: "未知（近 90 秒无本次证据）"
    }
    LazyColumn(Modifier.fillMaxSize().testTag("delivery-report"), contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Notice("最近交付涵盖所有设备。本机只认成功请求的线路标记。测速流量与业务交付分列，均非账单。") }
        for ((name, title) in businesses) {
            val row = snapshot.services.find { it.service == name }
            item(name) {
                PanelBox {
                    Strong(title, 19)
                    Spacer(Modifier.height(5.dp))
                    when (name) {
                        "music" -> {
                            Small("当前歌曲 · " + proof(Transfer.AUDIO), lines = 4)
                            Small("本机最近离线保存 · " + proof(Transfer.SAVE), lines = 4)
                        }
                        "covers" -> Small("本次播放封面 · " + proof(Transfer.COVER), lines = 4)
                        "books" -> Small("本次校验通过的末块 · " + proof(Transfer.BOOK), lines = 4)
                        else -> Small("本机未观测副本传输")
                    }
                    if (row == null) Small("网关未单独上报该业务") else Summary(row, now)
                }
            }
            if (row == null) continue
            for (path in row.routes + listOfNotNull(row.fallback)) {
                item(name + "/" + path.id) {
                    PanelBox {
                        Strong(title + " · " + path.id, lines = 3)
                        Small(path.description(now), lines = 5)
                        if (path.online != null) {
                            val latency = path.rtt?.takeIf { it > 0 }?.let { "$it ms" } ?: "未测"
                            val speed = path.kbps?.takeIf { it > 0 }?.let { "$it kbps" } ?: "未测"
                            Small("最近测速 · $latency · 吞吐 $speed", lines = 4)
                        }
                        Small("读取 ${path.reads} 次 · 读取量 ${path.bytes} B", lines = 4)
                        Small("业务交付 ${path.delivered} B · ${path.streams} 路在传" +
                            if (path.busy) " · 占用" else "", lines = 4)
                        if (path.state.isNotEmpty() && !path.available(now)) {
                            val others = row.candidates(now).filter { it != path.id }
                            Small(if (others.isEmpty()) "此业务暂无可确认的替代线路"
                                else "可替代 · " + others.joinToString("、"), lines = Int.MAX_VALUE)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Summary(row: DeliveryService, now: Long) {
    Spacer(Modifier.height(6.dp))
    val status = when {
        row.stale(now) -> "观测过期或时钟异常 · 仅历史"
        row.revision == 0L -> "未配置授权清单 · 仅历史"
        row.expires <= now -> "清单已过期 · 仅历史"
        else -> "清单 ${row.revision} · " + remaining(row.expires, now)
    }
    Small(status + " · 观测于 " + minuteTime(row.observed), lines = 5)
    Strong("下次传输推荐 · " + (row.recommendation(now) ?: "暂无"), 15, lines = 3)
    val candidates = row.candidates(now)
    Small(if (candidates.isEmpty()) "无可确认的候选线路" else "候选 · " + candidates.joinToString("、"),
        lines = Int.MAX_VALUE)
    Small(if (row.last.isEmpty()) "最近实际交付 · 未观测"
        else "最近实际交付 · ${row.last} · " + minuteTime(row.lastAt), lines = 4)
    Small(if (row.switched == 0L) "未记录实际切换"
        else "${row.from.ifEmpty { "起始" }} → ${row.to} · ${reasons[row.reason]} · " + minuteTime(row.switched),
        lines = 6)
    Small("统计起点 · " + minuteTime(row.startedMs / 1000), lines = 3)
}

private fun remaining(at: Long, now: Long) = when {
    at == 0L -> "到期日未知"
    at <= now -> "已到期"
    else -> "剩余 " + ((at - now + 86399) / 86400) + " 天"
}

private fun DeliveryRoute.description(now: Long): String {
    if (id == "fallback") return "旧音乐入口 · 仅观测"
    val label = when {
        state == "revoked" -> "授权已撤销"
        expired(now) -> "已失效"
        state == "testing" -> "新线路测试中"
        state == "draining" -> "停止接单"
        state == "active" -> "已启用"
        else -> "历史观测"
    }
    val connection = if (online == true) "在线" else "暂时离线"
    return "$label · $connection · " + remaining(expires, now)
}
