package site.litzs.pulse

import android.app.Application
import site.litzs.pulse.data.ServiceProfile

class LitzApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Runs for widget, worker and UI processes alike. No network on startup.
        ServiceProfile.initialize(this)
        site.litzs.pulse.data.UpdatePoints.afterUpgrade(this)
        site.litzs.pulse.data.LocalArchive.reap(this)
    }
}
