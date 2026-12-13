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
        val v = runBlocking { ReaderStore.books(ctx).first { it.title == "山间四季" } }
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
