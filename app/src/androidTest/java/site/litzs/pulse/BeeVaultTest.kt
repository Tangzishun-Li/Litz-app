package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import site.litzs.pulse.beecount.*
import site.litzs.pulse.data.LibrarySettings
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.PhoneIdentity
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.ui.ModuleLayout
import site.litzs.pulse.ui.accessible
import site.litzs.pulse.ui.landing

internal fun beeSandbox() {
    check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
    check(Build.HARDWARE in setOf("ranchu", "goldfish"))
    check(PhoneIdentity.HUB == "https://test.invalid/pulse")
}

class BeeVaultTest {
    @Before fun isolated() = beeSandbox()

    @Test fun defaultDisabledNoBackupAndStopCancelsLease(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val part = Part.BEECOUNT
        val prefs = context.getSharedPreferences("sections_v3", 0)
        val hadKey = prefs.contains(part.name)
        val before = part.enabled(context)
        val file = File(context.noBackupFilesDir, "bee-v1.bin")
        check(!file.exists())
        val initialDock = ModuleLayout.saved(context)
        try {
            prefs.edit().remove(part.name).commit()
            assertFalse(part.enabled(context))
            assertFalse(Part.active(context).accessible(Destination.BEECOUNT))
            part.change(context, true)
            assertTrue(Part.active(context).accessible(Destination.BEECOUNT))
            assertEquals(Destination.BEECOUNT, part.landing)
            assertTrue(Destination.BEECOUNT in ModuleLayout.choices)
            val lease = BeeSessions.open(context)
            val vault = BeeVault(context, lease)
            val connection = BeeFixture().connection
            vault.replace(connection)
            assertEquals(connection.identity, vault.read()!!.connection.identity)
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(connection.token))
            val owner = "fixture-vault-owner"
            val marker = Pending("request-test", "alpha", "离线示例", "CNY", EntryType.EXPENSE,
                "12.30", Instant.parse("2026-04-16T01:00:00Z"), java.time.ZoneId.of("Asia/Shanghai"),
                ownerId = owner)
            vault.lock(connection, marker)
            assertEquals(marker, vault.read()!!.pending)
            assertFalse(file.readBytes().toString(Charsets.UTF_8).contains(marker.ledgerTitle))
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(owner))
            assertTrue(runCatching { vault.remove() }.isFailure)
            assertTrue(runCatching { vault.replace(BeeFixture().connection) }.isFailure)
            assertTrue(runCatching { vault.resolve(connection, "wrong-key") }.isFailure)
            val local = LibrarySettings.snapshot(context, local = true)
            assertFalse(local.getJSONObject("sections_v3").has(part.name))
            assertFalse(local.toString().contains(marker.key))
            val portable = LibrarySettings.snapshot(context)
            assertFalse(portable.getJSONObject("sections_v3").has(part.name))
            assertFalse(portable.toString().contains(connection.token))
            assertFalse(portable.toString().contains(connection.endpoint.host))
            assertFalse(portable.toString().contains(marker.key))
            assertFalse(portable.toString().contains(owner))
            assertFalse(local.toString().contains(owner))
            val call = BeeHttp.client.newCall(BeeHttp.request(connection, JSONObject(), null))
            lease.attach(call)
            part.change(context, false)
            assertTrue(call.isCanceled())
            assertTrue(runCatching { vault.read() }.isFailure)
            part.change(context, true)
            val restored = BeeVault(context, BeeSessions.open(context))
            assertEquals(connection.identity, restored.read()!!.connection.identity)
            assertEquals(marker, restored.read()!!.pending)
            restored.resolve(connection, marker.key)
            assertNull(restored.read()!!.pending)
            val direct = BeeConnection.of("LITZBEE1|100.64.0.7|47127|" + "a".repeat(64),
                "bcmcp_synthetic_sample", "https://console.example.invalid/")
            restored.replace(direct)
            val reopened = BeeVault(context, BeeSessions.open(context)).read()!!.connection
            assertEquals(direct.service, reopened.service)
            assertEquals(direct.endpoint, reopened.endpoint)
            assertEquals(direct.web, reopened.web)
            val encrypted = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(encrypted.contains("LITZBEE1"))
            assertFalse(encrypted.contains("console.example.invalid"))
            assertEquals(initialDock, ModuleLayout.saved(context))
        } finally {
            try {
                part.change(context, true)
                val cleanup = BeeVault(context, BeeSessions.open(context))
                cleanup.read()?.let { saved ->
                    saved.pending?.let { cleanup.resolve(saved.connection, it.key) }
                }
                cleanup.remove()
            } finally {
                part.change(context, before)
                if (!hadKey) prefs.edit().remove(part.name).commit()
            }
        }
    }
}
