package site.litzs.pulse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import site.litzs.pulse.ops.OpsBackup
import site.litzs.pulse.ops.OpsDeskContent
import site.litzs.pulse.ops.OpsEvent
import site.litzs.pulse.ops.OpsHost
import site.litzs.pulse.ops.OpsPrefs
import site.litzs.pulse.ops.OpsReport
import site.litzs.pulse.ops.OpsSummary
import site.litzs.pulse.ops.OpsView

@Composable
internal fun OpsPreview542(backups: Boolean) {
    val sample = remember(backups) { opsPreviewData542(backups) }
    OpsDeskContent(view = sample, initialSection = if (backups) 2 else 0)
}

private fun opsPreviewData542(backups: Boolean): OpsView {
    val checked = 1_798_506_000L
    val gib = 1_073_741_824L
    val hosts = listOf(
        OpsHost(
            id = "ca", reachable = true, issues = if (backups) listOf("backup_late") else emptyList(),
            total = 120 * gib, free = 64 * gib, mem = 4096.0, avail = 2350.0, load = 23.0,
            checks = 7, services = mapOf("web" to "up", "sync" to "up"),
        ),
        OpsHost(
            id = "seoul", reachable = true, issues = if (backups) emptyList() else listOf("disk"),
            total = 80 * gib, free = (if (backups) 37 else 5) * gib,
            mem = 4096.0, avail = 1480.0, load = 0.38, checks = 9, containers = 6,
            services = mapOf("api" to "up", "web" to "up", "feeds" to "up"),
        ),
        OpsHost(
            id = "nas", reachable = true, issues = if (backups) listOf("backup_failed") else emptyList(),
            total = 8192 * gib, free = 3584 * gib, verified = 26, emptyBooks = 0,
        ),
    )
    val rows = listOf(
        OpsBackup(
            host = "ca", group = "app", mode = "daily",
            versions = 14, pending = 0, failed = false, empty = false, days = 14, months = 3,
            collectedAt = checked - 3600, uploadedAt = checked - 3360, presentAt = checked - 3240,
            verifiedAt = checked - 2760, drillAt = checked - 1800,
        ),
        OpsBackup(
            host = "ca", group = "site", mode = "daily", versions = 7,
            pending = if (backups) 2 else 0, failed = false, empty = false, days = 7,
            collectedAt = checked - 4200, uploadedAt = if (backups) null else checked - 3900,
        ),
        OpsBackup(
            host = "seoul", group = "conf", mode = "daily",
            versions = 10, pending = 0, failed = backups, empty = false, keep = 10,
            collectedAt = checked - 2700, uploadedAt = if (backups) null else checked - 2460,
        ),
    )
    val events = if (backups) listOf(
        OpsEvent(1L, "ca", "backup_late", "open", checked - 7200, checked),
        OpsEvent(2L, "nas", "backup_failed", "open", checked - 900, checked),
        OpsEvent(3L, "seoul", "backup_failed", "open", checked - 600, checked, group = "conf"),
    ) else listOf(
        OpsEvent(1L, "seoul", "disk", "open", checked - 5400, checked),
    )
    val report = OpsReport(
        checked = checked, scheduled = true, hosts = hosts, backups = rows, issues = emptyList(),
        backupAt = checked - 300, drillAt = checked - 1800, pgDrillAt = checked - 86_400,
    )
    return OpsView(
        prefs = OpsPrefs(enabled = true),
        summary = OpsSummary(checked + 90, "issue", report, events, events.last().seq),
    )
}
