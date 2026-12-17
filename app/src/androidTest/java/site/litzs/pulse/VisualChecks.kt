package site.litzs.pulse

import android.graphics.*
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*

class VisualChecks {
    @Test fun ownedCardsBindAndConfigureIndependently(): Unit = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("bookWidgets") == "1")
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val data = seedOwnedTraffic(c)
        val host = android.appwidget.AppWidgetHost(c, 4097)
        val manager = android.appwidget.AppWidgetManager.getInstance(c)
        val component = android.content.ComponentName(c, OwnedTrafficCard::class.java)
        val ids = mutableListOf<Int>()
        val subscriptions = ShelfCards.ids(c, Part.TRAFFIC).toList()
        try {
            repeat(2) {
                val id = host.allocateAppWidgetId()
                ids.add(id)
                assertTrue(manager.bindAppWidgetIdIfAllowed(id, component))
                assertFalse(ShelfCards.hasTrafficCard(c, id))
            }
            val selected = listOf("grove", "coast")
            assertTrue(OwnedCards.configure(c, ids[0], data.owner, selected))
            assertTrue(OwnedCards.configure(c, ids[1], data.owner, emptyList()))
            assertFalse(OwnedCards.configure(c, ids[0], "different", emptyList()))
            assertFalse(OwnedCards.configure(c, ids[0], data.owner, listOf("unknown")))
            assertFalse(OwnedCards.configure(c, ids[0], data.owner, selected + "coast"))
            assertEquals(selected, OwnedCards.selection(c, ids[0], data.owner))
            assertEquals(emptyList<String>(), OwnedCards.selection(c, ids[1], data.owner))
            assertNull(OwnedCards.selection(c, ids[0], "different"))
            assertEquals(subscriptions, ShelfCards.ids(c, Part.TRAFFIC).toList())
            assertEquals(site.litzs.pulse.ui.Destination.TRAFFIC.action, OwnedCards.open(c, true).action)
            assertEquals(site.litzs.pulse.ui.Destination.SETTINGS.action, OwnedCards.open(c, false).action)
            val now = System.currentTimeMillis() / 1000
            val hidden = OwnedCards.face(data, selected, now, enabled = false)
            assertTrue(hidden.rows.isEmpty())
            assertFalse(hidden.description.contains("海岸一号"))
            assertTrue(OwnedCards.face(data, null, now).rows.isEmpty())
            assertEquals("grove", OwnedCards.face(data, selected, now).rows.first()?.id)
            OwnedCards.redraw(c)
            Part.TRAFFIC.change(c, false)
            assertTrue(OwnedTraffic.state.value.nodes.isEmpty())
            assertTrue(OwnedTraffic.installed(c))
            Part.TRAFFIC.change(c, true)
            assertEquals(data.nodes, OwnedTraffic.load(c).nodes)
            OwnedCards.forget(c, intArrayOf(ids[0]))
            assertNull(OwnedCards.selection(c, ids[0], data.owner))
            assertEquals(emptyList<String>(), OwnedCards.selection(c, ids[1], data.owner))
        } finally {
            if (!Part.TRAFFIC.enabled(c)) Part.TRAFFIC.change(c, true)
            OwnedCards.forget(c, ids.toIntArray())
            ids.forEach { host.deleteAppWidgetId(it) }
            host.deleteHost()
            OwnedTraffic.stop(c, forget = true)
        }
    }

    @Test
    fun previewCards() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("sandbox") != "1") return@runBlocking
        check(android.os.Build.HARDWARE in listOf("ranchu", "goldfish"))
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(c.getExternalFilesDir(null), "samples").apply { mkdirs() }
        fun export(b: Bitmap, name: String) {
            File(file, name + ".png").outputStream().use {
                b.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val settings = SettingsRepository(c).current()
        val rows = widgetReadings(settings, Device.visible(settings).sortedBy { it.node == "pc" })
        val w = 324f
        val h = 151f
        assertEquals(6, rows.size)
        listOf(1, 3, 4, 6).forEach { count ->
            val sheet = Bitmap.createBitmap(1380, 1020, Bitmap.Config.ARGB_8888)
            val cv = Canvas(sheet)
            cv.drawColor(0xff8e9cb2.toInt())
            for ((i, face) in Face.entries.withIndex()) {
                val b = WidgetPlate.render(c, face, rows.take(count), w, h)
                val x = 22 + (i % 2) * 676
                val y = 17 + (i / 2) * 334
                cv.drawBitmap(
                    b,
                    null,
                    Rect(x, y, x + 648, y + 302),
                    Paint(Paint.FILTER_BITMAP_FLAG),
                )
                if (count == 3 && face == Face.GRAPH) export(b, "widget_devices_preview")
                b.recycle()
                for (pair in listOf(156f to 86f, 240f to 120f, 365f to 220f, 175f to 255f)) {
                    val small =
                        WidgetPlate.render(
                            c,
                            face,
                            rows.take(count),
                            pair.first,
                            pair.second,
                            style = PlateStyle(showTitle = false),
                        )
                    assertTrue(small.width > 0)
                    small.recycle()
                }
            }
            export(sheet, "sheet" + count)
            sheet.recycle()
        }
        val sampleTime = System.currentTimeMillis() / 1000
        val aiRows =
            listOf(
                Subscription(
                    "codex",
                    "Codex",
                    "",
                    windows =
                        listOf(
                            QuotaWindow("5h", 88.0, sampleTime + 5500),
                            QuotaWindow("7d", 60.0, sampleTime + 260000),
                        ),
                    measuredAt = sampleTime,
                ),
                Subscription(
                    "glm",
                    "GLM",
                    "",
                    windows = listOf(QuotaWindow("5h", 57.0, sampleTime + 11200)),
                    measuredAt = sampleTime,
                ),
                Subscription(
                    "deepseek",
                    "DeepSeek",
                    "",
                    balance = "78.8",
                    currency = "CNY",
                    measuredAt = sampleTime,
                ),
                Subscription(
                    "mimo",
                    "MiMo",
                    "",
                    windows = listOf(QuotaWindow("7d", 12.0, sampleTime + 110000)),
                    measuredAt = sampleTime,
                ),
            )
        export(Board.render(c, w, h, 620000) { quota(aiRows, true) }, "widget_ai_preview")
        export(Board.render(c, w, h, 620000) { quota(aiRows.take(1), true) }, "ai_dual")
        export(
            Board.render(c, w, h, 620000) { quota(settings.visibleSubscriptions, true) },
            "ai_solo",
        )
        export(Board.render(c, 290f, 270f, 620000) { quota(aiRows, true) }, "ai_big")
        val traffic=Highlights.get(c,Part.TRAFFIC)
        if(traffic.traffic.isNotEmpty()) {
            export(Board.render(c,w,h,620000){ shelf(Part.TRAFFIC,traffic.copy(d=1)) },"widget_traffic_group_preview")
            for(width in listOf(154f,258f,320f,411f)) for(height in listOf(88f,132f,192f,270f)) {
                val b=Board.render(c,width,height,620000){shelf(Part.TRAFFIC,traffic.copy(d=1,traffic=traffic.traffic+traffic.traffic))}
                check(b.width>0 && b.height>0)
                b.recycle()
            }
        }
        ShelfCards.parts.forEach { part ->
            val g = Highlights.get(c, part)
            export(
                Board.render(c, w, h, 620000) { shelf(part, g) },
                "widget_" +
                    (if (part == Part.READER) "reading" else part.name.lowercase()) +
                    "_preview",
            )
        }
    }
}
