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
    "ca" -> "加州"
    "gz" -> "广州"
    "seoul" -> "首尔"
    "tw" -> "台湾"
    "west" -> "美西"
    "nas" -> "飞牛 NAS"
    "fleet" -> "全部设备"
    else -> id
}

internal fun opsHostState(host: OpsHost): String =
    opsHostHealth(host, OpsHealthContext(
        enabled = true, hasLatest = true, checked = 1L, now = 1L,
        realtime = true, stale = false, cached = false, observedState = "ok",
        openEvents = emptyList(), sampleText = "采样 未记录",
    )).label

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

internal fun opsAvailable(host: OpsHost): String {
    if (!host.reachable || host.services.isEmpty()) return "未知"
    return host.services.filterValues { it == "up" }.keys.sorted()
        .joinToString("、", transform = ::opsServiceLabel).ifEmpty { "无已确认业务" }
}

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

internal fun opsEventDuration(event: OpsEvent, now: Long): String {
    val end = if (event.phase == "open") now else event.at
    if (event.since <= 0L || end < event.since) return "未记录"
    val minutes = (end - event.since) / 60
    return when {
        minutes == 0L -> "不足 1 分钟"
        minutes < 60 -> "$minutes 分钟"
        minutes < 1440 -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
        else -> "${minutes / 1440} 天 ${minutes / 60 % 24} 小时"
    }
}

internal fun opsBackupUpperLabel(backup: OpsBackup): String {
    if (backup.failed) return "失败"
    if (backup.pending > 0) return "待传 ${backup.pending}"
    if (backup.empty && backup.mode == "book") return "尚无归档"
    if (backup.empty) return "暂无新增"
    return if (backup.versions > 0) "${backup.versions} 个版本" else "未记录"
}

internal fun opsBackupWarnings(report: OpsReport, openEvents: List<OpsEvent>): List<String> = buildList {
    // v1 can report the same host issue in the sample and in the open event list.
    fun backupIssue(code: String) = code == "backup_failed" || code == "backup_late"
    val hostAlerts = openEvents.filter { it.group == null && it.service == null }
    val sources = OpsPolicy.HOSTS.count { id ->
        if (id == "nas") return@count false
        report.hosts.any { it.id == id && it.issues.any(::backupIssue) } ||
            hostAlerts.any { it.host == id && backupIssue(it.code) }
    }
    if (sources > 0) add("来源异常 $sources 台")
    val nasIssue = report.hosts.any { it.id == "nas" && it.issues.isNotEmpty() }
    if (nasIssue || hostAlerts.any { it.host == "nas" }) add("存储端需检查")
}

internal fun opsBackupNotes(backup: OpsBackup, source: OpsHost?, context: OpsHealthContext): List<String> = buildList {
    // v1 alerts identify a host and group, not an individual job or archive.
    val events = context.openEvents.filter { it.host == backup.host }
    if (events.any { it.group == backup.group && it.code == "backup_late" }) add("组内逾期")
    if (!backup.failed && events.any { it.group == backup.group && it.code == "backup_failed" }) add("组内失败")
    val offline = events.any { it.code == "offline" } ||
        (source != null && (!source.reachable || "offline" in source.issues))
    when {
        offline -> add("来源离线")
        source == null -> add("来源未记录")
    }
    when {
        context.stale -> add("巡检过期")
        context.cached -> add("缓存记录")
        !context.realtime -> add("上次记录")
        else -> Unit
    }
}

internal fun opsBackupTime(
    value: Long?,
    checked: Long?,
    collected: Long? = null,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (value == null || value <= 0L || checked == null || checked <= 0L) return "未记录"
    if (value > checked) return "晚于巡检"
    val time = opsTime(value, zone)
    return if (collected != null && value < collected && collected <= checked) "$time · 早于采集" else time
}

internal fun opsBackupTimeline(
    backup: OpsBackup,
    checked: Long?,
    zone: ZoneId = ZoneId.systemDefault(),
): List<Pair<String, String>> {
    fun at(value: Long?) = opsBackupTime(value, checked, backup.collectedAt, zone)
    return listOf(
        "采集" to at(backup.collectedAt),
        "上传" to at(backup.uploadedAt),
        "存在核对" to at(backup.presentAt),
        "完整解密" to at(backup.verifiedAt),
        "实际演练" to at(backup.drillAt),
    )
}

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

