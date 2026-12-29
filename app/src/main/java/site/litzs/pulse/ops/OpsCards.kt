@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package site.litzs.pulse.ops

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import site.litzs.pulse.ui.*

internal fun OpsHealthContext.sampleLabel(): String {
    if (!hasLatest) return if (cached) "本机缓存 · 采样未记录" else "采样未记录"
    val source = when {
        cached -> "本机缓存"
        !realtime -> "上次记录"
        else -> "实时"
    }
    return "$source · $sampleText"
}

@Composable
internal fun OpsSummaryCard(health: OpsGlobalHealth, context: OpsHealthContext) {
    val title = when {
        health.stale -> health.label
        health.issueCount > 0 -> "${health.issueCount} 台需关注 · 共 ${health.totalCount} 台"
        health.level == "ok" -> "${health.totalCount} 台已上报"
        else -> health.label
    }
    // Host-specific reasons belong on the cards below. Keep fleet-only faults visible here.
    val onCards = health.hostHealth.values.flatMap { host ->
        host.reasons.map { opsHostLabel(host.hostId) + " · " + it }
    }.toSet()
    val fleet = health.reasons.filterNot { it in onCards }
    PanelBox(pad = 14, color = Navy, modifier = Modifier.testTag("ops-summary-card")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Dot(when {
                health.level != "ok" -> Apricot
                health.realtime -> Foam
                else -> Cloud
            }, 9)
            Strong(title, 19, Color.White, lines = 3)
        }
        Text(context.sampleLabel(), color = Cloud, fontSize = 14.sp, lineHeight = 21.sp)
        if (fleet.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(fleet.joinToString(" · "), color = Apricot, fontSize = 14.sp, lineHeight = 21.sp)
        }
    }
}

