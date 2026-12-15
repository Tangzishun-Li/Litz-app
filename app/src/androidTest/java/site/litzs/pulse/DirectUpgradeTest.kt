package site.litzs.pulse

import android.os.Build
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.entities.RuleSub
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.sample

/** This class also loads on the released binary. Keep the seed calls ABI-compatible. */
class DirectUpgradeTest {
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val proof get() = c.getSharedPreferences("direct-upgrade-fixture", 0)
    private val info get() = c.packageManager.getPackageInfo(c.packageName, 0)
    private val queue get() = File(c.filesDir, "last_music_queue.json")
    private val url = "https://subscriptions.invalid/library"

    @Suppress("DEPRECATION")
    private fun guard(phase: String) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("hosted") == "1" && args.getString("upgrade") == phase)
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(Settings.Global.getInt(c.contentResolver, "airplane_mode_on") == 1)
        val target = checkNotNull(args.getString("targetCode")).toInt()
        check(target > 33)
        assertEquals(if (phase == "original") 33 else target, info.versionCode)
    }

    @Test fun saveOnReleasedBuild(): Unit = runBlocking {
        guard("original")
        assertEquals("5.1.10", info.versionName)
        val repo = SettingsRepository(c)
        check(!repo.registered() && ReaderStore.books(c).isEmpty())
        ServiceProfile.install(ServiceRoutes.from("https://test.invalid"))
        val fp = PhoneIdentity.fingerprint()
        repo.authorizePhone(fp)
        repo.setNode("linux", NodeOptions(label = "旧站", pinned = true, memoryLimit = 82))
        val book = sample(c)
        ReaderStore.rememberAt(c, book, 0, 12, percent = 17)
        val note = Jot(Pointer(0, percent = 17, title = "信"), "旧摘录", "旧笔记", bookmark = true)
        Notebook.save(c, book, listOf(note))
        check(c.getSharedPreferences("book_notes", 0).edit().putBoolean("flush", true).commit())
        ShelfFolders.move(c, listOf(book), "旧分组")
        check(ReaderStore.prefs(c).edit().putBoolean(book.id + "favorite", true).commit())
        val store = RuleStore(c)
        val sub = RuleSub(name = "旧订阅", url = url)
        store.insert(sub)
        val data = JSONArray().put(fixtureBook("https://library.invalid/", "旧书源", 1))
        val plan = RuleImport.preview(c, sub, RuleLinks.read(c, data.toString()))
        val id = plan.choices.single().item.id
        assertEquals(1, RuleImport.apply(c, plan, setOf(id), KeepOptions()))
        val song = Track("a".repeat(24), "旧唱片", "山风", "合辑", "本机", 100, "song", "", "", 0, "")
        queue.writeText(LitzPlayer.savedQueue(Deck(listOf(song), 0, 12345L)).toString())
        check(proof.edit().putString("fp", fp).putString("book", book.id).putString("note", note.id)
            .putLong("installed", info.firstInstallTime).putLong("sub", sub.id).putString("source", id).commit())
    }

    private suspend fun verify() {
        assertEquals(proof.getLong("installed", -1L), info.firstInstallTime)
        assertTrue(proof.getString("fp", null) == PhoneIdentity.fingerprint())
        val repo = SettingsRepository(c)
        assertTrue(repo.registered() && repo.canEnter() && ServiceProfile.routes.ready)
        assertEquals("旧站", repo.current().nodeOptions["linux"]?.label)
        val book = requireNotNull(ReaderStore.current(c))
        assertEquals(proof.getString("book", null), book.id)
        assertEquals(1, ReaderStore.books(c).size)
        assertTrue(book.favorite)
        assertEquals("旧分组", book.shelf)
        assertEquals(listOf("旧分组"),book.groups)
        ShelfFolders.snapshotLegacy(c)
        assertEquals(listOf("旧分组"),ReaderStore.progress(c,book).groups)
        assertEquals(17, book.percent)
        assertEquals(12, book.offset)
        assertEquals(proof.getString("note", null), Notebook.all(c, book).single().id)
        assertEquals(proof.getLong("sub", -1L), RuleStore(c).findByUrl(url)?.id)
        assertTrue(Sources.list(c).any { it.id == proof.getString("source", null) })
        val id = requireNotNull(proof.getString("source",null))
        val index = SourceIndex(Sources.list(c),c)
        assertEquals(setOf(id),index.batches[proof.getLong("sub",-1L)]?.ids)
        val deck = LitzPlayer.readQueue(JSONObject(queue.readText()))
        assertEquals("旧唱片", deck.track?.name)
        assertEquals(12345L, deck.position)
        assertFalse(deck.playing)
    }

    @Test fun verifyAfterSingleInstall(): Unit = runBlocking {
        guard("direct")
        verify()
        check(proof.edit().putBoolean("verified", true).commit())
    }

    @Test fun verifyAfterRestart(): Unit = runBlocking {
        guard("restarted")
        assertTrue(proof.getBoolean("verified", false))
        verify()
    }
}
