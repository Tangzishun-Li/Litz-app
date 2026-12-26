package site.litzs.pulse

import android.graphics.*
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.runBlocking
import org.json.*
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.videoId
import site.litzs.pulse.widget.*

/** Two out-of-order spine items, also used when the renderer tests run on their own. */
internal suspend fun seasonsFixture(c: android.content.Context): Volume {
    val epub = File(c.cacheDir, "seasons.epub")
    ZipOutputStream(epub.outputStream()).use { zip ->
        fun xml(name:String, text:String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray())
            zip.closeEntry()
        }
        xml(
            "META-INF/container.xml",
            "<container><rootfiles><rootfile full-path=\"OPS/book.opf\"/></rootfiles></container>",
        )
        xml(
            "OPS/book.opf",
            """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>山间四季</dc:title><dc:creator>林溪</dc:creator></metadata><manifest><item id="b" href="text/winter.xhtml"/><item id="a" href="text/spring.xhtml"/></manifest><spine><itemref idref="a"/><itemref idref="b"/></spine></package>""",
        )
        xml("OPS/text/winter.xhtml", "<html><body><h1>初雪</h1><p>山里安静了。</p></body></html>")
        xml("OPS/text/spring.xhtml", "<html><body><h1>初春</h1><p>屋檐下有一只燕子。</p></body></html>")
    }
    ReaderStore.importBook(c, Uri.fromFile(epub),epub.name,true)
    return requireNotNull(ReaderStore.current(c))
}

class MobileShelfTest {
    @Test fun phoneAndDesktopShareTimedMonitorReadings() {
        val fixture = InstrumentationRegistry.getInstrumentation().context.assets
            .open("monitor-sample.json").bufferedReader().use { JSONObject(it.readText()) }
        val phone = fixture.getJSONObject("phone")
        val fleet = Fleet.parse(phone.toString())
        val node = requireNotNull(fleet.nodes["seoul"])
        val desktop = fixture.getJSONObject("desktop").getJSONArray("nodes").getJSONObject(0)
        assertEquals(desktop.getLong("measuredAt"), node.seen)
        assertTrue(node.cpuKnown && node.rxKnown && node.txKnown)
        assertEquals(0.0, node.cpu, 0.0)
        assertEquals(1024.5, node.rx, 0.0)
        assertEquals(0.0, node.tx, 0.0)
        assertEquals(listOf(40f, 0f), node.history)
        assertEquals("6.00 / 16.00 GiB", node.resourceDetails().toMap()["内存占用"])
        assertEquals("64.0 / 256.0 GiB", node.resourceDetails().toMap()["磁盘占用"])
        assertEquals(listOf("2.0 GiB", "0.0 B", "8.0 GiB", "1.0 MiB"),
            node.trafficDetails(fleet.now).map { it.second })
        assertEquals("01-01 00:00:00", flowStart(requireNotNull(node.traffic?.since)))
        assertEquals("未记录", node.trafficDetails(fleet.now + 86400).toMap()["今日接收"])
        assertEquals(Freshness.Valid, fleet.sampleFreshness(node, 30))
        assertEquals(Freshness.Stale, fleet.sampleFreshness(node, 31))
        assertTrue(fleet.clockAt(61).expired)
        assertTrue(fleet.copy(localMissing = true).sourceMissing("seoul"))
        assertFalse(fleet.copy(hubMissing = true).sourceMissing("seoul"))
        val invalid = NodeSample.parse(JSONObject().put("seen", node.seen).put("load", 0.57)
            .put("memory", 101).put("rx", -1).put("traffic", JSONObject().put("txBytes", true)))
        assertFalse(invalid.cpuKnown || invalid.memoryKnown || invalid.rxKnown)
        assertEquals(Freshness.Missing, invalid.freshness(fleet.now))
        assertTrue(invalid.trafficDetails(fleet.now).all { it.second == "未记录" })
        assertEquals(Freshness.Offline, node.copy(online = false).freshness(fleet.now))
        val older = JSONObject(phone.toString()).put("now", fleet.now - 1)
        assertEquals(FleetSaveResult.Rejected, mergeFleet(phone.toString(), older).result)
        older.put("now", fleet.now + 1).getJSONObject("nodes").getJSONObject("seoul")
            .put("seen", node.seen - 1).put("cpu", 90)
        val merged = requireNotNull(mergeFleet(phone.toString(), older).json)
        assertEquals(node.seen, Fleet.parse(merged.toString()).nodes["seoul"]?.seen)
        val offline = JSONObject().put("now", fleet.now + 2)
            .put("nodes", JSONObject().put("seoul", JSONObject().put("status", "offline")))
        val latest = Fleet.parse(requireNotNull(mergeFleet(merged.toString(), offline).json).toString())
        assertEquals(Freshness.Offline, latest.sampleFreshness(latest.nodes["seoul"]))

        val quota = providerReading(AiProvider.CODEX, fixture.getJSONObject("quota"), fleet.now)
        val windows = quota.quotaCardWindows(fleet.now)
        assertEquals(listOf("5 小时额度", "每周额度（7 天）"), windows.map { quotaPeriod(it.label) })
        assertEquals(listOf(0.0, 75.5), windows.map { it.remaining })
        assertEquals("7d", quota.quotaCardWindows(fleet.now + 60).single().label)
        assertTrue(quota.quotaCardWindows(fleet.now + 7201).isEmpty())

        val raw = fixture.getJSONObject("nas")
        val nas = GatewayParser.parse(raw.toString())
        assertEquals(1L, nas.remainingSeconds)
        val snapshot = requireNotNull(nas.snapshot)
        assertTrue(snapshot.partial)
        assertEquals(105.5, requireNotNull(snapshot.containers.single().cpu), 0.0)
        assertEquals(1024uL, snapshot.containers.single().rx)
        assertTrue(GatewayParser.parse(raw.put("now", fleet.now - 1).toString()).olderThan(nas))
        raw.getJSONObject("snapshot").put("capturedAt", fleet.now + 1)
        assertEquals(0L, GatewayParser.parse(raw.toString()).remainingSeconds)
    }