@Composable
internal fun OpsHostGrid(hosts: List<OpsHost>, health: OpsGlobalHealth, select: (String) -> Unit) {
    // The protocol supplies a bounded fleet. Stable sorting preserves the usual host order
    // within each severity, including when there are no current readings.
    val ordered = hosts.sortedBy { host ->
        val status = health.hostHealth.getValue(host.id)
        when {
            !host.reachable -> 0
            status.level == "issue" || (status.stale && status.reasons.size > 1) -> 1
            else -> 2
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val minWidth = with(density) { 128.sp.toDp().coerceAtLeast(128.dp) + 24.dp }
        val gap = 10.dp
        val columns = if (maxWidth >= minWidth * 2 + gap && density.fontScale < 1.2f) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            ordered.chunked(columns).forEach { row ->
                val paired = row.size == 2
                val height = if (paired) Modifier.height(IntrinsicSize.Min) else Modifier
                Row(Modifier.fillMaxWidth().then(height), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { host ->
                        val tile = Modifier.weight(1f).then(if (paired) Modifier.fillMaxHeight() else Modifier)
                        OpsHostCard(host, health.hostHealth.getValue(host.id), tile, paired = paired) {
                            select(host.id)
                        }
                    }
                    if (row.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun OpsHostCard(
    host: OpsHost,
    health: OpsHostHealth,
    modifier: Modifier = Modifier,
    paired: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val problem = health.level == "issue" || health.level == "unreachable"
    val total = host.total
    val free = host.free
    val used = if (total != null && total > 0 && free != null && free in 0L..total)
        (total - free).toDouble() / total else null
    val onlyReachability = health.level == "ok" && used == null && host.load == null &&
        host.mem == null && host.services.isEmpty() && host.checks == null && host.verified == null
    val state = if (onlyReachability) "可达" else health.label
    val status = if (health.realtime || health.stale) state else "上次$state"
    val tint = when {
        problem || health.stale -> Copper
        !health.realtime || onlyReachability -> Quiet
        else -> Tide
    }
    PanelBox(
        modifier = modifier.testTag("ops-host-" + host.id),
        color = if (problem) Color(0xfffff1e7) else Panel,
        pad = 12, click = onClick,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong(opsHostLabel(host.id), 17, modifier = Modifier.weight(1f).padding(end = 6.dp), lines = Int.MAX_VALUE)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Dot(tint, 6)
                Text(status, fontSize = 14.sp, lineHeight = 23.sp, color = tint, fontWeight = FontWeight.SemiBold)
            }
        }
        // The stale marker is already the card status. A prior fault remains visible next to it.
        val reasons = if (health.stale) health.reasons.dropLast(1) else health.reasons
        if (reasons.isNotEmpty()) {
            val others = if (reasons.size > 1) " 等 ${reasons.size} 项" else ""
            Text(reasons.first() + others, color = Copper, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Spacer(Modifier.height(6.dp))
        val metrics = if (host.id == "nas") {
            listOf("归档校验 " + opsCount(host.verified), "空书库 " + opsCount(host.emptyBooks))
        } else {
            val services = if (host.services.isEmpty()) opsServicesLabel(host) else {
                val running = host.services.values.count { it == "up" }
                "服务 $running/${host.services.size} 运行"
            }
            listOf(opsLoadLabel(host), services)
        }
        if (paired) {
            // FlowRow can report one intrinsic line, then wrap at the actual tile width.
            // Count both metric lines before equalizing heights. Keep the disk rows aligned.
            Spacer(Modifier.weight(1f))
            metrics.forEach { Text(it, color = Print, fontSize = 14.sp, lineHeight = 21.sp) }
        } else {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                metrics.forEach { Text(it, color = Print, fontSize = 14.sp, lineHeight = 21.sp) }
            }
        }
        val disk = when {
            used == null -> "容量 未记录"
            host.id == "nas" -> "可用 " + opsBytes(free)
            else -> "磁盘已用 " + opsPercent(used * 100.0)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(disk, Modifier.weight(1f), color = Print, fontSize = 14.sp, lineHeight = 21.sp)
            if (onClick != null) Glyph(Mark.NEXT, Quiet, 14.dp)
        }
        if (used != null && host.id != "nas") {
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(4.dp).testTag("ops-disk-bar-" + host.id).background(Line, CircleShape)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(used.toFloat()).background(tint, CircleShape))
            }
        }
    }
}

// Let a long value take its own full line instead of splitting the label into a narrow column.
@Composable
internal fun OpsLine(label: String, value: String) {
    FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.padding(end = 12.dp), color = Quiet, fontSize = 14.sp, lineHeight = 21.sp)
        Text(value, color = Print, fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun OpsBackupSummary(report: OpsReport, context: OpsHealthContext, onOpen: (() -> Unit)? = null) {
    val rows = report.backups
    val (failed, pending, empty) = opsBackupCounts(rows)
    val overdue = context.openEvents.filter { it.code == "backup_late" }
    val overdueGroups = overdue.filter { it.group != null }.distinctBy { it.host to it.group }.size
    PanelBox(
        modifier = if (onOpen != null) Modifier.testTag("ops-open-backups") else Modifier,
        pad = 14, click = onOpen,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong("备份与留存", 18, modifier = Modifier.weight(1f), lines = 2)
            if (onOpen != null) Glyph(Mark.NEXT, Quiet, 17.dp)
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Tag(if (rows.isEmpty()) "暂无备份记录" else "${rows.size} 项备份", Print, Paper)
            if (failed > 0) Tag("归档失败 $failed", Copper, SoftOrange)
            opsBackupWarnings(report, context.openEvents).forEach { Tag(it, Copper, SoftOrange) }
            if (overdue.any { it.host == "fleet" && it.group == null }) Tag("备份检查逾期", Copper, SoftOrange)
            if (overdueGroups > 0) Tag("逾期 $overdueGroups 组", Copper, SoftOrange)
            if (pending > 0) Tag("待传 $pending", Copper, SoftOrange)
            if (empty > 0) Tag("尚无归档 $empty", Quiet, Paper)
            if (!context.realtime) Tag(if (context.stale) "巡检过期" else "上次记录", Quiet, Paper)
        }
        if (onOpen == null) {
            val nas = report.hosts.firstOrNull { it.id == "nas" }
            OpsLine("飞牛 NAS", opsNasLabel(nas))
        }
        if (onOpen == null || report.backupAt != null) OpsLine("最近备份检查", opsBackupTime(report.backupAt, report.checked))
        if (onOpen == null || report.drillAt != null) OpsLine("最近恢复演练", opsBackupTime(report.drillAt, report.checked))
        if (onOpen == null) OpsLine("数据库演练", opsBackupTime(report.pgDrillAt, report.checked))
    }
}

@Composable
internal fun OpsBackupCard(backup: OpsBackup, byBusiness: Boolean, context: OpsHealthContext, source: OpsHost?) {
    val notes = opsBackupNotes(backup, source, context)
    val problem = backup.failed || backup.pending > 0
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-backup-${backup.host}-${backup.group}-${backup.mode}")) {
        val title = if (byBusiness) opsHostLabel(backup.host) else opsBackupGroupLabel(backup.group)
        val mode = opsBackupModeLabel(backup.mode)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Strong(if (title == mode) title else "$title · $mode", 17, modifier = Modifier.padding(end = 8.dp), lines = 3)
            Tag(opsBackupUpperLabel(backup), if (problem) Copper else Quiet, if (problem) SoftOrange else Paper)
        }
        if (notes.isNotEmpty()) {
            Text(notes.joinToString(" · "), color = Copper, fontSize = 14.sp, lineHeight = 21.sp)
        }
        val metadata = buildList {
            if (problem || backup.empty || backup.versions == 0) add(opsCount(backup.versions) + " 个版本")
            if (backup.failed && backup.pending > 0) add("待传 " + opsCount(backup.pending))
            if (backup.empty && problem) add(if (backup.mode == "book") "尚无归档" else "暂无新增")
            add(opsRetentionLabel(backup))
        }
        Text(metadata.joinToString(" · "), color = Quiet, fontSize = 14.sp, lineHeight = 21.sp)
        HorizontalDivider(Modifier.padding(top = 9.dp), color = Line)
        opsBackupTimeline(backup, context.checked).forEach { (name, value) -> OpsLine(name, value) }
    }
}

@Composable
internal fun OpsEventLink(active: List<OpsEvent>, onOpen: () -> Unit) {
    PanelBox(Modifier.testTag("ops-open-events"), pad = 14, click = onOpen) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val tint = if (active.isEmpty()) Quiet else Copper
            Glyph(if (active.isEmpty()) Mark.CLOCK else Mark.ALERT, tint, 19.dp)
            Column(Modifier.weight(1f)) {
                if (active.isEmpty()) Strong("无活动事件", 15, Quiet, lines = 2)
                else {
                    Strong("${active.size} 条活动事件", 16, tint, lines = 2)
                    Text(opsEventTitle(active.first()), color = Print, fontSize = 14.sp, lineHeight = 21.sp)
                }
            }
            Glyph(Mark.NEXT, Quiet, 17.dp)
        }
    }
}

@Composable
internal fun OpsEventCard(event: OpsEvent, now: Long) {
    val open = event.phase == "open"
    val tint = if (open) Copper else Tide
    PanelBox(pad = 14, modifier = Modifier.testTag("ops-event-${event.seq}")) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tag(opsEventPhaseLabel(event.phase), tint, if (open) SoftOrange else SoftSea)
            Strong(opsEventDuration(event, now), 15, tint, Modifier.padding(top = 3.dp), lines = 2)
        }
        Spacer(Modifier.height(6.dp))
        Strong(opsEventTitle(event), 17, lines = 4)
        OpsLine("开始", opsTime(event.since))
        OpsLine(if (open) "记录" else "恢复", opsTime(event.at))
    }
}
