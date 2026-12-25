package site.litzs.pulse

import android.content.ClipData
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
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
    ) = JSONObject().put("v", 2).put("enabled", enabled).put("expiresAt", expiresAt)
        .put("pending", pending).put("legacy", legacy).put("devices", JSONArray(devices))
        .put("supported", strings(supported)).put("unsupported", strings(listOf("nodes")))

    @Test fun unpairedPhoneStillShowsEntryButCannotIssueCodes() {
        val settings = SettingsState()
        assertNull(MacLink.from(settings))
        ui.setContent { ChajianTheme { MacPairingEntry(settings) } }
        ui.onNodeWithText("连接 Mac").performClick()
        val pairingHint = "先在连接设置中配对这部手机，再为 Mac 生成一次性配对码。"
        ui.onNodeWithText(pairingHint).assertIsDisplayed()
        ui.onNodeWithText("生成配对码").assertDoesNotExist()
        ui.onNodeWithText("完成").performClick()
        ui.onNodeWithText(pairingHint).assertDoesNotExist()
        ui.onNodeWithText("先在连接设置中配对").assertIsDisplayed()
    }

    @Test fun codeIsExplicitlyCopiedThenCancelledWithoutRevokingCurrentMac() {
        val actions = mutableListOf<String>()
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
                        .put("grants", strings(asked)).put("supported", strings(supported))
                        .put("unsupported", strings(listOf("nodes"))).toString()
                }
                "cancel" -> JSONObject().put("v", 2).put("cancelled", true).toString()
                "revoke" -> JSONObject().put("v", 2)
                    .put("device", obj.getString("device")).put("revoked", true).toString()
                else -> error("unexpected action $name")
            }
        }
        var clip: ClipData? = null
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, { clip = it }) } }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("已授权一台 Mac").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("设备负载  ·  monitor").performScrollTo().performClick()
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
        ui.onNodeWithText("已授权一台 Mac").assertExists()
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
        ui.onNodeWithText("设备负载  ·  monitor").performScrollTo().performClick()
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("重新查询").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(code, substring = true).assertDoesNotExist()
        ui.runOnIdle { assertEquals(2, requests) }
        ui.onNodeWithText("完成").performScrollTo().performClick()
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
            assertTrue(runCatching { issueEndpoint(code, 1L).request(MacAction.ISSUE) }.isFailure)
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
        ui.onNodeWithText("AI 额度  ·  usage").performScrollTo().performClick()
        ui.onNodeWithText("RSS 未读  ·  unread").performScrollTo().performClick()
        ui.onNodeWithText("网易云读取  ·  netease").performScrollTo().performClick()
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
}
