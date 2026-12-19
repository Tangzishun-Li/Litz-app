package site.litzs.pulse

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.sync.*
import site.litzs.pulse.ui.theme.ChajianTheme

class RealtimeSyncTest {
    @get:Rule val ui = createComposeRule()
    private val address = "https://sync.example.org/litz-sync/v1/"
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
        ui.setContent { ChajianTheme { RealtimeSyncEntry() } }
        ui.onNodeWithText("跨设备同步").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("确认配对").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("确认配对").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("授权并开启同步").assertDoesNotExist()
        ui.onNodeWithText("完成").performClick()
        ui.onNodeWithText("确认配对").assertDoesNotExist()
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
            JSONObject().put("device", account.device).put("owner", false)
                .put("token", account.token).put("vault", account.vault)
        }
        val invite = "M-" + "Z".repeat(26)
        assertTrue(runCatching { SyncPairing.join(address, invite, "bad", relay) }.isFailure)
        assertNull(request)
        val joined = SyncPairing.join(address, invite, secret, relay)
        val sent = checkNotNull(request)
        assertEquals(2, sent.length())
        assertEquals(invite, sent.getString("code"))
        assertEquals(cipher.check(), sent.getString("check"))
        assertFalse(joined.running)
        assertTrue(joined.grants.isEmpty())
        assertFalse(joined.toString().contains(account.token))
        assertTrue(runCatching { SyncPairing.join(address, invite.replace("M-", "R-"), secret, relay) }.isFailure)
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
            engine.step()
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
