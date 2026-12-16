package site.litzs.pulse

import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.*
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

/** End-to-end on a local-only emulator: the messages here come from Chromium, not a mock. */
class TypesetterTest {
    @get:Rule val ui = createComposeRule()
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val events = CopyOnWriteArrayList<JSONObject>()
    private val port = ReaderPort()

    private fun last(type: String) = events.lastOrNull { it.optString("type") == type }

    private fun await(
        type: String,
        after: Int = 0,
        f: (JSONObject) -> Boolean = { true },
    ): JSONObject {
        try {
            ui.waitUntil(timeoutMillis = 18000) {
                last("error") != null ||
                    events.drop(after).any { it.optString("type") == type && f(it) }
            }
        } catch (ex: Throwable) {
            throw AssertionError("missing $type: " + events.takeLast(3), ex)
        }
        assertNull(last("error")?.toString(), last("error"))
        return events.drop(after).last { it.optString("type") == type && f(it) }
    }

    private fun send(type: String, vararg values: Pair<String, Any?>): Int {
        val n = events.size
        ui.runOnUiThread { port.send(type, *values) }
        return n
    }

    private fun launch(book: Volume) {
        val config =
            packet(
                "init",
                "style" to ReadingStyle().json(),
                "paint" to JSONArray(Notebook.paint),
                "notes" to JSONArray(),
                "section" to 0,
                "location" to "",
                "offset" to 0,
            )
        ui.setContent { PaperView(book, config, port, Modifier.fillMaxSize()) { events.add(it) } }
        await("ready")
        await("position") { it.optString("excerpt").isNotBlank() }
    }