    private val c = InstrumentationRegistry.getInstrumentation().targetContext
    private val safe
        get() =
            InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
                android.os.Build.HARDWARE in listOf("goldfish", "ranchu")

    private fun write(file: File, fn: ZipOutputStream.() -> Unit) {
        ZipOutputStream(FileOutputStream(file)).use { it.fn() }
    }

    private fun ZipOutputStream.entry(name: String, data: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(data)
        closeEntry()
    }

    @Test
    fun mediaImport() = runBlocking {
        if (!safe) return@runBlocking
        val root = c.cacheDir
        ReaderStore.books(c)
            .filter { it.title in listOf("山间四季", "夜航", "潮汐观测") }
            .forEach { ReaderStore.remove(c, it) }
        val file = File(root, "潮汐观测.txt")
        file.writeText(
            (1..8).joinToString("\n") { i ->
                "第" +
                    i +
                    "章 海边的清晨\n" +
                    "海浪沿着堤岸慢慢地靠近，阳光照亮远处的船帆。记录员翻到笔记的空白处，把今天的天气和潮汐写在纸上。\n".repeat(14)
            },
            charset("GB18030"),
        )
        ReaderStore.importBook(c, Uri.fromFile(file))
        val txt = ReaderStore.current(c)!!
        assertEquals(8, txt.pages.size)
        assertTrue(ReaderStore.content(c, txt, 1).contains("记录员"))
        ReaderStore.bookmark(c, txt, 3)
        ReaderStore.remember(c, txt, 3, 70)
        assertEquals(setOf(3), ReaderStore.current(c)!!.marks)
        assertEquals(70, ReaderStore.current(c)!!.offset)
        seasonsFixture(c)
        val first = ReaderStore.current(c)!!
        assertEquals("山间四季", first.title)
        assertEquals("初春", first.pages.first().title)
        assertTrue(ReaderStore.content(c, first, 1).contains("安静"))
        val comic = File(root, "夜航.cbz")
        write(comic) {
            for (i in listOf(10, 2, 1)) {
                val pic = Bitmap.createBitmap(500, 760, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(pic)
                canvas.drawColor(0xff19293e.toInt())
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                paint.color = 0xffe7eda2.toInt()
                canvas.drawCircle(320f - i * 6, 198f + i * 2, 88f, paint)
                paint.color = 0xff758fc6.toInt()
                canvas.drawRect(0f, 438f, 500f, 760f, paint)
                paint.color = Color.WHITE
                paint.textSize = 62f
                canvas.drawText("夜航", 44f, 570f, paint)
                paint.textSize = 28f
                canvas.drawText("第 " + i + " 页", 46f, 640f, paint)
                val buf = ByteArrayOutputStream()
                pic.compress(Bitmap.CompressFormat.PNG, 100, buf)
                entry("page" + i + ".png", buf.toByteArray())
                pic.recycle()
            }
        }
        val invalid = File(root, "invalid.cbz")
        write(invalid) { entry("../outside.sql", byteArrayOf(7)) }
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            assertTrue(runCatching { ReaderStore.importBook(c, Uri.fromFile(invalid)) }.isFailure)
        }
        ReaderStore.importBook(c, Uri.fromFile(comic))
        val v = ReaderStore.current(c)!!
        assertEquals("page2.png", v.pages[1].src)
        assertEquals("page10.png", v.pages.last().src)
        assertFalse(File(c.filesDir, "outside.sql").exists())
        assertNotNull(ReaderStore.image(c, v, v.pages.first().src, 500))
        ReaderStore.remember(c, txt, 3, 70)
    }

