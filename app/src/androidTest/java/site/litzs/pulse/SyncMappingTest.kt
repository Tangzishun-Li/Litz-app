package site.litzs.pulse

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.Cabinet
import site.litzs.pulse.interests.InterestVault
import site.litzs.pulse.interests.ShareLinks
import site.litzs.pulse.reader.digest
import site.litzs.pulse.rss.Flag
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.rss.ReaderStore as FeedStore
import site.litzs.pulse.rss.readerDatabase
import site.litzs.pulse.rss.readerScope
import site.litzs.pulse.sync.*

/** Real module stores and synthetic fixtures only. No requests, files from user
 * libraries, portal credentials, NAS logins or media playback are involved. */
class SyncMappingTest {
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val time = 1_755_000_000_000L

    @Before fun emulatorOnly() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("hosted") == "1" && args.getString("sandbox") == "1")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
    }

    @Test fun bookNeedsItsOriginalAndRespectsPrivacyEvenAfterCapture(): Unit = runBlocking {
        val source = SyncMapping(c)
        val scope = checkNotNull(source.scope("book"))
        val prefs = ReaderStore.prefs(c)
        val before = ReaderStore.last(c)
        val body = "第一章  海水\n" + "晚潮渐起。".repeat(200) + UUID.randomUUID()
        val id = digest(body)
        val remote = SyncItem("book-$id", time, syncValue().put("title", "海湾")
            .put("author", "白鸥").put("kind", "TXT").put("favorite", true))
        val tmp = File.createTempFile("sync-book-", ".txt", c.cacheDir)
        try {
            assertFalse(source.apply("book", scope, remote, null))
            assertEquals(listOf("海湾"), pendingBookTitles(c, listOf(remote)))
            tmp.writeText(body)
            ReaderStore.importBook(c, Uri.fromFile(tmp), "海水.txt")
            val local = source.scan("book", scope).single { it.id == remote.id }
            assertTrue(source.apply("book", scope, remote, local))
            val book = ReaderStore.load(c, id)
            assertEquals("海湾", book.title)
            assertTrue(book.favorite)
            assertEquals("海湾", syncConflictTitle(c, "book", scope, remote.id))
            assertFalse(source.apply("book", scope, local, local))
            val previous = source.scan("position", scope).firstOrNull { it.id == "position-$id" }
            val progress = SyncItem("position-$id", time, syncValue().put("page", 0)
                .put("section", SectionKey.stable(book, 0)).put("offset", 42)
                .put("percent", 35).put("finished", false))
            assertTrue(source.apply("position", scope, progress, previous))
            assertEquals(42, ReaderStore.load(c, id).offset)
            ReaderStore.rememberAt(c, book, 0, 71, notify = false, percent = 39)
            assertFalse(source.apply("position", scope, progress, progress))
            assertEquals(71, ReaderStore.load(c, id).offset)
            for (key in listOf("private", "archived", "noSync")) {
                prefs.edit().putBoolean(id + key, true).apply()
                assertFalse(source.canSend("book", scope, remote))
                assertNull(syncConflictTitle(c, "book", scope, remote.id))
                assertTrue(pendingBookTitles(c, listOf(remote)).isEmpty())
                assertFalse(source.scan("book", scope).any { it.id == remote.id })
                assertFalse(source.scan("position", scope).any { it.id == progress.id })
                assertFalse(source.apply("book", scope, local, remote))
                prefs.edit().remove(id + key).apply()
            }
            val remove = SyncItem(remote.id, time + 10, null)
            assertTrue(source.apply("book", scope, remove, remote))
            assertTrue(ReaderStore.file(c, id).isFile)
            assertTrue(ReaderStore.load(c, id).archived)
            prefs.edit().remove(id + "archived").apply()
            // A reimport already has its original and must cancel any stale marker.
            bookRemoved(c, id)
            assertNotNull(source.scan("book", scope).single { it.id == remote.id }.value)
            assertFalse(c.getSharedPreferences("removed-public-books-v1", 0).contains(id))
            ReaderStore.remove(c, ReaderStore.load(c, id))
            assertNull(source.scan("book", scope).single { it.id == remote.id }.value)
        } finally {
            if (ReaderStore.meta(c, id).isFile) ReaderStore.remove(c, ReaderStore.load(c, id))
            prefs.edit().putString("current", before).apply()
            c.getSharedPreferences("removed-public-books-v1", 0).edit().remove(id).apply()
            tmp.delete()
        }
    }

    @Test fun completedRemovalWinsOverAnEarlierShelfSnapshot(): Unit = runBlocking {
        val id = digest(UUID.randomUUID().toString())
        val other = digest(UUID.randomUUID().toString())
        val markers = c.getSharedPreferences("removed-public-books-v1", 0)
        val mapping = BookMapping(c)
        check(!ReaderStore.folder(c, id).exists() && !markers.contains(id))
        // Reproduce removal between inventory and marker lookup without a timing race.
        val snapshots = listOf("book", "position").associateWith { kind ->
            listOf(SyncItem("$kind-$id", time, syncValue()), SyncItem("$kind-$other", time, syncValue()))
        }
        try {
            bookRemoved(c, id)
            for ((kind, snapshot) in snapshots) {
                val merged = mapping.mergeRemovals(kind, snapshot)
                assertNull(merged.single { it.id == "$kind-$id" }.value)
                assertSame(snapshot.last(), merged.single { it.id == "$kind-$other" })
            }
        } finally {
            markers.edit().remove(id).apply()
        }
    }

    private fun track(tag: String) = Track("sync-$tag", "潮汐$tag", "青山", "海浪", "本机",
        220, "song", "", "", 0L, "https://media.invalid/cover", "content://fixture.invalid/music/$tag")

    // transport17 shares the catalog with other emulator tests. A normal user
    // removal creates another tombstone, so clean only this fixture's exact ids.
    private suspend fun cleanCatalog(
        tracks: List<Track>, mix: String? = null, likes: Pair<List<String>, Long?>? = null,
    ) = withContext(NonCancellable + Dispatchers.IO) {
        val file = c.getDatabasePath("listening.db")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.beginTransaction()
            try {
                if (mix != null) {
                    db.delete("members", "mix=?", arrayOf(mix))
                    db.delete("mixes", "uid=?", arrayOf(mix))
                }
                for (t in tracks) {
                    check(t.document.startsWith("content://fixture.invalid/music/"))
                    db.delete("listening", "uid=?", arrayOf(t.key))
                    db.delete("songs", "uid=?", arrayOf(t.key))
                }
                if (likes != null) {
                    for (key in likes.first) db.execSQL("UPDATE songs SET liked=1 WHERE uid=?", arrayOf(key))
                }
                val hasEdits = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='personal_edits'",
                    null).use { it.moveToFirst() }
                if (hasEdits) {
                    if (mix != null) db.delete("personal_edits", "uid=?", arrayOf(mix))
                    if (likes != null) {
                        val previous = likes.second
                        if (previous == null) db.delete("personal_edits", "uid=?", arrayOf("favorites"))
                        else db.execSQL("UPDATE personal_edits SET changed=? WHERE uid='favorites'", arrayOf(previous))
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        ListeningLibrary.catalogRevision.update { it + 1 }
        ListeningLibrary.revision.update { it + 1 }
        for (t in tracks) assertNull(ListeningLibrary.lookup(c, t.key))
    }

    @Test fun orderedPlaylistsAndLatestListeningDoNotGrantMediaAccess(): Unit = runBlocking {
        val source = SyncMapping(c)
        val scope = checkNotNull(source.scope("playlist"))
        val mix = UUID.randomUUID().toString()
        val id = "playlist-" + mix.replace("-", "")
        val a = track(UUID.randomUUID().toString())
        val b = track(UUID.randomUUID().toString())
        val duplicate = a.copy(key = "another-" + a.key, document = b.document)
        val songs = listOf(a, b, a)
        val portable = MusicHandoff.encode(Deck(songs)).getJSONArray("songs")
        val playlist = SyncItem(id, time, syncValue().put("title", "交替").put("songs", portable))
        val prefs = MusicRoutes.prefs(c)
        val recorded = prefs.all["record"] as? Boolean
        val fixtures = listOf(a, b, duplicate)
        for (t in fixtures) assertNull(ListeningLibrary.lookup(c, t.key))
        assertFalse(source.scan("playlist", scope).any { it.id == id })
        prefs.edit().putBoolean("record", true).apply()
        try {
            ListeningLibrary.register(c, listOf(a))
            assertFalse(source.apply("playlist", scope, playlist, null))
            assertFalse(ListeningLibrary.mixes(c).any { it.id == mix })
            ListeningLibrary.register(c, listOf(b))
            assertTrue(source.apply("playlist", scope, playlist, null))
            val first = ListeningLibrary.mixes(c).single { it.id == mix }
            assertEquals(songs, ListeningLibrary.tracks(c, first))
            val here = source.scan("playlist", scope).single { it.id == id }
            val projected = checkNotNull(here.value).toString()
            assertFalse(projected.contains("fixture.invalid") || projected.contains("media.invalid"))
            ListeningLibrary.save(c, "本机另改", listOf(b), first)
            assertFalse(source.apply("playlist", scope, playlist, here))
            assertEquals("本机另改", ListeningLibrary.mixes(c).single { it.id == mix }.title)
            val song = portable.getJSONObject(0)
            val key = "history-" + checkNotNull(syncSongId(song))
            val event = SyncItem(key, time, syncValue().put("song", song).put("playedAt", time))
            assertTrue(source.apply("history", scope, event, null))
            val played = ListeningLibrary.history(c, a)
            assertEquals(time, played.last)
            assertEquals(0L, played.millis)
            assertTrue(matchesSnapshot(event, source.scan("history", scope).single { it.id == key }))
            prefs.edit().putBoolean("record", false).apply()
            assertNull(source.scope("history"))
            assertFalse(source.apply("history", scope, event, event))
            val latest = ListeningLibrary.mixes(c).single { it.id == mix }
            ListeningLibrary.remove(c, latest)
            assertNull(source.scan("playlist", scope).single { it.id == id }.value)
            ListeningLibrary.register(c, listOf(duplicate))
            assertFalse(source.apply("playlist", scope, playlist, SyncItem(id, time, null)))
        } finally {
            if (recorded == null) prefs.edit().remove("record").apply()
            else prefs.edit().putBoolean("record", recorded).apply()
            cleanCatalog(fixtures, mix = mix)
        }
        assertFalse(source.scan("playlist", scope).any { it.id == id })
    }

    @Test fun favoriteAndConfirmedQueueKeepDuplicatesPausedAndRefuseInvalidShuffle(): Unit = runBlocking {
        val source = SyncMapping(c)
        val scope = checkNotNull(source.scope("queue"))
        val a = track(UUID.randomUUID().toString())
        val b = track(UUID.randomUUID().toString())
        val fixtures = listOf(a, b)
        for (t in fixtures) assertNull(ListeningLibrary.lookup(c, t.key))
        val before = withContext(Dispatchers.Main.immediate) {
            LitzPlayer.restore(c)
            LitzPlayer.state.value
        }
        val likes = checkNotNull(ListeningLibrary.personal(c, false, { true }) {
            songs(liked = true).map { it.track.key } to edits()["favorites"]
        })
        try {
            withContext(Dispatchers.Main.immediate) { LitzPlayer.stop(c, true) }
            ListeningLibrary.personal(c, true, { true }) { replaceLikes(emptySet()) }
            ListeningLibrary.register(c, fixtures)
            val favorite = SyncItem("favorites", time, syncValue().put("songs", JSONArray().put(MusicHandoff.song(a))))
            val original = source.scan("favorites", scope).singleOrNull()
            assertTrue(source.apply("favorites", scope, favorite, original))
            assertTrue(checkNotNull(ListeningLibrary.lookup(c, a.key)).liked)
            val body = MusicHandoff.encode(Deck(listOf(a, b, a), 2, 3100, mode = QueueMode.RANDOM))
            val expected = source.scan("queue", scope).singleOrNull()
            body.put("shuffle", JSONArray(listOf(2, 2, 1)))
            assertFalse(source.apply("queue", scope, SyncItem("queue", time, body), expected))
            body.put("shuffle", JSONArray(listOf(1, 2, 0)))
            assertTrue(source.apply("queue", scope, SyncItem("queue", time, body), expected))
            val actual = LitzPlayer.state.value
            assertFalse(actual.playing)
            assertEquals(2, actual.index)
            assertEquals(3100L, actual.position)
            assertEquals(listOf(a, b, a), actual.songs)
            assertEquals(3, actual.ids.distinct().size)
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    LitzPlayer.stop(c, true)
                    if (before.track != null) LitzPlayer.publish(c, before, force = true)
                }
            } finally {
                cleanCatalog(fixtures, likes = likes)
            }
        }
        assertEquals(likes, ListeningLibrary.personal(c, false, { true }) {
            songs(liked = true).map { it.track.key } to edits()["favorites"]
        })
    }

    @Test fun feedOverridesSurviveEvictionUntilTheProviderCatchesUp() {
        val owner = readerScope("direct", "https://reader.invalid/api/greader.php", UUID.randomUUID().toString())
        val stale = RssEntry("0012", 9, "合成缓存", "https://article.invalid/", time / 1000, "示例", true, true)
        SQLiteDatabase.create(null).use { db ->
            val store = FeedStore(db, owner)
            store.saveSources(RssSnapshot(emptyList(), listOf(Feed(9, "湖畔", "", 0, false, 1)), time / 1000))
            fun accept(entry: RssEntry) = store.accept(RssQuery(), RssBatch(listOf(entry), null), time)
            accept(stale)
            store.receiveFlag(Flag.Read, stale.id, true)
            store.receiveFlag(Flag.Star, stale.id, false)
            store.clearRead(false)
            assertTrue(store.relayFlags(Flag.Read).isEmpty())
            accept(stale)
            val restored = store.article(stale.id).entry
            assertFalse(restored.unread)
            assertFalse(restored.starred)
            assertTrue(store.pending(null).isEmpty())
            accept(stale.copy(unread = false, starred = false))
            store.clearRead(false)
            db.rawQuery("SELECT key FROM meta WHERE key GLOB 'sync.*'", null).use { assertFalse(it.moveToFirst()) }
            accept(stale)
            assertTrue(store.article(stale.id).entry.unread)
            assertTrue(store.article(stale.id).entry.starred)
        }
    }

    @Test fun feedFlagsRespectTheCurrentAccountAndNeverEnqueueProviderChanges(): Unit = runBlocking {
        val source = SyncMapping(c)
        val prefs = c.getSharedPreferences("rss-reader-clock", 0)
        val previous = prefs.getString("selected", null)
        val owner = readerScope("direct", "https://reader.invalid/api/greader.php", UUID.randomUUID().toString())
        val file = readerDatabase(c, owner)
        val article = RssEntry("0007", 9, "合成正文", "https://article.invalid/", time / 1000,
            "示例", true, false)
        val batch = RssBatch(listOf(article), null)
        val hash = syncDigest(owner + "\u0000" + article.id)
        val read = SyncItem("read-$hash", time, syncValue().put("read", true))
        val star = SyncItem("star-$hash", time, syncValue().put("starred", true))
        try {
            ReaderSchedule.changed(c, owner)
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                val store = FeedStore(db, owner)
                store.saveSources(RssSnapshot(emptyList(), listOf(Feed(9, "湖畔", "", 0, false, 1)), time / 1000))
                store.accept(RssQuery(), batch, time)
            }
            assertEquals(owner, source.scope("read"))
            assertTrue(source.scan("read", owner).isEmpty())
            assertTrue(source.apply("read", owner, read, null))
            assertTrue(source.apply("star", owner, star, null))
            assertEquals(article.title, syncConflictTitle(c, "read", owner, read.id))
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                val store = FeedStore(db, owner)
                assertTrue(store.pending(null).isEmpty())
                store.accept(RssQuery(), batch, time + 5)
                val current = store.article(article.id).entry
                assertFalse(current.unread)
                assertTrue(current.starred)
                store.enqueue(listOf(RssMutation(article.id, read = false)))
            }
            val local = source.scan("read", owner).single()
            assertFalse(checkNotNull(local.value).getBoolean("read"))
            assertFalse(source.apply("read", owner, read, local))
            assertTrue(matchesSnapshot(star, source.scan("star", owner).single()))
            ReaderSchedule.changed(c, readerScope("direct", "https://reader.invalid/api/greader.php", "another"))
            assertFalse(source.apply("star", owner, star, star))
            assertFalse(source.canSend("read", owner, read))
            assertNull(syncConflictTitle(c, "read", owner, read.id))
        } finally {
            ReaderSchedule.changed(c, previous)
            SQLiteDatabase.deleteDatabase(file)
        }
    }

    @Test fun interestSyncPreservesPrivateNotesAndStopsAtSpaceChange(): Unit = runBlocking {
        val source = SyncMapping(c)
        val vault = InterestVault(c)
        val original = vault.load()
        val scope = syncDigest("litz-demo")
        val entry = checkNotNull(ShareLinks.parse("https://www.xiaohongshu.com/explore/demo?xsec_token=sample", time / 1000))
            .copy(title = "山景", saved = LocalDate.parse("2025-09-01"), note = "留在这里", topics = setOf("私人"))
        val cabinet = Cabinet("演示", "litz-demo", entries = listOf(entry))
        try {
            vault.save(original.copy(spaces = original.spaces + cabinet, current = original.spaces.size))
            assertEquals(scope, source.scope("interest"))
            val snapshot = source.scan("interest", scope).single()
            val body = checkNotNull(snapshot.value).toString()
            assertFalse(body.contains("sample") || body.contains("私人") || body.contains("留在这里"))
            val edit = SyncItem(snapshot.id, time + 1, JSONObject(body).put("title", "海景"))
            assertTrue(source.apply("interest", scope, edit, snapshot))
            val after = vault.load()
            val saved = after.active.entries.single()
            assertEquals("海景", saved.title)
            assertEquals(entry.note, saved.note)
            assertEquals(entry.topics, saved.topics)
            assertEquals(entry.url, saved.url)
            val malicious = SyncItem(snapshot.id, time + 2, JSONObject(body).put("url", entry.url))
            assertFalse(source.apply("interest", scope, malicious, edit))
            assertFalse(source.apply("interest", scope, SyncItem(snapshot.id, time + 3, null), edit))
            vault.save(after.copy(current = 0))
            assertFalse(source.canSend("interest", scope, edit))
            assertFalse(source.apply("interest", scope, edit, edit))
        } finally {
            vault.save(original.copy(revision = vault.load().revision))
        }
    }

    @Test fun wireIdsAreDeterministicAndSensitiveTextNeverTravels() {
        val song = JSONObject().put("kind", "local").put("title", "双岛").put("artist", "乐队")
            .put("album", "潮汐").put("seconds", 220)
        assertEquals("2e531af69727c64bebc9b9993c38b29c", syncSongId(song))
        val repo = checkNotNull(ShareLinks.parse("https://github.com/demo/test", time / 1000))
        assertEquals("interest-6ea76e1b1825cd23d87b6d6c4136f4f7dedb6995f606c22a9fda6891db730c41",
            checkNotNull(publicInterest("litz-demo", repo)).id)
        for (unsafe in listOf("/music/one", "content:skip", "file:skip", "../skip", "key=sample",
            "password=sample", "signature=sample", "Bearer sample", "https://media.invalid/")) {
            assertNull(syncSongId(JSONObject(song.toString()).put("artist", unsafe)))
        }
        assertNull(syncSongId(song.put("stream", "https://media.invalid/")))
        assertNull(publicInterest("", checkNotNull(ShareLinks.parse("https://b23.tv/sample", time / 1000))))
    }
}
