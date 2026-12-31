package site.litzs.pulse

import android.content.ClipData
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class MacPairingTest {
    @get:Rule val ui = createComposeRule()
    private val edge = "https://desk.example.org/pulse-edge"
    private val code = "ABCDEFGHIJKLMNOPQRST"
    private val expiry get() = System.currentTimeMillis() / 1000L + 899L
    private val supported = listOf("monitor", "usage", "unread", "netease")
    private fun strings(values: List<String>) = JSONArray().apply { values.forEach { put(it) } }
    private fun deviceJson(
        id: String = "1".repeat(16),
        grants: List<String> = listOf("monitor", "usage", "unread"),
        legacy: Boolean = false,
    ) = JSONObject().put("device", id).put("grants", strings(grants)).put("legacy", legacy)
    private fun statusJson(
        devices: List<JSONObject> = emptyList(),
        pending: Int = 0,
        expiresAt: Long = 0,
        enabled: Boolean = devices.isNotEmpty() || pending > 0,
        legacy: Boolean = devices.any { it.getBoolean("legacy") },
        pendingIds: List<String>? = null,
    ) = JSONObject().put("v", 2).put("enabled", enabled).put("expiresAt", expiresAt)
        .put("pending", pending).put("legacy", legacy).put("devices", JSONArray(devices))
        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
        .apply { if (pendingIds != null) put("pendingIds", strings(pendingIds)) }

    private val musicTitle = "网易云播放、搜歌和飞牛入库"
    private val extras = listOf("details", "processes", "ops", "nas")
    private val allGrants = supported + extras + "flow"
    private fun suggestion() = statusJson().put("extraSupported", strings(extras))
        .put("sampleSupported", strings(listOf("flow"))).put("pairDefaults", strings(allGrants))
        .put("pairMusic", true).put("bookRequests", true)
    private fun receipt(request: JSONObject) = statusJson().put("extraSupported", strings(extras))
        .put("sampleSupported", strings(listOf("flow"))).put("grants", request.getJSONArray("grants"))
        .put("code", code).put("expiresAt", expiry).put("ticketId", "a".repeat(32))
        .put("bookRequests", true).apply {
            if (request.has("pairMusic")) put("pairMusic", request.get("pairMusic"))
            if (request.has("booksOnly")) put("booksOnly", request.get("booksOnly"))
        }

    @Test fun suggestedGrantsAreBoundedByThisGatewaysAdvertisedSetsAndDependencies(): Unit = runBlocking {
        val offer = MacLink(edge) { suggestion().toString() }.request(MacAction.STATUS)
        assertEquals(MacGrant.entries.toSet(), offer.pairDefaults)
        assertTrue(offer.pairMusic)
        assertFalse(offer.issuedMusic)
        val old = MacLink(edge) { statusJson().toString() }.request(MacAction.STATUS)
        assertTrue(old.pairDefaults.isEmpty())
        assertFalse(old.pairMusic)
        val invalid = listOf(
            suggestion().put("pairDefaults", "monitor"),
            suggestion().put("pairDefaults", strings(listOf("monitor", "monitor"))),
            suggestion().put("pairDefaults", strings(listOf("nodes"))),
            suggestion().put("pairDefaults", strings(listOf("flow"))),
            suggestion().put("pairDefaults", strings(listOf("details", "usage"))),
            suggestion().put("pairDefaults", strings(listOf("processes"))),
            statusJson().put("pairDefaults", strings(listOf("ops"))),
            suggestion().put("unsupported", strings(listOf("usage"))),
            statusJson().put("pairMusic", true).put("unsupported", strings(listOf("netease"))),
            statusJson().put("pairMusic", true).put("supported", strings(listOf("usage"))),
            suggestion().put("pairMusic", 1), suggestion().put("pairMusic", "true"),
            suggestion().put("pairMusic", JSONObject.NULL),
        )
        for (reply in invalid) {
            assertTrue(runCatching { MacLink(edge) { reply.toString() }.request(MacAction.STATUS) }
                .exceptionOrNull() is MacLinkFailure)
        }
    }

    @Test fun musicNeedsAnExplicitStatusAndAnExactIssueReceiptWithoutExpandedGrants(): Unit = runBlocking {
        val read = setOf(MacGrant.NETEASE)
        val requests = mutableListOf<JSONObject>()
        var advertised = true
        var adapt: (JSONObject) -> Unit = {}
        val link = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            requests.add(body)
            when (body.getString("action")) {
                "status" -> (if (advertised) suggestion() else statusJson()).toString()
                "issue" -> receipt(body).also(adapt).toString()
                else -> error("unexpected operation")
            }
        }
        assertTrue(runCatching { link.request(MacAction.ISSUE, read, pairMusic = true) }.isFailure)
        assertTrue(requests.isEmpty())
        link.request(MacAction.STATUS)
        assertTrue(runCatching { link.request(MacAction.STATUS, pairMusic = true) }.isFailure)
        assertTrue(runCatching { link.request(MacAction.ISSUE, setOf(MacGrant.USAGE), pairMusic = true) }.isFailure)
        assertTrue(runCatching { link.request(MacAction.ISSUE, booksOnly = true, pairMusic = true) }.isFailure)
        assertEquals(1, requests.size)
        for (value in listOf(null, false, "true", 1, JSONObject.NULL)) {
            adapt = { it.put("pairMusic", value) }
            assertTrue(runCatching { link.request(MacAction.ISSUE, read, pairMusic = true) }
                .exceptionOrNull() is MacLinkFailure)
        }
        adapt = { it.put("extraGrants", strings(listOf("nas"))) }
        assertTrue(runCatching { link.request(MacAction.ISSUE, read, pairMusic = true) }
            .exceptionOrNull() is MacLinkFailure)
        adapt = { it.put("pairMusic", true) }
        assertTrue(runCatching { link.request(MacAction.ISSUE, read) }.exceptionOrNull() is MacLinkFailure)
        assertFalse(requests.last().has("pairMusic"))
        assertTrue(runCatching { link.request(MacAction.ISSUE, booksOnly = true) }
            .exceptionOrNull() is MacLinkFailure)
        adapt = {}
        val issued = link.request(MacAction.ISSUE, read, pairMusic = true)
        assertTrue(issued.issuedMusic)
        assertFalse(issued.pairMusic)
        val latest = link.request(MacAction.STATUS)
        assertFalse(requests.last().has("pairMusic"))
        assertTrue(macCheckTicket(issued, MacStatus(false, expiry, pending = 1,
            pendingIds = setOf(requireNotNull(issued.ticketId)), pairMusic = latest.pairMusic)).status.issuedMusic)
        advertised = false
        link.request(MacAction.STATUS)
        val count = requests.size
        assertTrue(runCatching { link.request(MacAction.ISSUE, read, pairMusic = true) }.isFailure)
        assertEquals(count, requests.size)
    }

    @Test fun initialSuggestionsNeedUserIssueAndCancellationTargetsOnlyThisTicket() {
        val operations = mutableListOf<JSONObject>()
        val link = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            operations += body
            when (body.getString("action")) {
                "status" -> suggestion().toString()
                "issue" -> receipt(body).toString()
                "cancel" -> JSONObject().put("v", 2).put("cancelled", 1).toString()
                else -> error("unexpected operation")
            }
        }
        ui.setContent { ChajianTheme { MacPairingDialog(link, {}) } }
        ui.waitUntil(8000) { ui.onAllNodesWithText(musicTitle).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("生成配对码").assertIsNotEnabled()
        ui.onNodeWithText("网易云读取").assertIsOff()
        ui.onNodeWithText(musicTitle).assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText("采用建议范围").performScrollTo().performClick()
        ui.onNodeWithText("网易云读取").assertIsOn()
        ui.onNodeWithText(musicTitle).performScrollTo().assertIsOff().assertIsEnabled().performClick()
        ui.onNodeWithText(musicTitle).performScrollTo().assertIsOn()
        ui.runOnIdle {
            assertEquals("status", operations.single().getString("action"))
            assertEquals(2, operations.single().length())
        }
        ui.onNodeWithText("生成配对码").performScrollTo().assertIsEnabled().performClick()
        ui.waitUntil(8000) {
            ui.onAllNodesWithText("已确认本次授权包含播放、搜歌和飞牛入库。").fetchSemanticsNodes().isNotEmpty()
        }
        ui.runOnIdle {
            val issue = operations.single { it.getString("action") == "issue" }
            assertEquals(4, issue.length())
            assertEquals(true, issue.get("pairMusic"))
            assertEquals(strings(MacGrant.entries.map { it.wire }).toString(), issue.getJSONArray("grants").toString())
        }
        ui.onNodeWithText("作废配对码").performScrollTo().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("生成配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle {
            val cancel = operations.single { it.getString("action") == "cancel" }
            assertEquals("a".repeat(32), cancel.getString("ticketId"))
            assertFalse(cancel.has("pairMusic"))
        }
    }

    @Test fun editedSuggestionsStayOffAcrossRefreshAndBooksOnlySendsNoMusicOrReadGrant() {
        val issued = mutableListOf<JSONObject>()
        val link = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            assertFalse(body.has("pairMusic"))
            when (body.getString("action")) {
                "status" -> suggestion().toString()
                "issue" -> { issued += body; receipt(body).toString() }
                "cancel" -> JSONObject().put("v", 2).put("cancelled", 1).toString()
                else -> error("unexpected operation")
            }
        }
        ui.setContent { ChajianTheme { MacPairingDialog(link, {}) } }
        ui.waitUntil(8000) { ui.onAllNodesWithText(musicTitle).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("生成配对码").assertIsNotEnabled()
        ui.onNodeWithText("网易云读取").assertIsOff()
        ui.onNodeWithText(musicTitle).assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText("采用建议范围").performScrollTo().performClick()
        ui.onNodeWithText("网易云读取").assertIsOn()
        ui.onNodeWithText(musicTitle).performScrollTo().assertIsOff().assertIsEnabled().performClick()
        ui.onNodeWithText(musicTitle).performScrollTo().assertIsOn().performClick()
        ui.onNodeWithText("刷新授权状态").performScrollTo().performClick()
        ui.onNodeWithText(musicTitle).assertIsOff()
        ui.onNodeWithText("网易云读取").performScrollTo().performClick()
        ui.onNodeWithText(musicTitle).assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText("网易云读取").performClick()
        ui.onNodeWithText(musicTitle).assertIsOff().assertIsEnabled()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("作废配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("作废配对码").performScrollTo().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("生成配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("清空选择").performScrollTo().performClick()
        ui.onNodeWithText("刷新授权状态").performScrollTo().performClick()
        ui.onNodeWithText("生成配对码").assertIsNotEnabled()
        ui.onNodeWithText("只申请书籍").performScrollTo().performClick()
        ui.onNodeWithText(musicTitle).assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("只申请书籍，原书仍需单独批准").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle {
            assertEquals(2, issued.size)
            assertTrue(issued.first().getJSONArray("grants").toString().contains("netease"))
            assertEquals(0, issued.last().getJSONArray("grants").length())
            assertEquals(true, issued.last().get("booksOnly"))
        }
    }

    @Test fun unpairedPhoneStillShowsEntryButCannotIssueCodes() {
        val settings = SettingsState()
        assertNull(MacLink.from(settings))
        var host: View? = null
        ui.setContent {
            val view = LocalView.current
            SideEffect { host = view }
            ChajianTheme { Box(Modifier.systemBarsPadding()) { MacPairingEntry(settings) } }
        }
        // The standalone fixture needs the same insets as Settings. Send exactly one tap
        // after the activity is focused, then wait for the separate dialog window.
        ui.waitUntil(5_000) {
            ui.runOnUiThread { host?.let { it.isShown && it.hasWindowFocus() } == true }
        }
        ui.onNodeWithText("连接设备").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            .performTouchInput { click(center) }
        val pairingHint = "请先在账号设置中选择「连接自己的服务器」。"
        val hint = ui.onNode(hasText(pairingHint) and hasAnyAncestor(isDialog()))
        ui.waitUntil(5_000) { hint.isDisplayed() }
        hint.assertIsDisplayed()
        ui.onNodeWithText("返回账号设置").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        ui.onNodeWithText("扫一扫").assertDoesNotExist()
        ui.onNodeWithText("手动配对码").assertDoesNotExist()
        ui.onNodeWithText("生成配对码").assertDoesNotExist()
        ui.onNodeWithText("完成").assertIsDisplayed().assertIsEnabled().performClick()
        ui.waitUntil(5_000) {
            ui.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithText(pairingHint).assertDoesNotExist()
        ui.onNodeWithText("连接设备").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "请先连接自己的服务器"))
    }

    private fun scanExample(
        events: MutableList<DeviceQrDecision>,
        platform: String = "windows",
        ttl: Int = 120,
        beforeApproval: suspend () -> Unit = {},
    ) {
        val manual = MacLink(edge) { error("QR must never issue or replace a manual code") }
        val offered = setOf(MacGrant.MONITOR, MacGrant.DETAILS, MacGrant.UNREAD, MacGrant.NETEASE)
        var queries = 0
        val qr = DeviceQrLink(
            now = SystemClock::elapsedRealtime, enabled = { true }, owner = {},
            status = {
                if (++queries > 1) beforeApproval()
                MacStatus(false, 0, supported = offered, bookRequests = true,
                    pairDefaults = offered, pairMusic = true)
            },
        ) { request ->
            events += request
            when (request.action) {
                "scan" -> DeviceQrReply("scanned", request.id, platform, "012345", ttl)
                "approve" -> DeviceQrReply("approved", request.id, grants = request.grants.map { it.wire },
                    booksOnly = true.takeIf { request.booksOnly })
                "deny" -> DeviceQrReply("denied", request.id)
                else -> error("unexpected QR action")
            }
        }
        ui.setContent {
            ChajianTheme {
                DeviceConnection(manual, qr, close = {}) { _, read ->
                    Button({
                        val raw = "litz-device:1:" + "b".repeat(32)
                        assertFalse(read(edge))
                        assertFalse(read(code))
                        assertTrue(read(raw))
                        assertFalse(read(raw))
                    }) { Text("读取合成二维码") }
                }
            }
        }
        ui.onNodeWithText("扫一扫").performClick()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithText("读取合成二维码").performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("确认登录").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun qrScanShowsLeadingZeroAndOnlyApprovesTheFinalSelection() {
        val events = mutableListOf<DeviceQrDecision>()
        scanExample(events)
        ui.onNodeWithText("请核对 Windows 上的六位数字").assertIsDisplayed()
        ui.onNodeWithText("012345").assertIsDisplayed()
        ui.onNodeWithText("确认登录").assertIsNotEnabled()
        ui.onNodeWithText("网易云读取").assertIsOff()
        ui.onNodeWithText("只申请书籍").assertIsOff()
        ui.onNodeWithText("采用建议范围").assertDoesNotExist()
        ui.onNodeWithText(musicTitle).assertDoesNotExist()
        ui.onNodeWithText("生成配对码").assertDoesNotExist()
        ui.onNodeWithText("设备负载").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithText("设备资源与趋势").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("设备资源与趋势").assertDoesNotExist()
        ui.onNodeWithText("确认登录").assertIsNotEnabled()
        ui.onNodeWithText("RSS 未读").performScrollTo().performClick()
        ui.onNodeWithText("只申请书籍").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(listOf("scan"), events.map { it.action }) }
        ui.onNodeWithText("确认登录").assertIsEnabled().performClick()
        ui.onNodeWithText("已确认登录").assertIsDisplayed()
        ui.onNodeWithText("012345").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf("scan", "approve"), events.map { it.action })
            assertEquals(setOf(MacGrant.UNREAD), events.last().grants)
            assertFalse(events.last().booksOnly)
            assertEquals(events.first().id, events.last().id)
        }
    }

    @Test fun qrBooksOnlyKeepsReadGrantsEmpty() {
        val events = mutableListOf<DeviceQrDecision>()
        scanExample(events, platform = "macos")
        ui.onNodeWithText("请核对 Mac 上的六位数字").assertIsDisplayed()
        ui.onNodeWithText("只申请书籍").performScrollTo().performClick()
        ui.onNodeWithText("设备负载").assertIsNotEnabled()
        ui.onNodeWithText("网易云读取").assertIsNotEnabled()
        ui.onNodeWithText("确认登录").assertIsEnabled().performClick()
        ui.onNodeWithText("已确认登录").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf("scan", "approve"), events.map { it.action })
            assertTrue(events.last().grants.isEmpty())
            assertTrue(events.last().booksOnly)
        }
    }

    @Test fun qrCancellationDeniesInsteadOfApprovingTheSelection() {
        val events = mutableListOf<DeviceQrDecision>()
        scanExample(events)
        ui.onNodeWithText("RSS 未读").performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("已取消登录").assertIsDisplayed()
        ui.onNodeWithText("重新扫码").assertIsEnabled()
        ui.onNodeWithText("012345").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf("scan", "deny"), events.map { it.action })
            assertTrue(events.last().grants.isEmpty())
        }
    }

    @Test fun expiredQrDropsApprovalAndOffersRescan() {
        val events = mutableListOf<DeviceQrDecision>()
        scanExample(events, ttl = 2)
        ui.waitUntil(8_000) { ui.onAllNodesWithText("二维码已过期").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("确认登录").assertDoesNotExist()
        ui.onNodeWithText("012345").assertDoesNotExist()
        ui.onNodeWithText("重新扫码").assertIsEnabled()
        ui.runOnIdle { assertEquals(listOf("scan"), events.map { it.action }) }
    }

    @Test fun stopWaitingCancelsTheCheckBeforeSubmittingAConfirmation() {
        val events = mutableListOf<DeviceQrDecision>()
        val cancelled = CompletableDeferred<Unit>()
        scanExample(events) {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        ui.onNodeWithText("RSS 未读").performScrollTo().performClick()
        ui.onNodeWithText("确认登录").performClick()
        ui.onNodeWithText("停止等待").performClick()
        ui.onNodeWithText("未确认操作结果").assertIsDisplayed()
        ui.onNodeWithText("已授权设备").assertIsEnabled()
        ui.runOnIdle {
            assertTrue(cancelled.isCompleted)
            assertEquals(listOf("scan"), events.map { it.action })
        }
    }

    @Test fun manualOffersCannotRestoreDisabledModules() {
        val requests = mutableListOf<JSONObject>()
        val link = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            requests += body
            when (body.getString("action")) {
                "status" -> suggestion().toString()
                "issue" -> receipt(body).toString()
                else -> error("unexpected operation")
            }
        }
        ui.setContent {
            ChajianTheme { MacPairingDialog(link, {}, enabledGrants = setOf(MacGrant.UNREAD)) }
        }
        ui.onNodeWithText("采用建议范围").assertDoesNotExist()
        ui.onNodeWithText("网易云读取").assertDoesNotExist()
        ui.onNodeWithText("设备负载").assertDoesNotExist()
        ui.onNodeWithText("RSS 未读").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.onNodeWithText("本次邀请授权：RSS 未读").assertExists()
        ui.runOnIdle {
            val issue = requests.single { it.getString("action") == "issue" }
            assertEquals(strings(listOf("unread")).toString(), issue.getJSONArray("grants").toString())
            assertFalse(issue.has("pairMusic"))
        }
    }

    @Test fun codeIsExplicitlyCopiedThenCancelledWithoutRevokingCurrentMac() {
        val actions = mutableListOf<String>()
        val issuedId = "b".repeat(32)
        val endpoint = MacLink(edge) { body ->
            val obj = JSONObject(body)
            assertEquals(2, obj.getInt("v"))
            val name = obj.getString("action")
            actions.add(name)
            when (name) {
                "status" -> statusJson(listOf(deviceJson())).toString()
                "issue" -> {
                    val asked = (0 until obj.getJSONArray("grants").length())
                        .map { obj.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2).put("code", code).put("expiresAt", expiry)
                        .put("ticketId", issuedId)
                        .put("grants", strings(asked)).put("supported", strings(supported))
                        .put("unsupported", strings(listOf("nodes"))).toString()
                }
                "cancel" -> {
                    assertEquals(issuedId, obj.getString("ticketId"))
                    JSONObject().put("v", 2).put("cancelled", 1).toString()
                }
                "revoke" -> JSONObject().put("v", 2)
                    .put("device", obj.getString("device")).put("revoked", true).toString()
                else -> error("unexpected action $name")
            }
        }
        var clip: ClipData? = null
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, { clip = it }) } }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("已授权一台电脑").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { assertNull(clip) }
        ui.onNodeWithText("复制地址和配对码").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(edge + "\nABCD-EFGH-IJKL-MNOP-QRST", clip!!.getItemAt(0).text.toString())
            assertTrue(clip!!.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        }
        ui.onNodeWithText("作废配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("已授权一台电脑").assertExists()
        ui.onNodeWithText("撤销此设备").assertDoesNotExist()
        ui.onNodeWithText("已授权一台电脑").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("status", "issue", "cancel"), actions) }
        ui.onNodeWithText("撤销此设备").performScrollTo().performClick()
        ui.onNodeWithText("保留连接").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("status", "issue", "cancel"), actions) }
        ui.onNodeWithText("撤销此设备").performScrollTo().performClick()
        ui.onNodeWithText("确认撤销").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("已撤销：" + "1".repeat(16)).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("撤销此设备").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf("status", "issue", "cancel", "revoke"), actions) }
    }

    @Test fun uncertainWriteNeverReissuesAndReopeningNeverRecoversPlaintext() {
        val open = mutableStateOf(true)
        var requests = 0
        val endpoint = MacLink(edge) {
            requests++
            if (requests == 2) throw java.io.IOException(code)
            if (requests == 1) statusJson().toString()
            else statusJson(pending = 1, expiresAt = expiry).toString()
        }
        ui.setContent {
            ChajianTheme {
                if (open.value) MacPairingDialog(endpoint, { open.value = false })
            }
        }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("生成配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("重新查询").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(code, substring = true).assertDoesNotExist()
        ui.runOnIdle { assertEquals(2, requests) }
        ui.onNodeWithText("完成").assertIsDisplayed().performClick()
        ui.runOnIdle { open.value = true }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("重新生成配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("复制地址和配对码").assertDoesNotExist()
        ui.runOnIdle { assertEquals(3, requests) }
    }

    @Test fun addressesStatusAndCodesAreValidatedBeforeDisplay() {
        for (invalid in listOf("http://desk.example.org", edge + "?secret=1", "https://x@y.example.org")) {
            assertTrue(runCatching { MacLink(invalid) { "{}" } }.isFailure)
        }
        runBlocking {
            var count = 0
            val custom = MacLink("https://desk.example.org/other/pulse-edge") {
                count++
                statusJson().toString()
            }
            assertTrue(runCatching { custom.request(MacAction.ISSUE) }.isFailure)
            assertEquals(0, count)
            assertFalse(custom.request(MacAction.STATUS).enabled)
            assertEquals(1, count)
            fun issueEndpoint(value: String, ends: Long, returned: List<String>? = null) =
                MacLink(edge) { raw ->
                    val body = JSONObject(raw)
                    val asked = (0 until body.getJSONArray("grants").length())
                        .map { body.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2).put("code", value).put("expiresAt", ends)
                        .put("grants", strings(returned ?: asked))
                        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                        .toString()
                }
            for (bad in listOf(code + "A", "0".repeat(20), code.lowercase(), "abc\ndef")) {
                assertTrue(runCatching {
                    issueEndpoint(bad, expiry).request(MacAction.ISSUE, setOf(MacGrant.MONITOR))
                }.isFailure)
            }
            assertTrue(runCatching { issueEndpoint(code, 1L).request(MacAction.ISSUE, setOf(MacGrant.MONITOR)) }.isFailure)
            val issued = issueEndpoint(code, expiry).request(
                MacAction.ISSUE, setOf(MacGrant.MONITOR, MacGrant.USAGE),
            )
            assertFalse(issued.toString().contains(code))
            assertEquals(code, issued.code)
            assertEquals(setOf(MacGrant.MONITOR, MacGrant.USAGE), issued.grants)
            assertTrue(runCatching {
                issueEndpoint(code, expiry, listOf("monitor")).request(MacAction.ISSUE, setOf(MacGrant.USAGE))
            }.isFailure)
            val old = MacLink(edge) {
                JSONObject().put("enabled", false).put("expiresAt", 0).toString()
            }
            val failure = runCatching { old.request(MacAction.STATUS) }.exceptionOrNull()
            assertTrue(failure is MacLinkFailure)
            assertTrue((failure as MacLinkFailure).hint.contains("不支持按设备选择授权"))
            val status = MacLink(edge) {
                statusJson(
                    listOf(
                        deviceJson(),
                        deviceJson("2".repeat(16), listOf("monitor"), legacy = true),
                        deviceJson("legacy", listOf("monitor", "usage", "unread"), legacy = true),
                    ),
                ).toString()
            }.request(MacAction.STATUS)
            assertEquals(3, status.devices.size)
            assertEquals(setOf(MacGrant.MONITOR, MacGrant.USAGE, MacGrant.UNREAD), status.devices[0].grants)
            assertTrue(status.devices[1].legacy)
            val revoked = MacLink(edge) { raw ->
                JSONObject().put("v", 2).put("device", JSONObject(raw).getString("device"))
                    .put("revoked", true).toString()
            }
            assertEquals(true, revoked.request(MacAction.REVOKE, device = "1".repeat(16)).revoked)
        }
    }

    @Test fun desktopExtensionsAreOptInAndMergeWithTheOriginalDeviceList() {
        val extras = listOf("details", "processes", "ops", "nas")
        val row = deviceJson(grants = listOf("monitor")).put("extraGrants", strings(extras))
        runBlocking {
            val old = MacLink(edge) { statusJson().toString() }.request(MacAction.STATUS)
            assertFalse(MacGrant.OPS in old.supported)
            val updated = MacLink(edge) {
                statusJson(listOf(row)).put("extraSupported", strings(extras)).toString()
            }.request(MacAction.STATUS)
            assertTrue(MacGrant.OPS in updated.supported)
            assertEquals(setOf(MacGrant.MONITOR, MacGrant.DETAILS, MacGrant.PROCESSES,
                MacGrant.OPS, MacGrant.NAS), updated.devices.single().grants)
        }
    }

    @Test fun bookOnlyIsOptInAndNeverRequestsAReadGrant() {
        val issued = mutableListOf<JSONObject>()
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            val reply = statusJson().put("bookRequests", true)
            if (body.getString("action") == "issue") {
                issued += body
                reply.put("booksOnly", true).put("grants", JSONArray())
                    .put("code", code).put("expiresAt", expiry)
            }
            reply.toString()
        }
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}) } }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("只申请书籍").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("生成配对码").assertIsNotEnabled()
        ui.onNodeWithText("只申请书籍").performScrollTo().performClick()
        ui.onNodeWithText("设备负载").assertIsNotEnabled()
        ui.onNodeWithText("网易云读取").assertIsNotEnabled()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, issued.single().getJSONArray("grants").length())
        assertEquals(true, issued.single().get("booksOnly"))
    }

    @Test fun oldOrMismatchedBookOnlyReceiptsCannotReplaceAConnection() = runBlocking {
        val old = MacLink(edge) { statusJson().toString() }
        assertFalse(old.request(MacAction.STATUS).bookRequests)
        val mixed = MacLink(edge) { error("mixed grants should be rejected locally") }
        assertTrue(runCatching { mixed.request(MacAction.ISSUE) }.exceptionOrNull() is IllegalArgumentException)
        val disabled = MacLink(edge, canRequestBooks = false) { statusJson().put("bookRequests", true).toString() }
        assertFalse(disabled.request(MacAction.STATUS).bookRequests)
        assertTrue(runCatching {
            mixed.request(MacAction.ISSUE, setOf(MacGrant.MONITOR), booksOnly = true)
        }.exceptionOrNull() is IllegalArgumentException)
        for (variant in listOf("old", "malformed", "missing", "expanded", "extension")) {
            val link = MacLink(edge) {
                val result = statusJson().put("expiresAt", expiry).put("code", code)
                    .put("grants", if (variant == "expanded") strings(listOf("monitor")) else JSONArray())
                if (variant == "extension") result.put("extraGrants", strings(listOf("nas")))
                if (variant != "old") result.put("bookRequests", true)
                if (variant != "missing") result.put("booksOnly", if (variant == "malformed") 1 else true)
                result.toString()
            }
            assertTrue(runCatching { link.request(MacAction.ISSUE, booksOnly = true) }
                .exceptionOrNull() is MacLinkFailure)
        }
    }

    @Test fun flowNeedsAnExplicitCapabilityAndAMonitorGrant() {
        runBlocking {
            val old = MacLink(edge) { statusJson().toString() }.request(MacAction.STATUS)
            assertFalse(MacGrant.FLOW in old.supported)
            val flow = strings(listOf("flow"))
            fun status(row: JSONObject) = MacLink(edge) {
                statusJson(listOf(row.put("sampleGrants", flow))).put("sampleSupported", flow).toString()
            }
            val valid = status(deviceJson(grants = listOf("monitor"))).request(MacAction.STATUS)
            assertEquals(setOf(MacGrant.MONITOR, MacGrant.FLOW), valid.devices.single().grants)
            assertTrue("nodes" in valid.unsupported)
            for (row in listOf(deviceJson(grants = listOf("usage")), deviceJson(legacy = true))) {
                assertTrue(runCatching { status(row).request(MacAction.STATUS) }
                    .exceptionOrNull() is MacLinkFailure)
            }
            val endpoint = MacLink(edge) { raw ->
                val requested = JSONObject(raw).getJSONArray("grants")
                assertEquals(listOf("monitor", "flow"), List(requested.length()) { requested.getString(it) })
                statusJson().put("code", code).put("expiresAt", expiry).put("grants", requested)
                    .put("sampleSupported", flow).toString()
            }
            assertTrue(runCatching { endpoint.request(MacAction.ISSUE, setOf(MacGrant.FLOW)) }
                .exceptionOrNull() is IllegalArgumentException)
            val grants = setOf(MacGrant.MONITOR, MacGrant.FLOW)
            assertEquals(grants, endpoint.request(MacAction.ISSUE, grants).grants)
        }
    }

    @Test fun grantSelectionIsExplicitAndServerMismatchIsRejected() {
        val bodies = mutableListOf<JSONObject>()
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            bodies += body
            when (body.getString("action")) {
                "status" -> statusJson().toString()
                "issue" -> JSONObject().put("v", 2).put("code", code).put("expiresAt", expiry)
                    .put("grants", body.getJSONArray("grants"))
                    .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                    .toString()
                else -> error("unexpected")
            }
        }
        var clip: ClipData? = null
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, { clip = it }) } }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("生成配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("AI 额度").performScrollTo().performClick()
        ui.onNodeWithText("RSS 未读").performScrollTo().performClick()
        ui.onNodeWithText("网易云读取").performScrollTo().performClick()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty() }
        val issue = bodies.single { it.getString("action") == "issue" }
        val asked = (0 until issue.getJSONArray("grants").length())
            .map { issue.getJSONArray("grants").getString(it) }
        assertFalse(asked.contains("monitor"))
        assertTrue(asked.contains("netease"))
        assertTrue(asked.contains("usage"))
        assertTrue(asked.contains("unread"))
    }

    @Test fun ticketStatusAndIssueRequireStrictIdsIntegersAndBounds() = runBlocking {
        val ids = (0 until 32).map { "%032x".format(it + 1) }
        val pending = statusJson(pending = 49).put("pendingIds", strings(ids))
        val parsed = MacLink(edge) { pending.toString() }.request(MacAction.STATUS)
        assertEquals(49, parsed.pending)
        assertEquals(ids.toSet(), parsed.pendingIds)
        assertNull(MacLink(edge) { statusJson(pending = 1).toString() }
            .request(MacAction.STATUS).pendingIds)
        for (bad in listOf(
            statusJson(pending = 50),
            statusJson(pending = -1),
            statusJson(pending = 1).put("pending", 1.5),
            statusJson(pending = 1).put("pending", true),
            statusJson(pending = 1).put("expiresAt", 1.5),
            statusJson(pending = 1).put("pendingIds", "not-an-array"),
            statusJson(pending = 2, pendingIds = listOf("a".repeat(31))),
            statusJson(pending = 2, pendingIds = listOf("A".repeat(32))),
            statusJson(pending = 2, pendingIds = listOf("a".repeat(32), "a".repeat(32))),
            statusJson(pending = 1, pendingIds = listOf("a".repeat(32), "b".repeat(32))),
            statusJson(pending = 33, pendingIds = ids + "f".repeat(32)),
        )) {
            assertTrue("bad status must fail: $bad",
                runCatching { MacLink(edge) { bad.toString() }.request(MacAction.STATUS) }.isFailure)
        }

        fun issueReply(ticket: Any?, include: Boolean = true): JSONObject =
            JSONObject().put("v", 2).put("code", code).put("expiresAt", expiry)
                .put("grants", strings(listOf("monitor")))
                .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                .apply { if (include) put("ticketId", ticket) }
        val ticket = "a".repeat(32)
        val issued = MacLink(edge) { issueReply(ticket).toString() }
            .request(MacAction.ISSUE, setOf(MacGrant.MONITOR))
        assertEquals(ticket, issued.ticketId)
        assertNull(MacLink(edge) { issueReply(null, include = false).toString() }
            .request(MacAction.ISSUE, setOf(MacGrant.MONITOR)).ticketId)
        for (bad in listOf(
            "a".repeat(31), "A".repeat(32), "a".repeat(33), "a".repeat(64),
            code, 123,
        )) {
            assertTrue("bad issue ticketId must fail: $bad",
                runCatching {
                    MacLink(edge) { issueReply(bad).toString() }
                        .request(MacAction.ISSUE, setOf(MacGrant.MONITOR))
                }.isFailure)
        }

        val bodies = mutableListOf<JSONObject>()
        val link = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            bodies += body
            when (body.getString("action")) {
                "issue" -> issueReply(ticket).toString()
                "cancel" -> JSONObject().put("v", 2).put("cancelled", 1).toString()
                else -> error("unexpected ${body.getString("action")}")
            }
        }
        link.request(MacAction.ISSUE, setOf(MacGrant.MONITOR))
        link.request(MacAction.ISSUE, setOf(MacGrant.MONITOR), replaceId = ticket)
        val targeted = link.request(MacAction.CANCEL, ticketId = ticket)
        val legacy = link.request(MacAction.CANCEL)
        assertEquals(1, targeted.cancelled ?: -1)
        assertEquals(1, legacy.cancelled ?: -1)
        assertFalse(bodies[0].has("replaceId"))
        assertEquals(ticket, bodies[1].getString("replaceId"))
        assertEquals(ticket, bodies[2].getString("ticketId"))
        assertFalse(bodies[3].has("ticketId"))
        assertTrue(runCatching { link.request(MacAction.ISSUE, replaceId = "short") }.isFailure)
        assertTrue(runCatching { link.request(MacAction.CANCEL, ticketId = "A".repeat(32)) }.isFailure)
        assertTrue(runCatching { link.request(MacAction.STATUS, ticketId = ticket) }.isFailure)

        for (bad in listOf<Any>(
            true, false, 1.5, -1, 49, "1", JSONObject.NULL,
        )) {
            assertTrue("non-real or out-of-range cancel must fail: $bad",
                runCatching {
                    MacLink(edge) {
                        JSONObject().put("v", 2).put("cancelled", bad).toString()
                    }.request(MacAction.CANCEL)
                }.isFailure)
        }
        assertEquals(0, MacLink(edge) {
            JSONObject().put("v", 2).put("cancelled", 0).toString()
        }.request(MacAction.CANCEL).cancelled ?: -1)
        assertEquals(48, MacLink(edge) {
            JSONObject().put("v", 2).put("cancelled", 48).toString()
        }.request(MacAction.CANCEL).cancelled ?: -1)

        val newTicket = "b".repeat(32)
        val otherTicket = "c".repeat(32)
        val active = MacStatus(true, expiry, code = code, ticketId = ticket)
        assertEquals(MacTicketOutcome.PENDING, macTicketOutcome(
            active, MacStatus(true, expiry, pending = 1, pendingIds = setOf(ticket)),
        ))
        assertEquals(MacTicketOutcome.GONE, macTicketOutcome(
            active, MacStatus(true, expiry, pending = 1, pendingIds = setOf(otherTicket)),
        ))
        assertEquals(MacTicketOutcome.UNKNOWN, macTicketOutcome(
            active, MacStatus(false, expiry, pending = 1),
        ))
        val issuedExpiry = expiry
        val legacyTicket = MacStatus(false, issuedExpiry, code = code)
        assertEquals(MacTicketOutcome.PENDING, macTicketOutcome(
            legacyTicket, MacStatus(true, issuedExpiry, pending = 1),
        ))
        assertEquals(MacTicketOutcome.UNKNOWN, macTicketOutcome(
            legacyTicket, MacStatus(true, issuedExpiry, pending = 2),
        ))
        assertEquals(MacTicketOutcome.GONE, macTicketOutcome(
            legacyTicket, MacStatus(false, 0, pending = 0),
        ))
        assertEquals(MacTicketOutcome.PENDING, macTicketOutcome(
            MacStatus(false, expiry, code = code, ticketId = ticket),
            MacStatus(true, expiry, pending = 2,
                pendingIds = setOf(ticket, otherTicket)),
        ))
        val checkedExpiry = expiry
        val checkedGrants: Set<MacGrant> = setOf(MacGrant.MONITOR)
        val checked = MacStatus(
            true, checkedExpiry, code = code, grants = checkedGrants, ticketId = ticket,
        )
        val stillThere = macCheckTicket(
            checked,
            MacStatus(true, checkedExpiry,
                devices = listOf(MacDevice("2".repeat(16), setOf(MacGrant.UNREAD), false)),
                pending = 2, pendingIds = setOf(ticket, otherTicket)),
        )
        assertEquals(MacTicketOutcome.PENDING, stillThere.outcome)
        assertEquals(code, stillThere.status.code)
        assertEquals(ticket, stillThere.status.ticketId)
        assertEquals(checkedGrants, stillThere.status.grants)
        assertEquals(checkedExpiry, stillThere.status.expiresAt)
        assertEquals(setOf(ticket, otherTicket), stillThere.status.pendingIds)
        val gone = macCheckTicket(
            checked,
            MacStatus(true, checkedExpiry, pending = 1, pendingIds = setOf(otherTicket)),
        )
        assertEquals(MacTicketOutcome.GONE, gone.outcome)
        assertNull(gone.status.code)
        assertNull(gone.status.ticketId)
        assertEquals(setOf(otherTicket), gone.status.pendingIds)
        val unknown = macCheckTicket(
            MacStatus(false, checkedExpiry, code = code),
            MacStatus(true, checkedExpiry, pending = 2),
        )
        assertEquals(MacTicketOutcome.UNKNOWN, unknown.outcome)
        assertEquals(code, unknown.status.code)
        assertNull(unknown.status.ticketId)
        assertEquals(2, unknown.status.pending)
        assertNull(MacStatus(false, 0).ticketId)
        assertNotEquals(newTicket, otherTicket)
    }

    @Test fun reissueReplacesCurrentTicketAndCancelTargetsOnlyIt() {
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        val other = "c".repeat(32)
        val firstCode = code
        val secondCode = "QRSTABCDEFGHIJKLMNOP"
        val expires = expiry
        val deviceId = "1".repeat(16)
        val pending: MutableSet<String> = mutableSetOf(other)
        val bodies = mutableListOf<JSONObject>()
        val statusRequests = AtomicInteger(0)
        var devicePresent = true
        val open = mutableStateOf(true)
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            bodies += body
            when (body.getString("action")) {
                "status" -> {
                    statusRequests.incrementAndGet()
                    statusJson(
                        devices = if (devicePresent) listOf(deviceJson(deviceId)) else emptyList(),
                        pending = pending.size,
                        expiresAt = if (pending.isEmpty()) 0L else expires,
                        enabled = devicePresent || pending.isNotEmpty(),
                        pendingIds = pending.toList(),
                    ).toString()
                }
                "issue" -> {
                    val replacing = body.has("replaceId")
                    if (replacing) assertTrue(pending.remove(body.getString("replaceId")))
                    assertTrue(pending.add(if (replacing) second else first))
                    val asked = (0 until body.getJSONArray("grants").length())
                        .map { body.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2)
                        .put("code", if (replacing) secondCode else firstCode)
                        .put("ticketId", if (replacing) second else first)
                        .put("expiresAt", expires).put("grants", strings(asked))
                        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                        .toString()
                }
                "cancel" -> {
                    assertEquals(second, body.getString("ticketId"))
                    assertTrue(pending.remove(body.getString("ticketId")))
                    JSONObject().put("v", 2).put("cancelled", 1).toString()
                }
                "revoke" -> {
                    assertEquals(deviceId, body.getString("device"))
                    assertTrue(devicePresent)
                    devicePresent = false
                    JSONObject().put("v", 2).put("device", deviceId)
                        .put("revoked", true).toString()
                }
                else -> error("unexpected action")
            }
        }
        ui.setContent {
            ChajianTheme {
                if (open.value) MacPairingDialog(endpoint, { open.value = false }, {})
            }
        }
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("重新生成配对码").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("重新生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty()
        }
        val beforeRefresh = statusRequests.get()
        ui.onNodeWithText("刷新授权状态").performScrollTo().performClick()
        ui.waitUntil(8_000) { statusRequests.get() > beforeRefresh }
        ui.waitForIdle()
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertExists()
        ui.onNodeWithText("本次邀请授权：设备负载").assertExists()
        ui.onNodeWithText("复制地址和配对码").assertExists()
        ui.onNodeWithText("已连接的电脑点", substring = true)
            .performScrollTo().assertIsDisplayed()
            .assertTextContains("设备监控", substring = true)
            .assertTextContains("更换授权", substring = true)
            .assertTextContains("连接设备", substring = true)
        ui.onNodeWithText("选择「手机配对码」", substring = true).performScrollTo().assertIsDisplayed()
            .assertTextContains("手动配对", substring = true)
        ui.onNodeWithText("已授权一台电脑").performScrollTo().performClick()
        ui.onNodeWithText("撤销此设备").performScrollTo().performClick()
        ui.onNodeWithText("确认撤销").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("已撤销：" + deviceId).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertExists()
        ui.onNodeWithText("本次邀请授权：设备负载").assertExists()
        ui.onNodeWithText("重新生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            val shown = ui.onAllNodesWithText("QRST ABCD EFGH IJKL MNOP").fetchSemanticsNodes()
            shown.isNotEmpty() && ui.onAllNodesWithText("当前配对码已替换，其他配对码不受影响。",
                substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("作废配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            val codeGone = ui.onAllNodesWithText("QRST ABCD EFGH IJKL MNOP")
                .fetchSemanticsNodes().isEmpty()
            codeGone && ui.onAllNodesWithText("仅作废了当前配对码，其他配对码不受影响。",
                substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val issues = bodies.filter { it.getString("action") == "issue" }
        assertEquals(2, issues.size)
        assertFalse(issues[0].has("replaceId"))
        assertEquals(first, issues[1].getString("replaceId"))
        val asked = (0 until issues[1].getJSONArray("grants").length())
            .map { issues[1].getJSONArray("grants").getString(it) }
        assertEquals(listOf("monitor"), asked)
        val cancel = bodies.single { it.getString("action") == "cancel" }
        assertEquals(second, cancel.getString("ticketId"))
        val revoke = bodies.single { it.getString("action") == "revoke" }
        assertEquals(deviceId, revoke.getString("device"))
        assertTrue(bodies.none { it.optString("ticketId") == other })
        assertTrue(bodies.none { it.optString("replaceId") == other })
        assertEquals(setOf(other), pending)
        ui.onNodeWithText("完成").assertIsDisplayed().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("完成").fetchSemanticsNodes().isEmpty() }
        ui.runOnIdle { open.value = true }
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("当前待用码未在本机保存", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertDoesNotExist()
        ui.onNodeWithText("QRST ABCD EFGH IJKL MNOP").assertDoesNotExist()
        ui.onNodeWithText("复制地址和配对码").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(2, bodies.count { it.getString("action") == "issue" })
            assertEquals(setOf(other), pending)
        }
    }

    @Test fun manualRefreshShowsNeutralHintWhenHeldCodeIsGoneButOtherTicketRemains() {
        val first = "a".repeat(32)
        val other = "c".repeat(32)
        val expires = expiry
        val pending: MutableSet<String> = mutableSetOf(other)
        val statusRequests = AtomicInteger(0)
        val issueRequests = AtomicInteger(0)
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            when (body.getString("action")) {
                "status" -> {
                    statusRequests.incrementAndGet()
                    if (statusRequests.get() > 1) pending.remove(first)
                    statusJson(
                        pending = pending.size,
                        expiresAt = if (pending.isEmpty()) 0L else expires,
                        enabled = pending.isNotEmpty(),
                        pendingIds = pending.toList(),
                    ).toString()
                }
                "issue" -> {
                    issueRequests.incrementAndGet()
                    pending.add(first)
                    val asked = (0 until body.getJSONArray("grants").length())
                        .map { body.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2).put("code", code).put("expiresAt", expires)
                        .put("ticketId", first).put("grants", strings(asked))
                        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                        .toString()
                }
                else -> error("unexpected ${body.getString("action")}")
            }
        }
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, {}) } }
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("重新生成配对码").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("重新生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty()
        }
        val beforeRefresh = statusRequests.get()
        ui.onNodeWithText("刷新授权状态").performScrollTo().performClick()
        val neutralHint = "当前配对码已使用、失效或已撤销。请在已授权设备中核对。"
        ui.waitUntil(8_000) {
            statusRequests.get() > beforeRefresh &&
                ui.onAllNodesWithText(neutralHint).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertDoesNotExist()
        ui.onNodeWithText("刷新授权状态").assertExists()
        ui.onNodeWithText("重新查询").assertDoesNotExist()
        ui.onNodeWithText("重新生成配对码").assertExists()
        ui.runOnIdle {
            assertTrue(statusRequests.get() >= 2)
            assertEquals(1, issueRequests.get())
            assertEquals(setOf(other), pending)
        }
    }

    @Test fun pollingStopsAndShowsNeutralHintWhenHeldCodeGoneButOtherRemains() {
        val first = "a".repeat(32)
        val other = "c".repeat(32)
        val expires = expiry
        val pending: MutableSet<String> = mutableSetOf(other)
        val statusRequests = AtomicInteger(0)
        val issueRequests = AtomicInteger(0)
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            when (body.getString("action")) {
                "status" -> {
                    val count = statusRequests.incrementAndGet()
                    if (count > 1) pending.remove(first)
                    statusJson(
                        devices = listOf(deviceJson()),
                        pending = pending.size,
                        expiresAt = if (pending.isEmpty()) 0L else expires,
                        pendingIds = pending.toList(),
                    ).toString()
                }
                "issue" -> {
                    issueRequests.incrementAndGet()
                    pending.add(first)
                    val asked = (0 until body.getJSONArray("grants").length())
                        .map { body.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2).put("code", code).put("expiresAt", expires)
                        .put("ticketId", first).put("grants", strings(asked))
                        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                        .toString()
                }
                else -> error("unexpected ${body.getString("action")}")
            }
        }
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, {}) } }
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("重新生成配对码").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("重新生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty()
        }
        val neutralHint = "当前配对码已使用、失效或已撤销。请在已授权设备中核对。"
        // The poll runs in LaunchedEffect. Advance the Compose clock past
        // one interval, independently of the hosted runner's wall time.
        ui.mainClock.advanceTimeBy(8_500L)
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText(neutralHint).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertDoesNotExist()
        ui.onNodeWithText("重新生成配对码").assertExists()
        ui.runOnIdle {
            assertEquals(2, statusRequests.get())
            assertEquals(1, issueRequests.get())
            assertEquals(setOf(other), pending)
        }
        ui.mainClock.advanceTimeBy(9_500L)
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(2, statusRequests.get())
            assertEquals(1, issueRequests.get())
            assertEquals(setOf(other), pending)
        }
        ui.onNodeWithText(neutralHint).assertExists()
    }

    @Test fun reopeningWhileCodePendingNeverRestoresPlaintext() {
        val ticket = "a".repeat(32)
        val other = "c".repeat(32)
        val expires = expiry
        val pending: MutableSet<String> = mutableSetOf(other)
        val statusRequests = AtomicInteger(0)
        val issueRequests = AtomicInteger(0)
        val open = mutableStateOf(true)
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            when (body.getString("action")) {
                "status" -> {
                    statusRequests.incrementAndGet()
                    statusJson(
                        pending = pending.size,
                        expiresAt = if (pending.isEmpty()) 0L else expires,
                        enabled = pending.isNotEmpty(),
                        pendingIds = pending.toList(),
                    ).toString()
                }
                "issue" -> {
                    issueRequests.incrementAndGet()
                    pending.add(ticket)
                    val asked = (0 until body.getJSONArray("grants").length())
                        .map { body.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2).put("code", code).put("expiresAt", expires)
                        .put("ticketId", ticket).put("grants", strings(asked))
                        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))
                        .toString()
                }
                else -> error("unexpected ${body.getString("action")}")
            }
        }
        ui.setContent {
            ChajianTheme {
                if (open.value) MacPairingDialog(endpoint, { open.value = false }, {})
            }
        }
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("重新生成配对码").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText("重新生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty()
        }
        val beforeReopen = statusRequests.get()
        ui.onNodeWithText("完成").assertIsDisplayed().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("完成").fetchSemanticsNodes().isEmpty() }
        ui.runOnIdle { open.value = true }
        ui.waitUntil(8_000) {
            statusRequests.get() > beforeReopen &&
                ui.onAllNodesWithText("当前待用码未在本机保存", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertDoesNotExist()
        ui.onNodeWithText("复制地址和配对码").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(statusRequests.get() > beforeReopen)
            assertEquals(1, issueRequests.get())
            assertEquals(setOf(other, ticket), pending)
        }
    }

    @Test fun oldServerMultiPendingCodeRefusesBlanketCancel() {
        checkLegacyCancelGuard(2)
    }

    @Test fun oldServerSingleCodeCannotCancelOtherPhonesLaterInvites() {
        checkLegacyCancelGuard(0)
    }

    private fun checkLegacyCancelGuard(previous: Int) {
        val issueLabel = if (previous == 0) "生成配对码" else "重新生成配对码"
        val actions = mutableListOf<String>()
        val endpoint = MacLink(edge) { raw ->
            val body = JSONObject(raw)
            val action = body.getString("action")
            actions += action
            when (action) {
                "status" -> statusJson(pending = previous, expiresAt = if (previous == 0) 0L else expiry).toString()
                "issue" -> {
                    val asked = (0 until body.getJSONArray("grants").length())
                        .map { body.getJSONArray("grants").getString(it) }
                    JSONObject().put("v", 2).put("code", code).put("expiresAt", expiry)
                        .put("grants", strings(asked)).put("supported", strings(supported))
                        .put("unsupported", strings(listOf("nodes"))).toString()
                }
                "cancel" -> error("must not cancel untracked other tickets")
                else -> error("unexpected action")
            }
        }
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, {}) } }
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText(issueLabel).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("设备负载").performScrollTo().performClick()
        ui.onNodeWithText(issueLabel).performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("ABCD EFGH IJKL MNOP QRST").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("作废配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("无法只作废当前配对码", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf("status", "issue"), actions)
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertExists()
    }
}