    @Test
    fun remoteFormat() {
        assertEquals("123", videoId("https://space.bilibili.com/123/video", true))
        assertNull(videoId("http://bad/123", true))
        assertNull(videoId("https://www.youtube.com/@abc", false))
        assertEquals(
            "UC_x5XG1OV2P6uZZ5FSM9Ttw",
            videoId("https://www.youtube.com/channel/UC_x5XG1OV2P6uZZ5FSM9Ttw", false),
        )
    }

    @Test
    fun dashboard() = runBlocking {
        if (!safe) return@runBlocking
        val repo = SettingsRepository(c)
        check(repo.registered())
        val p = repo.current().pairing!!
        val now = System.currentTimeMillis() / 1000
        val nodes = JSONObject()
        val fake = listOf("linux", "windows", "seoul", "n0123456789123456", "n5432109876543210")
        val links = JSONObject()
        for ((i, id) in fake.withIndex()) {
            val d =
                JSONObject()
                    .put("cpu", listOf(13, 27, 41, 17, 16)[i])
                    .put("cores", 2)
                    .put("memory", listOf(31, 93, 46, 37, 64)[i])
                    .put("memory_gb", 2.0)
                    .put("disk", 29 + 6 * i)
                    .put("disk_gb", 40.0)
                    .put("rx", 42 + i * 88)
                    .put("tx", 210 + i * 261)
                    .put("uptime", 839432)
                    .put("seen", now - 2)
                    .put(
                        "history",
                        JSONArray(
                            List(24) { j ->
                                JSONArray(
                                    listOf(
                                        now - 240 + 10 * j,
                                        7 + ((i * 36 + j * j * 5 + j * i * 12) % 34),
                                    )
                                )
                            }
                        ),
                    )
            nodes.put(id, d)
            if (id.startsWith("n"))
                links.put(
                    id,
                    JSONObject().put("name", if (i == 3) "家庭存储" else "测试机").put("pending", false),
                )
        }
        val desk =
            JSONObject()
                .put("id", "99999999")
                .put("server", "example.invalid")
                .put("key", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
                .put("online", false)
                .put("last_online", now - 2400)
                .put("checked", now)
        val stats =
            JSONObject()
                .put("id", "99999999")
                .put("cpu", 12)
                .put("total_bytes", 16000000)
                .put("used_bytes", 12345678)
                .put("measured_at", now - 5400)
        for (i in 0..16) {
            val t = now - (16 - i) * 25
            nodes.getJSONObject("seoul").put("seen", t).put("cpu", 12 + ((i * 3 + i * i) % 36))
            repo.saveFleet(
                p,
                JSONObject()
                    .put("now", t)
                    .put("nodes", nodes)
                    .put("linked", links)
                    .put("desktop", desk)
                    .put("pc_metrics", stats)
                    .toString(),
            )
        }
        val feeds =
            JSONObject(
                """{"categories":[{"id":2,"title":"科技与数码"},{"id":3,"title":"新闻与随笔"},{"id":4,"title":"视频更新"},{"id":5,"title":"中文译文"}],"feeds":[{"id":1,"title":"技术周刊","unread":32,"categoryId":2,"entries":136},{"id":2,"title":"少数派","unread":15,"categoryId":2,"entries":64},{"id":3,"title":"每日速读","unread":28,"categoryId":3,"entries":118},{"id":4,"title":"开发者频道","unread":7,"categoryId":4,"kind":"youtube","entries":35},{"id":5,"title":"哔哩哔哩 · 公开投稿","unread":4,"categoryId":4,"kind":"bili","entries":12},{"id":6,"title":"技术译文","unread":9,"categoryId":5,"entries":37}],"services":[{"id":"freshrss","status":"running"},{"id":"rssbox","status":"running"},{"id":"translate","status":"running"},{"id":"redis","status":"running"}],"pipeline":{"feeds":4,"ready":4,"fetched":4,"entries":95,"translated":91}}"""
            )
        for (i in 0..5) feeds
            .getJSONArray("feeds")
            .getJSONObject(i)
            .put("checked", java.time.Instant.ofEpochSecond(now - i * 470).toString())
        for (i in 0..3) feeds
            .getJSONArray("services")
            .getJSONObject(i)
            .put("started", java.time.Instant.ofEpochSecond(now - 20000).toString())
        feeds.getJSONObject("pipeline").put("fetchAt", now - 260).put("translateAt", now - 238)
        c.getSharedPreferences("highlights", 0)
            .edit()
            .putString("feed_state", feeds.toString())
            .commit()
        Highlights.rss(c, PulseService.parseFeeds(feeds))
        Highlights.music(
            c,
            JSONObject(
                    """{"items":[],"counts":{"done":42,"waiting":5,"working":1},"nas":{"name":"飞牛 NAS","id":"fake"}}"""
                )
                .put("at", now),
        )
        assertEquals(6, Device.visible(repo.current()).size)
        assertTrue(Trends.get(c).history("seoul", 3600, now).size >= 10)
        assertTrue(repo.current().fleet!!.linked.size == 2)
    }

    @Test
    fun syntheticStatusSamples() {
        val now = 1000L
        val old = NodeSample.parse(
            JSONObject("""{"seen":995,"cpu":0,"memory":40,"disk":29}""")
        )
        assertEquals(Freshness.Valid, old.freshness(now))
        assertEquals(0.0, old.cpu, 0.0)
        assertFalse(old.coresKnown)
        assertFalse(old.memoryGbKnown)
        assertFalse(old.diskGbKnown)
        assertFalse(old.uptimeKnown)
        val oldDetail = old.resourceDetails().toMap()
        assertEquals("未提供", oldDetail["处理器"])
        assertEquals("40.0% · 总量未提供", oldDetail["内存占用"])
        assertEquals("29.0% · 总量未提供", oldDetail["磁盘占用"])
        assertEquals("未提供", oldDetail["持续运行"])

        val knownZero = NodeSample.parse(
            JSONObject(
                """{"seen":995,"cpu":0,"memory":0,"cores":0,"memory_gb":0,"disk":0,"disk_gb":0,"uptime":0}"""
            )
        )
        assertTrue(knownZero.coresKnown && knownZero.memoryGbKnown && knownZero.diskGbKnown && knownZero.uptimeKnown)
        val zeroDetail = knownZero.resourceDetails().toMap()
        assertEquals("0 核", zeroDetail["处理器"])
        assertEquals("0.00 / 0.00 GiB", zeroDetail["内存占用"])
        assertEquals("0.0 / 0.0 GiB", zeroDetail["磁盘占用"])
        assertEquals("0 天 0 小时 0 分钟", zeroDetail["持续运行"])

        val legacy = Fleet.parse(
            """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":0,"memory":40},"linux":{"seen":964,"cpu":10,"memory":20}}}"""
        )
        assertEquals(Freshness.Valid, legacy.nodes["seoul"]!!.freshness(now))
        assertEquals(Freshness.Stale, legacy.nodes["linux"]!!.freshness(now))
        assertFalse(legacy.partial)

        val noTime = Fleet.parse(
            """{"nodes":{"seoul":{"cpu":0,"memory":0},"linux":{"online":false}}}"""
        )
        assertEquals(0L, noTime.now)
        assertEquals(Freshness.Missing, noTime.nodes["seoul"]!!.freshness(now))
        assertEquals(Freshness.Offline, noTime.nodes["linux"]!!.freshness(now))

        val partial = Fleet.parse(
            """{"now":1000,"hub_missing":true,"local_missing":true,"nodes":{"seoul":{"status":"missing"},"linux":{"seen":995,"online":true,"cpu":10,"memory":20},"windows":{"seen":990,"online":false}}}"""
        )
        assertTrue(partial.partial)
        assertEquals(Freshness.Missing, partial.nodes["seoul"]!!.freshness(now))
        assertEquals(Freshness.Valid, partial.nodes["linux"]!!.freshness(now))
        assertEquals(Freshness.Offline, partial.nodes["windows"]!!.freshness(now))

        fun localNode(seen: Long) = JSONObject()
            .put("seen", seen)
            .put("cpu", 10)
            .put("memory", 20)
            .put("cores", 4)
            .put("memory_gb", 8.0)
            .put("disk", 25)
            .put("disk_gb", 100.0)
            .put("uptime", 3600)

        val wall = System.currentTimeMillis() / 1000
        for (offset in listOf(-300L, 300L)) {
            val serverNow = wall + offset
            val local = localNode(serverNow - 5)
            val raw = runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { NodeRead(local.toString(), serverNow) },
                    fetchNodes = { throw java.io.IOException("synthetic /nodes unavailable") },
                )
            }
            val partialRaw = Fleet.parse(raw)
            assertTrue(partialRaw.partial)
            assertEquals(serverNow, partialRaw.now)
            assertNotEquals(wall, partialRaw.now)
            val sample = requireNotNull(partialRaw.nodes["seoul"])
            assertEquals(Freshness.Valid, partialRaw.sampleFreshness(sample, 0L))
            assertEquals(Freshness.Stale, partialRaw.sampleFreshness(sample, 31L))

            val previous = JSONObject()
                .put("now", serverNow - 10)
                .put(
                    "nodes",
                    JSONObject().put(
                        "linux",
                        JSONObject().put("seen", serverNow - 15).put("cpu", 12).put("memory", 22),
                    ),
                )
            val merged = mergeFleet(previous.toString(), JSONObject(raw))
            assertEquals(FleetSaveResult.Advanced, merged.result)
            val stored = Fleet.parse(requireNotNull(merged.json).toString())
            assertEquals(serverNow, stored.now)
            assertTrue(stored.hubMissing)
            assertNotNull(stored.nodes["seoul"])
            assertNotNull(stored.nodes["linux"])
            if (offset > 0L) {
                assertEquals(FleetSaveResult.Rejected, fleetSaveResult(wall, serverNow - 10))
            } else {
                val byPhone = Fleet(wall, mapOf("seoul" to sample))
                assertEquals(Freshness.Stale, byPhone.sampleFreshness(sample, 0L))
            }
        }