internal data class OpsHealthContext(
    val enabled: Boolean,
    val hasLatest: Boolean,
    val checked: Long?,
    val now: Long,
    val realtime: Boolean,
    val stale: Boolean,
    val cached: Boolean,
    val observedState: String,
    val openEvents: List<OpsEvent>,
    val sampleText: String,
)

internal data class OpsHostHealth(
    val hostId: String,
    val level: String,
    val label: String,
    val realtime: Boolean,
    val stale: Boolean,
    val reasons: List<String>,
    val sampledAt: Long?,
    val sampleText: String,
    val statusText: String,
)

internal data class OpsGlobalHealth(
    val level: String,
    val label: String,
    val realtime: Boolean,
    val stale: Boolean,
    val healthyCount: Int,
    val totalCount: Int,
    val issueCount: Int,
    val reasons: List<String>,
    val sampledAt: Long?,
    val sampleText: String,
    val statusText: String,
    val hostHealth: Map<String, OpsHostHealth>,
)

/** The NAS is a separate backup destination, outside the server count. */
internal fun OpsGlobalHealth.serverSummary(): String {
    if (stale) return "服务器状态待更新"
    val servers = hostHealth.values.filter { it.hostId != "nas" }
    if (servers.isEmpty()) return "服务器未记录"
    val count = servers.count { it.level == "ok" }
    return "服务器 $count / ${servers.size} 正常"
}

internal fun opsEventKey(event: OpsEvent): String =
    listOf(event.host, event.code, event.service.orEmpty(), event.group.orEmpty()).joinToString("|")

/**
 * Resolve each logical alert by increasing sequence. A recovered event only
 * closes an older open event; a recurrence with a newer sequence stays open
 * even if an older recovered row appears later in the supplied list.
 */
internal fun opsResolvedEvents(events: List<OpsEvent>): List<OpsEvent> {
    val latest = LinkedHashMap<String, OpsEvent>()
    events.forEach { event ->
        val key = opsEventKey(event)
        val prior = latest[key]
        if (prior == null || event.seq > prior.seq || (event.seq == prior.seq && event.at >= prior.at)) {
            latest[key] = event
        }
    }
    return latest.values.toList()
}

internal fun opsActiveEvents(events: List<OpsEvent>): List<OpsEvent> =
    opsResolvedEvents(events).filter { it.phase == "open" }.sortedByDescending { it.at }

internal fun opsRecoveredEvents(events: List<OpsEvent>): List<OpsEvent> =
    opsResolvedEvents(events).filter { it.phase == "recovered" }.sortedByDescending { it.at }

internal fun opsEventReasonLabel(event: OpsEvent): String =
    opsIssueLabel(event.code) +
        event.service?.takeIf { it.isNotBlank() }?.let { " · " + opsServiceLabel(it) }.orEmpty() +
        event.group?.takeIf { it.isNotBlank() }?.let { " · " + opsBackupGroupLabel(it) }.orEmpty()

private fun opsEventReasonKey(event: OpsEvent): String = when {
    event.code == "service" && !event.service.isNullOrBlank() -> "service:" + event.service
    event.group != null && event.group.isNotBlank() -> event.code + ":" + event.group
    event.service != null && event.service.isNotBlank() -> event.code + ":" + event.service
    else -> event.code
}

private fun opsHostReasons(host: OpsHost, context: OpsHealthContext): List<String> {
    val reasons = LinkedHashMap<String, String>()
    fun add(key: String, label: String) {
        if (!reasons.containsKey(key)) reasons[key] = label
    }
    if (!host.reachable) add("offline", "无法连接")
    host.issues.forEach { add(it, opsIssueLabel(it)) }
    host.services.entries.sortedBy { it.key }.forEach { (id, state) ->
        val label = opsServiceLabel(id)
        when (state) {
            "up" -> Unit
            "down" -> add("service:$id", "服务未运行 · $label")
            "unexpected" -> add("service:$id", "服务异常 · $label")
            "unknown" -> add("service:$id", "服务状态未知 · $label")
            else -> add("service:$id", "服务状态未记录 · $label")
        }
    }
    context.openEvents.filter { it.host == host.id }.forEach { event ->
        add(opsEventReasonKey(event), opsEventReasonLabel(event))
    }
    return reasons.values.toList()
}

