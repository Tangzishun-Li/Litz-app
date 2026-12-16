package site.litzs.pulse

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.reader.*
import site.litzs.pulse.reader.cast.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class ReadingCastTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext

    @Test fun webShelfOnlySharesPublicCachedBooksAndRejectsStaleLocations() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(android.os.Build.HARDWARE in setOf("goldfish", "ranchu"))
        val book = runBlocking { seasonsFixture(ctx) }
        val endpoint = WebShelf(ctx)
        fun call(route: String, id: String = "", ticket: String = "", offset: String = "") =
            endpoint.handle(ShelfRequest(route, id, "", "", ticket, offset)) { write -> write(); true }
        ReaderStore.rememberAt(ctx, book, 0, 0, location = "", percent = 0)
        val shelf = call("GET /shelf").json
        assertFalse(shelf.contains(book.id))
        assertFalse(shelf.contains("spring.xhtml"))
        fun rows(json: String = call("GET /shelf").json): List<JSONObject> {
            val books = JSONObject(json).getJSONArray("books")
            return (0 until books.length()).map { books.getJSONObject(it) }
        }
        fun current(books: List<JSONObject>) = books.single { it.getBoolean("current") }.also {
            assertEquals(book.title, it.getString("title"))
        }.getString("id")
        val handle = current(rows(shelf))
        assertEquals(404, call("GET /chapter", book.id).status)
        val toc = JSONObject(call("GET /contents", handle).json)
        assertEquals(2, toc.getInt("count"))
        val page = JSONObject(call("GET /chapter", handle).json)
        val offset = page.getString("text").indexOf("燕子")
        assertTrue(offset > 0)
        val ticket = page.getString("ticket")
        assertEquals(400, call("POST /position", ticket = ticket, offset = "-1").status)
        assertEquals(200, call("POST /position", ticket = ticket, offset = offset.toString()).status)
        assertEquals(409, call("POST /position", ticket = ticket, offset = "0").status)
        val again = JSONObject(call("GET /chapter", handle).json)
        assertEquals(offset, again.getInt("offset"))
        ReaderStore.rememberAt(ctx, book, 1, 0, location = "", percent = 50)
        assertEquals(409, call("POST /position", ticket = again.getString("ticket"), offset = "0").status)
        assertEquals(1, ReaderStore.progress(ctx, book).page)
        val prefs = ReaderStore.prefs(ctx)
        for (suffix in listOf("private", "archived", "quiet")) {
            // TypesetterTest may have imported another EPUB with the same title.
            // Public editions must stay visible, and a restored book gets a fresh handle.
            val before = rows()
            val selected = current(before)
            assertEquals(200, call("GET /contents", selected).status)
            val revoked = JSONObject(call("GET /chapter", selected).json).getString("ticket")
            val field = book.id + suffix
            try {
                prefs.edit().putBoolean(field, true).apply()
                assertEquals(404, call("GET /chapter", selected).status)
                assertEquals(404, call("GET /contents", selected).status)
                val remaining = rows()
                assertFalse(remaining.any { it.getString("id") == selected })
                assertEquals(before.size - 1, remaining.size)
                assertEquals(before.count { it.getString("title") == book.title } - 1,
                    remaining.count { it.getString("title") == book.title })
            } finally { prefs.edit().remove(field).apply() }
            val restored = current(rows())
            assertNotEquals(selected, restored)
            assertEquals(404, call("GET /chapter", selected).status)
            assertEquals(200, call("GET /contents", restored).status)
            assertEquals(409, call("POST /position", ticket = revoked, offset = "0").status)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Test fun webShelfSearchTurnsPagesAndTransfersTextPositionBetweenBrowsers() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(android.os.Build.HARDWARE in setOf("goldfish", "ranchu"))
        assertEquals(8787, WebLibrary.DEFAULT_PORT)
        assertTrue(WebLibrary.validPort(WebLibrary.DEFAULT_PORT))
        assertTrue(WebLibrary.validPort(9090))
        for (bad in listOf(0, 80, 6000, 6667, 65536)) assertFalse(WebLibrary.validPort(bad))
        val file = File(ctx.cacheDir, "江上航标.txt").apply {
            writeText("第一章 渡江\n" + (1..180).joinToString("\n") {
                "第$it 段。过了芦苇丛，船头对准江心的航标，沿岸的灯火已经亮了。"
            })
        }
        val book = runBlocking {
            ReaderStore.importBook(ctx, Uri.fromFile(file), file.name, true)
            checkNotNull(ReaderStore.current(ctx))
        }
        ReaderStore.rememberAt(ctx, book, 0, 0, location = "", percent = 0)
        val home = ReadingAddress(InetAddress.getByName("127.0.0.1") as Inet4Address, 32)
        val html = ctx.assets.open("web-library.html").bufferedReader().use { it.readText() }
        PageLink(home, html, library = WebShelf(ctx)) { false }.use { server ->
            var pin by mutableStateOf(checkNotNull(server.pairingCode()))
            lateinit var browser: WebView
            ui.setContent {
                key(pin) {
                    AndroidView(factory = { c ->
                        WebView(c).apply {
                            browser = this
                            settings.javaScriptEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            loadUrl(server.url + "#" + pin)
                        }
                    }, modifier = Modifier.fillMaxSize().systemBarsPadding(), onRelease = { it.destroy() }, update = {})
                }
            }
            fun js(code: String): String {
                val latch = CountDownLatch(1)
                var result = ""
                ui.runOnUiThread { browser.evaluateJavascript(code) { result = it; latch.countDown() } }
                check(latch.await(3, TimeUnit.SECONDS))
                return result
            }
            fun openBook() {
                ui.waitForIdle()
                ui.waitUntil(16_000) { js("!!document.querySelector('.book')") == "true" }
                assertEquals("\"\"", js("location.hash"))
                js("document.getElementById('search').value=" + JSONObject.quote(book.title) +
                    ";document.getElementById('search').oninput();document.querySelector('.book').click()")
                ui.waitUntil(16_000) { js("document.querySelector('article').textContent").contains("芦苇丛") }
            }
            openBook()
            js("document.getElementById('next').click()")
            ui.waitUntil(8_000) { ReaderStore.progress(ctx, book).location.isNotEmpty() }
            val saved = ReaderStore.progress(ctx, book).location
            assertTrue((ChapterText.read(ctx, book, 0).range(saved)?.first ?: 0) > 0)
            js("document.getElementById('pass').click()")
            ui.waitUntil(8_000) { server.pairingCode() != null }
            ui.runOnIdle { pin = checkNotNull(server.pairingCode()) }
            openBook()
            ui.waitUntil(6_000) { js("document.getElementById('paper').scrollTop > 0") == "true" }
            assertEquals(saved, ReaderStore.progress(ctx, book).location)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Test fun screenJoinsWithOneUseCodeTurnsTheRealBookAndStopsOnNetworkChange() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(android.os.Build.HARDWARE in setOf("goldfish","ranchu"))
        val file = File(ctx.cacheDir, "窗前.txt").apply {
            writeText("第一章 窗前\n" + (1..360).joinToString("\n") {
                "第$it 段。月亮从檐角升起，山谷里的水声越过窗台，远处是小镇静谧的灯火。"
            } + "\n这行不属于当前页")
        }
        val book = runBlocking {
            ReaderStore.importBook(ctx, Uri.fromFile(file), file.name, true)
            checkNotNull(ReaderStore.current(ctx))
        }
        val home = ReadingAddress(InetAddress.getByName("127.0.0.1") as Inet4Address,32)
        val links = MutableStateFlow<ReadingAddress?>(home)
        lateinit var session: ReadingSession
        lateinit var browser: WebView
        val link = mutableStateOf("")
        ui.setContent {
            ChajianTheme {
                val scope = rememberCoroutineScope()
                val reader = remember { ReadingSession(ctx, book, scope) }
                session = reader
                LaunchedEffect(reader) { reader.page = ReaderSheet.TOOLS }
                Box(Modifier.fillMaxSize()) {
                    NativePaper(reader)
                    ReadingPanels(reader)
                    ReadingCompanion(reader, links)
                    if (link.value.isNotEmpty()) AndroidView(factory = { c ->
                        WebView(c).apply {
                            browser=this
                            layoutParams=ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            settings.javaScriptEnabled=true
                            settings.allowFileAccess=false
                            settings.allowContentAccess=false
                            loadUrl(link.value)
                        }
                    }, modifier=Modifier.fillMaxSize().systemBarsPadding(),onRelease={it.destroy()},update={})
                }
            }
        }
        ui.waitUntil(15000) { !session.busy && session.page == ReaderSheet.TOOLS }
        ui.onNodeWithText("网页投屏").performScrollTo().performClick()
        ui.waitUntil(15000) { !session.busy && session.cast.nativePage != null }
        ui.runOnIdle {
            assertTrue(session.cast.showing)
            assertFalse(session.acceptsPageKeys)
            assertNull(session.page)
        }
        ui.onNodeWithText("开启网页投屏").performScrollTo().assertIsEnabled().performClick()
        ui.waitUntil(12_000) { session.cast.server != null }
        val server = checkNotNull(session.cast.server)
        val before = session.position
        val pin = checkNotNull(server.pairingCode())
        ui.onNodeWithTag("reading-code").assertTextEquals(pin.chunked(4).joinToString(" "))
        ui.runOnIdle { link.value=server.url+"#"+pin }
        ui.waitUntil(18_000) { session.cast.active }
        fun js(code:String):String {
            val latch=CountDownLatch(1)
            var result=""
            ui.runOnUiThread { browser.evaluateJavascript(code) {result=it; latch.countDown()} }
            check(latch.await(3,TimeUnit.SECONDS))
            return result
        }
        ui.waitUntil(16_000) { js("document.querySelector('article').textContent").contains("水声") }
        assertEquals("\"\"",js("location.hash"))
        assertFalse(js("document.body.textContent").contains("这行不属于当前页"))
        assertEquals("true", js("document.getElementById('next').getBoundingClientRect().width > 20"))
        assertEquals("true", js("document.getElementById('desk').getBoundingClientRect().bottom <= " +
            "document.getElementById('nav').getBoundingClientRect().top"))
        assertEquals("false", js("document.querySelector('article').textContent.trimStart().startsWith(" +
            "document.getElementById('chapter').textContent.trim()+'\\n')"))
        val directory = File(ctx.getExternalFilesDir(null),"cast-fixtures").apply {mkdirs()}
        // JavaScript can be ahead of Chromium's composited surface by several frames.
        val painted=CountDownLatch(1)
        ui.runOnUiThread {
            browser.postVisualStateCallback(17L, object: WebView.VisualStateCallback() {
                override fun onComplete(requestId:Long) { browser.postOnAnimation { painted.countDown() } }
            })
        }
        assertTrue(painted.await(6,TimeUnit.SECONDS))
        driver.waitForIdleSync()
        android.os.SystemClock.sleep(380)
        val frame=checkNotNull(driver.uiAutomation.takeScreenshot())
        try {
            File(directory,"screen.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG,100,it)) }
            // A zero-height scroll area can still contain every word in the DOM.
            // Sample the middle of the synthetic page, away from chrome and system bars.
            val page = checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
            try {
                val layout = js("""
                    (() => {
                        const box = el => el.getBoundingClientRect()
                        const area = box(document.getElementById('desk'))
                        const text = box(document.querySelector('article'))
                        const nav = box(document.getElementById('nav'))
                        const visible = Math.min(text.bottom, area.bottom) - Math.max(text.top, area.top)
                        return [innerHeight, area.height, visible, nav.top, nav.bottom]
                    })()
                """.trimIndent())
                val bounds = org.json.JSONArray(layout)
                val viewport = bounds.getDouble(0)
                assertTrue("Clipped reading viewport $layout", viewport > 320 &&
                    bounds.getDouble(1) >= viewport * .60 &&
                    bounds.getDouble(2) >= viewport * .25 &&
                    bounds.getDouble(3) >= viewport * .65 &&
                    bounds.getDouble(4) <= viewport + 1)
                var ink = 0
                for (y in page.height * 3 / 10 until page.height * 7 / 10 step 5) {
                    for (x in page.width / 10 until page.width * 9 / 10 step 5) {
                        if (android.graphics.Color.luminance(page.getPixel(x, y)) < .30f) ink++
                    }
                }
                assertTrue("Blank middle of reading page ($ink pixels, $layout)", ink >= 60)
            } finally { page.recycle() }
        } finally { frame.recycle() }
        val text=js("document.querySelector('article').textContent")
        js("document.getElementById('desk').scrollTop=10000")
        assertEquals("true", js("document.querySelector('article').getBoundingClientRect().bottom <= " +
            "document.getElementById('nav').getBoundingClientRect().top + 1"))
        js("document.getElementById('next').click()")
        ui.waitUntil(12_000) { !session.position.same(before) }
        ui.waitUntil(12_000) {
            val now=js("document.querySelector('article').textContent")
            now!=text && now.contains("水声")
        }
        assertEquals("0", js("document.getElementById('desk').scrollTop"))
        js("document.getElementById('style').click();document.getElementById('more').click()")
        assertEquals("\"26px\"",js("document.documentElement.style.getPropertyValue('--size')"))
        js("document.getElementById('done').click()")
        ui.runOnIdle { session.cast.controls=false }
        ui.waitUntil(12_000) { js("document.getElementById('nav').hidden") == "true" }
        val changed = session.position
        js("document.getElementById('next').click()")
        links.value = null
        ui.waitUntil(7000) { server.state() == PageLink.State.CLOSED }
        assertTrue(session.position.same(changed))
        assertNull(session.cast.server)
    }
}
