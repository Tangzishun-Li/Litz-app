package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import android.content.res.Configuration
import android.graphics.Bitmap
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.feedMatches
import site.litzs.pulse.widget.*

class FeedAndWidgetTest {
    @Test fun optionalFreshRssActions() {
        val obj = org.json.JSONObject().put("feeds",org.json.JSONArray())
        assertTrue(site.litzs.pulse.data.PulseService.parseFeeds(obj).supports("pause"))
        val limited=site.litzs.pulse.data.PulseService.parseFeeds(
            obj.put("capabilities",org.json.JSONArray().put("youtube").put("move"))
        )
        assertFalse(limited.supports("refresh"))
        assertTrue(limited.supports("youtube"))
        assertFalse(limited.supports("pause"))
        assertFalse(PulseService.parseFeeds(obj.put("capabilities", org.json.JSONArray().put("preview")))
            .supports("preview"))
        assertTrue(PulseService.parseFeeds(obj.put("account", "b".repeat(64))).supports("preview"))
    }

    @Test fun rssPreviewParsingKeepsOnlyTheArticleProjection() {
        val page = parsePreview(JSONObject("""{"account":"fixture","feed":12,"next":"003","items":[
            {"id":"tag:opaque/001","feed":12,"title":"微光","unread":true,"starred":false,
            "summary":"文字","published":120,"thumbnail":"hidden","link":"hidden","content":"hidden"}
        ]}"""))
        val entry = page.batch.items.single()
        assertEquals("tag:opaque/001", entry.id)
        assertEquals("003", page.batch.next)
        assertNull(entry.content)
        assertNull(entry.thumbnail)
        assertTrue(entry.link.isEmpty())
    }

    @Test fun feedDiagnosticsOnlyAcceptRecognizedReasonCodes() {
        val state = PulseService.parseFeeds(JSONObject("""{"feeds":[
            {"id":1,"title":"合成源","errors":1,"reason":"timeout","newest":1760000123},
            {"id":2,"title":"另一个源","errors":1,"reason":"sensitive detail","newest":-2}
        ],"result":{"error":true,"reason":"403"}}"""))
        assertEquals("timeout", state.feeds.first { it.id == 1L }.failureCode)
        assertEquals(1760000123L, state.feeds.first { it.id == 1L }.newest)
        assertNull(state.feeds.first { it.id == 2L }.newest)
        assertEquals("", state.feeds.first { it.id == 2L }.failureCode)
        assertEquals("403", state.report?.failureCode)
        assertTrue(site.litzs.pulse.ui.reportText(checkNotNull(state.report)).contains("拒绝访问"))
    }

    @Test
    fun youtubeHandleAndHealthFailure() {
        val channel = "UC" + "b".repeat(22)
        val xml = "/feeds/videos.xml?channel_id=" + channel
        assertEquals(channel, site.litzs.pulse.ui.videoId("https://www.youtube.com" + xml, false))
        assertNull(site.litzs.pulse.ui.videoId("https://youtube.com.example.org" + xml, false))
        assertEquals("87", site.litzs.pulse.ui.videoId("https://m.bilibili.com/space/87?test=1", true))
        assertNull(site.litzs.pulse.ui.videoId("https://example.org/space/87", true))
        assertEquals(
            "Channel-01",
            site.litzs.pulse.ui.youtubeHandle("https://m.youtube.com/@Channel-01/videos?si=test"),
        )
        assertEquals(
            "音乐",
            site.litzs.pulse.ui.youtubeHandle("https://www.youtube.com/@%E9%9F%B3%E4%B9%90"),
        )
        assertNull(site.litzs.pulse.ui.youtubeHandle("https://example.com/@example"))
        assertNull(site.litzs.pulse.ui.youtubeHandle("@example%2Fbad"))
        val data =
            PulseService.parseFeeds(
                JSONObject(
                    """{"feedUnavailable":true,"feeds":[],"services":[{"id":"freshrss","status":"exited"}]}"""
                )
            )
        assertTrue(data.feedUnavailable)
        assertFalse(data.layers.single().running)
    }

    @Test
    fun parsesCategoriesAndReport() {
        val d =
            PulseService.parseFeeds(
                JSONObject(
                    """{"categories":[{"id":3,"title":"Tech"},{"id":4,"title":"Uncategorized"}],"feeds":[{"id":21,"categoryId":3,"title":"A","entries":10,"unread":2},{"id":32,"categoryId":4,"title":"B","errors":1}],"result":{"updated":2,"added":3,"target":"category/3","at":123}}"""
                )
            )
        assertEquals("未分类", d.categories.last().title)
        assertEquals(3L, d.feeds.last().categoryId)
        assertEquals(2, d.feeds.last().unread)
        assertEquals(3, d.report?.added)
        assertTrue(feedMatches(d.feeds.last(), "Tech", "tec", "有未读"))
        assertTrue(feedMatches(d.feeds.first(), "未分类", "B", "异常"))
        assertFalse(feedMatches(d.feeds.first().copy(disabled = true), "未分类", "", "异常"))
    }

