package site.litzs.pulse

import android.content.Context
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
import site.litzs.pulse.sync.SyncAccountStore
import site.litzs.pulse.ui.sample
import site.litzs.pulse.widget.RefreshPlan
import site.litzs.pulse.widget.Schedule
import site.litzs.pulse.widget.SourceSchedule

// Only call on the upgraded APK. The old phone and music credentials must
// never become a sync session (which also holds all grants and the run flag).
internal fun assertSyncUnpairedAfterUpdate(context: Context) {
    val store = SyncAccountStore(context)
    assertNull("Unexpected cross-device pairing or grants", store.load())
    assertNull("Unexpected pending sync key", store.staged())
    assertFalse(File(context.noBackupFilesDir, "sync-journal-v1.sqlite").exists())
}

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
        val batch = args.getString("previewMatrix") == "1"
        if (batch) {
            check(Build.VERSION.SDK_INT == 37)
            if (args.getString("combined") == "1") {
                check(target > 38 && phase != "original")
                val version = checkNotNull(args.getString("installedVersion"))
                check(Regex("5[.][0-9]+[.][0-9]+").matches(version))
                assertEquals(version, info.versionName)
            } else check(target == 38)
        }
        val previous = if (batch) 37 else 33
        assertEquals(if (phase == "original") previous else target, info.versionCode)
    }

    @Test fun saveOnReleasedBuild(): Unit = runBlocking {
        guard("original")
        val batch = InstrumentationRegistry.getArguments().getString("previewMatrix") == "1"
        assertEquals(if (batch) "5.2.3" else "5.1.10", info.versionName)
        if (batch) check(c.getSharedPreferences("sections_v3", 0).edit()
            .putString("dock", "RSS,INTERESTS,BOOKS").commit())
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
        assertSyncUnpairedAfterUpdate(c)
    }

    /** This is the same source ID with different permissions in two accounts at the same endpoint. */
    private fun verifyFeedAccounts() {
        val first = "a".repeat(64)
        val second = "b".repeat(64)
        val source = Feed(81, "离线合成订阅", "", 0, false)
        if (!proof.getBoolean("seededPlans", false)) {
            check(SourceSchedule.account(c) == null)
            SourceSchedule.save(c, source, Schedule(95), true, false)
            SourceSchedule.bind(c, first)
            SourceSchedule.bind(c, second)
            assertNull(SourceSchedule.find(c, 81))
            SourceSchedule.save(c, source, Schedule(60), false, false)
            check(proof.edit().putBoolean("seededPlans", true).commit())
        }
        assertEquals(second, SourceSchedule.account(c))
        val secondRule = checkNotNull(SourceSchedule.find(c, 81))
        assertEquals(60, secondRule.clock.minutes)
        assertFalse(secondRule.grab)
        assertTrue(SourceSchedule.take(c, SourceSchedule.scope(), false, Long.MAX_VALUE).isEmpty())
        SourceSchedule.bind(c, first)
        val firstRule = checkNotNull(SourceSchedule.find(c, 81))
        assertEquals(95, firstRule.clock.minutes)
        assertTrue(firstRule.grab)
        SourceSchedule.bind(c, second)
        assertFalse(checkNotNull(SourceSchedule.find(c, 81)).grab)
        assertFalse(RefreshPlan.RSS.rssOption(c, "grab"))
    }

    private suspend fun verifyInterestVault() {
        val vault = site.litzs.pulse.interests.InterestVault(c)
        val before = vault.load()
        val item = site.litzs.pulse.interests.Keepsake(
            "gh:demo-litz/offline", site.litzs.pulse.interests.Origin.GITHUB, "本机示例",
            "https://github.com/demo-litz/offline", 1700000000L, note = "跨版本备注", topics = setOf("合成专题")
        )
        if (!proof.contains("vaultRevision")) {
            assertTrue(before.active.entries.isEmpty())
            val saved = vault.save(before.change(before.active.copy(entries = listOf(item))))
            check(proof.edit().putLong("vaultRevision", saved.revision).commit())
        }
        val after = vault.load()
        assertEquals(proof.getLong("vaultRevision", -1), after.revision)
        assertEquals(item, after.active.entries.single())
    }

    @Test fun verifyAfterSingleInstall(): Unit = runBlocking {
        guard("direct")
        verify()
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("previewMatrix") == "1") {
            assertEquals(args.getString("installedVersion"), info.versionName)
            val combined = args.getString("combined") == "1"
            if (combined) {
                assertTrue(proof.getBoolean("seededPlans", false))
                assertTrue(proof.contains("vaultRevision"))
            }
            verifyFeedAccounts()
            verifyInterestVault()
            assertEquals("RSS,INTERESTS,BOOKS", c.getSharedPreferences("sections_v3", 0).getString("dock", null))
            val dock = site.litzs.pulse.ui.ModuleLayout.saved(c).map { it.name }
            assertEquals("RSS", dock.first())
            assertEquals("BOOKS", dock.last())
            assertEquals(combined || info.versionName == "5.2.4-interests", dock[1] == "INTERESTS")
            val candidate = if (combined) "5.2.4-music" else args.getString("nextVersion")
            candidate?.let { next ->
                // Exercise the same package, certificate and version checks as the update page.
                val file = File(c.cacheDir, "lab-preview.apk")
                try {
                    val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(
                        shell.executeShellCommand("cat /data/local/tmp/litz-next-preview.apk")
                    ).use { input -> file.outputStream().use { input.copyTo(it) } }
                    assertThrows(IllegalArgumentException::class.java) { Releases.verify(c, file, next) }
                    if (combined) {
                        val older = checkNotNull(c.packageManager.getPackageArchiveInfo(file.absolutePath, 0))
                        assertEquals(next, older.versionName)
                        assertEquals(c.packageName, older.packageName)
                        assertThrows(IllegalArgumentException::class.java) {
                            Releases.verify(c, file, next, previewSelected = true)
                        }
                    } else {
                        Releases.verify(c, file, next, previewSelected = true)
                        UpdatePoints.save(c)
                    }
                } finally {
                    file.delete()
                }
            }
        }
        check(proof.edit().putBoolean("verified", true).commit())
    }

    @Test fun verifyAfterRestart(): Unit = runBlocking {
        guard("restarted")
        assertTrue(proof.getBoolean("verified", false))
        verify()
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("previewMatrix") == "1" && args.getString("combined") == "1") {
            assertTrue(proof.contains("vaultRevision"))
            assertTrue(proof.getBoolean("seededPlans", false))
            verifyInterestVault()
            verifyFeedAccounts()
        }
    }
}
