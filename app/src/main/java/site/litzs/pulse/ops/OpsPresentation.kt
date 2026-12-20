package site.litzs.pulse.ops

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure display vocabulary for the wire contract; unknown values are never turned into zero. */
internal fun opsStateLabel(state: String): String = when (state) {
    "ok" -> "巡检正常"
    "issue" -> "有待处理问题"
    "stale" -> "数据中断"
    "waiting" -> "等待上报"
    "unconfigured" -> "尚未配置"
    "disabled" -> "巡检已关闭"
    else -> "状态未记录"
}

internal fun opsObservedState(view: OpsView, elapsedSeconds: Long = 0): String {
    if (!view.prefs.enabled) return "disabled"
    val summary = view.summary ?: return "waiting"
    val latest = summary.latest ?: return summary.state
    if (latest.checked > 0 && summary.now > 0 &&
        summary.now + elapsedSeconds.coerceAtLeast(0) - latest.checked > 5400) return "stale"
    return summary.state
}

internal fun opsHostLabel(id: String): String = when (id) {
    "ca" -> "CA"
    "gz" -> "广州"
    "seoul" -> "首尔"
    "tw" -> "台湾"
    "west" -> "美西"
    "nas" -> "飞牛 NAS"
    "fleet" -> "全部设备"
    else -> id
}

internal fun opsHostState(host: OpsHost): String = when {
    !host.reachable -> "不可达"
    host.issues.isNotEmpty() -> "需关注"
    else -> "正常"
}

internal fun opsIssueLabel(code: String): String = when (code) {
    "offline" -> "无法连接"
    "service" -> "服务异常"
    "disk" -> "磁盘空间"
    "memory" -> "内存不足"
    "load" -> "负载偏高"
    "log" -> "日志异常"
    "backup_failed" -> "备份失败"
    "backup_late" -> "备份逾期"
    "nas" -> "NAS 状态"
    "duplicate" -> "重复服务"
    "clock" -> "时钟异常"
    "defender" -> "防护异常"
    "container" -> "容器异常"
    "maintenance" -> "维护异常"
    "stale" -> "数据中断"
    else -> "其他问题"
}

internal fun opsServiceLabel(id: String): String = when (id) {
    "web" -> "Web"
    "studio" -> "创作室"
    "api" -> "API"
    "monitor" -> "监控"
    "identity" -> "身份"
    "relay" -> "中继"
    "music" -> "音乐"
    "books" -> "书库"
    "reader" -> "阅读"
    "feeds" -> "订阅"
    "database" -> "数据库"
    "sync" -> "同步"
    "notify" -> "通知"
    "auth" -> "授权"
    "meter" -> "计量"
    "backup" -> "备份"
    "containers" -> "容器"
    "journal" -> "日志"
    "scheduler" -> "调度"
    "legacy" -> "旧服务"
    "other" -> "其他"
    else -> id
}

internal fun opsServiceStateLabel(state: String): String = when (state) {
    "up" -> "运行中"
    "down" -> "未运行"
    "unknown" -> "未知"
    "unexpected" -> "异常"
    else -> "未记录"
}

internal fun opsBackupGroupLabel(group: String): String = when (group) {
    "site" -> "站点"
    "release" -> "发布"
    "app" -> "应用"
    "conf" -> "配置"
    "packages" -> "软件包"
    "identity" -> "身份"
    "rustdb" -> "RustDB"
    "capy" -> "Capy"
    "library" -> "书库"
    "rss" -> "RSS"
    "apps" -> "应用数据"
    "feeds" -> "订阅源"
    "account" -> "账号"
    "usage" -> "用量"
    else -> group
}

internal fun opsBackupModeLabel(mode: String): String = when (mode) {
    "daily" -> "每日"
    "rights" -> "权益"
    "book" -> "书库"
    "change" -> "按变化"
    "release" -> "发布"
    "manual" -> "手动"
    else -> mode
}

internal fun opsEventPhaseLabel(phase: String): String =
    if (phase == "open") "持续" else if (phase == "recovered") "已恢复" else phase

