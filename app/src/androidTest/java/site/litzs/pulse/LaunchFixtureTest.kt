package site.litzs.pulse

import android.os.Build
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.reader.EpubLibrary
import site.litzs.pulse.ui.sample

/** Creates one local sample in a new, offline emulator. Never replace an existing library. */
class LaunchFixtureTest {
    @Test fun sampleForColdLaunch(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("newLaunchLab") == "1")
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        val settings = SettingsRepository(c)
        check(!settings.registered() && ReaderStore.books(c).isEmpty())
        settings.useLocally()
        val book = sample(c)
        ReaderStore.rememberAt(c, book, opened = true)
        // The test process will exit before the first normal app launch.
        assertTrue(ReaderStore.prefs(c).edit().putBoolean("launchLab", true).commit())
        assertEquals(book.id, ReaderStore.current(c)?.id)
        assertEquals("Readium 3.3.0", EpubLibrary.navigation(c, book)!!.getString("source"))
    }
}
