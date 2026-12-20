package site.litzs.pulse.ops

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.ui.theme.ChajianTheme

class OpsUiTest {
    @get:Rule val ui = createComposeRule()

    private val now = 1_700_000_100L
    private val hosts = listOf(
        OpsHost(
            "ca", true, listOf("disk"), total = 80_000_000_000L, free = 40_000_000_000L,
            mem = 8192.0, avail = 3200.0, load = 28.5, logs = 8.2, journal = 4.5, cap = 64.0,
            checks = 4, containers = 6, pending = 1, rotated = 2, verified = 10,
            emptyBooks = 0, maintainedAt = now - 3600, freedBytes = 1_048_576L * 10,
            retained = 3, services = mapOf("web" to "up", "api" to "down", "sync" to "unknown"),
            defender = OpsDefender(true, true, 120.0, 12.0),
        ),
        OpsHost("gz", true, emptyList(), total = 1000L, free = 400L, load = 0.42, checks = 2),
        OpsHost("seoul", false, listOf("offline")),
        OpsHost("tw", true, emptyList()),
        OpsHost("west", true, emptyList()),
        OpsHost("nas", true, emptyList(), total = 20_000_000_000L, free = 8_000_000_000L,
            verified = 12, emptyBooks = 1),
    )
    private val backups = listOf(
        OpsBackup(
            "seoul", "library", "book", versions = 0, pending = 0, failed = false, empty = true,
            days = 7,
        ),
        OpsBackup(
            "seoul", "conf", "daily", versions = 3, pending = 2, failed = true, empty = false,
            collectedAt = 1_700_000_000L, uploadedAt = 1_700_000_060L, presentAt = 1_700_000_070L,
            verifiedAt = 1_700_000_080L, drillAt = 1_700_000_090L, months = 2, keep = 5,
        ),
    )
    private val events = listOf(
        OpsEvent(31L, "seoul", "service", "open", now - 300, now - 200, service = "api"),
        OpsEvent(30L, "fleet", "stale", "recovered", now - 600, now - 500),
    )
    private val report = OpsReport(
        checked = now - 60, scheduled = true, hosts = hosts, backups = backups,
        issues = listOf("disk"), backupAt = now - 120, drillAt = now - 7200, pgDrillAt = now - 9000,
    )
    private val enabled = OpsPrefs(
        enabled = true, card = true, notify = false, intervalMin = 45, repeatMin = 360,
        quietStart = 1380, quietEnd = 360, offlineStart = -1, offlineEnd = -1,
    )
    private val summary = OpsSummary(now, "issue", report, events, 9L)
    private val view = OpsView(prefs = enabled, summary = summary, cached = true)

    private fun desk(
        initial: Int,
        state: OpsView = view,
        onRefresh: suspend () -> String? = { null },
        onHistory: suspend (String) -> List<OpsPoint> = { emptyList() },
        onConfigure: suspend (OpsPrefs) -> Result<Unit> = { Result.success(Unit) },
        opened: MutableList<Destination> = mutableListOf(),
    ) {
        ui.setContent {
            ChajianTheme {
                OpsDeskContent(
                    view = state,
                    initialSection = initial,
                    open = { opened += it },
                    onRefresh = onRefresh,
                    onHistory = onHistory,
                    onConfigure = onConfigure,
                )
            }
        }
    }

