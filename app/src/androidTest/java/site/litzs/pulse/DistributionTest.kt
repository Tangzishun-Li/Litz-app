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