internal fun opsEventTitle(event: OpsEvent): String =
    opsIssueLabel(event.code) + " · " + opsHostLabel(event.host) +
        event.service?.takeIf { it.isNotBlank() }?.let { " " + opsServiceLabel(it) }.orEmpty() +
        event.group?.takeIf { it.isNotBlank() }?.let { " " + opsBackupGroupLabel(it) }.orEmpty()

internal fun opsBytes(value: Long?): String {
    val bytes = value?.takeIf { it >= 0L } ?: return "未记录"
    if (bytes < 1024L) return "$bytes B"
    var size = bytes.toDouble()
    val units = arrayOf("KiB", "MiB", "GiB", "TiB", "PiB")
    var unit = -1
    while (size >= 1024.0 && unit < units.lastIndex) {
        size /= 1024.0
        unit++
    }
    return String.format(Locale.ROOT, "%.1f %s", size, units[unit])
}

internal fun opsMiB(value: Double?): String =
    value?.takeIf { it >= 0.0 && it.isFinite() }
        ?.let { String.format(Locale.ROOT, "%.1f MiB", it) } ?: "未记录"

internal fun opsCount(value: Int?): String = value?.takeIf { it >= 0 }?.toString() ?: "未记录"

internal fun opsPercent(value: Double?): String =
    value?.takeIf { it >= 0.0 && it.isFinite() }
        ?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "未记录"

internal fun opsNumber(value: Double?): String =
    value?.takeIf { it >= 0.0 && it.isFinite() }
        ?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "未记录"

/** ca reports CPU percent; every other host reports a five-minute per-core load factor. */
internal fun opsLoadLabel(host: OpsHost): String = when {
    host.id == "ca" -> "CPU " + (host.load?.takeIf { it >= 0.0 }
        ?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "未记录")
    else -> "负载 " + (host.load?.takeIf { it >= 0.0 }
        ?.let { String.format(Locale.ROOT, "%.2f×/核", it) } ?: "未记录")
}

internal fun opsCapacityLabel(host: OpsHost): String {
    val total = host.total
    val free = host.free
    if (total == null || free == null || total <= 0L || free < 0L) return "容量 未记录"
    val used = (total - free).coerceAtLeast(0L)
    val pct = used.toDouble() * 100.0 / total
    return "容量 " + opsBytes(total) + " · 可用 " + opsBytes(free) + " · 已用 " +
        String.format(Locale.ROOT, "%.1f%%", pct)
}

internal fun opsNasLabel(host: OpsHost?): String =
    if (host == null) "容量 未记录" else opsCapacityLabel(host)

internal fun opsServicesLabel(host: OpsHost): String {
    if (host.services.isEmpty()) return "服务 未记录"
    val up = host.services.values.count { it == "up" }
    val bad = host.services.values.count { it == "down" || it == "unexpected" }
    val unknown = host.services.size - up - bad
    return "服务 $up / ${host.services.size} 运行" +
        (if (bad > 0) " · $bad 异常" else "") +
        (if (unknown > 0) " · $unknown 未知" else "")
}

internal fun opsTime(seconds: Long?, zone: ZoneId = ZoneId.systemDefault()): String {
    val value = seconds?.takeIf { it > 0L } ?: return "未记录"
    return runCatching {
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(zone).format(Instant.ofEpochSecond(value))
    }.getOrDefault("未记录")
}

internal fun opsAge(seconds: Long?, now: Long): String {
    val value = seconds?.takeIf { it > 0L } ?: return "未记录"
    val delta = (now - value).coerceAtLeast(0L)
    return when {
        delta < 90 -> "刚刚"
        delta < 3600 -> "${delta / 60} 分钟前"
        delta < 86400 -> "${delta / 3600} 小时前"
        else -> "${delta / 86400} 天前"
    }
}

internal fun opsBackupUpperLabel(backup: OpsBackup): String {
    if (backup.failed) return "失败"
    if (backup.pending > 0) return "待传 ${backup.pending}"
    if (backup.empty && backup.mode == "book") return "尚无归档"
    if (backup.empty) return "暂无新增"
    return "正常"
}

internal fun opsBackupTimeline(backup: OpsBackup, zone: ZoneId = ZoneId.systemDefault()): List<Pair<String, String>> =
    listOf(
        "采集" to opsTime(backup.collectedAt, zone),
        "上传" to opsTime(backup.uploadedAt, zone),
        "存在核对" to opsTime(backup.presentAt, zone),
        "完整解密" to opsTime(backup.verifiedAt, zone),
        "实际演练" to opsTime(backup.drillAt, zone),
    )

