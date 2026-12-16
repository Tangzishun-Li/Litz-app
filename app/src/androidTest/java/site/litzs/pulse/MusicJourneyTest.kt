package site.litzs.pulse

import android.os.Looper
import android.os.SystemClock
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class MusicJourneyTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    // Use the scheduled test dispatcher. With the v1 unconfined rule an IO
    // completion could resume recomposition on its worker and create a Dialog there.
    @get:Rule val ui = createComposeRule()
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun waitFor(title: String) {
        ui.waitUntil(12_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }
    private fun tab(i: Int) = ui.onNodeWithTag("music-tab-" + i).performClick()

    @Test fun unpairedHomeReachesNasWithoutMediaPermissionAndKeepsImportsInManagement() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        check(NasAccess.read(c, NasRoute.HOME) == null && NasAccess.read(c, NasRoute.RELAY) == null)
        val before = LitzPlayer.state.value
        ui.setContent { ChajianTheme { MusicDesk(SettingsState(), false) } }
        waitFor("飞牛音乐")
        ui.onNodeWithText("打开本地音频").assertDoesNotExist()
        ui.onNodeWithText("选文件夹").assertDoesNotExist()
        ui.onNodeWithText("飞牛音乐").performClick()
        waitFor("Navidrome 根地址")
        // The NAS browser opens at full height. It has a back arrow and no
        // drawer close button, even with an empty profile.
        ui.onNodeWithContentDescription("关闭面板").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回上一级").assertIsDisplayed().performClick()
        ui.waitUntil(12_000) {
            ui.onAllNodesWithText("Navidrome 根地址").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithText("飞牛音乐").assertIsDisplayed()
        ui.onNodeWithText("网易云歌单").performClick()
        waitFor("查看我喜欢")
        ui.onNodeWithText("返回").performClick()
        ui.onNodeWithContentDescription("整理与任务").performClick()
        ui.onNodeWithText("导入与空间").performClick()
        ui.onNodeWithText("打开本地音频").assertIsDisplayed()
        ui.onNodeWithText("导入 M3U 歌单").assertIsDisplayed()
        Assert.assertEquals(before.currentId, LitzPlayer.state.value.currentId)
        Assert.assertEquals(before.playing, LitzPlayer.state.value.playing)
    }

    @Test fun narrowHomeKeepsBothSourcesAndTheManagementActionReadableAtLargeType() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val old = LitzPlayer.state.value
        val song = Track("7".repeat(24), "一段需要折行的合成录音标题", "纸船", "午后", "本机", 145,
            "song", "", "", 0, "", "content://fixture.invalid/afternoon")
        try {
            ui.runOnIdle { LitzPlayer.publish(c, Deck(listOf(song), position=12_000L, duration=145_000L)) }
            ui.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.45f)) {
                    ChajianTheme {
                        Box(Modifier.size(320.dp, 640.dp)) {
                            MusicDesk(SettingsState(pairing=Pairing("https://fixture.invalid","","")), false)
                        }
                    }
                }
            }
            ui.onNodeWithContentDescription("整理与任务").assertIsDisplayed().assertHasClickAction()
            val home = ui.onNodeWithTag("music-home")
            ui.onNodeWithText("继续收听").assertDoesNotExist()
            ui.onNodeWithTag("listening-jacket").assertDoesNotExist()
            listOf("我喜欢的音乐", "飞牛音乐", "网易云歌单", "我喜欢", "在线收藏").forEach { title ->
                home.performScrollToNode(hasText(title))
                ui.onNodeWithText(title).assertIsDisplayed().assertHasClickAction()
                val metrics = mutableListOf<TextLayoutResult>()
                ui.onNodeWithText(title, useUnmergedTree=true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(metrics) }
                val result = metrics.single()
                Assert.assertFalse("$title width deviation, bounds=" + result.size + " text=" +
                    result.multiParagraph.width, result.didOverflowWidth)
                Assert.assertFalse("$title height deviation, bounds=" + result.size + " text=" +
                    result.multiParagraph.height, result.didOverflowHeight)
                Assert.assertFalse(title, result.hasVisualOverflow)
                Assert.assertEquals(title, 1, result.lineCount)
            }
            Assert.assertEquals(12_000L, LitzPlayer.state.value.position)
            Assert.assertFalse(LitzPlayer.state.value.playing)
        } finally { ui.runOnIdle { LitzPlayer.publish(c, old) } }
    }

    @Test fun pairedCloudEntryOpensPlaylistSearchWithoutSendingAnything() {
        val paired = SettingsState(pairing = Pairing("https://fixture.invalid", "", ""))
        ui.setContent { ChajianTheme { MusicDesk(paired, false) } }
        waitFor("网易云歌单")
        ui.onNodeWithText("在线收藏").assertExists()
        ui.onNodeWithText("网易云歌单").performClick()
        waitFor("搜索网易云歌单")
        ui.onNodeWithTag("music-finder-query").performTextInput("海浪")
        ui.onNodeWithContentDescription("在线搜索").assertIsEnabled()
        ui.onNodeWithText("按平台发现音乐").assertExists()
    }

    @Test fun repeatingTheSelectedScopeKeepsItsSearchAndChangingScopeCancelsIt() {
        val session = SearchShelf()
        val active = kotlinx.coroutines.Job()
        session.previous = "河流"
        session.job = active
        try {
            session.change(MusicOrigin.PHONE)
            Assert.assertTrue(active.isActive)
            Assert.assertEquals("河流", session.previous)
            session.change(MusicOrigin.ALL)
            Assert.assertTrue(active.isCancelled)
            Assert.assertEquals("", session.previous)
            session.refreshProfiles(0)
            session.term = "未发送"
            session.results = listOf(SearchHit(MusicTarget(MusicScope.NAS), error = "上次的曲库"))
            session.refreshProfiles(1)
            Assert.assertTrue(session.results.isEmpty())
            Assert.assertEquals("未发送", session.term)
        } finally { active.cancel() }
    }

    @Test fun activeNasSelectionUpdatesOnTheOpenSearchPageWithoutSubmitting() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        check(NasAccess.read(c, NasRoute.HOME) == null && NasAccess.read(c, NasRoute.RELAY) == null)
        val home = NasProfile(NasRoute.HOME, "https://fixture.invalid", "listener", "x", "", false)
        try {
            ui.setContent { ChajianTheme { MusicDesk(SettingsState(), true) } }
            tab(2)
            waitFor("从手机开始")
            ui.onNodeWithText("飞牛").performClick()
            waitFor("家庭曲库")
            fun ready(value: Boolean) {
                val button = hasContentDescription("在飞牛搜索") and isEnabled()
                ui.waitUntil(8_000) { ui.onAllNodes(button).fetchSemanticsNodes().isNotEmpty() == value }
                if (!value) ui.onNodeWithContentDescription("在飞牛搜索").assertIsNotEnabled()
            }
            ready(false)
            ui.onNodeWithTag("music-finder-query").performTextInput("夜航")
            NasAccess.select(c, home)
            ready(true)
            ui.onNodeWithText("夜航").assertExists()
            ui.onNodeWithText("家庭曲库").assertExists()
            NasAccess.forget(c, NasRoute.HOME)
            ready(false)
            ui.onNodeWithText("夜航").assertExists()
        } finally { NasAccess.forget(c, NasRoute.HOME) }
    }

    @Test fun aCompletedLibraryQueryAlwaysShowsItsDialogOnTheMainLooper() {
        val requested = mutableIntStateOf(0)
        var openedOn: Looper? = null
        ui.setContent {
            ChajianTheme {
                val generation = requested.intValue
                var ready by remember { mutableIntStateOf(0) }
                LaunchedEffect(generation) {
                    if (generation != 0) {
                        ready = withContext(Dispatchers.IO) {
                            check(Looper.myLooper() !== Looper.getMainLooper())
                            generation
                        }
                    }
                }
                if (generation != 0 && ready == generation) {
                    val looper = remember(generation) { Looper.myLooper() }
                    SideEffect { openedOn = looper }
                    LibrarySheet("专辑详情", close = { requested.intValue = 0 }, initiallyFull = true) {
                        androidx.compose.material3.Text("已载入专辑 $generation")
                    }
                }
            }
        }
        repeat(3) { i ->
            ui.runOnIdle {
                openedOn = null
                requested.intValue = i + 1
            }
            val label = "已载入专辑 ${i + 1}"
            waitFor(label)
            ui.onNodeWithText(label).assertIsDisplayed()
            ui.runOnIdle { Assert.assertSame(Looper.getMainLooper(), openedOn) }
            ui.onNodeWithContentDescription("返回上一级").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test fun anUnpairedLibraryCanBeSortedFilteredAndSearchedWithoutNetwork() {
        val song = Track("8".repeat(24), "江上秋月", "乐手甲", "桥与月", "本机", 245,
            "song", "", "", 0, "", "content://fixture.invalid/river")
        val previous = ShelfPlan.read(c)
        try {
            runBlocking { ListeningLibrary.register(c, listOf(song)) }
            ui.setContent { ChajianTheme { MusicDesk(SettingsState(), true) } }
            waitFor("我喜欢")
            ui.onNodeWithContentDescription("整理与任务").performClick()
            ui.onNodeWithText("入库任务").assertDoesNotExist()
            ui.onNodeWithText("编辑音乐首页").performClick()
            ui.onNodeWithContentDescription("上移收藏专辑").performClick()
            ui.onNodeWithContentDescription("显示关注歌手").performClick()
            ui.onNodeWithText("保存布局").performClick()
            ui.waitUntil(5000) { ShelfSection.ARTISTS in ShelfPlan.read(c).hidden }
            Assert.assertEquals(ShelfSection.ALBUMS, ShelfPlan.read(c).order.first())
            tab(1)
            ui.onNodeWithText("专辑").performClick()
            // A previous mix can contain songs from other albums. The lazy library
            // must find the fixture even when it sorts past the first viewport.
            fun findAlbum() {
                ui.waitUntil(12_000) { ui.onAllNodesWithTag("music-results").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag("music-results").performScrollToNode(hasText("桥与月"))
                ui.onNodeWithText("桥与月").assertIsDisplayed()
            }
            findAlbum()
            ui.onNodeWithContentDescription("改用列表").performClick()
            findAlbum()
            ui.onNodeWithContentDescription("改用封面墙").performClick()
            findAlbum()
            ui.onNodeWithText("桥与月").performClick()
            waitFor("收藏专辑")
            ui.waitUntil(6000) { ui.onAllNodes(hasText("收藏专辑") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("收藏专辑").performClick()
            waitFor("取消收藏专辑")
            ui.onNodeWithContentDescription("关闭面板").performClick()
            ui.onNodeWithText("单曲").performClick()
            ui.onNodeWithContentDescription("筛选曲库").performClick()
            ui.onNodeWithTag("filter-library").performTextInput("秋月")
            waitFor("江上秋月")
            ui.onNodeWithText("多选").performClick()
            ui.onNodeWithText("江上秋月").performClick()
            waitFor("播放 1")
            // Complete a second filter while selected. Keep rows that still match.
            ui.onNodeWithTag("filter-library").performTextReplacement("江上")
            waitFor("1 首")
            ui.onNodeWithText("播放 1").assertIsEnabled()
            ui.onNodeWithText("取消").performClick()
            tab(2)
            waitFor("从手机开始")
            ui.onNodeWithText("在线").assertDoesNotExist()
            ui.onNodeWithTag("music-finder-query").performTextInput("秋月")
            ui.onNodeWithContentDescription("在手机搜索").performClick()
            waitFor("江上秋月")
            ui.onNodeWithText("全部").performClick()
            ui.onNodeWithContentDescription("在全部搜索").performClick()
            waitFor("江上秋月")
            tab(0)
            waitFor("收藏专辑")
            ui.onNodeWithContentDescription("查找收藏").performClick()
            ui.onNodeWithTag("saved-filter").performTextInput("桥与月")
            val result = hasText("桥与月") and hasAnyAncestor(hasTestTag("saved-results"))
            ui.onNode(result).assertExists().performClick()
            waitFor("取消收藏专辑")
        } finally {
            previous.save(c)
            runBlocking { ListeningLibrary.bookmark(c, song, LibraryFacet.ALBUM, false) }
        }
    }
    @Test fun addFromLibraryKeepsTapOrderAcrossFiltersAndAllowsAnotherOccurrence() {
        val a = Track("9".repeat(24), "小舟入港", "试音", "旅程", "本机", 123, "song", "", "", 0, "",
            "content://fixture.invalid/boat")
        val b = a.copy(key = "7".repeat(24), name = "小舟起航", document = "content://fixture.invalid/wake")
        val seed = runBlocking {
            ListeningLibrary.register(c, listOf(a, b))
            ListeningLibrary.save(c, "航线", emptyList())
        }
        try {
            ui.setContent { ChajianTheme { LocalMixEditor(seed, {}) { _, _ -> } } }
            waitFor("从曲库选择")
            ui.onNodeWithText("从曲库选择").performClick()
            fun choose(t: Track) {
                ui.onNodeWithTag("add-song-filter").performTextReplacement(t.name)
                val row = hasText(t.name) and hasAnyAncestor(hasTestTag("songs-to-add"))
                ui.waitUntil(8_000) { ui.onAllNodes(row).fetchSemanticsNodes().size == 1 }
                ui.onNode(row).performClick()
            }
            choose(b)
            choose(a)
            ui.onNodeWithText("添加 2 首").performClick()
            waitFor("编辑手机歌单")
            ui.onNodeWithText("添加歌曲").performScrollTo().performClick()
            choose(b)
            ui.onNodeWithText("添加 1 首").performClick()
            ui.onNodeWithText("保存").performScrollTo().performClick()
            waitFor("编辑")
            runBlocking {
                val mix = ListeningLibrary.mixes(c).single { it.id == seed.id }
                Assert.assertEquals(listOf(b.key,a.key,b.key), ListeningLibrary.tracks(c, mix).map { it.key })
            }
        } finally {
            runBlocking { ListeningLibrary.mixes(c).find { it.id == seed.id }?.let { ListeningLibrary.remove(c, it) } }
        }
    }

    @Test fun filteredMixKeepsTheOriginalNumbersAndPlaysOnlyTheMatchingOccurrences() {
        val a = Track("5".repeat(24), "午后渡口", "合成", "短途", "本机", 93, "song", "", "", 0, "",
            "content://fixture.invalid/dock")
        val b = a.copy(key = "6".repeat(24), name = "江心", document = "content://fixture.invalid/river")
        val seed = runBlocking { ListeningLibrary.save(c, "摆渡", listOf(a) + List(7) { b } + a) }
        try {
            var selection = emptyList<Track>()
            var at = -1
            ui.setContent {
                ChajianTheme {
                    LocalMixEditor(seed, {}) { list, start ->
                        selection = list
                        at = list.indexOfFirst { it === start }
                    }
                }
            }
            waitFor("筛选歌曲、专辑、歌手")
            ui.onNodeWithTag("mix-filter").performTextReplacement("午后渡口")
            waitFor("播放匹配项")
            ui.onNodeWithTag("mix-slot-8").performClick()
            ui.runOnIdle {
                Assert.assertEquals(listOf(a.key, a.key), selection.map { it.key })
                Assert.assertEquals(1, at)
            }
            ui.onNodeWithContentDescription("清空歌单筛选").performClick()
            waitFor("播放全部")
            Assert.assertEquals(9, runBlocking { ListeningLibrary.tracks(c, seed) }.size)
        } finally {
            runBlocking { ListeningLibrary.remove(c, seed) }
        }
    }

    @Test fun mismatchedCandidateStartsEmptyAndCannotReplaceALockedField() {
        val a = Track("8".repeat(24), "风向", "合成", "", "本机", 120, "song", "", "", 0, "")
        val live = ReleaseCandidate("风向 Live", "合成", "海边", "", "2020", 135, "", "", "two", "stage")
        var choice = emptySet<LabelField>()
        ui.setContent {
            ChajianTheme {
                CandidateReview(a, live, LabelField.entries.associateWith(a::field), setOf(LabelField.NAME), {}) {
                    choice = it
                }
            }
        }
        ui.onNodeWithTag("candidate-apply").assertIsNotEnabled()
        ui.onNodeWithTag("candidate-NAME").assertIsNotEnabled()
        ui.onNodeWithTag("candidate-ALBUM").performScrollTo().performClick()
        ui.onNodeWithTag("candidate-apply").performClick()
        ui.runOnIdle { Assert.assertEquals(setOf(LabelField.ALBUM), choice) }
    }

    @Test fun dialogPredictiveBackFollowsBothEdgesAndCanBeCancelledBeforeCommit() {
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var motion: ReturnMotion
        lateinit var frame: LayoutCoordinates
        var completed = 0
        ui.setContent {
            ChajianTheme {
                val scope = rememberCoroutineScope()
                val back = remember { ReturnMotion(scope) }
                val bounds = remember { SleeveBounds() }
                PlayerStage(back, 0, true, { completed++ }, Color.Gray, bounds) {
                    val owner = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
                    SideEffect { dispatcher = owner.onBackPressedDispatcher; motion = back }
                    Box(Modifier.fillMaxSize().testTag("stage-content").onGloballyPositioned { frame = it })
                }
            }
        }
        ui.waitForIdle()
        // getUnclippedBoundsInRoot uses the original layout size. Map both corners
        // through the live graphics layer to measure its scale without clipping.
        fun corners() = ui.runOnIdle {
            frame.localToRoot(Offset.Zero) to frame.localToRoot(Offset(frame.size.width.toFloat(), 0f))
        }
        val before = corners()
        for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT, BackEventCompat.EDGE_LEFT)) {
            fun event(f: Float) = BackEventCompat(if (edge == BackEventCompat.EDGE_LEFT) 310f*f else 900f-310f*f,
                400f, f, edge, SystemClock.uptimeMillis())
            ui.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
            for (p in listOf(.12f, .39f, .62f)) ui.runOnIdle { dispatcher.dispatchOnBackProgressed(event(p)) }
            ui.waitUntil(5_000) { motion.fraction >= .6f }
            Assert.assertEquals(if (edge == BackEventCompat.EDGE_LEFT) 1 else -1, motion.edge)
            val preview = corners()
            val scale = (preview.second.x - preview.first.x) / (before.second.x - before.first.x)
            Assert.assertTrue("preview must shrink and descend from $before to $preview",
                scale in 0.40f..0.75f && preview.first.y > before.first.y)
            ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            ui.waitUntil(5_000) { !motion.active }
            Assert.assertEquals(0, completed)
            Assert.assertEquals(before, corners())
        }
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.waitUntil(5_000) { completed == 1 }
    }
}
