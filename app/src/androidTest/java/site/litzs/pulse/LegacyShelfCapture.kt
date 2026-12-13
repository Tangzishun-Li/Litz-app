package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test

/** No links to new classes. Executed on the 3.1 test fixture before APK replacement. */
class LegacyShelfCapture {
    @Test
    fun snapshotLastId() {
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("from31") == "1" &&
                Build.HARDWARE in listOf("goldfish", "ranchu")
        )
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        assertEquals("3.1", c.packageManager.getPackageInfo(c.packageName, 0).versionName)
        val id = c.getSharedPreferences("shelf", 0).getString("current", null)
        assertFalse(id.isNullOrBlank())
        assertTrue(c.getSharedPreferences("upgrade-check", 0).edit().putString("current", id).commit())
    }
}