internal fun opsRetentionLabel(backup: OpsBackup): String {
    val parts = buildList {
        backup.days?.let { add("$it 天") }
        backup.months?.let { add("$it 月") }
        backup.keep?.let { add("保留 $it 版") }
    }
    return if (parts.isEmpty()) "留存 未记录" else "留存 " + parts.joinToString(" · ")
}

internal fun opsBackupCounts(backups: List<OpsBackup>): Triple<Int, Int, Int> {
    val failed = backups.count { it.failed }
    val pending = backups.sumOf { it.pending.coerceAtLeast(0) }
    val emptyBooks = backups.count { it.empty && it.mode == "book" }
    return Triple(failed, pending, emptyBooks)
}

internal fun opsActiveEvents(events: List<OpsEvent>): List<OpsEvent> =
    events.filter { it.phase == "open" }.sortedByDescending { it.at }

internal fun opsRecoveredEvents(events: List<OpsEvent>): List<OpsEvent> =
    events.filter { it.phase == "recovered" }.sortedByDescending { it.at }

/** Match only a confirmed stable device id; names are never used to guess a binding. */
internal fun opsHostForDevice(node: String, view: OpsView): OpsHost? {
    if (!view.prefs.enabled) return null
    return view.summary?.latest?.hosts?.firstOrNull { it.id == node }
}

internal fun opsEnabledLatest(view: OpsView): OpsReport? =
    if (view.prefs.enabled) view.summary?.latest else null

internal fun opsNasHost(view: OpsView): OpsHost? {
    if (!view.prefs.enabled) return null
    return view.summary?.latest?.hosts?.firstOrNull { it.id == "nas" }
}

internal fun opsMinuteText(minute: Int): String =
    if (minute !in 0..1439) "关闭" else String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

internal fun opsQuietLabel(start: Int, end: Int): String =
    if (start !in 0..1439 || end !in 0..1439) "未启用" else opsMinuteText(start) + "–" + opsMinuteText(end)

internal fun opsValidMinute(text: String): Int? {
    val value = text.trim()
    val match = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(value) ?: return null
    val hour = match.groupValues[1].toIntOrNull() ?: return null
    val minute = match.groupValues[2].toIntOrNull() ?: return null
    if (!(hour in 0..23 && minute in 0..59)) return null
    return hour * 60 + minute
}

internal fun opsWidgetClickAction(enabled: Boolean): String =
    if (enabled) "site.litzs.pulse.OPEN_OPS" else "site.litzs.pulse.OPEN_SETTINGS"

internal fun opsWidgetHeadline(view: OpsView): String {
    if (!view.prefs.enabled) return "巡检已关闭"
    val summary = view.summary ?: return "等待首次巡检"
    val latest = summary.latest ?: return opsStateLabel(summary.state)
    val hosts = latest.hosts
    val problems = hosts.count { !it.reachable || it.issues.isNotEmpty() }
    val badBackups = latest.backups.count { it.failed || it.pending > 0 }
    return when {
        problems > 0 || badBackups > 0 -> "$problems 台主机需关注"
        else -> "${hosts.size} 台主机巡检正常"
    }
}

internal fun opsWidgetDetail(view: OpsView): String {
    if (!view.prefs.enabled) return "在设备中开启巡检与通知"
    val summary = view.summary
    val latest = summary?.latest
    if (summary == null || latest == null) {
        return view.message?.takeIf { it.isNotBlank() } ?: "尚无巡检报告"
    }
    val (failed, pending, emptyBooks) = opsBackupCounts(latest.backups)
    val events = opsActiveEvents(summary.events).size
    return listOf(
        latest.hosts.firstOrNull { it.id == "nas" }?.let(::opsCapacityLabel) ?: "NAS 容量 未记录",
        "活动事件 $events",
        "备份失败 $failed · 待传 $pending",
        if (emptyBooks > 0) "空书库 $emptyBooks 项无归档" else "",
        "更新 " + opsTime(latest.checked),
    ).filter { it.isNotBlank() }.joinToString("  ·  ")
}
