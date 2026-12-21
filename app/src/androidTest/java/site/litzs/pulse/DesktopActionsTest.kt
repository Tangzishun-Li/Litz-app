package site.litzs.pulse

import android.app.StatusBarManager
import androidx.annotation.RequiresApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.LocalSecret
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.PhoneIdentity
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.data.ServiceRoutes
import site.litzs.pulse.desktop.*
import site.litzs.pulse.ui.ComputerActionsDialog
import site.litzs.pulse.ui.ComputerActionsEntry
import site.litzs.pulse.ui.ComputerActionsPanel
import site.litzs.pulse.ui.theme.ChajianTheme
import java.io.IOException
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class DesktopActionsTest {
    @get:Rule val ui = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val token = "a1".repeat(32)
    private val pin = "b2".repeat(32)
    private fun code(ip: String = "100.64.0.1", hash: String = pin) = "LITZPC1|$ip|47126|$hash|$token"
    private val key get() = requireNotNull(PcKey.parse(code()))
    private val ok = """{"v":1,"code":"ok","rustdesk":"running","mode":"system"}"""
    private fun serviceReply(code: String, state: String) =
        """{"v":1,"code":"$code","rustdesk":"$state","mode":"unknown"}"""

    private class Phone(var secret: String?, initialRelay: Boolean = false) {
        var binding: String? = "registered"
        var consent = binding.takeIf { initialRelay }
        val relay get() = consent != null
        var beforeRelay: () -> Unit = {}
        var denied: PcIssue? = null
        val calls = mutableListOf<PcRequest>()
        val relayCalls = mutableListOf<PcRequest>()
        var answer: (PcRequest) -> PcStatus = { op ->
            PcStatus("running", if (op == PcRequest.TUN) "tun" else "system", false)
        }
        var relayAnswer: (PcRequest) -> PcStatus = { op -> answer(op) }
        val console = PcActions(
            { secret != null }, { secret }, { secret = it }, { denied },
            relayConsent = { consent },
            currentScope = { binding },
            saveRelay = { consent = it },
            relayExchange = { _, op, guard ->
                beforeRelay()
                guard()
                relayCalls += op
                relayAnswer(op)
            },
        ) { _, op, guard ->
            guard()
            calls += op
            answer(op)
        }
    }

    @Test fun onlyCanonicalTailnetAddressesAndFixedCommandsAreAccepted() {
        assertNotNull(PcKey.parse(code("100.64.0.0")))
        assertNotNull(PcKey.parse(code("100.127.255.255")))
        for (ip in listOf("100.63.255.255", "100.128.0.0", "100.64.256.1", "100.064.0.1", "100.64.0.01",
            "100.64.0.+1", "100.64.0.1/", "100.64.0.1@x", "127.0.0.1", "100.64.0.1.", "desktop.local",
            "192.168.0.1", "[::1]", "::ffff:100.64.0.1")) assertNull(PcKey.parse(code(ip)))
        for (bad in listOf(code() + "\n", code() + "|", code().replace("47126", "47127"),
            code().replace("LITZPC1", "LITZPC2"), code().replace(pin, pin.uppercase()),
            code().replace(token, token.uppercase()), code().dropLast(1))) assertNull(PcKey.parse(bad))
        assertFalse(key.toString().contains(token))
        for (op in PcRequest.entries) {
            val request = PcProtocol.request(key, op)
            assertEquals("https://100.64.0.1:47126" + op.path, request.url.toString())
            assertNull(request.header("Authorization"))
            val client = PcProtocol.client(key, op) {}
            assertEquals(Proxy.NO_PROXY, client.proxy)
            assertFalse(client.retryOnConnectionFailure || client.followRedirects || client.followSslRedirects)
            assertTrue(runCatching { client.dns.lookup("other.invalid") }.isFailure)
            if (op == PcRequest.STATUS) {
                assertEquals("GET", request.method)
                assertNull(request.body)
                assertEquals(4000, client.callTimeoutMillis)
            } else {
                assertEquals("POST", request.method)
                assertTrue(request.body!!.isOneShot())
                assertEquals(0L, request.body!!.contentLength())
                assertEquals(12000, client.callTimeoutMillis)
            }
        }
        assertEquals(listOf("/v1/status", "/v1/rustdesk/start", "/v1/bettbox/system", "/v1/bettbox/tun"),
            PcRequest.entries.map { it.path })
    }

    @Test fun pinIsTheEntireLeafAndMatchingIpSanIsRequiredAsWell() {
        // Public DER only, created for this fixture. The ephemeral private key was discarded.
        val data = Base64.getDecoder().decode(
            "MIIBqDCCAU6gAwIBAgIUaDz1GJt80Rh3xYYR52YmZ/lWBskwCgYIKoZIzj0EAwIwIDEeMBwGA1UEAwwVU3ludGhldGlj" +
            "IFBDMSBmaXh0dXJlMCAXDTIwMDEwMTAwMDAwMFoYDzIwOTkxMjMxMDAwMDAwWjAgMR4wHAYDVQQDDBVTeW50aGV0aWMg" +
            "UEMxIGZpeHR1cmUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAASYebml/1PajIDCKdOQHToblyTJdvj+GhyIrzAQ4aXu" +
            "bWiTwHsvfzivWU43VNIa0he5pAqa/ApTn6GrfppsQxTPo2QwYjAdBgNVHQ4EFgQUDjTdtB9k71zp8BnFVVkSlIFElHgw" +
            "HwYDVR0jBBgwFoAUDjTdtB9k71zp8BnFVVkSlIFElHgwDwYDVR0TAQH/BAUwAwEB/zAPBgNVHREECDAGhwRkQAABMAoG" +
            "CCqGSM49BAMCA0gAMEUCIA5dd8bxhuonM8b8L/E/X4pDkUD3ELqkAr1j/vh0tE2mAiEAh4FdA1Nfqib3XQQQU79hVfoe" +
            "2NUXqbettKGAm+44uYs=")
        val leaf = CertificateFactory.getInstance("X.509")
            .generateCertificate(data.inputStream()) as X509Certificate
        val hash = data.toByteString().sha256().hex()
        val trust = PcTrust(requireNotNull(PcKey.parse(code(hash = hash))))
        trust.checkServerTrusted(arrayOf(leaf), "EC")
        for (other in listOf(key, requireNotNull(PcKey.parse(code("100.64.0.2", hash))))) {
            assertTrue(runCatching { PcTrust(other).checkServerTrusted(arrayOf(leaf), "EC") }
                .exceptionOrNull() is CertificateException)
        }
        assertTrue(runCatching { trust.checkClientTrusted(arrayOf(leaf), "EC") }.isFailure)
        assertTrue(runCatching { trust.checkServerTrusted(emptyArray(), "EC") }.isFailure)
    }

    @Test fun onlyBoundedConfirmedRepliesAreSuccessful() {
        fun issue(http: Int, body: String, op: PcRequest = PcRequest.START): PcIssue? =
            (runCatching { PcProtocol.decode(http, body, op) }.exceptionOrNull() as? PcFailure)?.issue
        assertEquals(PcStatus("running", "system", false), PcProtocol.decode(200, ok, PcRequest.START))
        assertTrue(PcProtocol.decode(200, ok.replace("ok", "already"), PcRequest.SYSTEM).already)
        assertEquals(PcIssue.UNCONFIRMED, issue(200, ok, PcRequest.TUN))
        assertEquals(PcIssue.UNCONFIRMED, issue(307, ok))
        for (invalid in listOf("{}", ok + ok, ok.replace(":1", ":\"1\""),
            ok.replace("running", "stopped"), ok.replace("system", "proxy"), ok.replace("ok", "failed"),
            ok.replace("1,", "1,\"v\":1,"))) assertEquals(PcIssue.UNCONFIRMED, issue(200, invalid))
        for ((http, code, reason) in listOf(Triple(401, "unauthorized", PcIssue.REVOKED),
            Triple(403, "denied", PcIssue.DENIED), Triple(409, "busy", PcIssue.BUSY),
            Triple(409, "rolled_back", PcIssue.ROLLED_BACK), Triple(503, "unavailable", PcIssue.UNAVAILABLE),
            Triple(504, "timeout", PcIssue.TIMEOUT), Triple(502, "failed", PcIssue.FAILED))) {
            assertEquals(reason, issue(http, ok.replace("ok", code)))
        }
        fun reply(raw: String) = Response.Builder().request(PcProtocol.request(key, PcRequest.STATUS))
            .protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Content-Type", "application/json").header("Content-Length", raw.length.toString())
            .body(raw.toResponseBody("application/json".toMediaType())).build()
        reply(ok.padEnd(2048)).use { assertEquals("system", PcProtocol.read(it, PcRequest.STATUS).mode) }
        reply(ok.padEnd(2049)).use { assertTrue(runCatching { PcProtocol.read(it, PcRequest.STATUS) }.isFailure) }
        reply(ok).newBuilder().addHeader("Content-Length", ok.length.toString()).build().use {
            assertTrue(runCatching { PcProtocol.read(it, PcRequest.STATUS) }.isFailure)
        }
    }

    @Test fun onlyCurrentStartRepliesDiagnoseServiceRegistrationAndTellTheTileWhatToDo() = runBlocking {
        val phone = Phone(code())
        for ((state, reason) in listOf("missing" to PcIssue.RUST_MISSING, "disabled" to PcIssue.RUST_DISABLED)) {
            phone.answer = { op -> PcProtocol.decode(200, serviceReply("ok", state), op) }
            val check = phone.console.perform(PcAction.CHECK)
            assertNull(check.issue)
            assertEquals(reason.title, check.status?.deskText)
            assertEquals(reason.detail, check.guidance(true))
            assertEquals("上次 · " + reason.title, PcTile.RUST.subtitle(phone.console.state.value, true, true))
            for ((http, code) in listOf(503 to "unavailable", 502 to "failed")) {
                phone.answer = { op -> PcProtocol.decode(http, serviceReply(code, state), op) }
                val result = phone.console.perform(PcAction.START)
                assertEquals(reason, result.issue)
                assertNull(result.status)
                assertEquals(reason.title, PcTile.RUST.subtitle(phone.console.state.value, true, true))
                assertTrue(PcTile.RUST.toastText(result).contains(reason.detail))
                assertEquals("系统代理 ⇄ 虚拟网卡", PcTile.BETT.subtitle(phone.console.state.value, true, true))
            }
        }
        assertEquals(List(2) { listOf(PcRequest.STATUS, PcRequest.START, PcRequest.START) }.flatten(), phone.calls)
    }

    @Test fun incompleteOrUnrelatedErrorsNeverReuseAServiceDiagnosisOrRetry() = runBlocking {
        val phone = Phone(code())
        phone.answer = { op -> PcProtocol.decode(200, serviceReply("ok", "missing"), op) }
        phone.console.perform(PcAction.CHECK)
        val missing = serviceReply("unavailable", "missing")
        val fallback = listOf("""{"v":1,"code":"unavailable"}""",
            """{"v":1,"code":"unavailable","rustdesk":"missing"}""",
            missing.replace("unknown", "bad"), serviceReply("unavailable", "unknown"))
        for (reply in fallback) {
            phone.answer = { op -> PcProtocol.decode(503, reply, op) }
            val result = phone.console.perform(PcAction.START)
            assertEquals(PcIssue.UNAVAILABLE, result.issue)
            assertEquals("启动未确认，请查状态", PcTile.RUST.subtitle(phone.console.state.value, true, true))
            assertTrue(result.guidance(true).orEmpty().contains("查询状态"))
        }
        phone.answer = { op -> PcProtocol.decode(503, missing, op) }
        assertEquals(PcIssue.UNAVAILABLE, phone.console.perform(PcAction.CHECK).issue)
        assertEquals(PcIssue.UNAVAILABLE, phone.console.perform(PcAction.TUN).issue)
        phone.answer = { op -> PcProtocol.decode(502, serviceReply("failed", "disabled"), op) }
        assertEquals(PcIssue.MODE_FAILED, phone.console.perform(PcAction.SYSTEM).issue)
        phone.answer = { op -> PcProtocol.decode(403, serviceReply("denied", "missing"), op) }
        assertEquals(PcIssue.DENIED, phone.console.perform(PcAction.START).issue)
        phone.answer = { op -> PcProtocol.decode(502, missing, op) }
        assertEquals(PcIssue.UNCONFIRMED, phone.console.perform(PcAction.START).issue)
        phone.answer = { throw ConnectException() }
        assertEquals(PcIssue.OFFLINE, phone.console.perform(PcAction.START).issue)
        assertEquals(listOf(PcRequest.STATUS) + List(fallback.size) { PcRequest.START } +
            listOf(PcRequest.STATUS, PcRequest.TUN, PcRequest.SYSTEM) + List(3) { PcRequest.START }, phone.calls)
    }

    @Test fun pairingReadsBeforeSavingAndDisconnectIsLocal() = runBlocking {
        val phone = Phone(null)
        assertEquals(PcIssue.UNPAIRED, phone.console.perform(PcAction.START).issue)
        assertEquals(PcIssue.BAD_CODE, phone.console.perform(PcAction.PAIR, "incorrect").issue)
        assertTrue(phone.calls.isEmpty())
        phone.answer = { throw PcFailure(PcIssue.DENIED) }
        assertEquals(PcIssue.DENIED, phone.console.perform(PcAction.PAIR, code()).issue)
        assertNull(phone.secret)
        phone.answer = {
            assertNull(phone.secret)
            PcStatus("stopped", "tun", false)
        }
        assertNull(phone.console.perform(PcAction.PAIR, code()).issue)
        assertEquals(code(), phone.secret)
        assertNull(phone.console.perform(PcAction.FORGET).issue)
        assertNull(phone.secret)
        assertEquals(listOf(PcRequest.STATUS, PcRequest.STATUS), phone.calls)
        val unavailable = PcActions({ false }, { null }, { throw IOException() }, { null }) { _, _, _ ->
            PcStatus("running", "tun", false)
        }
        assertEquals(PcIssue.STORAGE, unavailable.perform(PcAction.PAIR, code()).issue)
        assertFalse(unavailable.state.value.paired)
        val slot = LocalSecret(context, "pc1-test")
        try {
            slot.save(code())
            assertEquals(code(), slot.load())
            val raw = java.io.File(context.noBackupFilesDir, "litz-private-pc1-test.bin").readBytes()
            assertFalse(raw.decodeToString().contains(token))
        } finally { slot.save(null) }
        assertFalse(slot.exists())
    }

    @Test fun selectedActionsNeverToggleBlindlyOrReplayAfterFailure() = runBlocking {
        val phone = Phone(code())
        assertEquals("已切到虚拟网卡", phone.console.perform(PcAction.SWITCH).title)
        phone.answer = { PcStatus("stopped", if (it == PcRequest.STATUS) "tun" else "system", false) }
        assertEquals("已切到系统代理", phone.console.perform(PcAction.SWITCH).title)
        phone.answer = { PcStatus("stopped", "unknown", false) }
        assertEquals(PcIssue.UNKNOWN, phone.console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.STATUS, PcRequest.TUN, PcRequest.STATUS, PcRequest.SYSTEM, PcRequest.STATUS),
            phone.calls)
        phone.calls.clear()
        phone.answer = { throw SocketTimeoutException() }
        assertEquals(PcIssue.TIMEOUT, phone.console.perform(PcAction.TUN).issue)
        phone.answer = { throw IOException(token) }
        val result = phone.console.perform(PcAction.SYSTEM)
        assertEquals(PcIssue.UNCONFIRMED, result.issue)
        assertFalse(result.toString().contains(token))
        phone.answer = { throw ConnectException() }
        assertEquals(PcIssue.OFFLINE, phone.console.perform(PcAction.START).issue)
        assertEquals(listOf(PcRequest.TUN, PcRequest.SYSTEM, PcRequest.START), phone.calls)
    }

    @Test fun tlsFailureBeforeAuthenticationAndLostActionRepliesHaveDifferentFeedback() = runBlocking {
        val sent = mutableListOf<PcRequest>()
        val attempted = mutableListOf<PcRequest>()
        var failBeforeSend = true
        var failure: SSLException = SSLHandshakeException("fixture")
        val console = PcActions({ true }, { code() }, {}, { null }) { _, op, beforeSend ->
            attempted += op
            if (failBeforeSend && op != PcRequest.STATUS) throw failure
            beforeSend()
            sent += op
            if (op == PcRequest.STATUS) PcStatus("running", "system", false) else throw failure
        }
        assertEquals(PcIssue.CERTIFICATE, console.perform(PcAction.START).issue)
        failure = SSLPeerUnverifiedException("fixture")
        // A successful status request must not leak its dispatch state into the next handshake.
        assertEquals(PcIssue.CERTIFICATE, console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.STATUS), sent)
        assertEquals(listOf(PcRequest.START, PcRequest.STATUS, PcRequest.TUN), attempted)
        failBeforeSend = false
        attempted.clear()
        sent.clear()
        for (lost in listOf(SSLException("fixture"), SSLHandshakeException("fixture"),
            SSLPeerUnverifiedException("fixture"))) {
            failure = lost
            assertEquals(PcIssue.UNCONFIRMED, console.perform(PcAction.START).issue)
            assertEquals("结果未确认", PcTile.RUST.subtitle(console.state.value, true, true))
        }
        assertEquals(PcIssue.UNCONFIRMED, console.perform(PcAction.SWITCH).issue)
        assertEquals("结果未确认", PcTile.BETT.subtitle(console.state.value, true, true))
        assertEquals(List(3) { PcRequest.START } + listOf(PcRequest.STATUS, PcRequest.TUN), sent)
        assertEquals(sent, attempted)
        val offline = Phone(code())
        offline.answer = { throw SSLException("fixture") }
        assertEquals(PcIssue.OFFLINE, offline.console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.STATUS), offline.calls)
    }

    @Test fun failedBettboxWriteWarnsBeforeManualRefreshAndNeverClaimsRollback() = runBlocking {
        val phone = Phone(code())
        val failed = ok.replace("ok", "failed")
        phone.answer = { op ->
            if (op == PcRequest.STATUS) PcProtocol.decode(200, ok, op)
            else PcProtocol.decode(502, failed, op)
        }
        for (action in listOf(PcAction.SWITCH, PcAction.SYSTEM)) {
            val result = phone.console.perform(action)
            assertEquals(PcIssue.MODE_FAILED, result.issue)
            assertNull(result.status)
            assertEquals("模式未确认，先刷新", PcTile.BETT.subtitle(phone.console.state.value, true, true))
        }
        assertEquals(listOf(PcRequest.STATUS, PcRequest.TUN, PcRequest.SYSTEM), phone.calls)
        assertEquals(PcIssue.FAILED, phone.console.perform(PcAction.START).issue)
        phone.answer = { op -> PcProtocol.decode(502, failed, op) }
        assertEquals(PcIssue.FAILED, phone.console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.START, PcRequest.STATUS), phone.calls.drop(3))
    }

    @Test fun disabledLockedAndConcurrentRequestsCannotEscapeBetweenStatusAndPost() = runBlocking {
        val phone = Phone(code())
        for (block in listOf(PcIssue.LOCKED, PcIssue.BLOCKED, PcIssue.RUST_OFF, PcIssue.LOCAL)) {
            phone.denied = block
            assertEquals(block, phone.console.perform(PcAction.START).issue)
        }
        assertTrue(phone.calls.isEmpty())
        phone.denied = null
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        phone.answer = {
            entered.countDown()
            check(resume.await(8, TimeUnit.SECONDS))
            PcStatus("running", "system", false)
        }
        val first = async(Dispatchers.IO) { phone.console.perform(PcAction.SWITCH) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(PcIssue.BUSY, phone.console.perform(PcAction.START).issue)
            phone.denied = PcIssue.BLOCKED
        } finally { resume.countDown() }
        assertEquals(PcIssue.BLOCKED, first.await().issue)
        assertEquals(listOf(PcRequest.STATUS), phone.calls)
        assertNull(phone.console.state.value.active)
    }

    @Test
    @RequiresApi(33)
    fun quickSettingsComponentsAreRestrictedAndDenialDoesNotClaimSuccess() {
        for (tile in PcTile.entries) {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getServiceInfo(tile.component(context), 0)
            assertTrue(info.exported)
            assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", info.permission)
            assertTrue(tile.addedMessage(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED)
                .startsWith("未添加"))
            assertTrue(tile.addedMessage(StatusBarManager.TILE_ADD_REQUEST_ERROR_BAD_COMPONENT)
                .startsWith("添加失败"))
            assertTrue(tile.addedMessage(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED).startsWith("已添加"))
            assertEquals("未配对电脑", tile.subtitle(PcView(false), true, true))
            assertEquals("电脑工具已停用", tile.subtitle(PcView(true), false, true))
            val waiting = PcView(true, last = PcResult(tile.action, issue = PcIssue.TIMEOUT))
            assertEquals("超时，结果未确认", tile.subtitle(waiting, true, true))
        }
        assertEquals("RustDesk 通道已关闭", PcTile.RUST.subtitle(PcView(true), true, false))
        assertEquals("系统代理 ⇄ 虚拟网卡", PcTile.BETT.subtitle(PcView(true), true, false))
    }

    private fun click(label: String) {
        ui.onNodeWithText(label).performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
    }

    private fun awaitText(label: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    @Test fun phonePairsOnlyOnExplicitConfirmationAndOffersTwoIndependentTiles() {
        val phone = Phone(null)
        val requested = mutableListOf<PcTile>()
        ui.setContent {
            ChajianTheme {
                ComputerActionsDialog(phone.console, true, {}) { tile, report ->
                    requested += tile
                    report("未添加「" + tile.label + "」")
                }
            }
        }
        ui.onNodeWithText("验证并配对").assertIsNotEnabled()
        ui.onNodeWithText("在 Litz 电脑助手中", substring = true).assertExists()
        ui.onNodeWithTag("pc-pair-code").performTextInput(code())
        ui.onNodeWithText("验证并配对").assertIsEnabled()
        assertTrue(phone.calls.isEmpty())
        click("验证并配对")
        awaitText("已配对电脑")
        ui.onNodeWithText("Litz 电脑助手").assertExists()
        click("启动 RustDesk 服务")
        awaitText("服务已启动")
        click("系统代理")
        awaitText("已切到系统代理")
        click("虚拟网卡")
        awaitText("已切到虚拟网卡")
        for (tile in PcTile.entries) {
            ui.onNodeWithTag("pc-add-" + tile.name).performScrollTo().performSemanticsAction(SemanticsActions.OnClick) {
                check(it())
            }
            awaitText("未添加「" + tile.label + "」")
        }
        assertEquals(PcTile.entries.toList(), requested)
        click("断开并忘记电脑")
        click("保留配对")
        assertNotNull(phone.secret)
        click("断开并忘记电脑")
        click("确认断开")
        awaitText("已断开电脑")
        assertNull(phone.secret)
        assertEquals(listOf(PcRequest.STATUS, PcRequest.START, PcRequest.SYSTEM, PcRequest.TUN), phone.calls)
    }

    @Test fun desktopAppPresenceIsIndependentOfRegistrationAndStoppedServicesCanStartDirectly() {
        val phone = Phone(code())
        ui.setContent { ChajianTheme { ComputerActionsPanel(phone.console, true, {}) } }
        phone.answer = { op -> PcProtocol.decode(200, serviceReply("ok", "missing"), op) }
        click("查询状态")
        awaitText("上次查询  ·  RustDesk 服务未登记  ·  Bettbox 模式未知")
        ui.onNodeWithText("请在电脑上的 RustDesk 中安装服务。").assertIsDisplayed()
        ui.onNodeWithText("未安装", substring = true).assertDoesNotExist()
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            InstrumentationRegistry.getArguments().getString("sandbox") == "1")
            captureMusicFrame("pc-service-missing")
        phone.answer = { op -> PcProtocol.decode(503, serviceReply("unavailable", "disabled"), op) }
        click("启动 RustDesk 服务")
        awaitText("服务已禁用")
        ui.onNodeWithText("请在电脑的「服务」中启用 RustDesk。").assertIsDisplayed()
        ui.onNodeWithText("服务未登记", substring = true).assertDoesNotExist()
        phone.answer = { op -> PcProtocol.decode(200, serviceReply("ok", "stopped"), op) }
        click("查询状态")
        awaitText("可直接点「启动 RustDesk 服务」。")
        ui.onNodeWithText("启动 RustDesk 服务").assertIsEnabled()
        phone.answer = { op -> PcProtocol.decode(200, ok, op) }
        click("启动 RustDesk 服务")
        awaitText("服务已启动")
        assertEquals(listOf(PcRequest.STATUS, PcRequest.START, PcRequest.STATUS, PcRequest.START), phone.calls)
    }

    @Test fun lastStatusHasAnExplicitCheckAndCanBeReadWithoutANotification() {
        val phone = Phone(code())
        ui.setContent {
            ChajianTheme {
                // Render the exact panel with synthetic data outside the production secure window.
                ComputerActionsPanel(phone.console, true, {})
            }
        }
        assertTrue(phone.calls.isEmpty())
        click("查询状态")
        awaitText("状态已更新")
        ui.onNodeWithText("上次查询  ·  RustDesk 运行中  ·  Bettbox 系统代理").assertIsDisplayed()
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            InstrumentationRegistry.getArguments().getString("sandbox") == "1")
            captureMusicFrame("pc-actions")
        phone.answer = { throw PcFailure(PcIssue.DENIED) }
        click("启动 RustDesk 服务")
        awaitText("电脑拒绝了操作")
        ui.onNodeWithText("服务已启动").assertDoesNotExist()
        phone.answer = { op ->
            if (op == PcRequest.STATUS) PcProtocol.decode(200, ok, op)
            else PcProtocol.decode(502, ok.replace("ok", "failed"), op)
        }
        click("虚拟网卡")
        awaitText("模式未确认，先刷新")
        ui.onNodeWithText("实际模式未确认。请点「查询状态」", substring = true).assertIsDisplayed()
        ui.onNodeWithText("上次查询", substring = true).assertDoesNotExist()
        assertEquals(listOf(PcRequest.STATUS, PcRequest.START, PcRequest.TUN), phone.calls)
        click("查询状态")
        awaitText("状态已更新")
        ui.onNodeWithText("模式未确认，先刷新").assertDoesNotExist()
        assertEquals(listOf(PcRequest.STATUS, PcRequest.START, PcRequest.TUN, PcRequest.STATUS), phone.calls)
    }

    @Test fun disabledToolsHideBothAndRustSwitchLeavesBettboxUsable() {
        val phone = Phone(code())
        val enabled = androidx.compose.runtime.mutableStateOf(false)
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalParts provides if (enabled.value) setOf(Part.TOOLS) else emptySet()) {
                    ComputerActionsEntry(false, phone.console)
                }
            }
        }
        ui.onNodeWithText("电脑快捷操作").assertDoesNotExist()
        ui.runOnIdle { enabled.value = true }
        ui.onNodeWithText("电脑快捷操作").performClick()
        ui.onNodeWithText("启动 RustDesk 服务").assertIsNotEnabled()
        click("虚拟网卡")
        awaitText("已切到虚拟网卡")
        assertEquals(listOf(PcRequest.TUN), phone.calls)
        ui.runOnIdle { enabled.value = false }
        ui.onNodeWithText("虚拟网卡").assertDoesNotExist()
    }

    private fun ensureSyntheticRoutes() {
        if (!ServiceProfile.routes.ready) ServiceProfile.install(ServiceRoutes.from("https://test.invalid"))
    }

    private fun relayResponse(
        call: PcRelayCall,
        code: Int,
        body: ByteArray,
        proof: String?,
        includeLength: Boolean = true,
        configure: (Response.Builder) -> Unit = {},
    ): Response {
        val builder = Response.Builder()
            .request(call.request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("synthetic")
            .header("Content-Type", "application/json")
            .body(body.toResponseBody("application/json".toMediaType()))
        if (includeLength) builder.header("Content-Length", body.size.toString())
        if (proof != null) builder.header("X-Litz-PC-Proof", proof)
        configure(builder)
        return builder.build()
    }

    @Test fun relayRequestUsesFixedSignedEdgeRouteAndOneShotBody() {
        ensureSyntheticRoutes()
        val epoch = "1700000100"
        val nonce = "00112233445566778899aabbccddeeff"
        for (op in PcRequest.entries) {
            val call = PcRelay.request(key, op, epoch, nonce)
            val request = call.request
            assertEquals(PhoneIdentity.EDGE + "/pc/v1/action", request.url.toString())
            assertEquals("POST", request.method)
            assertNull(request.header("Authorization"))
            assertEquals("identity", request.header("Accept-Encoding"))
            assertEquals("close", request.header("Connection"))
            assertNotNull(request.header("X-Pulse-Key"))
            assertNotNull(request.header("X-Pulse-Sig"))
            val body = requireNotNull(request.body)
            assertTrue(body.isOneShot())
            assertEquals(
                PcRelayProof.requestBody(key, op, epoch, nonce).toByteArray(Charsets.US_ASCII).size.toLong(),
                body.contentLength(),
            )
            val raw = Buffer().also { body.writeTo(it) }.readByteArray()
            val text = raw.toString(Charsets.US_ASCII)
            assertEquals(PcRelayProof.requestBody(key, op, epoch, nonce), text)
            assertFalse(text.contains(token))
            assertFalse(text.contains(pin))
            assertFalse(text.contains("100.64.0.1"))
            assertFalse(text.contains('\n'))
            assertTrue(request.headers.names().none {
                it.equals("Authorization", ignoreCase = true) || it.startsWith("X-Litz-PC", ignoreCase = true)
            })
            assertTrue(request.headers.none { (_, value) ->
                value.contains(token) || value.contains(pin) || value.contains("100.64.0.1")
            })
            assertFalse(request.url.toString().contains(token))
            assertFalse(request.url.toString().contains(pin))
            assertFalse(request.url.toString().contains("100.64.0.1"))
            val client = PcRelay.client(call) {}
            assertEquals(Proxy.NO_PROXY, client.proxy)
            assertFalse(client.retryOnConnectionFailure)
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
            assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
            val expectedTimeout = if (op == PcRequest.STATUS) 10_000 else 18_000
            assertEquals(expectedTimeout, client.callTimeoutMillis)
            assertEquals(expectedTimeout, client.connectTimeoutMillis)
            assertEquals(expectedTimeout, client.readTimeoutMillis)
            assertEquals(expectedTimeout, client.writeTimeoutMillis)
        }
        val first = PcRelay.request(key, PcRequest.STATUS)
        val second = PcRelay.request(key, PcRequest.STATUS)
        assertNotEquals(first.nonce, second.nonce)
        val body = Buffer().also { first.request.body!!.writeTo(it) }.readByteArray().toString(Charsets.US_ASCII)
        val fields = body.split('|')
        assertEquals(5, fields.size)
        assertEquals("pc1", fields[0])
        assertEquals("status", fields[1])
        assertTrue(fields[2].matches(Regex("[0-9]{10}")))
        assertTrue(fields[3].matches(Regex("[0-9a-f]{32}")))
        assertTrue(fields[4].matches(Regex("[0-9a-f]{64}")))
        assertEquals(PcRelayProof.requestProof(key, PcRequest.STATUS, fields[2], fields[3]), fields[4])
    }

    @Test fun relayRepliesRequireRawProofAndOuterGatewayErrorsAreNeverPcReceipts() {
        ensureSyntheticRoutes()
        val epoch = "1700000100"
        val nonce = "00112233445566778899aabbccddeeff"
        val call = PcRelay.request(key, PcRequest.STATUS, epoch, nonce)
        val rawOk = ok.toByteArray(Charsets.UTF_8)
        fun proof(op: PcRequest = call.op, http: Int = 200, body: ByteArray = rawOk): String =
            PcRelayProof.resultProof(key, op, call.epoch, call.nonce, http, body)
        fun read(call: PcRelayCall, response: Response): PcStatus =
            response.use { PcRelay.read(it, key, call) }
        fun failure(call: PcRelayCall, response: Response): PcIssue? =
            (runCatching { read(call, response) }.exceptionOrNull() as? PcFailure)?.issue
        assertEquals(
            PcStatus("running", "system", false),
            read(call, relayResponse(call, 200, rawOk, proof())),
        )
        for ((http, text, issue) in listOf(
            Triple(401, "unauthorized", PcIssue.REVOKED),
            Triple(403, "denied", PcIssue.DENIED),
            Triple(409, "busy", PcIssue.BUSY),
            Triple(409, "rolled_back", PcIssue.ROLLED_BACK),
            Triple(503, "unavailable", PcIssue.UNAVAILABLE),
            Triple(504, "timeout", PcIssue.TIMEOUT),
            Triple(502, "failed", PcIssue.FAILED),
        )) {
            val body = serviceReply(text, "running").toByteArray(Charsets.UTF_8)
            assertEquals(issue, failure(call, relayResponse(call, http, body, proof(http = http, body = body))))
        }
        for (http in listOf(401, 403, 404, 409, 502, 503, 504)) {
            val text = when (http) {
                401 -> "unauthorized"
                403 -> "denied"
                409 -> "busy"
                503 -> "unavailable"
                504 -> "timeout"
                else -> "failed"
            }
            val body = serviceReply(text, "running").toByteArray(Charsets.UTF_8)
            assertEquals("unsigned outer $http", PcIssue.UNCONFIRMED,
                failure(call, relayResponse(call, http, body, proof = null)))
            assertEquals("forged outer $http", PcIssue.UNCONFIRMED,
                failure(call, relayResponse(call, http, body, proof = "0".repeat(64))))
        }
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, null)))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof()) {
            it.header("Content-Type", "text/html")
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, "0".repeat(64))))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof().uppercase())))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof().dropLast(1))))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof() + "0")))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 201, rawOk, proof())))
        val changed = rawOk.copyOf().also { it[it.lastIndex - 1] = '!'.code.toByte() }
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, changed, proof())))
        val other = PcRelay.request(key, PcRequest.STATUS, epoch, "00112233445566778899aabbccddeefe")
        assertEquals(PcIssue.UNCONFIRMED, failure(other, relayResponse(other, 200, rawOk, proof())))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof(call.op)) {
            it.addHeader("X-Litz-PC-Proof", proof())
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof()) {
            it.addHeader("Content-Length", rawOk.size.toString())
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof()) {
            it.addHeader("X-Synthetic", "a").addHeader("X-Synthetic", "b")
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof()) {
            it.header("Content-Encoding", "gzip")
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof()) {
            it.header("Transfer-Encoding", "chunked")
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 302, rawOk, proof()) {
            it.header("Location", "https://test.invalid/redirect")
        }))
        assertEquals(PcIssue.UNCONFIRMED, failure(call, relayResponse(call, 200, rawOk, proof()) {
            it.header("Content-Length", (rawOk.size + 1).toString())
        }))
        assertEquals(PcIssue.UNCONFIRMED,
            failure(call, relayResponse(call, 200, rawOk, proof(), includeLength = false)))
        val empty = ByteArray(0)
        assertEquals(PcIssue.UNCONFIRMED,
            failure(call, relayResponse(call, 200, empty, proof(body = empty))))
        val maxBody = ok.padEnd(2048).toByteArray(Charsets.UTF_8)
        assertEquals(
            PcStatus("running", "system", false),
            read(call, relayResponse(call, 200, maxBody, proof(body = maxBody))),
        )
        val tooLarge = ok.padEnd(2049).toByteArray(Charsets.UTF_8)
        assertEquals(PcIssue.UNCONFIRMED,
            failure(call, relayResponse(call, 200, tooLarge, proof(body = tooLarge))))
    }

    @Test fun relayModeIsExplicitNeverFallsBackAndCleansOnSwitchAndForget() = runBlocking {
        // A failed commit may still mutate memory. The next attempt must
        // explicitly persist the same selection, even if the key is absent.
        var disk: String? = "registered"
        var memory = disk
        val revisions = mutableSetOf<String>()
        fun recreated() = PcActions(
            { true }, { code() }, {}, { null },
            relayConsent = { disk },
            currentScope = { "registered" },
            saveRelay = { scope ->
                commitRelay(scope) { value, revision ->
                    memory = value
                    check(revisions.add(revision))
                    val succeeded = revisions.size > 1
                    if (succeeded) disk = value
                    succeeded
                }
            },
        )
        val retry = recreated()
        assertEquals(PcIssue.STORAGE, retry.setRelay(false).issue)
        assertNull(memory)
        assertEquals(PcMode.RELAY, retry.state.value.mode)
        assertEquals(PcMode.RELAY, recreated().state.value.mode)
        assertNull(retry.setRelay(false).issue)
        assertEquals(2, revisions.size)
        assertEquals(PcMode.DIRECT, recreated().state.value.mode)
        val phone = Phone(null)
        phone.answer = { PcStatus("running", "system", false) }
        assertNull(phone.console.perform(PcAction.PAIR, code()).issue)
        assertEquals(code(), phone.secret)
        assertFalse(phone.relay)
        assertEquals(PcMode.DIRECT, phone.console.state.value.mode)
        val directCalls = phone.calls.size
        val on = phone.console.setRelay(true)
        assertNull(on.issue)
        assertEquals(PcMode.RELAY, on.mode)
        assertTrue(phone.relay)
        assertEquals(code(), phone.secret)
        assertEquals(directCalls, phone.calls.size)
        assertTrue(phone.relayCalls.isEmpty())
        assertEquals(PcMode.RELAY, phone.console.state.value.mode)
        assertNull(phone.console.perform(PcAction.CHECK).issue)
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        assertEquals(directCalls, phone.calls.size)
        phone.relayCalls.clear()
        phone.relayAnswer = { PcStatus("running", "unknown", false) }
        assertEquals(PcIssue.UNKNOWN, phone.console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        assertEquals(directCalls, phone.calls.size)
        phone.relayCalls.clear()
        phone.relayAnswer = { op ->
            if (op == PcRequest.STATUS) PcStatus("running", "system", false)
            else throw SocketTimeoutException()
        }
        assertEquals(PcIssue.TIMEOUT, phone.console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.STATUS, PcRequest.TUN), phone.relayCalls)
        assertEquals(directCalls, phone.calls.size)
        phone.relayCalls.clear()
        phone.relayAnswer = { throw PcFailure(PcIssue.UNCONFIRMED) }
        val untrusted = phone.console.perform(PcAction.START)
        assertEquals(PcIssue.UNCONFIRMED, untrusted.issue)
        assertEquals("结果未确认", PcTile.RUST.subtitle(phone.console.state.value, true, true))
        assertEquals(listOf(PcRequest.START), phone.relayCalls)
        assertEquals(directCalls, phone.calls.size)
        phone.relayCalls.clear()
        assertEquals(PcIssue.UNCONFIRMED, phone.console.perform(PcAction.CHECK).issue)
        assertEquals("结果未确认", PcTile.RUST.subtitle(phone.console.state.value, true, true))
        assertEquals("结果未确认", PcTile.BETT.subtitle(phone.console.state.value, true, true))
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        assertEquals(directCalls, phone.calls.size)
        phone.denied = PcIssue.LOCKED
        assertEquals(PcIssue.LOCKED, phone.console.perform(PcAction.CHECK).issue)
        phone.denied = PcIssue.BLOCKED
        assertEquals(PcIssue.BLOCKED, phone.console.setRelay(false).issue)
        assertTrue(phone.relay)
        phone.denied = PcIssue.LOCAL
        assertEquals(PcIssue.LOCAL, phone.console.perform(PcAction.CHECK).issue)
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        phone.denied = null
        phone.relayCalls.clear()
        val off = phone.console.setRelay(false)
        assertNull(off.issue)
        assertEquals(PcMode.DIRECT, off.mode)
        assertFalse(phone.relay)
        assertEquals(code(), phone.secret)
        assertEquals(PcMode.DIRECT, phone.console.state.value.mode)
        assertNull(phone.console.perform(PcAction.CHECK).issue)
        assertEquals(directCalls + 1, phone.calls.size)
        assertTrue(phone.relayCalls.isEmpty())
        assertNull(phone.console.setRelay(true).issue)
        assertTrue(phone.relay)
        assertNull(phone.console.perform(PcAction.FORGET).issue)
        assertNull(phone.secret)
        assertFalse(phone.relay)
        assertFalse(phone.console.state.value.paired)
        assertEquals(PcMode.DIRECT, phone.console.state.value.mode)
    }

    @Test fun relayFirstPairUsesExplicitChoiceAndNeverFallsBack() = runBlocking {
        val offline = Phone(null)
        offline.beforeRelay = { throw SSLHandshakeException("fixture") }
        assertEquals(PcIssue.RELAY_OFFLINE,
            offline.console.perform(PcAction.PAIR, code(), relay = true).issue)
        assertNull(offline.secret)
        assertTrue(offline.calls.isEmpty())
        val phone = Phone(null)
        phone.relayAnswer = { throw PcFailure(PcIssue.DENIED) }
        assertEquals(PcIssue.DENIED, phone.console.perform(PcAction.PAIR, code(), relay = true).issue)
        assertNull(phone.secret)
        assertFalse(phone.relay)
        assertTrue(phone.calls.isEmpty())
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        phone.relayCalls.clear()
        phone.relayAnswer = { op ->
            assertNull(phone.secret)
            PcStatus("stopped", "tun", false)
        }
        assertNull(phone.console.perform(PcAction.PAIR, code(), relay = true).issue)
        assertEquals(code(), phone.secret)
        assertTrue(phone.relay)
        assertEquals(PcMode.RELAY, phone.console.state.value.mode)
        assertTrue(phone.calls.isEmpty())
        assertNull(phone.console.perform(PcAction.FORGET).issue)
        assertNull(phone.secret)
        assertFalse(phone.relay)
        phone.relayCalls.clear()
        phone.calls.clear()
        phone.answer = { PcStatus("stopped", "tun", false) }
        assertNull(phone.console.perform(PcAction.PAIR, code()).issue)
        assertFalse(phone.relay)
        assertEquals(listOf(PcRequest.STATUS), phone.calls)
        assertTrue(phone.relayCalls.isEmpty())
        val unpaired = Phone(null)
        assertEquals(PcIssue.UNPAIRED, unpaired.console.setRelay(true).issue)
        assertFalse(unpaired.relay)
        val orphan = Phone(null, initialRelay = true)
        assertNull(orphan.console.setRelay(false).issue)
        assertFalse(orphan.relay)
    }

    @Test fun relaySwitchChecksModeAndRechecksGuardBeforeAction() = runBlocking {
        val phone = Phone(code(), initialRelay = true)
        phone.binding = null
        for (action in listOf(PcAction.START, PcAction.SWITCH, PcAction.CHECK, PcAction.TUN)) {
            assertEquals(PcIssue.RELAY_BINDING, phone.console.perform(action).issue)
        }
        assertEquals(PcIssue.RELAY_BINDING, phone.console.perform(PcAction.PAIR, code(), relay = true).issue)
        assertEquals(PcIssue.RELAY_BINDING, phone.console.setRelay(true).issue)
        phone.binding = "different-server"
        assertEquals(PcIssue.RELAY_BINDING, phone.console.perform(PcAction.CHECK).issue)
        assertNull(phone.console.setRelay(false).issue)
        assertEquals(code(), phone.secret)
        assertNull(phone.console.setRelay(true).issue)
        phone.beforeRelay = { phone.binding = null }
        assertEquals(PcIssue.RELAY_BINDING, phone.console.perform(PcAction.START).issue)
        phone.beforeRelay = {}
        phone.binding = "different-server"
        assertEquals(PcMode.RELAY, phone.console.state.value.mode)
        phone.denied = PcIssue.BLOCKED
        assertEquals(PcIssue.BLOCKED, phone.console.perform(PcAction.START).issue)
        assertTrue(phone.relayCalls.isEmpty())
        assertTrue(phone.calls.isEmpty())
        phone.denied = null
        phone.relayAnswer = { op ->
            if (op == PcRequest.STATUS) {
                phone.denied = PcIssue.LOCKED
                PcStatus("running", "system", false)
            } else PcStatus("running", "system", false)
        }
        assertEquals(PcIssue.LOCKED, phone.console.perform(PcAction.SWITCH).issue)
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        assertTrue(phone.calls.isEmpty())
    }

    @Test fun explicitRelayChoiceIsAvailableInFirstPairingAndConnectionPanel() {
        val phone = Phone(null)
        ui.setContent {
            ChajianTheme {
                ComputerActionsDialog(phone.console, true, {})
            }
        }
        ui.onNodeWithText("验证并配对").assertIsNotEnabled()
        ui.onNodeWithTag("pc-pair-relay").performScrollTo().assertIsOff()
        ui.onNodeWithTag("pc-pair-code").performScrollTo().performTextInput(code())
        ui.onNodeWithTag("pc-pair-relay").performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText("验证并配对").assertIsEnabled()
        click("验证并配对")
        awaitText("已配对电脑")
        assertTrue(phone.secret == code())
        assertTrue(phone.relay)
        assertEquals(listOf(PcRequest.STATUS), phone.relayCalls)
        assertTrue(phone.calls.isEmpty())
        ui.onNodeWithTag("pc-relay-mode").performScrollTo().assertIsOn()
        phone.relayAnswer = { PcStatus("running", "system", false) }
        click("查询状态")
        awaitText("状态已更新")
        assertEquals(listOf(PcRequest.STATUS, PcRequest.STATUS), phone.relayCalls)
        assertTrue(phone.calls.isEmpty())
        ui.onNodeWithTag("pc-relay-mode").performScrollTo().performClick()
        awaitText("已切换为直连电脑")
        assertFalse(phone.relay)
        assertEquals(code(), phone.secret)
        ui.onNodeWithTag("pc-relay-mode").assertIsOff()
        click("查询状态")
        awaitText("状态已更新")
        assertEquals(listOf(PcRequest.STATUS), phone.calls)
        ui.onNodeWithTag("pc-relay-mode").performScrollTo().performClick()
        awaitText("已切换为通过服务端连接")
        assertTrue(phone.relay)
        click("断开并忘记电脑")
        click("确认断开")
        awaitText("已断开电脑")
        assertNull(phone.secret)
        assertFalse(phone.relay)
        assertEquals(PcMode.DIRECT, phone.console.state.value.mode)
        ui.onNodeWithTag("pc-pair-relay").assertIsOff()
    }
}
