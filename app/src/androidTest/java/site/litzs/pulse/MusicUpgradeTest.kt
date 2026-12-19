package site.litzs.pulse

import android.os.Build
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

/** This seed runs against the actual 5.2 APK on an offline, disposable API 37 device. */
class MusicUpgradeTest {
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val proof get() = c.getSharedPreferences("lab-music-upgrade", 0)
    private val queue get() = File(c.filesDir, "last_music_queue.json")
    private val tabs get() = listOf(Destination.MUSIC, Destination.LIBRARY, Destination.BOOKS)

    @Suppress("DEPRECATION")
    private fun requireLab(phase: String) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("hosted") == "1" && args.getString("upgrade") == phase)
        check(Build.VERSION.SDK_INT == 37 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(Settings.Global.getInt(c.contentResolver, "airplane_mode_on") == 1)
        val info = c.packageManager.getPackageInfo(c.packageName, 0)
        val code = checkNotNull(args.getString("targetCode")).toInt()
        check(code > 34)
        if (phase == "previousMusic") assertEquals("5.2", info.versionName)
        assertEquals(if (phase == "previousMusic") 34 else code, info.versionCode)
    }

    @Test fun saveOnFiveTwo(): Unit = runBlocking {
        requireLab("previousMusic")
        val a = Track("a".repeat(24), "雨声", "云层", "四季", "本机", 151, "song", "", "", 0, "")
        val b = Track("b".repeat(24), "冬", "北风", "四季", "本机", 167, "song", "", "", 0, "")
        val songs = listOf(a, b, a)
        ListeningLibrary.register(c, songs.distinct())
        ListeningLibrary.like(c, a, true)
        val mix = ListeningLibrary.save(c, "去程与回程", songs)
        ListeningLibrary.pin(c, mix)
        ModuleLayout.store(c, tabs)
        val home = NasProfile(NasRoute.HOME, "https://home.invalid", "demo", "x", "", false)
        val relay = NasProfile(NasRoute.RELAY, "https://relay.invalid", "demo", "y", "z".repeat(32), false)
        NasAccess.select(c, home)
        NasAccess.select(c, relay)
        MusicRoutes.pair(c, true)
        MusicRoutes.change(c, RoutePreference.AUTO)
        // These public APIs use SharedPreferences.apply(). Instrumentation may kill
        // the old process within 30 ms, before the usual lifecycle flush. Serialize
        // a distinct marker after each pending write without changing its value.
        listOf("sections_v3", "nas-playback", "music-controls").forEach { file ->
            check(c.getSharedPreferences(file, 0).edit().putBoolean("lab-commit-barrier", true).commit())
        }
        assertEquals(tabs, ModuleLayout.saved(c))
        assertTrue(MusicRoutes.paired(c))
        assertEquals(RoutePreference.AUTO, MusicRoutes.preference(c))
        val deck = Deck(songs, 2, 83_000L, mode = QueueMode.RANDOM)
        queue.writeText(LitzPlayer.savedQueue(deck).toString())
        check(proof.edit().putString("ids", deck.ids.joinToString()).putString("mix", mix.id)
            .putString("home", home.identity).putString("relay", relay.identity).commit())
    }

    private suspend fun assertIntact() {
        val mix = ListeningLibrary.mixes(c).single()
        assertEquals(proof.getString("mix", null), mix.id)
        assertTrue(mix.pinned)
        val songs = ListeningLibrary.tracks(c, mix)
        assertEquals(listOf("雨声", "冬", "雨声"), songs.map { it.name })
        assertTrue(ListeningLibrary.lookup(c, songs.first().key)?.liked == true)
        assertTrue(c.getSharedPreferences("sections_v3", 0).getBoolean("lab-commit-barrier", false))
        assertEquals(tabs, ModuleLayout.saved(c))
        assertEquals(proof.getString("home", null), NasAccess.read(c, NasRoute.HOME)?.identity)
        assertEquals(proof.getString("relay", null), NasAccess.read(c, NasRoute.RELAY)?.identity)
        assertTrue(MusicRoutes.paired(c))
        assertEquals(RoutePreference.AUTO, MusicRoutes.preference(c))
        val deck = LitzPlayer.readQueue(JSONObject(queue.readText()))
        assertEquals(QueueMode.RANDOM, deck.mode)
        assertEquals(3, deck.ids.distinct().size)
        assertEquals(proof.getString("ids", null), deck.ids.joinToString())
        assertEquals(2, deck.index)
        assertEquals(83_000L, deck.position)
        assertFalse(deck.playing)
        assertSyncUnpairedAfterUpdate(c)
    }

    private suspend fun waitForSavedOrder(expected: List<Long>) {
        withTimeout(10_000) {
            while (true) {
                val onDisk = withContext(Dispatchers.IO) {
                    runCatching {
                        val json = JSONObject(queue.readText())
                        json.has("shuffleIds") && LitzPlayer.readQueue(json).shuffled == expected
                    }.getOrDefault(false)
                }
                if (onDisk) break
                delay(50)
            }
        }
    }

    @Test fun checkSingleUpdate(): Unit = runBlocking {
        requireLab("musicCurrent")
        assertIntact()
        withContext(Dispatchers.Main) { LitzPlayer.restore(c) }
        val d = LitzPlayer.state.value
        assertEquals(d.currentId, d.shuffled.first())
        assertEquals(83_000L, d.position)
        assertFalse(d.playing)
        waitForSavedOrder(d.shuffled)
        val moved = d.moveVisible(2, 1)
        withContext(Dispatchers.Main) { LitzPlayer.relocate(c, 2, 1) }
        waitForSavedOrder(moved.shuffled)
        assertEquals(moved.shuffled, LitzPlayer.state.value.shuffled)
        check(proof.edit().putString("shuffle", moved.shuffled.joinToString()).commit())
    }

    @Test fun checkSecondLaunch(): Unit = runBlocking {
        requireLab("musicRestart")
        assertIntact()
        withContext(Dispatchers.Main) { LitzPlayer.restore(c) }
        val restored = LitzPlayer.state.value
        assertEquals(proof.getString("shuffle", null), restored.shuffled.joinToString())
        assertEquals(2, restored.index)
        assertEquals(83_000L, restored.position)
        assertFalse(restored.playing)
    }
}
