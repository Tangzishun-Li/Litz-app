package site.litzs.pulse

import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import site.litzs.pulse.data.PhoneIdentity

/** An inner rule still has a window when the assertion fails. The job's final
 * screenshot is often the launcher because ActivityScenario has already closed.
 * No app files or accessibility trees leave the test device. */
class FailureFrame : TestWatcher() {
    override fun failed(e: Throwable, description: Description) {
        runCatching {
            val args = InstrumentationRegistry.getArguments()
            if (args.getString("sandbox") != "1" || args.getString("fixtureFrames") != "1") return
            if (Build.HARDWARE !in setOf("goldfish", "ranchu")) return
            val driver = InstrumentationRegistry.getInstrumentation()
            val c = driver.targetContext
            if (Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 1 ||
                PhoneIdentity.HUB != "https://test.invalid/pulse") return
            val directory = File(c.getExternalFilesDir(null) ?: return, "test-failures")
            if (!directory.mkdirs() && !directory.isDirectory) return
            if ((directory.list()?.size ?: 0) >= 4) return
            val name = description.testClass.simpleName + "-" + description.methodName
            if (!name.matches(Regex("[A-Za-z0-9_-]{1,190}"))) return
            val bitmap = driver.uiAutomation.takeScreenshot() ?: return
            try {
                File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { bitmap.recycle() }
        }
        // Always allow JUnit to report the original failure, even if the surface disappeared.
    }
}