    @Before
    fun onlyLocal() {
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
                android.os.Build.HARDWARE in setOf("goldfish", "ranchu")
        )
    }

    @Test
    fun pageProjectionOnlyExportsCurrentRange() {
        val book=insert("当前页.txt",("第一章 星光\n" + (1..430).joinToString("\n") {
            "长桥上的灯一盏盏亮了起来，远处的汽笛响了。第" + it + "行。"
        } + "\n不可见的末行").toByteArray())
        launch(book)
        val at=send("cast-page","sequence" to 7)
        val visible=await("cast-page",at) {it.optLong("sequence")==7L}
        assertTrue(visible.getString("body").contains("汽笛"))
        assertFalse(visible.getString("body").contains("不可见的末行"))
        assertFalse(visible.has("notes"))
        assertEquals(last("position")?.optString("cfi"),visible.optString("cfi"))
    }

    @Test
    fun turnMeasurements() {
        val v = insert("翻页测量.txt", ("第一章 春潮\n" +
            (1..540).joinToString("\n") { "海边第${it}行。光落在礁石旁，两艘木船系在防波堤旁边，潮水退下的时候，沙上留下细密的纹路。" }).toByteArray())
        launch(v)
        Thread.sleep(550)
        fun page() = last("position")!!.getString("counter").substringBefore(" /").trim().toInt()
        fun report(animate: Boolean) {
            val times = mutableListOf<Long>()
            repeat(9) {
                val before = page()
                val t = android.os.SystemClock.elapsedRealtime()
                val at = send("turn", "next" to true)
                await("position", at) { it.optString("counter").substringBefore(" /").trim().toIntOrNull() == before + 1 }
                times.add(android.os.SystemClock.elapsedRealtime() - t)
                Thread.sleep(140)
            }
            android.util.Log.i("LitzBench", "animation=$animate medianMs=${times.sorted()[4]} samples=$times")
        }
        report(true)
        send("style", "style" to ReadingStyle(animate = false).json())
        Thread.sleep(650)
        report(false)
        val prev = page()
        val n = events.size
        ui.runOnUiThread { repeat(4) { port.send("turn", "next" to true) } }
        await("position", n) { it.optString("counter").substringBefore(" /").trim().toIntOrNull() == prev + 4 }
        assertEquals(prev + 4, page())
    }

    @Test
    fun epubCrossingContinuity() {
        // Use a real publication with a local cover and four independent spine items.
        val book=runBlocking { site.litzs.pulse.ui.sample(ctx) }
        launch(book)
        Thread.sleep(500)
        val initial = last("position")!!.getString("cfi")
        val timings = mutableListOf<Long>()
        val eventsPerChange = mutableListOf<Int>()
        val interesting = listOf(1,2,3,2,1,0)
        repeat(3) {
            for (destination in interesting) {
                val t=android.os.SystemClock.elapsedRealtime()
                val index=send("go","section" to destination)
                val p=await("position",index){
                    it.optInt("section")==destination && it.optString("excerpt").isNotBlank()
                }
                timings.add(android.os.SystemClock.elapsedRealtime()-t)
                assertTrue(p.getString("cfi").startsWith("epubcfi("))
                Thread.sleep(275)
                assertEquals(destination,last("position")!!.getInt("section"))
                eventsPerChange.add(events.drop(index).count { it.optString("type")=="position" })
            }
        }
        val mark=send("go","cfi" to initial)
        await("position",mark){ it.getString("cfi")==initial }
        // Hosted runners have variable CPU speed. Fail on duplicated anchors or
        // pronounced stalls, and report the sample distribution for smaller changes.
        assertTrue("Repeated positions "+eventsPerChange,eventsPerChange.sum() <= timings.size*2)
        assertTrue("Chapter switch stalled "+timings,timings.sorted()[timings.size/2] < 800)
        val info=android.os.Bundle()
        info.putString("stream","epub medianMs="+timings.sorted()[timings.size/2]+
            " p90Ms="+timings.sorted()[timings.size*9/10]+" events="+eventsPerChange.sum()+
            " transitions="+timings.size+" timings="+timings)
        InstrumentationRegistry.getInstrumentation().sendStatus(2,info)
    }

    @Test
    fun rapidEpubJumpsKeepOnlyTheCurrentChapterActive() {
        val book = runBlocking { site.litzs.pulse.ui.sample(ctx) }
        launch(book)
        // Start with a prepared neighbour, then choose a different destination.
        Thread.sleep(440)
        val here = last("position")!!.getString("cfi")
        val n = events.size
        val path = listOf(3,1,2,0,1,3,2)
        ui.runOnUiThread { path.forEach { port.send("go", "section" to it) } }
        ui.waitUntil(18_000) {
            events.drop(n).filter { it.optString("type")=="position" }
                .map { it.optInt("section") }.distinctUntilChanged() == path
        }
        Thread.sleep(350)
        assertEquals(2,last("position")!!.getInt("section"))
        val reset = send("go","cfi" to here)
        await("position",reset) { it.optString("cfi")==here && it.optInt("section")==0 }
        val changed = send("style","style" to ReadingStyle(size=25,scrolling=true).json())
        await("position",changed) { it.optString("counter").endsWith("%") }
        val next = send("go","section" to 1)
        await("position",next) { it.optInt("section")==1 && it.optString("excerpt").isNotBlank() }
        val paged = send("style","style" to ReadingStyle(size=21,scrolling=false).json())
        await("position",paged) { it.optString("counter").contains(" / ") }
        assertEquals(1,last("position")!!.getInt("section"))
        assertNull(last("error"))
    }

    @Test
    fun chapterJumpsPreserveTheLayoutRequestedBeforeEachJump() {
        launch(runBlocking { site.litzs.pulse.ui.sample(ctx) })
        val start = events.size
        // No waits between these commands. A slow relayout must not swallow a jump,
        // and the second style must not cancel the first across a chapter boundary.
        ui.runOnUiThread {
            port.send("style", "style" to ReadingStyle(size = 25, scrolling = true).json())
            port.send("go", "section" to 1)
            port.send("style", "style" to ReadingStyle(size = 21, scrolling = false).json())
            port.send("go", "section" to 2)
        }
        await("position", start) {
            it.optInt("section") == 2 && it.optString("excerpt").isNotBlank() && it.optString("counter").contains(" / ")
        }
        val positions = events.drop(start).filter { it.optString("type") == "position" }
        val chapters = positions.map { it.getInt("section") }.distinctUntilChanged()
        assertEquals(listOf(1, 2), chapters.dropWhile { it == 0 })
        val beforeFirstJump = positions.takeWhile { it.getInt("section") == 0 }
        assertTrue(beforeFirstJump.any { it.optString("counter").endsWith("%") })
        val secondChapter = positions.filter { it.getInt("section") == 1 }
        assertTrue(secondChapter.first().optString("counter").endsWith("%"))
        assertTrue(secondChapter.any { it.optString("counter").endsWith("%") && it.optString("excerpt").isNotBlank() })
        assertTrue(secondChapter.last().optString("counter").contains(" / "))
        assertNull(last("error"))
    }

    private fun List<Int>.distinctUntilChanged() = filterIndexed { i,value -> i==0 || this[i-1]!=value }

    @Test
    fun readiumCatalogAndCfi() {
        val book = runBlocking { site.litzs.pulse.ui.sample(ctx) }
        val result=runBlocking { EpubLibrary.catalog(ctx,ReaderStore.file(ctx,book.id),book.id,"Sample",book.at) }
        assertNotNull("Readium did not accept the EPUB fixture",result)
        assertEquals("北岬来信",result!!.title)
        assertEquals(4,result.pages.size)
        assertTrue(result.cover,result.cover.isNotEmpty())
        assertTrue(EpubLibrary.navigation(ctx,book)!!.getJSONArray("toc").length()>0)
        launch(book)
        assertEquals("Readium 3.3.0",last("ready")!!.optString("source"))
        val cfi=await("position"){it.optString("excerpt").isNotBlank()}.getString("cfi")
        val next=send("go","section" to 2)
        await("position",next){it.optInt("section")==2}
        val anchor=send("go","cfi" to cfi)
        await("position",anchor){it.optInt("section")==0}
    }

    @Test
    fun pageSelectionSearchAndJump() {
        val v = runBlocking {
            val txt = File(ctx.cacheDir, "分页试读.txt")
            txt.writeText(
                (1..5).joinToString("\n") { i ->
                    "第" +
                        i +
                        "章 夜行\n" +
                        "翻过山岗以后，雪就停了。墙头的雪略厚些，露出一小截青瓦。\n".repeat(80) +
                        if (i == 4) "山河故人\n" else "旧事\n"
                }
            )
            ReaderStore.importBook(ctx, Uri.fromFile(txt))
            ReaderStore.books(ctx).first { it.title == "分页试读" }
        }
        launch(v)
        val first = await("position")
        val at = send("turn", "next" to true)
        val second = await("position", at) { it.optString("cfi") != first.optString("cfi") }
        assertEquals("page turns must not skip the chapter", 0, second.getInt("section"))
        assertTrue(second.getString("cfi").startsWith("epubcfi("))
        send("search", "query" to "山河故人", "token" to 4)
        assertEquals(1, await("searched").getInt("found"))
        val hit = events.mapNotNull { it.optJSONArray("rows")?.optJSONObject(0) }.first()
        val jump = send("go", "cfi" to hit.getString("cfi"), "hit" to true)
        await("position", jump) { it.optInt("section") == 3 }
        val back = send("go", "cfi" to second.getString("cfi"))
        await("position", back) { it.optInt("section") == 0 }
        val n =
            send("style", "style" to ReadingStyle(size = 26, convert = 2, scrolling = true).json())
        await("position", n)
    }

    @Test
    fun existingEpub() {
        val v = runBlocking { ReaderStore.books(ctx).firstOrNull { it.title == "山间四季" } ?: seasonsFixture(ctx) }
        launch(v)
        assertTrue(
            last("position").toString(),
            last("position")!!.getString("excerpt").contains("初春"),
        )
        val n = send("turn", "next" to true)
        await("position", n) { it.optInt("section") == 1 }
    }

    private fun insert(name: String, data: ByteArray): Volume = runBlocking {
        val file = File(ctx.cacheDir, name).apply { writeBytes(data) }
        ReaderStore.importBook(ctx, Uri.fromFile(file), name, true)
        requireNotNull(ReaderStore.current(ctx))
    }

    private fun outlineBook(withChapters: Boolean): Volume {
        val bytes = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bytes).use { zip ->
            fun add(name: String, body: String) {
                val entry = java.util.zip.ZipEntry(name)
                val data = body.toByteArray()
                if (name == "mimetype") {
                    entry.method = java.util.zip.ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.crc = java.util.zip.CRC32().run { update(data); value }
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
            add("mimetype", "application/epub+zip")
            add("META-INF/container.xml", """<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="main.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            add("main.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>长卷小记</dc:title><dc:identifier id="id">urn:uuid:667df2a6-2b49-4ef4-9086-542012345678</dc:identifier><dc:language>zh</dc:language><meta property="dcterms:modified">2025-04-07T00:00:00Z</meta></metadata>
                <manifest><item id="nav" href="toc.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="first" href="first.xhtml" media-type="application/xhtml+xml"/><item id="tail" href="tail.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="first"/><itemref idref="tail"/></spine></package>""")
            fun html(body:String)="""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>长卷</title></head><body>""" + body + "</body></html>"
            val front = if (withChapters) """<li><a href="first.xhtml#island">原书卷首</a></li>""" else ""
            add("toc.xhtml", html("""<nav epub:type="toc"><ol>""" + front + """<li><a href="tail.xhtml">出版说明</a></li></ol></nav>"""))
            val body="<p>纸灯被人撑开时，潮水刚好漫过石阶。巷口的铃声由远而近。</p>".repeat(46)
            add("first.xhtml", html("""<p hidden="hidden">第一回 隐藏文字</p><p id="island">第一回　海岛</p>""" +
                body + """<p>第二回 <b>返航</b></p>""" + body + """<p id="cafe">第三回 海湾</p>""" + body))
            add("tail.xhtml", html("<h1>出版说明</h1><p>小记完。</p>"))
        }
        return insert(if(withChapters) "长卷原目录.epub" else "长卷补目录.epub", bytes.toByteArray())
    }

    @Test
    fun repairsOnlyWeakTocAndNavigatesWithinSpine() {
        val v=outlineBook(false)
        val recovered=site.litzs.pulse.reader.EpubLibrary.navigation(ctx,v)!!.getJSONArray("toc")
        assertEquals(4,recovered.length())
        assertEquals("第二回 返航",recovered.getJSONObject(1).getString("label"))
        assertEquals("出版说明",recovered.getJSONObject(3).getString("label"))
        launch(v)
        val items=last("toc")!!.getJSONArray("items")
        assertEquals(4,items.length())
        for (i in listOf(1,2,0)) {
            val row=items.getJSONObject(i)
            assertEquals(0,row.getInt("i"))
            val href=row.getString("href")
            val n=send("go","section" to 0,"href" to href)
            val point=await("position",n) { it.optString("tocHref")==href }
            assertEquals(row.getString("label"),point.getString("title"))
            assertTrue(point.getString("counter"), point.getString("counter").startsWith("1 / "))
            assertTrue(point.getString("cfi").startsWith("epubcfi("))
        }
    }

    @Test
    fun keepsOriginalTableWhenAvailable() {
        val v=outlineBook(true)
        val nav=site.litzs.pulse.reader.EpubLibrary.navigation(ctx,v)!!
        val items=nav.getJSONArray("toc")
        assertEquals(2,items.length())
        assertFalse(items.getJSONObject(0).optBoolean("derived"))
        assertEquals("原书卷首",items.getJSONObject(0).getString("label"))
        assertEquals("出版说明",items.getJSONObject(1).getString("label"))
    }

    @Test
    fun fictionBookAndStyle() {
        val data =
            """<?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
            <description><title-info><genre>prose</genre><author><first-name>岳</first-name><last-name>林</last-name></author><book-title>海边的风</book-title><lang>zh</lang></title-info><document-info><id>10045</id><version>1</version></document-info></description>
            <body><section><title><p>序曲</p></title><p>海风从这里过。</p></section><section><title><p>尾声</p></title><p>沙滩又恢复安静。</p></section></body></FictionBook>"""
        val v = insert("海边的风.fb2", data.toByteArray())
        launch(v)
        send("search", "query" to "沙滩", "token" to 55)
        assertEquals(1, await("searched").getInt("found"))
    }

    @Test
    fun palmDocMobi() {
        val text = "<html><body><h1>下雨天</h1><p>门廊上有一柄蓝色雨伞。</p></body></html>".toByteArray()
        val title = "下雨天".toByteArray()
        val data = java.nio.ByteBuffer.allocate(96 + 280 + text.size)
        data.position(60)
        data.put("BOOKMOBI".toByteArray())
        data.putShort(76, 2)
        data.putInt(78, 96)
        data.putInt(86, 376)
        data.position(96)
        val h = data.slice()
        h.putShort(0, 1)
        h.putInt(4, text.size)
        h.putShort(8, 1)
        h.putShort(10, 4096)
        h.position(16)
        h.put("MOBI".toByteArray())
        h.putInt(20, 232)
        h.putInt(24, 2)
        h.putInt(28, 65001)
        h.putInt(32, 42)
        h.putInt(36, 6)
        h.putInt(84, 248)
        h.putInt(88, title.size)
        h.put(95, 4)
        h.putInt(108, 2)
        h.putInt(244, -1)
        h.position(248)
        h.put(title)
        h.position(280)
        h.put(text)
        val v = insert("下雨天.mobi", data.array())
        launch(v)
        assertTrue(
            last("position").toString(),
            last("position")!!.getString("excerpt").contains("蓝色雨伞"),
        )
    }

    @Test
    fun uncachedSerialReturnsAndRetryLoadsWithoutLosingPages() {
        val f = File(ctx.cacheDir, "翻越篇章.txt")
        f.writeText("第一章 傍晚\n这是第一节。\n第二章 清晨\n这是第二节。")
        val original = runBlocking {
            ReaderStore.importBook(ctx, Uri.fromFile(f))
            ReaderStore.books(ctx).first { it.title == "翻越篇章" }
        }
        val book = original.copy(kind = "连载")
        val next = File(ReaderStore.folder(ctx, book.id), book.pages[1].src)
        val bytes = next.readBytes()
        try {
            next.delete()
            launch(book)
            send("turn", "next" to true)
            assertEquals(1, await("missing").getInt("i"))
            next.writeBytes(bytes)
            val sent = send("go", "section" to 1)
            await("position", sent) {
                it.optInt("section") == 1 && it.optString("excerpt").contains("第二节")
            }
            val previous = send("turn", "next" to false)
            await("position", previous) {
                it.optInt("section") == 0 && it.optString("excerpt").contains("第一节")
            }
        } finally {
            next.writeBytes(bytes)
            runBlocking { ReaderStore.remove(ctx, original) }
        }
    }
}
