package site.litzs.pulse.ops

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ui.Destination

class OpsPresentationTest {
    private fun host(id: String, reachable: Boolean = true, issues: List<String> = emptyList()) =
        OpsHost(id, reachable, issues)

    private fun report(
        hosts: List<OpsHost> = listOf("ca", "gz", "seoul", "tw", "west", "nas").map { host(it) },
        backups: List<OpsBackup> = emptyList(),
        issues: List<String> = emptyList(),
    ) = OpsReport(
        checked = 1_700_000_000L, scheduled = true, hosts = hosts, backups = backups,
        issues = issues, backupAt = null, drillAt = null, pgDrillAt = null,
    )

    private fun view(
        prefs: OpsPrefs = OpsPrefs(enabled = true),
        latest: OpsReport? = report(),
        events: List<OpsEvent> = emptyList(),
        state: String = "ok",
        now: Long = 1_700_000_100L,
    ) = OpsView(
        prefs = prefs,
        summary = OpsSummary(now, state, latest, events, 7L),
    )

    @Test fun missingMetricsStayUnknownAndUnitsStaySeparate() {
        assertEquals("未记录", opsBytes(null))
        assertEquals("未记录", opsMiB(null))
        assertEquals("未记录", opsCount(null))
        assertEquals("未记录", opsPercent(null))
        assertEquals("未记录", opsTime(null))
        assertEquals("未记录", opsAge(null, 100L))
        assertEquals("0 B", opsBytes(0L))
        assertEquals("1.0 KiB", opsBytes(1024L))
        assertEquals("1.0 MiB", opsBytes(1_048_576L))
        assertEquals("8.5 MiB", opsMiB(8.5))
        assertEquals("37.5%", opsPercent(37.5))
        assertEquals("未记录", opsCapacityLabel(host("ca")))
        val ca = OpsHost(
            "ca", true, emptyList(), total = 80_000_000_000L, free = 40_000_000_000L,
            mem = 8192.0, avail = 3200.5, load = 28.5, logs = 8.2,
            checks = 4, services = mapOf("web" to "up", "api" to "down", "sync" to "unknown"),
        )
        assertTrue(opsCapacityLabel(ca).contains("50.0%"))
        assertEquals("CPU 28.5%", opsLoadLabel(ca))
        assertEquals("负载 28.50×/核", opsLoadLabel(ca.copy(id = "linux")))
        assertEquals("服务 1 / 3 运行 · 1 异常 · 1 未知", opsServicesLabel(ca))
        assertEquals("未记录", opsCapacityLabel(OpsHost("gz", true, emptyList(), total = 0L, free = 0L)))
    }

    @Test fun stateFreshnessAndHostHealth() {
        assertEquals("不可达", opsHostState(host("ca", reachable = false)))
        assertEquals("需关注", opsHostState(host("ca", issues = listOf("disk"))))
        assertEquals("正常", opsHostState(host("ca")))
        assertEquals("disabled", opsObservedState(view(prefs = OpsPrefs()), 0))
        assertEquals("stale", opsObservedState(view(), 5401))
        assertEquals("ok", opsObservedState(view(), 0))
        assertEquals("等待上报", opsStateLabel("waiting"))
        assertEquals("数据中断", opsStateLabel("stale"))
        assertEquals("无法连接", opsIssueLabel("offline"))
        assertEquals("需关注", opsIssueLabel("unknown_code"))
    }

    @Test fun backupsKeepTimelineFieldsSeparateAndEmptyBookNotFailure() {
        val book = OpsBackup(
            host = "seoul", group = "library", mode = "book",
            versions = 0, pending = 0, failed = false, empty = true,
            days = 7, months = 2, keep = 5,
        )
        val broken = OpsBackup(
            host = "seoul", group = "conf", mode = "daily",
            versions = 3, pending = 2, failed = true, empty = false,
            collectedAt = 1_700_000_000L, uploadedAt = 1_700_000_060L,
        )
        assertEquals("尚无归档", opsBackupUpperLabel(book))
        assertEquals("失败", opsBackupUpperLabel(broken))
        assertEquals("待传 2", opsBackupUpperLabel(broken.copy(failed = false)))
        assertEquals(Triple(1, 2, 1), opsBackupCounts(listOf(book, broken)))
        assertTrue(opsBackupTimeline(book).all { it.second == "未记录" })
        val timeline = opsBackupTimeline(broken, ZoneOffset.UTC).toMap()
        assertEquals("11-14 22:13", timeline["采集"])
        assertEquals("11-14 22:14", timeline["上传"])
        assertEquals("未记录", timeline["存在核对"])
        assertEquals("未记录", timeline["完整解密"])
        assertEquals("未记录", timeline["实际演练"])
        assertEquals("留存 7 天 · 2 月 · 保留 5 版", opsRetentionLabel(book))
        assertEquals("留存 未记录", opsRetentionLabel(broken))
    }

