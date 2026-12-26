package site.litzs.pulse

import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import site.litzs.pulse.data.ReleaseBlocked
import site.litzs.pulse.data.ReleaseManifest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.Releases
import site.litzs.pulse.ui.DailyUpdateNotice

class DistributionTest {
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val hash = "63".repeat(32)
    private val name = "Litz-5.1.1.apk"
    private val link = "https://github.com/Tangzishun-Li/Litz-app/releases/download/v5.1.1/$name"

    private fun asset() = JSONObject().put("name", name).put("size", 12_345_678)
        .put("browser_download_url", link).put("digest", "sha256:$hash").put("id", 777L)
    private fun manifest(vararg files: JSONObject) = JSONObject().put("tag_name", "v5.1.1")
        .put("assets", JSONArray(files.toList()))

    private fun preview(version: String): JSONObject {
        val apk = asset().put("name", "Litz-$version.apk")
            .put("browser_download_url", link.replace("5.1.1", version)).put("state", "uploaded")
        return manifest(apk).put("tag_name", "v$version").put("draft", false).put("prerelease", true)
    }

    private fun index() = InstrumentationRegistry.getInstrumentation().context.assets
        .open("release-v1.json").use { it.readBytes() }

    private fun indexed(raw: ByteArray): JSONObject {
        val tag = "v5.3.14"
        val files = JSONArray()
        fun add(name: String, body: ByteArray) {
            val digest = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
            files.put(JSONObject().put("name", name).put("state", "uploaded")
                .put("size", body.size).put("digest", "sha256:$digest")
                .put("browser_download_url", Releases.PAGE + "/download/$tag/$name"))
        }
        add("Litz-5.3.14.apk", "fixture-android".toByteArray())
        add("Litz-Desktop-5.3.14-preview.1-Windows-x64.zip", "fixture-windows".toByteArray())
        add("Litz-Desktop-5.3.14-preview.1-macOS-arm64.zip", "fixture-macos".toByteArray())
        add(ReleaseManifest.FILE, raw)
        return JSONObject().put("tag_name", tag).put("assets", files).put("draft", false).put("prerelease", false)
    }

    private fun withNotices(test: suspend CoroutineScope.(DailyUpdateNotice, SharedPreferences) -> Unit) {
        val file = "daily-update-test-" + UUID.randomUUID()
        val prefs = c.getSharedPreferences(file, 0)
        try {
            runBlocking { test(DailyUpdateNotice(), prefs) }
        } finally {
            // Drain preceding apply() writes before deleting this run's preferences.
            check(prefs.edit().clear().commit())
            c.deleteSharedPreferences(file)
        }
    }