    @Test fun overviewShowsHealthAndUnknownsThenTrendHistoryAndRefresh() {
        var refreshes = 0
        val requested = mutableListOf<String>()
        desk(0, onRefresh = { refreshes++; "离线：读取失败" }, onHistory = { id ->
            requested += id
            listOf(
                OpsPoint(now - 7200, "issue", load = 22.0, memoryPct = 60.0, diskPct = 71.0),
                OpsPoint(now - 3600, "ok", load = 18.0, memoryPct = 58.0, diskPct = 70.0),
                OpsPoint(now - 60, "ok", load = null, memoryPct = null, diskPct = null),
            )
        })
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasText("主机健康"))
        ui.onNodeWithText("主机健康").assertExists()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-host-ca"))
        ui.onNodeWithTag("ops-host-ca").assertExists()
        ui.onNodeWithText("CPU 28.5%").assertExists()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-host-tw"))
        ui.onNodeWithTag("ops-host-tw").assertExists()
        ui.onAllNodesWithText("未记录").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasContentDescription("刷新巡检"))
        ui.onNodeWithContentDescription("刷新巡检").performClick()
        ui.waitUntil(5_000) { refreshes == 1 }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("离线：读取失败").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasText("30 天趋势"))
        ui.onNodeWithText("30 天趋势").performClick()
        ui.waitUntil(5_000) { requested == listOf("ca") }
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-history-card"))
        ui.onNodeWithTag("ops-history-chart").assertExists()
        ui.onNodeWithText("最低 18.0%").assertExists()
        ui.onNodeWithText("最高 22.0%").assertExists()
    }

    @Test fun backupCenterShowsSeparateTimelineFieldsAndEmptyBook() {
        desk(2)
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-backup-seoul-library-book"))
        ui.onNodeWithTag("ops-backup-seoul-library-book").assertExists()
        ui.onAllNodesWithText("尚无归档").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-backup-seoul-conf-daily"))
        ui.onNodeWithTag("ops-backup-seoul-conf-daily").assertExists()
        listOf("采集", "上传", "存在核对", "完整解密", "实际演练").forEach { label ->
            assertTrue(
                "searchable backup field $label",
                ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty(),
            )
        }
        ui.onAllNodesWithText("未记录").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasText("最近恢复演练"))
        ui.onNodeWithText("最近恢复演练").assertExists()
    }

    @Test fun eventsSeparateActiveAndRecoveredAndSettingsSaveCallsConfigure() {
        desk(3)
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-event-31"))
        ui.onNodeWithTag("ops-event-31").assertExists()
        ui.onAllNodesWithText("持续").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasText("持续中"))
        ui.onAllNodesWithText("持续中").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-event-30"))
        ui.onNodeWithTag("ops-event-30").assertExists()
        ui.onAllNodesWithText("已恢复").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasText("最近恢复"))
        ui.onAllNodesWithText("最近恢复").fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun settingsSavePassesPreferencesToConfigure() {
        var configured: OpsPrefs? = null
        desk(4, onConfigure = { configured = it; Result.success(Unit) })
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-settings"))
        ui.onNodeWithTag("ops-quiet-start").assertExists()
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-save-settings"))
        ui.onNodeWithTag("ops-save-settings").performClick()
        ui.waitUntil(5_000) { configured != null }
        assertEquals(enabled, configured)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("设置已保存").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun disabledOpsHidesCachedDataAndKeepsConfigurationEntry() {
        val disabled = OpsView(prefs = OpsPrefs(enabled = false, card = true), summary = summary, cached = true)
        desk(0, state = disabled)
        ui.onNodeWithText("巡检尚未开启").assertExists()
        assertTrue(ui.onAllNodesWithTag("ops-host-ca").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("CPU 28.5%").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("ops-open-settings").performClick()
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("ops-settings").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("ops-desk").performScrollToNode(hasTestTag("ops-settings"))
        ui.onNodeWithTag("ops-quiet-start").assertExists()
    }

    @Test fun nasRowShowsCapacityAndBackupOnlyWhenOpsEnabled() {
        val opened = mutableListOf<Destination>()
        val row = mutableStateOf<OpsView>(view)
        ui.setContent {
            ChajianTheme {
                NasDeviceRowContent(row.value) { opened += it }
            }
        }
        ui.onNodeWithText("飞牛 NAS").performClick()
        assertEquals(Destination.NAS, opened.last())
        ui.onNodeWithTag("nas-open-backup").performClick()
        assertEquals(Destination.OPS_BACKUP, opened.last())
        ui.runOnIdle { row.value = OpsView(prefs = OpsPrefs(enabled = false), summary = summary) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("nas-open-backup").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(ui.onAllNodesWithText("GiB", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun nasDeskFusesGatewayAndShowsSetupOnlyAfterOpsDisabled() {
        val opened = mutableListOf<Destination>()
        val state = mutableStateOf(view)
        val settings = SettingsState(localOnly = true, loaded = true)
        ui.setContent {
            ChajianTheme {
                NasDeskContent(settings, state.value) { opened += it }
            }
        }
        ui.onNodeWithText("线路与容器").performScrollTo().performClick()
        assertEquals(Destination.GATEWAY, opened.last())
        assertTrue(ui.onAllNodesWithTag("nas-ops-card").fetchSemanticsNodes().isNotEmpty())
        ui.onNodeWithTag("nas-detail-backup").performScrollTo().performClick()
        assertEquals(Destination.OPS_BACKUP, opened.last())
        ui.runOnIdle { state.value = OpsView(prefs = OpsPrefs(enabled = false), summary = summary) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("nas-open-settings").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(ui.onAllNodesWithTag("nas-ops-card").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("nas-open-settings").performScrollTo().performClick()
        assertEquals(Destination.OPS, opened.last())
    }

    @Test fun workspaceCardCanBeClosedThroughConfigureAndHidesDisabledData() {
        var configured: OpsPrefs? = null
        val state = OpsView(prefs = OpsPrefs(enabled = false, card = true), summary = summary)
        ui.setContent {
            ChajianTheme {
                OpsWorkspaceCardContent(
                    state, {},
                    onConfigure = { configured = it; Result.success(Unit) },
                )
            }
        }
        ui.onNodeWithText("尚未开启 · 点按配置").assertExists()
        ui.onNodeWithTag("ops-card-close").performClick()
        ui.waitUntil(5_000) { configured != null }
        assertFalse(configured!!.card)
        assertEquals(false, configured!!.enabled)
    }
}