    @Test fun eventsSeparateActiveAndRecoveredAndUseVocabulary() {
        val open = OpsEvent(11L, "seoul", "service", "open", 1_700_000_000L, 1_700_000_050L, service = "api")
        val recovered = OpsEvent(12L, "fleet", "stale", "recovered", 1_699_999_000L, 1_700_000_080L)
        val events = listOf(recovered, open)
        assertEquals(listOf(open), opsActiveEvents(events))
        assertEquals(listOf(recovered), opsRecoveredEvents(events))
        assertEquals("服务异常 · 首尔 API", opsEventTitle(open))
        assertEquals("数据中断 · 全部设备", opsEventTitle(recovered))
        assertEquals("持续", opsEventPhaseLabel(open.phase))
        assertEquals("已恢复", opsEventPhaseLabel(recovered.phase))
    }

    @Test fun deviceBindingRequiresStableIdAndRespectsDisabledState() {
        val seoul = host("seoul")
        val enabled = view(latest = report(hosts = listOf(seoul)))
        assertEquals(seoul, opsHostForDevice("seoul", enabled))
        assertNull(opsHostForDevice("Linux", enabled))
        assertNull(opsHostForDevice("首尔", enabled))
        assertNull(opsHostForDevice("seoul", view(prefs = OpsPrefs(enabled = false), latest = report(hosts = listOf(seoul)))))
        assertNull(opsEnabledLatest(view(prefs = OpsPrefs(enabled = false))))
        assertNull(opsNasHost(view(prefs = OpsPrefs(enabled = false))))
    }

    @Test fun timeMinuteParsingAndWidgetCopyRemainConservative() {
        assertEquals("11-14 22:13", opsTime(1_700_000_000L, ZoneOffset.UTC))
        assertEquals(1439, opsValidMinute("23:59"))
        assertEquals(0, opsValidMinute("0:00"))
        assertNull(opsValidMinute("24:00"))
        assertNull(opsValidMinute("12:60"))
        assertNull(opsValidMinute("abc"))
        assertEquals("23:00", opsMinuteText(1380))
        assertEquals("关闭", opsMinuteText(-1))
        assertEquals("未启用", opsQuietLabel(-1, 360))
        assertEquals("23:00–06:00", opsQuietLabel(1380, 360))
        val normal = view()
        assertEquals("6 台主机巡检正常", opsWidgetHeadline(normal))
        assertTrue(opsWidgetDetail(normal).contains("备份失败 0 · 待传 0"))
        assertTrue(opsWidgetDetail(normal).contains("活动事件 0"))
        val alert = view(latest = report(hosts = listOf(
            host("ca", issues = listOf("disk")),
            host("gz", reachable = false),
            host("seoul", issues = listOf("load")),
            host("tw"), host("west"), host("nas"),
        )))
        assertEquals("3 台主机需关注", opsWidgetHeadline(alert))
        assertEquals("巡检已关闭", opsWidgetHeadline(view(prefs = OpsPrefs())))
        assertEquals("尚无巡检报告", opsWidgetDetail(view(prefs = OpsPrefs(enabled = true), latest = null, state = "waiting")))
        assertEquals("site.litzs.pulse.OPEN_OPS", opsWidgetClickAction(true))
        assertEquals("site.litzs.pulse.OPEN_SETTINGS", opsWidgetClickAction(false))
    }

    @Test fun openOpsActionRoutesToDeviceGatedDestination() {
        assertEquals(Destination.OPS, Destination.fromAction("site.litzs.pulse.OPEN_OPS"))
        assertEquals("巡检与备份", Destination.OPS.title)
        assertEquals(site.litzs.pulse.data.Part.DEVICES, Destination.OPS.part)
    }
}
