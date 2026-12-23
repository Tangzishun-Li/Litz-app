package site.litzs.pulse

import android.appwidget.*
import android.graphics.Bitmap
import android.os.*
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.sample
import site.litzs.pulse.widget.*

class ReadingWidgetTest {
    private val c = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun pinSeveralBooksAndClickSeparateEntries() = runBlocking {
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("bookWidgets") == "1" &&
                Build.HARDWARE in listOf("goldfish", "ranchu")
        )
        val v = sample(c)
        val txt = ReaderStore.books(c).first { it.kind == "TXT" }
        val placeholder = BookWidgets.current(c, ReadingFace(1), Glimpse("书名", "其他书的章节"))
        assertTrue(placeholder.note.isBlank())
        val before = Notebook.all(c, v)
        val entry =
            Jot(Pointer(1, percent = 38, title = "两班船"), "林江想起一条盖在膝上的花格毯子，耳边有低沉的引擎声。", "这行不能显示在桌面上")
        Notebook.save(c, v, before + entry)
        val host = AppWidgetHost(c, 4081)
        val mgr = AppWidgetManager.getInstance(c)
        val provider = ShelfCards.provider(c, Part.READER)
        val configs =
            listOf(
                ReadingFace(0, v.id),
                ReadingFace(0, txt.id),
                ReadingFace(1, v.id, entry.id),
                ReadingFace(2),
                ReadingFace(0, v.id, detail = true),
            )
        val ids = mutableListOf<Int>()
        try {
            for ((i, config) in configs.withIndex()) {
                val id = host.allocateAppWidgetId()
                ids.add(id)
                assertTrue("test host must own the id", mgr.bindAppWidgetIdIfAllowed(id, provider))
                BookWidgets.save(c, id, config)
                val g = BookWidgets.current(c, config, Highlights.get(c, Part.READER))
                if (i == 2) {
                    assertEquals(entry.text, g.note)
                    assertFalse(g.json().contains(entry.note))
                }
                for ((w, h) in listOf(320 to 138, 152 to 92, 350 to 216, 165 to 173)) {
                    val b =
                        Board.render(c, w.toFloat(), h.toFloat(), 570000) {
                            reading(this@ReadingWidgetTest.c, config, g)
                        }
                    val file = File(c.getExternalFilesDir(null), "reading-$i-$w.png")
                    file.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                if (i == 4) {
                    val bigCfg = android.content.res.Configuration(c.resources.configuration).apply { fontScale = 1.7f }
                    val bigCtx = c.createConfigurationContext(bigCfg)
                    for ((w, h) in listOf(320 to 138, 152 to 92)) {
                        val b =
                            Board.render(bigCtx, w.toFloat(), h.toFloat(), 570000) {
                                reading(bigCtx, config, g)
                            }
                        val file = File(c.getExternalFilesDir(null), "reading-detail-big-$w.png")
                        file.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    }
                }
            }
            assertEquals(v.id, BookWidgets.target(c, ids[0])!!.id)
            assertEquals(txt.id, BookWidgets.target(c, ids[1])!!.id)
            assertEquals(entry.point.section, BookWidgets.target(c, ids[2])!!.page)
            assertEquals(2, BookWidgets.face(c, ids[3]).kind)
            assertEquals(0, BookWidgets.face(c, ids[4]).kind)
            assertTrue(BookWidgets.face(c, ids[4]).detail)
            BookWidgets.save(c, ids[1], ReadingFace(2))
            assertEquals(v.id, BookWidgets.target(c, ids[0])!!.id)
            assertEquals(2, BookWidgets.face(c, ids[1]).kind)
            assertEquals(1, BookWidgets.face(c, ids[2]).kind)
            ShelfCards.redraw(c, Part.READER)
        } finally {
            Notebook.save(c, v, before)
            ids.forEach {
                BookWidgets.forget(c, it)
                host.deleteAppWidgetId(it)
            }
            host.deleteHost()
        }
        Unit
    }
}
