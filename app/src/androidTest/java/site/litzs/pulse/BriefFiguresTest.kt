package site.litzs.pulse

import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.BriefFigure
import site.litzs.pulse.interests.BriefZoom
import site.litzs.pulse.rss.*
import site.litzs.pulse.ui.theme.ChajianTheme

class BriefFiguresTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val driver get() = InstrumentationRegistry.getInstrumentation()
    private val c get() = driver.targetContext
    private val account = readerScope("fixture", "synthetic", UUID.randomUUID().toString())
    private val url = "https://images.invalid/radar.png?w=1920"
    private val folder get() = File(c.cacheDir, "rss-media/$account")
    private val original get() = File(folder, readerScope("image", account, url))

    @Before fun isolated() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(Build.HARDWARE in listOf("goldfish", "ranchu"))
        check(Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
    }

    private fun picture(noise: Boolean = false): ByteArray {
        val bitmap = Bitmap.createBitmap(1920, 960, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff226677.toInt())
            val random = java.util.Random(34)
            val row = IntArray(1024)
            repeat(if (noise) 820 else 10) { y ->
                for (x in row.indices) row[x] = random.nextInt() or 0xff000000.toInt()
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun waitForTag(tag: String, present: Boolean = true) {
        ui.waitUntil(12_000) {
            ui.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() == present
        }
    }

    private fun waitForDetail() {
        ui.waitUntil(12_000) {
            ui.onAllNodesWithText("1920 × 960 像素", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun variantsReuseTheOriginalWithoutConfusingArticleThumbnailAndFullSize() {
        val cache = ReaderImageCache(c.cacheDir, account)
        try {
            val bytes = picture(noise = true)
            assertTrue(bytes.size in (2 * 1024 * 1024 + 1)..(5 * 1024 * 1024))
            val preview = ReaderImageSize.Brief.preview(1080, 1600)
            val detail = ReaderImageSize.Brief.Detail
            runBlocking {
                val old = cache.get(url, 720, true, { bytes }) { it() }
                assertTrue(old.width in 3..720)
                val card = cache.get(url, preview, true, { error("unnecessary download") }) { it() }
                assertEquals(1080, card.width)
                assertEquals(540, card.height)
                val full = cache.get(url, detail, false, { error("unnecessary download") }) { it() }
                assertEquals(1920, full.width)
                assertEquals(960, full.height)
                assertTrue(original.readBytes().contentEquals(bytes))
                assertSame(old, cache.peek(url, 720))
            }
            for ((w, h) in listOf(50000 to 3, 3 to 50000, 50000 to 50000, 4097 to 1201, 7680 to 4320)) {
                for (size in listOf(preview, detail)) {
                    val step = size.sample(w, h)
                    val x = (w + step - 1) / step
                    val y = (h + step - 1) / step
                    assertTrue(maxOf(x, y) <= 4096 && x.toLong() * y <= 4L * 1024 * 1024)
                }
            }
        } finally {
            cache.close()
            folder.deleteRecursively()
        }
    }

    @Test fun panBoundsFollowTheFittedPictureAndDoubleTapRestoresTheWholeImage() {
        val zoom = BriefZoom()
        zoom.layout(IntSize(1000, 800), 2000, 1000)
        zoom.move(1.5f, pan = Offset(900f, -900f))
        assertEquals(Offset(250f, 0f), zoom.offset)
        assertFalse(zoom.pan(0f, -1f))
        assertFalse(zoom.pan(0f, 1f))
        zoom.move(20f, pan = Offset(-9000f, 9000f))
        assertEquals(6f, zoom.scale, 0f)
        assertEquals(Offset(-2500f, 1100f), zoom.offset)
        zoom.toggle(Offset.Zero)
        assertEquals(Offset.Zero, zoom.offset)
        zoom.toggle(Offset(750f, 400f))
        assertEquals(Offset(-375f, 0f), zoom.offset)
        zoom.layout(IntSize(1000, 800), 500, 2000)
        assertEquals(Offset.Zero, zoom.offset)
        assertTrue(zoom.pan(0f, 1f))
        zoom.reset()
        assertEquals(1f, zoom.scale, 0f)
        assertFalse(zoom.pan(1f, 1f))
        assertFalse(zoom.pan(-1f, -1f))
        assertEquals(Offset.Zero, zoom.offset)
    }

    @Test fun detachedManualCardOpensFullResolutionAndDropsTheViewerOnAccountOrStyleChange() {
        val cache = ReaderImageCache(c.cacheDir, account)
        val current = mutableStateOf(true)
        val style = mutableStateOf(ReadingStyle(autoImages = false))
        try {
            runBlocking { cache.get(url, 720, false, { picture() }) { it() } }
            ui.setContent {
                ChajianTheme {
                    Column(Modifier.width(220.dp)) {
                        BriefFigure(null, cache, account, { current.value }, url, "合成宽图", 7, style.value)
                    }
                }
            }
            ui.onNodeWithTag("brief-image-7").assertDoesNotExist()
            ui.onNodeWithTag("brief-load-7").performClick()
            waitForTag("brief-image-7")
            ui.onNodeWithTag("brief-image-7").assertHasClickAction().performClick()
            waitForDetail()
            val image = ui.onNodeWithTag("brief-zoom-7")
            image.performTouchInput { doubleClick(center) }
            image.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 250%"))
            ui.onNodeWithTag("brief-fit-7").performClick()
            image.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 100%"))
            ui.onNodeWithTag("brief-plus-7").performClick()
            image.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 150%"))
            driver.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitForTag("brief-viewer-7", false)
            ui.onNodeWithTag("brief-image-7").performClick()
            waitForDetail()
            ui.runOnIdle { current.value = false }
            waitForTag("brief-viewer-7", false)
            ui.onNodeWithTag("brief-image-7").assertDoesNotExist()
            ui.runOnIdle { current.value = true }
            ui.onNodeWithTag("brief-load-7").performClick()
            waitForTag("brief-image-7")
            ui.onNodeWithTag("brief-image-7").performClick()
            waitForDetail()
            ui.runOnIdle { style.value = style.value.copy(showImage = false) }
            waitForTag("brief-viewer-7", false)
            ui.onNodeWithTag("brief-image-7").assertDoesNotExist()
            ui.onNodeWithTag("brief-placeholder-7").assertDoesNotExist()
        } finally {
            cache.close()
            folder.deleteRecursively()
        }
    }

    @Test fun readerPreviewSurvivesEvictionAndTheExplicitDetailRetryUsesTheReaderTransport() {
        val reader = object : ReaderRemote {
            override val account = this@BriefFiguresTest.account
            override val writable = false
            override fun current() = true
            override suspend fun directory(): RssSnapshot = error("unexpected directory")
            override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch = error("unexpected feed")
            override suspend fun submit(batch: FlagBatch): Set<String> = error("unexpected write")
        }
        val bytes = picture()
        val calls = AtomicInteger()
        val transport = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() != url) throw IOException("unexpected fixture request")
            if (calls.incrementAndGet() == 2) throw IOException("fixture offline")
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("Fixture").body(bytes.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val session = ReaderSession(c, reader, transport)
        val cache = ReaderImageCache(c.cacheDir, account)
        try {
            ui.setContent {
                ChajianTheme {
                    Column(Modifier.width(220.dp)) {
                        BriefFigure(session, cache, account, { true }, url, "合成插图", 3, ReadingStyle())
                    }
                }
            }
            waitForTag("brief-image-3")
            assertEquals(1, calls.get())
            assertTrue(original.delete())
            ui.onNodeWithTag("brief-image-3").performClick()
            waitForTag("brief-retry-3")
            ui.onNodeWithTag("brief-zoom-3").assertIsDisplayed()
            assertEquals(2, calls.get())
            ui.onNodeWithTag("brief-retry-3").performClick()
            waitForDetail()
            ui.onNodeWithTag("brief-close-3").performClick()
            waitForTag("brief-viewer-3", false)
            ui.onNodeWithTag("brief-image-3").performClick()
            waitForDetail()
            assertEquals(3, calls.get())
            ui.onNodeWithTag("brief-close-3").performClick()
        } finally {
            session.stop()
            cache.close()
            folder.deleteRecursively()
        }
    }
}