        val local = localNode(wall - 5)
        val unknownRaw = runBlocking {
            PulseService.nodesFrom(
                allowPartial = true,
                fetchLocal = { NodeRead(local.toString(), null) },
                fetchNodes = { throw java.io.IOException("synthetic /nodes unavailable") },
            )
        }
        val unknownPartial = Fleet.parse(unknownRaw)
        assertTrue(unknownPartial.partial)
        assertEquals(0L, unknownPartial.now)
        val unknownSample = requireNotNull(unknownPartial.nodes["seoul"])
        assertEquals(Freshness.Missing, unknownPartial.sampleFreshness(unknownSample, 0L))
        assertNotEquals(Freshness.Stale, unknownPartial.sampleFreshness(unknownSample, 0L))
        val previous = JSONObject()
            .put("now", wall)
            .put(
                "nodes",
                JSONObject().put(
                    "linux",
                    JSONObject().put("seen", wall - 5).put("cpu", 12).put("memory", 22),
                ),
            )
        val mergedUnknown = mergeFleet(previous.toString(), JSONObject(unknownRaw))
        assertEquals(FleetSaveResult.Accepted, mergedUnknown.result)
        val storedUnknown = Fleet.parse(requireNotNull(mergedUnknown.json).toString())
        assertEquals(0L, storedUnknown.now)
        assertNotNull(storedUnknown.nodes["seoul"])
        assertNotNull(storedUnknown.nodes["linux"])
        val older = JSONObject().put("now", wall - 30).put("nodes", JSONObject()).toString()
        assertEquals(
            FleetSaveResult.Rejected,
            mergeFleet(mergedUnknown.json.toString(), JSONObject(older)).result,
        )
        val newer = JSONObject().put("now", wall + 10).put("nodes", JSONObject()).toString()
        val mergedNewer = mergeFleet(mergedUnknown.json.toString(), JSONObject(newer))
        assertEquals(FleetSaveResult.Advanced, mergedNewer.result)
        assertEquals(wall + 10, Fleet.parse(requireNotNull(mergedNewer.json).toString()).now)

