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
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme
import site.litzs.pulse.widget.*

/** Capture commands at the UI boundary. Nothing is sent to an actual feed account. */
class RssWorkflowTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val actions = mutableListOf<FeedAction>()
    private val tab = mutableIntStateOf(0)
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
        check(SourceSchedule.account(c) == null && SourceSchedule.all(c).isEmpty())
        try {
            test(feed, first, second)
        } finally {
            SourceSchedule.bind(c, second)
            SourceSchedule.save(c, feed, null, false, false)
            SourceSchedule.bind(c, first)
            SourceSchedule.save(c, feed, null, false, false)
            prefs.edit().remove("initial." + base).remove("owner." + base).apply()
            highlights.edit().putString(Part.RSS.name, oldRss).putString("feed_state", oldFeeds).apply()
            plan.save(c, oldClock, oldBg, oldGrab)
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
