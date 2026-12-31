package site.litzs.pulse

import android.app.Application
import site.litzs.pulse.data.ServiceProfile

class LitzApplication : Application() {
    // The engine owns only the application context. It binds a sandbox lazily after consent.
    internal val ruleEngine by lazy { site.litzs.pulse.reader.ScriptEngine(this) }

    override fun onCreate() {
        super.onCreate()
        // Runs for widget, worker and UI processes alike. No network on startup.
        ServiceProfile.initialize(this)
        site.litzs.pulse.data.FloatingLyricsVisibility.install(this)
        site.litzs.pulse.sync.SyncRuntime.install(this)
        site.litzs.pulse.data.UpdatePoints.afterUpgrade(this)
        site.litzs.pulse.data.LocalArchive.reap(this)
    }
}
