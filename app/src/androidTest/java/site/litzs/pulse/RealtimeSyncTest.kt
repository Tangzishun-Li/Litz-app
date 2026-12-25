package site.litzs.pulse

import android.content.ClipData
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.sync.*
import site.litzs.pulse.ui.ScanLuma
import site.litzs.pulse.ui.theme.ChajianTheme

class RealtimeSyncTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val address = "https://sync.example.org/litz-sync/v1/"
    private val firstCode = "O-" + "AZ27".repeat(6) + "BC"
    private val secret = SyncCipher.generate()
    private val account = SyncAccount(address, "ac".repeat(8), true, "01".repeat(16), "t".repeat(43), secret)
    private val cipher = SyncCipher(secret)
    private val local = "private-installation-scope"
    private val id = "playlist-" + "12".repeat(16)

    private fun item(title: String?, at: Long = 1000) = SyncItem(id, at, title?.let {
        JSONObject().put("version", 1).put("title", it).put("songs", JSONArray())
    })

    private inner class Library : SyncSource {
        var active: String? = local
        var visible = true
        var ready = true
        var current: SyncItem? = null
        var applied = 0
        override suspend fun scope(kind: String) = active
        override suspend fun scan(kind: String, scope: String) = listOfNotNull(current)
        override fun canSend(kind: String, scope: String, item: SyncItem) = visible
        override suspend fun apply(kind: String, scope: String, item: SyncItem, expected: SyncItem?): Boolean {
            if (!ready || scope != active || current !== expected) return false
            current = item
            applied++
            return true
        }
    }

    /** Captures only the protocol. It never decrypts an upload. */
    private inner class Relay : SyncRelay {
        var failPull = false
        var loseAck = false
        var onPull: () -> Unit = {}
        var current: JSONObject? = null
        var requests = 0
        val uploads = mutableListOf<JSONObject>()
        override suspend fun post(action: String, body: JSONObject): JSONObject {
            requests++
            return when (action) {
                "pull" -> {
                    if (failPull) throw IOException()
                    onPull()
                    val after = body.getLong("after")
                    val latest = current?.takeIf { it.getLong("rev") > after }
                    val rows = JSONArray()
                    if (latest != null) rows.put(latest)
                    JSONObject().put("cursor", latest?.getLong("rev") ?: after).put("rows", rows).put("more", false)
                }
                "push" -> {
                    uploads += body
                    val rev = current?.getLong("rev") ?: 0L
                    if (rev != body.getLong("base")) return JSONObject().put("current", checkNotNull(current))
                    current = JSONObject(body.toString()).put("rev", rev + 1)
                    if (loseAck) {
                        loseAck = false
                        throw IOException()
                    }
                    JSONObject().put("rev", rev + 1)
                }
                else -> error("Unexpected action")
            }
        }
    }

    private fun journal(block: suspend (File) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("sync-fixture-", ".sqlite", app.cacheDir)
        try { runBlocking { block(file) } }
        finally { SQLiteDatabase.deleteDatabase(file) }
    }

    private fun enabled(kind: String = "playlist") = account.withAccess(mapOf(kind to local), true)

    @Test fun entryMakesPairingExplicitAndNeverEnablesDataOnItsOwn() {
        // The real entry sits inside the settings page, clear of system touch targets.
        val host = ui.activity
        ui.runOnUiThread { host.enableEdgeToEdge() }
        ui.setContent {
            ChajianTheme { Column(Modifier.systemBarsPadding()) { RealtimeSyncEntry() } }
        }
        // Share the original wall-clock budget across focus, one touch and the account read.
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        fun await(stage: String, ready: () -> Boolean) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            check(remaining > 0) { "Timed out waiting for $stage" }
            ui.waitUntil(stage, remaining, ready)
        }
        await("sync entry window focus") {
            ui.runOnUiThread { host.hasWindowFocus() && host.window.decorView.isShown }
        }
        val entry = ui.onNodeWithText("跨设备同步").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val node = entry.fetchSemanticsNode()
        ui.runOnUiThread {
            val decor = host.window.decorView
            val bars = checkNotNull(ViewCompat.getRootWindowInsets(decor)).getInsets(WindowInsetsCompat.Type.systemBars())
            val tap = node.boundsInWindow.center
            check(tap.x >= bars.left && tap.x < decor.width - bars.right &&
                tap.y >= bars.top && tap.y < decor.height - bars.bottom) { "Sync entry touch overlaps system bars" }
        }
        entry.performTouchInput { click(center) }
        // The dialog header is present even while the IO-backed account lookup is pending.
        val done = ui.onNode(hasText("完成") and hasAnyAncestor(isDialog()))
        await("sync dialog after entry touch") { done.isDisplayed() }
        await("unpaired form after account lookup") {
            ui.onAllNodesWithText("确认配对").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("确认配对").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        ui.onNodeWithText("授权并开启同步").assertDoesNotExist()
        done.assertIsDisplayed().assertIsEnabled().performClick()
        ui.waitForIdle()
        done.assertDoesNotExist()
        ui.onNodeWithText("确认配对").assertDoesNotExist()
    }

    @Test fun syntheticOwnerQrAndPlainTextShareTheExactTwoLineContract() {
        val target = "https://sync.example.org:8443/litz-sync/v1/"
        val text = "$target\n$firstCode"
        val qr = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 320, 320)
        val pixels = ByteBuffer.wrap(ByteArray(320 * 320) {
            (if (qr[it % 320, it / 320]) 0 else 255).toByte()
        })
        val camera = ScanLuma()
        val decoded = try { camera.read(pixels, 320, 1, 0, 0, 320) } finally { camera.release() }
        assertEquals(text, decoded)
        for (raw in listOf(checkNotNull(decoded), text + "\n", text.replace("\n", "\r\n"),
            text.replace("\n", "\r\n") + "\r\n")) {
            val result = checkNotNull(OwnerSetup.parse(raw))
            assertEquals(target, result.address)
            assertEquals(firstCode, result.code)
            assertFalse(result.toString().contains(firstCode))
            assertEquals(target, OwnerSetup.fromClip(ClipData.newPlainText("fixture", raw))?.address)
        }
    }

    @Test fun ownerSetupRejectsOtherRolesHiddenFieldsAndNonTextClipboardItems() {
        val text = "$address\n$firstCode"
        val badAddresses = listOf(
            "https://sync.example.org", address.dropLast(1), address.replace("https:", "http:"),
            address.replace("://", "://member@"), address + "?x", address + "#fragment",
            address.replace("v1/", "v1/../v1/"), address.replace("v1/", "v1%2F"),
            address.replace("sync.example", "sync\\example"), address.replace(".org/", ".org:/"),
            address.replace(".org/", ".org:65536/"), address.replace(".org/", ".org:0/"),
            address.replace("sync.example", "非ASCII.example"), " $address", "$address ",
            "https://" + "a.".repeat(240) + "example.org/litz-sync/v1/",
        )
        for (bad in badAddresses) assertNull(OwnerSetup.parse("$bad\n$firstCode"))
        val badCodes = listOf(firstCode.drop(1), firstCode + "A", firstCode.lowercase(),
            firstCode.replace("O-", "M-"), firstCode.replace("O-", "R-"), "O-" + "0".repeat(26),
            firstCode.dropLast(1) + "8", firstCode + " ", " " + firstCode)
        for (bad in badCodes) assertNull(OwnerSetup.parse("$address\n$bad"))
        for (bad in listOf("", text + "\n$secret", text + "\r\n\r\n", text + "\n\n",
            text + "\r", text.replace("\n", "\r"), "\n$text", text + "\u0000", "\uFEFF$text")) {
            assertNull(OwnerSetup.parse(bad))
        }
        assertNull(OwnerSetup.fromClip(null))
        assertNull(OwnerSetup.fromClip(ClipData.newPlainText("fixture", text).apply {
            addItem(ClipData.Item("extra"))
        }))
        assertNull(OwnerSetup.fromClip(ClipData.newHtmlText("fixture", text, "<b>fixture</b>")))
        assertNull(OwnerSetup.fromClip(ClipData.newRawUri("fixture", android.net.Uri.parse("content://example.invalid/test"))))
    }

    @Test fun pasteIsUserInitiatedClearsOldKeyAndOnlyConfirmationSubmits() {
        var reads = 0
        var submissions = 0
        var clip = ClipData.newPlainText("fixture", "$address\nM-" + "A".repeat(26))
        ui.setContent {
            ChajianTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    JoinPanel(false, { submissions++ }, null) { reads++; clip }
                }
            }
        }
        ui.onNodeWithText("扫描首机配对码").assertExists()
        ui.onNodeWithTag("sync-pair-secret").performScrollTo().performTextReplacement(secret)
        ui.runOnIdle { assertEquals(0, reads) }
        fun paste() = ui.onNodeWithText("粘贴首机配对信息").performScrollTo().performClick()
        paste()
        ui.onNodeWithText("原输入未变", substring = true).assertExists()
        ui.onNodeWithText("确认配对").assertIsNotEnabled()
        ui.runOnIdle { clip = ClipData.newPlainText("fixture", "$address\r\n$firstCode\r\n") }
        paste()
        ui.onNodeWithText("已填入首机配对信息", substring = true).assertExists()
        ui.onNodeWithTag("sync-pair-secret").assertDoesNotExist()
        ui.onNodeWithText("确认配对").assertIsEnabled()
        ui.onNodeWithTag("sync-pair-code").performScrollTo().performTextReplacement("M-" + "B".repeat(26))
        ui.onNodeWithTag("sync-pair-secret").assertExists()
        ui.onNodeWithText("确认配对").assertIsNotEnabled()
        paste()
        ui.runOnIdle {
            assertEquals(3, reads)
            assertEquals(0, submissions)
        }
        ui.onNodeWithText("确认配对").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(1, submissions) }
    }


    @Test fun newPairingPersistsExplicitServerGrantsIncludingEmpty() = runBlocking {
        val relay = SyncRelay { action, body ->
            assertEquals("pair", action)
            JSONObject().put("v", 2).put("device", account.device).put("owner", false)
                .put("token", account.token).put("vault", account.vault)
                .put("grants", body.getJSONArray("grants"))
        }
        val invite = "M-" + "Q".repeat(26)
        val empty = SyncPairing.join(address, invite, secret, emptySet(), relay)
        assertEquals(emptySet<String>(), empty.serverGrants)
        assertFalse(empty.allowsServer("read"))
        val subset = SyncPairing.join(address, invite, secret, setOf("read", "star"), relay)
        assertEquals(setOf("read", "star"), subset.serverGrants)
        assertTrue(subset.allowsServer("read"))
        assertFalse(subset.allowsServer("playlist"))
        val legacy = SyncAccount(address, "cd".repeat(8), false, account.vault, "u".repeat(43), secret)
        assertNull(legacy.serverGrants)
        assertTrue(legacy.allowsServer("interest"))
        val full = SyncPairing.join(address, invite, secret, syncKinds.keys, relay)
        assertEquals(syncKinds.keys, full.serverGrants)
        assertTrue(syncKinds.keys.all { full.allowsServer(it) })
    }

    @Test fun serverGrantReadbackUsesCurrentDeviceRowAndFailsClosedOnUnknown() = runBlocking {
        val member = SyncAccount(address, "ef".repeat(8), false, account.vault, "v".repeat(43), secret)
        val devices = SyncRelay { action, _ ->
            assertEquals("devices", action)
            JSONObject().put("v", 2).put("devices", JSONArray(listOf(
                JSONObject().put("device", member.device).put("owner", false)
                    .put("grants", JSONArray(listOf("read"))).put("legacy", false),
            )))
        }
        val refreshed = SyncPairing.selfDevice(member, devices)
        assertFalse(refreshed.legacy)
        assertEquals(setOf("read"), refreshed.grants)
        val legacyRelay = SyncRelay { _, _ ->
            JSONObject().put("v", 2).put("devices", JSONArray(listOf(
                JSONObject().put("device", member.device).put("owner", false)
                    .put("grants", JSONArray(syncKinds.keys.sorted())).put("legacy", true),
            )))
        }
        assertTrue(SyncPairing.selfDevice(member, legacyRelay).legacy)
        val missingRelay = SyncRelay { _, _ ->
            JSONObject().put("v", 2).put("devices", JSONArray(listOf(
                JSONObject().put("device", member.device).put("owner", false).put("legacy", false),
            )))
        }
        val unknown = SyncPairing.selfDevice(member, missingRelay)
        assertFalse(unknown.legacy)
        assertTrue("missing non-legacy grants must fail closed", unknown.grants.isEmpty())
        val wrongOwner = SyncRelay { _, _ ->
            JSONObject().put("v", 2).put("devices", JSONArray(listOf(
                JSONObject().put("device", member.device).put("owner", true)
                    .put("grants", JSONArray(listOf("read"))).put("legacy", false),
            )))
        }
        assertTrue(runCatching { SyncPairing.selfDevice(member, wrongOwner) }.isFailure)
    }

    @Test fun syncAccountStoreKeepsLegacyAndExplicitEmptyDistinct() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SyncAccountStore(context)
        val previous = store.load()
        try {
            store.save(account)
            val legacy = checkNotNull(store.load())
            assertNull(legacy.serverGrants)
            assertTrue(legacy.allowsServer("star"))
            val empty = account.withServerGrants(emptySet())
            store.save(empty)
            val loadedEmpty = checkNotNull(store.load())
            assertEquals(emptySet<String>(), loadedEmpty.serverGrants)
            assertFalse(loadedEmpty.allowsServer("read"))
            val subset = account.withServerGrants(setOf("read", "star"))
            store.save(subset)
            assertEquals(setOf("read", "star"), checkNotNull(store.load()).serverGrants)
        } finally {
            store.save(previous)
        }
    }

    @Test fun serverGrantRestrictionFiltersStaleSelectionBeforeNetwork() = journal { file ->
        val restricted = account.withServerGrants(setOf("playlist"))
        val stale = restricted.withAccess(mapOf("playlist" to local, "history" to local), true)
        val data = Library()
        data.current = item("Allowed")
        val relay = Relay()
        SyncJournal(file).use { db ->
            val failure = runCatching { SyncEngine(stale, data, db, relay).step() }.exceptionOrNull()
            assertTrue(failure is SyncScopeChanged)
            assertEquals("unauthorized kind must not reach transport", 0, relay.requests)
        }
        val prefs = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("sync-test-" + file.name, 0)
        val recording = RecordingGrant(prefs) {}
        try {
            val cleaned = stale.reviewGrants(data, recording)
            assertEquals(setOf("playlist"), cleaned.grants.keys)
            assertTrue(cleaned.running)
            val none = account.withServerGrants(emptySet())
                .withAccess(mapOf("playlist" to local), true)
                .reviewGrants(data, recording)
            assertTrue(none.grants.isEmpty())
            assertFalse(none.running)
            val legacy = account.withAccess(mapOf("playlist" to local), true)
                .reviewGrants(data, recording)
            assertEquals(setOf("playlist"), legacy.grants.keys)
        } finally {
            prefs.edit().clear().commit()
            InstrumentationRegistry.getInstrumentation().targetContext
                .deleteSharedPreferences("sync-test-" + file.name)
        }
    }

    @Test fun syncDialogShowsEmptyServerGrantRestrictionAndKeepsLegacyCompatible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SyncAccountStore(context)
        val previous = store.load()
        val empty = account.withServerGrants(emptySet())
        try {
            store.save(empty)
            ui.setContent {
                ChajianTheme { Column(Modifier.systemBarsPadding()) { RealtimeSyncEntry() } }
            }
            ui.onNodeWithText("跨设备同步").performClick()
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText("当前设备服务端授权", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("当前设备服务端授权：无（任何类别均不可读写）").assertIsDisplayed()
            assertTrue(
                ui.onAllNodesWithText("当前设备未获服务端同步授权任何类别", substring = true)
                    .fetchSemanticsNodes().isNotEmpty(),
            )
            ui.onNodeWithText("核对当前设备授权").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("授权并开启同步").assertIsNotEnabled()
            assertTrue(
                ui.onAllNodesWithText("当前设备未获此同步类别的服务端授权", substring = true)
                    .fetchSemanticsNodes().isNotEmpty(),
            )
            ui.onNodeWithText("完成").performClick()
            ui.waitForIdle()
        } finally {
            store.save(previous)
        }
    }

    @Test fun pairUsesOnlyCodeAndKeyCheckAndOnlyTrustedRoutes() = runBlocking {
        val invalid = listOf("http://sync.example.org", "https://u:p@sync.example.org",
            address + "?x", address + "#x", address + "other", address + "../v1/")
        invalid.forEach { assertTrue(runCatching { syncAddress(it) }.isFailure) }
        assertEquals(address, syncAddress("https://sync.example.org"))
        var request: JSONObject? = null
        val relay = SyncRelay { action, body ->
            assertEquals("pair", action)
            request = body
            JSONObject().put("v", 2).put("device", account.device).put("owner", false)
                .put("token", account.token).put("vault", account.vault)
                .put("grants", JSONArray(listOf("read", "star")))
        }
        val invite = "M-" + "Z".repeat(26)
        assertTrue(runCatching { SyncPairing.join(address, invite, "bad", emptySet(), relay) }.isFailure)
        assertNull(request)
        val joined = SyncPairing.join(address, invite, secret, setOf("read", "star"), relay)
        val sent = checkNotNull(request)
        assertEquals(4, sent.length())
        assertEquals(2, sent.getInt("v"))
        assertEquals(invite, sent.getString("code"))
        assertEquals(cipher.check(), sent.getString("check"))
        assertEquals(listOf("read", "star"), sent.getJSONArray("grants").let { array ->
            List(array.length()) { array.getString(it) }
        })
        assertFalse(joined.running)
        assertTrue(joined.grants.isEmpty())
        assertEquals(setOf("read", "star"), joined.serverGrants)
        assertFalse(joined.toString().contains(account.token))
        assertTrue(runCatching {
            SyncPairing.join(address, invite.replace("M-", "R-"), secret, emptySet(), relay)
        }.isFailure)
        assertEquals(0, request!!.getJSONArray("grants").length())
    }

    @Test fun syncV2InvitesDevicesRevokeAndOldServiceNeverGrantLegacyFullAccess() = runBlocking {
        val seen = mutableListOf<Pair<String, JSONObject>>()
        val member = "ab".repeat(8)
        val relay = SyncRelay { action, body ->
            seen += action to body
            when (action) {
                "pair" -> JSONObject().put("v", 2).put("device", account.device)
                    .put("owner", false).put("token", account.token).put("vault", account.vault)
                    .put("grants", body.getJSONArray("grants"))
                "invite" -> JSONObject().put("v", 2).put("code", "M-" + "B".repeat(26))
                    .put("expires", System.currentTimeMillis() / 1000 + 600)
                    .put("grants", body.getJSONArray("grants"))
                "devices" -> JSONObject().put("v", 2).put("devices", JSONArray(listOf(
                    JSONObject().put("device", account.device).put("owner", true)
                        .put("grants", JSONArray(listOf("read", "star"))).put("legacy", false),
                    JSONObject().put("device", member).put("owner", false)
                        .put("grants", JSONArray(listOf("read"))).put("legacy", false),
                )))
                "revoke" -> JSONObject().put("v", 2).put("device", body.getString("device"))
                    .put("revoked", true)
                "cancel" -> JSONObject().put("v", 2).put("cancelled", true)
                else -> error("unexpected action $action")
            }
        }
        val owner = SyncAccount(address, "ac".repeat(8), true, "01".repeat(16), "t".repeat(43), secret)
        val invite = SyncPairing.invite(owner, setOf("read", "star"), relay)
        assertEquals(setOf("read", "star"), invite.grants)
        assertEquals(2, seen.last().second.getInt("v"))
        assertTrue(runCatching { SyncPairing.invite(owner, setOf("unknown"), relay) }.isFailure)
        assertEquals(1, seen.size)

        val devices = SyncPairing.list(owner, relay)
        assertEquals(setOf("read", "star"), devices.first { it.device == owner.device }.grants)
        assertEquals(true, seen.last().second.let { it.getInt("v") == 2 && it.length() == 1 })
        val memberAccount = SyncAccount(address, member, false, "01".repeat(16), "u".repeat(43), secret)
        assertTrue(runCatching { SyncPairing.list(memberAccount, relay) }.isFailure)
        assertEquals(1, seen.count { it.first == "devices" })
        assertEquals(true, SyncPairing.revoke(owner, member, relay))
        assertEquals(member, seen.last().second.getString("device"))
        assertEquals(2, seen.last().second.getInt("v"))
        assertEquals(true, SyncPairing.cancel(owner, relay))
        assertEquals(2, seen.last().second.getInt("v"))

        val legacyServer = SyncRelay { _, _ ->
            JSONObject().put("device", account.device).put("owner", false)
                .put("token", account.token).put("vault", account.vault)
        }
        val old = runCatching {
            SyncPairing.join(address, "M-" + "C".repeat(26), secret, setOf("read"), legacyServer)
        }.exceptionOrNull()
        assertTrue(old is SyncFault)
        assertTrue((old as SyncFault).hint.contains("不支持按设备选择同步授权"))
    }

    @Test fun pythonAndRustInteroperabilityVectorMatchesAndroidAndBindsAllHeaders() {
        // Fixed synthetic material: bytes 0..63. Python cryptography AESGCM used IV 0..11.
        val box = SyncCipher(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(64) { it.toByte() }))
        val key = "b1feeb06b2613d2776665fccc2bf46354154581eed5d57c3c01c3b2fd2e17751"
        val body = "AAECAwQFBgcICQoLPCC_f-ff4GvhIO7n2JoMQLa3slXFGmodDQbQ5CgINdM0cZudmqAn-UHFSoy95h1ZzHVC4DWyyrxW8k5GdZDX1MEL9krj4RZRLGSbXNyjLIxd5qwWEwdxUpuc8r8d3Jv7qpQsg4Z7szjoeUzBIRpPXYBWTomXrFH2KN1t72d25ugzwuVOIz9q-yrNatJStCuxFM64aEhss6gs1di-ml5b536U5HAipQ"
        val row = JSONObject().put("kind", "playlist").put("key", key).put("op", "f".repeat(32))
            .put("base", 7).put("box", body)
        assertEquals("3deab448d40eef4a6c637504a9c3524884125887737a1c40e114030a82c7d50c", box.check())
        val decoded = box.open(account.vault, "playlist", row)
        assertEquals("playlist-" + "5a".repeat(16), decoded.id)
        assertEquals("合成列表", decoded.value!!.getString("title"))
        assertEquals(1700000000123L, decoded.modifiedMs)
        assertTrue(runCatching { box.open("a".repeat(32), "playlist", row) }.isFailure)
        for ((field, change) in mapOf("kind" to "history", "base" to 8, "key" to "a".repeat(64),
            "op" to "a".repeat(32), "box" to ("B" + body.drop(1)))) {
            val bad = JSONObject(row.toString()).put(field, change)
            assertTrue(runCatching { box.open(account.vault, "playlist", bad) }.isFailure)
        }
    }

    @Test fun permissionAccountAndVisibilityAreCheckedAgainOnLateResponses() = journal { file ->
        val relay = Relay()
        val data = Library()
        data.current = item("Private")
        SyncJournal(file).use { db ->
            SyncEngine(account, data, db, relay).step()
            data.active = "other"
            val engine = SyncEngine(enabled(), data, db, relay)
            assertTrue(runCatching { engine.step() }.exceptionOrNull() is SyncScopeChanged)
            assertEquals(0, relay.requests)
            data.active = local
            relay.onPull = { data.active = null }
            assertTrue(runCatching { engine.step() }.exceptionOrNull() is SyncScopeChanged)
            data.active = local
            relay.onPull = { data.visible = false }
            engine.step()
            assertTrue(relay.uploads.isEmpty())
            assertEquals(0, data.applied)
        }
    }

    @Test fun disablingRecordingRevokesOnlyHistoryAcrossRapidResumeAndLateResponses() = journal { file ->
        val driver = InstrumentationRegistry.getInstrumentation()
        val app = driver.targetContext
        val prefs = app.getSharedPreferences(file.name, 0)
        var events = 0
        val recording = RecordingGrant(prefs) { events++ }
        prefs.registerOnSharedPreferenceChangeListener(recording)
        try {
            val both = account.withAccess(linkedMapOf("history" to local, "playlist" to local), true)
            val library = Library()
            var record = true
            val source = object : SyncSource by library {
                override suspend fun scope(kind: String) = if (kind == "history" && !record) null else local
                override suspend fun scan(kind: String, scope: String) =
                    if (kind == "history") emptyList() else library.scan(kind, scope)
            }
            driver.runOnMainSync {
                prefs.edit().putBoolean("record", false).apply()
                prefs.edit().putBoolean("record", true).apply()
            }
            assertEquals(2, events)
            val fresh = RecordingGrant(prefs) {}
            assertTrue(fresh.revoked)
            val trimmed = both.reviewGrants(source, fresh)
            assertEquals(enabled().grants, trimmed.grants)
            assertTrue(trimmed.running)
            assertFalse(enabled("history").reviewGrants(source, fresh).running)
            val paused = both.withAccess(both.grants, false).reviewGrants(source, fresh)
            assertFalse(paused.running)
            assertEquals(enabled().grants, paused.grants)
            assertTrue(runCatching { fresh.approve(both) }.exceptionOrNull() is SyncScopeChanged)
            fresh.approve(trimmed)
            assertFalse(fresh.revoked)
            val relay = Relay()
            SyncJournal(file).use { db ->
                val engine = SyncEngine(both, source, db, relay)
                record = false
                assertTrue(runCatching { engine.waitForChanges() }.exceptionOrNull() is SyncScopeChanged)
                assertEquals(0, relay.requests)
                record = true
                library.current = item("Still authorized")
                relay.onPull = { record = false }
                val failure = runCatching { engine.step() }.exceptionOrNull() as SyncScopeChanged
                assertEquals("history", failure.kind)
                assertTrue(relay.uploads.isEmpty())
                record = true
                val retained = both.reviewGrants(source, fresh, failure.kind)
                assertEquals(enabled().grants, retained.grants)
                relay.onPull = {}
                SyncEngine(retained, source, db, relay).step()
                assertEquals("playlist", relay.uploads.single().getString("kind"))
            }
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(recording)
            app.deleteSharedPreferences(file.name)
        }
    }

    @Test fun queuedWritesAndUncertainAcknowledgementSurviveProcessRestartWithoutEcho() = journal { file ->
        val relay = Relay()
        val data = Library()
        data.current = item("Offline title")
        val namespace = cipher.namespace(account.vault, "playlist", account.device + "\n" + local)
        relay.failPull = true
        SyncJournal(file).use { db ->
            assertTrue(runCatching { SyncEngine(enabled(), data, db, relay).step() }.isFailure)
            assertEquals(1, db.outstanding(namespace))
        }
        assertFalse(file.readBytes().decodeToString().contains("Offline title"))
        relay.failPull = false
        relay.loseAck = true
        SyncJournal(file).use { db ->
            assertTrue(runCatching { SyncEngine(enabled(), data, db, relay).step() }.exceptionOrNull() is IOException)
            assertEquals(1, db.outstanding(namespace))
        }
        SyncJournal(file).use { db ->
            val engine = SyncEngine(enabled(), data, db, relay)
            assertEquals(0, engine.step().queued)
            data.current = SyncItem(id, 2000, JSONObject().put("songs", JSONArray()).put("title", "Offline title").put("version", 1))
            engine.step()
            data.current = null // Private/absent is not a delete.
            engine.step()
            assertEquals(1, relay.uploads.size)
            assertFalse(relay.uploads.single().toString().contains("Offline title"))
            data.current = item(null, 3000)
            engine.step()
            assertEquals(2, relay.uploads.size)
            assertNull(cipher.open(account.vault, "playlist", relay.uploads.last()).value)
        }
    }

    @Test fun concurrentEditRequiresDecisionAndRejectsStaleChoice() = journal { file ->
        val relay = Relay()
        val data = Library()
        data.current = item("Here")
        relay.current = cipher.seal(account.vault, "playlist", 0, item("There")).put("rev", 1)
        SyncJournal(file).use { db ->
            val engine = SyncEngine(enabled(), data, db, relay)
            // Race the push with a new remote value even when the preceding wait said "unchanged".
            engine.step(pull = false)
            val issue = engine.step().issues.single()
            assertEquals(0, data.applied)
            assertEquals("Here", data.current!!.value!!.getString("title"))
            data.current = item("Edited again")
            assertTrue(runCatching { engine.choose(issue, false) }.exceptionOrNull() is SyncScopeChanged)
            engine.choose(engine.step().issues.single(), true)
            engine.step()
            assertEquals(1L, relay.uploads.last().getLong("base"))
            assertEquals("Edited again", cipher.open(account.vault, "playlist", relay.current!!).value!!.getString("title"))
            relay.current = cipher.seal(account.vault, "playlist", 2, item("Remote final")).put("rev", 3)
            data.current = item("Local change")
            engine.choose(engine.step().issues.single(), false)
            engine.step()
            assertEquals("Remote final", data.current!!.value!!.getString("title"))
            assertEquals(1, data.applied)
            assertEquals(2, relay.uploads.size)
        }
    }

    @Test fun uncertainFirstWriteFollowedByDeletionAndRecoveryCannotResurrectOrEraseSilently() = journal { file ->
        val relay = Relay()
        val data = Library()
        data.current = item(null) // Deletions predating this pairing are never sent.
        SyncJournal(file).use { db ->
            val engine = SyncEngine(enabled(), data, db, relay)
            assertEquals(0, engine.step().queued)
            assertTrue(relay.uploads.isEmpty())
            data.current = item("Removed after a lost acknowledgement")
            relay.loseAck = true
            assertTrue(runCatching { engine.step() }.exceptionOrNull() is IOException)
            data.current = item(null, 4000)
            assertNull(engine.step().issues.single().here!!.value)
            assertEquals(0, data.applied)
            val replacement = SyncAccount(address, "cd".repeat(8), true, account.vault, "r".repeat(43), secret)
                .withAccess(mapOf("playlist" to local), true)
            val fresh = cipher.namespace(account.vault, "playlist", replacement.device + "\n" + local)
            db.rebase(cipher.namespace(account.vault, "playlist", account.device + "\n" + local), fresh)
            assertEquals(0L, db.cursor(fresh))
            val restored = SyncEngine(replacement, data, db, relay)
            val decision = restored.step().issues.single()
            assertNull(decision.here!!.value)
            assertEquals(1, relay.uploads.size)
            restored.choose(decision, true)
            restored.step()
            assertEquals(1L, relay.uploads.last().getLong("base"))
            assertNull(cipher.open(account.vault, "playlist", relay.current!!).value)
        }
    }

    @Test fun invalidPageDoesNotAdvanceCursorAndOversizedItemStaysLocal() = journal { file ->
        val relay = Relay()
        val data = Library()
        data.current = item("a".repeat(49_152))
        SyncJournal(file).use { db ->
            val engine = SyncEngine(enabled(), data, db, relay)
            assertEquals(1, engine.step().oversized)
            assertTrue(relay.uploads.isEmpty())
            val invalid = SyncRelay { action, _ ->
                assertEquals("pull", action)
                JSONObject().put("rows", JSONArray()).put("cursor", 1).put("more", false)
            }
            assertTrue(runCatching { SyncEngine(enabled(), data, db, invalid).step() }.isFailure)
            assertEquals(0L, db.cursor(cipher.namespace(account.vault, "playlist", account.device + "\n" + local)))
            assertEquals(0, data.applied)
        }
    }

    @Test fun deferredRecordAndCursorCommitTogetherAndQueueNeedsConsent() = journal { file ->
        val relay = Relay()
        val data = Library()
        data.ready = false
        relay.current = cipher.seal(account.vault, "playlist", 0, item("Deferred")).put("rev", 1)
        val namespace = cipher.namespace(account.vault, "playlist", account.device + "\n" + local)
        SyncJournal(file).use { db ->
            assertEquals(1, SyncEngine(enabled(), data, db, relay).step().held)
            assertEquals(1L, db.cursor(namespace))
        }
        SyncJournal(file).use { db ->
            data.ready = true
            val engine = SyncEngine(enabled(), data, db, relay)
            engine.step()
            assertEquals("Deferred", data.current!!.value!!.getString("title"))
            val row = cipher.seal(account.vault, "playlist", 1, item("Corrupt")).put("rev", 2)
            relay.current = row.put("base", 0)
            assertTrue(runCatching { engine.step() }.isFailure)
            assertEquals(1L, db.cursor(namespace))
            assertEquals(1, data.applied)
            data.current = null
            val queue = SyncEngine(enabled("queue"), data, db, relay)
            val next = SyncItem("queue", 1100, JSONObject().put("version", 1).put("songs", JSONArray()))
            relay.current = cipher.seal(account.vault, "queue", 0, next).put("rev", 3)
            val decision = queue.step().issues.single()
            assertNull(data.current)
            queue.choose(decision, false)
            assertEquals("queue", data.current!!.id)
            assertEquals(2, data.applied)
        }
    }
}