    @Test
    fun supportsLegacyAndOrphans() {
        val d =
            PulseService.parseFeeds(
                JSONObject("""{"feeds":[{"id":91,"title":"A","categoryId":42}],"busy":true}""")
            )
        assertTrue(d.busy)
        assertEquals(d.categories.single().id, d.feeds.single().categoryId)
        assertNull(d.feeds.single().unread)
    }

    @Test
    fun largePlateUsesDisplayDensityWithinSharedBudget() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dm = context.resources.displayMetrics
        val budget = widgetPixels(context, 2)
        assertTrue(2L * budget <= dm.widthPixels.toLong() * dm.heightPixels)
        val row = DeviceReading(Device.PC, 3.0, 45.0, 100L, emptyList())
        for (face in Face.entries) {
            val b = WidgetPlate.render(context, face, listOf(row), 350f, 190f, budget = budget)
            val expected = minOf(dm.density, kotlin.math.sqrt(budget / (350f * 190f)))
            assertEquals(350 * expected, b.width.toFloat(), 1f)
            b.recycle()
        }
    }

    @Test
    fun deviceCardsShowUnknownMetricsAsUnavailableAcrossAllFaces() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val device = Device("LINUX", "Linux 主机", "Linux", "linux")
        val missing = NodeSample.parse(
            JSONObject("""{"seen":995,"cores":2,"memory":40,"memory_gb":8}"""),
        )
        val zeros = NodeSample.parse(
            JSONObject("""{"seen":995,"cores":2,"cpu":0,"memory":40,"memory_gb":8,"disk":0}"""),
        )
        val missingRows = widgetReadings(
            SettingsState(fleet = Fleet(1_000L, mapOf("linux" to missing))),
            listOf(device),
        )
        val zeroRows = widgetReadings(
            SettingsState(fleet = Fleet(1_000L, mapOf("linux" to zeros))),
            listOf(device),
        )
        assertNull(missingRows.single().cpu)
        assertNull(missingRows.single().disk)
        assertEquals(0.0, zeroRows.single().cpu!!, 0.0)
        assertEquals(0.0, zeroRows.single().disk!!, 0.0)
        val missingDescription = deviceDescription(missingRows)
        assertTrue(missingDescription.contains("CPU —"))
        assertTrue(missingDescription.contains("磁盘 —"))
        assertFalse(missingDescription.contains("CPU 0%"))
        val zeroDescription = deviceDescription(zeroRows)
        assertTrue(zeroDescription.contains("CPU 0%"))
        assertTrue(zeroDescription.contains("磁盘 0%"))

        fun signature(b: Bitmap): Long {
            var hash = 1125899906842597L
            val stepX = (b.width / 17).coerceAtLeast(1)
            val stepY = (b.height / 11).coerceAtLeast(1)
            var y = 0
            while (y < b.height) {
                var x = 0
                while (x < b.width) {
                    hash = 31 * hash + b.getPixel(x, y)
                    x += stepX
                }
                y += stepY
            }
            return hash
        }
        val layouts = listOf(
            Triple(250f, 110f, true),
            Triple(360f, 150f, true),
            Triple(320f, 140f, false),
        )
        for (scale in listOf(1f, 1.7f)) {
            val cfg = Configuration(base.resources.configuration).apply { fontScale = scale }
            val context = base.createConfigurationContext(cfg)
            for ((width, height, actionHeader) in layouts) {
                for (face in Face.entries) {
                    val unknown = WidgetPlate.render(
                        context, face, missingRows, width, height, now = 1_000L,
                        style = PlateStyle(showArt = false), budget = 4_000_000,
                        actionHeader = actionHeader,
                    )
                    val zero = WidgetPlate.render(
                        context, face, zeroRows, width, height, now = 1_000L,
                        style = PlateStyle(showArt = false), budget = 4_000_000,
                        actionHeader = actionHeader,
                    )
                    assertTrue("unknown face=$face ${width}x$height@$scale", unknown.width > 0)
                    assertNotEquals(
                        "omitted CPU/disk must not render like real 0% face=$face ${width}x$height@$scale",
                        signature(unknown),
                        signature(zero),
                    )
                    unknown.recycle()
                    zero.recycle()
                }
            }
        }
    }
}
