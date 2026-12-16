package site.litzs.pulse

import android.content.ClipData
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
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

    @Test fun unpairedPhoneStillShowsEntryButCannotIssueCodes() {
        val settings = SettingsState()
        assertNull(MacLink.from(settings))
        ui.setContent { ChajianTheme { MacPairingEntry(settings) } }
        ui.onNodeWithText("连接 Mac").performClick()
        ui.onNodeWithText("先在连接设置中配对", substring = true).assertIsDisplayed()
        ui.onNodeWithText("生成配对码").assertDoesNotExist()
        ui.onNodeWithText("完成").performClick()
        ui.onNodeWithText("先在连接设置中配对", substring = true).assertDoesNotExist()
    }

    @Test fun codeIsExplicitlyCopiedThenCancelledWithoutRevokingCurrentMac() {
        val actions = mutableListOf<String>()
        val endpoint = MacLink(edge) { body ->
            val obj = JSONObject(body)
            assertEquals(1, obj.length())
            val name = obj.getString("action")
            actions.add(name)
            val reply = JSONObject().put("enabled", name != "revoke").put("expiresAt", 0)
            if (name == "issue") reply.put("code", code).put("expiresAt", expiry)
            reply.toString()
        }
        var clip: ClipData? = null
        ui.setContent { ChajianTheme { MacPairingDialog(endpoint, {}, { clip = it }) } }
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertExists()
        ui.runOnIdle { assertNull(clip) }
        ui.onNodeWithText("复制地址和配对码").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(edge + "\nABCD-EFGH-IJKL-MNOP-QRST", clip!!.getItemAt(0).text.toString())
            assertTrue(clip!!.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        }
        ui.onNodeWithText("作废配对码").performScrollTo().performClick()
        ui.onNodeWithText("ABCD EFGH IJKL MNOP QRST").assertDoesNotExist()
        ui.onNodeWithText("已授权一台 Mac").assertExists()
        ui.onNodeWithText("撤销 Mac 授权").performScrollTo().performClick()
        ui.onNodeWithText("保留连接").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("status", "issue", "cancel"), actions) }
        ui.onNodeWithText("撤销 Mac 授权").performScrollTo().performClick()
        ui.onNodeWithText("确认撤销").performScrollTo().performClick()
        ui.onNodeWithText("撤销 Mac 授权").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf("status", "issue", "cancel", "revoke"), actions) }
    }

    @Test fun uncertainWriteNeverReissuesAndReopeningNeverRecoversPlaintext() {
        val open = mutableStateOf(true)
        var requests = 0
        val endpoint = MacLink(edge) {
            requests++
            if (requests == 2) throw java.io.IOException(code)
            JSONObject().put("enabled", false).put("expiresAt", if (requests > 2) expiry else 0L).toString()
        }
        ui.setContent {
            ChajianTheme {
                if (open.value) MacPairingDialog(endpoint, { open.value = false })
            }
        }
        ui.onNodeWithText("生成配对码").performScrollTo().performClick()
        ui.onNodeWithText("重新查询").assertExists()
        ui.onNodeWithText(code, substring = true).assertDoesNotExist()
        ui.runOnIdle { assertEquals(2, requests) }
        ui.onNodeWithText("完成").performScrollTo().performClick()
        ui.runOnIdle { open.value = true }
        ui.onNodeWithText("重新生成配对码").assertExists()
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
                JSONObject().put("enabled", false).put("expiresAt", 0).toString()
            }
            assertTrue(runCatching { custom.request(MacAction.ISSUE) }.isFailure)
            assertEquals(0, count)
            assertFalse(custom.request(MacAction.REVOKE).enabled)
            assertEquals(1, count)
            fun endpoint(value: String, ends: Long) = MacLink(edge) {
                JSONObject().put("code", value).put("expiresAt", ends).put("enabled", false).toString()
            }
            for (bad in listOf(code + "A", "0".repeat(20), code.lowercase(), "abc\ndef")) {
                assertTrue(runCatching { endpoint(bad, expiry).request(MacAction.ISSUE) }.isFailure)
            }
            assertTrue(runCatching { endpoint(code, expiry).request(MacAction.STATUS) }.isFailure)
            assertTrue(runCatching { endpoint(code, 1L).request(MacAction.ISSUE) }.isFailure)
            val status = endpoint(code, expiry).request(MacAction.ISSUE)
            assertFalse(status.toString().contains(code))
            assertEquals(code, status.code)
        }
    }
}