internal fun opsHealthContext(
    view: OpsView,
    elapsedSeconds: Long = 0L,
    zone: ZoneId = ZoneId.systemDefault(),
): OpsHealthContext {
    val enabled = view.prefs.enabled
    val summary = view.summary
    val latest = if (enabled) summary?.latest else null
    val elapsed = elapsedSeconds.coerceAtLeast(0L)
    val observed = opsObservedState(view, elapsed)
    val now = if (summary != null && summary.now > 0L) summary.now + elapsed else 0L
    val checked = latest?.checked?.takeIf { it > 0L }
    val stale = latest != null && (
        observed == "stale" ||
            summary == null ||
            checked == null ||
            summary.now <= 0L ||
            now - checked > 5400L
        )
    val realtime = enabled && latest != null && !stale && !view.cached && view.message.isNullOrBlank()
    val sampleText = if (latest == null) "采样 未记录" else "采样 " + opsTime(checked, zone)
    val open = if (enabled) opsActiveEvents(summary?.events.orEmpty()) else emptyList()
    return OpsHealthContext(
        enabled = enabled, hasLatest = latest != null, checked = checked, now = now,
        realtime = realtime, stale = stale, cached = view.cached, observedState = observed,
        openEvents = open, sampleText = sampleText,
    )
}

internal fun opsHostHealth(host: OpsHost, context: OpsHealthContext): OpsHostHealth {
    if (!context.enabled) {
        return OpsHostHealth(
            host.id, "disabled", "巡检已关闭", false, false, emptyList(),
            context.checked, context.sampleText, "巡检已关闭 · " + context.sampleText,
        )
    }
    val reasons = opsHostReasons(host, context)
    val prefix = if (context.realtime) "实时" else "上次"
    if (!context.hasLatest) {
        return OpsHostHealth(
            host.id, "waiting", "等待上报", false, false, reasons,
            context.checked, context.sampleText, "等待上报 · " + context.sampleText,
        )
    }
    if (context.stale) {
        val label = if (context.checked == null) "采样未记录" else "数据过期"
        val extra = if (context.checked == null) "采样时间未记录" else "采样时间已过期"
        val all = if (reasons.any { it == extra }) reasons else reasons + extra
        return OpsHostHealth(
            host.id, "stale", label, context.realtime, true, all,
            context.checked, context.sampleText, "$prefix · $label · ${context.sampleText}",
        )
    }
    val level = when {
        !host.reachable -> "unreachable"
        reasons.isNotEmpty() -> "issue"
        else -> "ok"
    }
    val label = when (level) {
        "unreachable" -> "不可达"
        "issue" -> "需关注"
        else -> "正常"
    }
    return OpsHostHealth(
        host.id, level, label, context.realtime, false, reasons,
        context.checked, context.sampleText, "$prefix · $label · ${context.sampleText}",
    )
}

internal fun opsHostHealth(host: OpsHost): OpsHostHealth =
    opsHostHealth(host, OpsHealthContext(
        enabled = true, hasLatest = true, checked = 1L, now = 1L,
        realtime = true, stale = false, cached = false, observedState = "ok",
        openEvents = emptyList(), sampleText = "采样 未记录",
    ))

internal fun opsGlobalHealth(
    view: OpsView,
    elapsedSeconds: Long = 0L,
    zone: ZoneId = ZoneId.systemDefault(),
): OpsGlobalHealth = opsGlobalHealth(view, opsHealthContext(view, elapsedSeconds, zone))

