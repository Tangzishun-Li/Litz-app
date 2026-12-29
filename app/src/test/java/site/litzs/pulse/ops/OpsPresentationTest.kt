package site.litzs.pulse.ops

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.ui.Destination

class OpsPresentationTest {
    private fun host(
        id: String,
        reachable: Boolean = true,
        issues: List<String> = emptyList(),
        services: Map<String, String> = emptyMap(),
    ) = OpsHost(id, reachable, issues, services = services)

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
        cached: Boolean = false,
    ) = OpsView(
        prefs = prefs,
        summary = OpsSummary(now, state, latest, events, 7L),
        cached = cached,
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
        assertEquals("容量 未记录", opsCapacityLabel(host("ca")))
        val ca = OpsHost(
            "ca", true, emptyList(), total = 80_000_000_000L, free = 40_000_000_000L,
            mem = 8192.0, avail = 3200.5, load = 28.5, logs = 8.2,
            checks = 4, services = mapOf("web" to "up", "api" to "down", "sync" to "unknown"),
        )
        assertTrue(opsCapacityLabel(ca).contains("50.0%"))
        assertEquals("CPU 28.5%", opsLoadLabel(ca))
        assertEquals("负载 28.50×/核", opsLoadLabel(ca.copy(id = "linux")))
        assertEquals("服务 1 / 3 运行 · 1 异常 · 1 未知", opsServicesLabel(ca))
        assertEquals("容量 未记录", opsCapacityLabel(OpsHost("gz", true, emptyList(), total = 0L, free = 0L)))
    }

    @Test fun stateFreshnessAndHostHealth() {
        assertEquals("不可达", opsHostState(host("ca", reachable = false)))
        assertEquals("需关注", opsHostState(host("ca", issues = listOf("disk"))))
        assertEquals("正常", opsHostState(host("ca")))
        assertEquals("需关注", opsHostState(host("gz", services = mapOf("api" to "down"))))
        assertEquals("disabled", opsObservedState(view(prefs = OpsPrefs()), 0))
        assertEquals("stale", opsObservedState(view(), 5401))
        assertEquals("ok", opsObservedState(view(), 0))
        assertEquals("等待上报", opsStateLabel("waiting"))
        assertEquals("数据中断", opsStateLabel("stale"))
        assertEquals("无法连接", opsIssueLabel("offline"))
        assertEquals("其他问题", opsIssueLabel("unknown_code"))
        assertEquals("其他问题", opsIssueLabel("other"))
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
        val checked = 1_700_000_060L
        assertTrue(opsBackupTimeline(book, checked).all { it.second == "未记录" })
        val timeline = opsBackupTimeline(broken, checked, ZoneOffset.UTC).toMap()
        assertEquals("11-14 22:13", timeline["采集"])
        assertEquals("11-14 22:14", timeline["上传"])
        assertEquals("未记录", timeline["存在核对"])
        assertEquals("未记录", timeline["完整解密"])
        assertEquals("未记录", timeline["实际演练"])
        val mixed = broken.copy(
            collectedAt = checked, uploadedAt = checked + 1L, verifiedAt = checked - 60L,
            presentAt = checked, drillAt = checked + 60L,
        )
        val history = opsBackupTimeline(mixed, checked, ZoneOffset.UTC).toMap()
        assertEquals("晚于巡检", history["上传"])
        assertEquals("11-14 22:14", history["存在核对"])
        assertEquals("11-14 22:13 · 早于采集", history["完整解密"])
        assertEquals("晚于巡检", history["实际演练"])
        assertTrue(opsBackupTimeline(mixed, null).all { it.second == "未记录" })
        assertEquals("留存 7 天 · 2 月 · 保留 5 版", opsRetentionLabel(book))
        assertEquals("留存 未记录", opsRetentionLabel(broken))
    }

    @Test fun backupNotesKeepSourceSampleAndGroupEventsSeparate() {
        val row = OpsBackup(
            host = "seoul", group = "conf", mode = "daily",
            versions = 0, pending = 0, failed = false, empty = false,
        )
        val late = OpsEvent(1L, row.host, "backup_late", "open", 100L, 120L, group = row.group)
        val cached = opsHealthContext(view(events = listOf(late), cached = true))
        val source = host(row.host, reachable = false)
        assertEquals("未记录", opsBackupUpperLabel(row))
        assertEquals("2 个版本", opsBackupUpperLabel(row.copy(versions = 2)))
        assertEquals(listOf("组内逾期", "来源离线", "缓存记录"), opsBackupNotes(row, source, cached))
        assertEquals(listOf("来源未记录", "缓存记录"), opsBackupNotes(row.copy(host = "gz"), null, cached))
        val old = opsHealthContext(view(state = "stale", events = listOf(
            late, late.copy(seq = 2L, phase = "recovered"),
            late.copy(seq = 3L, host = "fleet", group = null),
            late.copy(seq = 4L, group = "library"),
            late.copy(seq = 5L, code = "backup_failed"),
        )))
        assertEquals(listOf("组内失败", "巡检过期"), opsBackupNotes(row, host(row.host), old))
        assertEquals(listOf("巡检过期"), opsBackupNotes(row.copy(failed = true), host(row.host), old))
    }

    @Test fun backupSummaryCountsEachAffectedSourceOnceAndKeepsStorageSeparate() {
        val west = host("west", issues = listOf("backup_late", "backup_failed"))
        val nas = host("nas", issues = listOf("backup_failed"))
        val latest = report(hosts = listOf(west, nas, host("tw", reachable = false)))
        val late = OpsEvent(1L, "west", "backup_late", "open", 100L, 120L)
        val events = opsActiveEvents(listOf(
            late, late.copy(seq = 2L, code = "backup_failed"),
            late.copy(seq = 3L, host = "gz"), late.copy(seq = 4L, host = "nas"),
            late.copy(seq = 5L, host = "fleet"), late.copy(seq = 6L, host = "ca", group = "app"),
            late.copy(seq = 7L, host = "tw", code = "offline"),
            late.copy(seq = 8L, host = "seoul", phase = "recovered"),
        ))
        assertEquals(listOf("来源异常 1 台", "存储端需检查"), opsBackupWarnings(latest, emptyList()))
        assertEquals(listOf("来源异常 2 台", "存储端需检查"), opsBackupWarnings(latest, events))
        assertEquals(listOf("来源异常 2 台", "存储端需检查"), opsBackupWarnings(report(), events))
        assertTrue(opsBackupWarnings(report(), emptyList()).isEmpty())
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
        assertEquals("6 / 6 台主机巡检正常", opsWidgetHeadline(normal))
        assertTrue(opsWidgetDetail(normal).contains("备份失败 0 · 待传 0"))
        assertTrue(opsWidgetDetail(normal).contains("活动事件 0"))
        assertTrue(opsWidgetDetail(normal).contains("实时"))
        assertTrue(opsWidgetDetail(normal).contains("采样 "))
        val alert = view(latest = report(hosts = listOf(
            host("ca", issues = listOf("disk")),
            host("gz", reachable = false),
            host("seoul", issues = listOf("load")),
            host("tw"), host("west"), host("nas"),
        )))
        assertEquals("3 台主机需关注", opsWidgetHeadline(alert))
        assertEquals("巡检已关闭", opsWidgetHeadline(view(prefs = OpsPrefs())))
        assertEquals(
            "尚无巡检报告 · 等待上报 · 采样 未记录",
            opsWidgetDetail(view(prefs = OpsPrefs(enabled = true), latest = null, state = "waiting")),
        )
        assertEquals("site.litzs.pulse.OPEN_OPS", opsWidgetClickAction(true))
        assertEquals("site.litzs.pulse.OPEN_SETTINGS", opsWidgetClickAction(false))
    }

    @Test fun servicesAndOpenEventsDriveHealthPerHostWithStableDedupedReasons() {
        val gz = host(
            "gz", services = mapOf("api" to "down", "web" to "unexpected", "db" to "up"),
        )
        val ca = host("ca")
        val hosts = listOf(gz, ca, host("seoul"), host("tw"), host("west"), host("nas"))
        val events = listOf(
            OpsEvent(40L, "gz", "service", "open", 1_700_000_000L, 1_700_000_050L, service = "api"),
            OpsEvent(41L, "ca", "service", "open", 1_700_000_000L, 1_700_000_040L, service = "web"),
            OpsEvent(42L, "ca", "load", "open", 1_700_000_000L, 1_700_000_030L),
            OpsEvent(43L, "ca", "load", "open", 1_700_000_000L, 1_700_000_020L),
        )
        val sample = view(latest = report(hosts = hosts), events = events, state = "issue")
        val context = opsHealthContext(sample, zone = ZoneOffset.UTC)
        val gzHealth = opsHostHealth(gz, context)
        assertEquals("issue", gzHealth.level)
        assertEquals(listOf("服务未运行 · API", "服务异常 · Web"), gzHealth.reasons)
        val caHealth = opsHostHealth(ca, context)
        assertEquals("issue", caHealth.level)
        assertEquals(listOf("服务异常 · Web", "负载偏高"), caHealth.reasons)
        val global = opsGlobalHealth(sample, context)
        assertEquals("issue", global.level)
        assertEquals(6, global.totalCount)
        assertEquals(4, global.healthyCount)
        assertEquals(2, global.issueCount)
        assertEquals("服务器 3 / 5 正常", global.serverSummary())
        assertEquals(1, global.reasons.count { it == "加州 · 负载偏高" })
        assertEquals(1, global.reasons.count { it == "广州 · 服务未运行 · API" })
        assertEquals("2 台主机需关注", opsWidgetHeadline(sample))
        assertTrue(global.statusText.contains("实时"))
        assertTrue(global.statusText.contains("采样 "))
        assertFalse(global.statusText.contains("5 / 5"))
        assertTrue(global.reasons.none { it.contains("加州 · 负载偏高 · 负载偏高") })
        val fault = events.first()
        assertEquals("5 分钟", opsEventDuration(fault, fault.since + 300L))
        assertEquals("不足 1 分钟", opsEventDuration(fault.copy(phase = "recovered"), fault.since + 300L))
        assertEquals("未记录", opsEventDuration(fault, fault.since - 1L))
        val withHostIssue = host("ca", issues = listOf("load"))
        val dedupContext = opsHealthContext(
            view(
                latest = report(hosts = listOf(withHostIssue)),
                events = listOf(OpsEvent(44L, "ca", "load", "open", 1_700_000_000L, 1_700_000_030L)),
            ),
            zone = ZoneOffset.UTC,
        )
        assertEquals(listOf("负载偏高"), opsHostHealth(withHostIssue, dedupContext).reasons)

        val summaryIssueOnly = view(latest = report(hosts = listOf(host("ca"))), state = "issue")
        val issueOnlyHealth = opsGlobalHealth(summaryIssueOnly)
        assertEquals("issue", issueOnlyHealth.level)
        assertFalse(issueOnlyHealth.statusText.contains("正常"))
        assertTrue(issueOnlyHealth.reasons.contains("巡检状态为需关注"))
    }

    @Test fun recoveredEventsCannotHideRecurrenceAndLatestRecoveryClosesIt() {
        val ca = host("ca")
        val openOld = OpsEvent(11L, "ca", "load", "open", 1_699_999_800L, 1_699_999_900L)
        val recurrence = OpsEvent(12L, "ca", "load", "open", 1_700_000_000L, 1_700_000_010L)
        val oldRecovered = OpsEvent(10L, "ca", "load", "recovered", 1_699_999_000L, 1_699_999_100L)
        // The older recovered row arrives after the newer recurrence in the list.
        val activeEvents = listOf(recurrence, oldRecovered, openOld)
        assertEquals(listOf(recurrence), opsActiveEvents(activeEvents))
        assertEquals(emptyList<OpsEvent>(), opsRecoveredEvents(activeEvents))
        val activeContext = opsHealthContext(
            view(latest = report(hosts = listOf(ca)), events = activeEvents),
            zone = ZoneOffset.UTC,
        )
        val active = opsHostHealth(ca, activeContext)
        assertEquals("issue", active.level)
        assertEquals(listOf("负载偏高"), active.reasons)

        val closedEvents = activeEvents + OpsEvent(
            13L, "ca", "load", "recovered", 1_700_000_020L, 1_700_000_050L,
        )
        assertTrue(opsActiveEvents(closedEvents).isEmpty())
        val closedContext = opsHealthContext(
            view(latest = report(hosts = listOf(ca)), events = closedEvents),
            zone = ZoneOffset.UTC,
        )
        assertEquals("ok", opsHostHealth(ca, closedContext).level)
    }

    @Test fun staleOrMissingSampleNeverClaimsNormalAndCachedIsDistinguishedAsLastSample() {
        val ca = host("ca")
        val current = view(latest = report(hosts = listOf(ca)))
        val staleContext = opsHealthContext(current, 5401L, ZoneOffset.UTC)
        assertTrue(staleContext.stale)
        assertFalse(staleContext.realtime)
        val staleHost = opsHostHealth(ca, staleContext)
        assertEquals("stale", staleHost.level)
        assertFalse(staleHost.label.contains("正常"))
        assertFalse(staleHost.statusText.contains("正常"))
        assertTrue(staleHost.statusText.contains("上次"))
        assertTrue(staleHost.statusText.contains("数据过期"))
        assertTrue(staleHost.statusText.contains("采样 "))
        val staleGlobal = opsGlobalHealth(current, staleContext)
        assertEquals("stale", staleGlobal.level)
        assertFalse(staleGlobal.label.contains("正常"))
        assertFalse(staleGlobal.statusText.contains("正常"))
        assertEquals(0, staleGlobal.healthyCount)
        assertEquals("服务器状态待更新", staleGlobal.serverSummary())
        assertTrue(staleGlobal.statusText.contains("上次"))
        assertTrue(staleGlobal.reasons.any { it.contains("采样时间已过期") })

        val stateStale = view(latest = report(hosts = listOf(ca)), state = "stale")
        assertFalse(opsWidgetHeadline(stateStale).contains("正常"))
        assertTrue(opsWidgetHeadline(stateStale).contains("过期"))
        assertFalse(opsWidgetDetail(stateStale).contains(" 正常"))

        val missingSample = view(latest = report(hosts = listOf(ca)).copy(checked = 0L))
        val missingContext = opsHealthContext(missingSample, zone = ZoneOffset.UTC)
        val missingHost = opsHostHealth(ca, missingContext)
        assertEquals("stale", missingHost.level)
        assertTrue(missingHost.label.contains("未记录"))
        assertTrue(missingHost.statusText.contains("采样 未记录"))
        assertFalse(missingHost.statusText.contains("正常"))

        val cached = view(latest = report(hosts = listOf(ca)), cached = true)
        val cachedContext = opsHealthContext(cached, zone = ZoneOffset.UTC)
        assertFalse(cachedContext.realtime)
        assertFalse(cachedContext.stale)
        val cachedHost = opsHostHealth(ca, cachedContext)
        assertTrue(cachedHost.statusText.contains("上次"))
        assertFalse(cachedHost.statusText.contains("实时"))
        assertTrue(cachedHost.statusText.contains("采样 "))
        val cachedGlobal = opsGlobalHealth(cached, cachedContext)
        assertFalse(cachedGlobal.realtime)
        assertTrue(cachedGlobal.statusText.contains("上次"))
        assertEquals("1 / 1 台主机上次巡检正常", opsWidgetHeadline(cached))

        val noLatest = view(latest = null, state = "ok")
        val noLatestGlobal = opsGlobalHealth(noLatest)
        assertFalse(noLatestGlobal.label.contains("正常"))
        assertFalse(noLatestGlobal.statusText.contains("正常"))
        assertTrue(noLatestGlobal.statusText.contains("采样 未记录"))
        assertFalse(opsWidgetHeadline(noLatest).contains("正常"))
    }

    @Test fun nasAndDeviceFacingHealthShareServiceAndOpenEventRules() {
        val nas = host("nas", services = mapOf("backup" to "down"))
        val seoul = host("seoul", services = mapOf("api" to "unexpected"))
        val hosts = listOf(host("ca"), host("gz"), seoul, host("tw"), host("west"), nas)
        val events = listOf(
            OpsEvent(61L, "nas", "service", "open", 1_700_000_000L, 1_700_000_010L, service = "backup"),
        )
        val sample = view(latest = report(hosts = hosts), events = events, state = "issue")
        val context = opsHealthContext(sample, zone = ZoneOffset.UTC)
        val nasHealth = opsHostHealth(nas, context)
        assertEquals("issue", nasHealth.level)
        assertEquals(listOf("服务未运行 · 备份"), nasHealth.reasons)
        val seoulHealth = opsHostHealth(seoul, context)
        assertEquals("issue", seoulHealth.level)
        assertEquals(listOf("服务异常 · API"), seoulHealth.reasons)
        val global = opsGlobalHealth(sample, context)
        assertEquals(2, global.issueCount)
        assertEquals(4, global.healthyCount)
        assertEquals(1, global.reasons.count { it == "飞牛 NAS · 服务未运行 · 备份" })
        assertEquals("2 台主机需关注", opsWidgetHeadline(sample))
        assertEquals("需关注", opsHostState(nas))
    }

    @Test fun openOpsActionRoutesToDeviceGatedDestination() {
        assertEquals(Destination.OPS, Destination.fromAction("site.litzs.pulse.OPEN_OPS"))
        assertEquals("巡检与备份", Destination.OPS.title)
        assertEquals(site.litzs.pulse.data.Part.DEVICES, Destination.OPS.part)
    }
}