    @Test fun dailyCheckDiscardsLateResultsEvenAfterReenabling() = withNotices { daily, prefs ->
        val now = 100_000_000L
        prefs.edit().putLong("at", 1L).putString("latest", "5.3.13").apply()
        for (reenable in listOf(false, true)) for (blocked in listOf(false, true)) {
            daily.setEnabled(prefs, true)
            val reply = CompletableDeferred<Unit>()
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                daily.check(prefs, now) {
                    reply.await()
                    if (blocked) throw ReleaseBlocked("fixture")
                    "5.3.14"
                }
            }
            assertFalse(pending.isCompleted)
            daily.setEnabled(prefs, false)
            assertEquals("", daily.check(prefs, now) { throw AssertionError("disabled") })
            if (reenable) daily.setEnabled(prefs, true)
            reply.complete(Unit)
            assertEquals("", pending.await())
            assertEquals(1L, prefs.getLong("at", 0))
            assertEquals("5.3.13", prefs.getString("latest", null))
        }
    }

    @Test fun rejectedManifestClearsOnlyTheOldDailyReminderAndAllowsRetry() = withNotices { daily, prefs ->
        val raw = index()
        val now = 100_000_000L
        daily.setEnabled(prefs, true)
        prefs.edit().putString("latest", "5.3.13").putLong("at", 1L)
            .putInt("schema", 52).putString("seen", "5.3.12").apply()
        assertEquals("", daily.check(prefs, now) {
            Releases.parse(indexed(raw), "5.3.13", 52) { _, _ -> raw.reversedArray() }?.name
        })
        assertFalse(prefs.contains("latest"))
        assertFalse(prefs.contains("at"))
        assertEquals(52, prefs.getInt("schema", 0))
        assertEquals("5.3.12", prefs.getString("seen", null))
        assertEquals("", daily.check(prefs, now) { throw java.io.IOException("offline") })
        assertEquals("5.3.14", daily.check(prefs, now) {
            Releases.parse(indexed(raw), "5.3.13", 52) { _, _ -> raw }?.name
        })
        assertEquals(now, prefs.getLong("at", 0L))
        assertEquals("5.3.14", daily.check(prefs, now + 1) { throw AssertionError("already checked") })
    }

    @Test fun signedReleaseTrainChecksTwoPredecessorsAndRejectsRollback() {
        val raw = index()
        val row = indexed(raw)
        for ((version, code) in listOf("5.3.13" to 52L, "5.3.14-preview.1" to 53L)) {
            val next = requireNotNull(Releases.parse(row, version, code) { url, size ->
                assertEquals(Releases.PAGE + "/download/v5.3.14/Litz-release.json", url)
                assertEquals(raw.size.toLong(), size)
                raw
            })
            assertEquals(54L, requireNotNull(next.versionCode))
            assertEquals("5.3.14", next.name)
            assertNull(next.channel)
            assertTrue(next.download.endsWith("/Litz-5.3.14.apk"))
        }
        assertNull(Releases.parse(row, "5.3.14", 54))
        assertNull(Releases.parse(row, "5.3.15", 55))
        assertThrows(ReleaseBlocked::class.java) { Releases.parse(row, "5.3.13", 54) { _, _ -> raw } }
        assertTrue(Releases.parsePreviews(JSONArray().put(row)).isEmpty())
    }

    @Test fun indexedIntegratedPreviewStillNeedsExplicitSelection() {
        val version = "5.3.14-preview.1"
        val raw = index().decodeToString()
            .replace("\"stable\"", "\"preview\"")
            .replace("Litz-5.3.14.apk", "Litz-$version.apk")
            .replace("\"5.3.14\"", "\"$version\"")
            .replace("\"v5.3.14\"", "\"v$version\"")
            .replace("\"versionCode\":54", "\"versionCode\":53")
            .encodeToByteArray()
        val row = indexed(raw).put("tag_name", "v$version").put("prerelease", true)
        val files = row.getJSONArray("assets")
        files.getJSONObject(0).put("name", "Litz-$version.apk")
        for (i in 0 until files.length()) {
            val file = files.getJSONObject(i)
            file.put("browser_download_url", Releases.PAGE + "/download/v$version/" + file.getString("name"))
        }
        assertNull(Releases.parse(row, "5.3.13", 52) { _, _ -> throw AssertionError() })
        val item = Releases.parsePreviews(JSONArray().put(row)) { _, _ -> raw }.single()
        assertEquals(53L, requireNotNull(item.versionCode))
        assertTrue(item.eligibleFrom("5.3.13", 52))
        assertFalse(item.eligibleFrom("5.3.14", 54))
    }

    @Test fun anAnnouncedIndexCannotFallBackToAnUncheckedApk() {
        val raw = index()
        val row = indexed(raw)
        assertThrows(ReleaseBlocked::class.java) { Releases.parse(row, "5.3.13", 52) }
        assertThrows(ReleaseBlocked::class.java) {
            Releases.parse(row, "5.3.13", 52) { _, _ -> raw.reversedArray() }
        }
        val badSource = indexed(raw)
        badSource.getJSONArray("assets").getJSONObject(3).put("browser_download_url", "https://invalid.example/file")
        assertThrows(ReleaseBlocked::class.java) {
            Releases.parse(badSource, "5.3.13", 52) { _, _ -> error("untrusted download") }
        }
        for ((original, bad) in listOf(
            "\"x64\"" to "\"arm64\"", "universal" to "x64", "\"preview\"" to "\"stable\"",
            "\"schema\":1" to "\"schema\":2", "\"schema\":1" to "\"schema\":1,\"schema\":1",
            "\"schema\":1" to "\"schema\":1,\"allowAll\":1",
            "\"size\":15" to "\"size\":16", "\"requiredServices\":[]" to "\"requiredServices\":[\"all\"]",
        )) {
            val changed = raw.decodeToString().replace(original, bad).encodeToByteArray()
            assertFalse(changed.contentEquals(raw))
            assertThrows(ReleaseBlocked::class.java) {
                Releases.parse(indexed(changed), "5.3.13", 52) { _, _ -> changed }
            }
        }
    }

    @Test fun allFourPreviewsAreExplicitOrderedAndSeparateFromLatest() {
        val versions = listOf("5.2.4-music", "5.2.10-reader", "5.2.4-interests", "5.2.4-rss")
        val rows = JSONArray().put(manifest(asset())).put(preview("5.2.9-reader"))
        for (name in versions.reversed()) {
            val row = preview(name)
            assertNull(Releases.parse(row, "5.2.3"))
            rows.put(row)
        }
        val releases = Releases.parsePreviews(rows)
        assertEquals(versions, releases.map { it.name })
        assertTrue(releases.all { it.digest == hash && it.asset == 777L })
        assertEquals(3, Releases.parsePreviews(rows.put(preview("5.2.4-rss"))).size)
    }

    @Test fun malformedPreviewCannotMasqueradeAsAStableOrSelectableDownload() {
        val version = "5.2.4-music"
        val rows = JSONArray().put("bad").put(JSONObject.NULL)
            .put(preview("5.2.4-unlisted")).put(preview("5.2.4"))
            .put(preview(version).put("prerelease", false))
            .put(preview(version).put("prerelease", "true"))
            .put(preview(version).put("draft", true))
            .put(preview(version).apply { remove("draft") })
        for ((field, value) in listOf("size" to -4, "size" to 1.5, "size" to "321",
            "digest" to "sha256:bad", "name" to "Litz-5.2.4-reader.apk", "state" to "starter",
            "browser_download_url" to link.replace("github.com", "example.invalid"))) {
            val malformed = preview(version)
            malformed.getJSONArray("assets").getJSONObject(0).put(field, value)
            rows.put(malformed)
        }
        val two = preview(version)
        two.getJSONArray("assets").put(two.getJSONArray("assets").getJSONObject(0))
        assertTrue(Releases.parsePreviews(rows.put(two)).isEmpty())
        assertEquals("5.2.4-reader", Releases.parsePreviews(rows.put(preview("5.2.4-reader"))).single().name)
    }

    @Test fun twoDigitPatchIsNewerThanNine() {
        assertTrue(Releases.newer("5.1.10", "5.1.9"))
        assertTrue(Releases.newer("5.1.10", "5.1.1"))
        assertFalse(Releases.newer("5.1.9", "5.1.10"))
        assertFalse(Releases.newer("5.1.10", "5.1.10"))
    }

    @Test fun fiveTwoIsOneUpgradeEvenWhenTheNasKitIsListedFirst() {
        val apk=asset().put("name","Litz-5.2.apk").put("browser_download_url",link.replace("5.1.1","5.2"))
        val kit=JSONObject().put("name","Litz-5.2-fnOS.zip")
        val release=manifest(kit,apk).put("tag_name","v5.2")
        for(previous in listOf("4.0","4.1","5.0","5.1","5.1.8","5.1.10","5.1.16")) {
            val next=requireNotNull(Releases.parse(release,previous))
            assertEquals("5.2",next.name)
            assertEquals(link.replace("5.1.1","5.2"),next.download)
        }
        for(current in listOf("5.2","5.2.0","5.2.1"))
            assertNull(Releases.parse(release,current))
    }

    @Test fun fiveTwoReceivesTheMusicPatchOnlyOnce() {
        val url = link.replace("5.1.1", "5.2.1")
        val files = manifest(JSONObject().put("name", "Litz-5.2.1-fnOS.zip"),
            asset().put("name", "Litz-5.2.1.apk").put("browser_download_url", url))
            .put("tag_name", "v5.2.1")
        assertEquals(url, Releases.parse(files, "5.2")?.download)
        assertNull(Releases.parse(files, "5.2.1"))
    }

    @Test fun selectsOneStablePackageAndKeepsTheAlternateDownloadId() {
        val info = manifest(JSONObject().put("name", "source.zip"), asset())
        val r = requireNotNull(Releases.parse(info, "5.1"))
        assertEquals(link, r.download)
        assertEquals(777L, r.asset)
        assertEquals(hash, r.digest)
        assertEquals(12_345_678L, r.bytes)
        assertNull(Releases.parse(info, "5.1.1"))
        assertNull(Releases.parse(info, "5.2"))
        assertNull(Releases.parse(manifest(asset()).put("prerelease", true), "5.1"))
        assertNull(Releases.parse(manifest(asset()).put("draft", true), "5.1"))
    }

    @Test fun wrongProjectBrokenDigestAndAmbiguousApksAreRejected() {
        val bad = listOf(
            manifest(), manifest(asset(), asset()), manifest(asset().put("name", "other.apk")),
            manifest(asset().put("browser_download_url", link.replace("github.com", "invalid.example"))),
            manifest(asset().put("browser_download_url", link.replace("v5.1.1", "v5.1"))),
            manifest(asset().put("size", 0)), manifest(asset().put("size", 301L shl 20)),
            manifest(asset().put("digest", "sha256:ab")), manifest(asset().put("digest", JSONObject.NULL))
        )
        for (row in bad) assertTrue(runCatching { Releases.parse(row, "5.1") }.getOrNull() == null)
    }

    @Suppress("DEPRECATION")
    @Test fun installerCanOnlyShareVerifiedOutputDirectory() {
        assertEquals("site.litzs.pulse", c.packageName)
        assertEquals(0, c.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        val authority = c.packageName + ".install"
        val provider = requireNotNull(c.packageManager.resolveContentProvider(authority, 0))
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        assertEquals("verified", FileProvider.getUriForFile(c, authority, File(c.cacheDir, "install/$name")).pathSegments.first())
        for (file in listOf(File(c.cacheDir,"update-parts/partial.apk"), File(c.filesDir,"private"),
            File(c.cacheDir,"install/../books/sample.epub"), File(c.cacheDir,"install-other/$name"))) {
            assertTrue(runCatching { FileProvider.getUriForFile(c, authority, file) }.isFailure)
        }
    }
}
