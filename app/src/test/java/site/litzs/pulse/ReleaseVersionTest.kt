package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class ReleaseVersionTest {
    @Test fun nativeApkNeedsAtLeastOneSupportedAbi() {
        val supported = setOf("arm64-v8a")
        assertTrue(Releases.supportsAbi(sequenceOf("classes.dex"), supported))
        assertFalse(Releases.supportsAbi(sequenceOf("lib/x86_64/fixture.so"), supported))
        assertTrue(Releases.supportsAbi(sequenceOf("lib/x86_64/a.so", "lib/arm64-v8a/b.so"), supported))
    }

    @Test fun acceptsPatchAndMultiDigitUpdates() {
        for ((next, current) in listOf("5.1.1" to "5.1", "5.10" to "5.9.99",
            "6.0" to "5.12.9", "5.2.10" to "5.2.2")) {
            assertTrue(next, Releases.newer(next, current))
            assertFalse(current, Releases.newer(current, next))
        }
    }

    @Test fun eachPreviewCanReplaceExactlyThreeSiblingsButNeverAnInstalledStableVersion() {
        val names = PreviewChannel.entries.filterNot { it == PreviewChannel.INTEGRATED }.map { "5.2.4-" + it.suffix }
        assertEquals(4, names.size)
        for (first in names) {
            assertFalse(Releases.newer(first, "5.2.3"))
            assertFalse(canInstallVersion("5.2.3", 37, first, 38, false))
            assertTrue(canInstallVersion("5.2.3", 37, first, 38, true))
            assertTrue(Releases.newer("5.3.0", first))
            assertTrue(canInstallVersion(first, 38, "5.3.0", 39, false))
            assertFalse(canInstallVersion(first, 38, "5.3.0", 38, false))
            assertFalse(canInstallVersion(first, 38, "5.2.3", 39, false))
            assertFalse(canInstallVersion("5.3.0", 39, first, 38, true))
            assertFalse(canInstallVersion("5.2.4", 38, first, 38, true))
            assertFalse(canInstallVersion(first, 38, "5.2.5-rss", 38, true))
            for (second in names) {
                assertEquals(first != second, canInstallVersion(first, 38, second, 38, true))
                assertFalse(canInstallVersion(first, 38, second, 38, false))
                assertFalse(canInstallVersion(first, 38, second, 37, true))
                assertFalse(canInstallVersion(first, 38, second, 39, true))
                assertFalse(Releases.newer(second, first))
            }
        }
    }

    @Test fun integratedBuildIsOptInAndCanReturnToStable() {
        val target = "5.3.14-preview.1"
        assertFalse(Releases.newer(target, "5.3.13"))
        assertFalse(canInstallVersion("5.3.13", 52, target, 53, false))
        assertTrue(canInstallVersion("5.3.13", 52, target, 53, true))
        assertFalse(canInstallVersion(target, 53, "5.3.14-reader", 53, true))
        assertTrue(canInstallVersion(target, 53, "5.3.14", 54, false))
        assertTrue(canInstallVersion("5.3.13", 52, "5.3.14", 54, false))
        assertFalse(canInstallVersion("5.3.14", 54, target, 55, true))
        assertFalse(canInstallVersion(target, 53, "5.3.14", 53, false))
        assertNull(LitzVersion.read("5.3.14-previewX1"))
    }

    @Test fun stableMinorUpdateNeedsANewerInstallCodeAndCannotRollBack() {
        assertTrue(Releases.newer("5.4.0", "5.3.14"))
        assertTrue(canInstallVersion("5.3.14", 54, "5.4.0", 55, false))
        assertTrue(canInstallVersion("5.3.14-preview.1", 53, "5.4.0", 55, false))
        assertFalse(canInstallVersion("5.3.14", 54, "5.4.0", 54, false))
        assertFalse(canInstallVersion("5.3.14", 54, "5.4.0", 55, true))
        assertFalse(canInstallVersion("5.4.0", 55, "5.3.14", 56, false))
        assertFalse(canInstallVersion("5.4.0", 55, "5.4.0-preview.1", 56, true))
    }

    @Test fun stablePatchAcceptsDirectUpgradesButNotTheDesktopPreview() {
        assertTrue(canInstallVersion("5.4.0", 55, "5.4.1", 56, false))
        assertTrue(canInstallVersion("5.3.14", 54, "5.4.1", 56, false))
        assertFalse(canInstallVersion("5.4.0", 55, "5.4.1", 55, false))
        assertFalse(canInstallVersion("5.4.0", 55, "5.4.1-preview.1", 56, false))
        assertFalse(canInstallVersion("5.4.1", 56, "5.4.0", 57, false))
    }

    @Test fun patch542AllowsDirectUpgradesAndRejectsMismatchedCodesAndChannels() {
        assertTrue(canInstallVersion("5.4.1", 56, "5.4.2", 57, false))
        assertTrue(canInstallVersion("5.4.0", 55, "5.4.2", 57, false))
        assertFalse(canInstallVersion("5.4.1", 56, "5.4.2", 56, false))
        assertFalse(canInstallVersion("5.4.1", 56, "5.4.2-preview.1", 57, false))
        assertFalse(canInstallVersion("5.4.2", 57, "5.4.1", 58, false))
    }

    @Test fun patch543AllowsDirectUpgradesAndRejectsMismatchedCodesAndChannels() {
        assertTrue(canInstallVersion("5.4.2", 57, "5.4.3", 58, false))
        assertTrue(canInstallVersion("5.4.1", 56, "5.4.3", 58, false))
        assertFalse(canInstallVersion("5.4.2", 57, "5.4.3", 57, false))
        assertFalse(canInstallVersion("5.4.2", 57, "5.4.3-preview.1", 58, false))
        assertFalse(canInstallVersion("5.4.3", 58, "5.4.2", 59, false))
    }

    @Test fun channelNamesAreStrictAndCannotBecomePaths() {
        for (name in listOf("5.2-rss", "v5.2.4-music", "05.2.4-reader", "5.2.4-debug",
            "5.2.4-rss.apk", "5.2.4-rss/../", "5.2.4-RSS", "5.2.4-", "5.2.4-rss\n")) {
            assertNull(name, LitzVersion.read(name))
            assertFalse(canInstallVersion("5.2.3", 37, name, 38, true))
        }
    }

    @Test fun doesNotLoopOrOfferUnrecognizedTags() {
        assertFalse(Releases.newer("5.1", "5.1.0"))
        assertFalse(Releases.newer("5.1.0", "5.1"))
        for (bad in listOf("5", "5.1.2.1", "5.2-beta", "", "6.x", "6.-1", " 6.0", "100000.1")) {
            assertFalse(bad, Releases.newer(bad, "5.1"))
            assertFalse(bad, Releases.newer("6.0", bad))
        }
    }
}
