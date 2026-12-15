package site.litzs.pulse

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.ui.BookLandscape

class CoverArtTest {
    @get:Rule val ui = createComposeRule()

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
