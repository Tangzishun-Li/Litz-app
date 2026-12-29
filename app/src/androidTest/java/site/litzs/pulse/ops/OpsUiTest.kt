package site.litzs.pulse.ops

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.ui.Paper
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
        fontScale: MutableState<Float>? = null,
    ) {
        // Every test composes one Surface-backed root once. Gallery variants reuse
        // this composition instead of calling setContent a second time.
        val scale = fontScale ?: mutableStateOf(1f)
        ui.setContent {
            ChajianTheme {
                Surface(Modifier.fillMaxSize(), color = Paper) {
                    val density = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(density.density, scale.value),
                    ) {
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
        }
    }

    /**
     * Scroll a lazy-list target into the viewport. performScrollToNode brings its
     * lazy item into view; performScrollTo handles a child inside a tall item.
     */
    private fun reveal(matcher: SemanticsMatcher) {
        val list = ui.onNodeWithTag("ops-desk")
        ui.waitForIdle()
        ui.waitUntil(5_000) {
            runCatching { list.performScrollToNode(matcher) }
            runCatching {
                ui.onNode(matcher).performScrollTo()
                ui.onNode(matcher).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        ui.onNode(matcher).assertIsDisplayed()
        ui.waitForIdle()
    }

    private fun ready(matcher: SemanticsMatcher) {
        ui.waitUntil(5_000) {
            runCatching {
                ui.onNode(matcher).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        ui.onNode(matcher).assertIsDisplayed()
        ui.waitForIdle()
    }

    /** Compose root capture saved to the gallery directory when `-e gallery 1` is set. */
    private fun galleryShot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("gallery") != "1") return
        check(name.startsWith("ops-") && name.endsWith(".png")) { "Unexpected gallery name $name" }
        ui.waitForIdle()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(checkNotNull(context.getExternalFilesDir(null)), "gallery").apply { mkdirs() }
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        try {
            check(image.width > 0 && image.height > 0)
            val colors = mutableSetOf<Int>()
            for (y in 1..12) {
                for (x in 1..8) colors += image.getPixel(image.width * x / 9, image.height * y / 13)
            }
            check(colors.size >= 2) { "Captured $name looks blank" }
            val file = File(directory, name)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            check(file.length() > 0L)
            val decoded = checkNotNull(BitmapFactory.decodeFile(file.absolutePath)) {
                "Saved $name is not a readable PNG"
            }
            try {
                assertEquals(image.width, decoded.width)
                assertEquals(image.height, decoded.height)
            } finally {
                decoded.recycle()
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun overviewShowsHealthAndUnknownsThenTrendHistoryAndRefresh() {
        var refreshes = 0
        val requested = mutableListOf<String>()
        val scale = mutableStateOf(1f)
        desk(0, fontScale = scale, onRefresh = { refreshes++; "离线：读取失败" }, onHistory = { id ->
            requested += id
            listOf(
                OpsPoint(now - 7200, "issue", load = 22.0, memoryPct = 60.0, diskPct = 71.0),
                OpsPoint(now - 3600, "ok", load = 18.0, memoryPct = 58.0, diskPct = 70.0),
                OpsPoint(now - 60, "ok", load = null, memoryPct = null, diskPct = null),
            )
        })
        reveal(hasText("巡检与备份"))
        ui.onNodeWithText("巡检与备份").assertIsDisplayed()
        ready(hasTestTag("ops-summary-card"))
        ui.onNode(
            hasText("本机缓存 · 采样 " + opsTime(report.checked)) and hasAnyAncestor(hasTestTag("ops-summary-card")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        galleryShot("ops-overview.png")
        reveal(hasText("主机健康"))
        ui.onNodeWithText("主机健康").assertIsDisplayed()
        reveal(hasTestTag("ops-host-ca"))
        ui.onNodeWithTag("ops-host-ca").assertIsDisplayed()
        ui.onNodeWithText("CPU 28.5%").assertIsDisplayed()
        // The warning adds a line. Equal-height neighbors must not clip the disk indicator.
        ui.onNodeWithTag("ops-disk-bar-ca", useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed().assertHeightIsEqualTo(4.dp)
        reveal(hasTestTag("ops-host-tw"))
        ui.onNodeWithTag("ops-host-tw").assertIsDisplayed()
        val inTw = hasAnyAncestor(hasTestTag("ops-host-tw"))
        ui.onNode(hasText("容量 未记录") and inTw, useUnmergedTree = true).assertIsDisplayed()
        ui.onNode(hasText("负载 未记录") and inTw, useUnmergedTree = true).assertIsDisplayed()
        ui.onNode(hasText("服务 未记录") and inTw, useUnmergedTree = true).assertIsDisplayed()
        reveal(hasContentDescription("刷新巡检"))
        ui.onNodeWithContentDescription("刷新巡检").performClick()
        ui.waitUntil(5_000) { refreshes == 1 }
        reveal(hasText("巡检与备份"))
        ui.onNodeWithText("巡检与备份").assertIsDisplayed()
        ready(hasText("离线：读取失败"))
        reveal(hasText("30 天趋势"))
        ui.onNodeWithText("30 天趋势").performClick()
        ui.waitForIdle()
        ui.waitUntil(5_000) { requested == listOf("ca") }
        reveal(hasTestTag("ops-history-card"))
        reveal(hasTestTag("ops-history-chart"))
        ui.onNodeWithTag("ops-history-chart").assertIsDisplayed()
        galleryShot("ops-trend.png")
        reveal(hasText("最低 18.0%"))
        ui.onNodeWithText("最低 18.0%").assertIsDisplayed()
        reveal(hasText("最高 22.0%"))
        ui.onNodeWithText("最高 22.0%").assertIsDisplayed()

        // Reuse the same composition for the large-font snapshot. Element
        // readiness is checked again before capture; no second setContent.
        reveal(hasText("概览"))
        ui.onNodeWithText("概览").performClick()
        ui.waitForIdle()
        scale.value = 1.45f
        ui.waitForIdle()
        reveal(hasText("巡检与备份"))
        ui.onNodeWithText("巡检与备份").assertIsDisplayed()
        assertTrue(
            "large-type summary title missing",
            ui.onAllNodesWithText("巡检与备份").fetchSemanticsNodes().isNotEmpty(),
        )
        ready(hasTestTag("ops-summary-card"))
        ui.onNodeWithText("巡检与备份").assertIsDisplayed()
        galleryShot("ops-large.png")
    }

    @Test fun backupCenterShowsSeparateTimelineFieldsAndEmptyBook() {
        desk(2)
        reveal(hasTestTag("ops-backup-seoul-library-book"))
        ui.onNodeWithTag("ops-backup-seoul-library-book").assertIsDisplayed()
        assertTrue(
            "empty book archive state missing",
            ui.onAllNodesWithText("尚无归档").fetchSemanticsNodes().isNotEmpty(),
        )
        val book = hasAnyAncestor(hasTestTag("ops-backup-seoul-library-book"))
        assertEquals(
            "empty book must not inherit any backup or drill timestamps",
            5, ui.onAllNodes(hasText("未记录") and book, useUnmergedTree = true).fetchSemanticsNodes().size,
        )
        reveal(hasTestTag("ops-backup-seoul-conf-daily"))
        ui.onNodeWithTag("ops-backup-seoul-conf-daily").assertIsDisplayed()
        listOf("采集", "上传", "存在核对", "完整解密", "实际演练").forEach { label ->
            assertTrue(
                "backup field $label missing",
                ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty(),
            )
        }
        val config = hasAnyAncestor(hasTestTag("ops-backup-seoul-conf-daily"))
        assertEquals(
            "only collection predates this sample",
            4, ui.onAllNodes(hasText("晚于巡检") and config, useUnmergedTree = true).fetchSemanticsNodes().size,
        )
        galleryShot("ops-backup.png")
        reveal(hasText("最近恢复演练"))
        ui.onNodeWithText("最近恢复演练").assertIsDisplayed()
        reveal(hasText("按业务"))
        ui.onNodeWithText("按业务").performClick()
        reveal(hasText("配置 · 1 项"))
        reveal(hasText("首尔 · 每日"))
        reveal(hasText("按服务器"))
        ui.onNodeWithText("按服务器").performClick()
        reveal(hasText("首尔 · 2 项"))
    }

    @Test fun eventsSeparateActiveAndRecoveredAndSettingsSaveCallsConfigure() {
        desk(3)
        reveal(hasTestTag("ops-event-31"))
        ui.onNodeWithTag("ops-event-31").assertIsDisplayed()
        ready(hasText("服务异常 · 首尔 API"))
        ready(hasText("5 分钟"))
        galleryShot("ops-alerts.png")
        assertTrue(
            "active phase tag missing",
            ui.onAllNodesWithText("持续").fetchSemanticsNodes().isNotEmpty(),
        )
        reveal(hasText("持续中"))
        assertTrue(
            "active section heading missing",
            ui.onAllNodesWithText("持续中").fetchSemanticsNodes().isNotEmpty(),
        )
        reveal(hasTestTag("ops-event-30"))
        ui.onNodeWithTag("ops-event-30").assertIsDisplayed()
        assertTrue(
            "recovered phase tag missing",
            ui.onAllNodesWithText("已恢复").fetchSemanticsNodes().isNotEmpty(),
        )
        reveal(hasText("最近恢复"))
        assertTrue(
            "recovered section heading missing",
            ui.onAllNodesWithText("最近恢复").fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test fun settingsSavePassesPreferencesToConfigure() {
        var configured: OpsPrefs? = null
        desk(4, onConfigure = { configured = it; Result.success(Unit) })
        reveal(hasTestTag("ops-settings"))
        reveal(hasTestTag("ops-quiet-start"))
        ui.onNodeWithTag("ops-quiet-start").assertIsDisplayed()
        reveal(hasTestTag("ops-save-settings"))
        ui.onNodeWithTag("ops-save-settings").assertIsDisplayed().performClick()
        ui.waitUntil(5_000) { configured != null }
        assertEquals(enabled, configured)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("设置已保存").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun disabledOpsHidesCachedDataAndKeepsConfigurationEntry() {
        val disabled = OpsView(prefs = OpsPrefs(enabled = false, card = true), summary = summary, cached = true)
        desk(0, state = disabled)
        ready(hasText("巡检尚未开启"))
        assertTrue(ui.onAllNodesWithTag("ops-host-ca").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("CPU 28.5%").fetchSemanticsNodes().isEmpty())
        reveal(hasTestTag("ops-open-settings"))
        ui.onNodeWithTag("ops-open-settings").assertIsDisplayed().performClick()
        reveal(hasTestTag("ops-settings"))
        reveal(hasTestTag("ops-quiet-start"))
        ui.onNodeWithTag("ops-quiet-start").assertIsDisplayed()
    }

    @Test fun nasRowShowsCapacityAndBackupOnlyWhenOpsEnabled() {
        val opened = mutableListOf<Destination>()
        val row = mutableStateOf<OpsView>(view)
        ui.setContent {
            ChajianTheme {
                Surface(Modifier.fillMaxSize(), color = Paper) {
                    NasDeviceRowContent(row.value) { opened += it }
                }
            }
        }
        ui.onNodeWithText("飞牛 NAS").assertIsDisplayed().performClick()
        assertEquals(Destination.NAS, opened.last())
        ui.onNodeWithTag("nas-open-backup").assertIsDisplayed().performClick()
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
                Surface(Modifier.fillMaxSize(), color = Paper) {
                    NasDeskContent(settings, state.value) { opened += it }
                }
            }
        }
        ui.onNodeWithText("线路与容器").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Destination.GATEWAY, opened.last())
        ui.onNodeWithTag("nas-ops-card").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("nas-detail-backup").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Destination.OPS_BACKUP, opened.last())
        ui.runOnIdle { state.value = OpsView(prefs = OpsPrefs(enabled = false), summary = summary) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("nas-open-settings").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(ui.onAllNodesWithTag("nas-ops-card").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("nas-open-settings").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Destination.OPS, opened.last())
    }

    @Test fun workspaceCardCanBeClosedThroughConfigureAndHidesDisabledData() {
        var configured: OpsPrefs? = null
        val state = OpsView(prefs = OpsPrefs(enabled = false, card = true), summary = summary)
        ui.setContent {
            ChajianTheme {
                Surface(Modifier.fillMaxSize(), color = Paper) {
                    OpsWorkspaceCardContent(
                        state, {},
                        onConfigure = { configured = it; Result.success(Unit) },
                    )
                }
            }
        }
        ready(hasText("尚未开启 · 点按配置"))
        ui.onNodeWithTag("ops-card-close").assertIsDisplayed().performClick()
        ui.waitUntil(5_000) { configured != null }
        assertFalse(configured!!.card)
        assertEquals(false, configured!!.enabled)
    }
}