        val route = DesktopRoute("123456789", "example.org", "", false, 995, 900)
        assertEquals(RouteFreshness.Offline, route.freshness(now))
        assertEquals(RouteFreshness.Stale, route.copy(online = true, checked = 964).freshness(now))
        assertEquals(RouteFreshness.Missing, route.copy(online = null).freshness(now))

        val legacyCodex = providerReading(
            AiProvider.CODEX,
            JSONObject("""{"id":"codex-local","name":"Codex","windows":[{"label":"7d","remaining":0}]}"""),
            now,
        )
        assertNull(legacyCodex.measuredAt)
        assertEquals(0.0, legacyCodex.windows.single().remaining, 0.0)
        val unknown = legacyCodex.quotaReading(now, failed = false)
        assertEquals(Freshness.Missing, unknown.freshness)
        assertTrue(unknown.windows.isEmpty())
        assertTrue(unknown.reason().contains("缺少采样时间"))
    }

    @Test
    fun fleetMergeRespectsSourceOwnershipAndExplicitUnbind() {
        val n1 = "n" + "1".repeat(16)
        val n2 = "n" + "2".repeat(16)
        fun node(seen: Long, cpu: Int) =
            JSONObject()
                .put("seen", seen)
                .put("cpu", cpu)
                .put("memory", 20)
                .put("cores", 2)
                .put("memory_gb", 2.0)
                .put("disk", 30)
                .put("disk_gb", 40.0)
                .put("uptime", 100)
        fun link(name: String) =
            JSONObject().put("name", name).put("pending", false).put("expires", 0)
        fun localReading(seen: Long) = node(seen, 10)
        val desktop =
            JSONObject()
                .put("id", "99999999")
                .put("server", "example.invalid")
                .put(
                    "key",
                    android.util.Base64.encodeToString(ByteArray(32), android.util.Base64.NO_WRAP),
                )
                .put("online", true)
                .put("checked", 999)
                .put("last_online", 990)
        val pcMetrics =
            JSONObject()
                .put("id", "99999999")
                .put("cpu", 12)
                .put("total_bytes", 16_000_000)
                .put("used_bytes", 12_345_678)
                .put("measured_at", 998)
        val previous =
            JSONObject()
                .put("now", 1000)
                .put(
                    "nodes",
                    JSONObject()
                        .put("pc", node(995, 11))
                        .put("linux", node(996, 12))
                        .put("windows", node(997, 13))
                        .put("seoul", node(998, 14))
                        .put(n1, node(994, 15))
                        .put(n2, node(993, 16)),
                )
                .put("linked", JSONObject().put(n1, link("旧机A")).put(n2, link("旧机B")))
                .put("desktop", desktop)
                .put("pc_metrics", pcMetrics)

        // hub_missing: keep main-owned classic samples/desktop old state, but
        // an explicit empty linked map from a successful local /node unbinds.
        val localEmpty = localReading(1005).put("linked", JSONObject())
        val partialEmpty =
            runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { NodeRead(localEmpty.toString(), 1005) },
                    fetchNodes = { throw java.io.IOException("synthetic /nodes unavailable") },
                )
            }
        val mergedEmpty = mergeFleet(previous.toString(), JSONObject(partialEmpty))
        assertEquals(FleetSaveResult.Advanced, mergedEmpty.result)
        val storedEmpty = Fleet.parse(requireNotNull(mergedEmpty.json).toString())
        assertTrue(storedEmpty.hubMissing)
        assertEquals(1005L, storedEmpty.now)
        assertEquals(995L, storedEmpty.nodes["pc"]!!.seen)
        assertEquals(996L, storedEmpty.nodes["linux"]!!.seen)
        assertEquals(997L, storedEmpty.nodes["windows"]!!.seen)
        assertEquals(1005L, storedEmpty.nodes["seoul"]!!.seen)
        assertTrue(storedEmpty.linked.isEmpty())
        assertNull(storedEmpty.nodes[n1])
        assertNull(storedEmpty.nodes[n2])
        assertFalse(requireNotNull(mergedEmpty.json).getJSONObject("nodes").has(n1))
        assertFalse(requireNotNull(mergedEmpty.json).getJSONObject("nodes").has(n2))
        assertNotNull(storedEmpty.desktop)
        assertNotNull(storedEmpty.pcMetrics)

        // hub_missing with a missing linked field (or local source unavailable)
        // is unknown, not an unbind: previous linked mapping and samples remain.
        val localPlain = localReading(1015)
        val partialPlain =
            runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { NodeRead(localPlain.toString(), 1015) },
                    fetchNodes = { throw java.io.IOException("synthetic /nodes unavailable") },
                )
            }
        val mergedPlain = mergeFleet(previous.toString(), JSONObject(partialPlain))
        val storedPlain = Fleet.parse(requireNotNull(mergedPlain.json).toString())
        assertTrue(storedPlain.hubMissing)
        assertEquals(setOf(n1, n2), storedPlain.linked.keys)
        assertEquals(994L, storedPlain.nodes[n1]!!.seen)
        assertEquals(993L, storedPlain.nodes[n2]!!.seen)
        assertEquals(995L, storedPlain.nodes["pc"]!!.seen)

        val localSubset = localReading(1018).put("linked", JSONObject().put(n2, link("旧机B")))
        val partialSubset =
            runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { NodeRead(localSubset.toString(), 1018) },
                    fetchNodes = { throw java.io.IOException("synthetic /nodes unavailable") },
                )
            }
        val storedSubset =
            Fleet.parse(
                requireNotNull(mergeFleet(previous.toString(), JSONObject(partialSubset)).json)
                    .toString()
            )
        assertEquals(setOf(n2), storedSubset.linked.keys)
        assertNull(storedSubset.nodes[n1])
        assertEquals(993L, storedSubset.nodes[n2]!!.seen)
        assertEquals(995L, storedSubset.nodes["pc"]!!.seen)

        // local_missing: main /nodes updates its own nodes and omissions drop
        // old main nodes, while Seoul-owned seoul/linked keep their old state
        // even if /nodes carries an explicit empty linked map.
        val hubOnly =
            JSONObject()
                .put("now", 1020)
                .put(
                    "nodes",
                    JSONObject()
                        .put("pc", node(1020, 31))
                        .put("linux", node(1020, 32))
                        .put(n1, node(1020, 33)),
                )
                .put("linked", JSONObject().put(n1, link("旧机A")))
        val partialLocalMissing =
            runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { throw java.io.IOException("synthetic /node unavailable") },
                    fetchNodes = { hubOnly.toString() },
                )
            }
        val localMissingJson = JSONObject(partialLocalMissing)
        assertTrue(localMissingJson.optBoolean("local_missing"))
        assertFalse(localMissingJson.has("linked"))
        assertFalse(localMissingJson.getJSONObject("nodes").has(n1))
        val storedLocalMissing =
            Fleet.parse(
                requireNotNull(mergeFleet(previous.toString(), localMissingJson).json).toString()
            )
        assertTrue(storedLocalMissing.localMissing)
        assertEquals(1020L, storedLocalMissing.nodes["pc"]!!.seen)
        assertEquals(1020L, storedLocalMissing.nodes["linux"]!!.seen)
        assertNull(storedLocalMissing.nodes["windows"])
        assertEquals(998L, storedLocalMissing.nodes["seoul"]!!.seen)
        assertEquals(setOf(n1, n2), storedLocalMissing.linked.keys)
        assertEquals(994L, storedLocalMissing.nodes[n1]!!.seen)
        assertEquals(993L, storedLocalMissing.nodes[n2]!!.seen)
        val directLocalMissing =
            hubOnly.put("local_missing", true)
        assertEquals(
            setOf(n1, n2),
            Fleet.parse(
                    requireNotNull(
                        mergeFleet(previous.toString(), directLocalMissing).json
                    ).toString()
                )
                .linked.keys,
        )

        // Complete successful response: omitted main nodes are not revived and
        // an explicit local empty linked map clears old linked metadata/nodes.
        val hubComplete =
            JSONObject()
                .put("now", 1030)
                .put(
                    "nodes",
                    JSONObject()
                        .put("pc", node(1030, 41))
                        .put("linux", node(1030, 42))
                        .put(n1, node(1029, 43)),
                )
                .put("linked", JSONObject().put(n1, link("旧机A")))
        val localEmptyComplete = localReading(1030).put("linked", JSONObject())
        val rawComplete =
            runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { NodeRead(localEmptyComplete.toString(), 1030) },
                    fetchNodes = { hubComplete.toString() },
                )
            }
        val mergedComplete = mergeFleet(previous.toString(), JSONObject(rawComplete))
        val storedComplete = Fleet.parse(requireNotNull(mergedComplete.json).toString())
        assertFalse(storedComplete.partial)
        assertEquals(1030L, storedComplete.nodes["pc"]!!.seen)
        assertNull(storedComplete.nodes["windows"])
        assertEquals(1030L, storedComplete.nodes["seoul"]!!.seen)
        assertTrue(storedComplete.linked.isEmpty())
        assertNull(storedComplete.nodes[n1])
        assertNull(storedComplete.nodes[n2])
        assertFalse(requireNotNull(mergedComplete.json).getJSONObject("nodes").has(n1))

        // Same node present on both sides keeps the newer cached sample rather
        // than letting an older response write backwards.
        val newerPrevious =
            JSONObject()
                .put("now", 1040)
                .put(
                    "nodes",
                    JSONObject()
                        .put("pc", node(1050, 51))
                        .put("windows", node(1050, 52))
                        .put("seoul", node(1050, 53))
                        .put(n1, node(1050, 54)),
                )
                .put("linked", JSONObject().put(n1, link("旧机A")))
        val localOlder =
            localReading(1040)
                .put(
                    "linked",
                    JSONObject().put(n1, link("旧机A").put("sample", node(1040, 61))),
                )
        val hubOlder =
            JSONObject()
                .put("now", 1060)
                .put("nodes", JSONObject().put("pc", node(1040, 61)).put("linux", node(1040, 62)))
        val rawOlder =
            runBlocking {
                PulseService.nodesFrom(
                    allowPartial = true,
                    fetchLocal = { NodeRead(localOlder.toString(), 1060) },
                    fetchNodes = { hubOlder.toString() },
                )
            }
        val mergedOlder = mergeFleet(newerPrevious.toString(), JSONObject(rawOlder))
        val storedOlder = Fleet.parse(requireNotNull(mergedOlder.json).toString())
        assertEquals(1050L, storedOlder.nodes["pc"]!!.seen)
        assertEquals(1050L, storedOlder.nodes["seoul"]!!.seen)
        assertEquals(1050L, storedOlder.nodes[n1]!!.seen)
        assertEquals(setOf(n1), storedOlder.linked.keys)
        assertNull(storedOlder.nodes["windows"])
        assertEquals(1040L, storedOlder.nodes["linux"]!!.seen)

        val persisted =
            JSONObject()
                .put("now", 1000)
                .put("_server_now", 1000)
                .put("nodes", JSONObject().put("linux", node(999, 17)))
        val late = mergeFleet(persisted.toString(), JSONObject().put("now", 999).put("nodes", JSONObject()))
        assertEquals(FleetSaveResult.Rejected, late.result)
        assertNull(late.json)
        assertEquals(
            FleetSaveResult.Advanced,
            mergeFleet(
                persisted.toString(),
                JSONObject().put("now", 1001).put("nodes", JSONObject()),
            ).result,
        )
    }
}
