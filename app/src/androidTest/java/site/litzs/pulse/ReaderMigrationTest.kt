package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

/** Run only after the fixture installed the signed 3.1 APK and seeded its own test books. */
class ReaderMigrationTest {
    @Test
    fun originalStateSurvivesInPlaceInstall() = runBlocking {
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("from31") == "1" &&
                Build.HARDWARE in listOf("goldfish", "ranchu")
        )
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = SettingsRepository(c)
        assertTrue(repo.registered())
        assertEquals(1, repo.current().visibleSubscriptions.size)
        val books = ReaderStore.books(c)
        val snapshot = c.getSharedPreferences("upgrade-check", 0)
        val start = snapshot.getString("current", null)
        assertNotNull(start)
        assertEquals(start, ReaderStore.current(c)!!.id)
        val txt = books.first { it.title == "潮汐观测" }
        assertEquals(3, txt.page)
        assertEquals(50, txt.progress)
        assertEquals(70, txt.offset)
        val old = Notebook.all(c, txt).single()
        assertTrue(old.bookmark)
        assertEquals(3, old.point.section)
        assertTrue(ReaderStore.content(c, txt, 3).contains("海浪"))
        val epub = books.first { it.title == "山间四季" }
        assertEquals("林溪", epub.author)
        assertEquals(50, epub.progress)
        assertTrue(ReaderStore.content(c, epub, 0).contains("燕子"))
        val comic = books.first { it.title == "夜航" }
        assertEquals(3, comic.pages.size)
        assertEquals(33, comic.progress)
        assertNotNull(ReaderStore.image(c, comic, comic.pages.last().src, 240))
        Unit
    }
}
