package site.litzs.pulse

import android.content.pm.ApplicationInfo
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.Releases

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
