package site.litzs.pulse

import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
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

    private fun fixture() = FixtureReader().also { libraries.add(it.account) }

    @org.junit.After fun removeSyntheticLibraries() {
        for (scope in libraries) android.database.sqlite.SQLiteDatabase.deleteDatabase(readerDatabase(c, scope))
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
        val album = readerContent("""<p>第一缕晨光落在芦苇顶端，水面上的雾还没有散。</p>
            <figure><img src="/lake.jpg" alt="日出前的湖面"><figcaption>第一天 · 藏在雾里的湖</figcaption></figure>
            <p>到了第二个清晨，岸边的木桥已经能看得很清楚。</p>""", "https://images.invalid/")
        source.page = {
            RssBatch(source.rows.map { row ->
                if (row.id == "002") row.copy(content = album.html, author = "自然笔记编辑部") else row
            }, null)
        }
        val phone = Pairing("https://test.invalid/pulse", "device-signature", "")
        index.value = index.value.copy(account = "a".repeat(64))
        val factory: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> source }
        fun waitFor(text: String) {
            ui.waitUntil(12_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        ui.runOnIdle { ui.activity.enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(0, 0)) }
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalRssReader provides factory) {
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
        assertNotNull(RssIntegration.installed(c))
        tap("同步最近文章")
        waitFor(source.story.title)
        ui.mainClock.advanceTimeBy(6100)
        gallery("rss-inbox")
        tap(source.story.title)
        ui.waitForIdle()
        waitFor("沿河走一公里")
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
        ui.waitForIdle()
        tap("加星标")
        waitFor("取消星标")
        ui.waitUntil(10_000) { source.writes.size == 1 }
        assertEquals(Flag.Star, source.writes.single().field)
        assertEquals(setOf("001"), source.writes.single().ids)
        ui.onNodeWithContentDescription("下一篇").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("上一篇").fetchSemanticsNodes().isNotEmpty() }
        waitFor("载入图片")
        ui.onNodeWithText("日出前的湖面").assertExists()
        ui.onNodeWithText("自然笔记编辑部").assertExists()
        gallery("rss-inline")
        tap("图片 · 1")
        waitFor("载入这张图片？")
        ui.onNodeWithContentDescription("关闭图片").performClick()
        ui.onNodeWithContentDescription("返回收件箱").performClick()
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
        tap("取消")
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
        ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).onLast().performClick()
        ui.onNodeWithTag("rss-tab-0").performClick()
        waitFor(source.story.title)
        ui.runOnIdle { index.value = index.value.copy(account = "b".repeat(64)) }
        ui.waitForIdle()
        ui.onNodeWithText(source.story.title).assertDoesNotExist()
        ui.onNodeWithContentDescription("返回收件箱").assertDoesNotExist()
        assertNull(RssIntegration.installed(c))
        assertEquals(1, source.writes.size)
        assertTrue(actions.isEmpty())
        ui.runOnIdle { standalone.value = true }
        waitFor(source.story.title)
        ui.onNodeWithTag("rss-tab-0").assertIsDisplayed()
        gallery("rss-independent")
        ui.onNodeWithContentDescription("返回上页").performClick()
        ui.waitForIdle()
        assertNull(RssIntegration.installed(c))
    }

    @Test fun independentHomeLibraryResumeAndSettingsAreUsableWithoutMaintenance() {
        val source = fixture()
        runBlocking {
            val seed = ReaderSession(c, source)
            seed.sync(source.account, null)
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
                            Destination.READ_YOU, Destination.RSS_RESUME ->
                                RssReaderHost(null, null, embedded = true,
                                    start = if (page.value == Destination.RSS_RESUME) ReaderStart.Resume else ReaderStart.Inbox
                                ) { go(Destination.HOME) }
                            else -> error("Unexpected navigation")
                        }
                    }
                }
            }
            ui.onNodeWithTag("home-open-READ_YOU").performClick()
            awaitText(source.story.title)
            ui.onNodeWithTag("rss-tab-1").performClick()
            awaitText("我的订阅")
            ui.onNodeWithContentDescription("返回上页").performClick()
            ui.runOnIdle { go(Destination.LIBRARY) }
            ui.onNodeWithTag("library-resume-READ_YOU").performClick()
            awaitText("沿河走一公里")
            ui.onNode(hasText(source.rows[1].title) and hasAnyAncestor(isDialog())).assertExists()
            ui.onNodeWithContentDescription("返回收件箱").performClick()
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
            setting("文章小组件")
            awaitText("文章桌面卡")
            dismissSheet()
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
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("rss-tab-3").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("rss-tab-3").performClick()
            ui.onNodeWithText("阅读设置").assertIsDisplayed()
            val installed = checkNotNull(RssIntegration.installed(c))
            val ticket = RssRequests.reading.generation.value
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

    @Test fun pairedPhoneWithoutCachedCapabilitiesStartsAtTheInbox() {
        val active = mutableStateOf(true)
        val phone = Pairing("https://test.invalid/pulse", "device-signature", "")
        val noIndex: (android.content.Context, Pairing?, FeedIndex?) -> ReaderRemote? = { _, _, _ -> null }
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalRssReader provides noIndex) {
                    if (active.value) RssReaderHost(phone, null, embedded = true) { active.value = false }
                }
            }
        }
        ui.waitUntil(12_000) { ui.onAllNodesWithText("同步最近文章").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("收件箱").assertIsDisplayed()
        ui.onNodeWithText("订阅维护").assertDoesNotExist()
        ui.onNodeWithText("同步最近文章").assertIsEnabled()
        ui.onNodeWithContentDescription("阅读账号").performClick()
        ui.onNodeWithText("读取网关订阅").assertIsEnabled()
        ui.onNodeWithContentDescription("返回订阅").performClick()
        ui.onNodeWithText("收件箱").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上页").performClick()
        ui.onNodeWithText("收件箱").assertDoesNotExist()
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
        assertTrue(runCatching { decodeInbox(json, "other", query) }.isFailure)
        item.put("feed", 82L)
        assertTrue(runCatching { decodeInbox(json, owner, query) }.isFailure)
        item.put("feed", 81L).put("id", 1)
        assertTrue(runCatching { decodeInbox(json, owner, query) }.isFailure)
        val prefs = ReadingStyle(gap = 9).importDisplay(JSONObject("""{
            "readingTextFontSize":24,"readingTextLineHeight":1.8,"readingFonts":7,
            "swipeStartAction":0,"swipeEndAction":2,"markOnOpen":true,
            "password":"fixture","server":"https://test.invalid","recommend":false}"""))
        assertEquals(24, prefs.size)
        assertEquals(9, prefs.gap)
        assertEquals(SwipeAction.None, prefs.left)
        assertEquals(SwipeAction.Star, prefs.right)
        assertFalse(prefs.markOnOpen)
        assertTrue(prefs.recommend)
        assertFalse(prefs.encode().contains("fixture"))
        assertEquals(prefs, savedStyle(prefs.encode()))
        assertTrue(runCatching { prefs.importDisplay(JSONObject("""{"token":"fixture"}""")) }.isFailure)
    }

    @Test fun readYouDirectLoginChecksOriginsAndNeverSendsADeviceKey(): Unit = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        var foreign = false
        var image = "<img src='private' width='1'>"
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
                      "categories":[{"label":"自然笔记"}]}]}"""
                    url.contains("stream/contents/") -> {
                        assertEquals("003", request.url.queryParameter("c"))
                        assertEquals("user/-/state/com.google/starred", request.url.queryParameter("it"))
                        """{"items":[{"id":"001","origin":{"streamId":"feed/81"},"title":"观察",
                           "categories":["user/-/state/com.google/starred"],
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
            first.position(id, 780)
            first.mark(id, Marker.Iris)
            first.update(login.id, listOf(RssMutation(id, read = true, starred = true)))
            assertFalse(first.article(id).pending)
            first.saveRule(feed, Kind.Video, site.litzs.pulse.rss.SourceRule(ReaderPriority.Quiet, notify = true))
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
    }

    @Test fun readYouCardAndPeriodicJobFollowTheSelectedAccountAndPart(): Unit = runBlocking {
        val source = fixture()
        val other = fixture()
        val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
        val wm = WorkManager.getInstance(c)
        fun jobs() = wm.getWorkInfosForUniqueWork("rss-reader-periodic").get(10, TimeUnit.SECONDS)
            .count { !it.state.isFinished && "part-READ_YOU" in it.tags && "part-RSS" !in it.tags }
        try {
            ReaderSchedule.changed(c, source.account)
            val session = ReaderSession(c, source)
            session.open()
            session.sync(source.account, null)
            assertEquals(0, ReaderSchedule.plan(c, source.account).minutes)
            ReaderCards.save(c, session, ReaderFace(enabled = true))
            assertFalse(ReaderCards.content(c, 150).second.contains(source.story.title))
            ReaderCards.save(c, session, ReaderFace(enabled = true, titles = true, source = 81))
            assertEquals(source.story.title, ReaderCards.content(c, 150).second)
            ReaderSchedule.save(c, source.account, ReaderPlan(minutes = 30, charging = true))
            ui.waitUntil(10_000) { jobs() == 1 }
            val retired = c.getSharedPreferences("rss-reader-clock", 0).getString("revision", null)!!
            Part.RSS.change(c, false)
            assertEquals(1, jobs())
            assertEquals(source.story.title, ReaderCards.content(c, 150).second)
            Part.READ_YOU.change(c, false)
            ui.waitUntil(10_000) { jobs() == 0 }
            assertEquals("RSS 已停用", ReaderCards.content(c, 150).first)
            Part.RSS.change(c, true)
            assertEquals(0, jobs())
            Part.READ_YOU.change(c, true)
            ui.waitUntil(10_000) { jobs() == 1 }
            assertNotEquals(retired, c.getSharedPreferences("rss-reader-clock", 0).getString("revision", null))
            ReaderSchedule.run(c, retired)
            assertTrue(ReaderSchedule.report(c, source.account).isEmpty())
            ReaderSchedule.changed(c, other.account)
            ui.waitUntil(10_000) { jobs() == 0 }
            assertFalse(ReaderCards.content(c, 150).second.contains(source.story.title))
            ReaderCards.publish(c, source.account, session.shelf.value)
            assertFalse(ReaderCards.content(c, 150).second.contains(source.story.title))
            assertTrue(runCatching { session.open() }.exceptionOrNull() is CancellationException)
            assertEquals(0, ReaderSchedule.plan(c, other.account).minutes)
            ReaderSchedule.run(c, retired)
            assertTrue(ReaderSchedule.report(c, other.account).isEmpty())
            assertEquals(30, ReaderSchedule.plan(c, source.account).minutes)
            session.stop()
        } finally {
            if (!Part.RSS.enabled(c)) Part.RSS.change(c, true)
            if (!Part.READ_YOU.enabled(c)) Part.READ_YOU.change(c, true)
            ReaderSchedule.changed(c, source.account)
            ReaderSchedule.save(c, source.account, ReaderPlan())
            ReaderSchedule.changed(c, previous)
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
        ui.onNodeWithContentDescription("返回文章列表").assertIsDisplayed().performClick()
        ui.waitForIdle()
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
        assertEquals(listOf(81L), inputs)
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
            val remove = pendingClick(ui.onNodeWithText("移除单源计划，跟随全局").performScrollTo())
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
            listItem("城市来信")
            tap("城市来信")
            ui.onNodeWithText("单源刷新与提醒").performScrollTo().performClick()
            ui.onNodeWithText("移除单源计划，跟随全局").performScrollTo().performClick()
            ui.waitUntil(5_000) { SourceSchedule.find(c,81) == null }
            assertTrue(actions.isEmpty())
        } finally { SourceSchedule.save(c, feed, null, false, false) }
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

}
