package site.litzs.pulse

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.*
import site.litzs.pulse.rss.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme
import site.litzs.pulse.widget.*

/** Capture commands at the UI boundary. Nothing is sent to an actual feed account. */
class RssWorkflowTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    // Reading an article resumes from SQLite on IO. Schedule recomposition on
    // the test clock instead of running it inline on the database worker.
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val actions = mutableListOf<FeedAction>()
    private val tab = mutableIntStateOf(0)
    private val libraries = mutableSetOf<String>()

    private class FixtureReader : ReaderRemote {
        override val account = readerScope("fixture", "synthetic", java.util.UUID.randomUUID().toString())
        override var writable = true
        var live = true
        override fun current() = live
        val now = System.currentTimeMillis() / 1000
        val story = RssEntry("001", 81L, "初冬，跟着潮水去看白鹭", "", now - 300,
            "晨雾里，白鹭飞过水面。沿着木栈道走到尽头，芦苇荡后藏着一座旧码头。", true, false,
            "<p>清晨的第一声鸟鸣，从芦苇荡深处传来。潮水退去，滩涂上留下细细的水纹。</p>" +
            "<h2>沿河走一公里</h2><p>白鹭站在浅水里，像水面折起的一角白纸。等到风停，才能看清它的倒影。</p>" +
            "<blockquote>旧码头的木椅，是今天最好的观察点。</blockquote><p>太阳出来时，桥下的早市刚刚开张。</p>")
        val rows = listOf(story, story.copy(id = "002", title = "湿地画册里的四次日出", feed = 82L,
            summary = "从薄雾到晴空，四个清晨的光与影。", published = now - 3600, starred = true),
            story.copy(id = "003", title = "城市散步，穿过旧书店的后巷", unread = false,
                summary = "小小的书店旁，新开了一条连到河边的步道。", published = now - 86400))
        var page: suspend (RssQuery) -> RssBatch = { RssBatch(rows, null) }
        val writes = java.util.concurrent.CopyOnWriteArrayList<FlagBatch>()
        var writer: suspend (FlagBatch) -> Set<String> = { it.ids }
        override suspend fun directory() = RssSnapshot(listOf(FeedCategory(9,"自然笔记"), FeedCategory(17,"影像")),
            listOf(Feed(81,"河岸观察","",0,false,9), Feed(82,"山海摄影","",0,false,17)), now)
        override suspend fun fetch(query: RssQuery, directory: RssSnapshot) = page(query)
        override suspend fun submit(batch: FlagBatch): Set<String> {
            writes.add(batch)
            return writer(batch)
        }
    }

    private class ControlledReader(
        override val account: String,
        private val feeds: List<Feed>,
        override val localOnly: Boolean = false,
        private val categories: List<FeedCategory> = listOf(FeedCategory(9, "自然笔记")),
    ) : ReaderRemote {
        override var writable: Boolean = true
        override fun current(): Boolean = true
        var directoryAt: Long = System.currentTimeMillis() / 1000
        var mode: String = "ok"
        var failFeed: Long? = null
        var failSecondPage: Boolean = false
        var multiPage: Boolean = false
        var secondPageStarted: CompletableDeferred<Unit>? = null
        var secondPageRelease: CompletableDeferred<Unit>? = null
        var holdFeed: Long? = null
        var holdStarted: CompletableDeferred<Unit>? = null
        var holdRelease: CompletableDeferred<Unit>? = null
        var items: List<RssEntry> = emptyList()
        var gateStarted: CompletableDeferred<Unit>? = null
        var gateRelease: CompletableDeferred<Unit>? = null
        var gateReturned: CompletableDeferred<Unit>? = null
        var gateNonCancellable: Boolean = false
        var failStarted: CompletableDeferred<Unit>? = null
        var failRelease: CompletableDeferred<Unit>? = null
        val fetches = CopyOnWriteArrayList<RssQuery>()

        override suspend fun directory(): RssSnapshot =
            RssSnapshot(categories, feeds, directoryAt)

        override suspend fun fetch(query: RssQuery, directory: RssSnapshot): RssBatch {
            fetches.add(query)
            when (mode) {
                "fail" -> throw java.io.IOException("synthetic refresh failure")
                "gate" -> {
                    gateStarted?.complete(Unit)
                    val release = gateRelease ?: CompletableDeferred()
                    if (gateNonCancellable) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            release.await()
                        }
                    } else {
                        release.await()
                    }
                    gateReturned?.complete(Unit)
                }
            }
            if (localOnly && failFeed != null && query.feed == failFeed) {
                failStarted?.complete(Unit)
                failRelease?.await()
                throw java.io.IOException("synthetic partial source failure")
            }
            if (holdFeed != null && query.feed == holdFeed) {
                holdStarted?.complete(Unit)
                holdRelease?.await()
            }
            val page = items.filter { query.feed == null || it.feed == query.feed }.take(query.limit)
            if (failSecondPage) {
                if (query.cursor != null) throw java.io.IOException("synthetic second page failure")
                return RssBatch(page, "123")
            }
            if (multiPage) {
                if (query.cursor == null) return RssBatch(page, "123")
                secondPageStarted?.complete(Unit)
                secondPageRelease?.await()
                return RssBatch(page, null)
            }
            return RssBatch(page, null)
        }

        override suspend fun submit(batch: FlagBatch): Set<String> = batch.ids
    }

    private data class CancelRefreshCase(
        val label: String,
        val seeded: Boolean,
        val multiSource: Boolean,
        val parallel: Boolean = false,
    )

    private data class NoSourceCase(
        val label: String,
        val seeded: Boolean,
        val localOnly: Boolean,
        val feedCount: Int,
        val mode: String,
    )

    private val briefHtml = """
        <html><head><title>合成 GitHub 日报</title></head><body>
        <h2>🔥 最近在升温</h2>
        <p><strong>01 <a href="https://github.com/example/brief-widgets">example/brief-widgets</a> · 合成自托管面板</strong><br>
        <img src="https://images.invalid/brief.png"><em>合成插图</em><br>本机缓存的合成描述，涉及 Kotlin 与绘画面板。</p>
        <h2>🔭 值得早发现</h2>
        <p><strong>02 example/brief-reader - 合成阅读器</strong><br>
        <img src="https://images.invalid/reader.png"><em>合成阅读器插图</em><br>第二段合成说明。</p>
        <h2>🇨🇳 中国大陆实用项目</h2>
        <p><strong>03. example/brief-cloud - 合成云端工具</strong><br>第三段合成说明。</p>
        </body></html>
    """.trimIndent()
    private val ordinaryHtml = """<html><body><h1>普通通知</h1><p>普通正文段落，不应进入日报推荐。</p></body></html>"""

    private class BriefFixture(
        private val rows: List<RssEntry>,
        private val feedTitle: String = "GitHub 项目雷达",
    ) : ReaderRemote {
        val writes = CopyOnWriteArrayList<FlagBatch>()
        override val account = readerScope("fixture", "brief", java.util.UUID.randomUUID().toString())
        override var writable = true
        override fun current() = true
        override suspend fun directory() = RssSnapshot(
            listOf(FeedCategory(0, "日报")),
            listOf(Feed(91L, feedTitle, "", 0, false, 0)),
            System.currentTimeMillis() / 1000,
        )
        override suspend fun fetch(query: RssQuery, directory: RssSnapshot) = RssBatch(
            rows.filter { (query.feed == null || it.feed == query.feed) && (!query.unreadOnly || it.unread) }
                .take(query.limit),
            null,
        )
        override suspend fun submit(batch: FlagBatch): Set<String> {
            writes.add(batch)
            return batch.ids
        }
    }

    private fun briefFixture(feedTitle: String = "GitHub 项目雷达"): BriefFixture =
        BriefFixture(
            listOf(
                RssEntry("brief-ordinary", 91L, "合成普通通知", "https://example.invalid/notice",
                    1_797_000_100L, "合成普通通知摘要", true, false, ordinaryHtml),
                RssEntry("brief-daily", 91L, "合成 GitHub 日报", "https://example.invalid/brief",
                    1_797_000_000L, "合成日报摘要", true, false, briefHtml),
            ),
            feedTitle,
        ).also { libraries.add(it.account) }

    private fun cacheBriefImage(account: String, url: String) {
        val directory = java.io.File(c.cacheDir, "rss-media/$account").apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(48, 24, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff8ccfae.toInt())
        val file = java.io.File(directory, readerScope("image", account, url))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private class VaultSnapshot(private val c: Context) {
        private val names = listOf("interest-atlas-v1.bin", "interest-atlas-v1.bin.bak")
        private val saved = names.associateWith { name ->
            java.io.File(c.noBackupFilesDir, name).takeIf { it.exists() }?.readBytes()
        }
        fun clear() {
            names.forEach { java.io.File(c.noBackupFilesDir, it).delete() }
        }
        fun restore() {
            names.forEach { name ->
                val file = java.io.File(c.noBackupFilesDir, name)
                val bytes = saved[name]
                if (bytes == null) file.delete() else file.writeBytes(bytes)
            }
        }
    }

    private fun fixture() = FixtureReader().also { libraries.add(it.account) }

    @org.junit.After fun removeSyntheticLibraries() {
        for (scope in libraries) {
            android.database.sqlite.SQLiteDatabase.deleteDatabase(readerDatabase(c, scope))
            val cache = java.io.File(c.cacheDir, "rss-media/" + scope)
            cache.listFiles()?.forEach { it.delete() }
            cache.delete()
        }
    }

    // Original synthetic artwork. The same bytes exercise the actual HTTP body, decoder and cache paths.
    private fun lake(icon: Boolean, dawn: Boolean): ByteArray {
        val bitmap = Bitmap.createBitmap(if (icon) 96 else 760, if (icon) 96 else 460, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun color(value: Long) { paint.color = value.toInt() }
        fun gradient(top: Float, bottom: Float, a: Long, b: Long) {
            paint.shader = LinearGradient(0f, top, 0f, bottom, a.toInt(), b.toInt(), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, top, 760f, bottom, paint)
            paint.shader = null
        }
        if (icon) {
            canvas.drawColor(if (dawn) 0xffcb5e3d.toInt() else 0xff125969.toInt())
            color(0xffffdf88)
            canvas.drawCircle(61f, 31f, 12f, paint)
            color(0xfff8f5e9)
            canvas.drawPath(Path().apply {
                moveTo(11f, 68f); lineTo(38f, 31f); lineTo(58f, 57f)
                lineTo(68f, 47f); lineTo(85f, 68f); close()
            }, paint)
        } else {
            val sun = if (dawn) 472f else 312f
            gradient(0f, 245f, if (dawn) 0xffbf9aba else 0xff78b7c3, if (dawn) 0xffffcc96 else 0xffffecc5)
            color(0xfffff5c9)
            canvas.drawCircle(sun, 158f, 55f, paint)
            repeat(3) { i ->
                color(if (dawn) 0x79534064 else 0x80407777)
                canvas.drawPath(Path().apply {
                    moveTo(0f, 245f)
                    for (x in 0..760 step 4) {
                        val y = 143 + i * 29 + 31 * kotlin.math.sin((x + i * 80) / 115.0) +
                            12 * kotlin.math.sin((x - i * 90) / 36.0) + 2 * kotlin.math.cos(x / 5.0)
                        lineTo(x.toFloat(), y.toFloat())
                    }
                    lineTo(760f, 245f); close()
                }, paint)
            }
            gradient(245f, 460f, if (dawn) 0xffedafb0 else 0xff98c9c5, if (dawn) 0xff594772 else 0xff135568)
            val random = kotlin.random.Random(271)
            repeat(290) {
                val y = random.nextInt(247, 459).toFloat()
                val x = if (it % 3 == 0) sun + random.nextInt(-65, 36) else random.nextInt(760).toFloat()
                color(if (it % 3 == 0) 0x92fff2bf else 0x40fffbdf)
                canvas.drawRect(x, y, x + random.nextInt(8, 49), y + random.nextInt(1, 4), paint)
            }
            color(if (dawn) 0xff312843 else 0xff0d3640)
            repeat(80) {
                val x = random.nextInt(-10, 185).toFloat()
                val y = 255 + x * .65f + random.nextInt(100)
                val bend = random.nextInt(6, 52).toFloat()
                canvas.drawPath(Path().apply {
                    moveTo(x, 460f); quadTo(x + 4, y + 25, x + bend, y)
                    quadTo(x + 8, y + 52, x + 6, 460f); close()
                }, paint)
            }
        }
        return try {
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private val wetland = """<article><p>第一缕晨光落在芦苇顶端，水面上的雾还没有散。</p>
        <figure><img src="https://images.invalid/lake.jpg" alt="日出前的湖面"><figcaption>第一天 · 藏在雾里的湖</figcaption></figure>
        <p>到了第二个清晨，岸边的木桥已经能看得很清楚。</p>
        <p>白鹭留下一串细细的脚印，金色的涟漪一直延伸到对岸。</p></article>"""

    private fun offlineResources(
        calls: MutableList<okhttp3.Request>, beforeResponse: (okhttp3.Request) -> Unit = {},
    ): okhttp3.OkHttpClient {
        val pictures = mapOf("lake.jpg" to lake(false, true), "reeds.png" to lake(false, false),
            "sun.png" to lake(true, true), "river.png" to lake(true, false),
            "brief.png" to lake(false, false), "reader.png" to lake(false, true))
        return okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            calls.add(req)
            beforeResponse(req)
            val picture = pictures[req.url.pathSegments.last()]
            val body = when {
                picture != null -> picture.toResponseBody("image/png".toMediaType())
                req.url.encodedPath == "/wetland" -> wetland.toResponseBody("text/html".toMediaType())
                else -> throw java.io.IOException("Unexpected synthetic request")
            }
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("Fixture").body(body).build()
        }.build()
    }
    private val index = mutableStateOf(PulseService.parseFeeds(JSONObject("""
        {"categories":[{"id":9,"title":"周报"},{"id":17,"title":"视频专栏"}],
        "feeds":[{"id":81,"title":"城市来信","categoryId":9,"errors":1,"unread":5,"entries":47},
                 {"id":82,"title":"山海摄影","categoryId":17,"kind":"youtube","unread":2}],
        "services":[{"id":"freshrss","status":"exited"}]}
    """)))

    @Before fun isolated() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(Build.HARDWARE in listOf("goldfish", "ranchu"))
        check(Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
    }

    private fun open(
        reload: () -> Unit = { error("Unexpected refresh") },
        state: () -> PulseUi = { PulseUi(index = index.value) },
    ) {
        val fixture = Pairing("https://test.invalid/pulse", "device-signature", "")
        ui.setContent {
            ChajianTheme {
                FeedsScreen(fixture, state(), tab.intValue,
                    { tab.intValue = it }, { error("Unexpected binding request") },
                    reload, { actions.add(it) })
            }
        }
        ui.waitForIdle()
    }

    private fun tap(text: String) {
        ui.onNodeWithText(text).performClick()
        ui.waitForIdle()
    }

    private fun openReaderNavigation() {
        ui.waitUntil(12_000) { ui.onAllNodes(hasTestTag("rss-navigation") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("rss-navigation").assertIsDisplayed().assertHasClickAction().performClick()
        ui.onNodeWithText("阅读导航").assertIsDisplayed()
        ui.onNodeWithTag("rss-tab-0").assertIsDisplayed().assertIsSelected()
    }

    private fun listItem(text: String) {
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText(text))
        ui.onNodeWithText(text).assertIsDisplayed()
    }

    private fun gallery(name: String) {
        if (InstrumentationRegistry.getArguments().getString("gallery") != "1") return
        ui.waitForIdle()
        android.os.SystemClock.sleep(350)
        val image = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val directory = java.io.File(c.getExternalFilesDir(null), "gallery").apply { mkdirs() }
        try {
            java.io.File(directory, name + ".png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun readYouInboxOpensFromMaintenanceAndKeepsFlagsExplicit() {
        val source = fixture()
        val standalone = mutableStateOf(false)
        val dock = mutableStateOf(ModuleLayout.standard)
        val album = readerContent("""<p>从薄雾到晴空，四个清晨的光与影。</p>
            <img src="/lake.jpg" alt="日出前的湖面">""", "https://images.invalid/")
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val resources = offlineResources(calls)
        source.page = {
            RssBatch(source.rows.map { row ->
                when (row.id) {
                    "001" -> row.copy(thumbnail = "https://images.invalid/reeds.png",
                        sourceIcon = "https://images.invalid/river.png")
                    "002" -> row.copy(content = album.html, author = "自然笔记编辑部",
                        link = "https://news.invalid/wetland", sourceIcon = "https://images.invalid/sun.png",
                        thumbnail = album.images.first())
                    else -> row
                }
            }, null)
        }
        val phone = Pairing("https://test.invalid/pulse", "device-signature", "")
        index.value = index.value.copy(account = "a".repeat(64))
        val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
        fun waitFor(text: String) {
            ui.waitUntil(12_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        fun waitForDescription(label: String) {
            ui.waitUntil(12_000) {
                ui.onAllNodesWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitForIdle()
        }
        runBlocking {
            val seed = ReaderSession(c, source)
            try { seed.style(ReadingStyle(markOnOpen = false)) } finally { seed.stop() }
        }
        ui.runOnIdle { ui.activity.enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(0, 0)) }
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalRssReader provides factory, LocalReaderResources provides resources,
                    LocalDock provides dock.value) {
                    Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
                        if (standalone.value) RssReaderHost(phone, null, embedded = true) { standalone.value = false }
                        else FeedsScreen(phone, PulseUi(index = index.value), tab.intValue, { tab.intValue = it },
                            {}, { error("Unexpected maintenance request") }, { actions.add(it) })
                    }
                }
            }
        }
        ui.onNodeWithText("阅读").assertIsDisplayed().performClick()
        waitFor("同步最近文章")
        ui.onNodeWithContentDescription("返回订阅维护").assertIsDisplayed()
        assertNotNull(RssIntegration.installed(c))
        tap("同步最近文章")
        waitFor(source.story.title)
        ui.mainClock.advanceTimeBy(6100)
        waitForDescription("河岸观察的来源头像")
        waitForDescription("文章配图")
        gallery("rss-inbox")
        ui.onNodeWithTag("rss-inbox").performScrollToIndex(1)
        waitForDescription("山海摄影的来源头像")
        ui.waitUntil(12_000) {
            ui.onAllNodesWithContentDescription("文章配图", useUnmergedTree = true).fetchSemanticsNodes().size == 2
        }
        assertFalse(calls.any { it.url.host == "news.invalid" })
        gallery("rss-stream")
        tap(source.story.title)
        ui.waitForIdle()
        waitFor("沿河走一公里")
        waitForDescription("正文插图")
        assertTrue(source.writes.isEmpty())
        gallery("rss-reader")
        ui.onNodeWithContentDescription("目录与查找").performClick()
        ui.onNodeWithTag("rss-article-find").performTextInput("木椅")
        val hit = hasText("旧码头的木椅，是今天最好的观察点。") and hasAnyAncestor(hasTestTag("rss-guide-list"))
        ui.waitUntil(12_000) {
            ui.onAllNodes(hit).fetchSemanticsNodes().isNotEmpty()
        }
        gallery("rss-find")
        ui.onNode(hit).performClick()
        // On API 37 the keyboard can still be moving the toolbar after the search dialog closes.
        ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-article-find").fetchSemanticsNodes().isEmpty() }
        val star = pendingClick(ui.onNodeWithContentDescription("加星标").assertIsDisplayed())
        ui.runOnIdle { assertTrue(star()) }
        waitForDescription("取消星标")
        ui.waitUntil(10_000) { source.writes.size == 1 }
        assertEquals(Flag.Star, source.writes.single().field)
        assertEquals(setOf("001"), source.writes.single().ids)
        ui.onNodeWithContentDescription("下一篇").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("上一篇").fetchSemanticsNodes().isNotEmpty() }
        waitFor("第一缕晨光落在芦苇顶端，水面上的雾还没有散。")
        waitForDescription("日出前的湖面")
        ui.onNodeWithText("自然笔记编辑部").assertExists()
        ui.onNodeWithText("第一天 · 藏在雾里的湖").assertExists()
        ui.onNodeWithText("切回订阅内容").assertDoesNotExist()
        ui.onNodeWithText("查看原文").assertDoesNotExist()
        ui.onNodeWithText("喜好与标记").assertDoesNotExist()
        gallery("rss-inline")
        ui.onNodeWithContentDescription("日出前的湖面").performClick()
        waitFor("保存图片")
        gallery("rss-picture")
        ui.onNodeWithContentDescription("关闭图片").performClick()
        ui.onNodeWithContentDescription("更多文章操作").performClick()
        waitFor("更新全文")
        gallery("rss-article-menu")
        tap("切回订阅内容")
        ui.waitUntil(12_000) {
            ui.onAllNodesWithText("第一缕晨光落在芦苇顶端，水面上的雾还没有散。").fetchSemanticsNodes().isEmpty()
        }
        waitForDescription("日出前的湖面")
        ui.onNodeWithContentDescription("更多文章操作").performClick()
        tap("已下载全文")
        waitFor("第一缕晨光落在芦苇顶端，水面上的雾还没有散。")
        assertEquals(1, calls.count { it.url.host == "news.invalid" })
        assertEquals(1, calls.count { it.url.encodedPath == "/lake.jpg" })
        val installed = RssIntegration.installed(c) as ReaderSession
        val original = installed.shelf.value.style
        runBlocking { installed.style(original.copy(autoImages = false)) }
        waitFor("载入图片")
        ui.onNodeWithText("日出前的湖面").assertExists()
        ui.onNodeWithText("自然笔记编辑部").assertExists()
        ui.onNodeWithContentDescription("更多文章操作").performClick()
        tap("图片 · 1")
        waitFor("载入这张图片？")
        ui.onNodeWithContentDescription("关闭图片").performClick()
        runBlocking { installed.style(original) }
        waitForDescription("日出前的湖面")
        ui.onNodeWithContentDescription("返回最新文章").performClick()
        waitFor(source.story.title)
        ui.onNodeWithText(source.story.title).performTouchInput { longClick() }
        waitFor("单篇分区")
        gallery("rss-actions")
        ui.onNodeWithText("青绿").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("已选青绿").fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
        ui.waitForIdle()
        tap("标记")
        waitFor(source.story.title)
        ui.onNodeWithText("湿地画册里的四次日出").assertDoesNotExist()
        ui.onNodeWithContentDescription("阅读选项").performClick()
        tap("阅读偏好")
        waitFor("霞鹜文楷")
        gallery("rss-typography")
        tap("图片与列表")
        waitFor("自动载入图片和来源头像")
        ui.onNodeWithText("打开短文时自动补全").assertExists()
        gallery("rss-privacy")
        tap("手势与操作")
        waitFor("向左滑")
        ui.onNodeWithText("手势与操作").assertIsSelected()
        ui.onNodeWithText("正文排版").assertIsNotSelected()
        gallery("rss-gestures")
        tap("取消")
        openReaderNavigation()
        ui.onNodeWithText("查找分类和来源").assertIsDisplayed()
        ui.onNodeWithTag("rss-sources").performScrollToNode(hasContentDescription("收起自然笔记"))
        ui.onNodeWithContentDescription("收起自然笔记").performClick()
        ui.onNodeWithContentDescription("展开自然笔记").assertHasClickAction().performClick()
        gallery("rss-navigation")
        ui.onNodeWithTag("rss-tab-1").performClick()
        waitFor("我的订阅")
        ui.onNodeWithContentDescription("管理河岸观察").assertIsDisplayed()
        gallery("rss-directory")
        ui.onNodeWithContentDescription("管理河岸观察").performClick()
        waitFor("保存来源设置")
        gallery("rss-source-options")
        ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
        ui.onNodeWithTag("rss-tab-2").performClick()
        waitFor("找订阅")
        tap("今日简报")
        waitFor("本机简报")
        ui.onNodeWithTag("rss-tab-3").performClick()
        waitFor("阅读设置")
        gallery("rss-reader-settings")
        tap("同步与提醒")
        waitFor("保存同步设置")
        gallery("rss-sync")
        ui.onNodeWithTag("rss-source-periods").performSemanticsAction(SemanticsActions.OnClick)
        waitFor("返回并继续设置")
        gallery("rss-intervals")
        tap("返回并继续设置")
        ui.onNodeWithText("返回并继续设置").assertDoesNotExist()
        ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
        ui.onNodeWithTag("rss-tab-0").performClick()
        waitFor(source.story.title)
        ui.runOnIdle { index.value = index.value.copy(account = "b".repeat(64)) }
        ui.waitForIdle()
        ui.onNodeWithText(source.story.title).assertDoesNotExist()
        ui.onNodeWithContentDescription("返回最新文章").assertDoesNotExist()
        assertNull(RssIntegration.installed(c))
        assertEquals(1, source.writes.size)
        assertTrue(actions.isEmpty())
        ui.runOnIdle { standalone.value = true }
        waitFor(source.story.title)
        openReaderNavigation()
        ui.onNodeWithTag("rss-tab-0").assertIsDisplayed()
        ui.onNodeWithTag("rss-tab-0").performClick()
        ui.onNodeWithText("阅读导航").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回上页").assertDoesNotExist()
        ui.onNodeWithText("网关 · ", substring = true).assertDoesNotExist()
        val heading = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        ui.onNodeWithText("最新文章", useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(heading) }
        assertFalse("RSS 标题应完整显示", heading.single().hasVisualOverflow)
        listOf("搜索文章", "阅读选项").forEach {
            ui.onNodeWithContentDescription(it).assertIsDisplayed().assertHasClickAction()
        }
        ui.onNodeWithTag("rss-refresh-alerts").assertDoesNotExist()
        ui.onNodeWithTag("rss-list-count").assertDoesNotExist()
        ui.onNodeWithTag("rss-options").performClick()
        listOf("同步文章", "自动刷新与频道提醒", "最新优先，切换为最早优先").forEach {
            ui.onNodeWithContentDescription(it).assertIsDisplayed().assertHasClickAction()
        }
        ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
        ui.onNodeWithTag("rss-refresh-alerts").assertDoesNotExist()
        waitForDescription("文章配图")
        gallery("rss-independent")
        assertEquals(1, calls.count { it.url.encodedPath == "/reeds.png" })
        assertTrue(calls.all { it.url.host in setOf("images.invalid", "news.invalid") && it.headers.size == 0 })
        ui.runOnIdle { dock.value = dock.value - Destination.READ_YOU }
        ui.onNodeWithContentDescription("返回上页").performClick()
        ui.waitForIdle()
        assertNull(RssIntegration.installed(c))
    }

    @Test fun readerSearchSourceAndQueueUseTheVisibleOrderWithoutImplicitWrites() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = fixture()
        val visible = mutableStateOf(true)
        var active: ReaderSession? = null
        try {
            ReaderSchedule.changed(c, source.account)
            val session = ReaderSession(c, source).also { active = it }
            runBlocking {
                session.style(ReadingStyle(markOnOpen = false, markOnScroll = true, autoFull = false, autoImages = false))
                session.sync(source.account, null)
            }
            ui.setContent {
                ChajianTheme {
                    if (visible.value) ReaderInbox(session, "合成阅读", null, embedded = true, resume = false,
                        syncFirst = false, consumed = {}, accounts = {})
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-source-link").fetchSemanticsNodes().isNotEmpty() }
            ui.onAllNodesWithTag("rss-source-link").onFirst().performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            ui.onNodeWithTag("rss-list-count").assertTextEquals("1 未读 · 2 篇")
            ui.onNodeWithContentDescription("搜索文章").performClick()
            ui.onNodeWithTag("rss-inbox-search").performTextInput("木栈道")
            ui.onNodeWithTag("rss-list-count").assertTextEquals("1 未读 · 1 篇")
            ui.onNodeWithContentDescription("清空关键词").performClick()
            ui.onNodeWithTag("rss-list-count").assertTextEquals("1 未读 · 2 篇")
            ui.onNodeWithContentDescription("关闭搜索").performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            tap(source.story.title)
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-reading-title").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("阅读列表").performClick()
            ui.onNodeWithTag("rss-queue").assertIsDisplayed()
            val inQueue = hasAnyAncestor(hasTestTag("rss-queue"))
            ui.onNode(inQueue and hasText(source.story.title)).assertIsSelected()
            ui.onNode(inQueue and hasText(source.rows[1].title)).assertDoesNotExist()
            ui.onNodeWithTag("rss-queue").performScrollToNode(hasText(source.rows.last().title))
            ui.onNode(inQueue and hasText(source.rows.last().title)).performClick()
            ui.waitUntil(12_000) {
                ui.onAllNodes(hasTestTag("rss-reading-title") and hasText(source.rows.last().title))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithContentDescription("下一篇").assertIsNotEnabled()
            ui.onNodeWithContentDescription("上一篇").assertIsEnabled()
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            ui.onNodeWithTag("rss-inbox").performScrollToIndex(0)
            ui.onNodeWithContentDescription("清除来源筛选").performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("最新文章")
            ui.onNodeWithTag("rss-list-count").assertDoesNotExist()
            ui.onNodeWithTag("rss-options").performClick()
            ui.onNodeWithText("2 未读 · 3 篇").assertIsDisplayed()
            ui.onNodeWithContentDescription("最新优先，切换为最早优先").performClick()
            ui.onNodeWithTag("rss-list-count").assertTextEquals("2 未读 · 3 篇")
            ui.onNodeWithTag("rss-options").performClick()
            ui.onNodeWithContentDescription("最早优先，切换为最新优先").performClick()
            ui.onNodeWithTag("rss-list-count").assertDoesNotExist()
            assertTrue(source.writes.isEmpty())
            assertEquals(2, session.shelf.value.rows.count { it.entry.unread })
        } finally {
            try {
                ui.runOnIdle { visible.value = false }
                ui.waitForIdle()
            } finally {
                active?.stop()
                ReaderSchedule.changed(c, previous)
            }
        }
    }

    @Test fun suppliedSummaryFoldsInPlaceAndFindRevealsItsOriginalParagraph() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = fixture()
        val visible = mutableStateOf(true)
        val article = source.story.copy(content = "<h2>AI 摘要</h2><p>白鹭清晨抵达河口。</p>" +
            "<h2>中文译文</h2><p>退潮露出了浅滩。</p><h2>原文</h2><p>The tide receded.</p>")
        source.page = { RssBatch(listOf(article), null) }
        var active: ReaderSession? = null
        try {
            ReaderSchedule.changed(c, source.account)
            val session = ReaderSession(c, source).also { active = it }
            runBlocking {
                session.style(ReadingStyle(markOnOpen = false, autoFull = false, autoImages = false))
                session.sync(source.account, null)
            }
            ui.setContent {
                ChajianTheme {
                    if (visible.value) ReaderInbox(session, "合成阅读", null, embedded = true, resume = false,
                        syncFirst = false, consumed = {}, accounts = {})
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText(article.title).fetchSemanticsNodes().isNotEmpty() }
            openReaderNavigation()
            ui.onNodeWithTag("rss-sources").performScrollToNode(hasText("河岸观察"))
            ui.onNode(hasText("河岸观察") and hasAnyAncestor(hasTestTag("rss-sources"))).performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            tap(article.title)
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-article-summary").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("rss-article-summary").assertTextContains("AI 摘要").assertIsDisplayed()
            ui.onNodeWithText("白鹭清晨抵达河口。").assertIsDisplayed()
            gallery("rss-summary")
            ui.onNodeWithTag("rss-article-summary").performClick()
            ui.onNodeWithText("白鹭清晨抵达河口。").assertDoesNotExist()
            ui.onNodeWithText("退潮露出了浅滩。").assertIsDisplayed()
            ui.onNodeWithContentDescription("目录与查找").performClick()
            ui.onNodeWithTag("rss-article-find").performTextInput("河口")
            val hit = hasText("白鹭清晨抵达河口。") and hasAnyAncestor(hasTestTag("rss-guide-list"))
            ui.waitUntil(12_000) { ui.onAllNodes(hit).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(hit).performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-article-find").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText("白鹭清晨抵达河口。").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            assertTrue(source.writes.isEmpty())
        } finally {
            try {
                ui.runOnIdle { visible.value = false }
                ui.waitForIdle()
            } finally {
                active?.stop()
                ReaderSchedule.changed(c, previous)
            }
        }
    }

    @Test fun readerBackRestoresTheSourceDraftFilteredDirectoryAndSettingsInOrder() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = fixture()
        val edits = CopyOnWriteArrayList<ReaderSource>()
        val requests = CopyOnWriteArrayList<RssQuery>()
        val remote = object : ReaderRemote by source, ReaderSubscriptions {
            override val editable = true
            override suspend fun sources() = listOf(edits.lastOrNull()
                ?: ReaderSource("河岸观察", "https://feed.invalid/river", "自然笔记", id = 81L))
            override suspend fun subscribe(rows: List<ReaderSource>) = error("Unexpected subscription")
            override suspend fun edit(before: ReaderSource, after: ReaderSource?) {
                edits.add(checkNotNull(after))
            }
            override suspend fun directory(): RssSnapshot {
                val data = source.directory()
                val last = edits.lastOrNull() ?: return data
                val group = data.categories.single { it.title == last.folder }
                return data.copy(feeds = data.feeds.map { if (it.id == last.id) it.copy(categoryId = group.id) else it })
            }
        }
        source.page = { query ->
            requests.add(query)
            RssBatch(source.rows.filter { query.feed == null || query.feed == it.feed }, null)
        }
        val visible = mutableStateOf(true)
        var active: ReaderSession? = null
        fun press(label: String) = ui.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        fun openPhotoSource() {
            openReaderNavigation()
            ui.onNodeWithTag("rss-sources").performScrollToNode(hasText("山海摄影"))
            ui.onNode(hasText("山海摄影") and hasAnyAncestor(hasTestTag("rss-sources"))).performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("山海摄影")
            ui.onNodeWithContentDescription("返回文章列表").assertHasClickAction()
        }
        try {
            ReaderSchedule.changed(c, source.account)
            val session = ReaderSession(c, remote).also { active = it }
            runBlocking {
                session.style(ReadingStyle(markOnOpen = false, autoFull = false, autoImages = false))
                session.sync(source.account, null)
            }
            ui.setContent {
                ChajianTheme {
                    if (visible.value) ReaderInbox(session, "合成阅读", null, embedded = true, resume = false,
                        syncFirst = false, consumed = {}, accounts = {})
                }
            }
            openPhotoSource()
            openReaderNavigation()
            ui.onNodeWithTag("rss-tab-3").performClick()
            listItem("分区与提醒")
            tap("分区与提醒")
            ui.onNodeWithTag("rss-directory-query").performTextReplacement("河岸")
            press("按名称")
            ui.onNodeWithContentDescription("查找新来源").performClick()
            ui.onNodeWithText("找订阅").assertIsDisplayed()
            ui.runOnIdle {
                val dispatcher = ui.activity.onBackPressedDispatcher
                dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 200f, 0f, BackEventCompat.EDGE_LEFT,
                    SystemClock.uptimeMillis()))
                dispatcher.dispatchOnBackCancelled()
            }
            ui.onNodeWithText("找订阅").assertIsDisplayed()
            back()
            ui.onNodeWithTag("rss-directory-query").assertTextContains("河岸")
            ui.onNodeWithText("未读最多").assertExists()
            ui.onNodeWithTag("rss-directory").performScrollToNode(hasContentDescription("管理河岸观察"))
            ui.onNodeWithContentDescription("管理河岸观察").performClick()
            val image = hasText("图片") and isSelectable() and hasAnyAncestor(isDialog())
            ui.onNode(image).performClick()
            press("后台间隔")
            ui.onNode(hasText("仅手动") and isSelectable()).performClick()
            tap("使用此间隔")
            press("管理订阅")
            ui.waitUntil(12_000) { ui.onAllNodes(hasText("保存订阅") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            press("影像")
            press("保存订阅")
            ui.waitUntil(12_000) { ui.onAllNodesWithText("保存订阅").fetchSemanticsNodes().isEmpty() }
            assertEquals("影像", edits.single().folder)
            ui.onNode(image).assertIsSelected()
            press("只同步这个源")
            ui.waitUntil(12_000) {
                requests.any { it.feed == 81L } &&
                    ui.onAllNodes(hasText("保存来源设置") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            press("查看此来源的文章")
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            // Re-enter even the same source from settings while its first editor is hidden.
            openReaderNavigation()
            ui.onNodeWithTag("rss-tab-3").performClick()
            listItem("分区与提醒")
            tap("分区与提醒")
            ui.onNodeWithText("按名称").assertExists()
            ui.onNodeWithText("保存来源设置").assertDoesNotExist()
            ui.onNodeWithTag("rss-directory").performScrollToNode(hasContentDescription("管理河岸观察"))
            ui.onNodeWithContentDescription("管理河岸观察").performClick()
            ui.onNode(image).assertIsNotSelected()
            ui.onNode(hasText("自动") and isSelectable()).assertIsSelected()
            ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
            ui.onNodeWithContentDescription("返回阅读设置").performClick()
            ui.onNodeWithText("分区与提醒").assertIsDisplayed()
            back()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            ui.onNodeWithContentDescription("返回来源设置").performClick()
            ui.onNode(image).assertIsSelected()
            ui.onNodeWithText("仅手动").assertExists()
            ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
            ui.onNodeWithContentDescription("管理河岸观察").assertIsDisplayed()
            ui.onNodeWithTag("rss-directory").performScrollToIndex(0)
            ui.onNodeWithTag("rss-directory-query").assertTextContains("河岸")
            ui.onNodeWithText("未读最多").assertExists()
            ui.onNodeWithTag("rss-directory").performScrollToNode(hasContentDescription("管理河岸观察"))
            ui.onNode(hasText("河岸观察") and hasAnyAncestor(hasTestTag("rss-directory"))).performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("河岸观察")
            ui.onNodeWithContentDescription("返回我的订阅").performClick()
            ui.onNodeWithContentDescription("管理河岸观察").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回阅读设置").performClick()
            ui.onNodeWithText("分区与提醒").assertIsDisplayed()
            back()
            ui.onNodeWithTag("rss-navigation").assertTextContains("山海摄影")
            ui.onNodeWithContentDescription("返回文章列表").assertHasClickAction()
            back()
            ui.onNodeWithTag("rss-navigation").assertTextContains("最新文章")
            ui.onNodeWithContentDescription("返回文章列表").assertDoesNotExist()
            // Both entry points must also clear a new source without any settings history.
            openPhotoSource()
            back()
            ui.onNodeWithTag("rss-navigation").assertTextContains("最新文章")
            openPhotoSource()
            ui.onNodeWithContentDescription("返回文章列表").performClick()
            ui.onNodeWithTag("rss-navigation").assertTextContains("最新文章")
            ui.onNodeWithContentDescription("返回文章列表").assertDoesNotExist()
            assertNull(ReaderSchedule.plan(c, source.account).intervals[81L])
            assertNull(session.shelf.value.assigned[81L])
            assertTrue(source.writes.isEmpty())
        } finally {
            try {
                ui.runOnIdle { visible.value = false }
                ui.waitForIdle()
            } finally {
                active?.stop()
                ReaderSchedule.changed(c, previous)
            }
        }
    }

    @Test fun independentHomeLibraryResumeAndSettingsAreUsableWithoutMaintenance() {
        val source = fixture()
        runBlocking {
            val seed = ReaderSession(c, source)
            seed.sync(source.account, null)
            seed.style(ReadingStyle(markOnOpen = false))
            seed.openArticle("002")
            seed.stop()
        }
        val page = mutableStateOf(Destination.HOME)
        val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
        val go: (Destination) -> Unit = { page.value = it }
        fun awaitText(title: String) {
            ui.waitUntil(12_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        fun setting(title: String) {
            ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText(title))
            ui.onNodeWithText(title).performScrollTo().performClick()
        }
        fun dismissSheet() {
            ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
            ui.waitForIdle()
        }
        val wasEnabled = Part.RSS.enabled(c)
        try {
            runBlocking { Part.RSS.change(c, false) }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory, LocalParts provides setOf(Part.READ_YOU)) {
                        when (page.value) {
                            Destination.HOME, Destination.LIBRARY ->
                                Workspace(SettingsState(), PulseUi(), go, page.value == Destination.LIBRARY)
                            Destination.SETTINGS -> PreferencesDesk(open = go)
                            Destination.WIDGETS -> WidgetLibrary(SettingsState(), {},
                                { _, _, _ -> error("Device editor must not open") }, 0) {}
                            Destination.READ_YOU, Destination.RSS_RESUME ->
                                RssReaderHost(null, null, embedded = true,
                                    start = if (page.value == Destination.RSS_RESUME) ReaderStart.Resume else ReaderStart.Inbox
                                ) { go(Destination.HOME) }
                            else -> error("Unexpected navigation")
                        }
                    }
                }
            }
            ui.onNodeWithTag("home-open-READ_YOU").assertIsDisplayed().performClick()
            awaitText(source.story.title)
            openReaderNavigation()
            ui.onNodeWithTag("rss-tab-1").performClick()
            awaitText("我的订阅")
            ui.onNodeWithContentDescription("返回上页").assertDoesNotExist()
            ui.runOnIdle { go(Destination.LIBRARY) }
            ui.onNodeWithTag("library-resume-READ_YOU").assertIsDisplayed().performClick()
            awaitText("沿河走一公里")
            ui.onNode(hasText(source.rows[1].title) and hasAnyAncestor(isDialog())).assertExists()
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.onNodeWithContentDescription("返回上页").performClick()
            ui.runOnIdle { go(Destination.SETTINGS) }
            setting("显示与排版")
            awaitText("霞鹜文楷")
            tap("取消")
            setting("手势与操作")
            awaitText("向左滑")
            tap("取消")
            setting("同步与提醒")
            awaitText("保存同步设置")
            dismissSheet()
            ui.onNodeWithText("文章小组件").assertDoesNotExist()
            setting("桌面小组件")
            ui.onNodeWithTag("widget-library-list").performScrollToNode(hasTestTag("rss-widget-settings"))
            ui.onNodeWithTag("rss-widget-settings").assertIsDisplayed().performClick()
            awaitText("文章桌面卡")
            dismissSheet()
            ui.runOnIdle { go(Destination.SETTINGS) }
            setting("阅读账号")
            awaitText("使用网关订阅")
            ui.onNodeWithContentDescription("返回订阅").performClick()
            ui.waitForIdle()
            assertTrue(source.writes.isEmpty())
            assertFalse(Part.RSS.enabled(c))
            assertNull(RssIntegration.installed(c))
        } finally {
            if (wasEnabled) runBlocking { Part.RSS.change(c, true) }
        }
    }

    @Test fun changingGatewayDoesNotReplaceTheLocalReaderOrResetItsOpenPage() {
        val before = ReaderAccounts.load(c)
        val local = ReaderLogin("device", "合成本地阅读", "local", ReaderService.Local)
        libraries.add(local.id)
        val first = fixture()
        val second = fixture()
        val active = mutableStateOf(true)
        val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, state ->
            if (state?.account == first.account) first else second
        }
        try {
            before.withLogin(local).save(c, RssRequests.reading.generation.value)
            index.value = index.value.copy(account = first.account)
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) {
                        if (active.value) RssReaderHost(null, index.value, embedded = true) { active.value = false }
                    }
                }
            }
            openReaderNavigation()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-tab-3").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("rss-tab-3").performClick()
            ui.onNodeWithText("阅读设置").assertIsDisplayed()
            val installed = checkNotNull(RssIntegration.installed(c))
            val ticket = RssRequests.reading.generation.value
            listItem("阅读账号")
            tap("阅读账号")
            ui.onNodeWithText("添加阅读账号").performScrollTo().performClick()
            ui.onNodeWithContentDescription("返回账号列表").performScrollTo().performClick()
            ui.onNodeWithText("添加阅读账号").assertHasClickAction()
            ui.onNodeWithText("添加阅读账号").performScrollTo().performClick()
            ui.onNodeWithContentDescription("返回账号列表").performScrollTo().assertHasClickAction()
            // The secure account dialog owns its own dispatcher, separate from the inbox.
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.waitUntil(8_000) {
                ui.onAllNodes(hasContentDescription("返回订阅") and hasAnyAncestor(isDialog()))
                    .fetchSemanticsNodes().size == 1
            }
            ui.onNodeWithContentDescription("返回账号列表").assertDoesNotExist()
            ui.onNodeWithText("添加阅读账号").assertHasClickAction()
            assertSame(installed, RssIntegration.installed(c))
            ui.onNodeWithContentDescription("返回订阅").performClick()
            ui.onNodeWithText("阅读设置").assertIsDisplayed()
            assertSame(installed, RssIntegration.installed(c))
            ui.runOnIdle {
                ReaderSchedule.gatewayChanged(c)
                index.value = index.value.copy(account = second.account)
            }
            ui.waitForIdle()
            assertTrue(RssRequests.reading.active(c, ticket))
            assertSame(installed, RssIntegration.installed(c))
            assertEquals(local.id, ReaderSchedule.owner(c))
            ui.onNodeWithText("阅读设置").assertIsDisplayed()
        } finally {
            ui.runOnIdle { active.value = false }
            ui.waitForIdle()
            before.save(c, RssRequests.reading.generation.value)
        }
    }

    @Test fun alertHistoryFollowsAccountSwitchDisableRestartAndRejectsLateWrites() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val due = c.getSharedPreferences("rss-due-reminders", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorDue = due.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val whoA = readerScope("fixture", "alert-history-a", java.util.UUID.randomUUID().toString())
        val whoB = readerScope("fixture", "alert-history-b", java.util.UUID.randomUUID().toString())
        val t = System.currentTimeMillis() / 1000
        fun readable(who: String) = AlertRecordStore.read(
            c, AlertKind.RSS, who, Part.READ_YOU.enabled(c),
        )
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, whoA)
            ReaderReminders.firstSyncBaseline(c, whoA, 2, t)
            AlertRecordStore.append(
                c, AlertKind.RSS, whoA, "合成订阅甲", AlertOutcome.SUBMITTED,
                "仅账号 A 历史", dataTime = t, attemptTime = t, active = { true },
            )
            val historyA = AlertRecordStore.read(c, AlertKind.RSS, whoA, enabled = true)
            assertEquals(setOf("RSS 阅读 · 首次同步", "合成订阅甲"), historyA.map { it.source }.toSet())

            due.edit().putStringSet("due", setOf("synthetic-due")).putStringSet("due_meta", setOf("synthetic-meta")).commit()
            ReaderSchedule.changed(c, whoB)
            assertTrue("switch must cancel pending reminder queue", due.all.isEmpty())
            ReaderReminders.firstSyncBaseline(c, whoB, 1, t + 1)
            AlertRecordStore.append(
                c, AlertKind.RSS, whoB, "合成订阅乙", AlertOutcome.SUBMITTED,
                "仅账号 B 历史", dataTime = t + 1, attemptTime = t + 1, active = { true },
            )
            val historyB = AlertRecordStore.read(c, AlertKind.RSS, whoB, enabled = true)
            assertEquals(setOf("RSS 阅读 · 首次同步", "合成订阅乙"), historyB.map { it.source }.toSet())

            // An old-owner reminder callback after switching to B must not write or revive history.
            ReaderReminders.firstSyncBaseline(c, whoA, 4, t + 2)
            assertEquals(historyA.map { it.id }, AlertRecordStore.read(c, AlertKind.RSS, whoA).map { it.id })
            assertEquals(historyB.map { it.id }, AlertRecordStore.read(c, AlertKind.RSS, whoB).map { it.id })

            ReaderSchedule.changed(c, whoA)
            assertEquals("A history must survive A/B/A switch", historyA.map { it.id }, readable(whoA).map { it.id })
            assertTrue(readable(whoA).any { it.source == "合成订阅甲" })
            assertTrue(readable(whoA).none { it.source == "合成订阅乙" })

            sections.edit().putBoolean(Part.READ_YOU.name, false).apply()
            due.edit().putStringSet("due", setOf("synthetic-due-disabled")).putStringSet("due_meta", setOf("synthetic-meta")).commit()
            ReaderSchedule.reconcile(c)
            assertTrue(readable(whoA).isEmpty())
            assertTrue("disabled module must cancel pending queue", due.all.isEmpty())
            assertEquals(
                "disabling preserves isolated stored history",
                historyA.map { it.id },
                AlertRecordStore.read(c, AlertKind.RSS, whoA, enabled = true).map { it.id },
            )

            // Re-enable/reopen (restart path) and switch back to B before a late A callback.
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, whoA)
            assertEquals(historyA.map { it.id }, readable(whoA).map { it.id })
            ReaderSchedule.changed(c, whoB)
            val bBeforeLate = AlertRecordStore.read(c, AlertKind.RSS, whoB, enabled = true)
            ReaderReminders.firstSyncBaseline(c, whoA, 5, t + 3)
            assertEquals(
                "late old-owner write after re-enable must be rejected",
                historyA.map { it.id },
                AlertRecordStore.read(c, AlertKind.RSS, whoA, enabled = true).map { it.id },
            )
            assertEquals(bBeforeLate.map { it.id }, AlertRecordStore.read(c, AlertKind.RSS, whoB).map { it.id })

            AlertRecordStore.clear(c, AlertKind.RSS, rawScope = whoA)
            assertTrue(AlertRecordStore.read(c, AlertKind.RSS, whoA, enabled = true).isEmpty())
            assertEquals(
                "scoped delete must preserve the other account",
                bBeforeLate.map { it.id },
                AlertRecordStore.read(c, AlertKind.RSS, whoB, enabled = true).map { it.id },
            )
            AlertRecordStore.clear(c, AlertKind.RSS)
            assertTrue(AlertRecordStore.read(c, AlertKind.RSS, whoB, enabled = true).isEmpty())
        } finally {
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
            restoreTestPrefs(due, priorDue)
            AlertRecordStore.clear(c, AlertKind.RSS)
        }
    }

    @Test fun emptyReaderTabWaitsForATapBeforeOpeningSecureAccounts() {
        val noIndex: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> null }
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalRssReader provides noIndex) {
                    RssReaderHost(null, null, embedded = true) { error("Leaving the account page must preserve the tab") }
                }
            }
        }
        ui.waitUntil(12_000) { ui.onAllNodesWithText("阅读账号").fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNodeWithText("阅读账号").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("返回订阅").assertIsDisplayed().performClick()
        ui.waitForIdle()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNodeWithText("阅读账号").assertHasClickAction()
    }

    @Test fun pairedPhoneWithoutCachedCapabilitiesStartsAtTheInbox() {
        val active = mutableStateOf(true)
        val dock = mutableStateOf(ModuleLayout.standard)
        val phone = Pairing("https://test.invalid/pulse", "device-signature", "")
        val noIndex: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> null }
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalRssReader provides noIndex, LocalDock provides dock.value) {
                    if (active.value) RssReaderHost(phone, null, embedded = true) { active.value = false }
                }
            }
        }
        ui.waitUntil(12_000) { ui.onAllNodesWithText("同步最近文章").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("最新文章").assertIsDisplayed()
        ui.onNodeWithText("订阅维护").assertDoesNotExist()
        ui.onNodeWithText("同步最近文章").assertIsEnabled()
        ui.onNodeWithContentDescription("阅读账号").performClick()
        ui.onNodeWithText("读取网关订阅").assertIsEnabled()
        ui.onNodeWithContentDescription("返回订阅").performClick()
        ui.onNodeWithText("最新文章").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上页").assertDoesNotExist()
        ui.runOnIdle { dock.value = dock.value - Destination.READ_YOU }
        ui.onNodeWithContentDescription("返回上页").performClick()
        ui.onNodeWithText("最新文章").assertDoesNotExist()
    }

    @Test fun splitKeepsLegacyOptOutAndOnlyTheArticleWidgetMovesToTheInbox(): Unit = runBlocking {
        val parts = c.getSharedPreferences("sections_v3", 0)
        val rss = Part.RSS.enabled(c)
        val reading = Part.READ_YOU.enabled(c)
        try {
            parts.edit().putBoolean("RSS", false).remove("READ_YOU").apply()
            assertFalse(Part.READ_YOU.enabled(c))
            Part.RSS.change(c, true)
            assertFalse(Part.READ_YOU.enabled(c))
            Part.READ_YOU.change(c, true)
            Part.RSS.change(c, false)
            assertTrue(Part.READ_YOU.enabled(c))
            val old = android.content.Intent(Destination.RSS.action).putExtra("site.litzs.pulse.RSS_INBOX", true)
            assertTrue(ReaderCards.consume(old))
            assertFalse(ReaderCards.consume(old))
            assertEquals(Destination.RSS, Destination.fromAction(old.action))
            assertEquals(Destination.READ_YOU, Destination.fromAction(Destination.READ_YOU.action))
            assertFalse(setOf(Part.RSS).accessible(Destination.READ_YOU))
            assertFalse(setOf(Part.READ_YOU).accessible(Destination.HEALTH))
            val pair = Pairing("https://test.invalid/pulse", "device-signature", "")
            val call = runCatching {
                RssRequests.call(c, pair, "/rss/refresh", JSONObject(), RssRequests.reading.generation.value,
                    transport = object : okhttp3.Call.Factory {
                        override fun newCall(request: okhttp3.Request): okhttp3.Call = error("Must reject before transport")
                    }, reader = true)
            }
            assertTrue(call.exceptionOrNull() is IllegalArgumentException)
        } finally {
            Part.RSS.change(c, rss)
            Part.READ_YOU.change(c, reading)
        }
    }

    @Test fun readYouOfflineEditsSurviveReopenAndNeverLeakIntoAnotherAccount(): Unit = runBlocking {
        val a = fixture()
        val b = fixture()
        val first = ReaderSession(c, a)
        first.sync(a.account, null)
        assertEquals(2, first.observe(a.account).first().feeds.size)
        val page = first.entries(a.account, RssQuery(limit = 1))
        assertEquals("001", page.items.single().id)
        assertEquals("002", first.entries(a.account, RssQuery(cursor = page.next, limit = 1)).items.single().id)
        assertEquals("001", first.entries(a.account, RssQuery(category = 9, search = "木栈道")).items.single().id)
        first.update(a.account, listOf(RssMutation("001", read = true, starred = true)))
        a.writer = { throw java.io.IOException("offline fixture") }
        assertTrue(runCatching { first.retry() }.isFailure)
        first.sync(a.account, null)
        first.assign(81, Kind.Social)
        first.section("001", Kind.Video)
        first.mark("001", Marker.Iris)
        first.openArticle("001")
        first.position("001", 506)
        first.vote("001", "湿地", true, 7)
        first.style(ReadingStyle(size = 23, font = 7, compact = true, paper = 2))
        first.stop()
        val second = ReaderSession(c, b)
        second.sync(b.account, null)
        val other = second.article("001")
        assertTrue(other.entry.unread)
        assertFalse(other.entry.starred || other.pending)
        assertNull(other.marker)
        assertNull(second.shelf.value.lastOpened)
        assertTrue(second.shelf.value.votes.isEmpty())
        assertEquals(ReadingStyle(), second.shelf.value.style)
        assertTrue(runCatching { second.update(a.account, listOf(RssMutation("001", read = true))) }.isFailure)
        assertTrue(runCatching { second.entries(a.account, RssQuery()) }.isFailure)
        assertEquals(0, second.retry())
        assertTrue(b.writes.isEmpty())
        second.stop()
        val restored = ReaderSession(c, a)
        restored.open()
        assertEquals("001", restored.shelf.value.lastOpened)
        val row = restored.article("001")
        assertTrue(row.pending && row.entry.starred && !row.entry.unread)
        assertEquals(a.story.content, row.entry.content)
        assertEquals(Kind.Social, restored.article("003").kind)
        assertEquals(Kind.Video, row.kind)
        assertEquals(506, row.position)
        assertEquals(Marker.Iris, row.marker)
        assertEquals(23, restored.shelf.value.style.size)
        assertEquals("湿地", restored.shelf.value.votes.single().focus)
        a.writer = { setOf("other") }
        assertTrue(runCatching { restored.retry() }.isFailure)
        assertTrue(restored.article("001").pending)
        a.writer = { it.ids }
        assertEquals(2, restored.retry())
        assertFalse(restored.article("001").pending)
        assertEquals(0, restored.retry())
        assertTrue(a.writes.all { it.targets == listOf(ArticleTarget("001", 81)) && it.value })
        restored.stop()
    }

    @Test fun readYouPagingAndUndoPreserveOnlyVerifiedTargets(): Unit = runBlocking {
        val remote = fixture()
        val session = ReaderSession(c, remote)
        val pages = mutableListOf<String?>()
        val query = RssQuery(feed = 81L, starredOnly = true, limit = 12)
        remote.page = { q ->
            require(q.feed == 81L && q.starredOnly)
            pages.add(q.cursor)
            val first = if (q.cursor == null) 0 else 12
            RssBatch(List(12) { remote.story.copy(id = "item-" + (first + it), starred = true) }, "007")
        }
        val seen = session.download(query, 4)
        assertEquals(listOf(null, "007"), pages)
        assertNull(seen.next)
        assertEquals(24, seen.items.size)
        session.update(remote.account, seen.items.map { RssMutation(it.id, read = true) })
        remote.writer = { if (remote.writes.size > 1) throw java.io.IOException("interrupted") else it.ids }
        assertTrue(runCatching { session.retry() }.isFailure)
        assertEquals(12, session.shelf.value.rows.count { it.pending })
        val one = session.shelf.value.rows.first { it.pending }.entry.id
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        remote.writer = { started.complete(Unit); release.await(); it.ids }
        val inFlight = async { session.retry(setOf(one)) }
        withTimeout(10_000) { started.await() }
        session.update(remote.account, listOf(RssMutation(one, read = false)))
        release.complete(Unit)
        assertEquals(1, inFlight.await())
        assertTrue(session.article(one).let { it.entry.unread && it.pending })
        assertEquals(1, session.retry(setOf(one)))
        assertFalse(remote.writes.last().value)
        assertEquals(setOf(one), remote.writes.last().ids)
        assertTrue(session.article(one).let { it.entry.unread && !it.pending })
        assertEquals(11, session.retry())
        assertEquals(0, session.retry())
        remote.page = { RssBatch(listOf(remote.story.copy(feed = 82L, starred = true)), null) }
        assertTrue(runCatching { session.download(query) }.isFailure)
        remote.page = { RssBatch(listOf(remote.story.copy(id = one, feed = 82L)), null) }
        assertTrue(runCatching { session.sync(remote.account, null) }.isFailure)
        assertEquals(81L, session.article(one).entry.feed)
        remote.writable = false
        assertTrue(runCatching { session.update(remote.account, listOf(RssMutation(one, read = true))) }.isFailure)
        session.stop()
    }

    @Test fun readYouStopDiscardsALatePageAndAnOldCloseCannotRemoveANewerPort(): Unit = runBlocking {
        val remote = fixture()
        val first = ReaderSession(c, remote)
        RssIntegration.install(c, first)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        remote.page = {
            started.complete(Unit)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
            RssBatch(remote.rows, null)
        }
        val request = async { first.sync(remote.account, null) }
        try {
            withTimeout(10_000) { started.await() }
            val readerTicket = RssRequests.reading.generation.value
            Part.RSS.change(c, false)
            assertTrue(RssRequests.reading.active(c, readerTicket))
            assertSame(first, RssIntegration.installed(c))
            Part.RSS.change(c, true)
            val maintenanceTicket = RssRequests.generation.value
            Part.READ_YOU.change(c, false)
            assertNull(RssIntegration.installed(c))
            assertTrue(RssRequests.active(c, maintenanceTicket))
            Part.READ_YOU.change(c, true)
            assertFalse(RssRequests.reading.active(c, readerTicket))
            release.complete(Unit)
            assertTrue(runCatching { request.await() }.exceptionOrNull() is CancellationException)
            val reopened = ReaderSession(c, remote)
            RssIntegration.install(c, reopened)
            RssIntegration.uninstall(first)
            assertSame(reopened, RssIntegration.installed(c))
            reopened.open()
            assertTrue(reopened.shelf.value.rows.isEmpty())
            remote.live = false
            assertTrue(runCatching { reopened.open() }.exceptionOrNull() is CancellationException)
        } finally {
            release.complete(Unit)
            request.cancelAndJoin()
            RssIntegration.stop()
            if (!Part.READ_YOU.enabled(c)) Part.READ_YOU.change(c, true)
            if (!Part.RSS.enabled(c)) Part.RSS.change(c, true)
        }
    }

    @Test fun readYouGatewayRejectsMismatchedRowsAcksAndUnsafeImports() {
        val owner = "a".repeat(64)
        val batch = FlagBatch(Flag.Star, true, listOf(ArticleTarget("001", 81), ArticleTarget("002", 82)))
        val json = JSONObject().put("account", owner)
        for (invalid in listOf("[]", """["001"]""", """["001","001"]""", """["001","003"]""",
            """[1,"002"]""", """["001","002","003"]""")) {
            json.put("accepted", org.json.JSONArray(invalid))
            assertTrue(runCatching { acceptedFlags(json, owner, batch) }.isFailure)
        }
        json.put("accepted", org.json.JSONArray("""["002","001"]"""))
        assertEquals(batch.ids, acceptedFlags(json, owner, batch))
        assertTrue(runCatching { acceptedFlags(json, "b".repeat(64), batch) }.isFailure)
        val item = JSONObject("""{"id":"001","feed":81,"title":"合成标题","unread":true,"starred":false,
            "link":"javascript:bad()","content":"<p>内容</p>"}""")
        json.put("feed", 81L).put("items", org.json.JSONArray().put(item))
        val query = RssQuery(feed = 81L, limit = 12)
        assertEquals("", decodeInbox(json, owner, query).items.single().link)
        assertNull(decodeInbox(json, owner, query).items.single().thumbnail)
        assertNull(decodeInbox(json, owner, query).items.single().sourceIcon)
        item.put("sourceIcon", "https://reader.invalid/f.php?h=q2-Yx7_xo4s&t=1700000000")
            .put("thumbnail", "https://media.invalid/sun.jpg?utm_medium=ignore")
        val coverOnly = decodeInbox(json, owner, query).items.single()
        assertEquals("https://reader.invalid/f.php?h=q2-Yx7_xo4s&t=1700000000", coverOnly.sourceIcon)
        assertEquals("https://media.invalid/sun.jpg", coverOnly.thumbnail)
        assertEquals(coverOnly.thumbnail, articleBlocks(coverOnly, null, false).first().figure?.url)
        val localPicture = "litz-rss:" + "c0".repeat(32)
        item.put("thumbnail", localPicture).put("sourceIcon", localPicture)
        val paired = decodeInbox(json, owner, query).items.single()
        assertEquals(localPicture, paired.sourceIcon)
        assertEquals(localPicture, paired.thumbnail)
        assertEquals(localPicture, articleBlocks(paired, null, false, gateway = true).first().figure?.url)
        assertTrue(articleBlocks(paired, null, false).none { it.figure != null })
        item.put("sourceIcon", "https://internal.local/info")
            .put("thumbnail", "https://media.invalid/private?token=fixture")
        assertNull(decodeInbox(json, owner, query).items.single().sourceIcon)
        assertNull(decodeInbox(json, owner, query).items.single().thumbnail)
        item.put("content", "<p>起点</p><figure></figure><p>途经</p><figure></figure><p>终点</p>")
        item.put("images", org.json.JSONArray()
            .put(JSONObject().put("src", "https://user@media.invalid/hidden"))
            .put(JSONObject().put("src", "https://media.invalid/river").put("alt", "河岸 <script>"))
            .put(JSONObject().put("src", "https://media.invalid/unmatched")))
        val illustrated = decodeInbox(json, owner, query).items.single()
        assertEquals("https://media.invalid/river", illustrated.thumbnail)
        val blocks = readerText(illustrated.content.orEmpty(), true)
        assertEquals(listOf("body", "body", "figure", "body"), blocks.map { it.role })
        assertEquals("河岸 <script>", blocks[2].figure?.label)
        assertEquals(illustrated.thumbnail, blocks[2].figure?.url)
        assertFalse(illustrated.content.orEmpty().contains("hidden"))
        assertFalse(illustrated.content.orEmpty().contains("unmatched"))
        assertTrue(runCatching { decodeInbox(json, owner, query.copy(feed = null)) }.isFailure)
        val many = org.json.JSONArray()
        for (n in 1..34) many.put(JSONObject().put("src",
            if (n == 2) "https://user@media.invalid/bad" else "https://media.invalid/$n.jpg"))
        item.put("images", many).put("content", "<figure></figure>".repeat(34) + "<p>结尾</p>")
        val cached = decodeInbox(json, owner, query).items.single().content.orEmpty()
        assertEquals(31, Regex("<figure ").findAll(cached).count())
        assertTrue("/17.jpg" in cached && "/32.jpg" in cached && "/33.jpg" !in cached && "结尾" in cached)
        item.put("content", "<figure></figure>".repeat(34) + "文".repeat(95350) + "<p>结尾</p>")
        val large = decodeInbox(json, owner, query).items.single().content.orEmpty()
        assertTrue(large.length <= 96000 && large.endsWith("<p>结尾</p>"))
        assertTrue(runCatching { decodeInbox(json, "other", query) }.isFailure)
        item.put("feed", 82L)
        assertTrue(runCatching { decodeInbox(json, owner, query) }.isFailure)
        item.put("feed", 81L).put("id", 1)
        assertTrue(runCatching { decodeInbox(json, owner, query) }.isFailure)
        val marker = JSONObject("""{
            "readingTextFontSize":24,"readingTextLineHeight":1.8,"readingFonts":7,
            "swipeStartAction":0,"swipeEndAction":2,"markOnOpen":true,
            "password":"fixture","server":"https://test.invalid","recommend":false}""")
        val prefs = ReadingStyle(gap = 9).importDisplay(marker)
        assertEquals(24, prefs.size)
        assertEquals(9, prefs.gap)
        assertEquals(SwipeAction.None, prefs.left)
        assertEquals(SwipeAction.Star, prefs.right)
        assertTrue(prefs.markOnOpen)
        assertFalse(ReadingStyle(gap = 9, markOnOpen = false).importDisplay(marker).markOnOpen)
        assertTrue(prefs.recommend)
        assertFalse(prefs.encode().contains("fixture"))
        assertEquals(prefs, savedStyle(prefs.encode()))
        assertFalse(savedStyle("""{"flowArticleListImage":false}""").autoImages)
        assertTrue(ReadingStyle().markOnOpen)
        assertTrue(savedStyle(null).markOnOpen)
        assertTrue(savedStyle("""{"flowArticleListImage":false}""").markOnOpen)
        assertFalse(savedStyle("""{"flowArticleListImage":true,"markOnOpen":false}""").markOnOpen)
        val privacy = prefs.copy(autoFull = false, autoImages = false)
        assertEquals(privacy, savedStyle(privacy.encode()))
        val external = privacy.importDisplay(JSONObject(
            """{"flowArticleListImage":true,"autoImages":true,"autoFull":true}"""))
        assertFalse(external.autoImages || external.autoFull)
        val feed = FeedDocument.parse("""{"version":"https://jsonfeed.org/version/1.1",
            "home_page_url":"https://news.invalid/home","items":[{"id":"scene","title":"日出",
            "attachments":[{"mime_type":"audio/mpeg","url":"/audio"},{"mime_type":"image/jpeg","url":"/sky.jpg"}]}]}""",
            ReaderSource("合成相册", "https://images.invalid/feed", id = 12)).rows.single()
        assertEquals("https://news.invalid/favicon.ico", feed.sourceIcon)
        assertEquals("https://images.invalid/sky.jpg", feed.thumbnail)
        assertTrue(runCatching { prefs.importDisplay(JSONObject("""{"token":"fixture"}""")) }.isFailure)
    }

    @Test fun readYouDirectLoginChecksOriginsAndNeverSendsADeviceKey(): Unit = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        var foreign = false
        var image = "<img src='private' width='1'>"
        var alternate = ""
        val send: suspend (okhttp3.Request) -> String = { request ->
            requests.add(request)
            check(request.url.isHttps && request.url.host == "rss.invalid")
            val url = request.url.encodedPath
            if (url.endsWith("ClientLogin")) {
                assertNull(request.header("Authorization"))
                assertEquals("POST", request.method)
                assertEquals("Passwd", (request.body as okhttp3.FormBody).name(1))
                "Auth=fixture-session\n"
            } else {
                assertEquals("GoogleLogin auth=fixture-session", request.header("Authorization"))
                when {
                    url.endsWith("subscription/list") -> """{"subscriptions":[{"id":"feed/81","title":"河岸",
                      "iconUrl":"https://images.invalid/river.png",
                      "categories":[{"label":"自然笔记"}]}]}"""
                    url.contains("stream/contents/") -> {
                        assertEquals("003", request.url.queryParameter("c"))
                        assertEquals("user/-/state/com.google/starred", request.url.queryParameter("it"))
                        """{"items":[{"id":"001","origin":{"streamId":"feed/81"},"title":"观察",
                           "categories":["user/-/state/com.google/starred"],$alternate
                           "summary":{"content":"<h2>河边</h2><p hidden>隐藏</p><script>bad</script>$image"},
                           "alternate":[{"href":"https://rss.invalid/example"}]}],"continuation":"004"}"""
                    }
                    url.contains("stream/items/contents") -> {
                        val feed = if (foreign) 82 else 81
                        """{"items":[{"id":"001","origin":{"streamId":"feed/$feed"}}]}"""
                    }
                    url.endsWith("/token") -> "fixture-token"
                    url.endsWith("edit-tag") -> "OK"
                    else -> error("Unexpected endpoint")
                }
            }
        }
        val login = DirectReader.connect("https://rss.invalid", "reader", "fixture", { true }, send)
        val remote = DirectReader(login, { true }, send)
        val rows = remote.fetch(RssQuery(starredOnly = true, cursor = "003", limit = 12), remote.directory())
        assertEquals("004", rows.next)
        assertEquals("<h2>河边</h2>", rows.items.single().content)
        assertEquals("https://images.invalid/river.png", rows.items.single().sourceIcon)
        assertNull(rows.items.single().thumbnail)
        image = "<img src='private'>"
        val illustrated = remote.fetch(RssQuery(starredOnly = true, cursor = "003", limit = 12), remote.directory())
            .items.single()
        assertEquals("https://rss.invalid/private", illustrated.thumbnail)
        val body = illustrated.content.orEmpty()
        assertEquals("<h2>河边</h2>", body.substringBefore("<figure"))
        assertFalse(body.contains("<img") || body.contains("hidden") || body.contains("script"))
        val blocks = readerText(body, true)
        assertEquals(listOf("h2", "figure"), blocks.map { it.role })
        assertEquals(illustrated.thumbnail, blocks.last().figure?.url)
        assertTrue(requests.none { it.url.encodedPath == "/private" })
        image = ""
        alternate = """"content":{"content":"<p>更长的合成正文，记录下河岸的风景。</p>"},
            "enclosure":[{"type":"video/mp4","href":"/movie"},{"type":"image/jpeg","href":"/cover"}],"""
        val richer = remote.fetch(RssQuery(starredOnly = true, cursor = "003", limit = 12), remote.directory())
            .items.single()
        assertEquals("https://rss.invalid/cover", richer.thumbnail)
        assertEquals("更长的合成正文，记录下河岸的风景。", richer.summary)
        assertFalse(requests.any { it.url.encodedPath == "/cover" })
        val batch = FlagBatch(Flag.Star, false, listOf(ArticleTarget("001", 81L)))
        foreign = true
        assertTrue(runCatching { remote.submit(batch) }.isFailure)
        assertFalse(requests.any { it.url.encodedPath.endsWith("edit-tag") })
        foreign = false
        assertEquals(setOf("001"), remote.submit(batch))
        val form = requests.last().body as okhttp3.FormBody
        assertEquals(listOf("i", "r", "T"), List(form.size) { form.name(it) })
        assertEquals(listOf("001", "user/-/state/com.google/starred", "fixture-token"),
            List(form.size) { form.value(it) })
        assertTrue(requests.none { it.url.toString().contains("fixture") })
    }

    @Test fun readYouLocalImportRefreshAndReopenKeepFlagsAndDoNotExposePrivateFeedUrls(): Unit = runBlocking {
        val login = DirectReader.connect("", java.util.UUID.randomUUID().toString(), "", { true },
            { error("A local account must never log in") }, ReaderService.Local)
        libraries.add(login.id)
        val source = ReaderSource("清晨", "https://local.invalid/feed?synthetic=private", "摄影",
            notify = true, fullContent = true)
        var title = "河边的早晨"
        val requests = mutableListOf<okhttp3.Request>()
        val remote = DeviceReader(c, login, { true }) { request ->
            requests.add(request)
            """{"version":"https://jsonfeed.org/version/1.1","title":"清晨","items":[
              {"id":"first","title":"$title","date_published":"2026-12-01T12:30:00Z",
               "url":"https://local.invalid/first","content_html":"<h2>观察</h2><p>合成正文</p>"}]}"""
        }
        val first = ReaderSession(c, remote)
        val file = java.io.File(c.noBackupFilesDir, "rss-sources-" + login.id + ".bin")
        try {
            assertEquals(1, first.subscribe(listOf(source, source)))
            assertEquals(0, first.subscribe(listOf(source)))
            assertTrue(requests.isEmpty())
            assertFalse(file.readBytes().decodeToString().contains("synthetic=private"))
            val id = first.download(RssQuery(limit = 12)).items.single().id
            assertTrue(requests.single().headers.size == 0)
            assertEquals(source.address, requests.single().url.toString())
            val feed = first.article(id).entry.feed
            val manual = ReaderPlan(minutes = 17, intervals = mapOf(feed to 0))
            assertTrue(first.download(RssQuery(limit = 12), automatic = ReaderSyncScope(manual, 17)).items.isEmpty())
            assertEquals(1, requests.size)
            first.position(id, 780)
            first.mark(id, Marker.Iris)
            first.update(login.id, listOf(RssMutation(id, read = true, starred = true)))
            assertFalse(first.article(id).pending)
            first.saveRule(feed, Kind.Video, site.litzs.pulse.rss.SourceRule(ReaderPriority.Quiet, notify = true))
            val separate = ReaderPlan(intervals = mapOf(feed to 37))
            repeat(2) {
                assertEquals(id, first.download(RssQuery(limit = 12),
                    automatic = ReaderSyncScope(separate, 37)).items.single().id)
            }
            // The legacy local priority delay still applies when a source inherits the default.
            first.download(RssQuery(limit = 12), automatic = ReaderSyncScope(ReaderPlan(minutes = 17), 17))
            assertEquals(3, requests.size)
            first.profile(ReaderProfile("示例读者", "晨间笔记"))
            title = "河边的早晨 · 修订"
            assertEquals(1, first.refreshBodies(feed))
            first.stop()
            val reopened = ReaderSession(c, remote)
            reopened.open()
            val saved = reopened.article(id)
            assertEquals(title, saved.entry.title)
            assertEquals(780, saved.position)
            assertEquals(Marker.Iris, saved.marker)
            assertEquals(Kind.Video, saved.kind)
            assertEquals(ReaderPriority.Quiet, reopened.shelf.value.rules[feed]?.priority)
            assertEquals("示例读者", reopened.shelf.value.profile.nickname)
            reopened.download(RssQuery(limit = 12))
            assertTrue(reopened.article(id).entry.let { !it.unread && it.starred })
            reopened.clearRead()
            assertTrue(reopened.article(id).entry.starred)
            val row = reopened.sources().single()
            reopened.edit(row, row.copy(folder = "图册"))
            val moved = reopened.sources().single()
            assertEquals("图册", moved.folder)
            assertTrue(runCatching { reopened.edit(row, null) }.isFailure)
            reopened.edit(moved, null)
            assertTrue(reopened.sources().isEmpty())
            assertTrue(reopened.article(id).entry.starred)
            reopened.stop()
        } finally {
            first.stop()
            android.util.AtomicFile(file).delete()
            LocalSecret(c, "rss-feeds-" + login.id.take(40)).save(null)
        }
    }

    @Test fun readYouFeverVerifiesFeedBeforeMarkingAndFiltersIdsAcrossPages(): Unit = runBlocking {
        var altered = true
        var auth = 1
        val changes = mutableListOf<String>()
        val send: suspend (okhttp3.Request) -> String = { request ->
            assertEquals("POST", request.method)
            assertNull(request.header("Authorization"))
            assertFalse(request.url.toString().contains("api_key"))
            val form = request.body as okhttp3.FormBody
            assertEquals("api_key", form.name(0))
            assertTrue(form.value(0).matches(Regex("[0-9a-f]{32}")))
            val names = request.url.queryParameterNames
            val data = when {
                "groups" in names -> """{"groups":[{"id":3,"title":"摄影"}],
                  "feeds_groups":[{"group_id":3,"feed_ids":"11"}]}"""
                "feeds" in names -> """{"feeds":[{"id":11,"title":"早报","url":"https://source.invalid/rss"}]}"""
                "saved_item_ids" in names -> """{"saved_item_ids":"6,5,8"}"""
                "items" in names -> {
                    val id = request.url.queryParameter("with_ids")!!.toLong()
                    val feed = if (altered) 12 else 11
                    """{"items":[{"id":$id,"feed_id":$feed,"title":"示例","is_read":0,"is_saved":1}]}"""
                }
                "mark" in names -> {
                    changes.add(request.url.queryParameter("as").orEmpty() + request.url.queryParameter("id"))
                    "{}"
                }
                else -> error("Unexpected Fever operation")
            }
            JSONObject(data).put("auth", auth).toString()
        }
        val login = DirectReader.connect("https://fever.invalid/api", "reader", "fixture", { true }, send,
            ReaderService.Fever)
        val reader = FeverReader(login, { true }, send)
        assertFalse(reader.editable)
        val directory = reader.directory()
        assertEquals("摄影", directory.categories.single().title)
        val batch = FlagBatch(Flag.Read, true, listOf(ArticleTarget("8", 11)))
        assertTrue(runCatching { reader.submit(batch) }.isFailure)
        assertTrue(changes.isEmpty())
        altered = false
        val q = RssQuery(starredOnly = true, limit = 1)
        val first = reader.fetch(q, directory)
        assertEquals("8", first.items.single().id)
        assertEquals("6", reader.fetch(q.copy(cursor = first.next), directory).items.single().id)
        assertEquals(batch.ids, reader.submit(batch))
        assertEquals(listOf("read8"), changes)
        auth = 0
        assertTrue(runCatching { reader.directory() }.isFailure)
    }

    @Test fun readYouGoogleReaderPreservesOpaqueStreamsAndOnlyEditsVerifiedSources(): Unit = runBlocking {
        val requests = mutableListOf<okhttp3.FormBody>()
        val stream = "feed/https://source.invalid/rss"
        val login = ReaderLogin("https://reader.invalid/api", "one", "fixture", ReaderService.Google)
        val reader = DirectReader(login, { true }) { request ->
            assertEquals("reader.invalid", request.url.host)
            when {
                request.url.encodedPath.endsWith("subscription/list") ->
                    """{"subscriptions":[{"id":"$stream","title":"示例","categories":[{"id":"user/-/label/A","label":"A"}]}]}"""
                request.url.encodedPath.endsWith("subscription/edit") -> {
                    requests.add(request.body as okhttp3.FormBody)
                    "OK"
                }
                request.url.encodedPath.endsWith("token") -> "fixture"
                request.url.encodedPath.contains("stream/contents/") -> {
                    assertEquals("a&b/3", request.url.queryParameter("c"))
                    """{"items":[{"id":"opaque","origin":{"streamId":"$stream"},"title":"观察"}]}"""
                }
                else -> error("Unexpected Reader operation")
            }
        }
        val source = reader.sources().single()
        assertEquals(sourceId(login.id, stream), source.id)
        assertEquals("https://source.invalid/rss", source.address)
        val query = RssQuery(feed = source.id, cursor = "a&b/3", limit = 12)
        assertEquals("opaque", reader.fetch(query, reader.directory()).items.single().id)
        assertTrue(runCatching { reader.edit(source.copy(title = "过期"), null) }.isFailure)
        assertTrue(requests.isEmpty())
        reader.edit(source, source.copy(title = "新示例", folder = "B"))
        val edit = requests.single()
        assertEquals("edit", edit.value(1))
        assertEquals(stream, edit.value(2))
        assertEquals("user/-/label/B", edit.value(4))
        assertEquals("user/-/label/A", edit.value(5))
    }

    @Test fun readYouCompanionRequestsAreExplicitAndDoNotTransmitReadingHistory(): Unit = runBlocking {
        val login = ReaderLogin(freshEndpoint("https://source.invalid/rss"), "test", "fixture")
        val calls = mutableListOf<String>()
        var supported = false
        val companion = ReaderCompanion(login) { request ->
            val path = request.url.encodedPath.substringAfter("/reader-v1/")
            calls.add(path)
            if (path == "capabilities") {
                assertNull(request.header("Authorization"))
                if (supported) """{"reader":1}""" else "{}"
            } else {
                assertEquals("GoogleLogin auth=fixture", request.header("Authorization"))
                when (path) {
                    "profile" -> """{"feeds":{"feed/11":{"kind":"video","priority":"urgent"}},
                        "rankSources":["feed/11","12","not-allowed"],"applied":true}"""
                    "brief" -> {
                        val writer = okio.Buffer()
                        checkNotNull(request.body).writeTo(writer)
                        val data = JSONObject(writer.readUtf8())
                        assertEquals(2, data.length())
                        assertEquals("reader3", data.getString("format"))
                        assertEquals(0, data.getJSONObject("scores").length())
                        """{"at":123,"stale":true,"items":[{"link":"javascript:alert()","title":"隐藏"},
                          {"link":"https://example.invalid/story","title":"公开示例"}]}"""
                    }
                    else -> error("Unexpected companion operation")
                }
            }
        }
        assertTrue(calls.isEmpty())
        assertTrue(runCatching { companion.topics() }.isFailure)
        assertEquals(listOf("capabilities"), calls)
        supported = true
        val topics = companion.topics()
        assertEquals(setOf("feed/11"), topics.rankSources)
        assertEquals(Kind.Video to ReaderPriority.Urgent, topics.rules[11L])
        val story = fixture().story
        val vote = InterestEngine.vote(login.id, story, "", "不发送的说明", true, 7, System.currentTimeMillis())
        val result = companion.generate(ReaderShelf(votes = listOf(vote)), false)
        assertTrue(result.stale)
        assertEquals("公开示例", result.items.single().title)
        assertEquals(listOf("capabilities", "capabilities", "profile", "capabilities", "brief"), calls)
    }

    @Test fun readYouPortableStyleAndPublisherRequestsExcludeSecretsAndBackgroundActions(): Unit = runBlocking {
        val style = ReadingStyle(size = 22, align = 3, markOnOpen = true, markOnScroll = true, readSpeed = 1.3f)
        val input = JSONObject(style.encode()).put("secret", "fixture")
        val typeOnly = portableStyle(input, setOf(ReaderGroup.Type))
        assertFalse(typeOnly.has("markOnOpen") || typeOnly.has("markOnScroll") || typeOnly.has("secret"))
        assertFalse(typeOnly.has("initialPage"))
        assertEquals(22, ReadingStyle().importDisplay(typeOnly).size)
        assertEquals(3, ReadingStyle().importDisplay(typeOnly).align)
        assertEquals(style, savedStyle(style.encode()))
        val fromRelease = JSONObject("""{"flowArticleListDescription":2,"flowArticleListReadStatusIndicator":0,
            "readingSubheadAlign":2,"readingTitleUpperCase":true,"pullToLoadNextFeed":2,
            "pullToSwitchArticle":false,"markAsReadOnScroll":true,"readingBoldCharacters":true}""")
        val imported = ReadingStyle().importDisplay(fromRelease)
        assertEquals(0, imported.readIndicator)
        assertTrue(imported.longSummary && imported.titleUppercase && imported.focusWords)
        assertEquals(2, imported.subheadAlign)
        assertEquals(2, imported.nextSource)
        assertFalse(imported.swipeNext || imported.markOnScroll)
        assertEquals(imported, savedStyle(imported.encode()))
        val legacy = ReadingStyle().importDisplay(JSONObject("""{"flowArticleListReadIndicator":false,
            "flowArticleListDesc":0}"""))
        assertTrue(legacy.compact)
        assertEquals(2, legacy.readIndicator)
        val calls = mutableListOf<okhttp3.Request>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            calls.add(chain.request())
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("fixture").body("article".toResponseBody()).build()
        }.build()
        val generation = RssRequests.reading.generation.value
        val url = "https://source.invalid/story"
        val result = RssRequests.publisher(c, generation, url, transport = client)
        assertEquals("article", result.decodeToString())
        assertEquals(0, calls.single().headers.size)
        assertTrue(runCatching { RssRequests.publisher(c, generation, url, true, client) }.isFailure)
        for (address in listOf("http://source.invalid", "https://user@source.invalid"))
            assertTrue(runCatching { RssRequests.publisher(c, generation, address, transport = client) }.isFailure)
        assertEquals(2, calls.size)
        assertTrue(runCatching { RssRequests.articleResource(c, generation, url, false, client) }.isFailure)
        assertTrue(runCatching { RssRequests.articleResource(c, generation, url, true, client) }.isFailure)
        for (unsafe in listOf("https://127.1/post", "https://internal.local/path", url + "?access_token=test"))
            assertTrue(runCatching { RssRequests.articleResource(c, generation, unsafe, false, client) }.isFailure)
        assertEquals(4, calls.size)
        val redirects = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            calls.add(chain.request())
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location", "https://internal.local/path")
                .body("".toResponseBody("text/html".toMediaType())).build()
        }.build()
        assertTrue(runCatching { RssRequests.articleResource(c, generation, url, false, redirects) }.isFailure)
        assertEquals(5, calls.size)
        assertTrue(calls.all { it.headers.size == 0 && it.url.host == "source.invalid" })
    }

    @Test fun readYouSyncSettingsSaveTheChosenMinutesAndPerSourceExceptionsTogether() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = fixture()
        val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
        val editing = mutableStateOf(true)
        fun choose(node: SemanticsNodeInteraction) {
            node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            ui.waitForIdle()
        }
        fun option(label: String) = choose(ui.onNode(hasText(label) and isSelectable()))
        fun setValue(value: String) {
            ui.onNodeWithTag("rss-period-value").performTextReplacement(value)
            ui.waitForIdle()
        }
        try {
            ReaderSchedule.changed(c, source.account)
            runBlocking {
                val seed = ReaderSession(c, source)
                seed.sync(source.account, null)
                seed.stop()
            }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) {
                        if (editing.value) RssReaderHost(null, null, start = ReaderStart.Sync) { editing.value = false }
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-default-period").fetchSemanticsNodes().isNotEmpty() }
            choose(ui.onNodeWithTag("rss-default-period"))
            option("按间隔")
            setValue("14")
            ui.onNodeWithText("使用此间隔").assertIsNotEnabled()
            setValue("47")
            choose(ui.onNodeWithText("使用此间隔"))
            choose(ui.onNodeWithTag("rss-source-periods"))
            ui.onNodeWithTag("rss-period-search").performTextReplacement("自然")
            ui.onNodeWithTag("rss-period-82").assertDoesNotExist()
            choose(ui.onNodeWithTag("rss-period-81"))
            option("按间隔")
            option("天")
            setValue("9")
            choose(ui.onNodeWithText("使用此间隔"))
            ui.onNodeWithTag("rss-period-search").performTextClearance()
            choose(ui.onNodeWithTag("rss-period-82"))
            option("仅手动")
            choose(ui.onNodeWithText("使用此间隔"))
            choose(ui.onNodeWithText("返回并继续设置"))
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, source.account))
            choose(ui.onNodeWithText("保存同步设置"))
            ui.waitUntil(12_000) { !editing.value }
            assertEquals(ReaderPlan(minutes = 47, intervals = mapOf(81L to 9 * 1440, 82L to 0)),
                ReaderSchedule.plan(c, source.account))
            assertTrue(source.writes.isEmpty())
        } finally {
            ReaderSchedule.save(c, source.account, ReaderPlan())
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun readYouRemoteRefreshDefaultsRecoverMissingRevisionAndRespectManualAccounts() {
        val prefs = c.getSharedPreferences("rss-reader-clock", 0)
        val accounts = ReaderAccounts.load(c)
        val remote = ReaderLogin(freshEndpoint("https://reader.invalid/rss"), java.util.UUID.randomUUID().toString(), "fixture")
        val local = ReaderLogin("device", java.util.UUID.randomUUID().toString(), "local", ReaderService.Local)
        val phone = c.getSharedPreferences("refresh", 0)
        val previousGlobal = phone.getInt("global-minutes", -1)
        val wm = WorkManager.getInstance(c)
        fun jobs() = wm.getWorkInfosForUniqueWork("rss-reader-periodic").get(10, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }.map { it.id }
        fun select(login: ReaderLogin) {
            ReaderAccounts().withLogin(login).save(c, RssRequests.reading.generation.value)
        }
        try {
            phone.edit().remove("global-minutes").apply()
            select(remote)
            assertEquals(ReaderPlan(minutes = 30), ReaderSchedule.plan(c, remote.id))
            ui.waitUntil(10_000) { jobs().size == 1 }
            val original = jobs().single()
            val previous = prefs.getString("revision", null)
            prefs.edit().remove("revision").apply()
            ReaderSchedule.reconcile(c)
            ui.waitUntil(10_000) { jobs().singleOrNull()?.let { it != original } == true }
            val restored = prefs.getString("revision", null)
            assertFalse(restored.isNullOrBlank())
            assertNotEquals(previous, restored)
            ReaderSchedule.reconcile(c)
            assertEquals(restored, prefs.getString("revision", null))
            ReaderSchedule.save(c, remote.id, ReaderPlan())
            select(local)
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, local.id))
            select(remote)
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, remote.id))
            ui.waitUntil(10_000) { jobs().isEmpty() }
            val custom = ReaderPlan(minutes = 47, wifi = false, charging = true, intervals = mapOf(81L to 0))
            ReaderSchedule.save(c, remote.id, custom)
            select(local)
            select(remote)
            assertEquals(custom, ReaderSchedule.plan(c, remote.id))

            // First use and returning accounts inherit only if no custom plan was saved.
            val fresh = ReaderLogin(freshEndpoint("https://reader.invalid/new"), java.util.UUID.randomUUID().toString(), "fixture")
            phone.edit().putInt("global-minutes", 0).apply()
            select(fresh)
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, fresh.id))
            ui.waitUntil(10_000) { jobs().isEmpty() }
            phone.edit().putInt("global-minutes", 43).apply()
            select(local)
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, local.id))
            select(fresh)
            assertEquals(ReaderPlan(minutes = 43), ReaderSchedule.plan(c, fresh.id))
            select(remote)
            assertEquals(custom, ReaderSchedule.plan(c, remote.id))
        } finally {
            val restore = phone.edit()
            if (previousGlobal < 0) restore.remove("global-minutes") else restore.putInt("global-minutes", previousGlobal)
            restore.apply()
            accounts.save(c, RssRequests.reading.generation.value)
        }
    }

    @Test fun readYouPeriodicRefreshUsesLiveSessionWithoutResettingItsPagesOrClosingIt(): Unit = runBlocking {
        val prefs = c.getSharedPreferences("rss-reader-clock", 0)
        val previous = prefs.getString("selected", null)
        val source = fixture()
        val query = RssQuery(limit = 12)
        val feeds = CopyOnWriteArrayList<Long?>()
        val entered = CompletableDeferred<Unit>()
        try {
            ReaderSchedule.changed(c, source.account)
            // The session must be created after the account epoch changes.
            val active = ReaderSession(c, source)
            RssIntegration.install(c, active)
            try {
                source.page = { RssBatch(listOf(source.story), "004") }
                active.download(query)
                source.page = { q ->
                    feeds.add(q.feed)
                    RssBatch(source.rows.filter { q.feed == null || it.feed == q.feed }, null)
                }
                ReaderSchedule.save(c, source.account, ReaderPlan(minutes = 30))
                val revision = checkNotNull(prefs.getString("revision", null))
                ReaderSchedule.run(c, revision, 30)
                assertEquals(3, active.shelf.value.rows.size)
                assertEquals("004", active.shelf.value.pages[query.pageKey])
                assertTrue(ReaderSchedule.report(c, source.account).contains("同步完成"))
                val partial = ReaderPlan(minutes = 47, intervals = mapOf(82L to 0))
                ReaderSchedule.save(c, source.account, partial)
                val latest = checkNotNull(prefs.getString("revision", null))
                ReaderSchedule.run(c, revision, 30)
                ReaderSchedule.run(c, latest, 47)
                assertEquals(listOf(null, 81L), feeds)
                source.page = { entered.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                val tick = launch(Dispatchers.IO) { ReaderSchedule.run(c, latest, 47) }
                withTimeout(10_000) { entered.await() }
                ReaderSchedule.save(c, source.account, ReaderPlan())
                withTimeout(10_000) { tick.join() }
                assertSame(active, RssIntegration.installed(c))
                assertEquals("001", active.article("001").entry.id)
                assertTrue(source.writes.isEmpty())
            } finally {
                RssIntegration.uninstall(active)
            }
        } finally {
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun readYouChannelDraftSelectsOnlyOneFeedAndKeepsGlobalAlertsOffUntilChosen() {
        val source = fixture()
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
        fun choose(tag: String) {
            ui.waitUntil(10_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
            ui.waitForIdle()
        }
        fun press(label: String) {
            ui.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
            ui.waitForIdle()
        }
        try {
            ReaderSchedule.changed(c, source.account)
            runBlocking {
                val seed = ReaderSession(c, source)
                seed.sync(source.account, null)
                seed.saveRule(81, null, site.litzs.pulse.rss.SourceRule(fullContent = true))
                seed.stop()
            }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) { RssReaderHost(null, null) {} }
                }
            }
            ui.waitUntil(10_000) {
                ui.onAllNodes(hasTestTag("rss-options") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            choose("rss-options")
            choose("rss-refresh-alerts")
            ui.onNodeWithTag("rss-alert-records").assertExists()
            ui.onNodeWithText("只记录实际处理结果", substring = true).assertDoesNotExist()
            choose("rss-source-alerts")
            ui.onNodeWithTag("rss-period-search").performTextReplacement("自然")
            ui.onNodeWithTag("rss-alert-82").assertDoesNotExist()
            choose("rss-alert-81")
            press("接收提醒")
            ui.onNodeWithTag("reader-source-alert-records").assertExists()
            ui.onNodeWithText("只记录实际处理结果", substring = true).assertDoesNotExist()
            ui.onNode(hasText("同步后立即") and isSelectable()).assertIsSelected()
            ui.onNode(hasText("每天定时") and isSelectable()).assertExists()
            press("仅此频道每 30 分钟刷新")
            press("返回频道列表")
            press("返回并继续设置")
            val active = RssIntegration.installed(c) as ReaderSession
            assertFalse(active.shelf.value.rules.getValue(81L).notify)
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, source.account))
            press("保存同步设置")
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("rss-source-alerts").fetchSemanticsNodes().isEmpty() }
            assertEquals(ReaderPlan(intervals = mapOf(81L to 30)), ReaderSchedule.plan(c, source.account))
            assertTrue(active.shelf.value.rules.getValue(81L).notify)
            assertTrue(active.shelf.value.rules.getValue(81L).fullContent)
            assertFalse(active.shelf.value.rules[82L]?.notify == true)
            assertTrue(source.writes.isEmpty())
        } finally {
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun readYouScheduledSourcesLeaveManualRowsAndPaginationAlone(): Unit = runBlocking {
        val source = fixture()
        val reader = ReaderSession(c, source)
        val query = RssQuery(limit = 12)
        val requests = mutableListOf<Long?>()
        val plan = ReaderPlan(minutes = 47, onStart = true, intervals = mapOf(81L to 19, 82L to 0))
        try {
            reader.open()
            source.page = { RssBatch(emptyList(), "004") }
            reader.download(query)
            source.page = { q ->
                requests.add(q.feed)
                RssBatch(source.rows.filter { q.feed == null || q.feed == it.feed }, null)
            }
            reader.download(query, automatic = ReaderSyncScope(plan, 47))
            assertTrue(requests.isEmpty())
            reader.download(query, automatic = ReaderSyncScope(plan, 19))
            reader.download(query, automatic = ReaderSyncScope(plan))
            assertEquals(listOf(81L, 81L), requests)
            val shelf = reader.shelf.value
            assertEquals("004", shelf.pages[query.pageKey])
            assertEquals(setOf("001", "003"), shelf.rows.mapTo(hashSetOf()) { it.entry.id })
            assertEquals(setOf(81L, 82L), shelf.directory.feeds.mapTo(hashSetOf()) { it.id })
            reader.download(query.copy(feed = 82L))
            assertEquals(82L, requests.last())
            assertEquals("002", reader.article("002").entry.id)
            assertTrue(source.writes.isEmpty())
        } finally {
            reader.stop()
        }
    }

    @Test fun readYouCardAndPeriodicJobFollowTheSelectedAccountAndPart(): Unit = runBlocking {
        val source = fixture()
        val other = fixture()
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val wm = WorkManager.getInstance(c)
        fun jobs() = wm.getWorkInfosForUniqueWork("rss-reader-periodic").get(10, TimeUnit.SECONDS)
            .count { !it.state.isFinished && "part-READ_YOU" in it.tags && "part-RSS" !in it.tags }
        fun extraJobs() = wm.getWorkInfosByTag("rss-reader-cadence").get(10, TimeUnit.SECONDS)
            .count { !it.state.isFinished && "part-READ_YOU" in it.tags && "part-RSS" !in it.tags }
        try {
            ReaderSchedule.changed(c, source.account)
            val session = ReaderSession(c, source)
            session.open()
            session.sync(source.account, null)
            assertEquals(0, ReaderSchedule.plan(c, source.account).minutes)
            ReaderCards.save(c, session, ReaderFace(enabled = true))
            assertFalse(ReaderCards.content(c, 150).second.contains(source.story.title))
            val wideCfg = android.content.res.Configuration(c.resources.configuration).apply { fontScale = 1f }
            val wideCtx = c.createConfigurationContext(wideCfg)
            fun previewView(ctx: android.content.Context, w: Int, h: Int): android.view.ViewGroup =
                ReaderCards.preview(ctx, w, h)
                    .apply(ctx, android.widget.FrameLayout(ctx)) as android.view.ViewGroup
            fun texts(view: android.view.View): List<String> = buildList {
                if (view is android.widget.TextView) add(view.text.toString())
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) addAll(texts(view.getChildAt(i)))
            }
            val privateWide = previewView(wideCtx, 320, 140)
            val privateMessage = privateWide.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.inbox_message)
            assertEquals("打开最新文章", privateMessage.text.toString())
            assertTrue(texts(privateWide).none { it.contains(source.story.title) })
            assertTrue(texts(privateWide).none { it.contains("河岸观察") })
            ReaderCards.save(c, session, ReaderFace(enabled = true, titles = true, source = 81))
            assertEquals(source.story.title, ReaderCards.content(c, 150).second)
            val wide = previewView(wideCtx, 320, 140)
            val wideTexts = texts(wide)
            assertTrue(wideTexts.any { it.contains(source.story.title) })
            assertTrue(wideTexts.any { it.contains("河岸观察") })
            assertTrue(wideTexts.none { it.contains("未读 1 / 1") })
            assertTrue(wideTexts.none { it.contains("来源 河岸观察、") })
            val compactCfg = android.content.res.Configuration(c.resources.configuration).apply { fontScale = 1.7f }
            val compactCtx = c.createConfigurationContext(compactCfg)
            val compactRoot = ReaderCards.preview(compactCtx, 132, 72)
                .apply(compactCtx, android.widget.FrameLayout(compactCtx)) as android.view.ViewGroup
            val compactTitle = compactRoot.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.inbox_title)
            assertEquals(source.story.title, compactTitle.text.toString())
            assertEquals(1, compactTitle.maxLines)
            assertEquals(android.view.View.VISIBLE, compactTitle.visibility)
            assertTrue(compactRoot.hasOnClickListeners())
            val compactLines = compactRoot.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.inbox_lines)
            assertEquals(android.view.View.GONE, compactLines.visibility)
            assertTrue(compactLines.text.isEmpty())
            assertTrue(compactRoot.contentDescription?.contains(source.story.title) == true)

            // The shelf has a flattened heading but no inline HTML. Only a user-selected
            // excerpt card may look up the matching cached article or saved full text.
            val cached = source.story.copy(
                link = "https://example.invalid/river",
                summary = "Community Unconfirmed",
                content = "<h2>Community</h2><h2>Unconfirmed</h2><p>缓存里的潮汐记录。</p>",
            )
            session.relayTransaction(true) { replaceBody(cached) }
            assertNull(session.shelf.value.rows.first { it.entry.id == cached.id }.entry.content)
            assertTrue(ReaderCards.currentLines(c).single().excerpt.isEmpty())
            val showBody = ReaderFace(enabled = true, titles = true, source = 81, excerpts = true)
            ReaderCards.save(c, session, showBody)
            ui.waitUntil(5_000) { ReaderCards.currentLines(c).single().excerpt == "缓存里的潮汐记录。" }
            val cachedToken = ReaderCards.currentLines(c).single().token
            assertEquals(cached.id, ReaderCards.claimTarget(c, cachedToken))
            assertTrue(session.article(cached.id).entry.unread)
            session.relayTransaction(true) {
                replaceBody(cached.copy(content = "<h2>Community</h2><h2>Unconfirmed</h2>"))
                cacheText(cached.id, cached.link, ReaderContent("<p>离线全文里的潮汐记录。</p>", "", emptyList(), false))
            }
            ui.waitUntil(5_000) { ReaderCards.currentLines(c).single().excerpt == "离线全文里的潮汐记录。" }
            assertEquals(cachedToken, ReaderCards.currentLines(c).single().token)
            session.clearText(cached.id)
            ui.waitUntil(5_000) { ReaderCards.currentLines(c).single().excerpt.isEmpty() }
            ReaderIntents.lock(source.account).withLock {
                ReaderCards.save(c, session, showBody)
                ReaderCards.save(c, session, showBody.copy(excerpts = false))
            }
            assertTrue(ReaderCards.currentLines(c).single().excerpt.isEmpty())
            assertTrue(source.writes.isEmpty())
            val prefs = c.getSharedPreferences("rss-reader-clock", 0)
            ReaderSchedule.save(c, source.account, ReaderPlan(minutes = 30))
            assertEquals(30, prefs.getInt("minutes." + source.account, -1))
            assertFalse(prefs.contains("period." + source.account))
            val plan = ReaderPlan(minutes = 30, charging = true, onStart = true,
                intervals = mapOf(81L to 17, 82L to 17))
            ReaderSchedule.save(c, source.account, plan)
            assertEquals(0, prefs.getInt("minutes." + source.account, -1))
            assertFalse(prefs.getBoolean("open." + source.account, true))
            assertEquals(plan, ReaderSchedule.plan(c, source.account))
            ui.waitUntil(10_000) { jobs() == 1 && extraJobs() == 1 }
            val retired = c.getSharedPreferences("rss-reader-clock", 0).getString("revision", null)!!
            Part.RSS.change(c, false)
            assertEquals(1, jobs())
            assertEquals(1, extraJobs())
            assertEquals(source.story.title, ReaderCards.content(c, 150).second)
            Part.READ_YOU.change(c, false)
            ui.waitUntil(10_000) { jobs() == 0 && extraJobs() == 0 }
            assertEquals("RSS 已停用", ReaderCards.content(c, 150).first)
            Part.RSS.change(c, true)
            assertEquals(0, jobs())
            Part.READ_YOU.change(c, true)
            ui.waitUntil(10_000) { jobs() == 1 && extraJobs() == 1 }
            assertNotEquals(retired, c.getSharedPreferences("rss-reader-clock", 0).getString("revision", null))
            ReaderSchedule.run(c, retired)
            assertTrue(ReaderSchedule.report(c, source.account).isEmpty())
            ReaderSchedule.changed(c, other.account)
            ui.waitUntil(10_000) { jobs() == 0 && extraJobs() == 0 }
            assertFalse(ReaderCards.content(c, 150).second.contains(source.story.title))
            ReaderCards.publish(c, source.account, session.shelf.value)
            assertFalse(ReaderCards.content(c, 150).second.contains(source.story.title))
            assertTrue(runCatching { session.open() }.exceptionOrNull() is CancellationException)
            assertEquals(ReaderPlan(), ReaderSchedule.plan(c, other.account))
            ReaderSchedule.run(c, retired)
            assertTrue(ReaderSchedule.report(c, other.account).isEmpty())
            assertEquals(plan, ReaderSchedule.plan(c, source.account))
            session.stop()
        } finally {
            if (!Part.RSS.enabled(c)) Part.RSS.change(c, true)
            if (!Part.READ_YOU.enabled(c)) Part.READ_YOU.change(c, true)
            ReaderSchedule.changed(c, source.account)
            ReaderSchedule.save(c, source.account, ReaderPlan())
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun readYouImagesAndAutomaticTextStayPrivateOfflineAndPerAccount(): Unit = runBlocking {
        val source = fixture()
        val other = fixture()
        val url = "https://images.invalid/lake.jpg"
        val story = source.story.copy(link = "https://news.invalid/wetland?utm_source=reader",
            content = "<p>简短的导语</p>", thumbnail = url, sourceIcon = "https://images.invalid/river.png")
        source.page = { RssBatch(listOf(story), null) }
        other.page = { RssBatch(listOf(story), null) }
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val client = offlineResources(calls)
        val reader = ReaderSession(c, source, client)
        reader.sync(source.account, null)
        val initial = reader.shelf.value.style
        reader.style(initial.copy(autoFull = false, autoImages = false))
        assertNull(reader.fetchText(story.id, story.link, automatic = true))
        assertTrue(runCatching { reader.image(url, 420, automatic = true) }.exceptionOrNull() is CancellationException)
        assertTrue(calls.isEmpty())
        reader.style(initial)
        val list = async { reader.image(url, 420, automatic = true) }
        val page = async { reader.image(url, 1800, automatic = true) }
        assertTrue(list.await().width in 3..420)
        assertEquals(760, page.await().width)
        assertEquals(1, calls.size)
        val full = checkNotNull(reader.fetchText(story.id, story.link, automatic = true))
        assertTrue(full.html.contains("第一缕晨光"))
        assertNull(calls.last().url.query)
        assertEquals(story.content, reader.article(story.id).entry.content)
        assertEquals(story.sourceIcon, reader.shelf.value.rows.single().entry.sourceIcon)
        assertTrue(reader.page(story.id).automatic)
        assertNull(reader.fetchText(story.id, story.link, automatic = true))
        assertEquals(2, calls.size)
        reader.stop()

        val offline = okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline") }.build()
        val reopened = ReaderSession(c, source, offline)
        reopened.open()
        assertEquals(760, reopened.image(url, 1800, automatic = true).width)
        assertEquals(full.html, reopened.page(story.id).saved?.html)
        assertTrue(runCatching { reopened.fetchText(story.id, story.link, automatic = false) }.isFailure)
        assertEquals(full.html, reopened.page(story.id).saved?.html)
        reopened.clearText(story.id)
        assertTrue(reopened.page(story.id).dismissed)
        assertNull(reopened.fetchText(story.id, story.link, automatic = true))
        reopened.stop()

        val second = ReaderSession(c, other, client)
        second.sync(other.account, null)
        assertNull(second.page(story.id).saved)
        assertFalse(second.page(story.id).dismissed)
        assertEquals(760, second.image(url, 1800, automatic = true).width)
        assertEquals(3, calls.size)
        assertTrue(calls.all { it.method == "GET" && it.headers.size == 0 })
        for (address in listOf("litz-rss:" + "a".repeat(64), "https://localhost/path", "https://example.invalid/token/key",
            "https://user@news.invalid/path", "https://images.invalid/pixel.gif", "http://news.invalid/path"))
            assertTrue(runCatching { second.image(address, 420, automatic = false) }.isFailure)
        assertEquals(3, calls.size)
        second.stop()
    }

    @Test fun readYouSlowImageAndTextNeverOverwriteNewContentOrSurviveStop(): Unit = runBlocking {
        val source = fixture()
        val story = source.story.copy(link = "https://news.invalid/wetland", content = "<p>先读订阅内容</p>")
        source.page = { RssBatch(listOf(story), null) }
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val started = CompletableDeferred<Unit>()
        val loading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val resources = offlineResources(calls) { request ->
            if (request.url.host == "images.invalid") loading.complete(Unit) else started.complete(Unit)
            if (!release.await(15, TimeUnit.SECONDS)) throw java.io.IOException("Timed out")
        }
        val first = ReaderSession(c, source, resources)
        first.sync(source.account, null)
        val saved = async { first.fetchText(story.id, story.link, automatic = true) }
        val picture = async { first.image("https://images.invalid/lake.jpg", 420, automatic = true) }
        try {
            withTimeout(10_000) { started.await(); loading.await() }
            assertEquals(story.content, first.article(story.id).entry.content)
            val fresh = story.copy(content = "<p>同步得到了较新的订阅内容</p>")
            source.page = { RssBatch(listOf(fresh), null) }
            first.sync(source.account, null)
            first.style(first.shelf.value.style.copy(autoImages = false))
            release.countDown()
            assertTrue(runCatching { saved.await() }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { picture.await() }.exceptionOrNull() is CancellationException)
            assertNull(first.fullText(story.id))
            assertEquals(fresh.content, first.article(story.id).entry.content)
            val folder = java.io.File(c.cacheDir, "rss-media/" + source.account)
            assertTrue(folder.listFiles().isNullOrEmpty())
        } finally {
            release.countDown()
            first.stop()
            saved.cancelAndJoin()
            picture.cancelAndJoin()
        }

        val late = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val next = ReaderSession(c, source, offlineResources(calls) {
            late.complete(Unit)
            if (!unblock.await(15, TimeUnit.SECONDS)) throw java.io.IOException("Timed out")
        })
        next.open()
        RssIntegration.install(c, next)
        val lateText = async { next.fetchText(story.id, story.link, automatic = true) }
        try {
            withTimeout(10_000) { late.await() }
            Part.READ_YOU.change(c, false)
            unblock.countDown()
            assertTrue(runCatching { lateText.await() }.exceptionOrNull() is CancellationException)
            assertNull(RssIntegration.installed(c))
            Part.READ_YOU.change(c, true)
            val restored = ReaderSession(c, source, resources)
            restored.open()
            assertNull(restored.fullText(story.id))
            assertFalse(restored.shelf.value.style.autoImages)
            restored.stop()
        } finally {
            unblock.countDown()
            lateText.cancelAndJoin()
            RssIntegration.stop()
            if (!Part.READ_YOU.enabled(c)) Part.READ_YOU.change(c, true)
        }
    }

    @Test fun timedAlertsRecheckUnreadSourceAndLocalOptInBeforeDelivery() {
        val source = fixture()
        val entry = source.story.copy(unread = true)
        val directory = runBlocking { source.directory() }
        val file = readerDatabase(c, source.account)
        val rule = site.litzs.pulse.rss.SourceRule(ReaderPriority.Urgent, notify = true,
            reminders = setOf(480, 1200))
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val store = site.litzs.pulse.rss.ReaderStore(db, source.account)
            store.saveSources(directory)
            store.accept(RssQuery(), RssBatch(listOf(entry), null), System.currentTimeMillis())
            store.rule(entry.feed, rule)
            assertEquals(rule, store.shelf(System.currentTimeMillis()).rules[entry.feed])
            assertEquals(entry.id, store.waitingNotices().single().id)
            assertEquals(false, store.noticeRead(entry.feed, entry.id))
            assertEquals(true, store.noticeSourceActive(entry.feed))
            store.rule(entry.feed, rule.copy(notify = false))
            assertTrue(store.waitingNotices().isEmpty())
            store.rule(entry.feed, rule.copy(reminders = emptySet()))
            assertTrue(store.waitingNotices().isEmpty())
            store.rule(entry.feed, rule)
            store.saveSources(directory.copy(feeds = directory.feeds.map { it.copy(disabled = true) }))
            assertTrue(store.waitingNotices().isEmpty())
            assertEquals(false, store.noticeSourceActive(entry.feed))
            store.saveSources(directory)
            assertEquals(1, store.waitingNotices().size)
            assertEquals(true, store.noticeSourceActive(entry.feed))
            assertNull("missing source row is unknown, not disabled", store.noticeSourceActive(entry.feed + 100_000L))
            store.acknowledge(FlagBatch(Flag.Read, true, listOf(ArticleTarget(entry.id, entry.feed))))
            assertTrue(store.waitingNotices().isEmpty())
            assertEquals(true, store.noticeRead(entry.feed, entry.id))
        }
    }

    @Test fun readYouDownloadedFullTextStaysSeparateAndIsInvalidatedByAChangedLink() {
        val source = fixture()
        val entry = source.story.copy(link = "https://source.invalid/a", author = "合成编辑")
        val directory = runBlocking { source.directory() }
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(readerDatabase(c, source.account), null)
        db.use {
            val store = site.litzs.pulse.rss.ReaderStore(it, source.account)
            store.saveSources(directory)
            store.accept(RssQuery(), RssBatch(listOf(entry), null), System.currentTimeMillis())
            val full = readerContent("<article>提取到的内容<img src='/photo'></article>", entry.link, true)
            store.cacheText(entry.id, entry.link, full)
            assertEquals("合成编辑", store.openArticle(entry.id).entry.author)
            assertEquals(entry.id, store.shelf(System.currentTimeMillis()).lastOpened)
            assertEquals(listOf("https://source.invalid/photo"), store.fullText(entry.id)!!.images)
            assertEquals(entry.content, store.article(entry.id).entry.content)
            store.replaceBody(entry.copy(link = "https://source.invalid/b"))
            assertNull(store.fullText(entry.id))
            assertTrue(runCatching { store.cacheText(entry.id, entry.link, full) }.isFailure)
            store.clearText(entry.id)
            assertEquals(entry.content, store.article(entry.id).entry.content)
            val change = FlagBatch(Flag.Read, true, listOf(ArticleTarget(entry.id, entry.feed)))
            store.acknowledge(change)
            store.clearRead(true)
            assertTrue(store.query(RssQuery()).items.isEmpty())
            assertNull(store.shelf(System.currentTimeMillis()).lastOpened)
            assertEquals(0L, android.database.DatabaseUtils.longForQuery(it,
                "SELECT count(*) FROM meta WHERE key GLOB 'byline.*' OR key='last-opened'", null))
            store.accept(RssQuery(), RssBatch(listOf(entry), null), System.currentTimeMillis(), keepFlags = true)
            assertFalse(store.article(entry.id).entry.unread)
            store.acknowledge(change.copy(value = false))
            assertTrue(store.article(entry.id).entry.unread)
            store.cacheText(entry.id, entry.link, full)
            assertFalse(store.page(entry.id).automatic)
            val extras = List(33) { index -> entry.copy(id = "photo-" + index) }
            store.accept(RssQuery(), RssBatch(extras, null), System.currentTimeMillis())
            extras.forEach { row -> store.cacheText(row.id, row.link, full, automatic = true) }
            assertNotNull(store.fullText(entry.id))
            assertNull(store.fullText(extras.first().id))
            assertNull(store.query(RssQuery()).items.single { it.id == extras.first().id }.thumbnail)
            val newest = extras.last()
            assertTrue(store.page(newest.id).automatic)
            assertNull(store.page(newest.id).entry.thumbnail)
            assertEquals(full.images.single(), store.query(RssQuery()).items.single { it.id == newest.id }.thumbnail)
            assertFalse(store.replaceBody(newest))
            store.clearText(newest.id)
            assertTrue(store.page(newest.id).dismissed)
            assertNull(store.page(newest.id).saved)
            store.replaceBody(newest.copy(link = "https://source.invalid/changed"))
            assertFalse(store.page(newest.id).dismissed)
        }
    }

    @Test fun subscriptionOverviewPaginatesBeyondTheThirdProvider() {
        val items = List(11) { i -> Subscription("item-" + i,"服务 " + i,"",
            windows = listOf(QuotaWindow("周", 10.0 + i))) }
        ui.setContent { ChajianTheme { SubscriptionPages(items) } }
        ui.onNodeWithText("服务 0").assertIsDisplayed()
        repeat(8) {
            val next = ui.onNodeWithContentDescription("下一组订阅")
            if (ui.onAllNodes(hasContentDescription("下一组订阅") and isEnabled()).fetchSemanticsNodes().isEmpty()) return@repeat
            next.performClick()
            ui.waitForIdle()
        }
        ui.onNodeWithText("服务 10").assertIsDisplayed()
        ui.onNodeWithContentDescription("下一组订阅").assertIsNotEnabled()
        ui.onNodeWithContentDescription("上一组订阅").assertIsEnabled().performClick()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("下一组订阅").assertIsEnabled()
    }


    @Test fun unreadLegendAccountsForAllNinetyFiveItemsInTheGallery() {
        val groups = (1L..4L).map { FeedCategory(it, "分类 " + it) }
        val counts = listOf(1L to 32, 1L to 15, 2L to 28, 3L to 7, 3L to 4, 4L to 9)
        index.value = index.value.copy(categories = groups, feeds = counts.mapIndexed { i, (id, unread) ->
            Feed(i + 10L, "合成源 " + i, "", 0, false, id, unread)
        })
        val distribution = index.value.unreadDistribution()
        assertEquals(95L, distribution.total)
        assertEquals(listOf(47L, 28L, 11L, 9L), distribution.groups.map { it.count })
        open()
        ui.onNodeWithText("95").assertIsDisplayed()
        ui.onNodeWithText("其他 1 类").assertIsDisplayed()
        for (count in listOf("47", "28", "11", "9"))
            ui.onAllNodesWithText(count).onFirst().assertIsDisplayed()
        ui.runOnIdle { index.value = index.value.copy(feeds = index.value.feeds.map { it.copy(unread = null) }) }
        ui.onNodeWithText("6 个源未返回未读数").assertIsDisplayed()
        ui.onNodeWithText("其他 1 类").assertDoesNotExist()
        ui.onNodeWithText("所有已启用的源都已读完").assertDoesNotExist()
    }

    @Test fun sendsOnlyTheSelectedSourceGroupAndMove() {
        open()
        tap("异常")
        listItem("城市来信")
        ui.onNodeWithText("山海摄影").assertDoesNotExist()
        tap("抓取整组")
        assertTrue(actions.isEmpty())
        tap("确认抓取")
        assertEquals("category/9", actions.single().path)
        tap("城市来信")
        tap("现在抓取此源")
        tap("城市来信")
        tap("移动到其他分类")
        // The unread chart also shows the same category label.
        ui.onNode(hasText("视频专栏") and hasClickAction()).assertIsEnabled().performClick()
        ui.waitForIdle()
        assertEquals("move/81/17", actions.last().path)
        tap("城市来信")
        tap("暂停自动抓取")
        assertEquals(listOf("category/9", "81", "move/81/17", "pause/81"), actions.map { it.path })
    }

    @Test fun serviceFailureKeepsCachedSourcesReadOnly() {
        index.value = index.value.copy(feedUnavailable = true)
        open()
        tap("服务健康")
        ui.onNodeWithText("服务状态").assertIsDisplayed()
        ui.onNodeWithText("未就绪").assertExists()
        tap("订阅源")
        listItem("抓取全部")
        ui.onNodeWithText("抓取全部").assertIsNotEnabled()
        ui.onNodeWithContentDescription("添加视频订阅").assertDoesNotExist()
        listItem("城市来信")
        tap("城市来信")
        ui.onNodeWithText("现在抓取此源").assertIsNotEnabled()
        ui.onNodeWithText("修改名称").assertIsNotEnabled()
        ui.onNodeWithText("移动到其他分类").assertIsNotEnabled()
        assertTrue(actions.isEmpty())
    }

    @Test fun youtubeAndBilibiliUseTheChosenCategoryAndDiscardOldInput() {
        open()
        tap("视频订阅")
        listItem("山海摄影")
        ui.onNodeWithText("城市来信").assertDoesNotExist()
        val channel = "UC" + "a".repeat(22)
        val fields = ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        tap("新增视频频道")
        fields[0].performTextReplacement("https://example.org/channel/" + channel)
        ui.onNodeWithText("添加到 FreshRSS").assertIsNotEnabled()
        fields[0].performTextReplacement("https://www.youtube.com/channel/" + channel)
        fields[1].performTextReplacement(" 周末摄影 ")
        tap("周报")
        tap("添加到 FreshRSS")
        assertEquals("add/youtube/" + channel + "/9", actions.single().path)
        assertEquals("周末摄影", actions.single().title)
        tap("新增视频频道")
        fields[0].performTextReplacement(channel)
        fields[1].performTextReplacement("不能带到另一个平台")
        tap("哔哩哔哩")
        ui.onNodeWithText("添加到 FreshRSS").assertIsNotEnabled()
        fields[0].performTextReplacement("https://space.bilibili.com/123/video")
        tap("添加到 FreshRSS")
        assertEquals(2, actions.size)
        assertEquals("add/bili/123/17", actions.last().path)
        assertTrue(actions.last().title.isBlank())
    }

    @Test fun globalFetchNeedsConfirmationAndFilteredRetryOnlySendsSelectedIds() {
        index.value = index.value.copy(feeds = index.value.feeds +
            Feed(83, "旧视频", "", 2, true, 17) + Feed(84, "山谷小报", "", 2, false, 9))
        open()
        tap("异常")
        listItem("抓取全部")
        tap("抓取全部")
        ui.onNodeWithText("其中 1 个源不在当前列表", substring = true).assertExists()
        assertTrue(actions.isEmpty())
        tap("取消")
        assertTrue(actions.isEmpty())
        tap("重试异常源")
        ui.onNodeWithText("重试选中源（0）").assertIsNotEnabled()
        ui.onNode(hasText("城市来信") and hasAnyAncestor(isDialog())).performClick()
        tap("重试选中源（1）")
        assertEquals(listOf("81"), index.value.commands(actions.single()).map { it.path })
        tap("抓取全部")
        tap("确认抓取")
        assertEquals(listOf("selected", "all"), actions.map { it.path })
    }

    @Test fun cachedReadAndHealthDiagnosisNeverSubmitMutations() {
        var reads = 0
        index.value = index.value.copy(cached = true, syncedAt = 1_700_000_000L)
        open(reload = { reads++ })
        ui.onNodeWithText("上次同步", substring = true).assertExists()
        tap("重新读取订阅")
        assertEquals(1, reads)
        ui.runOnIdle {
            index.value = index.value.copy(feedUnavailable = true, problems = setOf("auth"),
                layers = listOf(ServiceLayer("freshrss", false, "auth", 0, "")))
        }
        tap("服务健康")
        ui.onNodeWithText("FreshRSS 登录失败", substring = true).assertExists()
        tap("重新诊断")
        assertEquals(2, reads)
        assertTrue(actions.isEmpty())
    }

    @Test fun categoryPickerKeepsEmptyFoldersAndRejectsDuplicateNames() {
        index.value = index.value.copy(account = "a".repeat(64), capabilities = setOf("renameCategory"),
            categories = index.value.categories + FeedCategory(23, "空文件夹", true))
        open()
        ui.onNodeWithContentDescription("管理分类").performClick()
        ui.onNodeWithText("空文件夹").assertIsDisplayed()
        ui.onNodeWithContentDescription("重命名分类 空文件夹").performClick()
        val field = ui.onNodeWithTag("rss-category-name")
        field.performTextReplacement("周报")
        ui.onNodeWithText("保存分类名称").assertIsNotEnabled()
        field.performTextReplacement("周末读物")
        tap("保存分类名称")
        assertEquals("rename-category/23", actions.single().path)
        assertEquals("周末读物", actions.single().title)
    }

    @Test fun nestedReaderWindowsFollowTheirOwnBackDispatcherBeforeRelease() {
        lateinit var list: OnBackPressedDispatcher
        lateinit var article: OnBackPressedDispatcher
        lateinit var listFrame: LayoutCoordinates
        lateinit var articleFrame: LayoutCoordinates
        var listCloses = 0
        var articleCloses = 0
        val reading = mutableStateOf(true)
        ui.setContent {
            ChajianTheme {
                LibrarySheet("最新文章", { listCloses++ }) {
                    val parent = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
                    SideEffect { list = parent.onBackPressedDispatcher }
                    Box(Modifier.fillMaxSize().onGloballyPositioned { listFrame = it })
                    if (reading.value) {
                        ReturnDialog({ articleCloses++; reading.value = false },
                            properties = DialogProperties(usePlatformDefaultWidth = false,
                                decorFitsSystemWindows = false)) {
                            val child = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
                            SideEffect { article = child.onBackPressedDispatcher }
                            Box(Modifier.fillMaxSize().onGloballyPositioned { articleFrame = it })
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.runOnIdle {
            assertNotSame(ui.activity.onBackPressedDispatcher, list)
            assertNotSame(list, article)
        }
        fun event(f: Float) = BackEventCompat(890f - f * 300f, 350f, f, BackEventCompat.EDGE_RIGHT,
            SystemClock.uptimeMillis())
        fun listOrigin() = ui.runOnIdle { listFrame.localToRoot(Offset.Zero) }
        fun articleOrigin() = ui.runOnIdle { articleFrame.localToRoot(Offset.Zero) }
        val base = listOrigin()
        val before = articleOrigin()
        ui.runOnIdle {
            article.dispatchOnBackStarted(event(0f))
            article.dispatchOnBackProgressed(event(.63f))
        }
        val dragged = articleOrigin()
        assertTrue(dragged.x < before.x && dragged.y > before.y)
        assertEquals(base, listOrigin())
        ui.runOnIdle { article.dispatchOnBackProgressed(event(.24f)) }
        val back = articleOrigin()
        assertTrue(back.x > dragged.x && back.x < before.x)
        ui.runOnIdle { article.dispatchOnBackCancelled() }
        assertEquals(before, articleOrigin())
        assertEquals(0, articleCloses)
        ui.runOnIdle {
            article.dispatchOnBackStarted(event(0f))
            article.dispatchOnBackProgressed(event(.68f))
            article.onBackPressed()
            assertEquals(1, articleCloses)
        }
        ui.waitForIdle()
        ui.onAllNodesWithTag("litz-back-dialog").assertCountEquals(1)
        assertEquals(base, listOrigin())
        assertEquals(0, listCloses)
        ui.runOnIdle {
            list.dispatchOnBackStarted(event(0f))
            list.dispatchOnBackProgressed(event(.56f))
        }
        assertTrue(listOrigin().y > base.y)
        ui.runOnIdle { list.dispatchOnBackCancelled() }
        assertEquals(base, listOrigin())
        assertEquals(0, listCloses)
        // Button / accessibility back requests can arrive with no gesture events.
        ui.runOnIdle { list.onBackPressed() }
        ui.waitForIdle()
        assertEquals(1, listCloses)
        assertEquals(1, articleCloses)
    }

    @Test fun articlePreviewRetriesSamePageReturnsFromTextAndIsReadOnly() {
        val calls = mutableListOf<RssQuery>()
        val feed = index.value.feeds.first { it.id == 81L }
        val source = ScopedPreview("fixture", 81, { true }) { query ->
            calls.add(query)
            if (calls.size == 2) throw java.net.SocketTimeoutException()
            val row = RssEntry("tag:post/001", 81, "春日漫游", "", 1234L, "从渡口出发。", true, true)
            val batch = if (query.cursor == null) RssBatch(listOf(row), "012")
                else RssBatch(listOf(row, row.copy(id = "tag:post/002", title = "沿江归来")), null)
            PreviewPage("fixture", 81, batch)
        }
        ui.setContent { ChajianTheme { RssPreviewSheet("fixture", feed, source) {} } }
        ui.waitForIdle()
        tap("春日漫游")
        ui.onAllNodesWithTag("litz-back-dialog").assertCountEquals(2)
        ui.onNodeWithContentDescription("返回文章列表").assertIsDisplayed().performClick()
        ui.waitForIdle()
        ui.onAllNodesWithTag("litz-back-dialog").assertCountEquals(1)
        tap("加载下一页")
        ui.onNodeWithText("春日漫游").assertExists()
        tap("重试读取这一页")
        ui.onNodeWithText("春日漫游").assertExists()
        ui.onNodeWithText("沿江归来").assertExists()
        assertEquals(listOf(null, "012", "012"), calls.map { it.cursor })
        tap("星标")
        assertTrue(calls.last().starredOnly)
        assertNull(calls.last().cursor)
        assertTrue(actions.isEmpty())
    }

    private fun closeSourcePanel() {
        ui.onNode(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).performClick()
        ui.waitForIdle()
    }

    @Test fun sourcePreviewStaysReadOnlyAndClosesOnAccountSwitch() {
        val owner = "a".repeat(64)
        val fixture = Pairing("https://test.invalid/pulse", "device-signature", "")
        val now = System.currentTimeMillis() / 1000
        index.value = index.value.copy(account = owner, syncedAt = now - 60,
            capabilities = setOf("preview", "move", "rename", "renameCategory", "youtube", "bili"),
            layers = listOf(ServiceLayer("freshrss", true, "healthy", 0, "")),
            categories = index.value.categories.map { it.copy(canRename = true) },
            feeds = index.value.feeds.map { it.copy(period = 0, errors = 0, newest = now - 600) })
        val inputs = mutableListOf<Long>()
        val factory: (android.content.Context, Pairing, FeedIndex, Long) -> RssEntrySource = { _, _, state, id ->
            ScopedPreview(checkNotNull(state.account), id, { index.value.account == state.account }) { query ->
                inputs.add(checkNotNull(query.feed))
                val row = RssEntry("tag:001", id, "河岸慢行，听见春天的第一班渡船", "", now - 600,
                    "清晨六点，老码头的木板还沾着水汽。第一班渡船靠岸，车铃声从窄巷传到堤坝。\n\n" +
                        "我们沿着河岸走到旧仓库。窗台上摆着几盆刚冒出新芽的薄荷，窗内的面包房已经亮灯了。", true, true)
                PreviewPage(owner, id, RssBatch(listOf(row,
                    row.copy(id = "tag:002", title = "桥下的周末书市", published = now - 7200,
                        summary = "一张长桌、两只木箱和一块手写招牌，撑起一间流动的旧书店。", starred = false),
                    row.copy(id = "tag:003", title = "从南门到公园的雨天路线", published = now - 86400,
                        summary = "沿途经过三处长廊，适合在小雨里走走。", unread = false, starred = false)), null))
            }
        }
        ui.runOnIdle { ui.activity.enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(0, 0)) }
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalRssPreview provides factory) {
                    Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
                        FeedsScreen(fixture, PulseUi(index = index.value), tab.intValue,
                            { tab.intValue = it }, {}, { error("Unexpected request") }, { actions.add(it) })
                    }
                }
            }
        }
        ui.waitForIdle()
        gallery("rss-desk")
        tap("服务健康")
        ui.onNodeWithText("阅读器接口响应正常").assertIsDisplayed()
        gallery("rss-health")
        tap("视频订阅")
        ui.onNodeWithText("新增视频频道").assertIsDisplayed()
        gallery("rss-video")
        tap("订阅源")
        listItem("城市来信")
        tap("城市来信")
        assertTrue(inputs.isEmpty())
        gallery("rss-source")
        ui.onNodeWithText("预览文章").performScrollTo().performClick()
        ui.waitForIdle()
        assertEquals(listOf(81L), inputs)
        gallery("rss-preview")
        tap("河岸慢行，听见春天的第一班渡船")
        ui.onNodeWithContentDescription("返回文章列表").assertIsDisplayed()
        gallery("rss-detail")
        ui.runOnIdle { index.value = index.value.copy(account = "b".repeat(64)) }
        ui.waitForIdle()
        ui.onNodeWithText("河岸慢行，听见春天的第一班渡船").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回文章列表").assertDoesNotExist()
        ui.onNodeWithText("预览文章").assertDoesNotExist()
        assertEquals(listOf(81L), inputs)
        assertTrue(actions.isEmpty())

        ui.runOnIdle { index.value = index.value.copy(account = owner) }
        ui.onNodeWithText("预览文章").assertDoesNotExist()
        listItem("城市来信")
        tap("城市来信")
        ui.onNodeWithText("预览文章").performScrollTo().performClick()
        tap("河岸慢行，听见春天的第一班渡船")
        ui.onNodeWithContentDescription("返回文章列表").performClick()
        ui.onNodeWithText("河岸慢行，听见春天的第一班渡船").assertIsDisplayed()
        closeSourcePanel()
        ui.onNode(hasText("城市来信") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("预览文章").performScrollTo().performClick()
        ui.onNodeWithText("河岸慢行，听见春天的第一班渡船").assertIsDisplayed()
        ui.runOnIdle { index.value = index.value.copy(cached = true) }
        ui.onNodeWithText("河岸慢行，听见春天的第一班渡船").assertDoesNotExist()
        ui.onNode(hasText("城市来信") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("预览文章").assertDoesNotExist()
        ui.runOnIdle { index.value = index.value.copy(cached = false) }
        ui.onNodeWithText("预览文章").performScrollTo().assertIsDisplayed()
        closeSourcePanel()
        ui.onNodeWithText("城市来信").assertIsDisplayed()
        assertEquals(listOf(81L, 81L, 81L), inputs)
        assertTrue(actions.isEmpty())
    }

    @Test fun failedVideoCanBeEditedWithTheSameNameAndDestination() {
        val channel = "UC" + "x".repeat(22)
        val old = FeedAction("add/youtube/" + channel + "/9", "添加视频源", "周末观影")
        open(state = { PulseUi(index = index.value, receipts = listOf(FeedReceipt(old, "频道已存在", FeedResult.FAILED))) })
        tap("重新编辑频道")
        ui.onNode(hasSetTextAction() and hasText(channel)).assertExists()
        ui.onNode(hasSetTextAction() and hasText("周末观影")).assertExists()
        assertTrue(actions.isEmpty())
        tap("添加到 FreshRSS")
        assertEquals(old, actions.single())
    }

    @Test fun disablingRssStopsPeriodicWorkAndKeepsTheChosenTab() {
        val plan = RefreshPlan.RSS
        val manager = WorkManager.getInstance(c)
        val saved = ModuleLayout.saved(c)
        val old = plan.minutes(c)
        val oldBackground = plan.rssOption(c, "background")
        val oldGrab = plan.rssOption(c, "grab")
        fun jobs() = manager.getWorkInfosForUniqueWork(plan.work).get(5, TimeUnit.SECONDS)
            .count { !it.state.isFinished }
        fun tabs() = ModuleLayout.visible(c, Part.active(c))
        check(Part.RSS.enabled(c) && RssIntegration.installed(c) == null)
        val chosen = ModuleLayout.change(ModuleLayout.defaults, 2, Destination.RSS)
        try {
            assertEquals(ModuleLayout.defaults, ModuleLayout.parse("BOOKS,BOOKS,UNKNOWN"))
            assertEquals(listOf(Destination.RSS, Destination.LIBRARY, Destination.BOOKS),
                ModuleLayout.change(chosen, 0, Destination.RSS))
            ModuleLayout.store(c, chosen)
            plan.setRss(c, 95, true, false)
            ui.waitUntil(10_000) { jobs() == 1 }
            assertTrue(Destination.RSS in tabs())
            val oldTicket = RssRequests.generation.value
            runBlocking { Part.RSS.change(c, false) }
            ui.waitUntil(10_000) { jobs() == 0 }
            assertFalse(Destination.RSS in tabs())
            assertNull(RssIntegration.current(c))
            assertFalse(RssRequests.active(c, oldTicket))
            assertEquals(chosen, ModuleLayout.saved(c))
            assertEquals(95, plan.minutes(c))
            runBlocking { Part.RSS.change(c, true) }
            assertFalse(RssRequests.active(c, oldTicket))
            assertTrue(RssRequests.active(c, RssRequests.generation.value))
            ui.waitUntil(10_000) { jobs() == 1 }
            assertTrue(Destination.RSS in tabs())
            assertFalse(plan.rssOption(c, "grab"))
            plan.setRss(c, 0, false, false)
            ui.waitUntil(10_000) { jobs() == 0 }
        } finally {
            if (!Part.RSS.enabled(c)) runBlocking { Part.RSS.change(c, true) }
            plan.setRss(c, old, oldBackground, oldGrab)
            ModuleLayout.store(c, saved)
        }
    }

    @Test fun disablingCancelsTheActualCallAndRejectsItAfterReenable(): Unit = runBlocking {
        val started = CompletableDeferred<okhttp3.Call>()
        val release = java.util.concurrent.CountDownLatch(1)
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.await(10, TimeUnit.SECONDS)
            // This interceptor terminates the call locally. Never proceed to DNS or the network.
            throw java.io.IOException("fixture")
        }.build()
        val ticket = RssRequests.generation.value
        val profile = Pairing("https://test.invalid/pulse", "device-signature", "")
        val request = async {
            RssRequests.call(c, profile, "/rss", ticket = ticket, transport = client)
        }
        try {
            val call = withTimeout(10_000) { started.await() }
            assertFalse(call.isCanceled())
            Part.RSS.change(c, false)
            assertTrue(call.isCanceled())
            Part.RSS.change(c, true)
            assertFalse(RssRequests.active(c, ticket))
            release.countDown()
            assertTrue(runCatching { request.await() }.exceptionOrNull() is CancellationException)
        } finally {
            release.countDown()
            request.cancelAndJoin()
            if (!Part.RSS.enabled(c)) Part.RSS.change(c, true)
        }
    }

    @Test fun staleAccountRejectionImmediatelyRetiresCachedAndOpenContent() {
        val store = c.getSharedPreferences("highlights", 0)
        val saved = store.getString("feed_state", null)
        val oldRss = store.getString(Part.RSS.name, null)
        val refresh = c.getSharedPreferences("refresh", 0)
        val oldGrab = refresh.getBoolean("rss_grab", false)
        val ticket = RssRequests.generation.value
        val fixture = Pairing("https://test.invalid/pulse", "device-signature", "")
        val error = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(409).message("fixture").body("""{"code":"rss_account"}""".toResponseBody()).build()
        }.build()
        try {
            store.edit().putString("feed_state", """{"feeds":[{"id":4,"title":"旧订阅"}]}""").apply()
            refresh.edit().putBoolean("rss_grab", true).apply()
            val cached = checkNotNull(PulseService.cachedFeeds(c))
            assertTrue(cached.belongsTo(c))
            val failure = runCatching { runBlocking {
                RssRequests.call(c, fixture, "/rss/preview", JSONObject(), ticket, transport = error)
            } }.exceptionOrNull()
            assertTrue(failure is PulseServiceError)
            assertFalse(RssRequests.active(c, ticket))
            assertFalse(cached.belongsTo(c))
            assertFalse(RefreshPlan.RSS.rssOption(c, "grab"))
            assertNull(PulseService.cachedFeeds(c))
            assertTrue(Highlights.get(c, Part.RSS).title.isBlank())
        } finally {
            store.edit().putString("feed_state", saved).putString(Part.RSS.name, oldRss).apply()
            refresh.edit().putBoolean("rss_grab", oldGrab).apply()
        }
    }

    private fun withTwoAccounts(test: (Feed, String, String) -> Unit) {
        val prefs = c.getSharedPreferences("feed-clocks-v1", 0)
        val base = SourceSchedule.scope()
        val first = "a".repeat(64)
        val second = "b".repeat(64)
        val feed = index.value.feeds.first { it.id == 81L }
        val plan = RefreshPlan.RSS
        val oldClock = plan.clock(c)
        val oldBg = plan.detached(c)
        val oldGrab = plan.rssOption(c, "grab")
        val highlights = c.getSharedPreferences("highlights", 0)
        val oldRss = highlights.getString(Part.RSS.name, null)
        val oldFeeds = highlights.getString("feed_state", null)
        val oldGateway = highlights.getString("reader_gateway", null)
        check(SourceSchedule.account(c) == null && SourceSchedule.all(c).isEmpty())
        try {
            test(feed, first, second)
        } finally {
            SourceSchedule.bind(c, second)
            SourceSchedule.save(c, feed, null, false, false)
            SourceSchedule.bind(c, first)
            SourceSchedule.save(c, feed, null, false, false)
            prefs.edit().remove("initial." + base).remove("owner." + base).apply()
            highlights.edit().putString(Part.RSS.name, oldRss).putString("feed_state", oldFeeds)
                .putString("reader_gateway", oldGateway).apply()
            plan.save(c, oldClock, oldBg, oldGrab)
        }
    }

    @Test fun pairedImagesUseOnlyTheActiveSignedGatewayAndRejectUnsafeReplies() {
        withTwoAccounts { feed, _, second ->
            val owner = readerScope("fixture", "paired-images", java.util.UUID.randomUUID().toString())
            SourceSchedule.bind(c, owner)
            val snapshot = index.value.copy(account = owner, route = SourceSchedule.scope(), capabilities = setOf("inbox"))
            val directory = RssSnapshot(snapshot.categories, snapshot.feeds, snapshot.syncedAt)
            val profile = Pairing("https://test.invalid/pulse", "device-signature", "")
            fun ref(n: Char) = "litz-rss:" + n.toString().repeat(64)
            val picture = ref('1')
            val icon = ref('2')
            val forged = ref('3')
            val row = JSONObject().put("id", "001").put("feed", feed.id).put("title", "日出" + forged)
                .put("summary", "河边" + forged).put("unread", true).put("starred", false)
                .put("link", forged).put("sourceIcon", icon).put("thumbnail", picture)
                .put("content", "<p>远山" + forged + "</p><figure></figure>" +
                    "<figure data-media='image' data-url='" + forged + "'></figure>")
                .put("images", org.json.JSONArray().put(JSONObject().put("src", picture).put("alt", "晨光" + forged)))
            val inbox = JSONObject().put("account", owner).put("feed", feed.id)
                .put("items", org.json.JSONArray().put(row)).toString()
            val signed = CopyOnWriteArrayList<okhttp3.Request>()
            val outside = CopyOnWriteArrayList<okhttp3.Request>()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val png = lake(false, true)
            fun payload(request: okhttp3.Request): JSONObject {
                val bytes = okio.Buffer()
                checkNotNull(request.body).writeTo(bytes)
                return JSONObject(bytes.readUtf8())
            }
            val transport = okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    signed.add(req)
                    val id = payload(req).optString("id").firstOrNull()
                    if (id == 'e') {
                        started.complete(Unit)
                        if (!release.await(15, TimeUnit.SECONDS)) throw java.io.IOException("Fixture timeout")
                    }
                    val status = when (id) {
                        '8' -> 401
                        '9' -> 404
                        'a' -> 302
                        'b' -> 206
                        else -> 200
                    }
                    val body = when {
                        req.url.encodedPath.endsWith("/rss/inbox") -> inbox.toResponseBody("application/json".toMediaType())
                        id == '6' -> png.toResponseBody("image/svg+xml".toMediaType())
                        id == '1' -> (png + ByteArray(2 * 1024 * 1024)).toResponseBody("image/png".toMediaType())
                        id == '7' -> (png + ByteArray(5 * 1024 * 1024)).toResponseBody("image/png".toMediaType())
                        id == '8' || id == '9' -> "".toResponseBody()
                        else -> png.toResponseBody("image/png".toMediaType())
                    }
                    okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(status).message("Fixture").body(body).apply {
                            if (status == 302) header("Location", "https://other.invalid/image")
                        }.build()
                }.build()
            val remote = GatewayReader(c, profile, snapshot, transport)
            libraries.add(remote.account)
            val unsigned = offlineResources(outside)
            val reader = ReaderSession(c, remote, unsigned)
            val query = RssQuery(feed = feed.id, limit = 12)
            try {
                runBlocking {
                    val batch = remote.fetch(query, directory)
                    val ticket = RssRequests.reading.generation.value
                    for (unsafe in listOf(forged, "https://news.invalid/" + forged)) {
                        assertTrue(runCatching { RssRequests.publisher(c, ticket, unsafe, true, unsigned) }.isFailure)
                        assertTrue(runCatching { RssRequests.articleResource(c, ticket, unsafe, false, unsigned) }.isFailure)
                    }
                    assertTrue(payload(signed.single()).getBoolean("includePrivateImages"))
                    assertEquals(32, payload(signed.single()).getInt("inlineImageLimit"))
                    android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(readerDatabase(c, remote.account), null).use {
                        val store = site.litzs.pulse.rss.ReaderStore(it, remote.account, gateway = true)
                        store.saveSources(directory)
                        store.accept(query, batch, System.currentTimeMillis())
                    }
                    reader.open()
                    val article = reader.page("001").entry
                    assertEquals("日出", article.title)
                    assertEquals("河边", article.summary)
                    assertEquals("", article.link)
                    assertEquals(icon, reader.shelf.value.rows.single().entry.sourceIcon)
                    assertEquals(picture, article.thumbnail)
                    val blocks = articleBlocks(article, null, true, gateway = true)
                    assertEquals(ReaderFigure("image", picture, "晨光"), blocks.mapNotNull { it.figure }.single())
                    assertFalse(blocks.flatMap { it.runs }.any { "litz-rss:" in it.text })
                    val initial = reader.shelf.value.style
                    reader.style(initial.copy(autoImages = false))
                    assertTrue(runCatching { reader.image(picture, 420, true) }.exceptionOrNull() is CancellationException)
                    assertTrue(runCatching { reader.image(picture + "0", 420, false) }.isFailure)
                    assertEquals(1, signed.size)
                    assertTrue(reader.image(picture, 420, false).width in 3..420)
                    reader.style(initial)
                    assertEquals(760, reader.image(picture, 1800, true).width)
                    assertTrue(reader.image(icon, 144, true).width in 3..144)
                    assertEquals(3, signed.size)
                    assertEquals(picture.removePrefix("litz-rss:"), payload(signed[1]).getString("id"))
                    assertEquals(icon.removePrefix("litz-rss:"), payload(signed[2]).getString("id"))
                    for (key in "6789ab") {
                        val failure = runCatching { reader.image(ref(key), 420, true) }.exceptionOrNull()
                        assertTrue(failure is PulseServiceError && "litz-rss:" !in failure.message.orEmpty())
                    }
                    assertEquals(9, signed.size)
                    val late = async { reader.image(ref('e'), 420, true) }
                    withTimeout(10_000) { started.await() }
                    SourceSchedule.bind(c, second)
                    release.countDown()
                    assertTrue(runCatching { late.await() }.exceptionOrNull() is CancellationException)
                    assertTrue(runCatching { reader.image(picture, 420, true) }.exceptionOrNull() is CancellationException)
                    assertEquals(10, signed.size)
                    assertTrue(outside.isEmpty())
                    assertTrue(signed.all { it.method == "POST" && !it.header("X-Pulse-Sig").isNullOrBlank() &&
                        payload(it).getString("account") == owner })
                    assertTrue(signed.drop(1).all { it.url.toString() == ServiceProfile.routes.edge + "/rss/image" &&
                        payload(it).length() == 2 && payload(it).getString("id").matches(Regex("[0-9a-f]{64}")) })
                    val files = java.io.File(c.cacheDir, "rss-media/" + remote.account)
                    assertEquals(2, files.listFiles().orEmpty().size)
                }
            } finally {
                release.countDown()
                reader.stop()
            }
        }
    }

    @Test fun gatewayReaderCanUseAnUpgradedCacheWhileMaintenanceSleepsButNeverAfterAnAccountChange() {
        withTwoAccounts { _, first, second ->
            val highlights = c.getSharedPreferences("highlights", 0)
            SourceSchedule.bind(c, first)
            val old = JSONObject().put("account", first).put("_route", SourceSchedule.scope())
                .put("feeds", org.json.JSONArray()).put("capabilities", org.json.JSONArray().put("inbox"))
            highlights.edit().remove("reader_gateway").putString("feed_state", old.toString()).apply()
            try {
                runBlocking { Part.RSS.change(c, false) }
                assertNull(PulseService.cachedFeeds(c))
                val snapshot = checkNotNull(PulseService.readerIndex(c))
                assertTrue(snapshot.readableBy(c))
                assertFalse(snapshot.belongsTo(c))
                val reader = GatewayReader(c, Pairing("https://test.invalid/pulse", "device-signature", ""), snapshot)
                assertTrue(reader.current())
                assertFalse(reader.writable)
                SourceSchedule.bind(c, second)
                assertFalse(reader.current())
                assertNull(PulseService.readerIndex(c))
                assertFalse(Part.RSS.enabled(c))
            } finally {
                runBlocking { Part.RSS.change(c, true) }
            }
        }
    }

    @Test fun accountSwitchIsolatesIdenticalSourceIdsAndRestoresFirstPlan() {
        withTwoAccounts { feed, first, second ->
            val base = SourceSchedule.scope()
            val plan = RefreshPlan.RSS
            SourceSchedule.save(c, feed, Schedule(95), true, false)
            val legacy = index.value.copy(session = RssRequests.generation.value, route = base)
            assertSame(legacy, legacy.forKnownAccount(null))
            SourceSchedule.bind(c, first)
            assertFalse(legacy.belongsTo(c))
            val unverified = legacy.forKnownAccount(first)
            assertTrue(unverified.feedUnavailable)
            assertTrue(unverified.feeds.isEmpty())
            assertFalse(unverified.supports("refresh"))
            assertFalse(unverified.allows(FeedAction("81", "重试")))
            assertTrue(legacy.copy(account = first).belongsTo(c))
            assertTrue(checkNotNull(SourceSchedule.find(c, 81)).grab)
            plan.setRss(c, 95, true, true)
            val ticket = RssRequests.generation.value
            SourceSchedule.bind(c, second)
            assertFalse(RssRequests.active(c, ticket))
            assertFalse(legacy.copy(account = first).belongsTo(c))
            assertFalse(plan.rssOption(c, "grab"))
            assertTrue(SourceSchedule.all(c).isEmpty())
            assertNull(SourceSchedule.find(c, 81))
            assertTrue(SourceSchedule.take(c, base, false, Long.MAX_VALUE).isEmpty())
            SourceSchedule.save(c, feed, Schedule(60), false, false)
            assertEquals(60, SourceSchedule.find(c, 81)?.clock?.minutes)
            SourceSchedule.bind(c, first)
            assertEquals(95, SourceSchedule.find(c, 81)?.clock?.minutes)
            assertEquals(1, SourceSchedule.all(c).size)
            assertTrue(checkNotNull(SourceSchedule.find(c, 81)).grab)
        }
    }

    private fun showAccount(owner: String, title: String) {
        SourceSchedule.bind(c, owner)
        val state = JSONObject().put("account", owner).put("_route", SourceSchedule.scope())
            .put("feeds", org.json.JSONArray().put(JSONObject().put("id", 81).put("title", title)))
        c.getSharedPreferences("highlights", 0).edit().putString("feed_state", state.toString()).apply()
    }

    // Keep the actual Compose click action. Dispatch it after binding but before the next frame.
    private fun pendingClick(node: SemanticsNodeInteraction): () -> Boolean =
        checkNotNull(node.assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    @Test fun staleFetchConfirmationCannotBeForwardedToANewAccount() {
        withTwoAccounts { _, first, second ->
            fun activate(owner: String) {
                showAccount(owner, "同编号的周报")
                index.value = index.value.copy(account = owner, session = RssRequests.generation.value,
                    route = SourceSchedule.scope())
            }
            activate(first)
            open()
            listItem("抓取全部")
            tap("抓取全部")
            val confirm = pendingClick(ui.onNodeWithText("确认抓取"))
            ui.runOnIdle {
                activate(second)
                assertTrue(confirm())
                assertTrue(actions.isEmpty())
            }
            ui.waitForIdle()
            ui.onNodeWithText("确认抓取").assertDoesNotExist()
            listItem("抓取全部")
            tap("抓取全部")
            tap("确认抓取")
            assertEquals(listOf("all"), actions.map { it.path })
        }
    }

    @Test fun queuedRefreshCannotAdoptANewSessionAfterSwitchingBack() {
        withTwoAccounts { _, first, second ->
            showAccount(first, "甲的周报")
            val origin = SourceSchedule.sessionKey(c)
            val calls = mutableListOf<Long>()
            runBlocking {
                withTimeout(5_000) {
                    SourceSchedule.withNetworkSession(c, origin) {
                        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
                            SourceSchedule.withNetworkSession(c, origin) { calls.add(it) }
                        }
                        assertTrue(waiting.isActive)
                        showAccount(second, "乙的周报")
                        showAccount(first, "甲的周报")
                    }
                }
                assertTrue(calls.isEmpty())
                SourceSchedule.withNetworkSession(c, SourceSchedule.sessionKey(c)) { calls.add(it) }
                assertEquals(listOf(RssRequests.generation.value), calls)
            }
        }
    }

    @Test fun switchDuringAggregationCannotRepopulateTheCard() {
        withTwoAccounts { feed, first, second ->
            showAccount(first, "甲的周报")
            // Change accounts on the first row read, after the initial ownership check.
            var switched = false
            val rows = object : AbstractList<Feed>() {
                override val size = 1
                override fun get(index: Int): Feed {
                    if (!switched) {
                        switched = true
                        showAccount(second, "乙的周报")
                    }
                    return feed
                }
            }
            val snapshot = index.value.copy(feeds = rows, account = first,
                session = RssRequests.generation.value, route = SourceSchedule.scope())
            Highlights.rss(c, snapshot)
            assertTrue(switched)
            assertEquals(second, SourceSchedule.account(c))
            assertTrue(Highlights.get(c, Part.RSS).title.isBlank())
            Highlights.rss(c, snapshot.copy(account = second, session = RssRequests.generation.value,
                feeds = listOf(feed.copy(title = "乙的周报"))))
            assertEquals("乙的周报", Highlights.get(c, Part.RSS).title)
        }
    }

    @Test fun stalePlanSaveAndBothRemovalButtonsCannotChangeTheSameIdOnAnotherAccount() {
        withTwoAccounts { feed, first, second ->
            showAccount(first, "甲的周报")
            SourceSchedule.save(c, feed, Schedule(95), true, false)
            val a = checkNotNull(SourceSchedule.find(c, feed.id))
            showAccount(second, "乙的周报")
            SourceSchedule.save(c, feed, Schedule(60), false, true)
            val b = checkNotNull(SourceSchedule.find(c, feed.id))
            showAccount(first, "甲的周报")
            ui.setContent { ChajianTheme { SourcePlanList() } }
            tap("单源刷新与提醒")
            tap("甲的周报")
            val remove = pendingClick(ui.onNodeWithText("移除单源计划，跟随订阅维护").performScrollTo())
            val save = pendingClick(ui.onNodeWithText("保存 · ", substring = true))
            ui.runOnIdle {
                showAccount(second, "乙的周报")
                assertTrue(save())
                assertEquals(b, SourceSchedule.find(c, feed.id))
                assertTrue(remove())
                assertEquals(b, SourceSchedule.find(c, feed.id))
            }
            ui.waitForIdle()
            ui.onNodeWithText("甲的周报").assertDoesNotExist()
            ui.onNodeWithText("单源计划").assertDoesNotExist()
            tap("单源刷新与提醒")
            ui.onNodeWithContentDescription("移除计划 乙的周报").performClick()
            val confirm = pendingClick(ui.onNodeWithText("移除"))
            ui.runOnIdle {
                showAccount(first, "甲的周报")
                assertTrue(confirm())
                assertEquals(a, SourceSchedule.find(c, feed.id))
                assertTrue(remove())
                assertEquals(a, SourceSchedule.find(c, feed.id))
            }
            ui.waitForIdle()
            ui.onNodeWithText("移除单源计划").assertDoesNotExist()
            tap("单源刷新与提醒")
            tap("甲的周报")
            ui.onNodeWithText("单源计划").assertIsDisplayed()
            ui.runOnIdle { showAccount(second, "乙的周报") }
            ui.waitForIdle()
            ui.onNodeWithText("单源计划").assertDoesNotExist()
            ui.onNodeWithText("甲的周报").assertDoesNotExist()
            assertEquals(b, SourceSchedule.find(c, feed.id))
            tap("单源刷新与提醒")
            ui.onNodeWithContentDescription("移除计划 乙的周报").performClick()
            ui.onNodeWithText("移除单源计划").assertIsDisplayed()
            ui.runOnIdle { showAccount(first, "甲的周报") }
            ui.waitForIdle()
            ui.onNodeWithText("移除单源计划").assertDoesNotExist()
            assertEquals(a, SourceSchedule.find(c, feed.id))
        }
    }

    @Test fun rssSwitchRetiresFullGrabDraftWithoutDismissingAnotherModulesEditor() {
        withTwoAccounts { _, first, second ->
            showAccount(first, "甲的周报")
            val plan = RefreshPlan.RSS
            plan.setRss(c, 95, true, true)
            val visible = mutableStateOf<RefreshPlan?>(plan)
            ui.setContent { ChajianTheme {
                visible.value?.let { which -> PlanEditor(which) { visible.value = null } }
            } }
            val oldSave = pendingClick(ui.onNodeWithText("保存 · ", substring = true))
            ui.runOnIdle {
                showAccount(second, "乙的周报")
                assertTrue(oldSave())
                assertFalse(plan.rssOption(c, "grab"))
            }
            ui.waitForIdle()
            ui.onNodeWithText("RSS 刷新计划").assertDoesNotExist()
            ui.runOnIdle { visible.value = plan }
            ui.onNodeWithText("RSS 刷新计划").assertIsDisplayed()
            ui.runOnIdle { showAccount(first, "甲的周报") }
            ui.waitForIdle()
            ui.onNodeWithText("RSS 刷新计划").assertDoesNotExist()
            ui.runOnIdle { assertNull(visible.value) }
            ui.runOnIdle { visible.value = RefreshPlan.DEVICES }
            ui.onNodeWithText("设备监控刷新计划").assertIsDisplayed()
            tap("定时")
            tap("每周日")
            ui.runOnIdle { showAccount(second, "乙的周报") }
            ui.waitForIdle()
            ui.onNodeWithText("设备监控刷新计划").assertIsDisplayed()
            ui.onNodeWithText("保存 · 每周日", substring = true).assertIsEnabled()
            ui.runOnIdle { visible.value = null }
        }
    }

    @Test fun perSourceClockCoalescesReadsAndNeverGrabsPausedOrUnsupportedFeeds() {
        val wm = WorkManager.getInstance(c)
        val a = index.value.feeds.first { it.id == 81L }
        val b = index.value.feeds.first { it.id == 82L }
        val clock = Schedule(95, priority=Priority.LIVE, seconds=12)
        val expected = SourceSchedule.scope()
        fun active() = wm.getWorkInfosByTag("sources-standard").get(5, TimeUnit.SECONDS)
            .count { !it.state.isFinished }
        assertTrue(expected.isNotBlank())
        assertNotEquals(expected, SourceSchedule.scope(ServiceRoutes.from("https://other.invalid")))
        try {
            SourceSchedule.save(c, a, clock, true, false)
            SourceSchedule.save(c, b, clock, true, false)
            val rules = SourceSchedule.all(c)
            ui.waitUntil(10_000) { active() == 1 }
            assertEquals(12, SourceSchedule.foregroundSeconds(c, Schedule(0), rules))
            val at = rules.maxOf { it.next }
            assertTrue(SourceSchedule.take(c, "different-scope", false, at).isEmpty())
            val due = SourceSchedule.take(c, expected, false, at)
            assertEquals(setOf(81L,82L), due.map { it.id }.toSet())
            assertTrue(SourceSchedule.take(c,expected,false,at).isEmpty())
            val one = index.value.copy(feeds=listOf(a, b.copy(disabled=true)))
            assertEquals(listOf("81"), SourceSchedule.targets(one, false, due))
            assertEquals(listOf("all"), SourceSchedule.targets(one, true, due))
            val both = one.copy(feeds = listOf(a, b))
            assertEquals(listOf("81"), SourceSchedule.targets(both, true, due, setOf(82L)))
            assertTrue(SourceSchedule.targets(one, true, due, setOf(81L)).isEmpty())
            assertTrue(SourceSchedule.targets(both.copy(capabilities = setOf("refresh")),
                true, due, setOf(82L)).isEmpty())
            for (blocked in listOf(one.copy(busy=true), one.copy(feedUnavailable=true),
                one.copy(capabilities=setOf("refresh")), one.copy(feeds=emptyList())))
                assertTrue(SourceSchedule.targets(blocked, false, due).isEmpty())
            assertTrue(SourceSchedule.targets(one,false,due.map { it.copy(grab=false) }).isEmpty())
            runBlocking { Part.RSS.change(c, false) }
            ui.waitUntil(10_000) { active() == 0 }
            runBlocking { Part.RSS.change(c, true) }
            ui.waitUntil(10_000) { active() == 1 }
            assertEquals(clock, SourceSchedule.find(c,81)?.clock)
            SourceSchedule.save(c, a, Schedule(0), true, true)
            val manual = checkNotNull(SourceSchedule.find(c,81))
            assertFalse(manual.grab || manual.notify)
        } finally {
            if (!Part.RSS.enabled(c)) runBlocking { Part.RSS.change(c, true) }
            for (f in listOf(a,b)) SourceSchedule.save(c,f,null,false,false)
            ui.waitUntil(10_000) { active() == 0 }
        }
    }

    @Test fun timedResultsReachTheOpenPageWithoutAnotherRequestAndStopOnExit() = runBlocking {
        val vm = PulseViewModel(c.applicationContext as android.app.Application)
        val before = vm.ui.value.index
        val next = index.value.copy(feeds = index.value.feeds.map { it.copy(unread = 713) })
        val scope = SourceSchedule.scope()
        assertTrue(scope.isNotBlank())
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { vm.followScheduledFeeds() }
        try {
            SourceSchedule.deliver("wrong-scope", next)
            kotlinx.coroutines.yield()
            assertEquals(before, vm.ui.value.index)
            SourceSchedule.deliver(scope, next)
            withTimeout(5_000) { vm.ui.first { it.index == next } }
        } finally { collector.cancelAndJoin() }
        SourceSchedule.deliver(scope, index.value)
        kotlinx.coroutines.yield()
        assertEquals(next, vm.ui.value.index)
    }

    @Test fun setsAndRemovesAnIndividualScheduleFromAFeedWithoutMutatingTheServer() {
        val feed = index.value.feeds.first { it.id == 81L }
        try {
            open()
            listItem("城市来信")
            tap("城市来信")
            ui.onNodeWithText("单源刷新与提醒").performScrollTo().performClick()
            ui.waitUntil(7_000) { ui.onAllNodesWithText("单源计划").fetchSemanticsNodes().isNotEmpty() }
            tap("定时")
            tap("每周日")
            tap("保存 · 每周日 09:00")
            ui.waitUntil(5_000) { SourceSchedule.find(c,81)?.clock?.days == Schedule.SUNDAY }
            assertFalse(checkNotNull(SourceSchedule.find(c,81)).grab)
            ui.onNodeWithText("单源刷新与提醒").performScrollTo().assertIsDisplayed()
            closeSourcePanel()
            ui.onNodeWithText("城市来信").assertIsDisplayed()
            listItem("城市来信")
            tap("城市来信")
            ui.onNodeWithText("单源刷新与提醒").performScrollTo().performClick()
            val saved = checkNotNull(SourceSchedule.find(c,81))
            tap("按间隔")
            closeSourcePanel()
            assertEquals(saved, SourceSchedule.find(c,81))
            ui.onNodeWithText("单源刷新与提醒").performScrollTo().performClick()
            ui.onNodeWithText("保存 · 每周日 09:00").assertIsDisplayed()
            ui.onNodeWithText("移除单源计划，跟随订阅维护").performScrollTo().performClick()
            ui.waitUntil(5_000) { SourceSchedule.find(c,81) == null }
            ui.onNodeWithText("单源刷新与提醒").performScrollTo().assertIsDisplayed()
            closeSourcePanel()
            ui.onNodeWithText("城市来信").assertIsDisplayed()
            assertTrue(actions.isEmpty())
        } finally { SourceSchedule.save(c, feed, null, false, false) }
    }

    @Test fun removedSourceDoesNotReopenTheOldPlanWhenItsIdReturns() {
        val before = index.value
        val saved = SourceSchedule.find(c,81)
        open()
        listItem("城市来信")
        tap("城市来信")
        ui.onNodeWithText("单源刷新与提醒").performScrollTo().performClick()
        ui.onNodeWithText("单源计划").assertIsDisplayed()
        tap("定时")
        tap("每周日")
        ui.runOnIdle {
            index.value = before.copy(feeds = before.feeds.map { if (it.id == 81L) it.copy(unread = 3) else it })
        }
        ui.onNodeWithText("保存 · 每周日", substring = true).assertIsDisplayed()
        ui.runOnIdle { index.value = before.copy(feeds = before.feeds.filterNot { it.id == 81L }) }
        ui.onNodeWithText("单源计划").assertDoesNotExist()
        ui.onNodeWithText("单源刷新与提醒").assertDoesNotExist()
        ui.runOnIdle { index.value = before }
        ui.onNodeWithText("单源计划").assertDoesNotExist()
        ui.onNodeWithText("单源刷新与提醒").assertDoesNotExist()
        listItem("城市来信")
        assertEquals(saved, SourceSchedule.find(c,81))
        assertTrue(actions.isEmpty())
    }

    @Test fun clockAndIntervalJobsAreExclusiveAndManualRemovesBoth() {
        val plan = RefreshPlan.RSS
        val before = plan.clock(c)
        val bg = plan.detached(c)
        val grab = plan.rssOption(c,"grab")
        val wm = WorkManager.getInstance(c)
        fun scheduled() = wm.getWorkInfosByTag(plan.work+"-date").get(5, TimeUnit.SECONDS)
            .count { !it.state.isFinished }
        fun periodic() = wm.getWorkInfosForUniqueWork(plan.work).get(5, TimeUnit.SECONDS)
            .count { !it.state.isFinished }
        try {
            plan.save(c,Schedule(1440, 831, Schedule.WEEKEND), true)
            plan.schedule(c)
            ui.waitUntil(10_000) { scheduled() == 1 && periodic() == 0 }
            val local = runBlocking { LibrarySettings.snapshot(c, true) }
            plan.setRss(c, 22, true, false)
            ui.waitUntil(10_000) { scheduled() == 0 && periodic() == 1 }
            runBlocking { LibrarySettings.apply(c, local, true) }
            ui.waitUntil(10_000) { scheduled() == 1 && periodic() == 0 }
            assertEquals("周末 13:51", plan.clock(c).caption())
            plan.set(c,0)
            ui.waitUntil(10_000) { scheduled() == 0 && periodic() == 0 }
        } finally { plan.save(c, before, bg, grab) }
    }

    private fun storedArticle(account: String, id: String): Story {
        val file = readerDatabase(c, account)
        return android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            site.litzs.pulse.rss.ReaderStore(db, account).article(id)
        }
    }

    @Test fun gatewayFlagWritesUseTheActiveAccountTransportAndRejectMismatchedAck() {
        withTwoAccounts { feed, _, _ ->
            val owner = readerScope("fixture", "flags", java.util.UUID.randomUUID().toString())
            SourceSchedule.bind(c, owner)
            val snapshot = index.value.copy(feedUnavailable = false, account = owner,
                route = SourceSchedule.scope(), capabilities = setOf("inbox", "articleFlags"))
            val profile = Pairing("https://test.invalid/pulse", "device-signature", "")
            val payloads = CopyOnWriteArrayList<JSONObject>()
            val paths = CopyOnWriteArrayList<String>()
            var accepted = "001"
            val transport = okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .addInterceptor { chain ->
                    val request = chain.request()
                    paths.add(request.url.encodedPath)
                    val bytes = okio.Buffer()
                    checkNotNull(request.body).writeTo(bytes)
                    payloads.add(JSONObject(bytes.readUtf8()))
                    val answer = if (request.url.encodedPath.endsWith("/rss/flags"))
                        JSONObject().put("account", owner)
                            .put("accepted", org.json.JSONArray().put(accepted)).toString()
                    else "{}"
                    okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("Fixture")
                        .body(answer.toResponseBody("application/json".toMediaType())).build()
                }.build()
            val remote = GatewayReader(c, profile, snapshot, transport)
            libraries.add(remote.account)
            runBlocking {
                val batch = FlagBatch(Flag.Star, true, listOf(ArticleTarget("001", feed.id)))
                assertEquals(setOf("001"), remote.submit(batch))
                val data = payloads.single()
                assertEquals(owner, data.getString("account"))
                assertEquals("starred", data.getString("field"))
                assertTrue(data.getBoolean("value"))
                val item = data.getJSONArray("items").getJSONObject(0)
                assertEquals(feed.id, item.getLong("feed"))
                assertEquals("001", item.getString("id"))
                assertTrue(paths.single().endsWith("/rss/flags"))
                accepted = "002"
                assertTrue(runCatching { remote.submit(batch) }.isFailure)
                assertEquals(2, payloads.size)
            }
        }
    }

    @Test fun readYouSspaiRefererIsBoundToArticleAndExactHostWithoutRedirect(): Unit = runBlocking {
        val source = fixture()
        val link = "https://sspai.com/post/119798"
        val story = source.story.copy(link = link, content = "<p>导语</p>",
            thumbnail = "https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png?" +
                "imageView2/2/w/1120/q/90/interlace/1/ignore-error/1")
        source.page = { RssBatch(listOf(story), null) }
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val png = lake(false, true)
        val client = okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                calls.add(request)
                val redirect = request.url.host == "cdnfile.sspai.com" &&
                    request.url.encodedPath.endsWith("/moved.png")
                okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(if (redirect) 302 else 200).message("Fixture").apply {
                        if (redirect) header("Location", "https://cdnfile.sspai.com/moved-target.png")
                    }.body(if (redirect) "".toResponseBody("text/html".toMediaType())
                        else png.toResponseBody("image/png".toMediaType())).build()
            }.build()
        val reader = ReaderSession(c, source, client)
        try {
            reader.sync(source.account, null)
            val image = story.thumbnail!!
            reader.image(image, 420, automatic = false, source = link)
            assertEquals("https://sspai.com/", calls.single().header("Referer"))
            assertEquals(1, calls.single().headers.size)
            assertNull(calls.single().header("Cookie"))
            assertNull(calls.single().header("Authorization"))
            val noQuery = "https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png"
            reader.image(noQuery, 420, automatic = false, source = link)
            assertEquals("https://sspai.com/", calls.last().header("Referer"))
            assertEquals(noQuery, calls.last().url.toString())
            reader.image("https://cdnfile.sspai.com/negative-null.png", 420, automatic = false, source = null)
            assertNull(calls.last().header("Referer"))
            assertEquals(0, calls.last().headers.size)
            for ((index, badSource) in listOf(
                "https://sspai.com.evil.invalid/post/1",
                "https://evilsspai.com/post/1",
                "http://sspai.com/post/1",
                "https://news.invalid/post/1",
                "https://sspai.com/post/1?token=private",
                "https://sspai.com/feed"
            ).withIndex()) {
                reader.image("https://cdnfile.sspai.com/negative-$index.png", 420, automatic = false, source = badSource)
                assertNull(calls.last().header("Referer"))
            }
            val before = calls.size
            assertTrue(runCatching {
                reader.image("https://cdnfile.sspai.com/private.png?token=private", 420, automatic = false, source = link)
            }.isFailure)
            assertTrue(runCatching {
                reader.image("http://cdnfile.sspai.com/clear.png", 420, automatic = false, source = link)
            }.isFailure)
            assertEquals(before, calls.size)
            reader.image("https://cdnfile.sspai.com.evil.invalid/a.png", 420, automatic = false, source = link)
            assertNull(calls.last().header("Referer"))
            assertEquals("cdnfile.sspai.com.evil.invalid", calls.last().url.host)
            val redirectBefore = calls.size
            assertTrue(runCatching {
                reader.image("https://cdnfile.sspai.com/moved.png", 420, automatic = false, source = link)
            }.isFailure)
            assertEquals(redirectBefore + 1, calls.size)
            assertTrue(calls.last().url.encodedPath.endsWith("/moved.png"))
        } finally {
            reader.stop()
        }
    }

    @Test fun readYouReadStarChainPersistsRetriesReversesAndIgnoresStaleResponses(): Unit = runBlocking {
        val source = fixture()
        val other = fixture()
        val session = ReaderSession(c, source)
        session.sync(source.account, null)
        assertTrue(ReadingStyle().markOnOpen)
        session.style(ReadingStyle(markOnOpen = true))
        assertTrue(savedStyle(session.shelf.value.style.encode()).markOnOpen)
        assertEquals(listOf("001", "002", "003"),
            session.entries(source.account, RssQuery()).items.map { it.id })
        source.writer = { throw java.io.IOException("offline fixture") }
        val undoRead = checkNotNull(session.markRead("001"))
        assertEquals(RssMutation("001", read = false), undoRead)
        assertTrue(session.article("001").let { !it.entry.unread && it.pending })
        assertTrue(runCatching { session.retry() }.isFailure)
        assertTrue(session.article("001").let { !it.entry.unread && it.pending })
        assertNull(session.markRead("001"))
        assertEquals(RssMutation("001", read = true), session.flip("001", Flag.Read))
        assertTrue(session.article("001").let { it.entry.unread && it.pending })
        source.writer = { it.ids }
        assertEquals(1, session.retry())
        assertEquals(Flag.Read to false, source.writes.last().field to source.writes.last().value)
        assertTrue(session.article("001").let { it.entry.unread && !it.pending })
        assertNotNull(session.markRead("001"))
        assertEquals(1, session.retry())
        assertTrue(session.article("001").let { !it.entry.unread && !it.pending })
        assertNotNull(session.flip("001", Flag.Star))
        assertTrue(session.article("001").let { it.entry.starred && it.pending })
        source.writer = { throw java.io.IOException("offline fixture") }
        assertTrue(runCatching { session.retry() }.isFailure)
        assertTrue(session.article("001").let { it.entry.starred && it.pending })
        assertEquals(RssMutation("001", starred = true), session.flip("001", Flag.Star))
        assertTrue(session.article("001").let { !it.entry.starred && it.pending })
        source.writer = { it.ids }
        assertEquals(1, session.retry())
        assertEquals(Flag.Star to false, source.writes.last().field to source.writes.last().value)
        assertTrue(session.article("001").let { !it.entry.starred && !it.pending })
        assertNotNull(session.flip("001", Flag.Star))
        assertEquals(1, session.retry())
        assertEquals(Flag.Star to true, source.writes.last().field to source.writes.last().value)
        val second = ReaderSession(c, other)
        second.sync(other.account, null)
        assertTrue(second.article("001").entry.unread)
        assertFalse(second.article("001").entry.starred || second.article("001").pending)
        assertEquals(0, second.retry())
        assertTrue(other.writes.isEmpty())
        session.stop()
        assertTrue(runCatching { session.flip("001", Flag.Star) }.exceptionOrNull() is CancellationException)
        second.stop()

        val stale = fixture()
        val directory = source.directory()
        val entry = source.story.copy(id = "stale", unread = true, starred = false)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(readerDatabase(c, stale.account), null).use { db ->
            val store = site.litzs.pulse.rss.ReaderStore(db, stale.account)
            store.saveSources(directory)
            store.accept(RssQuery(), RssBatch(listOf(entry), null), 1_000)
            store.enqueue(listOf(RssMutation("stale", read = true, starred = true)))
            store.acknowledge(FlagBatch(Flag.Read, true, listOf(ArticleTarget("stale", 81))), 5_000)
            store.acknowledge(FlagBatch(Flag.Star, true, listOf(ArticleTarget("stale", 81))), 5_000)
            store.accept(RssQuery(), RssBatch(listOf(entry.copy(unread = true, starred = false)), null),
                6_000, observedAt = 4_999)
            assertTrue(store.article("stale").let { !it.entry.unread && it.entry.starred && !it.pending })
            store.accept(RssQuery(), RssBatch(listOf(entry.copy(unread = true, starred = false)), null),
                7_000, observedAt = 5_001)
            assertTrue(store.article("stale").let { it.entry.unread && !it.entry.starred && !it.pending })
            store.enqueue(listOf(RssMutation("stale", read = true)))
            store.acknowledge(FlagBatch(Flag.Read, true, listOf(ArticleTarget("stale", 81))), 9_000)
            store.clearRead(true)
            assertTrue(store.query(RssQuery()).items.isEmpty())
            assertFalse(db.rawQuery("SELECT 1 FROM meta WHERE key GLOB 'acked.*'", null).use { it.moveToFirst() })
        }
    }

    @Test fun readYouMarkOnOpenCoversListManualUnreadAndWidget() {
        val source = fixture()
        val accounts = ReaderAccounts.load(c)
        val previousOwner = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val ticket = RssRequests.reading.generation.value
        try {
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                    ReaderSchedule.changed(c, source.account)
                    ReaderCards.save(c, seed, ReaderFace(enabled = true, mode = ViewMode.Unread))
                } finally { seed.stop() }
            }
            assertTrue(ReaderCards.content(c, 150).first.endsWith("2"))
            val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) {
                        RssReaderHost(null, null, embedded = true) { }
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText(source.story.title).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            ui.onNodeWithText(source.story.title).performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithText("沿河走一公里").fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(12_000) { source.writes.any { it.field == Flag.Read && it.value } }
            ui.waitUntil(12_000) { ReaderCards.content(c, 150).first.endsWith("1") }
            ui.waitForIdle()
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.waitForIdle()
            ui.waitUntil(12_000) { ui.onAllNodesWithText(source.story.title).fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(12_000) {
                runCatching { storedArticle(source.account, "001") }.getOrNull()
                    ?.let { !it.entry.unread && !it.pending } == true
            }
            ui.onNodeWithText(source.story.title).performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithText("沿河走一公里").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("标为未读").performClick()
            ui.waitUntil(12_000) { source.writes.any { it.field == Flag.Read && !it.value } }
            ui.waitUntil(12_000) { ReaderCards.content(c, 150).first.endsWith("2") }
            ui.waitForIdle()
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.waitForIdle()
            ui.waitUntil(12_000) {
                runCatching { storedArticle(source.account, "001") }.getOrNull()
                    ?.let { it.entry.unread && !it.pending } == true
            }
        } finally {
            accounts.save(c, RssRequests.reading.generation.value)
            if (previousOwner != accounts.selected)
                ReaderSchedule.changed(c, previousOwner)
        }
    }

    @Test fun readYouResumeMarksOpenedArticleReadOnce() {
        val source = fixture()
        val accounts = ReaderAccounts.load(c)
        val previousOwner = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val ticket = RssRequests.reading.generation.value
        try {
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                    seed.style(ReadingStyle(markOnOpen = true))
                    seed.openArticle("001")
                } finally { seed.stop() }
            }
            val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) {
                        RssReaderHost(null, null, start = ReaderStart.Resume, embedded = true) { }
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText("沿河走一公里").fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(12_000) { source.writes.any { it.field == Flag.Read && it.value } }
            ui.waitUntil(12_000) {
                storedArticle(source.account, "001").let { !it.entry.unread && !it.pending }
            }
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.waitForIdle()
            ui.waitUntil(12_000) { ui.onAllNodesWithText(source.story.title).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, source.writes.size)
        } finally {
            accounts.save(c, RssRequests.reading.generation.value)
            if (previousOwner != accounts.selected)
                ReaderSchedule.changed(c, previousOwner)
        }
    }

    @Test fun readYouListOpenPersistsReadBeforePageTeardown() {
        val source = fixture()
        val accounts = ReaderAccounts.load(c)
        val previousOwner = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val ticket = RssRequests.reading.generation.value
        try {
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                } finally { seed.stop() }
            }
            source.writer = { throw java.io.IOException("offline fixture") }
            val active = mutableStateOf(true)
            val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) {
                        if (active.value) RssReaderHost(null, null, embedded = true) { active.value = false }
                        else Box(Modifier.fillMaxSize())
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText(source.story.title).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            val click = pendingClick(ui.onNodeWithText(source.story.title))
            ui.runOnIdle {
                assertTrue(click())
                active.value = false
            }
            ui.waitForIdle()
            ui.waitUntil(15_000) {
                runCatching { storedArticle(source.account, "001") }.getOrNull()
                    ?.let { !it.entry.unread } == true
            }
            assertTrue(runCatching { storedArticle(source.account, "001") }.getOrNull()
                ?.let { !it.entry.unread && it.pending } == true)
            runBlocking {
                val reopened = ReaderSession(c, source)
                try {
                    reopened.open()
                    assertTrue(reopened.article("001").let { !it.entry.unread && it.pending })
                    source.writer = { it.ids }
                    assertTrue(reopened.retry() > 0)
                    assertTrue(reopened.article("001").let { !it.entry.unread && !it.pending })
                } finally { reopened.stop() }
            }
        } finally {
            accounts.save(c, RssRequests.reading.generation.value)
            if (previousOwner != accounts.selected)
                ReaderSchedule.changed(c, previousOwner)
        }
    }

    @Test fun readYouListOpenWaitsForDiskLockWithoutBlockingUi() {
        val source = fixture()
        val accounts = ReaderAccounts.load(c)
        val previousOwner = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val ticket = RssRequests.reading.generation.value
        val holderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                } finally { seed.stop() }
            }
            val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalRssReader provides factory) {
                        RssReaderHost(null, null, embedded = true) { }
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText(source.story.title).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            val lock = ReaderIntents.lock(source.account)
            val holder = holderScope.launch {
                lock.withLock {
                    held.complete(Unit)
                    release.await()
                }
            }
            runBlocking { withTimeout(5_000) { held.await() } }
            val click = pendingClick(ui.onNodeWithText(source.story.title))
            ui.runOnIdle {
                val started = SystemClock.elapsedRealtime()
                assertTrue(click())
                assertTrue(SystemClock.elapsedRealtime() - started < 1_000)
            }
            assertTrue(runCatching { storedArticle(source.account, "001") }.getOrNull()?.entry?.unread == true)
            release.complete(Unit)
            runBlocking { withTimeout(5_000) { holder.join() } }
            ui.waitUntil(15_000) {
                runCatching { storedArticle(source.account, "001") }.getOrNull()
                    ?.let { !it.entry.unread && !it.pending } == true
            }
        } finally {
            if (!release.isCompleted) release.complete(Unit)
            holderScope.cancel()
            accounts.save(c, RssRequests.reading.generation.value)
            if (previousOwner != accounts.selected)
                ReaderSchedule.changed(c, previousOwner)
        }
    }

    @Test fun readYouQueuedIntentIsInvalidatedOnAccountChangeOrDisable(): Unit = runBlocking {
        val previousSelected = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val accounts = ReaderAccounts.load(c)
        val wasEnabled = Part.READ_YOU.enabled(c)
        val source = fixture()
        val session = ReaderSession(c, source)
        try {
            session.sync(source.account, null)
            val lock = ReaderIntents.lock(source.account)
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.IO) {
                lock.withLock {
                    held.complete(Unit)
                    release.await()
                }
            }
            held.await()
            val epoch = ReaderSchedule.epoch
            val ticket = session.intentTicket
            var changed = false
            ReaderIntents.submit(source.account) {
                session.commitIntent(epoch, ticket) {
                    changed = true
                    markReadChange("001", session.localOnly)
                }
            }
            ReaderSchedule.changed(c, readerScope("fixture", "other", java.util.UUID.randomUUID().toString()))
            release.complete(Unit)
            holder.join()
            val after = CompletableDeferred<Unit>()
            ReaderIntents.submit(source.account) { after.complete(Unit) }
            withTimeout(5_000) { after.await() }
            assertFalse(changed)
            assertTrue(storedArticle(source.account, "001").entry.unread)

            val held2 = CompletableDeferred<Unit>()
            val release2 = CompletableDeferred<Unit>()
            val holder2 = launch(Dispatchers.IO) {
                lock.withLock {
                    held2.complete(Unit)
                    release2.await()
                }
            }
            held2.await()
            val epoch2 = ReaderSchedule.epoch
            val ticket2 = session.intentTicket
            var changed2 = false
            ReaderIntents.submit(source.account) {
                session.commitIntent(epoch2, ticket2) {
                    changed2 = true
                    markReadChange("001", session.localOnly)
                }
            }
            Part.READ_YOU.change(c, false)
            release2.complete(Unit)
            holder2.join()
            val after2 = CompletableDeferred<Unit>()
            ReaderIntents.submit(source.account) { after2.complete(Unit) }
            withTimeout(5_000) { after2.await() }
            assertFalse(changed2)
            assertTrue(storedArticle(source.account, "001").entry.unread)
        } finally {
            if (!Part.READ_YOU.enabled(c) && wasEnabled) Part.READ_YOU.change(c, true)
            session.stop()
            accounts.save(c, RssRequests.reading.generation.value)
            if (previousSelected != accounts.selected)
                ReaderSchedule.changed(c, previousSelected)
        }
    }

    @Test fun briefNoticeIsOneShotBoundAndDoesNotLeakPrivateData(): Unit = runBlocking {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        try {
            check(Part.READ_YOU.enabled(c) && Part.INTERESTS.enabled(c))
            val seed = ReaderSession(c, source)
            seed.sync(source.account, null)
            seed.stop()
            ReaderSchedule.changed(c, source.account)
            val latest = checkNotNull(BriefSource.latestForCurrent(c))
            assertEquals(source.account, latest.account)
            assertEquals("GitHub 项目雷达", latest.feedTitle)
            assertEquals("brief-daily", latest.entryId)
            assertTrue(latest.digest.items.any {
                it.kind == BriefItemKind.REPOSITORY && it.repo == "example/brief-widgets"
            })
            val token = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 1_000_000L))
            assertTrue(token.matches(Regex("[0-9a-f]{32}")))
            val notice = BriefNotices.noticeIntent(c, token)
            assertEquals(BriefNotices.ACTION, notice.action)
            assertEquals(MainActivity::class.java.name, notice.component?.className)
            assertEquals(setOf(BriefNotices.TOKEN_EXTRA), notice.extras?.keySet())
            assertEquals(token, notice.getStringExtra(BriefNotices.TOKEN_EXTRA))
            assertNull(notice.data)
            val shown = notice.toUri(0) + "\n" + notice.extras?.toString()
            for (secret in listOf("example.invalid", "GitHub", "brief-daily", "合成", source.account))
                assertFalse(secret, shown.contains(secret))
            assertNull(BriefNotices.tokenFrom(Intent(Destination.READ_YOU.action)))
            assertEquals(token, BriefNotices.tokenFrom(notice))
            assertNull(BriefNotices.claim(c, "f".repeat(32), 1_000_001L))
            val claimed = checkNotNull(BriefNotices.claim(c, token, 1_000_001L))
            assertEquals("brief-daily", claimed.entryId)
            assertNull(BriefNotices.claim(c, token, 1_000_002L))

            val urgent = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 1_100_000L, ReaderPriority.Urgent))
            val normalToken = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 1_100_000L, ReaderPriority.Normal))
            assertNotEquals(urgent, normalToken)
            assertNotEquals(site.litzs.pulse.rss.ReaderCards.briefOpen(c, urgent, ReaderPriority.Urgent),
                site.litzs.pulse.rss.ReaderCards.briefOpen(c, normalToken, ReaderPriority.Normal))
            assertNotNull(BriefNotices.claim(c, normalToken, 1_100_001L))
            assertNotNull(BriefNotices.claim(c, urgent, 1_100_002L))
            assertNull(BriefNotices.claim(c, normalToken, 1_100_003L))

            val expiring = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 2_000_000L))
            assertNull(BriefNotices.claim(c, expiring, 2_000_000L + 8L * 24 * 60 * 60 * 1000))
            assertNull(BriefNotices.issue(c, source.account, 91L, "missing", 3_000_000L))
            assertNull(BriefNotices.issue(c, source.account, 91L, "brief-ordinary", 3_000_000L))
            assertNull(BriefNotices.issue(c, "b".repeat(64), 91L, "brief-daily", 3_000_000L))
            assertNotNull(BriefNotices.directIntent(c, source.account, 91L, "brief-daily", 3_000_000L))

            ReaderSchedule.changed(c, source.account)
            val switched = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 4_000_000L))
            ReaderSchedule.changed(c, "c".repeat(64))
            assertNull(BriefNotices.claim(c, switched, 4_000_001L))

            val normal = briefFixture("普通订阅")
            val normalSeed = ReaderSession(c, normal)
            normalSeed.sync(normal.account, null)
            normalSeed.stop()
            ReaderSchedule.changed(c, normal.account)
            assertNull(BriefSource.latestForCurrent(c))
            assertNull(BriefNotices.issue(c, normal.account, 91L, "brief-daily", 5_000_000L))

            ReaderSchedule.changed(c, source.account)
            val staleSave = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 6_100_000L))
            ReaderSchedule.save(c, source.account, ReaderPlan())
            assertNull(BriefNotices.claim(c, staleSave, 6_100_001L))
            val staleReconcile = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 6_200_000L))
            ReaderSchedule.reconcile(c)
            assertNull(BriefNotices.claim(c, staleReconcile, 6_200_001L))
            ReaderSchedule.changed(c, source.account)
            val disabledInterests = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 6_300_000L))
            Part.INTERESTS.change(c, false)
            Part.INTERESTS.change(c, true)
            assertNull(BriefNotices.claim(c, disabledInterests, 6_300_001L))
            ReaderSchedule.changed(c, source.account)
            val disabledReading = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 6_400_000L))
            Part.READ_YOU.change(c, false)
            Part.READ_YOU.change(c, true)
            assertNull(BriefNotices.claim(c, disabledReading, 6_400_001L))
            val gone = checkNotNull(BriefNotices.issue(c, source.account, 91L, "brief-daily", 6_000_000L))
            assertTrue(readerDatabase(c, source.account).delete())
            assertNull(BriefNotices.claim(c, gone, 6_000_001L))
        } finally {
            if (!Part.READ_YOU.enabled(c)) Part.READ_YOU.change(c, true)
            if (!Part.INTERESTS.enabled(c)) Part.INTERESTS.change(c, true)
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefFeedReaderOpensNativePageAndFallsBackForOrdinaryContent() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        runBlocking {
            runCatching { InterestVault(c).load() }
            val seed = ReaderSession(c, source)
            seed.sync(source.account, null)
            seed.stop()
        }
        ReaderSchedule.changed(c, source.account)
        val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
        fun awaitText(text: String) {
            ui.waitUntil(12_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        fun awaitTag(tag: String, present: Boolean = true) {
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() == present
            }
            ui.waitForIdle()
        }
        try {
            cacheBriefImage(source.account, "https://images.invalid/reader.png")
            val pictureCalls = CopyOnWriteArrayList<okhttp3.Request>()
            val resources = offlineResources(pictureCalls)
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(
                        LocalRssReader provides factory,
                        LocalReaderResources provides resources,
                        LocalParts provides setOf(Part.READ_YOU, Part.INTERESTS),
                    ) {
                        Box(Modifier.fillMaxSize().background(Paper)) {
                            RssReaderHost(null, null, embedded = true) {}
                        }
                    }
                }
            }
            awaitText("合成 GitHub 日报")
            ui.onNodeWithText("合成 GitHub 日报").performClick()
            awaitTag("brief-page")
            awaitTag("brief-all-head")
            ui.waitUntil(8_000) {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    readerDatabase(c, source.account).path, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                )
                try {
                    site.litzs.pulse.rss.ReaderStore(db, source.account).shelf(System.currentTimeMillis()).lastOpened == "brief-daily"
                } finally {
                    db.close()
                }
            }
            ui.onNodeWithTag("brief-name").assertTextEquals("GitHub 仓库发现").assertIsDisplayed()
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithText("🔥 最近在升温").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithContentDescription("合成插图", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("图注  ·  合成插图").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-rate-0").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("🔥 最近在升温").assertExists()
            assertTrue("first brief picture goes through the reader media cache",
                pictureCalls.any { it.url.encodedPath.endsWith("/brief.png") })
            ui.onNodeWithText("图注  ·  合成插图").assertExists()
            ui.onNodeWithTag("brief-reason-0").assertDoesNotExist()

            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) { ui.onAllNodesWithTag("brief-save-0").fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithContentDescription("查看仓库 example/brief-widgets", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-save-0").performScrollTo().performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("可撤销", substring = true).fetchSemanticsNodes().isNotEmpty() }
            val saved = runBlocking { InterestVault(c).load().active.brief.saved }
            assertTrue(saved.contains("g:example/brief-widgets"))
            ui.onNodeWithTag("brief-undo").assertIsDisplayed().assertIsEnabled().performClick()
            awaitText("已撤销刚才的收藏或忽略")
            assertTrue(runBlocking { InterestVault(c).load().active.brief.saved }.isEmpty())

            ui.onNodeWithTag("brief-list").performScrollToIndex(2)
            ui.waitUntil(8_000) { ui.onAllNodesWithTag("brief-ignore-1").fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithContentDescription("合成阅读器插图", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-ignore-1").performScrollTo().performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("可撤销", substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(runBlocking { InterestVault(c).load().active.brief.ignored }.contains("g:example/brief-reader"))
            ui.onNodeWithTag("brief-undo").assertIsDisplayed().assertIsEnabled().performClick()
            awaitText("已撤销刚才的收藏或忽略")
            assertTrue(runBlocking { InterestVault(c).load().active.brief.ignored }.isEmpty())

            ui.onNodeWithContentDescription("返回").performClick()
            awaitTag("brief-page", false)
            ui.onNodeWithText("合成普通通知").performClick()
            ui.waitUntil(12_000) {
                ui.onAllNodesWithContentDescription("返回最新文章").fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitForIdle()
            assertTrue(ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isEmpty())
            ui.onNodeWithContentDescription("更多文章操作").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("查看原文").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("查看原文").assertExists()
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun interestMuseumEntryOpensSameBriefPageAndFallsBackToRss() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        runBlocking {
            runCatching { InterestVault(c).load() }
            val seed = ReaderSession(c, source)
            seed.sync(source.account, null)
            seed.style(ReadingStyle(autoImages = false))
            seed.stop()
        }
        ReaderSchedule.changed(c, source.account)
        val fallback = java.util.concurrent.atomic.AtomicInteger(0)
        fun awaitText(text: String) {
            ui.waitUntil(12_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        fun awaitTag(tag: String, present: Boolean = true) {
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() == present
            }
            ui.waitForIdle()
        }
        try {
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalParts provides setOf(Part.INTERESTS, Part.READ_YOU)) {
                        InterestDesk(active = true, shared = null, consumed = {}, openRss = { fallback.incrementAndGet() })
                    }
                }
            }
            awaitTag("interests-desk")
            ui.onNodeWithTag("interests-desk").assertIsDisplayed()
            awaitText("发现")
            ui.onNodeWithText("发现").performClick()
            awaitText("GitHub 仓库发现")
            ui.waitUntil(5_000) { ui.onAllNodesWithText("整理本机收藏").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText("GitHub 仓库发现").performClick()
            awaitTag("brief-page")
            awaitTag("brief-all-head")
            ui.onNodeWithTag("brief-name").assertTextEquals("GitHub 仓库发现").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回").performClick()
            awaitTag("brief-page", false)
            ReaderSchedule.changed(c, "d".repeat(64))
            ui.onNodeWithText("GitHub 仓库发现").performClick()
            ui.waitUntil(10_000) { fallback.get() == 1 }
            assertTrue(ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isEmpty())
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefRadarShowsWholeIssueAndSeparatesLocalScoresFromConfirmedVotes() {
        withTwoAccounts { _, owner, _ ->
            val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
            val account = readerScope("gateway", SourceSchedule.scope(), owner)
            val vault = VaultSnapshot(c)
            val phone = Pairing("https://test.invalid/pulse", "device-signature", "")
            val calls = CopyOnWriteArrayList<JSONObject>()
            val prepared = "a".repeat(64)
            val accepted = "b".repeat(64)
            val repo = "example/LeafPress"
            val category = "阅读与写作"
            val transport = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val buffer = okio.Buffer()
                checkNotNull(request.body).writeTo(buffer)
                val body = JSONObject(buffer.readUtf8())
                calls.add(body)
                val write = body.getString("action") == "rate"
                check(request.method == "POST" && request.url.toString() == ServiceProfile.routes.edge + "/rss/radar")
                check(!request.header("X-Pulse-Sig").isNullOrBlank())
                check(body.getString("account") == owner && body.getString("repo") == repo)
                val answer = JSONObject().put("schema", 1).put("account", owner).put("repo", repo)
                    .put("version", if (write) accepted else prepared).put("suggested", category)
                    .put("levels", JSONObject().put(category, if (write) 7 else 6).put("旅行工具", 5))
                if (write) {
                    answer.put("eventId", body.getString("eventId")).put("topic", category)
                        .put("previous", 6).put("rating", 7)
                }
                okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("Fixture").body(answer.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val image = "https://images.invalid/dawn.png"
            val day = java.time.LocalDate.of(2026, 12, 27)
            val html = buildString {
                append("<h2>🔥 最近在升温</h2>")
                append("<p><strong>01 <a href='https://github.com/$repo'>$repo</a> · 把收藏的长文排成一本晨读小刊</strong><br>")
                append("<img src='$image'><em>清晨的湖面 · 阅读页主题预览</em><br>")
                append("周末积下的文章，按主题排好。出门前在手机上存一份，路上没有信号也能读。</p>")
                for (n in 2..17) {
                    if (n == 6) append("<h2>🔭 值得早发现</h2>")
                    if (n == 14) append("<h2>🇨🇳 中国大陆实用项目</h2>")
                    if (n == 16) append("<h2>探索</h2>")
                    append("<p><strong>${n.toString().padStart(2, '0')} example/Field-$n · 离线地图 $n</strong><br>记录步道与途经地点。</p>")
                }
            }
            val digest = BriefParser.parse(html, day, "fixture-complete")
            assertEquals(17, digest.items.size)
            val first = digest.items.first()
            val combined = originalBrief(listOf(first.copy(image = "", caption = "", summary = ""),
                first.copy(serial = 42)))
            assertEquals(listOf(first), combined)
            val document = BriefDocument(account, 91L, BRIEF_FEED_TITLE, "fixture-complete", "午间版", day, digest)
            val visible = mutableStateOf(true)
            fun waitFor(tag: String) {
                ui.waitUntil(12_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            }
            fun tapTag(tag: String) {
                waitFor(tag)
                ui.onNodeWithTag(tag).performScrollTo().performClick()
            }
            try {
                vault.clear()
                SourceSchedule.bind(c, owner)
                ReaderSchedule.changed(c, account)
                libraries.add(account)
                val directory = java.io.File(c.cacheDir, "rss-media/$account").apply { mkdirs() }
                java.io.File(directory, readerScope("image", account, image)).writeBytes(lake(false, true))
                runBlocking { InterestVault(c).load() }
                ui.setContent {
                    ChajianTheme {
                        if (visible.value) BriefDesk(document, close = { visible.value = false },
                            accountCurrent = { BriefSource.isCurrentAccount(c, account) },
                            style = ReadingStyle(showImage = true, autoImages = true),
                            radar = { RadarFeedback(c, account, it, phone, transport) })
                    }
                }
                waitFor("brief-all-head")
                ui.onNodeWithText("全部原刊 17 项", substring = true).assertExists()
                waitFor("brief-image-0")
                gallery("rss-radar")
                tapTag("brief-image-0")
                waitFor("brief-zoom-0")
                gallery("rss-radar-image")
                ui.onNodeWithTag("brief-close-0").performClick()
                ui.onNodeWithTag("brief-directory").performClick()
                waitFor("brief-index")
                ui.onNodeWithTag("brief-index").performScrollToIndex(16)
                tapTag("brief-index-16")
                waitFor("brief-title-16")
                ui.onNodeWithTag("brief-title-16").assertTextEquals("example/Field-17")
                ui.onNodeWithTag("brief-list").performScrollToIndex(1)
                tapTag("brief-rate-0")
                tapTag("brief-score-9")
                gallery("rss-radar-score")
                tapTag("brief-score-save")
                ui.waitUntil(12_000) { ui.onAllNodesWithText("已评 9 分").fetchSemanticsNodes().isNotEmpty() }
                val saved = runBlocking { InterestVault(c).load().active.brief }
                assertEquals(9, saved.scores[repoBriefKey(repo)])
                assertTrue(saved.saved.isEmpty() && saved.feedback.isEmpty() && calls.isEmpty())
                tapTag("brief-feedback-0")
                waitFor("brief-more")
                assertEquals(1, calls.size)
                assertEquals(setOf("action", "repo", "account"), calls[0].keys().asSequence().toSet())
                tapTag("brief-more")
                ui.onNodeWithTag("brief-send").performScrollTo().assertIsEnabled()
                assertEquals(1, calls.size)
                gallery("rss-radar-feedback")
                tapTag("brief-send")
                waitFor("brief-confirmed")
                assertEquals(2, calls.size)
                assertEquals(setOf("action", "repo", "account", "topic", "eventId", "version", "signal"),
                    calls[1].keys().asSequence().toSet())
                assertEquals("like", calls[1].getString("signal"))
                assertEquals(prepared, calls[1].getString("version"))
                assertEquals(category, calls[1].getString("topic"))
                ui.onNodeWithText("完成").performClick()
                tapTag("brief-plan-0")
                waitFor("topic-form")
                ui.onNodeWithText("我的评分  ·  9 / 10").performScrollTo().assertIsDisplayed()
                ui.onNodeWithContentDescription("已选 9 分").assertExists()
                ui.onNodeWithTag("brief-score-10").performScrollTo().assertIsDisplayed()
                gallery("rss-radar-topic")
                assertEquals(2, calls.size)
                assertEquals(saved, runBlocking { InterestVault(c).load().active.brief })
            } finally {
                ui.runOnIdle { visible.value = false }
                ui.waitForIdle()
                ReaderSchedule.changed(c, previous)
                vault.restore()
                runBlocking { runCatching { InterestVault(c).load() } }
            }
        }
    }

    @Test fun radarValidatesOwnerVersionAndExactReceiptBeforeReportingSuccess() {
        val repo = "example/Daylight"
        val owner = "f".repeat(64)
        val topic = "日程"
        val base = RadarProfile("a".repeat(64), mapOf(topic to 6), topic)
        val vote = RadarVote(base, topic, rating = 3)
        fun answer() = JSONObject().put("schema", 1).put("account", owner).put("repo", repo)
            .put("version", "b".repeat(64)).put("suggested", topic).put("levels", JSONObject().put(topic, 3))
            .put("eventId", vote.id).put("topic", topic).put("rating", 3).put("previous", 6)
        assertEquals(3, decodeRadarProfile(answer(), owner, repo, vote).levels[topic])
        for ((name, value) in mapOf("version" to base.version, "eventId" to "old", "rating" to 2,
            "topic" to "changed", "previous" to 4, "account" to "b".repeat(64), "repo" to "example/Other",
            "levels" to JSONObject().put(topic, "3"), "suggested" to "missing")) {
            assertTrue(name, runCatching { decodeRadarProfile(answer().put(name, value), owner, repo, vote) }.isFailure)
        }
        assertTrue(runCatching { decodeRadarProfile(answer(), owner, repo, null) }.isFailure)
        assertTrue(runCatching { RadarVote(base, topic, rating = 11) }.isFailure)
        assertTrue(runCatching { RadarVote(base, topic, rating = 7, signal = "like") }.isFailure)
        val local = BriefState().rate(repo, 10)
        assertFalse(local.isEmpty)
        assertEquals(10, local.scores[repoBriefKey("example/daylight")])
        assertTrue(local.rate(repo, null).isEmpty)
        assertTrue(runCatching { local.rate(repo, 0) }.isFailure)
    }

    @Test fun briefDeskKeepsEveryOriginalRowAcrossIgnoreUndoAndCachedMediaOnNarrowLargeText() {
        val account = "e".repeat(64)
        libraries.add(account)
        val vault = VaultSnapshot(c)
        vault.clear()
        val secondUrl = "https://images.invalid/r.png?w=480"
        val html = """
            <html><body>
            <h2>🔥 最近在升温</h2>
            <p><strong>01 <a href="https://github.com/example/hot-1">example/hot-1</a> · 合成热榜一</strong><br>
            <img src="https://images.invalid/q.png?w=640&utm_source=fixture"><em>查询插图</em><br>查询缓存图片说明。</p>
            <p><strong>02 <a href="https://github.com/example/hot-2">example/hot-2</a> · 合成热榜二</strong><br>
            <img src="$secondUrl&utm_source=fixture"><em>第二插图</em><br>第二缓存图片说明。</p>
            <p><strong>03 example/hot-1 · 重复条目</strong><br>重复说明。</p>
            <p><strong>04 example/hot-3 · 合成热榜三</strong><br>合成说明四。</p>
            <p><strong>05 example/hot-4 · 合成热榜四</strong><br>合成说明五。</p>
            <h2>🔭 值得早发现</h2>
            <p><strong>06 example/early-1 · 合成早发现一</strong><br>合成说明六。</p>
            <p><strong>07 example/early-2 · 合成早发现二</strong><br>合成说明七。</p>
            <p><strong>08 example/early-3 · 合成早发现三</strong><br>合成说明八。</p>
            <p><strong>09 example/early-4 · 合成早发现四</strong><br>合成说明九。</p>
            <h2>🇨🇳 中国大陆实用项目</h2>
            <p><strong>10 example/china-1 · 合成中文一</strong><br>合成说明十。</p>
            <p><strong>11 example/china-2 · 合成中文二</strong><br>合成说明十一。</p>
            <p><strong>12 example/china-3 · 合成中文三</strong><br>合成说明十二。</p>
            <p><strong>13 example/china-4 · 合成中文四</strong><br>合成说明十三。</p>
            </body></html>
        """.trimIndent()
        val day = java.time.LocalDate.of(2026, 12, 19)
        val digest = BriefParser.parse(html, day, "narrow-brief")
        assertEquals(13, digest.items.size)
        val document = BriefDocument(account, 91L, "GitHub 项目雷达", "narrow-brief", "合成窄屏日报", day, digest)
        val ignored = digest.items.first()
        cacheBriefImage(account, "https://images.invalid/q.png?w=640")
        cacheBriefImage(account, secondUrl)
        fun display(item: BriefItem) = if (item.kind == BriefItemKind.REPOSITORY) item.repo else item.title
        fun awaitTitle(index: Int, text: String) {
            ui.waitUntil(8_000) {
                ui.onAllNodes(
                    hasTestTag("brief-title-$index") and hasText(text),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().isNotEmpty()
            }
        }
        try {
            val narrowDensity = c.resources.displayMetrics.widthPixels / 320f
            ui.setContent {
                CompositionLocalProvider(LocalDensity provides Density(narrowDensity, 1.45f)) {
                    ChajianTheme {
                        BriefDesk(document, close = {}, accountCurrent = { true })
                    }
                }
            }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(
                ui.onAllNodesWithText("配额", substring = true).fetchSemanticsNodes().isEmpty() &&
                    ui.onAllNodesWithText("冷启动", substring = true).fetchSemanticsNodes().isEmpty() &&
                    ui.onAllNodesWithText("补齐", substring = true).fetchSemanticsNodes().isEmpty(),
            )
            ui.onNodeWithText("本机精选", substring = true).assertDoesNotExist()
            ui.onNodeWithTag("brief-all-back").assertDoesNotExist()
            ui.onNodeWithTag("brief-quota").assertDoesNotExist()
            ui.onNodeWithTag("brief-all-head").assertExists()
            ui.onNodeWithText("全部原刊 13 项", substring = true).assertExists()
            digest.items.forEachIndexed { index, item ->
                ui.onNodeWithTag("brief-list").performScrollToIndex(1 + index)
                awaitTitle(index, display(item))
            }
            ui.onNodeWithTag("brief-directory").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithTag("brief-index").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("brief-index").performScrollToIndex(2)
            ui.onNodeWithTag("brief-index-2").performScrollTo().performClick()
            awaitTitle(2, "example/hot-1")
            ui.onNodeWithTag("brief-summary-2").assertTextEquals("重复说明。")
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            awaitTitle(0, "example/hot-1")
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithContentDescription("查询插图", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-list").performScrollToIndex(2)
            awaitTitle(1, "example/hot-2")
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-image-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithContentDescription("第二插图", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            awaitTitle(0, "example/hot-1")
            ui.onNodeWithTag("brief-reason-0").assertDoesNotExist()
            ui.onNodeWithTag("brief-ignore-0").performScrollTo().performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("可撤销", substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(
                setOf(ignored.key),
                runBlocking { InterestVault(c).load().active.brief.ignored },
            )
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            awaitTitle(0, "example/hot-1")
            ui.onNodeWithTag("brief-title-0", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithTag("brief-list").performScrollToIndex(3)
            awaitTitle(2, "example/hot-1")
            ui.onNodeWithTag("brief-summary-2").assertTextEquals("重复说明。")
            ui.onNodeWithTag("brief-list").performScrollToIndex(13)
            awaitTitle(12, "example/china-4")
            ui.onNodeWithTag("brief-undo").assertIsDisplayed().assertIsEnabled().performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("已撤销刚才的收藏或忽略").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            awaitTitle(0, "example/hot-1")
            assertTrue(runBlocking { InterestVault(c).load().active.brief.ignored }.isEmpty())

            ui.onNodeWithTag("brief-list").performScrollToIndex(0)
            ui.onNodeWithText("全部原刊 13 项", substring = true).assertIsDisplayed()
            ui.onNodeWithTag("brief-all-open").assertDoesNotExist()
            ui.onNodeWithTag("brief-list").performScrollToIndex(2)
            awaitTitle(1, "example/hot-2")
            ui.onNodeWithTag("brief-list").performScrollToIndex(13)
            awaitTitle(12, "example/china-4")
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
        }
    }

    @Test fun briefDeskUsesReaderSessionMediaAndRespectsPictureSettings() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val resources = offlineResources(calls)
        var session: ReaderSession? = null
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, source.account)
            val active = ReaderSession(c, source, resources)
            session = active
            runBlocking {
                active.sync(source.account, null)
                active.style(ReadingStyle(showImage = false, autoImages = true))
            }
            val document = checkNotNull(BriefSource.latestForCurrent(c))
            ui.setContent {
                ChajianTheme {
                    BriefDesk(document, close = {}, accountCurrent = { true }, session = active)
                }
            }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-help").assertDoesNotExist()
            ui.onNodeWithText("只在设备上计算", substring = true).assertDoesNotExist()
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-title-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitForIdle()
            assertTrue(ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("brief-placeholder-0", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty())
            assertTrue("showImage=false must not fetch brief media", calls.isEmpty())

            runBlocking { active.style(ReadingStyle(showImage = true, autoImages = false)) }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-placeholder-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("自动载入已关闭，可按需载入", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("autoImages=false must wait for an explicit tap", calls.isEmpty())
            ui.onNodeWithTag("brief-load-0", useUnmergedTree = true).performClick()
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithContentDescription("合成插图", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("manual media load should use the reader image cache transport",
                calls.any { it.url.encodedPath.endsWith("/brief.png") })

            runBlocking { active.style(ReadingStyle(showImage = false, autoImages = true)) }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                    ui.onAllNodesWithTag("brief-placeholder-0", useUnmergedTree = true)
                        .fetchSemanticsNodes().isEmpty()
            }
        } finally {
            runCatching { session?.stop() }
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun detachedBriefDeskReadsSavedImageSettingsAndLoadsCachedMediaOnDemand() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                    seed.style(ReadingStyle(showImage = true, autoImages = false))
                } finally {
                    seed.stop()
                }
            }
            ReaderSchedule.changed(c, source.account)
            cacheBriefImage(source.account, "https://images.invalid/brief.png")
            val document = checkNotNull(BriefSource.latestForCurrent(c))
            ui.setContent {
                ChajianTheme {
                    BriefDesk(
                        document,
                        close = {},
                        accountCurrent = { BriefSource.isCurrentAccount(c, document.account) },
                    )
                }
            }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-title-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-placeholder-0", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("自动载入已关闭，可按需载入", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("brief-load-0", useUnmergedTree = true).performClick()
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithContentDescription("合成插图", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefReaderContentCachePreservesQueryAndLoadsFirstMediaThroughReader() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val page = readerContent(
            """<article><p>合成正文段落。</p><img src="https://images.invalid/brief.png?w=640&utm_source=fixture" alt="查询插图"></article>""",
            "https://example.invalid/brief",
        )
        val html = """
            <html><body><h2>🔥 最近在升温</h2>
            <p><strong>01 example/brief-widgets · 合成图文</strong><br>${page.html}</p>
            <p><strong>02 example/brief-reader · 合成阅读器</strong><br>合成说明。</p>
            </body></html>
        """.trimIndent()
        val source = BriefFixture(
            listOf(RssEntry("brief-daily", 91L, "合成 GitHub 日报", "https://example.invalid/brief",
                1_797_000_000L, "合成日报摘要", true, false, html)),
            "GitHub 项目雷达",
        ).also { libraries.add(it.account) }
        val vault = VaultSnapshot(c)
        vault.clear()
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val resources = offlineResources(calls)
        var session: ReaderSession? = null
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, source.account)
            val active = ReaderSession(c, source, resources)
            session = active
            runBlocking {
                active.sync(source.account, null)
                active.open()
            }
            val document = checkNotNull(BriefSource.latestForCurrent(c))
            val item = document.digest.items.first { it.repo == "example/brief-widgets" }
            assertEquals("https://images.invalid/brief.png?w=640", item.image)
            assertEquals("查询插图", item.caption)
            ui.setContent {
                ChajianTheme {
                    BriefDesk(document, close = {}, accountCurrent = { true }, session = active)
                }
            }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-title-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithContentDescription("查询插图", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            val request = calls.firstOrNull { it.url.encodedPath.endsWith("/brief.png") }
            assertNotNull(request)
            assertEquals("640", request?.url?.queryParameter("w"))
            assertTrue(java.io.File(c.cacheDir, "rss-media/${source.account}").listFiles().orEmpty().isNotEmpty())
        } finally {
            runCatching { session?.stop() }
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefOpenFromListUpdatesLastOpenedAndResumeShowsBrief() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        val accounts = ReaderAccounts.load(c)
        val ticket = RssRequests.reading.generation.value
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                    seed.style(ReadingStyle(autoImages = false))
                } finally {
                    seed.stop()
                }
            }
            ReaderSchedule.changed(c, source.account)
            fun lastOpened(): String? {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    readerDatabase(c, source.account).path, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                )
                return try {
                    site.litzs.pulse.rss.ReaderStore(db, source.account).shelf(System.currentTimeMillis()).lastOpened
                } finally {
                    db.close()
                }
            }
            val start = mutableStateOf(ReaderStart.Inbox)
            val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(
                        LocalRssReader provides factory,
                        LocalParts provides setOf(Part.READ_YOU, Part.INTERESTS),
                    ) {
                        Box(Modifier.fillMaxSize().background(Paper)) {
                            RssReaderHost(null, null, start = start.value, embedded = true) {}
                        }
                    }
                }
            }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithText("合成 GitHub 日报").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("合成 GitHub 日报").performClick()
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitUntil(8_000) { lastOpened() == "brief-daily" }
            ui.onNodeWithContentDescription("返回").performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isEmpty() }
            ui.runOnIdle { start.value = ReaderStart.Resume }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("brief-daily", lastOpened())
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            accounts.save(c, ticket)
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefDeskLoadsSignedGatewayMediaOnFirstUseAndReusesCache() {
        withTwoAccounts { _, _, _ ->
            val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
            val owner = readerScope("fixture", "brief-gateway", java.util.UUID.randomUUID().toString())
            SourceSchedule.bind(c, owner)
            val route = SourceSchedule.scope()
            val snapshot = index.value.copy(account = owner, route = route, capabilities = setOf("inbox"))
            val feed = Feed(91L, "GitHub 项目雷达", "", 0, false, 0)
            val directory = RssSnapshot(snapshot.categories, listOf(feed), System.currentTimeMillis() / 1000)
            val profile = Pairing("https://test.invalid/pulse", "device-signature", "")
            val ref = "litz-rss:" + "ab".repeat(32)
            val body = """<h2>🔥 最近在升温</h2><p><strong>01 example/brief-gateway · 合成网关日报</strong><br><figure></figure><br>合成网关说明。</p>"""
            val row = JSONObject().put("id", "brief-daily").put("feed", 91L).put("title", "合成网关日报")
                .put("summary", "合成网关摘要").put("unread", true).put("starred", false)
                .put("link", "https://example.invalid/brief").put("content", body)
                .put("images", org.json.JSONArray().put(JSONObject().put("src", ref).put("alt", "网关头图")))
            val inbox = JSONObject().put("account", owner).put("feed", 91L)
                .put("items", org.json.JSONArray().put(row)).toString()
            val signed = CopyOnWriteArrayList<JSONObject>()
            val png = lake(false, false)
            val transport = okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    val bodyBytes = when {
                        req.url.encodedPath.endsWith("/rss/inbox") ->
                            inbox.toResponseBody("application/json".toMediaType())
                        req.url.encodedPath.endsWith("/rss/image") -> {
                            val bytes = okio.Buffer()
                            checkNotNull(req.body).writeTo(bytes)
                            signed.add(JSONObject(bytes.readUtf8()))
                            png.toResponseBody("image/png".toMediaType())
                        }
                        else -> throw java.io.IOException("Unexpected synthetic request")
                    }
                    okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("Fixture").body(bodyBytes).build()
                }.build()
            val remote = GatewayReader(c, profile, snapshot, transport)
            libraries.add(remote.account)
            val vault = VaultSnapshot(c)
            vault.clear()
            val query = RssQuery(feed = 91L, limit = 12)
            var session: ReaderSession? = null
            try {
                runBlocking { runCatching { InterestVault(c).load() } }
                val batch = runBlocking { remote.fetch(query, directory) }
                android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(readerDatabase(c, remote.account), null).use { db ->
                    val store = site.litzs.pulse.rss.ReaderStore(db, remote.account, gateway = true)
                    store.saveSources(directory)
                    store.accept(query, batch, System.currentTimeMillis())
                }
                ReaderSchedule.changed(c, remote.account)
                val active = ReaderSession(c, remote)
                session = active
                runBlocking { active.open() }
                val document = checkNotNull(BriefSource.latestForCurrent(c))
                val item = document.digest.items.first { it.repo == "example/brief-gateway" }
                assertEquals(ref, item.image)
                assertEquals("网关头图", item.caption)
                val activeSession = mutableStateOf<ReaderSession?>(active)
                ui.setContent {
                    ChajianTheme {
                        BriefDesk(document, close = {}, accountCurrent = { true }, session = activeSession.value)
                    }
                }
                ui.waitUntil(8_000) {
                    ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                        ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithTag("brief-list").performScrollToIndex(1)
                ui.waitUntil(8_000) {
                    ui.onAllNodesWithTag("brief-title-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        ui.onAllNodesWithContentDescription("网关头图", useUnmergedTree = true)
                            .fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(1, signed.size)
                assertEquals(ref.removePrefix("litz-rss:"), signed.single().getString("id"))
                val cached = runBlocking { active.image(ref, 720, true) }
                assertTrue(cached.width in 3..720)
                assertTrue("cached image must not contact the signed gateway again", signed.size == 1)
                assertTrue(java.io.File(c.cacheDir, "rss-media/${remote.account}").listFiles().orEmpty().isNotEmpty())
                ui.runOnIdle { activeSession.value = null }
                ui.waitUntil(8_000) {
                    ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        ui.onAllNodesWithContentDescription("网关头图", useUnmergedTree = true)
                            .fetchSemanticsNodes().isNotEmpty()
                }
                assertTrue("cached detached reuse must not contact the signed gateway", signed.size == 1)
            } finally {
                runCatching { session?.stop() }
                vault.restore()
                runBlocking { runCatching { InterestVault(c).load() } }
                ReaderSchedule.changed(c, previous)
            }
        }
    }

    @Test fun briefDeskRejectsGatewayMediaOutsideGatewayAccountAndShowsOfflinePlaceholder() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val ref = "litz-rss:" + "ef".repeat(32)
        val html = """
            <html><body><h2>值得早发现</h2>
            <p><strong>01 example/gateway-ref · 合成网关</strong><br><figure data-media="image" data-url="$ref" data-label="网关头图"></figure><br>合成说明一。</p>
            <p><strong>02 example/offline · 合成离线</strong><br><img src="https://images.invalid/offline.png?w=640" alt="离线插图"><br>合成说明二。</p>
            </body></html>
        """.trimIndent()
        val source = BriefFixture(
            listOf(RssEntry("brief-daily", 91L, "合成离线日报", "https://example.invalid/brief",
                1_797_000_000L, "合成离线摘要", true, false, html)),
            "GitHub 项目雷达",
        ).also { libraries.add(it.account) }
        val vault = VaultSnapshot(c)
        vault.clear()
        val calls = CopyOnWriteArrayList<okhttp3.Request>()
        val offline = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            calls.add(chain.request())
            throw java.io.IOException("synthetic offline")
        }.build()
        var session: ReaderSession? = null
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, source.account)
            val active = ReaderSession(c, source, offline)
            session = active
            runBlocking {
                active.sync(source.account, null)
                active.open()
            }
            val document = checkNotNull(BriefSource.latestForCurrent(c))
            assertTrue(document.digest.items[0].image.startsWith("litz-rss:"))
            ui.setContent {
                ChajianTheme {
                    BriefDesk(document, close = {}, accountCurrent = { true }, session = active)
                }
            }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-title-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-placeholder-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("图片暂时不可用", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("brief-list").performScrollToIndex(2)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-title-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-placeholder-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(ui.onAllNodesWithTag("brief-image-1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            assertTrue("non-gateway account must not fetch gateway media as an external image",
                calls.none { it.url.host.contains("litz") || it.url.encodedPath.contains("rss") })
            assertTrue("offline HTTPS media request should be attempted then fall back to placeholder",
                calls.any { it.url.encodedPath.endsWith("/offline.png") && it.url.queryParameter("w") == "640" })
        } finally {
            runCatching { session?.stop() }
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefDeskRejectsMediaForMismatchedSessionAccount() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val documentAccount = "a".repeat(64)
        val url = "https://images.invalid/mismatch.png?w=640"
        val html = """
            <html><body><h2>值得早发现</h2>
            <p><strong>01 example/mismatch · 合成不匹配</strong><br><img src="$url&utm_source=fixture"><em>不匹配图注</em><br>合成说明。</p>
            </body></html>
        """.trimIndent()
        val digest = BriefParser.parse(html, java.time.LocalDate.of(2026, 12, 19), "mismatch")
        val document = BriefDocument(documentAccount, 91L, "GitHub 项目雷达", "mismatch", "合成不匹配日报",
            java.time.LocalDate.of(2026, 12, 19), digest)
        cacheBriefImage(documentAccount, url)
        val otherSource = briefFixture()
        val otherSession = ReaderSession(c, otherSource)
        val vault = VaultSnapshot(c)
        vault.clear()
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            ui.setContent {
                ChajianTheme {
                    BriefDesk(document, close = {}, accountCurrent = { true }, session = otherSession)
                }
            }
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("brief-list").performScrollToIndex(1)
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("brief-title-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-placeholder-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("图片暂时不可用", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("a mismatched session must not expose another account's cached media",
                ui.onAllNodesWithTag("brief-image-0", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        } finally {
            otherSession.stop()
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefResumeMarksOpenedBriefReadWhenMarkOnOpenEnabled() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        val accounts = ReaderAccounts.load(c)
        val ticket = RssRequests.reading.generation.value
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                    seed.style(ReadingStyle(markOnOpen = true, autoImages = false))
                    seed.openArticle("brief-daily")
                } finally {
                    seed.stop()
                }
            }
            ReaderSchedule.changed(c, source.account)
            val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(
                        LocalRssReader provides factory,
                        LocalParts provides setOf(Part.READ_YOU, Part.INTERESTS),
                    ) {
                        Box(Modifier.fillMaxSize().background(Paper)) {
                            RssReaderHost(null, null, start = ReaderStart.Resume, embedded = true) {}
                        }
                    }
                }
            }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitUntil(12_000) {
                runCatching { storedArticle(source.account, "brief-daily") }.getOrNull()
                    ?.let { !it.entry.unread } == true
            }
            ui.waitUntil(12_000) { source.writes.any { it.field == Flag.Read && it.value } }
            assertTrue("opening a brief on resume must follow feeds markRead queue",
                source.writes.any { batch -> batch.field == Flag.Read && batch.value && "brief-daily" in batch.ids })
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            accounts.save(c, ticket)
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun briefResumeKeepsBriefUnreadWhenMarkOnOpenDisabled() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        val accounts = ReaderAccounts.load(c)
        val ticket = RssRequests.reading.generation.value
        try {
            runBlocking { runCatching { InterestVault(c).load() } }
            accounts.copy(selected = null).save(c, ticket)
            runBlocking {
                val seed = ReaderSession(c, source)
                try {
                    seed.sync(source.account, null)
                    seed.style(ReadingStyle(markOnOpen = false, autoImages = false))
                    seed.openArticle("brief-daily")
                } finally {
                    seed.stop()
                }
            }
            ReaderSchedule.changed(c, source.account)
            val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(
                        LocalRssReader provides factory,
                        LocalParts provides setOf(Part.READ_YOU, Part.INTERESTS),
                    ) {
                        Box(Modifier.fillMaxSize().background(Paper)) {
                            RssReaderHost(null, null, start = ReaderStart.Resume, embedded = true) {}
                        }
                    }
                }
            }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitForIdle()
            SystemClock.sleep(300)
            ui.waitForIdle()
            assertTrue("resume must keep markOnOpen=false brief unread",
                storedArticle(source.account, "brief-daily").entry.unread)
            assertTrue("resume with markOnOpen=false must not enqueue read flags", source.writes.isEmpty())
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            accounts.save(c, ticket)
            ReaderSchedule.changed(c, previous)
        }
    }

    // IDs deliberately collide across the two isolated accounts. No network client is involved.
    private fun homeVideos(label: String): ControlledReader {
        val scope = readerScope("fixture", "home", java.util.UUID.randomUUID().toString())
        libraries.add(scope)
        val feeds = (1..5).map { n ->
            Feed(n.toLong(), "合成频道 $label$n", "", 0, disabled = n == 5,
                kind = if (n <= 2) "bili" else "youtube")
        }
        val remote = ControlledReader(scope, feeds)
        remote.items = feeds.map { feed ->
            val n = feed.id
            val link = if (feed.kind == "bili") "https://www.bilibili.com/video/BV000000000$n"
                else "https://www.youtube.com/watch?v=TEST000000$n"
            RssEntry("clip-$n", n, "合成动态 $label$n", link, remote.directoryAt - n,
                "合成列表摘要", true, false, "<p>合成原文 $label$n</p>", author = "合成作者 $label$n")
        }
        val directory = runBlocking { remote.directory() }
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(readerDatabase(c, scope), null).use { db ->
            val store = site.litzs.pulse.rss.ReaderStore(db, scope)
            store.saveSources(directory)
            store.accept(RssQuery(), RssBatch(remote.items, null), System.currentTimeMillis())
            store.style(ReadingStyle(markOnOpen = false, autoImages = false, autoFull = false))
        }
        return remote
    }

    @Test fun homeVideosFollowCurrentAccountAndExcludePausedSources() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val first = homeVideos("甲")
        val second = homeVideos("乙")
        val visible = mutableStateOf(true)
        fun current() = runBlocking {
            loadHomeUpdates(c).filter { it.target is HomeUpdateTarget.Article }
        }
        fun expectAccount(remote: ControlledReader) {
            val rows = current()
            assertEquals(4, rows.size)
            for (entry in remote.items.take(4)) {
                val target = HomeUpdateTarget.Article(remote.account, entry.feed, entry.id)
                val row = rows.single { it.target == target }
                assertEquals(entry.title, row.title)
                assertEquals(entry.author, row.source)
                assertEquals(if (entry.feed <= 2) HomeUpdateKind.Bilibili else HomeUpdateKind.YouTube, row.kind)
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText(remote.items.first().title).fetchSemanticsNodes().isNotEmpty() }
            ui.onAllNodesWithTag("home-follow-Bilibili").assertCountEquals(2)
            ui.onAllNodesWithTag("home-follow-YouTube").assertCountEquals(2)
            ui.onNodeWithText(remote.items.last().title).assertDoesNotExist()
        }
        try {
            ReaderSchedule.changed(c, first.account)
            ui.setContent {
                ChajianTheme {
                    if (visible.value) CompositionLocalProvider(LocalParts provides setOf(Part.READ_YOU)) {
                        Workspace(SettingsState(), PulseUi(), {})
                    }
                }
            }
            expectAccount(first)
            val saved = current().first()
            assertTrue(runBlocking { homeUpdateAvailable(c, saved) })
            ReaderSchedule.changed(c, second.account)
            expectAccount(second)
            first.items.forEach { ui.onNodeWithText(it.title).assertDoesNotExist() }
            assertFalse(runBlocking { homeUpdateAvailable(c, saved) })
            assertTrue(first.fetches.isEmpty() && second.fetches.isEmpty())
        } finally {
            try {
                ui.runOnIdle { visible.value = false }
                ui.waitForIdle()
            } finally {
                ReaderSchedule.changed(c, previous)
            }
        }
    }

    @Test fun homeVideoOpensExactReaderEntryAndRejectsMismatchedTargets() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = homeVideos("甲")
        val other = homeVideos("乙")
        val entry = source.items[2]
        val expected = HomeUpdateTarget.Article(source.account, entry.feed, entry.id)
        val request = mutableStateOf<HomeUpdateTarget.Article?>(null)
        val consumed = CopyOnWriteArrayList<HomeUpdateTarget.Article>()
        val inbox = mutableStateOf(false)
        val visible = mutableStateOf(true)
        var activeSession: ReaderSession? = null
        try {
            ReaderSchedule.changed(c, source.account)
            // ReaderSession captures the active epoch. Construct it only after the synthetic switch.
            val session = ReaderSession(c, source).also { activeSession = it }
            ui.setContent {
                ChajianTheme {
                    if (visible.value) CompositionLocalProvider(LocalParts provides setOf(Part.READ_YOU)) {
                        if (inbox.value) {
                            ReaderInbox(session, "合成阅读", { inbox.value = false }, embedded = true,
                                resume = false, syncFirst = false, consumed = {}, accounts = {},
                                homeArticle = request.value, onHomeArticleOpen = {
                                    consumed.add(checkNotNull(request.value))
                                    request.value = null
                                })
                        } else Workspace(SettingsState(), PulseUi(), {}, onUpdate = {
                            request.value = it as HomeUpdateTarget.Article
                            inbox.value = true
                        })
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onAllNodesWithText(entry.title).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(hasTestTag("home-follow-YouTube") and hasText(entry.title))
                .performScrollTo().assertIsDisplayed().performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithText("合成原文 甲3", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(hasText(entry.title) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            assertEquals(listOf(expected), consumed.toList())
            ui.onNodeWithContentDescription("返回最新文章").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithContentDescription("返回最新文章").fetchSemanticsNodes().isEmpty() }
            // Reading the page persists the location without publishing a new list.
            runBlocking { session.open() }
            assertEquals(entry.id, session.shelf.value.lastOpened)
            assertTrue(session.shelf.value.rows.single { it.entry.id == entry.id }.entry.unread)
            val wrong = listOf(expected.copy(feedId = 1L), expected.copy(account = other.account))
            for ((index, stale) in wrong.withIndex()) {
                ui.runOnIdle { request.value = stale }
                ui.waitUntil(8_000) { consumed.size == index + 2 }
                ui.waitForIdle()
                ui.onNodeWithContentDescription("返回最新文章").assertDoesNotExist()
                ui.onNodeWithText("合成原文", substring = true).assertDoesNotExist()
            }
            assertEquals(listOf(expected) + wrong, consumed.toList())
            ui.onNodeWithContentDescription("返回上页").performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("home-following").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(entry.title).assertExists()
            assertTrue(source.fetches.isEmpty())
        } finally {
            try {
                ui.runOnIdle { visible.value = false }
                ui.waitForIdle()
            } finally {
                activeSession?.stop()
                ReaderSchedule.changed(c, previous)
            }
        }
    }

    @Test fun notificationBriefTargetUsesReaderReadRulesLastOpenedAndAccountFallback() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        try {
            runBlocking {
                runCatching { InterestVault(c).load() }
                val seed = ReaderSession(c, source)
                seed.sync(source.account, null)
                seed.style(ReadingStyle(markOnOpen = true, autoImages = false))
                seed.stop()
            }
            ReaderSchedule.changed(c, source.account)
            val document = checkNotNull(BriefSource.latestForCurrent(c))
            assertEquals("brief-daily", document.entryId)
            fun shelfNow(): ReaderShelf {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    readerDatabase(c, source.account).path, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                )
                return try {
                    site.litzs.pulse.rss.ReaderStore(db, source.account).shelf(System.currentTimeMillis())
                } finally {
                    db.close()
                }
            }
            assertTrue(shelfNow().rows.first { it.entry.id == "brief-daily" }.entry.unread)
            val target = mutableStateOf<BriefDocument?>(document)
            val opened = java.util.concurrent.atomic.AtomicInteger(0)
            val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            fun awaitTag(tag: String, present: Boolean = true) {
                ui.waitUntil(12_000) {
                    ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() == present
                }
                ui.waitForIdle()
            }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(
                        LocalRssReader provides factory,
                        LocalParts provides setOf(Part.READ_YOU, Part.INTERESTS),
                    ) {
                        Box(Modifier.fillMaxSize().background(Paper)) {
                            RssReaderHost(
                                null, null, embedded = true,
                                initialBrief = target.value,
                                onBriefOpen = {
                                    target.value = null
                                    opened.incrementAndGet()
                                },
                            ) {}
                        }
                    }
                }
            }
            awaitTag("brief-page")
            ui.waitUntil(8_000) { opened.get() == 1 }
            ui.onNodeWithContentDescription("返回").performClick()
            awaitTag("brief-page", false)
            ui.waitUntil(8_000) {
                val shelf = shelfNow()
                shelf.lastOpened == "brief-daily" &&
                    !shelf.rows.first { it.entry.id == "brief-daily" }.entry.unread
            }
            val afterOpen = shelfNow()
            assertEquals("brief-daily", afterOpen.lastOpened)
            assertFalse(afterOpen.rows.first { it.entry.id == "brief-daily" }.entry.unread)
            assertEquals(1, opened.get())
            ui.waitUntil(8_000) {
                ui.onAllNodesWithText("合成 GitHub 日报").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("合成 GitHub 日报").performClick()
            awaitTag("brief-page")
            ReaderSchedule.changed(c, null)
            awaitTag("brief-page", false)
            assertTrue(ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isEmpty())
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun notificationBriefTargetKeepsBriefUnreadWhenMarkOnOpenDisabled() {
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val source = briefFixture()
        val vault = VaultSnapshot(c)
        vault.clear()
        try {
            runBlocking {
                runCatching { InterestVault(c).load() }
                val seed = ReaderSession(c, source)
                seed.sync(source.account, null)
                seed.style(ReadingStyle(markOnOpen = false, autoImages = false))
                seed.stop()
            }
            ReaderSchedule.changed(c, source.account)
            val document = checkNotNull(BriefSource.latestForCurrent(c))
            val target = mutableStateOf<BriefDocument?>(document)
            val opened = java.util.concurrent.atomic.AtomicInteger(0)
            val factory: (Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(
                        LocalRssReader provides factory,
                        LocalParts provides setOf(Part.READ_YOU, Part.INTERESTS),
                    ) {
                        Box(Modifier.fillMaxSize().background(Paper)) {
                            RssReaderHost(
                                null, null, embedded = true,
                                initialBrief = target.value,
                                onBriefOpen = {
                                    target.value = null
                                    opened.incrementAndGet()
                                },
                            ) {}
                        }
                    }
                }
            }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithTag("brief-page").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty() &&
                    opened.get() == 1
            }
            ui.waitUntil(8_000) {
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    readerDatabase(c, source.account).path, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                )
                try {
                    site.litzs.pulse.rss.ReaderStore(db, source.account).shelf(System.currentTimeMillis()).lastOpened == "brief-daily"
                } finally {
                    db.close()
                }
            }
            ui.waitForIdle()
            SystemClock.sleep(300)
            ui.waitForIdle()
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                readerDatabase(c, source.account).path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            )
            val shelf = try {
                site.litzs.pulse.rss.ReaderStore(db, source.account).shelf(System.currentTimeMillis())
            } finally {
                db.close()
            }
            assertTrue("notification open must keep markOnOpen=false brief unread",
                shelf.rows.first { it.entry.id == "brief-daily" }.entry.unread)
            assertTrue("notification open must not enqueue read flags when disabled", source.writes.isEmpty())
        } finally {
            vault.restore()
            runBlocking { runCatching { InterestVault(c).load() } }
            ReaderSchedule.changed(c, previous)
        }
    }

    @Test fun articleCardCompactLayoutUsesMinimumSlotAndFontScale() {
        val prefs = c.getSharedPreferences("sections_v3", 0)
        val prior = Part.READ_YOU.enabled(c)
        fun render(width: Int, height: Int, fontScale: Float): android.view.ViewGroup {
            val cfg = android.content.res.Configuration(c.resources.configuration).apply { this.fontScale = fontScale }
            val ctx = c.createConfigurationContext(cfg)
            return ReaderCards.preview(ctx, width, height)
                .apply(ctx, android.widget.FrameLayout(ctx)) as android.view.ViewGroup
        }
        try {
            prefs.edit().putBoolean(Part.READ_YOU.name, false).apply()
            val compact = render(132, 72, 1f)
            val normal = render(320, 140, 1f)
            val large = render(132, 72, 1.7f)
            assertEquals("RSS 已停用", compact.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.inbox_title).text.toString())
            assertEquals(android.view.View.VISIBLE, compact.findViewById<android.view.View>(
                site.litzs.pulse.R.id.inbox_lines).visibility)
            assertEquals(1, compact.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.inbox_title).maxLines)
            assertTrue("compact layout must use tighter padding than normal",
                compact.paddingStart < normal.paddingStart)
            assertEquals(android.view.View.GONE, large.findViewById<android.view.View>(
                site.litzs.pulse.R.id.inbox_lines).visibility)
            assertEquals("RSS 已停用", large.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.inbox_title).text.toString())
        } finally {
            prefs.edit().putBoolean(Part.READ_YOU.name, prior).apply()
        }
    }

    @Test fun articleWidgetDefaultFiveFifteenDedupPrivacyAndAccountClear() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val who = readerScope("fixture", "w76", java.util.UUID.randomUUID().toString())
        val other = readerScope("fixture", "w76-other", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        fun story(index: Int, title: String = "合成文章标题 $index", unread: Boolean = true) = Story(
            RssEntry("w76-$index", 81L, title, "https://example.invalid/$index", now - 3600L - index * 600L,
                "合成摘要", unread, false, null, null),
            if (index % 2 == 0) "河岸观察" else "湿地画报", "自然笔记", 9L, Kind.entries.first(),
        )
        val directory = RssSnapshot(
            listOf(FeedCategory(9, "自然笔记")),
            listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
            now - 120,
        )
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "Unread")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L).putBoolean("titles.$who", true)
                .apply()
            val rows = (0 until 15).map { story(it) }
            fun publish(list: List<Story>, at: Long = directory.fetchedAt) {
                ReaderCards.publish(c, who, ReaderShelf(rows = list, directory = directory.copy(fetchedAt = at)))
            }
            publish(rows)
            val five = ReaderCards.currentLines(c)
            assertEquals(5, five.size)
            assertTrue(five.all { it.token.matches(Regex("[a-f0-9]{24}")) })
            assertEquals(5, five.map { it.token }.toSet().size)
            assertTrue(readerRowMeta(five[0]).startsWith("河岸观察 · "))
            assertTrue(readerRowMeta(five[1]).startsWith("湿地画报 · "))
            assertFalse(readerRowMeta(five[0]).contains("未读"))
            assertFalse(readerRowMeta(five[0]).contains(" / "))
            val fiveTokens = five.map { it.token }
            publish(rows)
            assertEquals(fiveTokens, ReaderCards.currentLines(c).map { it.token })
            assertTrue("old title-only grants cannot reveal the body", five.all { it.excerpt.isEmpty() })
            assertFalse(glance.getString("display_v2", "")!!.contains("合成摘要"))

            glance.edit().putBoolean("excerpts.$who", true).apply()
            publish(rows)
            val withBody = ReaderCards.currentLines(c)
            assertTrue(withBody.all { it.excerpt == "合成摘要" })
            val first = withBody.first()
            val preview = ReaderCards.preview(c, 320, 140).apply(c, android.widget.FrameLayout(c))
            val body = preview.findViewById<TextView>(R.id.inbox_row_excerpt)
            assertEquals(View.VISIBLE, body.visibility)
            assertEquals("合成摘要", body.text.toString())
            assertTrue(preview.findViewById<View>(R.id.inbox_row).hasOnClickListeners())
            assertTrue(preview.findViewById<View>(R.id.inbox_refresh).hasOnClickListeners())
            publish(rows, directory.fetchedAt + 60)
            assertEquals(first.token, ReaderCards.currentLines(c).first().token)

            val changed = rows[0].copy(entry = rows[0].entry.copy(
                summary = rows[0].entry.title + " Community Unconfirmed 新的合成节选",
            ))
            publish(listOf(changed) + rows.drop(1))
            assertEquals("新的合成节选", ReaderCards.currentLines(c).first().excerpt)
            assertNull(ReaderCards.claimTarget(c, first.token))
            glance.edit().putBoolean("excerpts.$who", false).apply()
            publish(rows)
            assertTrue(ReaderCards.currentLines(c).all { it.excerpt.isEmpty() })
            assertFalse(glance.getString("display_v2", "")!!.contains("合成摘要"))
            assertFalse(glance.getString("display_v2", "")!!.contains("新的合成节选"))
            glance.edit().putBoolean("excerpts.$who", true).apply()
            glance.edit().putInt("limit.$who", 15).apply()
            publish(rows)
            val fifteen = ReaderCards.currentLines(c)
            assertEquals(15, fifteen.size)
            assertTrue(readerRowMeta(fifteen[14]).startsWith("河岸观察 · "))

            // Same titles/count but different IDs must replace row targets, not reuse stale tokens.
            val beforeIds = fifteen.map { it.token }
            val retitled = rows.map { it.copy(entry = it.entry.copy(id = "new-" + it.entry.id)) }
            publish(retitled)
            val after = ReaderCards.currentLines(c)
            assertEquals(15, after.size)
            assertTrue(beforeIds.toSet().intersect(after.map { it.token }.toSet()).isEmpty())
            assertEquals("new-" + rows[0].entry.id, ReaderCards.claimTarget(c, after[0].token))
            assertNull(ReaderCards.claimTarget(c, beforeIds[0]))
            assertNull(ReaderCards.claimTarget(c, "not-a-token"))
            assertNull(ReaderCards.claimTarget(c, "f".repeat(24)))

            val intent = Intent(c, MainActivity::class.java)
                .setAction(Destination.READ_YOU.action)
                .setData(android.net.Uri.parse("litz://rss-widget/" + after[0].token))
                .putExtra(ReaderCards.ARTICLE_TOKEN, after[0].token)
            val rendered = intent.toUri(Intent.URI_INTENT_SCHEME)
            assertFalse(rendered.contains("new-" + rows[0].entry.id))
            assertFalse(rendered.contains(rows[0].entry.title))
            assertFalse(rendered.contains(rows[0].entry.summary))
            assertFalse(rendered.contains(who))
            assertEquals(after[0].token, ReaderCards.consumeArticle(intent))
            assertNull(ReaderCards.consumeArticle(intent))

            glance.edit().putBoolean("titles.$who", false).apply()
            publish(retitled)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertEquals("打开最新文章", ReaderCards.sample(c).message)
            assertNull(ReaderCards.claimTarget(c, after[0].token))
            assertFalse(glance.getString("display_v2", "")!!.contains("合成摘要"))
            val privacyView = ReaderCards.preview(c, 320, 140)
                .apply(c, android.widget.FrameLayout(c)) as android.view.ViewGroup
            assertNull(privacyView.findViewById<View>(R.id.inbox_row_excerpt))
            assertEquals("打开最新文章",
                privacyView.findViewById<android.widget.TextView>(R.id.inbox_message).text.toString())

            glance.edit().putBoolean("titles.$who", true).putInt("limit.$who", 15)
                .putString("mode.$who", "Unread").apply()
            publish(rows.map { it.copy(entry = it.entry.copy(unread = false)) })
            val zero = ReaderCards.sample(c)
            assertTrue(zero.title.endsWith("0"))
            assertEquals("暂时没有匹配的文章", zero.message)
            assertTrue(zero.lines.isEmpty())

            glance.edit().putString("mode.$who", "All").apply()
            publish(retitled)
            val sample = ReaderCards.sample(c)
            assertTrue(sample.sync.contains("上次同步"))
            assertEquals(directory.fetchedAt, sample.syncedAt)
            val liveToken = ReaderCards.currentLines(c)[0].token
            ReaderCards.clear(c)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, liveToken))

            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            publish(retitled)
            val accountToken = ReaderCards.currentLines(c)[0].token
            glance.edit().putBoolean("enabled.$who", false).apply()
            assertNull(ReaderCards.claimTarget(c, accountToken))
            sections.edit().putBoolean(Part.READ_YOU.name, false).apply()
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            assertNull(ReaderCards.claimTarget(c, accountToken))
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, other)
            assertNull(ReaderCards.claimTarget(c, accountToken))
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            val nowMs = System.currentTimeMillis() + 100_000L
            assertTrue(ReaderCards.allowWidgetRefresh(c, nowMs))
            assertFalse(ReaderCards.allowWidgetRefresh(c, nowMs + 1_000L))
            assertTrue(ReaderCards.allowWidgetRefresh(c, nowMs + 3_100L))
        } finally {
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetScrollsOffscreenRowsAndConfigShowsSourcePlans() = runBlocking {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 31)
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val who = readerScope("fixture", "w76-scroll", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val directory = RssSnapshot(
                listOf(FeedCategory(9, "自然笔记")),
                listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
                now - 120,
            )
            val rows = (0 until 15).map { i ->
                Story(
                    RssEntry("w76-scroll-$i", 81L, "合成滚动标题 $i", "https://example.invalid/$i",
                        now - 3600L - i * 60L, "摘要", true, false, null, null),
                    if (i % 2 == 0) "河岸观察" else "湿地画报", "自然笔记", 9L, Kind.entries.first(),
                )
            }
            ReaderCards.publish(c, who, ReaderShelf(rows = rows, directory = directory))
            val scrollRows = requireNotNull(ReaderCards.scrollRowsForTest(c, 320, 140)) {
                "standard card must use scrollable rows"
            }
            assertEquals(15, scrollRows.size)
            assertEquals(rows.map { it.entry.id }, scrollRows.map { it.line.id })
            // Pure real-size scroll geometry only; real host row clicks are covered by AppWidgetHost tests.
            val list = android.widget.ListView(c)
            list.adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = scrollRows.size
                override fun getItem(position: Int): Any = scrollRows[position]
                override fun getItemId(position: Int): Long = scrollRows[position].stableId
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup?): android.view.View =
                    scrollRows[position].view.apply(c, parent ?: android.widget.FrameLayout(c))
            }
            ui.setContent {
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { list },
                        modifier = Modifier.fillMaxWidth().height(140.dp),
                    )
                }
            }
            ui.waitForIdle()
            ui.runOnUiThread { list.setSelection(14) }
            ui.waitForIdle()
            assertTrue("list must scroll past the first screen", list.firstVisiblePosition > 0)
            val pos = list.lastVisiblePosition.coerceAtMost(14)
            assertTrue("offscreen row must be reachable", pos >= 12)

            val plan = ReaderPlan(minutes = 30, wifi = true,
                intervals = mapOf(82L to 0), notify = false)
            val shelf = ReaderShelf(rows = rows, directory = directory)
            val single = readerCardScheduleSummary(ReaderFace(enabled = true, titles = true, source = 81), shelf, plan)
            assertTrue(single.contains("河岸观察 30 分钟"))
            assertTrue(single.contains("后台最短 15 分钟"))
            assertTrue(single.contains("仅 Wi-Fi"))
            val multi = readerCardScheduleSummary(ReaderFace(enabled = true, titles = true), shelf, plan)
            assertTrue(multi.contains("默认 30 分钟"))
            assertTrue(multi.contains("河岸观察 30 分钟"))
            assertTrue(multi.contains("湿地画报 仅手动"))
            val manual = readerCardScheduleSummary(ReaderFace(enabled = true, titles = true), shelf, ReaderPlan())
            assertTrue(manual.contains("仅手动"))
            assertFalse(manual.contains("后台最短 15 分钟"))
            val onOpen = readerCardScheduleSummary(ReaderFace(enabled = true, titles = true), shelf, ReaderPlan(onStart = true))
            assertTrue(onOpen.contains("打开最新文章时同步"))
            assertFalse(onOpen.contains("仅手动"))
            ReaderSchedule.save(c, who, ReaderPlan(onStart = true))
            assertTrue(ReaderCards.sample(c).sync.contains("打开时同步"))
            ReaderSchedule.save(c, who, ReaderPlan())
        } finally {
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetSyncUpdatesEvenWithNotificationsOffAndReadStar() = runBlocking {
        val remote = fixture()
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        var session: ReaderSession? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, remote.account)
            ReaderSchedule.save(c, remote.account,
                ReaderPlan(minutes = 30, wifi = false, charging = false, notify = false))
            assertFalse(ReaderSchedule.plan(c, remote.account).notify)
            val reader = ReaderSession(c, remote).also { session = it }
            reader.open()
            reader.sync(remote.account, null)
            ReaderCards.save(c, reader, ReaderFace(enabled = true, mode = ViewMode.All, titles = true, limit = 15))
            val synced = ReaderCards.currentLines(c)
            assertTrue("sync must arrive at the widget", synced.isNotEmpty())
            val tokens = synced.map { it.token }
            val target = reader.shelf.value.rows.first()
            // Re-sending the same effective unread state must not rotate title targets.
            reader.update(remote.account, listOf(RssMutation(target.entry.id, read = false)))
            assertEquals("no-op read commit must keep title targets",
                tokens, ReaderCards.currentLines(c).map { it.token })
            assertTrue(reader.shelf.value.rows.first().entry.unread)
            // RssMutation.read is the desired read state: an unread row must send true.
            reader.update(remote.account, listOf(RssMutation(target.entry.id, read = target.entry.unread)))
            val afterRead = ReaderCards.currentLines(c)
            assertTrue("read commit must refresh row targets",
                tokens.toSet().intersect(afterRead.map { it.token }.toSet()).isEmpty())
            assertEquals("read refresh must keep the same ordered articles",
                synced.map { it.id }, afterRead.map { it.id })
            afterRead.forEach { line ->
                assertEquals("new read token must keep its own article target",
                    line.id, ReaderCards.claimTarget(c, line.token))
            }
            val readTokens = afterRead.map { it.token }
            reader.update(remote.account, listOf(RssMutation(target.entry.id, starred = !target.entry.starred)))
            val afterStar = ReaderCards.currentLines(c)
            assertTrue("star commit must refresh row targets",
                readTokens.toSet().intersect(afterStar.map { it.token }.toSet()).isEmpty())
            assertEquals(afterRead.map { it.id }, afterStar.map { it.id })
            afterStar.forEach { line ->
                assertEquals("new star token must keep its own article target",
                    line.id, ReaderCards.claimTarget(c, line.token))
            }

            val oldPage = remote.page
            val arrival = remote.story.copy(
                id = "arrival-w76", title = remote.story.title, unread = true, published = remote.now + 1,
            )
            remote.page = { RssBatch(listOf(arrival) + remote.rows, null) }
            try {
                reader.sync(remote.account, null)
            } finally {
                remote.page = oldPage
            }
            val arrived = ReaderCards.currentLines(c)
            assertTrue("same-title new ID must arrive with a fresh target",
                arrived.any { ReaderCards.claimTarget(c, it.token) == "arrival-w76" })
            assertTrue("sync arrival must replace old targets",
                afterStar.map { it.token }.toSet().intersect(arrived.map { it.token }.toSet()).isEmpty())
        } finally {
            session?.stop()
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetFiltersByScopeKindUnreadStarAndRevocationClearsRows() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val who = readerScope("fixture", "w76-filter", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val directory = RssSnapshot(
            listOf(FeedCategory(9, "自然笔记"), FeedCategory(10, "城市观察")),
            listOf(
                Feed(81, "河岸观察", "", 0, false, 9),
                Feed(82, "湿地画报", "", 0, false, 9),
                Feed(91, "城市周刊", "", 0, false, 10),
            ),
            now - 300,
        )
        fun story(id: String, feed: Long, title: String, source: String, folder: String, category: Long,
                  unread: Boolean, starred: Boolean, section: Kind? = null) = Story(
            RssEntry(id, feed, title, "https://example.invalid/$id", now - 900, "合成摘要", unread, starred, null, null),
            source, folder, category, Kind.Article, section = section,
        )
        val stories = listOf(
            story("filter-a", 81, "合成潮汐观察", "河岸观察", "自然笔记", 9, true, false),
            story("filter-b", 82, "合成海岸清晨", "湿地画报", "自然笔记", 9, false, true),
            story("filter-c", 91, "合成城市来信", "城市周刊", "城市观察", 10, true, true, Kind.Video),
            story("filter-d", 91, "合成已读来信", "城市周刊", "城市观察", 10, false, false),
        )
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            fun publish(list: List<Story> = stories, at: Long = directory.fetchedAt) {
                ReaderCards.publish(c, who, ReaderShelf(rows = list, directory = directory.copy(fetchedAt = at)))
            }
            fun ids() = ReaderCards.currentLines(c).map { it.id }

            publish()
            assertEquals(listOf("filter-a", "filter-b", "filter-c", "filter-d"), ids())

            glance.edit().putString("mode.$who", "Unread").apply()
            publish()
            assertEquals(listOf("filter-a", "filter-c"), ids())
            assertEquals("未读 2", ReaderCards.sample(c).title)

            glance.edit().putString("mode.$who", "Stars").apply()
            publish()
            assertEquals(listOf("filter-b", "filter-c"), ids())
            assertEquals("星标 2", ReaderCards.sample(c).title)

            glance.edit().putString("mode.$who", "All").putLong("feed.$who", 81L).apply()
            publish()
            assertEquals(listOf("filter-a"), ids())
            assertEquals("河岸观察", ReaderCards.sample(c).scope)

            glance.edit().putLong("feed.$who", 0L).putLong("folder.$who", 10L).apply()
            publish()
            assertEquals(listOf("filter-c", "filter-d"), ids())
            assertEquals("城市观察", ReaderCards.sample(c).scope)

            glance.edit().putLong("folder.$who", -1L).putString("kind.$who", Kind.Video.code).apply()
            publish()
            assertEquals(listOf("filter-c"), ids())
            assertEquals(Kind.Video.label, ReaderCards.sample(c).scope)

            val videoToken = ReaderCards.currentLines(c).single().token
            assertEquals("filter-c", ReaderCards.claimTarget(c, videoToken))
            glance.edit().remove("kind.$who").putString("mode.$who", "Unread").apply()
            publish()
            assertNull(ReaderCards.claimTarget(c, videoToken))
            assertEquals(listOf("filter-a", "filter-c"), ids())

            glance.edit().putString("mode.$who", "All").apply()
            publish()
            val syncAt = now - 300L
            assertEquals(syncAt, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.sample(c).sync.contains("上次同步"))
            val before = ReaderCards.currentLines(c).map { it.token }
            val renamed = stories.map { it.copy(entry = it.entry.copy(id = "next-" + it.entry.id)) }
            publish(renamed, 0L)
            assertEquals(syncAt, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.sample(c).sync.contains("上次同步"))
            assertTrue(before.toSet().intersect(ReaderCards.currentLines(c).map { it.token }.toSet()).isEmpty())
            val newer = ReaderCards.currentLines(c).first { it.id == "next-filter-a" }
            assertEquals("next-filter-a", ReaderCards.claimTarget(c, newer.token))

            val liveToken = newer.token
            sections.edit().putBoolean(Part.READ_YOU.name, false).apply()
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            assertTrue(ReaderCards.sample(c).lines.isEmpty())
            assertTrue(ReaderCards.sample(c).message?.contains("资料已保留") == true)
            assertNull(ReaderCards.claimTarget(c, liveToken))
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()

            ReaderSchedule.changed(c, null)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, liveToken))
            assertFalse(ReaderCards.content(c, 150).second.contains("合成潮汐观察"))
        } finally {
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetFreshnessOnlyKeepsTargetsAndDoesNotInvalidateWholeCard() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val who = readerScope("fixture", "w76-fresh", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val directory = RssSnapshot(
            listOf(FeedCategory(9, "自然笔记")),
            listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
            now - 120,
        )
        val rows = (0 until 15).map { i ->
            Story(
                RssEntry("w76-fresh-$i", 81L, "合成新鲜度标题 $i", "https://example.invalid/$i",
                    now - 3600L - i * 60L, "合成摘要", true, false, null, null),
                if (i % 2 == 0) "河岸观察" else "湿地画报", "自然笔记", 9L, Kind.entries.first(),
            )
        }
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            fun publish(at: Long) {
                ReaderCards.publish(c, who, ReaderShelf(rows = rows, directory = directory.copy(fetchedAt = at)))
            }

            publish(directory.fetchedAt)
            val initialTokens = ReaderCards.currentLines(c).map { it.token }
            assertEquals(15, initialTokens.size)
            val revisionBefore = WidgetListChanges.revision.value

            val nextSync = directory.fetchedAt + 1L
            publish(nextSync)
            assertEquals("timestamp-only successful sync must keep row targets",
                initialTokens, ReaderCards.currentLines(c).map { it.token })
            val refreshed = ReaderCards.sample(c)
            assertEquals(nextSync, refreshed.syncedAt)
            assertTrue(refreshed.sync.contains("上次同步"))
            assertEquals("timestamp-only sync must not invalidate the whole card",
                revisionBefore, WidgetListChanges.revision.value)
            assertEquals(rows.first().entry.id, ReaderCards.claimTarget(c, initialTokens.first()))

            // A failed cache re-publish cannot fake a newer successful sync time.
            publish(0L)
            assertEquals(nextSync, ReaderCards.sample(c).syncedAt)
            assertEquals(initialTokens, ReaderCards.currentLines(c).map { it.token })
            assertEquals(revisionBefore, WidgetListChanges.revision.value)
        } finally {
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetDisableClearsCacheAndReenableNeverRestoresOldRowsOrTargets() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w76-disable", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val directory = RssSnapshot(
            listOf(FeedCategory(9, "自然笔记")),
            listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
            now - 120,
        )
        val rows = (0 until 5).map { i ->
            Story(
                RssEntry("w76-disable-$i", 81L, "合成停用标题 $i", "https://example.invalid/$i",
                    now - 3600L - i * 60L, "合成摘要", true, false, null, null),
                if (i % 2 == 0) "河岸观察" else "湿地画报", "自然笔记", 9L, Kind.entries.first(),
            )
        }
        val readerData = readerDatabase(c, who)
        try {
            readerData.parentFile?.mkdirs()
            readerData.writeText("synthetic-reader-data")
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            ReaderCards.publish(c, who, ReaderShelf(rows = rows, directory = directory))
            val oldTitle = rows.first().entry.title
            val oldToken = ReaderCards.currentLines(c).first().token
            assertTrue(ReaderCards.content(c, 150).second.contains(oldTitle))
            assertEquals(rows.first().entry.id, ReaderCards.claimTarget(c, oldToken))

            Part.READ_YOU.change(c, false)
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, oldToken))
            assertFalse(glance.contains("display_v2"))
            assertFalse(glance.contains("targets"))
            assertFalse(glance.contains("account"))
            assertFalse(glance.contains("title"))
            // The card preference stays local/editable, and reader account data is untouched.
            assertTrue(glance.getBoolean("enabled.$who", false))
            assertEquals("All", glance.getString("mode.$who", null))
            assertEquals(15, glance.getInt("limit.$who", 5))
            assertEquals("synthetic-reader-data", readerData.readText())

            Part.READ_YOU.change(c, true)
            assertTrue("re-enable without a new sync must not restore old rows",
                ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, oldToken))
            assertFalse(ReaderCards.content(c, 150).second.contains(oldTitle))
            assertEquals("最新文章", ReaderCards.sample(c).title)
            assertTrue(glance.getBoolean("enabled.$who", false))

            ReaderCards.publish(c, who, ReaderShelf(rows = rows, directory = directory))
            val published = ReaderCards.currentLines(c)
            assertTrue(published.isNotEmpty())
            assertFalse(oldToken in published.map { it.token })
            assertNull(ReaderCards.claimTarget(c, oldToken))

            // A late publish arriving after the module was switched off cannot refill old cache.
            sections.edit().putBoolean(Part.READ_YOU.name, false).apply()
            ReaderCards.publish(c, who, ReaderShelf(rows = rows, directory = directory))
            assertFalse(glance.contains("display_v2"))
            assertFalse(glance.contains("targets"))
            assertFalse(glance.contains("account"))
            assertFalse(glance.contains("title"))
            assertNull(ReaderCards.claimTarget(c, published.first().token))
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            assertEquals("最新文章", ReaderCards.sample(c).title)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, published.first().token))
            ReaderCards.publish(c, who, ReaderShelf(rows = rows, directory = directory))
            val refreshed = ReaderCards.currentLines(c).first().token

            // Simulate a process restart with the module still off and stale card keys present.
            sections.edit().putBoolean(Part.READ_YOU.name, false).apply()
            ReaderCards.redraw(c)
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            assertFalse(glance.contains("display_v2"))
            assertFalse(glance.contains("targets"))
            assertFalse(glance.contains("account"))
            assertNull(ReaderCards.claimTarget(c, refreshed))
            assertEquals("synthetic-reader-data", readerData.readText())
            Part.READ_YOU.change(c, true)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, refreshed))
        } finally {
            readerData.delete()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshBroadcastUsesBackgroundWorkKeepsCadenceAndDebounces() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val who = readerScope("fixture", "w5311-refresh", java.util.UUID.randomUUID().toString())
        val wm = WorkManager.getInstance(c)
        val delivered = CopyOnWriteArrayList<Pair<WorkRequest, Data>>()
        fun manualWork(exclude: Set<java.util.UUID> = emptySet()): WorkInfo? {
            val deadline = SystemClock.uptimeMillis() + 5_000L
            while (SystemClock.uptimeMillis() < deadline) {
                val infos = wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                    .get(5, TimeUnit.SECONDS)
                infos.firstOrNull { it.id !in exclude }?.let { return it }
                SystemClock.sleep(50)
            }
            return null
        }
        try {
            ReaderSchedule.widgetRefreshObserver = { request, input -> delivered.add(request to input) }
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().remove("refreshAt").apply()
            val plan = ReaderPlan(
                minutes = 30, wifi = true, charging = false, notify = false, onStart = true,
                intervals = mapOf(82L to 0),
            )
            ReaderSchedule.save(c, who, plan)
            val beforePlan = ReaderSchedule.plan(c, who)
            fun periodicIds(): List<java.util.UUID> {
                val deadline = SystemClock.uptimeMillis() + 5_000L
                while (SystemClock.uptimeMillis() < deadline) {
                    val ids = wm.getWorkInfosForUniqueWork("rss-reader-periodic")
                        .get(5, TimeUnit.SECONDS).filter { !it.state.isFinished }.map { it.id }
                    if (ids.isNotEmpty()) return ids
                    SystemClock.sleep(50)
                }
                return emptyList()
            }
            val beforePeriodic = periodicIds()
            assertTrue("automatic cadence must have periodic work before manual refresh",
                beforePeriodic.isNotEmpty())
            val beforeWork = wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                .get(5, TimeUnit.SECONDS).map { it.id }.toSet()
            val broadcast = Intent(c, ReaderCardProvider::class.java)
                .setAction(ReaderCards.REFRESH_ACTION)
            val started = SystemClock.elapsedRealtime()
            ReaderCardProvider().onReceive(c, broadcast)
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("refresh broadcast must return without waiting for sync: ${elapsed}ms",
                elapsed < 3_000L)
            val work = requireNotNull(manualWork(beforeWork)) { "refresh broadcast did not enqueue background work" }
            val deliveredRequest = requireNotNull(delivered.firstOrNull()) {
                "refresh broadcast did not deliver a WorkRequest"
            }
            val request = deliveredRequest.first
            assertEquals("observed WorkRequest must be the delivered WorkInfo", work.id, request.id)
            assertEquals("manual refresh must use only the framework worker tag and module tag",
                expectedWidgetRefreshTags(), work.tags)
            assertTrue("manual refresh must keep the module cancellation tag",
                work.tags.contains("part-" + Part.READ_YOU.name))
            val requestInput = deliveredRequest.second
            assertEquals("manual refresh work must carry only a random revision",
                setOf("revision"), requestInput.getKeyValueMap().keys)
            val revision = requireNotNull(requestInput.getString("revision"))
            assertTrue(revision.matches(Regex("[0-9a-f-]{36}")))
            assertEquals("manual refresh must not change the chosen plan", beforePlan, ReaderSchedule.plan(c, who))
            assertEquals("manual refresh must not disturb periodic work",
                beforePeriodic,
                periodicIds())

            val workId = work.id
            ReaderCardProvider().onReceive(c, broadcast)
            val duplicate = requireNotNull(manualWork(beforeWork))
            assertEquals("three-second debounce must keep one background request", workId, duplicate.id)
            assertEquals("debounced click must not deliver another WorkRequest", 1, delivered.size)
            assertEquals(revision, requestInput.getString("revision"))
            assertEquals(
                "three-second debounce must not create a second WorkInfo",
                1L,
                wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                    .get(5, TimeUnit.SECONDS).count { it.id !in beforeWork }.toLong(),
            )

            assertTrue(ReaderSchedule.manualRefreshSucceeded("手动刷新完成 · 12 篇"))
            for (failed in listOf(
                "",
                "手动刷新失败",
                "手动刷新超时",
                "部分来源读取失败",
                "手动刷新完成",
                "手动刷新完成 · 失败",
            )) {
                assertFalse("failure must never report success: '$failed'",
                    ReaderSchedule.manualRefreshSucceeded(failed))
            }
        } finally {
            ReaderSchedule.widgetRefreshObserver = null
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshBackgroundWorkRejectsOldAccountAndDisabledModule() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-refresh-a", java.util.UUID.randomUUID().toString())
        val other = readerScope("fixture", "w5311-refresh-b", java.util.UUID.randomUUID().toString())
        val wm = WorkManager.getInstance(c)
        val delivered = CopyOnWriteArrayList<Pair<WorkRequest, Data>>()
        fun manualWork(exclude: Set<java.util.UUID> = emptySet()): WorkInfo? {
            val deadline = SystemClock.uptimeMillis() + 5_000L
            while (SystemClock.uptimeMillis() < deadline) {
                val infos = wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                    .get(5, TimeUnit.SECONDS)
                infos.firstOrNull { it.id !in exclude }?.let { return it }
                SystemClock.sleep(50)
            }
            return null
        }
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            ReaderSchedule.widgetRefreshObserver = { request, input -> delivered.add(request to input) }
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().remove("refreshAt").apply()
            val beforeFirst = wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                .get(5, TimeUnit.SECONDS).map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val first = requireNotNull(manualWork(beforeFirst))
            val firstRequest = requireNotNull(delivered.getOrNull(0)?.first)
            assertEquals("first observed WorkRequest must match delivered WorkInfo", first.id, firstRequest.id)
            assertEquals("manual refresh must use only the framework worker tag and module tag",
                expectedWidgetRefreshTags(), first.tags)
            val firstInput = requireNotNull(delivered.getOrNull(0)?.second)
            assertEquals("manual refresh work must carry only a revision",
                setOf("revision"), firstInput.getKeyValueMap().keys)
            val firstRevision = requireNotNull(firstInput.getString("revision"))
            assertTrue(firstRevision.matches(Regex("[0-9a-f-]{36}")))
            ReaderSchedule.changed(c, other)
            assertEquals("account switch must reset old account throttle",
                0L, glance.getLong("refreshAt", 0L))
            assertEquals("account switch must invalidate queued manual refresh",
                "", withTimeout(5_000L) { ReaderSchedule.runWidgetRefresh(c, firstRevision) })

            val beforeSecond = wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                .get(5, TimeUnit.SECONDS).map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val second = requireNotNull(manualWork(beforeSecond))
            assertNotEquals("new account first refresh must enqueue a new task", first.id, second.id)
            val secondRequest = requireNotNull(delivered.getOrNull(1)?.first)
            assertEquals("second observed WorkRequest must match delivered WorkInfo", second.id, secondRequest.id)
            val secondInput = requireNotNull(delivered.getOrNull(1)?.second)
            assertEquals("new account refresh work must carry only a revision",
                setOf("revision"), secondInput.getKeyValueMap().keys)
            val secondRevision = requireNotNull(secondInput.getString("revision"))
            assertTrue(secondRevision.matches(Regex("[0-9a-f-]{36}")))
            assertNotEquals("new account request must use a fresh revision", firstRevision, secondRevision)
            assertEquals("account requests must stay inside the framework worker tag and one module tag",
                expectedWidgetRefreshTags(), second.tags)
            Part.READ_YOU.change(c, false)
            assertEquals("disabled RSS must not run queued manual refresh",
                "", withTimeout(5_000L) { ReaderSchedule.runWidgetRefresh(c, secondRevision) })
            assertTrue("disabled module revision must be invalidated",
                clock.getString("manualRevision", null) == null)
            assertFalse("disabled module active request must be cleared",
                clock.getBoolean("manualActive", false))
            val infos = wm.getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                .get(5, TimeUnit.SECONDS).filter { it.id !in beforeFirst }
            assertTrue("disabled/manual refresh must never be recorded as success",
                infos.none { it.state == WorkInfo.State.SUCCEEDED })
        } finally {
            ReaderSchedule.widgetRefreshObserver = null
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetRealHostCollectionClicksRowsReordersSwitchesAndStops() = runBlocking {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 31)
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-host-a", java.util.UUID.randomUUID().toString())
        val other = readerScope("fixture", "w5311-host-b", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val directory = RssSnapshot(
            listOf(FeedCategory(9, "自然笔记")),
            listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
            now - 120,
        )
        fun stories(prefix: String, titlePrefix: String) = (0 until 15).map { i ->
            Story(
                RssEntry("$prefix-$i", 81L, "$titlePrefix $i", "https://example.invalid/$i",
                    now - 3600L - i * 60L, "合成摘要", true, false, null, null),
                if (i % 2 == 0) "河岸观察" else "湿地画报", "自然笔记", 9L, Kind.entries.first(),
            )
        }
        val firstRows = stories("host-a", "宿主首屏标题")
        val otherRows = stories("host-b", "切号标题")
        val manager = AppWidgetManager.getInstance(c)
        val host = AppWidgetHost(c, 4095)
        val hostId = host.allocateAppWidgetId()
        val captured = CopyOnWriteArrayList<Intent>()
        val finished = java.util.concurrent.atomic.AtomicInteger(0)
        val app = c.applicationContext as Application
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is MainActivity) captured.add(Intent(activity.intent))
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is MainActivity) activity.finish()
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (activity is MainActivity) finished.incrementAndGet()
            }
        }
        app.registerActivityLifecycleCallbacks(lifecycle)
        var hostView: AppWidgetHostView? = null
        fun allViews(root: View): List<View> = buildList {
            add(root)
            if (root is ViewGroup) for (i in 0 until root.childCount) addAll(allViews(root.getChildAt(i)))
        }
        fun viewById(root: View, id: Int): View? = allViews(root).firstOrNull { it.id == id }
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear()
                .putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val component = ComponentName(c, ReaderCardProvider::class.java)
            assertTrue("real host bind must succeed", manager.bindAppWidgetIdIfAllowed(hostId, component))
            manager.updateAppWidgetOptions(hostId, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 320)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 320)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 140)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 140)
            })
            ReaderCards.publish(c, who, ReaderShelf(rows = firstRows, directory = directory))
            val info = requireNotNull(manager.getAppWidgetInfo(hostId))
            var created: AppWidgetHostView? = null
            ui.runOnUiThread {
                host.startListening()
                created = host.createView(ui.activity, hostId, info)
            }
            val hv = requireNotNull(created)
            hostView = hv
            val density = c.resources.displayMetrics.density
            val widthPx = (320f * density).toInt()
            val heightPx = (140f * density).toInt()
            ui.runOnUiThread {
                ui.activity.addContentView(hv, FrameLayout.LayoutParams(widthPx, heightPx))
                hv.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
                )
                hv.layout(0, 0, widthPx, heightPx)
            }
            fun waitHost(what: String, timeoutMs: Long = 8_000L, condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + timeoutMs
                while (SystemClock.uptimeMillis() < deadline) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    if (condition()) return
                    SystemClock.sleep(50)
                }
                assertTrue("timed out waiting for $what", condition())
            }
            fun currentList(): ListView? = viewById(hv, R.id.inbox_list) as? ListView
            waitHost("real host collection") {
                currentList()?.adapter?.count == 15
            }
            val initialList = requireNotNull(currentList())
            val template = requireNotNull(initialList.tag as? PendingIntent) {
                "real host collection has no PendingIntent template"
            }
            assertTrue("collection template must launch the foreground activity", template.isActivity())
            assertEquals(c.packageName, template.creatorPackage)
            val templateIntent = ReaderCards.collectionOpenIntent(c)
            assertEquals(Destination.READ_YOU.action, templateIntent.action)
            assertEquals(MainActivity::class.java.name, templateIntent.component?.className)
            assertNull(templateIntent.data)
            assertFalse(templateIntent.hasExtra(ReaderCards.ARTICLE_TOKEN))

            fun awaitHostRow(
                what: String,
                position: Int,
                expectedTitle: String,
                expectedMeta: String? = null,
                action: ((ListView, View) -> Unit)? = null,
            ) {
                var attempts = 0
                var lastSet = 0L
                var done = false
                var diagnostic = ""
                fun requestPosition(rows: ListView?) {
                    if (rows == null) return
                    val now = SystemClock.uptimeMillis()
                    if (attempts == 0 || (attempts < 2 && now - lastSet >= 500L &&
                            rows.isLaidOut && !rows.isLayoutRequested)
                    ) {
                        attempts++
                        lastSet = now
                        rows.setSelection(position)
                    }
                }
                ui.runOnUiThread { requestPosition(currentList()) }
                fun probeAndActOnce(): Boolean {
                    if (done) return true
                    var ready = false
                    ui.runOnUiThread {
                        if (done) {
                            ready = true
                            return@runOnUiThread
                        }
                        val rows = currentList()
                        if (rows == null) {
                            diagnostic = "row=$position expected='$expectedTitle' real host list missing"
                            return@runOnUiThread
                        }
                        val first = rows.firstVisiblePosition
                        val last = rows.lastVisiblePosition
                        val count = rows.adapter?.count ?: -1
                        val child = if (position in first..last) rows.getChildAt(position - first) else null
                        val titleView = child?.let { viewById(it, R.id.inbox_row_title) as? TextView }
                        val metaView = child?.let { viewById(it, R.id.inbox_row_meta) as? TextView }
                        val rowVisible = android.graphics.Rect().let { rect ->
                            child != null && child.getGlobalVisibleRect(rect) &&
                                rect.width() > 0 && rect.height() > 0
                        }
                        val titleVisible = android.graphics.Rect().let { rect ->
                            titleView != null && titleView.getGlobalVisibleRect(rect) &&
                                rect.width() > 0 && rect.height() > 0
                        }
                        val metaText = metaView?.text?.toString()
                        val geometryReady = child != null && child.isLaidOut &&
                            child.width > 0 && child.height > 0 && rowVisible &&
                            titleView != null && titleView.isLaidOut &&
                            titleView.width > 0 && titleView.height > 0 && titleVisible &&
                            !rows.isLayoutRequested
                        val titleReady = titleView?.text?.toString() == expectedTitle
                        val metaReady = metaView != null &&
                            (expectedMeta == null || metaText == expectedMeta) &&
                            (metaView.visibility != View.VISIBLE ||
                                (metaView.isLaidOut && metaView.width > 0 && metaView.height > 0 &&
                                    android.graphics.Rect().let { rect ->
                                        metaView.getGlobalVisibleRect(rect) &&
                                            rect.width() > 0 && rect.height() > 0
                                    }))
                        if (geometryReady && titleReady && metaReady) {
                            done = true
                            if (action != null) action(rows, checkNotNull(child))
                            ready = true
                            return@runOnUiThread
                        }
                        diagnostic = buildString {
                            append("row=$position expected='$expectedTitle' visible=$first..$last count=$count")
                            append(" child=${child != null} childLaidOut=${child?.isLaidOut}")
                            append(" childSize=${child?.width}x${child?.height} rowVisible=$rowVisible")
                            append(" title='${titleView?.text}' titleLaidOut=${titleView?.isLaidOut}")
                            append(" titleSize=${titleView?.width}x${titleView?.height} titleVisible=$titleVisible")
                            append(" meta='$metaText' metaVisible=${metaView?.visibility == View.VISIBLE}")
                            append(" layoutRequested=${rows.isLayoutRequested} attempts=$attempts")
                        }
                        if (!geometryReady) requestPosition(rows)
                    }
                    return ready
                }
                try {
                    waitHost(what) { probeAndActOnce() }
                } catch (failure: AssertionError) {
                    throw AssertionError("timed out waiting for $what: $diagnostic", failure)
                }
            }
            fun awaitFirstTitle(expected: String) {
                awaitHostRow("host row order update to '$expected'", 0, expected)
            }
            fun clickHostRow(position: Int, expected: ReaderCardLine) {
                captured.clear()
                val expectedFinished = finished.get() + 1
                val fill = ReaderCards.articleFillInIntent(expected.token)
                assertEquals("litz://rss-widget/${expected.token}", fill.dataString)
                assertEquals(expected.token, fill.getStringExtra(ReaderCards.ARTICLE_TOKEN))
                assertNull(fill.action)
                assertNull(fill.component)
                awaitHostRow(
                    "real host click row $position",
                    position,
                    expected.title,
                    readerRowMeta(expected),
                ) { rows, child ->
                    rows.performItemClick(child, position, rows.adapter.getItemId(position))
                }
                waitHost("real host click row $position") {
                    captured.isNotEmpty() && finished.get() >= expectedFinished
                }
                val launched = captured.first()
                assertEquals(Destination.READ_YOU.action, launched.action)
                assertEquals(MainActivity::class.java.name, launched.component?.className)
                val uri = requireNotNull(launched.data)
                assertEquals("litz", uri.scheme)
                assertEquals("rss-widget", uri.host)
                val token = requireNotNull(uri.lastPathSegment)
                assertEquals(expected.token, token)
                assertEquals(expected.token, launched.getStringExtra(ReaderCards.ARTICLE_TOKEN))
                assertEquals(expected.id, ReaderCards.claimTarget(c, token))
                val rendered = launched.toUri(Intent.URI_INTENT_SCHEME)
                assertFalse(rendered.contains(expected.title))
                assertFalse(rendered.contains(expected.id))
                assertFalse(rendered.contains(who))
                val replay = Intent(launched)
                assertEquals(expected.token, ReaderCards.consumeArticle(replay))
                assertNull(ReaderCards.consumeArticle(replay))
            }

            val invalidFill = ReaderCards.articleFillInIntent("not-a-token")
            assertNull(invalidFill.data)
            assertNull(invalidFill.action)
            assertNull(invalidFill.getStringExtra(ReaderCards.ARTICLE_TOKEN))
            val initial = ReaderCards.currentLines(c)
            assertEquals(15, initial.size)
            clickHostRow(5, initial[5])
            clickHostRow(14, initial[14])
            val oldTokens = initial.map { it.token }

            val reversedRows = firstRows.reversed()
            ReaderCards.publish(c, who, ReaderShelf(rows = reversedRows, directory = directory))
            val reordered = ReaderCards.currentLines(c)
            assertEquals(15, reordered.size)
            assertTrue("reordered rows must rotate tokens", oldTokens.toSet().intersect(reordered.map { it.token }.toSet()).isEmpty())
            assertNull(ReaderCards.claimTarget(c, oldTokens[5]))
            assertNull(ReaderCards.claimTarget(c, oldTokens[14]))
            awaitFirstTitle(reversedRows.first().entry.title)
            clickHostRow(5, reordered[5])
            clickHostRow(14, reordered[14])

            ReaderSchedule.changed(c, other)
            glance.edit().clear()
                .putBoolean("enabled.$other", true).putString("mode.$other", "All")
                .putLong("feed.$other", 0L).putLong("folder.$other", -1L)
                .putBoolean("titles.$other", true).putInt("limit.$other", 15).apply()
            ReaderCards.publish(c, other, ReaderShelf(rows = otherRows, directory = directory))
            val switched = ReaderCards.currentLines(c)
            assertEquals(15, switched.size)
            assertTrue("account switch must invalidate old targets",
                reordered.map { it.token }.toSet().intersect(switched.map { it.token }.toSet()).isEmpty())
            assertNull(ReaderCards.claimTarget(c, reordered[5].token))
            assertNull(ReaderCards.claimTarget(c, reordered[14].token))
            awaitFirstTitle(otherRows.first().entry.title)
            clickHostRow(5, switched[5])
            clickHostRow(14, switched[14])

            val liveTokens = ReaderCards.currentLines(c).map { it.token }
            Part.READ_YOU.change(c, false)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            liveTokens.forEach { assertNull(ReaderCards.claimTarget(c, it)) }
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            assertEquals(Destination.SETTINGS.action, ReaderCards.collectionOpenIntent(c).action)
            waitHost("disabled host card") {
                var title: String? = null
                ui.runOnUiThread {
                    title = (viewById(hv, R.id.inbox_title) as? TextView)?.text?.toString()
                }
                title == "RSS 已停用"
            }
        } finally {
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            hostView?.let { hv ->
                ui.runOnUiThread { (hv.parent as? ViewGroup)?.removeView(hv) }
            }
            runCatching { host.stopListening() }
            runCatching { host.deleteAppWidgetId(hostId) }
            runCatching { host.deleteHost() }
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun articleWidgetRealHostStaleRowsOnlyOpenOrdinaryListAfterStateChanges() = runBlocking {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 31)
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-stale-a", java.util.UUID.randomUUID().toString())
        val other = readerScope("fixture", "w5311-stale-b", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val directory = RssSnapshot(
            listOf(FeedCategory(9, "自然笔记")),
            listOf(Feed(81, "河岸观察", "", 0, false, 9)),
            now - 120,
        )
        fun stories(prefix: String, titlePrefix: String) = (0 until 15).map { i ->
            Story(
                RssEntry("$prefix-$i", 81L, "$titlePrefix $i", "https://example.invalid/$i",
                    now - 3600L - i * 60L, "合成摘要", true, false, null, null),
                "河岸观察", "自然笔记", 9L, Kind.entries.first(),
            )
        }
        val firstRows = stories("stale-a", "旧宿主标题")
        val otherRows = stories("stale-b", "切号新宿主标题")
        val manager = AppWidgetManager.getInstance(c)
        val host = AppWidgetHost(c, 4094)
        val hostId = host.allocateAppWidgetId()
        val captured = CopyOnWriteArrayList<Intent>()
        val finished = java.util.concurrent.atomic.AtomicInteger(0)
        val app = c.applicationContext as Application
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is MainActivity) captured.add(Intent(activity.intent))
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is MainActivity) activity.finish()
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (activity is MainActivity) finished.incrementAndGet()
            }
        }
        app.registerActivityLifecycleCallbacks(lifecycle)
        var hostView: AppWidgetHostView? = null
        fun allViews(root: View): List<View> = buildList {
            add(root)
            if (root is ViewGroup) for (i in 0 until root.childCount) addAll(allViews(root.getChildAt(i)))
        }
        fun viewById(root: View, id: Int): View? = allViews(root).firstOrNull { it.id == id }
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val component = ComponentName(c, ReaderCardProvider::class.java)
            assertTrue("real host bind must succeed", manager.bindAppWidgetIdIfAllowed(hostId, component))
            manager.updateAppWidgetOptions(hostId, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 320)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 320)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 140)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 140)
            })
            ReaderCards.publish(c, who, ReaderShelf(rows = firstRows, directory = directory))
            val info = requireNotNull(manager.getAppWidgetInfo(hostId))
            var created: AppWidgetHostView? = null
            ui.runOnUiThread {
                host.startListening()
                created = host.createView(ui.activity, hostId, info)
            }
            val hv = requireNotNull(created)
            hostView = hv
            val density = c.resources.displayMetrics.density
            val widthPx = (320f * density).toInt()
            val heightPx = (140f * density).toInt()
            ui.runOnUiThread {
                ui.activity.addContentView(hv, FrameLayout.LayoutParams(widthPx, heightPx))
                hv.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
                )
                hv.layout(0, 0, widthPx, heightPx)
            }
            fun waitHost(what: String, timeoutMs: Long = 8_000L, condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + timeoutMs
                while (SystemClock.uptimeMillis() < deadline) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    if (condition()) return
                    SystemClock.sleep(50)
                }
                assertTrue("timed out waiting for $what", condition())
            }
            fun list(): ListView? = viewById(hv, R.id.inbox_list) as? ListView
            waitHost("frozen real host collection") { list()?.adapter?.count == 15 }
            val oldLines = ReaderCards.currentLines(c)
            assertEquals(15, oldLines.size)
            // Freeze the real host view with its original rows/template.
            ui.runOnUiThread { host.stopListening() }

            fun replayOldRow(position: Int, oldLine: ReaderCardLine) {
                assertNull("old token must already be invalid", ReaderCards.claimTarget(c, oldLine.token))
                assertTrue("old token must not be present in current rows",
                    ReaderCards.currentLines(c).none { it.token == oldLine.token })
                captured.clear()
                val expectedFinished = finished.get() + 1
                ui.runOnUiThread { list()?.setSelection(position) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                ui.runOnUiThread {
                    val rows = checkNotNull(list())
                    val first = rows.firstVisiblePosition
                    check(position in first..rows.lastVisiblePosition) {
                        "old row $position not visible in $first..${rows.lastVisiblePosition}"
                    }
                    val child = checkNotNull(rows.getChildAt(position - first))
                    rows.performItemClick(child, position, rows.adapter.getItemId(position))
                }
                waitHost("stale host row $position replay") {
                    captured.isNotEmpty() && finished.get() >= expectedFinished
                }
                val launched = captured.first()
                // The frozen row still uses the original template action + old token. It must
                // route only to the ordinary RSS list (or Settings when disabled), never open an article.
                assertEquals(Destination.READ_YOU.action, launched.action)
                assertEquals("litz://rss-widget/${oldLine.token}", launched.dataString)
                assertEquals(oldLine.token, launched.getStringExtra(ReaderCards.ARTICLE_TOKEN))
                assertNull("replayed old row must not resolve to any current article",
                    ReaderCards.claimTarget(c, oldLine.token))
                if (Part.READ_YOU.enabled(c)) {
                    assertEquals(Destination.READ_YOU.action, launched.action)
                } else {
                    assertEquals(Destination.SETTINGS.action, ReaderCards.collectionOpenIntent(c).action)
                }
                val rendered = launched.toUri(Intent.URI_INTENT_SCHEME)
                assertFalse(rendered.contains(oldLine.title))
                assertFalse(rendered.contains(oldLine.id))
            }

            val reorderedRows = firstRows.reversed()
            ReaderCards.publish(c, who, ReaderShelf(rows = reorderedRows, directory = directory))
            val reordered = ReaderCards.currentLines(c)
            assertTrue(reordered.none { it.token == oldLines[14].token })
            replayOldRow(14, oldLines[14])
            assertEquals("replaying a stale row must leave current rows/targets intact",
                reordered.map { it.id }, ReaderCards.currentLines(c).map { it.id })

            ReaderSchedule.changed(c, other)
            glance.edit().clear()
                .putBoolean("enabled.$other", true).putString("mode.$other", "All")
                .putLong("feed.$other", 0L).putLong("folder.$other", -1L)
                .putBoolean("titles.$other", true).putInt("limit.$other", 15).apply()
            ReaderCards.publish(c, other, ReaderShelf(rows = otherRows, directory = directory))
            val switched = ReaderCards.currentLines(c)
            assertTrue(switched.isNotEmpty())
            assertTrue(switched.none { it.id.startsWith("stale-a-") })
            replayOldRow(5, oldLines[5])
            assertTrue(ReaderCards.currentLines(c).all { it.id.startsWith("stale-b-") })

            Part.READ_YOU.change(c, false)
            assertFalse(Part.READ_YOU.enabled(c))
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            replayOldRow(14, oldLines[14])
            assertTrue(ReaderCards.currentLines(c).isEmpty())
        } finally {
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            hostView?.let { hv ->
                ui.runOnUiThread { (hv.parent as? ViewGroup)?.removeView(hv) }
            }
            runCatching { host.stopListening() }
            runCatching { host.deleteAppWidgetId(hostId) }
            runCatching { host.deleteHost() }
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshSlowWorkerMergesDuplicateClicksAndSucceedsOnce() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-slow", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remote = ControlledReader(who, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
        remote.items = listOf(
            RssEntry("w5311-slow-001", 81L, "合成慢网初始标题", "https://example.invalid/slow-1",
                now - 600, "合成摘要", true, false, null, null),
        )
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val delivered = CopyOnWriteArrayList<Pair<WorkRequest, Data>>()
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            ReaderSchedule.widgetRefreshObserver = { request, input -> delivered.add(request to input) }
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            remote.fetches.clear()
            val initialSync = ReaderCards.sample(c).syncedAt
            assertTrue("seed must persist a local success time", initialSync > 0L)
            assertEquals("合成慢网初始标题", ReaderCards.currentLines(c).single().title)

            remote.mode = "gate"
            remote.items = listOf(
                RssEntry("w5311-slow-002", 81L, "合成慢响应成功后标题", "https://example.invalid/slow-2",
                    now - 300, "合成摘要", true, false, null, null),
            )
            remote.gateStarted = started
            remote.gateRelease = release
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            glance.edit().remove("refreshAt").apply()
            val before = widgetWorkInfos().map { it.id }.toSet()
            val firstStarted = SystemClock.elapsedRealtime()
            ReaderCardProvider().onReceive(c, broadcast)
            val firstElapsed = SystemClock.elapsedRealtime() - firstStarted
            assertTrue("slow refresh broadcast returned too late: ${firstElapsed}ms", firstElapsed < 3_000L)
            withTimeout(10_000L) { started.await() }
            val work = requireNotNull(newWidgetWork(before))
            val request = requireNotNull(delivered.firstOrNull()?.first)
            assertEquals("observed slow WorkRequest must match delivered WorkInfo", work.id, request.id)
            assertEquals(expectedWidgetRefreshTags(), work.tags)
            val requestInput = requireNotNull(delivered.firstOrNull()?.second)
            assertEquals("slow refresh work must carry only a revision",
                setOf("revision"), requestInput.getKeyValueMap().keys)
            val revision = requireNotNull(requestInput.getString("revision"))
            assertTrue(revision.matches(Regex("[0-9a-f-]{36}")))
            assertEquals(1, remote.fetches.size)

            // A click after the throttle window must merge into the active request, not cancel it.
            glance.edit().putLong("refreshAt", System.currentTimeMillis() - 4_000L).apply()
            val duplicateStarted = SystemClock.elapsedRealtime()
            ReaderCardProvider().onReceive(c, broadcast)
            assertTrue("duplicate broadcast returned too late",
                SystemClock.elapsedRealtime() - duplicateStarted < 3_000L)
            SystemClock.sleep(250L)
            val during = widgetWorkInfos().filter { it.id !in before }
            assertEquals("active duplicate clicks must share one WorkInfo", 1, during.size)
            assertEquals(work.id, during.single().id)
            assertEquals("duplicate active click must reuse the same revision",
                listOf(revision, revision),
                delivered.map { it.second.getString("revision") })
            assertEquals("duplicate click must not start a second download", 1, remote.fetches.size)
            assertEquals("unfinished slow refresh must not publish a new sync time",
                initialSync, ReaderCards.sample(c).syncedAt)

            awaitLaterPersistedSecond(initialSync)
            release.complete(Unit)
            val finished = requireNotNull(awaitWidgetWork(work.id, 15_000L) { it.state.isFinished })
            assertEquals("slow worker must succeed once", WorkInfo.State.SUCCEEDED, finished.state)
            assertEquals(1, remote.fetches.size)
            val updatedSync = ReaderCards.sample(c).syncedAt
            assertTrue("success must persist a newer real local sync time",
                updatedSync > initialSync)
            assertTrue("sync time must not be a future directory timestamp",
                updatedSync <= System.currentTimeMillis() / 1000 + 1L)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "合成慢响应成功后标题" })
        } finally {
            ReaderSchedule.widgetRefreshObserver = null
            release.complete(Unit)
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshBroadcastWaitsForWorkersLockWithoutBlockingAndSucceeds() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-lock", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remote = ControlledReader(who, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
        remote.items = listOf(
            RssEntry("w5311-lock-001", 81L, "合成锁初始标题", "https://example.invalid/lock-1",
                now - 600, "合成摘要", true, false, null, null),
        )
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        var direct: kotlinx.coroutines.Deferred<String>? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            remote.fetches.clear()
            val initialSync = ReaderCards.sample(c).syncedAt
            assertTrue("seed must persist a local success time", initialSync > 0L)
            remote.mode = "gate"
            remote.items = listOf(
                RssEntry("w5311-lock-002", 81L, "合成锁释放后标题", "https://example.invalid/lock-2",
                    now - 240, "合成摘要", true, false, null, null),
            )
            remote.gateStarted = started
            remote.gateRelease = release
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            glance.edit().remove("refreshAt").apply()

            val directJob = async(Dispatchers.IO) { ReaderSchedule.refreshNow(c) }
            direct = directJob
            withTimeout(10_000L) { started.await() }
            val before = widgetWorkInfos().map { it.id }.toSet()
            val t0 = SystemClock.elapsedRealtime()
            ReaderCardProvider().onReceive(c, broadcast)
            assertTrue("broadcast blocked on workers lock", SystemClock.elapsedRealtime() - t0 < 3_000L)
            val work = requireNotNull(newWidgetWork(before))
            assertEquals("worker must wait behind the held refresh lock", 1, remote.fetches.size)

            glance.edit().putLong("refreshAt", System.currentTimeMillis() - 4_000L).apply()
            ReaderCardProvider().onReceive(c, broadcast)
            SystemClock.sleep(250L)
            assertEquals(1, widgetWorkInfos().count { it.id !in before })
            assertEquals(work.id, widgetWorkInfos().first { it.id !in before }.id)
            assertEquals("duplicate click while waiting for lock must not add a download",
                1, remote.fetches.size)

            awaitLaterPersistedSecond(initialSync)
            release.complete(Unit)
            assertTrue("held direct refresh must complete",
                ReaderSchedule.manualRefreshSucceeded(withTimeout(10_000L) { directJob.await() }))
            val finished = requireNotNull(awaitWidgetWork(work.id, 15_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.SUCCEEDED, finished.state)
            assertEquals("direct refresh plus one merged widget refresh", 2, remote.fetches.size)
            val updatedSync = ReaderCards.sample(c).syncedAt
            assertTrue("successful lock-merged refresh must persist a newer local sync time",
                updatedSync > initialSync)
            assertTrue("sync time must stay on the real local clock",
                updatedSync <= System.currentTimeMillis() / 1000 + 1L)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "合成锁释放后标题" })
        } finally {
            release.complete(Unit)
            direct?.cancel()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshWorkerTimeoutFailureAndRetryKeepSuccessTime() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-timeout", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remote = ControlledReader(who, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
        remote.items = listOf(
            RssEntry("w5311-timeout-001", 81L, "成功同步时间初始标题", "https://example.invalid/t-1",
                now - 600, "合成摘要", true, false, null, null),
        )
        val timeoutGate = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            val initialSync = ReaderCards.sample(c).syncedAt
            assertTrue("seed must persist a local success time", initialSync > 0L)
            remote.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            // Timeout: a slow response must fail the Worker without rewriting the last success time.
            remote.mode = "gate"
            remote.items = listOf(
                RssEntry("w5311-timeout-002", 81L, "超时后不应显示的标题", "https://example.invalid/t-2",
                    now - 300, "合成摘要", true, false, null, null),
            )
            remote.gateStarted = CompletableDeferred()
            remote.gateRelease = timeoutGate
            val beforeTimeout = widgetWorkInfos().map { it.id }.toSet()
            assertTrue(ReaderSchedule.requestWidgetRefresh(c, timeoutMs = 500L))
            val timeoutWork = requireNotNull(newWidgetWork(beforeTimeout))
            val timedOut = requireNotNull(awaitWidgetWork(timeoutWork.id, 10_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.FAILED, timedOut.state)
            assertEquals("timeout must keep the last successful sync time",
                initialSync, ReaderCards.sample(c).syncedAt)
            assertFalse(ReaderCards.currentLines(c).any { it.title == "超时后不应显示的标题" })
            timeoutGate.complete(Unit)

            // Failure: an exception fails the Worker and keeps the same success time.
            remote.mode = "fail"
            remote.items = listOf(
                RssEntry("w5311-timeout-003", 81L, "失败后不应显示的标题", "https://example.invalid/t-3",
                    now - 180, "合成摘要", true, false, null, null),
            )
            glance.edit().remove("refreshAt").apply()
            val beforeFailure = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val failureWork = requireNotNull(newWidgetWork(beforeFailure))
            val failed = requireNotNull(awaitWidgetWork(failureWork.id, 10_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.FAILED, failed.state)
            assertEquals(initialSync, ReaderCards.sample(c).syncedAt)
            assertFalse(ReaderCards.currentLines(c).any { it.title == "失败后不应显示的标题" })

            // Retry after failure: a new click must enqueue a fresh request and succeed.
            remote.mode = "ok"
            remote.items = listOf(
                RssEntry("w5311-timeout-004", 81L, "失败重试成功标题", "https://example.invalid/t-4",
                    now - 60, "合成摘要", true, false, null, null),
            )
            glance.edit().remove("refreshAt").apply()
            awaitLaterPersistedSecond(initialSync)
            val beforeRetry = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val retryWork = requireNotNull(newWidgetWork(beforeRetry))
            assertNotEquals("retry after failure must enqueue a new task", failureWork.id, retryWork.id)
            val retried = requireNotNull(awaitWidgetWork(retryWork.id, 10_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.SUCCEEDED, retried.state)
            val retriedSync = ReaderCards.sample(c).syncedAt
            assertTrue("retry success must persist a newer real local sync time",
                retriedSync > initialSync)
            assertTrue("retry sync time must stay on the real local clock",
                retriedSync <= System.currentTimeMillis() / 1000 + 1L)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "失败重试成功标题" })
        } finally {
            timeoutGate.complete(Unit)
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshWorkerPartialSourceFailureKeepsSuccessTime() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-partial", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remote = ControlledReader(
            who,
            listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
            localOnly = true,
        )
        remote.items = listOf(
            RssEntry("w5311-partial-001", 81L, "部分来源初始甲", "https://example.invalid/p-1",
                now - 600, "合成摘要", true, false, null, null),
            RssEntry("w5311-partial-002", 82L, "部分来源初始乙", "https://example.invalid/p-2",
                now - 500, "合成摘要", true, false, null, null),
        )
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            val initialSync = ReaderCards.sample(c).syncedAt
            assertTrue("seed must persist a local success time", initialSync > 0L)
            assertEquals(2, ReaderCards.currentLines(c).size)
            remote.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            remote.failFeed = 82L
            remote.items = listOf(
                RssEntry("w5311-partial-003", 81L, "部分来源更新甲", "https://example.invalid/p-3",
                    now - 300, "合成摘要", true, false, null, null),
                RssEntry("w5311-partial-004", 82L, "部分来源更新乙", "https://example.invalid/p-4",
                    now - 200, "合成摘要", true, false, null, null),
            )
            glance.edit().remove("refreshAt").apply()
            // Force the partial accept onto a strictly later local second so the
            // persistence rollback is observable rather than accidentally equal.
            awaitLaterPersistedSecond(initialSync)
            val before = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val work = requireNotNull(newWidgetWork(before))
            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertEquals("partial source failure must fail the Worker", WorkInfo.State.FAILED, finished.state)
            assertEquals("partial failure must not rewrite last successful sync time",
                initialSync, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.sample(c).sync.contains("上次同步"))
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            reader.open()
            assertEquals("reopened ReaderStore must keep the prior success time",
                initialSync, ReaderCards.sample(c).syncedAt)
        } finally {
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshTimeoutKeepsParallelNewerSuccessTime() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-timeout-race", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9))
        val remote = ControlledReader(who, feeds)
        remote.items = listOf(
            RssEntry("w5311-race-timeout-001", 81L, "超时竞态初始标题", "https://example.invalid/rt-1",
                now - 600, "合成摘要", true, false, null, null),
        )
        val parallel = ControlledReader(who, feeds)
        parallel.items = listOf(
            RssEntry("w5311-race-timeout-002", 81L, "超时并行较新成功标题", "https://example.invalid/rt-2",
                now - 300, "合成摘要", true, false, null, null),
        )
        val gateStarted = CompletableDeferred<Unit>()
        val gateRelease = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        var other: ReaderSession? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            val initialSync = ReaderCards.sample(c).syncedAt
            assertTrue("seed must persist a local success time", initialSync > 0L)
            remote.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            awaitLaterPersistedSecond(initialSync)
            val second = ReaderSession(c, parallel).also { other = it }
            second.open()

            remote.mode = "gate"
            remote.items = listOf(
                RssEntry("w5311-race-timeout-003", 81L, "超时应被并行结果覆盖的标题", "https://example.invalid/rt-3",
                    now - 200, "合成摘要", true, false, null, null),
            )
            remote.gateStarted = gateStarted
            remote.gateRelease = gateRelease
            val before = widgetWorkInfos().map { it.id }.toSet()
            assertTrue(ReaderSchedule.requestWidgetRefresh(c, timeoutMs = 3_000L))
            val work = requireNotNull(newWidgetWork(before))
            withTimeout(10_000L) { gateStarted.await() }

            second.download(RssQuery(limit = 12), 1, null)
            val newer = ReaderCards.sample(c).syncedAt
            assertTrue("parallel newer success must persist a later time", newer > initialSync)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "超时并行较新成功标题" })

            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertEquals("timed out refresh must fail", WorkInfo.State.FAILED, finished.state)
            assertEquals("timeout must not roll back a newer parallel success time",
                newer, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "超时并行较新成功标题" })
            assertFalse(ReaderCards.currentLines(c).any { it.title == "超时应被并行结果覆盖的标题" })
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            second.open()
            assertEquals("reopened ReaderStore must keep the newer parallel success time",
                newer, ReaderCards.sample(c).syncedAt)
        } finally {
            gateRelease.complete(Unit)
            other?.stop()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshPartialFailureKeepsParallelNewerSuccessTime() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-partial-race", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
        val remote = ControlledReader(who, feeds, localOnly = true)
        remote.items = listOf(
            RssEntry("w5311-race-partial-001", 81L, "部分竞态初始甲", "https://example.invalid/rp-1",
                now - 600, "合成摘要", true, false, null, null),
            RssEntry("w5311-race-partial-002", 82L, "部分竞态初始乙", "https://example.invalid/rp-2",
                now - 500, "合成摘要", true, false, null, null),
        )
        val parallel = ControlledReader(who, feeds, localOnly = true)
        parallel.items = listOf(
            RssEntry("w5311-race-partial-003", 81L, "部分并行较新成功甲", "https://example.invalid/rp-3",
                now - 300, "合成摘要", true, false, null, null),
            RssEntry("w5311-race-partial-004", 82L, "部分并行较新成功乙", "https://example.invalid/rp-4",
                now - 200, "合成摘要", true, false, null, null),
        )
        val failStarted = CompletableDeferred<Unit>()
        val failRelease = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        var other: ReaderSession? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            val initialSync = ReaderCards.sample(c).syncedAt
            assertTrue("seed must persist a local success time", initialSync > 0L)
            assertEquals(2, ReaderCards.currentLines(c).size)
            remote.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            remote.failFeed = 82L
            remote.failStarted = failStarted
            remote.failRelease = failRelease
            remote.items = listOf(
                RssEntry("w5311-race-partial-005", 81L, "部分失败已写标题", "https://example.invalid/rp-5",
                    now - 180, "合成摘要", true, false, null, null),
                RssEntry("w5311-race-partial-006", 82L, "部分失败未写标题", "https://example.invalid/rp-6",
                    now - 160, "合成摘要", true, false, null, null),
            )
            glance.edit().remove("refreshAt").apply()
            val before = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val work = requireNotNull(newWidgetWork(before))
            withTimeout(10_000L) { failStarted.await() }

            awaitLaterPersistedSecond(System.currentTimeMillis() / 1000)
            val second = ReaderSession(c, parallel).also { other = it }
            second.open()
            second.download(RssQuery(limit = 12), 1, null)
            val newer = ReaderCards.sample(c).syncedAt
            assertTrue("parallel newer success must persist a later time", newer > initialSync)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "部分并行较新成功乙" })

            failRelease.complete(Unit)
            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertEquals("partial source failure must fail the Worker", WorkInfo.State.FAILED, finished.state)
            assertEquals("partial failure must not roll back a newer parallel success time",
                newer, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "部分并行较新成功乙" })
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            second.open()
            assertEquals("reopened ReaderStore must keep the newer parallel success time",
                newer, ReaderCards.sample(c).syncedAt)
        } finally {
            failRelease.complete(Unit)
            other?.stop()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshPreviousZeroStreamingFailureRestoresCardAndDb() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-zero-stream", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remote = ControlledReader(who, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
        remote.failSecondPage = true
        remote.items = (0 until 12).map { i ->
            RssEntry("w5311-zero-stream-${i.toString().padStart(3, '0')}", 81L, "零同步流式标题 $i",
                "https://example.invalid/zs-$i", now - 600 - i * 10L, "合成摘要", true, false, null, null)
        }
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            assertEquals("fresh card must start with zero success time", 0L, ReaderCards.sample(c).syncedAt)
            assertEquals(0L, reader.persistedSyncTime())
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            val before = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val work = requireNotNull(newWidgetWork(before))
            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.FAILED, finished.state)
            assertEquals("streaming refresh must fetch first page then fail second",
                listOf(null, "123"), remote.fetches.map { it.cursor })
            assertEquals("failed publish=true stream must restore card time to zero",
                0L, ReaderCards.sample(c).syncedAt)
            assertEquals("failed publish=true stream must restore DB time to zero",
                0L, reader.persistedSyncTime())
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            reader.open()
            assertEquals("reopened card must agree with zero DB success time",
                0L, ReaderCards.sample(c).syncedAt)
            assertEquals(12, ReaderCards.currentLines(c).size)
        } finally {
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshPreviousZeroPartialFailureRestoresCardAndDb() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-zero-partial", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
        val remote = ControlledReader(who, feeds, localOnly = true)
        remote.failFeed = 82L
        remote.items = listOf(
            RssEntry("w5311-zero-partial-001", 81L, "零同步部分成功甲", "https://example.invalid/zp-1",
                now - 300, "合成摘要", true, false, null, null),
            RssEntry("w5311-zero-partial-002", 82L, "零同步部分失败乙", "https://example.invalid/zp-2",
                now - 200, "合成摘要", true, false, null, null),
        )
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            assertEquals(0L, reader.persistedSyncTime())
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            val before = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val work = requireNotNull(newWidgetWork(before))
            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.FAILED, finished.state)
            assertEquals("failed partial publish must restore card time to zero",
                0L, ReaderCards.sample(c).syncedAt)
            assertEquals("failed partial publish must restore DB time to zero",
                0L, reader.persistedSyncTime())
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            reader.open()
            assertEquals("reopened partial card must agree with zero DB success time",
                0L, ReaderCards.sample(c).syncedAt)
            assertEquals(1, ReaderCards.currentLines(c).size)
        } finally {
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshPartialFailureKeepsSameSecondParallelSuccess() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-same-second", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val t0 = now - 10L
        val t1 = t0 + 1L
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
        val remote = ControlledReader(who, feeds, localOnly = true)
        remote.items = listOf(
            RssEntry("w5311-same-second-001", 81L, "同秒初始甲", "https://example.invalid/ss-1",
                now - 600, "合成摘要", true, false, null, null),
            RssEntry("w5311-same-second-002", 82L, "同秒初始乙", "https://example.invalid/ss-2",
                now - 500, "合成摘要", true, false, null, null),
        )
        val parallel = ControlledReader(who, feeds, localOnly = true)
        parallel.items = listOf(
            RssEntry("w5311-same-second-003", 81L, "同秒并行成功甲", "https://example.invalid/ss-3",
                now - 300, "合成摘要", true, false, null, null),
            RssEntry("w5311-same-second-004", 82L, "同秒并行成功乙", "https://example.invalid/ss-4",
                now - 200, "合成摘要", true, false, null, null),
        )
        val failStarted = CompletableDeferred<Unit>()
        val failRelease = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        var readerClockMs = t0 * 1000L + 500L
        var other: ReaderSession? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote, clockMs = { readerClockMs })
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            assertEquals(t0, ReaderCards.sample(c).syncedAt)
            remote.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            remote.failFeed = 82L
            remote.failStarted = failStarted
            remote.failRelease = failRelease
            remote.items = listOf(
                RssEntry("w5311-same-second-005", 81L, "同秒失败已写标题", "https://example.invalid/ss-5",
                    now - 180, "合成摘要", true, false, null, null),
                RssEntry("w5311-same-second-006", 82L, "同秒失败未写标题", "https://example.invalid/ss-6",
                    now - 160, "合成摘要", true, false, null, null),
            )
            glance.edit().remove("refreshAt").apply()
            readerClockMs = t1 * 1000L + 500L
            val before = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            val work = requireNotNull(newWidgetWork(before))
            withTimeout(10_000L) { failStarted.await() }

            val second = ReaderSession(c, parallel, clockMs = { t1 * 1000L + 800L }).also { other = it }
            second.open()
            second.download(RssQuery(limit = 12), 1, null)
            val newer = ReaderCards.sample(c).syncedAt
            assertEquals("this race must stay inside the same persisted second", t1, newer)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同秒并行成功乙" })

            failRelease.complete(Unit)
            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertEquals(WorkInfo.State.FAILED, finished.state)
            assertEquals("partial failure must not roll back a same-second parallel success",
                t1, ReaderCards.sample(c).syncedAt)
            assertEquals("same-second parallel time must persist in DB",
                t1, reader.persistedSyncTime())
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同秒并行成功乙" })
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            second.open()
            assertEquals(t1, ReaderCards.sample(c).syncedAt)
        } finally {
            failRelease.complete(Unit)
            other?.stop()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshExternalCancelAfterFirstSegmentKeepsSuccessTimeAndArticles() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val now = System.currentTimeMillis() / 1000
        val cases = listOf(
            CancelRefreshCase("pages-zero", seeded = false, multiSource = false),
            CancelRefreshCase("pages-nonzero", seeded = true, multiSource = false),
            CancelRefreshCase("sources-zero", seeded = false, multiSource = true),
            CancelRefreshCase("sources-nonzero", seeded = true, multiSource = true),
            CancelRefreshCase("pages-parallel", seeded = true, multiSource = false, parallel = true),
        )
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            for (case in cases) {
                var second: ReaderSession? = null
                var reopened: ReaderSession? = null
                val release = CompletableDeferred<Unit>()
                try {
                    val who = readerScope("fixture", "w5311-cancel-${case.label}",
                        java.util.UUID.randomUUID().toString())
                    sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
                    ReaderSchedule.changed(c, who)
                    glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                        .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                        .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
                    val feeds = if (case.multiSource)
                        listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
                    else listOf(Feed(81, "河岸观察", "", 0, false, 9))
                    val remote = ControlledReader(who, feeds, localOnly = case.multiSource)
                    val reader = ReaderSession(c, remote)
                    libraries.add(who)
                    RssIntegration.install(c, reader)
                    reader.open()
                    if (case.seeded) {
                        remote.items = listOf(
                            RssEntry("w5311-cancel-${case.label}-seed", 81L, "取消种子标题",
                                "https://example.invalid/cs-${case.label}", now - 600, "合成摘要",
                                true, false, null, null),
                        )
                        reader.download(RssQuery(limit = 12), 1, null)
                    }
                    val initial = ReaderCards.sample(c).syncedAt
                    if (case.seeded) assertTrue("${case.label} seed must persist nonzero sync", initial > 0L)
                    else assertEquals("${case.label} must start at zero sync", 0L, initial)

                    val firstTitle = "取消首段标题 ${case.label}"
                    remote.items = listOf(
                        RssEntry("w5311-cancel-${case.label}-first", 81L, firstTitle,
                            "https://example.invalid/cf-${case.label}", now - 300, "合成摘要",
                            true, false, null, null),
                    )
                    val started = CompletableDeferred<Unit>()
                    if (case.multiSource) {
                        remote.failFeed = 82L
                        remote.failStarted = started
                        remote.failRelease = release
                    } else {
                        remote.multiPage = true
                        remote.secondPageStarted = started
                        remote.secondPageRelease = release
                    }
                    glance.edit().remove("refreshAt").apply()
                    val before = widgetWorkInfos().map { it.id }.toSet()
                    ReaderCardProvider().onReceive(c, broadcast)
                    val work = requireNotNull(newWidgetWork(before))
                    withTimeout(10_000L) { started.await() }

                    var expected = initial
                    if (case.parallel) {
                        awaitLaterPersistedSecond(initial)
                        val parallelRemote = ControlledReader(who, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
                        parallelRemote.items = listOf(
                            RssEntry("w5311-cancel-${case.label}-parallel", 81L, "取消并行较新成功标题",
                                "https://example.invalid/cp-${case.label}", now - 100, "合成摘要",
                                true, false, null, null),
                        )
                        second = ReaderSession(c, parallelRemote)
                        second!!.open()
                        second!!.download(RssQuery(limit = 12), 1, null)
                        expected = ReaderCards.sample(c).syncedAt
                        assertTrue("${case.label} parallel success must persist newer time", expected > initial)
                        assertTrue(ReaderCards.currentLines(c).any { it.title == "取消并行较新成功标题" })
                    }

                    wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                    val deadline = SystemClock.uptimeMillis() + 10_000L
                    while (clock.getString("manualRevision", null) != null &&
                        SystemClock.uptimeMillis() < deadline) {
                        SystemClock.sleep(25L)
                    }
                    assertNull("${case.label} canceled worker must finish cleanup",
                        clock.getString("manualRevision", null))
                    val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
                    assertNotEquals("${case.label} canceled refresh must not succeed",
                        WorkInfo.State.SUCCEEDED, finished.state)
                    assertEquals("${case.label} canceled refresh must not advance card time",
                        expected, ReaderCards.sample(c).syncedAt)
                    assertEquals("${case.label} canceled refresh must not advance DB time",
                        expected, reader.persistedSyncTime())

                    release.complete(Unit)
                    RssIntegration.stop()
                    ReaderCards.clear(c)
                    assertEquals(0L, ReaderCards.sample(c).syncedAt)
                    reopened = ReaderSession(c, remote)
                    reopened!!.open()
                    assertEquals("${case.label} reopened original account must keep success time",
                        expected, ReaderCards.sample(c).syncedAt)
                    assertEquals(expected, reopened!!.persistedSyncTime())
                    assertTrue("${case.label} downloaded first segment article must be retained",
                        ReaderCards.currentLines(c).any { it.title == firstTitle })
                    if (case.parallel) {
                        assertTrue("${case.label} parallel success content must remain",
                            ReaderCards.currentLines(c).any { it.title == "取消并行较新成功标题" })
                    }
                } finally {
                    release.complete(Unit)
                    second?.stop()
                    reopened?.stop()
                    wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
                    RssIntegration.stop()
                }
            }
        } finally {
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun sameSessionConcurrentDownloadFailureKeepsWarningAndNewerCompleteCommit() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-same-session-fail-first",
            java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val t1 = now - 5L
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
        val remote = ControlledReader(who, feeds, localOnly = true)
        remote.items = listOf(
            RssEntry("w5311-ss-fail-a", 81L, "同会话失败甲", "https://example.invalid/ssf-a",
                now - 600, "合成摘要", true, false, null, null),
            RssEntry("w5311-ss-fail-b", 82L, "同会话失败乙", "https://example.invalid/ssf-b",
                now - 500, "合成摘要", true, false, null, null),
        )
        val failStarted = CompletableDeferred<Unit>()
        val failRelease = CompletableDeferred<Unit>()
        var reopened: ReaderSession? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote, clockMs = { t1 * 1000L + 500L })
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            assertEquals(0L, ReaderCards.sample(c).syncedAt)

            remote.failFeed = 82L
            remote.failStarted = failStarted
            remote.failRelease = failRelease
            val failedCall = async(Dispatchers.IO) {
                reader.downloadResult(RssQuery(limit = 12), 1, null)
            }
            withTimeout(10_000L) { failStarted.await() }
            remote.failFeed = null
            val completeCall = async(Dispatchers.IO) {
                reader.downloadResult(RssQuery(limit = 12), 1, null)
            }
            SystemClock.sleep(100L)
            failRelease.complete(Unit)
            val failedResult = withTimeout(10_000L) { failedCall.await() }
            val completeResult = withTimeout(10_000L) { completeCall.await() }
            assertNotNull("partial call must keep its own warning", failedResult.warning)
            assertTrue(failedResult.warning!!.contains("1 个失败"))
            assertNull("complete concurrent call must not inherit the partial warning", completeResult.warning)
            assertEquals(1, failedResult.batch.items.size)
            assertEquals(2, completeResult.batch.items.size)
            assertEquals(t1, ReaderCards.sample(c).syncedAt)
            assertEquals(t1, reader.persistedSyncTime())
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话失败甲" })
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话失败乙" })

            RssIntegration.stop()
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            reopened = ReaderSession(c, remote)
            reopened!!.open()
            assertEquals("reopened session must keep the complete call's success time",
                t1, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话失败甲" })
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话失败乙" })
        } finally {
            failRelease.complete(Unit)
            reopened?.stop()
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun sameSessionConcurrentCompleteKeepsWarningAndCommitDespiteLaterFailure() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-same-session-complete-first",
            java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val t0 = now - 10L
        val t1 = t0 + 1L
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
        val remote = ControlledReader(who, feeds, localOnly = true)
        remote.items = listOf(
            RssEntry("w5311-ssc-seed-a", 81L, "同会话种子甲", "https://example.invalid/ssc-sa",
                now - 600, "合成摘要", true, false, null, null),
            RssEntry("w5311-ssc-seed-b", 82L, "同会话种子乙", "https://example.invalid/ssc-sb",
                now - 500, "合成摘要", true, false, null, null),
        )
        val holdStarted = CompletableDeferred<Unit>()
        val holdRelease = CompletableDeferred<Unit>()
        var readerClockMs = t0 * 1000L + 500L
        var reopened: ReaderSession? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote, clockMs = { readerClockMs })
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            assertEquals(t0, ReaderCards.sample(c).syncedAt)

            readerClockMs = t1 * 1000L + 500L
            remote.items = listOf(
                RssEntry("w5311-ssc-new-a", 81L, "同会话完整甲", "https://example.invalid/ssc-na",
                    now - 300, "合成摘要", true, false, null, null),
                RssEntry("w5311-ssc-new-b", 82L, "同会话完整乙", "https://example.invalid/ssc-nb",
                    now - 200, "合成摘要", true, false, null, null),
            )
            remote.failFeed = null
            remote.holdFeed = 82L
            remote.holdStarted = holdStarted
            remote.holdRelease = holdRelease
            val completeCall = async(Dispatchers.IO) {
                reader.downloadResult(RssQuery(limit = 12), 1, null)
            }
            withTimeout(10_000L) { holdStarted.await() }
            remote.failFeed = 82L
            remote.holdFeed = null
            val failedCall = async(Dispatchers.IO) {
                reader.downloadResult(RssQuery(limit = 12), 1, null)
            }
            SystemClock.sleep(100L)
            holdRelease.complete(Unit)
            val completeResult = withTimeout(10_000L) { completeCall.await() }
            val failedResult = withTimeout(10_000L) { failedCall.await() }
            assertNull("complete call must keep null warning despite the later failure", completeResult.warning)
            assertNotNull("failed concurrent call must keep its own warning", failedResult.warning)
            assertTrue(failedResult.warning!!.contains("1 个失败"))
            assertEquals(2, completeResult.batch.items.size)
            assertEquals(1, failedResult.batch.items.size)
            assertEquals(t1, ReaderCards.sample(c).syncedAt)
            assertEquals(t1, reader.persistedSyncTime())
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话完整甲" })
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话完整乙" })

            RssIntegration.stop()
            ReaderCards.clear(c)
            assertEquals(0L, ReaderCards.sample(c).syncedAt)
            reopened = ReaderSession(c, remote)
            reopened!!.open()
            assertEquals("reopened session must keep the complete call's committed time",
                t1, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话完整甲" })
            assertTrue(ReaderCards.currentLines(c).any { it.title == "同会话完整乙" })
        } finally {
            holdRelease.complete(Unit)
            reopened?.stop()
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun readerActionsFetchShowsPartialWarningAndCancelsWithoutFailureMessage() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-reader-actions", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val feeds = listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
        val remote = ControlledReader(who, feeds, localOnly = true)
        remote.items = listOf(
            RssEntry("w5311-ui-partial-001", 81L, "界面部分失败甲", "https://example.invalid/ui-p1",
                now - 600, "合成摘要", true, false, null, null),
        )
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var holdRelease: CompletableDeferred<Unit>? = null
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            val actions = ReaderActions(reader, scope)

            remote.failFeed = 82L
            actions.fetch(RssQuery(limit = 12), 1, null)
            val partialJob = requireNotNull(actions.updating)
            withTimeout(10_000L) { partialJob.join() }
            assertNull("fetch must clear updating after partial failure", actions.updating)
            assertTrue("partial source warning must mark the UI failed", actions.failed)
            assertEquals("已读取 1 个源，1 个失败（湿地画报）。可选择单源重试。", actions.message)
            assertEquals("partial warning must not commit a success time", 0L, reader.persistedSyncTime())
            assertEquals(0L, ReaderCards.sample(c).syncedAt)

            remote.failFeed = null
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            holdRelease = release
            remote.holdFeed = 82L
            remote.holdStarted = started
            remote.holdRelease = release
            actions.fetch(RssQuery(limit = 12), 1, null)
            val cancelJob = requireNotNull(actions.updating)
            withTimeout(10_000L) { started.await() }
            cancelJob.cancelAndJoin()
            assertNull("canceled fetch must clear updating", actions.updating)
            assertEquals("cancellation must not show a failure message", "", actions.message)
            assertFalse("cancellation must not mark the UI failed", actions.failed)
            assertEquals("cancellation must not commit a success time", 0L, reader.persistedSyncTime())

            release.complete(Unit)
            remote.holdFeed = null
            remote.holdStarted = null
            remote.holdRelease = null
            remote.items = listOf(
                RssEntry("w5311-ui-success-001", 81L, "界面成功标题", "https://example.invalid/ui-s1",
                    now - 120, "合成摘要", true, false, null, null),
            )
            actions.fetch(RssQuery(limit = 12), 1, null)
            val successJob = requireNotNull(actions.updating)
            withTimeout(10_000L) { successJob.join() }
            assertFalse("successful fetch must clear failed", actions.failed)
            assertEquals("已同步 1 篇", actions.message)
            assertTrue(ReaderCards.sample(c).syncedAt > 0L)
        } finally {
            holdRelease?.complete(Unit)
            scope.cancel()
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun readYouZeroArticleRequestsAdvanceTimeAcrossEntries() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val now = System.currentTimeMillis() / 1000
        val t1 = now - 5L
        val cases = listOf(
            Triple("local-manual", true, false),
            Triple("remote-manual", false, false),
            Triple("local-scheduled", true, true),
            Triple("remote-scheduled", false, true),
        )
        try {
            for ((label, localOnly, scheduled) in cases) {
                var reopened: ReaderSession? = null
                try {
                    val who = readerScope("fixture", "w5311-zero-req-$label",
                        java.util.UUID.randomUUID().toString())
                    sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
                    ReaderSchedule.changed(c, who)
                    glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                        .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                        .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
                    val remote = ControlledReader(
                        who,
                        listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9)),
                        localOnly = localOnly,
                    )
                    val reader = ReaderSession(c, remote, clockMs = { t1 * 1000L + 500L })
                    libraries.add(who)
                    RssIntegration.install(c, reader)
                    reader.open()
                    assertEquals(0L, ReaderCards.sample(c).syncedAt)
                    remote.fetches.clear()

                    val automatic = if (scheduled) ReaderSyncScope(ReaderPlan(minutes = 17), 17) else null
                    val batch = reader.download(RssQuery(limit = 12), 1, automatic)
                    assertTrue("$label must succeed with zero articles", batch.items.isEmpty())
                    assertEquals("$label must have made real source requests",
                        if (localOnly) 2 else 1, remote.fetches.size)
                    assertEquals("$label zero-article success must persist sync time",
                        t1, reader.persistedSyncTime())
                    assertEquals(t1, ReaderCards.sample(c).syncedAt)

                    RssIntegration.stop()
                    ReaderCards.clear(c)
                    assertEquals(0L, ReaderCards.sample(c).syncedAt)
                    reopened = ReaderSession(c, remote)
                    reopened!!.open()
                    assertEquals("$label reopened card must keep sync time",
                        t1, ReaderCards.sample(c).syncedAt)
                    assertEquals("$label reopened DB must keep sync time",
                        t1, reopened!!.persistedSyncTime())
                } finally {
                    reopened?.stop()
                    RssIntegration.stop()
                }
            }
        } finally {
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun readYouNoEligibleSourcesKeepSuccessTimeAcrossEntries() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val now = System.currentTimeMillis() / 1000
        val t0 = now - 10L
        val t1 = t0 + 1L
        val cases = listOf(
            NoSourceCase("local-scheduled-zero", seeded = false, localOnly = true, feedCount = 2, mode = "filtered"),
            NoSourceCase("local-scheduled-nonzero", seeded = true, localOnly = true, feedCount = 2, mode = "filtered"),
            NoSourceCase("remote-scheduled-zero", seeded = false, localOnly = false, feedCount = 2, mode = "filtered"),
            NoSourceCase("remote-scheduled-nonzero", seeded = true, localOnly = false, feedCount = 2, mode = "filtered"),
            NoSourceCase("local-chosen-empty", seeded = true, localOnly = true, feedCount = 1, mode = "chosen"),
            NoSourceCase("local-manual-empty", seeded = false, localOnly = true, feedCount = 0, mode = "manual"),
            NoSourceCase("remote-manual-empty", seeded = false, localOnly = false, feedCount = 0, mode = "manual"),
        )
        try {
            for (case in cases) {
                var reopened: ReaderSession? = null
                try {
                    val who = readerScope("fixture", "w5311-no-source-${case.label}",
                        java.util.UUID.randomUUID().toString())
                    sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
                    ReaderSchedule.changed(c, who)
                    glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                        .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                        .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
                    val feeds = when (case.feedCount) {
                        0 -> emptyList()
                        1 -> listOf(Feed(81, "河岸观察", "", 0, false, 9))
                        else -> listOf(Feed(81, "河岸观察", "", 0, false, 9), Feed(82, "湿地画报", "", 0, false, 9))
                    }
                    val remote = ControlledReader(who, feeds, localOnly = case.localOnly)
                    var readerClockMs = t0 * 1000L + 500L
                    val reader = ReaderSession(c, remote, clockMs = { readerClockMs })
                    libraries.add(who)
                    RssIntegration.install(c, reader)
                    reader.open()
                    var expected = 0L
                    if (case.seeded) {
                        if (case.mode == "chosen") {
                            val plan = ReaderPlan(minutes = 17)
                            val seeded = reader.download(RssQuery(limit = 12), 1, ReaderSyncScope(plan, 17))
                            assertTrue(seeded.items.isEmpty())
                            assertEquals(1, remote.fetches.size)
                            reader.saveRule(81L, Kind.Video, site.litzs.pulse.rss.SourceRule(ReaderPriority.Quiet))
                            assertEquals(ReaderPriority.Quiet, reader.shelf.value.rules[81L]?.priority)
                        } else {
                            val seeded = reader.download(RssQuery(limit = 12), 1, null)
                            assertTrue(seeded.items.isEmpty())
                        }
                        expected = t0
                        assertEquals("${case.label} seed must persist t0", t0, reader.persistedSyncTime())
                        assertEquals(t0, ReaderCards.sample(c).syncedAt)
                    } else {
                        assertEquals("${case.label} must start unsynced", 0L, ReaderCards.sample(c).syncedAt)
                        assertEquals(0L, reader.persistedSyncTime())
                    }

                    readerClockMs = t1 * 1000L + 500L
                    remote.fetches.clear()
                    when (case.mode) {
                        "filtered" -> {
                            val plan = ReaderPlan(minutes = 47, intervals = mapOf(81L to 19, 82L to 0))
                            val batch = reader.download(RssQuery(limit = 12), 1, ReaderSyncScope(plan, 47))
                            assertTrue("${case.label} must find no eligible source", batch.items.isEmpty())
                            assertEquals("${case.label} must not fetch without an eligible source", 0, remote.fetches.size)
                        }
                        "chosen" -> {
                            val plan = ReaderPlan(minutes = 17)
                            val batch = reader.download(RssQuery(limit = 12), 1, ReaderSyncScope(plan, 17))
                            assertTrue("${case.label} must skip sources not yet due", batch.items.isEmpty())
                            assertEquals("${case.label} chosen-empty must not fetch", 0, remote.fetches.size)
                        }
                        "manual" -> {
                            val result = runCatching { reader.download(RssQuery(limit = 12), 1, null) }
                            if (case.localOnly) {
                                assertTrue("${case.label} pagingless local manual must fail", result.isFailure)
                                assertEquals("${case.label} failed manual must not fetch", 0, remote.fetches.size)
                            } else {
                                assertTrue("${case.label} empty remote stream still returns empty",
                                    result.isSuccess && result.getOrThrow().items.isEmpty())
                                assertEquals("${case.label} remote empty directory uses one shared request",
                                    1, remote.fetches.size)
                            }
                        }
                    }
                    assertEquals("${case.label} no-source must not advance DB time",
                        expected, reader.persistedSyncTime())
                    assertEquals("${case.label} no-source must not advance card time",
                        expected, ReaderCards.sample(c).syncedAt)

                    RssIntegration.stop()
                    ReaderCards.clear(c)
                    assertEquals(0L, ReaderCards.sample(c).syncedAt)
                    reopened = ReaderSession(c, remote)
                    reopened!!.open()
                    assertEquals("${case.label} reopened DB/card must keep time",
                        expected, ReaderCards.sample(c).syncedAt)
                    assertEquals(expected, reopened!!.persistedSyncTime())
                } finally {
                    reopened?.stop()
                    RssIntegration.stop()
                }
            }
        } finally {
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshSwitchAccountIsolatesOldWorkerAndAllowsNewFirstRefresh() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val whoA = readerScope("fixture", "w5311-worker-a", java.util.UUID.randomUUID().toString())
        val whoB = readerScope("fixture", "w5311-worker-b", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remoteA = ControlledReader(whoA, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
        remoteA.items = listOf(
            RssEntry("w5311-a-001", 81L, "旧账号初始标题", "https://example.invalid/old-a",
                now - 600, "合成摘要", true, false, null, null),
        )
        val remoteB = ControlledReader(whoB, listOf(Feed(82, "湿地画报", "", 0, false, 9)))
        remoteB.items = listOf(
            RssEntry("w5311-b-001", 82L, "切号后首刷成功标题", "https://example.invalid/new-b",
                now - 300, "合成摘要", true, false, null, null),
        )
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val returnedA = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val delivered = CopyOnWriteArrayList<Pair<WorkRequest, Data>>()
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            ReaderSchedule.widgetRefreshObserver = { request, input -> delivered.add(request to input) }
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, whoA)
            glance.edit().clear().putBoolean("enabled.$whoA", true).putString("mode.$whoA", "All")
                .putLong("feed.$whoA", 0L).putLong("folder.$whoA", -1L)
                .putBoolean("titles.$whoA", true).putInt("limit.$whoA", 15).apply()
            val readerA = ReaderSession(c, remoteA)
            libraries.add(whoA)
            libraries.add(whoB)
            RssIntegration.install(c, readerA)
            readerA.open()
            readerA.download(RssQuery(limit = 12), 1, null)
            val tokenA = ReaderCards.currentLines(c).single().token
            val syncA = ReaderCards.sample(c).syncedAt
            assertTrue("old account seed must persist a local success time", syncA > 0L)
            remoteA.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            remoteA.mode = "gate"
            remoteA.items = listOf(
                RssEntry("w5311-a-002", 81L, "旧账号不应写入的新标题", "https://example.invalid/old-a2",
                    now - 200, "合成摘要", true, false, null, null),
            )
            remoteA.gateStarted = startedA
            remoteA.gateRelease = releaseA
            remoteA.gateReturned = returnedA
            remoteA.gateNonCancellable = true
            glance.edit().remove("refreshAt").apply()
            val beforeA = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            withTimeout(10_000L) { startedA.await() }
            val workA = requireNotNull(newWidgetWork(beforeA))
            val requestA = requireNotNull(delivered.getOrNull(0)?.first)
            val inputA = requireNotNull(delivered.getOrNull(0)?.second)
            assertEquals("old account WorkRequest must match its WorkInfo", workA.id, requestA.id)
            assertEquals(expectedWidgetRefreshTags(), workA.tags)
            assertEquals("old account request must carry only a revision",
                setOf("revision"), inputA.getKeyValueMap().keys)
            val revisionA = requireNotNull(inputA.getString("revision"))
            assertTrue(revisionA.matches(Regex("[0-9a-f-]{36}")))
            assertEquals(1, remoteA.fetches.size)

            // Switch account while the old task is still blocked on its slow response.
            ReaderSchedule.changed(c, whoB)
            glance.edit().putBoolean("enabled.$whoB", true).putString("mode.$whoB", "All")
                .putLong("feed.$whoB", 0L).putLong("folder.$whoB", -1L)
                .putBoolean("titles.$whoB", true).putInt("limit.$whoB", 15).apply()
            val readerB = ReaderSession(c, remoteB)
            RssIntegration.install(c, readerB)
            readerB.open()
            awaitLaterPersistedSecond(syncA)
            val beforeB = widgetWorkInfos().map { it.id }.toSet()
            val startedB = SystemClock.elapsedRealtime()
            ReaderCardProvider().onReceive(c, broadcast)
            assertTrue("new account broadcast blocked by old task",
                SystemClock.elapsedRealtime() - startedB < 3_000L)
            val workB = requireNotNull(newWidgetWork(beforeB, 10_000L)) {
                "new account first refresh was blocked by old task"
            }
            assertNotEquals("new account first refresh must create a new task", workA.id, workB.id)
            val requestB = requireNotNull(delivered.getOrNull(1)?.first)
            val inputB = requireNotNull(delivered.getOrNull(1)?.second)
            assertEquals("new account WorkRequest must match its WorkInfo", workB.id, requestB.id)
            assertEquals(expectedWidgetRefreshTags(), workB.tags)
            assertEquals("new account request must carry only a revision",
                setOf("revision"), inputB.getKeyValueMap().keys)
            val revisionB = requireNotNull(inputB.getString("revision"))
            assertTrue(revisionB.matches(Regex("[0-9a-f-]{36}")))
            assertNotEquals("new account must use a fresh revision",
                revisionA, revisionB)

            releaseA.complete(Unit)
            withTimeout(10_000L) { returnedA.await() }
            val finishedB = requireNotNull(awaitWidgetWork(workB.id, 15_000L) { it.state.isFinished })
            assertEquals("new account first refresh must succeed", WorkInfo.State.SUCCEEDED, finishedB.state)
            val syncB = ReaderCards.sample(c).syncedAt
            assertTrue("new account first refresh must persist a later real local sync time",
                syncB > syncA)
            assertTrue("new account sync time must stay on the real local clock",
                syncB <= System.currentTimeMillis() / 1000 + 1L)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "切号后首刷成功标题" })
            assertFalse("old account must not publish into new account card",
                ReaderCards.currentLines(c).any { it.title == "旧账号不应写入的新标题" })
            assertNull("old account token must be invalid after switch", ReaderCards.claimTarget(c, tokenA))
            val oldFinished = awaitWidgetWork(workA.id, 5_000L) { it.state.isFinished }
            assertTrue("old account task must not succeed",
                oldFinished == null || oldFinished.state != WorkInfo.State.SUCCEEDED)
            assertEquals("old account task must not overwrite new account sync time",
                syncB, ReaderCards.sample(c).syncedAt)
            assertTrue(ReaderCards.currentLines(c).any { it.title == "切号后首刷成功标题" })
            assertFalse(ReaderCards.currentLines(c).any { it.title == "旧账号不应写入的新标题" })
        } finally {
            ReaderSchedule.widgetRefreshObserver = null
            releaseA.complete(Unit)
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    @Test fun widgetRefreshDisableDuringWorkerStopsWithoutSuccess() = runBlocking {
        val sections = c.getSharedPreferences("sections_v3", 0)
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val glance = c.getSharedPreferences("rss-reader-glance", 0)
        val priorSections = sections.all.toMap()
        val priorClock = clock.all.toMap()
        val priorGlance = glance.all.toMap()
        val priorOwner = ReaderSchedule.owner(c)
        val priorReadYou = Part.READ_YOU.enabled(c)
        val who = readerScope("fixture", "w5311-worker-stop", java.util.UUID.randomUUID().toString())
        val now = System.currentTimeMillis() / 1000
        val remote = ControlledReader(who, listOf(Feed(81, "河岸观察", "", 0, false, 9)))
        remote.items = listOf(
            RssEntry("w5311-stop-001", 81L, "停用前初始标题", "https://example.invalid/stop-1",
                now - 600, "合成摘要", true, false, null, null),
        )
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val wm = WorkManager.getInstance(c)
        val broadcast = Intent(c, ReaderCardProvider::class.java).setAction(ReaderCards.REFRESH_ACTION)
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            ReaderSchedule.changed(c, who)
            glance.edit().clear().putBoolean("enabled.$who", true).putString("mode.$who", "All")
                .putLong("feed.$who", 0L).putLong("folder.$who", -1L)
                .putBoolean("titles.$who", true).putInt("limit.$who", 15).apply()
            val reader = ReaderSession(c, remote)
            libraries.add(who)
            RssIntegration.install(c, reader)
            reader.open()
            reader.download(RssQuery(limit = 12), 1, null)
            val token = ReaderCards.currentLines(c).single().token
            remote.fetches.clear()
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)

            remote.mode = "gate"
            remote.items = listOf(
                RssEntry("w5311-stop-002", 81L, "停用后不应出现的标题", "https://example.invalid/stop-2",
                    now - 300, "合成摘要", true, false, null, null),
            )
            remote.gateStarted = started
            remote.gateRelease = release
            glance.edit().remove("refreshAt").apply()
            val before = widgetWorkInfos().map { it.id }.toSet()
            ReaderCardProvider().onReceive(c, broadcast)
            withTimeout(10_000L) { started.await() }
            val work = requireNotNull(newWidgetWork(before))
            Part.READ_YOU.change(c, false)
            assertTrue("disabled module must clear running manual request",
                clock.getString("manualRevision", null) == null &&
                    !clock.getBoolean("manualActive", false))
            release.complete(Unit)
            val finished = requireNotNull(awaitWidgetWork(work.id, 10_000L) { it.state.isFinished })
            assertNotEquals("disabled worker must not succeed", WorkInfo.State.SUCCEEDED, finished.state)
            assertEquals("RSS 已停用", ReaderCards.sample(c).title)
            assertTrue(ReaderCards.currentLines(c).isEmpty())
            assertNull(ReaderCards.claimTarget(c, token))
            assertEquals("disabled card must not show new sync time",
                0L, ReaderCards.sample(c).syncedAt)
        } finally {
            release.complete(Unit)
            wm.cancelUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            RssIntegration.stop()
            if (Part.READ_YOU.enabled(c) != priorReadYou) Part.READ_YOU.change(c, priorReadYou)
            ReaderSchedule.changed(c, priorOwner)
            restoreTestPrefs(sections, priorSections)
            restoreTestPrefs(clock, priorClock)
            restoreTestPrefs(glance, priorGlance)
        }
    }

    private fun widgetWorkInfos(): List<WorkInfo> =
        WorkManager.getInstance(c).getWorkInfosForUniqueWork(ReaderSchedule.WIDGET_REFRESH_WORK)
            .get(10, TimeUnit.SECONDS)

    private fun newWidgetWork(exclude: Set<java.util.UUID>, timeoutMs: Long = 10_000L): WorkInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            widgetWorkInfos().firstOrNull { it.id !in exclude }?.let { return it }
            SystemClock.sleep(50)
        }
        return null
    }

    private fun awaitWidgetWork(
        id: java.util.UUID,
        timeoutMs: Long = 10_000L,
        done: (WorkInfo) -> Boolean,
    ): WorkInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val work = widgetWorkInfos().firstOrNull { it.id == id }
            if (work != null && done(work)) return work
            SystemClock.sleep(50)
        }
        return widgetWorkInfos().firstOrNull { it.id == id && done(it) }
    }

    /** Real persistence uses the device wall clock in whole seconds, never remote directory time. */
    private fun awaitLaterPersistedSecond(previous: Long, timeoutMs: Long = 3_000L): Long {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val now = System.currentTimeMillis() / 1000
            if (now > previous) return now
            SystemClock.sleep(50)
        }
        val now = System.currentTimeMillis() / 1000
        assertTrue("device wall clock did not advance past persisted second $previous", now > previous)
        return now
    }

    private fun expectedWidgetRefreshTags(): Set<String> = setOf(
        ReaderWidgetRefreshWorker::class.java.name,
        "part-" + Part.READ_YOU.name,
    )

    private fun restoreTestPrefs(prefs: android.content.SharedPreferences, values: Map<String, *>) {
        val e = prefs.edit().clear()
        for ((key, value) in values) when (value) {
            is String -> e.putString(key, value)
            is Boolean -> e.putBoolean(key, value)
            is Int -> e.putInt(key, value)
            is Long -> e.putLong(key, value)
            is Float -> e.putFloat(key, value)
            is Set<*> -> e.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
        e.apply()
    }

}
