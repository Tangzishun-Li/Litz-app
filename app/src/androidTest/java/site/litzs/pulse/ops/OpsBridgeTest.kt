package site.litzs.pulse.ops

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The fixture was serialized by the Windows bridge and read from a synthetic paired WSGI gateway. */
class OpsBridgeTest {
    private val driver get() = InstrumentationRegistry.getInstrumentation()
    private fun response() = driver.context.assets.open("ops-sample.json")
        .bufferedReader().use { it.readText() }

    @Test fun signedGatewayShapeIncludesServiceArraysAndFractionalMetrics() {
        val summary = OpsProtocol.parseSummary(response())
        val hosts = requireNotNull(summary.latest).hosts
        assertEquals(6, hosts.size)
        val server = hosts.single { it.id == "ca" }
        assertEquals(mapOf("web" to "up", "api" to "down"), server.services)
        assertEquals("CPU 31.0%", opsLoadLabel(server))
        assertEquals("Web", opsAvailable(server))
        assertEquals("未知", opsAvailable(server.copy(reachable = false)))
        val linux = hosts.single { it.id == "seoul" }
        assertEquals("负载 0.57×/核", opsLoadLabel(linux))
        assertEquals("未知", opsAvailable(linux))
        assertEquals(51.5, requireNotNull(server.defender?.working), 0.001)
        assertEquals("api", summary.events.single().service)
        assertEquals("issue", summary.state)
        assertEquals("down", server.services[requireNotNull(summary.events.single().service)])
    }

    @Test fun untrustedOrAmbiguousFieldsNeverReachDisplay() {
        fun malformed(id: String, change: (JSONObject) -> Unit) {
            val input = JSONObject(response())
            val hosts = input.getJSONObject("latest").getJSONArray("hosts")
            val host = (0 until hosts.length()).map { hosts.getJSONObject(it) }
                .single { it.getString("id") == id }
            change(host)
            assertTrue(runCatching { OpsProtocol.parseSummary(input.toString()) }.isFailure)
        }
        malformed("ca") { it.put("load", 101) }
        malformed("ca") { it.put("services", JSONObject().put("api", "down")) }
        malformed("ca") { host ->
            val services = host.getJSONArray("services")
            services.put(services.getJSONObject(0))
        }
        malformed("nas") { it.put("services", JSONObject.NULL) }
        malformed("gz") { it.put("unlisted", "no") }
    }

    // Keep keys in the Android Keystore and all test files away from the production cache path.
    private fun isolated(block: (Context) -> Unit) {
        val base = driver.targetContext
        val prefix = "ops-fixture-" + UUID.randomUUID()
        val root = File(base.cacheDir, prefix)
        check(root.mkdir())
        val names = mutableSetOf<String>()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                names.add(prefix + name)
                return base.getSharedPreferences(prefix + name, mode)
            }
        }
        try {
            block(context)
        } finally {
            OpsVault(context).clear()
            names.forEach { base.deleteSharedPreferences(it) }
            root.delete()
        }
    }

    @Test fun encryptedRestartIsAccountBoundAndDisableHidesWithoutErasing() = isolated { context ->
        val raw = response()
        val summary = OpsProtocol.parseSummary(raw)
        val cache = OpsCache(OpsVault(context))
        val data = OpsCacheData(
            summaryRaw = raw,
            fetchedAtWall = summary.now,
            eventState = initialEventState(summary),
        )
        cache.save("account-one", data)
        val reopened = OpsCache(OpsVault(context))
        assertNull(reopened.load("account-two"))
        assertEquals(data, reopened.load("account-one"))
        val file = File(context.noBackupFilesDir, "ops-v1.dat")
        assertTrue(file.isFile)
        assertFalse(file.readBytes().decodeToString().contains("account-one"))
        OpsPrefsStore.write(context, OpsPrefs(enabled = false))
        assertNull(OpsCenter.current(context).summary)
        assertTrue(runBlocking { OpsCenter.history(context, "ca") }.isEmpty())
        OpsPrefsStore.write(context, OpsPrefs(enabled = true, notify = true))
        context.getSharedPreferences("sections_v3", Context.MODE_PRIVATE)
            .edit().putBoolean("DEVICES", false).apply()
        assertNull(OpsCenter.current(context).summary)
        assertTrue(runBlocking { OpsCenter.history(context, "ca") }.isEmpty())
        assertEquals(data, reopened.load("account-one"))
        reopened.clear()
        assertNull(reopened.load("account-one"))
    }
}