internal fun opsGlobalHealth(view: OpsView, context: OpsHealthContext): OpsGlobalHealth {
    if (!context.enabled) {
        return OpsGlobalHealth(
            "disabled", "巡检已关闭", false, false, 0, 0, 0, emptyList(),
            context.checked, context.sampleText, "巡检已关闭 · " + context.sampleText, emptyMap(),
        )
    }
    val summary = view.summary
    val latest = summary?.latest
    if (latest == null) {
        val stale = context.observedState == "stale"
        val label = when {
            stale -> if (context.checked == null) "采样未记录" else "数据过期"
            context.observedState == "waiting" -> "等待上报"
            context.observedState == "unconfigured" -> "尚未配置"
            context.observedState == "issue" -> "需关注（未采样）"
            else -> "未记录采样"
        }
        val level = when {
            stale -> "stale"
            context.observedState == "issue" -> "issue"
            else -> "waiting"
        }
        val status = if (stale) "上次 · $label · ${context.sampleText}" else "$label · ${context.sampleText}"
        return OpsGlobalHealth(
            level, label, context.realtime, stale, 0, 0, 0, emptyList(),
            context.checked, context.sampleText, status, emptyMap(),
        )
    }
    val hosts = latest.hosts.distinctBy { it.id }
    val hostHealth = LinkedHashMap<String, OpsHostHealth>()
    hosts.forEach { hostHealth[it.id] = opsHostHealth(it, context) }
    val reasons = LinkedHashSet<String>()
    hostHealth.values.forEach { health ->
        health.reasons.forEach { reason -> reasons.add(opsHostLabel(health.hostId) + " · " + reason) }
    }
    context.openEvents.filter { it.host == "fleet" || it.host !in hostHealth.keys }.forEach { event ->
        reasons.add(opsHostLabel(event.host) + " · " + opsEventReasonLabel(event))
    }
    latest.issues.forEach { code ->
        val label = opsIssueLabel(code)
        if (reasons.none { it == label || it.endsWith(" · $label") }) reasons.add(label)
    }
    val summaryIssue = context.observedState == "issue"
    if (summaryIssue && reasons.isEmpty()) reasons.add("巡检状态为需关注")
    val total = hostHealth.size
    val healthy = hostHealth.values.count { it.level == "ok" }
    val issueHosts = hostHealth.values.count { it.level == "issue" || it.level == "unreachable" }
    val fleetIssue = context.openEvents.any { it.host == "fleet" || it.host !in hostHealth.keys } ||
        latest.issues.isNotEmpty() || summaryIssue
    val stale = context.stale
    val level = when {
        stale -> "stale"
        issueHosts > 0 || fleetIssue -> "issue"
        total == 0 -> "waiting"
        else -> "ok"
    }
    val label = when (level) {
        "stale" -> if (context.checked == null) "采样未记录" else "数据过期"
        "issue" -> "需关注"
        "waiting" -> "未记录主机"
        else -> "正常"
    }
    val effectiveHealthy = if (stale) 0 else healthy
    val effectiveIssue = if (stale) 0 else issueHosts
    val prefix = if (context.realtime) "实时" else "上次"
    return OpsGlobalHealth(
        level, label, context.realtime, stale,
        effectiveHealthy, total, effectiveIssue, reasons.toList(),
        context.checked, context.sampleText, "$prefix · $label · ${context.sampleText}",
        hostHealth,
    )
}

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
    val health = opsGlobalHealth(view)
    val badBackups = view.summary?.latest?.backups.orEmpty().count { it.failed || it.pending > 0 }
    return when {
        health.level == "stale" -> "巡检数据已过期"
        health.level == "waiting" -> if (view.summary?.state == "unconfigured") "巡检尚未配置" else "等待首次巡检"
        health.issueCount > 0 -> "${health.issueCount} 台主机需关注"
        health.level == "issue" -> "巡检需关注"
        badBackups > 0 -> "备份需关注"
        health.level == "ok" && health.realtime ->
            "${health.healthyCount} / ${health.totalCount} 台主机巡检正常"
        health.level == "ok" ->
            "${health.healthyCount} / ${health.totalCount} 台主机上次巡检正常"
        else -> health.label
    }
}

internal fun opsWidgetDetail(view: OpsView): String {
    if (!view.prefs.enabled) return "在设备中开启巡检与通知"
    val health = opsGlobalHealth(view)
    val summary = view.summary
    val latest = summary?.latest
    if (summary == null || latest == null) {
        val base = view.message?.takeIf { it.isNotBlank() } ?: "尚无巡检报告"
        return "$base · ${health.statusText}"
    }
    val (failed, pending, emptyBooks) = opsBackupCounts(latest.backups)
    val events = opsActiveEvents(summary.events).size
    return listOf(
        health.statusText,
        if (health.reasons.isNotEmpty()) "原因 " + health.reasons.joinToString(" · ") else "",
        health.serverSummary(),
        latest.hosts.firstOrNull { it.id == "nas" }?.let(::opsCapacityLabel) ?: "NAS 容量 未记录",
        "活动事件 $events",
        "备份失败 $failed · 待传 $pending",
        if (emptyBooks > 0) "空书库 $emptyBooks 项无归档" else "",
    ).filter { it.isNotBlank() }.joinToString("  ·  ")
}
