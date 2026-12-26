package site.litzs.pulse

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ops.NasDesk
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class GatewayStatusTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()

    private val raw = """
        {"now":1700000050,"name":"家庭 NAS","mode":"auto","selected":"home","stale":false,
         "routes":[
           {"id":"home","name":"家庭网络","online":true,"rttMs":3,"lossPercent":0,"lastSeen":1700000048,"local":true},
           {"id":"a","name":"线路甲","online":true,"rttMs":42,"lossPercent":0.5,"lastSeen":1700000044,"local":false},
           {"id":"b","name":"线路乙","online":false,"rttMs":0,"lossPercent":100,"lastSeen":0,"local":false}],
         "snapshot":{"capturedAt":1700000045,"total":4,"partial":false,"containers":[
           {"name":"photos","state":"running","health":"healthy","cpu":125.5,"memory":134217728,"rx":0,"tx":12000},
           {"name":"books","state":"running","health":"unhealthy","cpu":14.2,"memory":67108864,"memoryLimit":536870912,
            "startedAt":1699999925,"restarts":2,"rx":1048576,"tx":2048},
           {"name":"backup","state":"exited"},
           {"name":"notes","state":"restarting","restarts":0}]}}
    """.trimIndent()

    private fun await(label: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    private fun reveal(match: SemanticsMatcher) {
        ui.onNodeWithTag("gateway-report").performScrollToNode(match)
        ui.onNode(match).assertIsDisplayed()
    }

    private fun tap(match: SemanticsMatcher) {
        reveal(match)
        ui.onNode(match).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
    }

    private fun capture(name: String) {
        if (Build.VERSION.SDK_INT >= 37 && InstrumentationRegistry.getArguments().getString("sandbox") == "1") {
            ui.waitForIdle()
            captureMusicFrame(name)
        }
    }

    @Test fun parserPreservesUnsignedCountersMissingMetricsPartialAndServerTime() {
        val page = GatewayParser.parse(raw.replace("12000", "18446744073709551615"))
        assertEquals("home", page.current?.id)
        assertEquals(86L, page.remainingSeconds)
        val snap = requireNotNull(page.snapshot)
        assertEquals(125.5, requireNotNull(snap.containers.first().cpu), 0.0)
        assertEquals(ULong.MAX_VALUE, snap.containers.first().tx)
        assertEquals(0uL, snap.containers.first().rx)
        assertNull(snap.containers[2].memory)
        assertNull(snap.containers[2].cpu)
        assertEquals(listOf("books", "notes"), snap.containers.filter { it.warning }.map { it.name })
        assertTrue(requireNotNull(GatewayParser.parse(raw.replace("\"total\":4", "\"total\":10")).snapshot).partial)
        assertEquals(0L, GatewayParser.parse(raw.replace("1700000050", "1700000136")).remainingSeconds)
        assertEquals(0L, GatewayParser.parse(raw.replace("\"selected\":\"home\"", "\"selected\":\"\"")).remainingSeconds)
        assertEquals(0L, GatewayParser.parse(raw.replace("\"stale\":false", "\"stale\":true")).remainingSeconds)
        val empty = JSONObject(raw).put("snapshot", JSONObject.NULL)
        assertNull(GatewayParser.parse(empty.toString()).snapshot)
        empty.put("snapshot", JSONObject().put("capturedAt", 2).put("partial", false)
            .put("total", 0).put("containers", JSONArray()))
        assertEquals(0, GatewayParser.parse(empty.toString()).snapshot?.containers?.size)
    }

    @Test fun parserRejectsDuplicatesBadTypesBadRangesAndExcessRows() {
        fun inventory(count: Int): String {
            val obj = JSONObject(raw)
            val rows = JSONArray()
            repeat(count) { rows.put(JSONObject().put("name", "service-" + it).put("state", "running")) }
            obj.getJSONObject("snapshot").put("total", count).put("containers", rows)
            return obj.toString()
        }
        assertEquals(256, GatewayParser.parse(inventory(256)).snapshot?.containers?.size)
        for (invalid in listOf(
            inventory(257), raw + raw, raw.replace("125.5", "-1.0"), raw.replace("125.5", "\"125.5\""),
            raw.replace("\"stale\":false", "\"stale\":false,\"stale\":true"),
            raw.replace("\"lossPercent\":100", "\"lossPercent\":101"), raw.replace("\"id\":\"a\"", "\"id\":\"home\""),
            raw.replace("\"books\"", "\"photos\""), raw.replace("photos", "../photos"),
            raw.replace("\"rx\":0", "\"rx\":-1"), raw.replace("\"lastSeen\":0,", ""),
            raw.replace("\"online\":true", "\"online\":1"), raw.replace("\"selected\":\"home\"", "\"selected\":\"missing\"")
        )) assertTrue(runCatching { GatewayParser.parse(invalid) }.isFailure)
    }

    @Test fun onlySignedGetAndCurrentBindingCanReturnAStatus(): Unit = runBlocking {
        val signed = Seoul.gatewayCall(ServiceProfile.routes).request()
        assertEquals("GET", signed.method)
        assertEquals("https://test.invalid/pulse-edge/gateway/status", signed.url.toString())
        assertNull(signed.header("Authorization"))
        assertNull(signed.header("Cookie"))
        assertNotNull(signed.header("X-Pulse-Sig"))
        assertNotEquals(signed.header("X-Pulse-Nonce"),
            Seoul.gatewayCall(ServiceProfile.routes).request().header("X-Pulse-Nonce"))
        val valid = AtomicBoolean(false)
        val hits = AtomicInteger()
        var code = 200
        var content = raw
        var switch = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            hits.incrementAndGet()
            if (switch) valid.set(false)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(code).body(content.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val link = GatewayLink({ valid.get() }) { client.newCall(signed) }
        assertEquals(GatewayIssue.UNVERIFIED, link.read())
        assertEquals(0, hits.get())
        valid.set(true)
        assertTrue(link.read() is GatewayStatus)
        switch = true
        assertEquals(GatewayIssue.UNVERIFIED, link.read())
        switch = false
        valid.set(true)
        content = " ".repeat(256 * 1024 + 1)
        assertEquals(GatewayIssue.INVALID, link.read())
        content = "private response"
        for ((http, issue) in listOf(401 to GatewayIssue.UNVERIFIED, 403 to GatewayIssue.UNVERIFIED,
            404 to GatewayIssue.UNSUPPORTED, 503 to GatewayIssue.DISABLED, 502 to GatewayIssue.OFFLINE,
            307 to GatewayIssue.INVALID)) {
            code = http
            assertEquals(issue, link.read())
        }
    }

    @Test fun changingSourceAndDisablingDevicesCancelPendingReads() {
        val sent = CountDownLatch(1)
        val release = CountDownLatch(1)
        val call = OkHttpClient.Builder().addInterceptor { chain ->
            sent.countDown()
            release.await(10, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build().newCall(Seoul.gatewayCall(ServiceProfile.routes).request())
        val source = mutableStateOf<GatewaySource>(GatewayLink({ true }) { call })
        val enabled = mutableStateOf(true)
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalParts provides if (enabled.value) setOf(Part.DEVICES) else emptySet()) {
                    GatewayPanel(source.value, {})
                }
            }
        }
        try {
            ui.waitUntil(10_000) { sent.count == 0L }
            ui.runOnIdle { source.value = GatewaySource { GatewayIssue.UNSUPPORTED } }
            await("服务器尚未提供网关状态")
            ui.waitUntil(5_000) { call.isCanceled() }
        } finally {
            release.countDown()
        }
        ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
        val started = AtomicBoolean()
        val cancelled = AtomicBoolean()
        ui.runOnIdle {
            source.value = GatewaySource {
                started.set(true)
                try { awaitCancellation() } finally { cancelled.set(true) }
            }
        }
        ui.waitUntil(5_000) { started.get() }
        ui.runOnIdle { enabled.value = false }
        ui.waitUntil(5_000) { cancelled.get() }
        ui.onNodeWithText("飞牛网关").assertDoesNotExist()
    }

    @Test fun localDevicesEntryExplainsVerificationWithoutStartingARequest() {
        val target = mutableStateOf(Destination.DEVICES)
        val local = SettingsState(localOnly = true, loaded = true)
        ui.setContent {
            ChajianTheme {
                when (target.value) {
                    Destination.DEVICES -> Monitors(local, PulseUi(), { target.value = it }, {}, {})
                    Destination.NAS -> NasDesk(local) { target.value = it }
                    else -> GatewayDesk(local) { target.value = Destination.CONNECTION }
                }
            }
        }
        ui.onNodeWithText("飞牛网关").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Destination.GATEWAY, target.value) }
        await("手机尚未通过验证")
        ui.onNodeWithContentDescription("刷新网关状态").assertDoesNotExist()
        ui.runOnIdle { target.value = Destination.DEVICES }
        ui.onNodeWithText("飞牛 NAS").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Destination.NAS, target.value) }
        ui.onNodeWithText("线路与容器").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Destination.GATEWAY, target.value) }
        await("手机尚未通过验证")
        ui.onNodeWithContentDescription("刷新网关状态").assertDoesNotExist()
        ui.onNodeWithText("打开连接设置").performClick()
        ui.runOnIdle { assertEquals(Destination.CONNECTION, target.value) }
    }

    @Test fun deviceDetailSeparatesLegacyMissingResourcesFromKnownZeros() {
        val legacy =
            Fleet.parse(
                """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":10,"memory":20}}}"""
            )
        val zeros =
            Fleet.parse(
                """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":0,"memory":0,"cores":0,"memory_gb":0,"disk":0,"disk_gb":0,"uptime":0}}}"""
            )
        val receipt = android.os.SystemClock.elapsedRealtime()
        val current = mutableStateOf(legacy.copy(receivedElapsed = receipt))
        ui.setContent {
            ChajianTheme {
                DeviceDetail(
                    SettingsState(fleet = current.value, loaded = true),
                    "seoul",
                    {},
                    ui = PulseUi(fresh = true),
                )
            }
        }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("device-detail")).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("在线", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("采样已过期", substring = true).fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("device-detail").performScrollToNode(hasText("资源明细"))
        ui.onNodeWithText("处理器").assertExists()
        ui.onNodeWithText("持续运行").performScrollTo().assertIsDisplayed()
        assertTrue(ui.onAllNodesWithText("未提供").fetchSemanticsNodes().size == 3)
        assertTrue(
            ui.onAllNodesWithText("20.0% · 总量未提供").fetchSemanticsNodes().size == 1
        )
        for (fake in listOf("0 核", "0.00 / 0.00 GiB", "0.0 / 0.0 GiB", "0 天 0 小时 0 分钟")) {
            ui.onNodeWithText(fake).assertDoesNotExist()
        }

        ui.runOnIdle { current.value = zeros.copy(receivedElapsed = receipt) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("0 核").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("0 核").assertExists()
        ui.onNodeWithText("0.00 / 0.00 GiB").assertExists()
        ui.onNodeWithText("0.0 / 0.0 GiB").assertExists()
        ui.onNodeWithText("0 天 0 小时 0 分钟").assertExists()
        assertTrue(
            ui.onAllNodesWithText("未提供").fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            ui.onAllNodesWithText("总量未提供", substring = true).fetchSemanticsNodes().isEmpty()
        )
    }

    @Test fun deviceDetailDistinguishesMeasuredTotalsFromExpiredCache() {
        val shared = InstrumentationRegistry.getInstrumentation().context.assets
            .open("monitor-sample.json").bufferedReader().use { JSONObject(it.readText()) }
        val fleet = Fleet.parse(shared.getJSONObject("phone").toString())
            .copy(receivedElapsed = android.os.SystemClock.elapsedRealtime())
        val prior = FleetWrites.failedReceipt.value
        val settings = SettingsState(fleet = fleet, loaded = true, fleetAuthEpoch = 1234)
        ui.setContent {
            ChajianTheme {
                DeviceDetail(settings, "seoul", {}, ui = PulseUi())
            }
        }
        val detail = ui.onNodeWithTag("device-detail")
        for (text in listOf("37.5%", "主机流量", "北京时间自 01-01 00:00:00 起统计",
                "2.0 GiB", "0.0 B", "8.0 GiB", "1.0 MiB")) {
            detail.performScrollToNode(hasText(text))
            ui.onNodeWithText(text).assertIsDisplayed()
        }
        try {
            ui.runOnIdle {
                FleetWrites.failedReceipt.value = FleetFailure(settings.fleetAuthEpoch, 0L, Part.revision.value,
                    fleet.now, fleet.receivedElapsed, "测试断网")
            }
            val warning = "刷新失败，以下为上次采样。"
            detail.performScrollToNode(hasText(warning))
            ui.onNodeWithText(warning).assertIsDisplayed()
        } finally {
            FleetWrites.failedReceipt.value = prior
        }
    }

    @Test fun monitorsAndWorkspaceUseServerClockInsteadOfDeviceWallClock() {
        val fleet =
            Fleet.parse(
                """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":10,"memory":20}}}"""
            )
        val page = mutableStateOf(0)
        // A card advanced the shared receipt in manual mode while the old page was away.
        val status = PulseUi(fresh = false, fleetError = "上次页面请求失败")
        val received = android.os.SystemClock.elapsedRealtime()
        val current = mutableStateOf(SettingsState(
            fleet = fleet.copy(receivedElapsed = received), loaded = true,
        ))
        ui.setContent {
            ChajianTheme {
                if (page.value == 0) {
                    Monitors(
                        current.value,
                        status,
                        {},
                        {},
                        {},
                    )
                } else {
                    CompositionLocalProvider(LocalParts provides setOf(Part.DEVICES)) {
                        Workspace(
                            current.value,
                            status,
                            {},
                        )
                    }
                }
            }
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("设备总览").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("在线").fetchSemanticsNodes().size >= 2)
        assertTrue(ui.onAllNodesWithText("采样已过期").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("上次记录").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithText("上次页面请求失败", substring = true).assertDoesNotExist()

        ui.runOnIdle { page.value = 1 }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("工作台").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("主机负载").fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("10%").fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("上次 10%", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("台在线", substring = true).fetchSemanticsNodes().isNotEmpty())

        ui.runOnIdle {
            current.value = current.value.copy(fleet = fleet.copy(
                receivedElapsed = (android.os.SystemClock.elapsedRealtime() - 61_000L).coerceAtLeast(0L),
            ))
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("主机负载").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(ui.onAllNodesWithText("上次记录").fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("主机负载").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("10%").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("台在线", substring = true).fetchSemanticsNodes().isEmpty())

        ui.runOnIdle { page.value = 0 }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("设备总览").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("上次记录").fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("在线").fetchSemanticsNodes().size == 1)
    }

    @Test fun gatewayOverviewFiltersDetailsSearchAndManualRefresh() {
        val reads = AtomicInteger()
        val source = GatewaySource {
            if (reads.incrementAndGet() == 1) GatewayParser.parse(raw) else GatewayIssue.OFFLINE
        }
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) { GatewayPanel(source, {}) }
            }
        }
        await("家庭 NAS")
        ui.onNodeWithText("自动选路").assertIsDisplayed()
        ui.onNodeWithText("当前").assertIsDisplayed()
        ui.onNodeWithText("42 ms  ·  丢包 0.5%").assertIsDisplayed()
        capture("gateway-overview")
        reveal(hasText("CPU  125.5%"))
        tap(hasText("需关注") and hasClickAction())
        reveal(hasText("books"))
        ui.onNodeWithText("photos").assertDoesNotExist()
        tap(hasText("books"))
        await("关闭详情")
        ui.onNodeWithText("512 MiB").assertExists()
        ui.onNodeWithText("1 MiB").assertExists()
        ui.onNodeWithText("2 KiB").assertExists()
        capture("gateway-container")
        ui.onNodeWithText("关闭详情").performClick()
        tap(hasContentDescription("搜索容器"))
        ui.onNodeWithTag("gateway-query").performTextInput("NOTE")
        reveal(hasText("notes"))
        ui.onNodeWithText("books").assertDoesNotExist()
        tap(hasContentDescription("关闭容器搜索"))
        assertEquals(1, reads.get())
        ui.onNodeWithContentDescription("刷新网关状态").performSemanticsAction(SemanticsActions.OnClick)
        await("暂时连不上网关")
        assertEquals(2, reads.get())
        ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
    }

    @Test fun partialAndExpiredReportsRemainExplicitAtLargeFontScale() {
        val obj = JSONObject(raw).put("selected", "").put("stale", true)
        val routes = obj.getJSONArray("routes")
        repeat(routes.length()) { routes.getJSONObject(it).put("online", false).put("rttMs", 0) }
        obj.getJSONObject("snapshot").put("total", 12)
        val source = GatewaySource { GatewayParser.parse(obj.toString()) }
        ui.setContent {
            ChajianTheme {
                BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
                    CompositionLocalProvider(LocalDensity provides Density(constraints.maxWidth / 320f, 1.45f)) {
                        GatewayPanel(source, {})
                    }
                }
            }
        }
        await("线路离线")
        ui.onNodeWithText("快照已过期", substring = true).assertIsDisplayed()
        ui.onNodeWithText("上报不完整", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("刷新网关状态").assertIsDisplayed()
        capture("gateway-partial")
        reveal(hasText("backup") and hasText("CPU  —"))
    }
}
