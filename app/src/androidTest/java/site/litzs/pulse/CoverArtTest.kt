package site.litzs.pulse

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.digest
import site.litzs.pulse.ui.BookLandscape
import site.litzs.pulse.ui.HomeSleeve
import site.litzs.pulse.ui.ListenAndRead

class CoverArtTest {
    @get:Rule val ui = createComposeRule()

    private fun isolated(block: (Context) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "cover-fixture-" + UUID.randomUUID()
        val root = File(base.cacheDir, prefix)
        check(root.mkdir())
        val stores = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val c = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir() = root
            override fun getFilesDir() = root
            override fun getNoBackupFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                stores.add(prefix + name)
                return base.getSharedPreferences(prefix + name, mode)
            }
        }
        try {
            block(c)
        } finally {
            stores.forEach { base.deleteSharedPreferences(it) }
            root.deleteRecursively()
        }
    }

    private fun png(color: Int): ByteArray {
        val image = Bitmap.createBitmap(36, 36, Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        val output = ByteArrayOutputStream()
        check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        image.recycle()
        return output.toByteArray()
    }

    private fun expectColor(tag: String, color: Int) {
        ui.waitUntil(5_000) {
            val nodes = ui.onAllNodesWithTag(tag, useUnmergedTree = true)
            if (nodes.fetchSemanticsNodes().isEmpty()) return@waitUntil false
            val image = nodes[0].captureToImage().asAndroidBitmap()
            image.getPixel(image.width / 2, image.height / 2) == color
        }
    }

    @Test fun homeSleeveTracksCustomArtEditsAndSongsEvenOnTheSameAlbum() = isolated { c ->
        val first = Track("one", "雨前", "纸船", "清晨", "本机", 60, "song", "", "", 0, "")
        val next = first.copy(key = "two", name = "夜航")
        val red = Pressing(art = ReleaseLookup.store(c, png(Color.RED)))
        val blue = Pressing(art = ReleaseLookup.store(c, png(Color.BLUE)))
        val song = mutableStateOf(first.copy(pressing = red))
        ui.setContent {
            CompositionLocalProvider(LocalContext provides c) { HomeSleeve(song.value, active = false) }
        }
        expectColor("home-song-art", Color.RED)
        ui.runOnIdle { song.value = first.copy(pressing = blue) }
        expectColor("home-song-art", Color.BLUE)
        ui.runOnIdle { song.value = next }
        fun capturePrint() = ui.onNodeWithTag("home-sleeve-print").captureToImage().asAndroidBitmap()
        val other = capturePrint()
        ui.onNodeWithTag("home-song-art").assertDoesNotExist()
        ui.runOnIdle { song.value = first }
        assertFalse(other.sameAs(capturePrint()))
    }

    @Test fun homeBookUsesTheLivePosterEvenWhenTitleAndTimestampStayTheSame() = isolated { c ->
        val prefs = ReaderStore.prefs(c)
        val summary = Glimpse("山野札记", at = 17, a = 25)
        fun select(id: String, color: Int): File {
            val folder = ReaderStore.folder(c, id).apply { mkdirs() }
            val poster = File(folder, "poster")
            BookFiles.atomic(poster, png(color))
            BookFiles.atomic(File(folder, "widget-cover"), png(Color.BLACK))
            prefs.edit().putString("current", id).putString(id + "tiny", summary.json()).apply()
            ReaderStore.rev.value++
            return poster
        }
        val first = digest("home-edition-a")
        val second = digest("home-edition-b")
        val poster = select(first, Color.RED)
        ui.setContent {
            CompositionLocalProvider(LocalContext provides c) {
                ListenAndRead(setOf(Part.READER), summary) {}
            }
        }
        expectColor("home-book-art", Color.RED)
        BookFiles.atomic(poster, png(Color.BLUE))
        BookFiles.invalidateCover(first)
        expectColor("home-book-art", Color.BLUE)
        select(second, Color.GREEN)
        expectColor("home-book-art", Color.GREEN)
        prefs.edit().putBoolean(second + "quiet", true).apply()
        ReaderStore.rev.value++
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("home-book-art", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithTag("home-jacket-print", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("home-book-action").assertDoesNotExist()
    }

    @Test fun cachedArtworkTracksTheBookAndItsDimensions() {
        val seed = mutableIntStateOf(-12)
        val width = mutableIntStateOf(82)
        ui.setContent {
            BookLandscape(seed.intValue, Modifier.size(width.intValue.dp, 126.dp).testTag("jacket"))
        }
        fun capture() = ui.onNodeWithTag("jacket").captureToImage().asAndroidBitmap()
        val initial = capture()
        assertTrue(initial.width > 0 && initial.height > initial.width)
        assertFalse(initial.getPixel(1,1) == initial.getPixel(1, initial.height - 2))
        ui.runOnIdle { seed.intValue = 27 }
        val other = capture()
        assertFalse(initial.sameAs(other))
        ui.runOnIdle { width.intValue = 112 }
        val wider = capture()
        assertTrue(wider.width > other.width)
        assertEquals(wider.height,other.height)
        ui.runOnIdle { seed.intValue = -12; width.intValue = 82 }
        assertTrue(initial.sameAs(capture()))
    }
    @Test fun generatedJacketsAreCappedAndCachedAcrossShelfJumps():Unit=kotlinx.coroutines.runBlocking {
        val cache=site.litzs.pulse.ui.ShelfLandscapes
        val first=cache.get(-1)
        val prints=mutableSetOf<List<Int>>()
        repeat(cache.count) { n->
            val drawing=cache.get(n).asAndroidBitmap()
            // Inspect the whole composition, not just two corners of its background.
            val samples=List(18*26) {i->drawing.getPixel(
                (i%18+1)*drawing.width/19, (i/18+1)*drawing.height/27
            )}
            assertTrue("Unexpectedly flat jacket $n",samples.toSet().size>=12)
            assertTrue("Transparent gap in jacket $n",samples.all {it ushr 24 == 255})
            assertTrue("Duplicate jacket $n",prints.add(samples))
        }
        assertTrue(first===cache.get(cache.count-1))
        assertTrue(first===cache.get(2*cache.count-1))
        assertFalse(cache.get(2)===first)
        assertTrue(first.width*first.height*4L*cache.count<=8L*1024*1024)
    }
}
