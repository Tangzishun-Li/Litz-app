package site.litzs.pulse

import android.os.Looper
import android.os.SystemClock
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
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
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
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
    private fun restoreHome(previous: NasProfile?) {
        if (previous != null) NasAccess.select(c, previous) else NasAccess.forget(c, NasRoute.HOME)
    }
    private fun cleanupLocalSongs(keys: List<String>) {
        if (keys.isEmpty()) return
        runBlocking { ListeningLibrary.purge(c, keys) }
    }

    @Test fun unpairedHomeReachesNasWithoutMediaPermissionAndKeepsImportsInManagement() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        check(NasAccess.read(c, NasRoute.HOME) == null && NasAccess.read(c, NasRoute.RELAY) == null)
        val before = LitzPlayer.state.value
        ui.setContent { ChajianTheme { MusicDesk(SettingsState(), false) } }
        waitFor("网易云收藏")
        ui.onNodeWithText("打开本地音频").assertDoesNotExist()
        ui.onNodeWithText("选文件夹").assertDoesNotExist()
        ui.onNodeWithContentDescription("整理与任务").performClick()
        ui.onNodeWithText("飞牛播放").performScrollTo().assertIsDisplayed().performClick()
        waitFor("Navidrome 根地址")
        // The NAS browser opens at full height. It has a back arrow and no
        // drawer close button, even with an empty profile.
        ui.onNodeWithContentDescription("关闭面板").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回上一级").assertIsDisplayed().performClick()
        ui.waitUntil(12_000) {
            ui.onAllNodesWithText("Navidrome 根地址").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithText("网易云收藏").assertIsDisplayed()
        ui.onNodeWithText("我喜欢").assertDoesNotExist()
        ui.onNodeWithText("本机收藏").assertDoesNotExist()
        ui.onNodeWithText("在线收藏").assertDoesNotExist()
        ui.onNodeWithTag("cloud-heart").assertHasClickAction().performClick()
        waitFor("请先连接音乐服务并授权网易云")
        ui.onNode(hasText("网易云收藏") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("查看本机收藏").assertDoesNotExist()
        ui.onNodeWithText("返回").performClick()
        ui.onNodeWithText("网易云歌单").performClick()
        waitFor("请先连接音乐服务并授权网易云")
        ui.onNode(hasText("网易云歌单") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("查看本机收藏").assertDoesNotExist()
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
            fun readable(title: String) {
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
            listOf("网易云收藏", "网易云歌单", "找歌下载", "飞牛入库任务").forEach { title ->
                home.performScrollToNode(hasText(title))
                readable(title)
            }
            val download = ui.onNodeWithText("找歌下载").getUnclippedBoundsInRoot()
            val delivery = ui.onNodeWithText("飞牛入库任务").getUnclippedBoundsInRoot()
            Assert.assertTrue("Large type needs separate task rows", download.bottom <= delivery.top)
            ui.onNodeWithText("我喜欢").assertDoesNotExist()
            ui.onNodeWithText("本机收藏").assertDoesNotExist()
            ui.onNodeWithText("在线收藏").assertDoesNotExist()
            ui.onNodeWithContentDescription("整理与任务").performClick()
            ui.onNodeWithText("飞牛播放").performScrollTo()
            readable("飞牛播放")
            ui.onNodeWithText("服务器收藏").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭面板").performClick()
            tab(1)
            waitFor("单曲")
            readable("网易云收藏")
            readable("单曲")
            ui.onNodeWithText("本机收藏").assertDoesNotExist()
            Assert.assertEquals(12_000L, LitzPlayer.state.value.position)
            Assert.assertFalse(LitzPlayer.state.value.playing)
        } finally { ui.runOnIdle { LitzPlayer.publish(c, old) } }
    }

    @Test fun listeningHistorySuppliesRealRanksAndLegacyLikesStayReadableInManagement() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val previous = ShelfPlan.read(c)
        val songs = listOf("海面初晴", "树影摇曳", "风经过窗台", "晚班电车").mapIndexed { i, title ->
            Track((3761+i).toString().padStart(24, 'd'), title, "夏日小组", "天亮之前", "本机", 185,
                "song", "", "", 0, "", "content://fixture.invalid/rank/" + i)
        }
        val pref = MusicRoutes.prefs(c)
        val record = pref.getBoolean("record", true)
        val now = System.currentTimeMillis()
        try {
            pref.edit().putBoolean("record", true).apply()
            ShelfPlan(hidden = ShelfSection.entries.toSet() - ShelfSection.RECENT - ShelfSection.FREQUENT).save(c)
            runBlocking {
                songs.forEachIndexed { i, track ->
                    repeat(i + 2) { n -> ListeningLibrary.record(c, track, 27_000L, now - i*600_000L - n*30_000L) }
                }
                ListeningLibrary.like(c, songs.first(), true)
            }
            val paired = SettingsState(pairing = Pairing("https://fixture.invalid", "", ""))
            ui.setContent { ChajianTheme { MusicDesk(paired, false) } }
            waitFor("最近常听")
            val ranked = hasAnyAncestor(hasTestTag("frequent-songs"))
            val most = ui.onNode(hasText(songs.last().name) and ranked)
            most.assertIsDisplayed().assertHasClickAction()
            val second = ui.onNode(hasText(songs[2].name) and ranked)
            Assert.assertTrue(most.fetchSemanticsNode().boundsInRoot.top < second.fetchSemanticsNode().boundsInRoot.top)
            ui.onNode(hasText("听了2 分 15 秒", substring = true) and ranked).assertExists()
            ui.onNode(hasText(songs.first().name) and ranked).assertDoesNotExist()
            ui.onNodeWithText("本机收藏").assertDoesNotExist()
            captureMusicFrame("history")
            ui.onNodeWithContentDescription("全部常听歌曲").performClick()
            waitFor("按最近 30 天的有效播放时长排序")
            ui.onNodeWithContentDescription("关闭面板").performClick()
            tab(1)
            waitFor("单曲")
            ui.onNodeWithContentDescription("播放本机收藏").assertDoesNotExist()
            ui.onNodeWithText("旧版手机记录").assertDoesNotExist()
            ui.onNodeWithText("网易云收藏").assertIsDisplayed().assertHasClickAction().performClick()
            waitFor("当前连接不支持个人歌单")
            ui.onNode(hasText("网易云收藏") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            ui.onNodeWithText("返回").performClick()
            ui.onNodeWithTag("music-tab-1").assertIsSelected()
            ui.onNodeWithContentDescription("整理与任务").performClick()
            ui.onNodeWithText("导入与空间").performClick()
            ui.onNodeWithText("旧版在线记录").performScrollTo().assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithText("旧版手机记录").performScrollTo().assertIsDisplayed().performClick()
            val playLocal = hasText("播放全部") and hasAnyAncestor(isDialog())
            ui.waitUntil(12_000) { ui.onAllNodes(playLocal and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(playLocal).assertIsEnabled().assertHasClickAction()
            ui.onNode(hasText("旧版手机记录") and hasAnyAncestor(isDialog())).assertIsDisplayed().assertIsSelected()
            ui.onNode(hasText(songs.first().name) and hasAnyAncestor(isDialog())).assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithText("我喜欢").assertDoesNotExist()
            ui.onNodeWithContentDescription("详情 " + songs.first().name).performClick()
            waitFor("歌曲详情")
            ui.onNodeWithText("写入位置", substring = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("取消喜欢").assertDoesNotExist()
            ui.onNodeWithContentDescription("去网易云收藏").assertDoesNotExist()
            ui.onNodeWithContentDescription("已在网易云收藏").assertDoesNotExist()
            Assert.assertTrue(runBlocking { ListeningLibrary.lookup(c, songs.first().key)?.liked == true })
        } finally {
            previous.save(c)
            pref.edit().putBoolean("record", record).apply()
            runBlocking { ListeningLibrary.like(c, songs.first(), false) }
        }
    }

    @Test fun collapsedHandleSharesTheLastRowWithRealTouchTargetsAndCanMoveAside() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val previous = LitzPlayer.state.value
        val song = Track("d3".repeat(12), "月影", "画廊", "一封信", "本机", 188, "song",
            "", "", 0, "", "content://fixture.invalid/shore")
        val window = MusicWindow(-2)
        val scroll = ScrollState(0)
        val hits = mutableListOf<Int>()
        var enabled by mutableStateOf(true)
        try {
            ui.runOnIdle { LitzPlayer.publish(c, Deck(listOf(song), position = 37_000L, duration = 188_000L)) }
            ui.setContent {
                ChajianTheme {
                    CompositionLocalProvider(LocalMusicWindow provides window) {
                        Box(Modifier.size(320.dp, 360.dp).testTag("viewport")) {
                            GlobalPlayback(window, root = true, musicPage = true, enabled = enabled) {
                                Column(Modifier.fillMaxSize().testTag("underlay").verticalScroll(scroll)) {
                                    repeat(18) {
                                        Row(Modifier.fillMaxWidth().height(60.dp)) {
                                            repeat(3) { column ->
                                                Box(Modifier.weight(1f).fillMaxHeight().clickable { hits += column })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val viewport = ui.onNodeWithTag("viewport")
            val page = viewport.fetchSemanticsNode().boundsInRoot
            val tab = ui.onNodeWithTag("music-reveal")
            val initial = tab.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val y = initial.center.y - page.top
            fun contentBottom() = ui.onNodeWithTag("underlay").fetchSemanticsNode().boundsInRoot.bottom
            Assert.assertEquals(page.bottom, contentBottom(), 1f)
            Assert.assertTrue(initial.width < page.width / 2)
            // Inject into the host at the tab's height, not through the children's semantics.
            viewport.performTouchInput { click(Offset(width * .1f, y)) }
            ui.runOnIdle { Assert.assertEquals(listOf(0), hits) }
            viewport.performTouchInput { click(Offset(width * .9f, y)) }
            ui.runOnIdle { Assert.assertEquals(listOf(0, 2), hits) }
            viewport.performTouchInput { swipe(Offset(center.x, y), Offset(width - 2f, y), 350) }
            val moved = tab.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            Assert.assertTrue("tab $moved must free centre of $page", moved.left > page.center.x)
            viewport.performTouchInput { click(Offset(center.x, y)) }
            ui.runOnIdle { Assert.assertEquals(listOf(0, 2, 1), hits) }
            viewport.performTouchInput { swipe(Offset(width * .1f, y), Offset(width * .1f, y * .4f), 400) }
            ui.runOnIdle { Assert.assertTrue(scroll.value > 0) }
            tab.performTouchInput { swipeUp() }
            ui.onNodeWithTag("music-strip").assertIsDisplayed()
            Assert.assertTrue(contentBottom() < page.bottom)
            ui.runOnIdle { window.hide(); enabled = false }
            ui.onNodeWithTag("music-strip").assertDoesNotExist()
            tab.assertDoesNotExist()
            Assert.assertEquals(page.bottom, contentBottom(), 1f)
            Assert.assertEquals(37_000L, LitzPlayer.state.value.position)
            Assert.assertFalse(LitzPlayer.state.value.playing)
        } finally { ui.runOnIdle { LitzPlayer.publish(c, previous) } }
    }

    @Test fun largeBilingualPlayerKeepsItsTitleSelectionAndControlsReachable() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val old = LitzPlayer.state.value
        val previous = SongLyrics.embedded.value
        val song = Track("d8".repeat(12), "乘最后一班列车去海边看日出（旅途现场版）", "新月乐队",
            "从这里出发", "本机", 188, "song", "", "", 0, "", "content://fixture.invalid/sunset")
        val words = listOf("星星熄灭以前", "月亮留在窗边", "云散了", "沿着长长的海岸线", "听潮声", "等天亮", "列车在海边停下", "远方亮起灯光")
        val translation = listOf("Before the stars fade", "Moonlight on the sill", "Clouds drift away",
            "Along the winding shore", "Listen to the tide", "Wait for daybreak", "By the sea", "Lights in the distance")
        val raw = words.mapIndexed { i, line ->
            val stamp = "[00:" + (i * 5).toString().padStart(2,'0') + ".00]"
            stamp + line + "\n" + stamp + translation[i]
        }.joinToString("\n")
        try {
            ui.runOnIdle {
                LitzPlayer.publish(c, Deck(listOf(song), position = 16_000L, duration = 188_000L))
                SongLyrics.embedded.value = song.key to raw
            }
            ui.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.45f)) {
                    ChajianTheme { PlayerRoom(null, initialPage = 1) {} }
                }
            }
            waitFor(translation[3])
            ui.onNodeWithText(song.name).assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithText(translation[3]).assertIsDisplayed().assertIsSelected()
            // Verify the actual text layout inside the player dialog.
            val subtitle = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(translation[3], useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(subtitle) }
            val layout = subtitle.single()
            Assert.assertEquals(1.45f, layout.layoutInput.density.fontScale, .01f)
            val bounds = "subtitle box=" + layout.size + " paragraph=" + layout.multiParagraph.width +
                " x " + layout.multiParagraph.height + " lines=" + layout.lineCount
            Assert.assertFalse("width overflow $bounds", layout.didOverflowWidth)
            Assert.assertFalse("height overflow $bounds", layout.didOverflowHeight)
            Assert.assertFalse(bounds, layout.hasVisualOverflow)
            Assert.assertEquals(bounds, translation[3].length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            ui.onNodeWithContentDescription("换源").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithContentDescription("歌词选项").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithContentDescription("展开播放队列").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithTag("seek-exact").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithText("接下来").assertDoesNotExist()
            captureMusicFrame("large-lyrics")
            val stage = ui.onNodeWithTag("player-stage").fetchSemanticsNode().boundsInRoot
            ui.onNodeWithContentDescription("歌词选项").performClick()
            val options = ui.onNodeWithTag("player-actions").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            Assert.assertTrue("options $options should fill the bottom of $stage", options.width > stage.width * .8f)
            ui.onNodeWithTag("lyric-shortcuts").assertIsDisplayed()
            captureMusicFrame("large-lyrics-actions")
            for (label in listOf("校准歌词", "歌词与翻译", "歌曲详情与离线", "桌面歌词", "播放与网络设置", "停止并清空队列")) {
                ui.onNodeWithText(label).performScrollTo().assertIsDisplayed().assertHasClickAction()
                val metrics = mutableListOf<TextLayoutResult>()
                ui.onNodeWithText(label, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(metrics) }
                val result = metrics.single()
                Assert.assertEquals(label, 1.45f, result.layoutInput.density.fontScale, .01f)
                Assert.assertFalse(label, result.hasVisualOverflow)
                Assert.assertEquals(label, label.length, result.getLineEnd(result.lineCount - 1, visibleEnd = true))
            }
            val desktopBefore = FloatingLyricsPrefs.read(c)
            ui.onNodeWithText("桌面歌词").performScrollTo().performClick()
            waitFor("显示桌面歌词")
            ui.onNodeWithTag("floating-lyrics-settings").assertIsDisplayed()
            ui.onNodeWithText("桌面歌词预览").assertIsDisplayed()
            ui.onNodeWithText("显示桌面歌词").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("去授权").assertDoesNotExist()
            for (label in listOf("字号", "宽度", "不透明度")) {
                ui.onNodeWithContentDescription(label).performScrollTo().assertIsDisplayed().assertIsEnabled()
            }
            for (label in listOf("显示译文", "锁定位置并穿透触摸", "恢复默认位置")) {
                ui.onNodeWithText(label).performScrollTo().assertIsDisplayed().assertHasClickAction()
            }
            ui.onNodeWithContentDescription("返回上一级").performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("floating-lyrics-settings").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("player-lyrics").assertIsDisplayed()
            ui.onNodeWithContentDescription("歌词选项").performClick()
            ui.onNodeWithContentDescription("收起选项").performClick()
            ui.onNodeWithTag("player-actions").assertDoesNotExist()
            ui.onNodeWithContentDescription("返回封面").performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("player-cover").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("player-song-details").assertTextContains(song.name).assertIsDisplayed()
            ui.onNodeWithContentDescription("展开播放队列").assertIsDisplayed()
            ui.onNodeWithContentDescription("播放选项").performClick()
            ui.onNodeWithText("桌面歌词").performScrollTo().assertIsDisplayed().performClick()
            waitFor("显示桌面歌词")
            ui.onNodeWithContentDescription("返回上一级").performClick()
            ui.waitUntil(12_000) { ui.onAllNodesWithTag("floating-lyrics-settings").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("player-cover").assertIsDisplayed()
            Assert.assertEquals(desktopBefore, FloatingLyricsPrefs.read(c))
            Assert.assertEquals(16_000L, LitzPlayer.state.value.position)
            Assert.assertFalse(LitzPlayer.state.value.playing)
        } finally {
            ui.runOnIdle {
                SongLyrics.embedded.value = previous
                LitzPlayer.publish(c, old)
            }
        }
    }

    @Test fun pairedCloudEntryOpensPlaylistSearchWithoutSendingAnything() {
        val paired = SettingsState(pairing = Pairing("https://fixture.invalid", "", ""))
        ui.setContent { ChajianTheme { MusicDesk(paired, false) } }
        waitFor("网易云歌单")
        ui.onNodeWithText("在线收藏").assertDoesNotExist()
        ui.onNodeWithText("网易云收藏").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithTag("cloud-heart").performClick()
        waitFor("当前连接不支持个人歌单")
        ui.onNode(hasText("网易云收藏") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("搜索公开歌单").assertIsDisplayed()
        ui.onNodeWithText("返回").performClick()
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

    @Test fun onlineListeningStartsWithConnectedSourcesButKeepsExplicitChoices() {
        val paired = SearchShelf()
        paired.initialSource(true, true)
        Assert.assertEquals(MusicOrigin.ALL, paired.zone)
        paired.change(MusicOrigin.PHONE)
        paired.initialSource(true, true)
        Assert.assertEquals(MusicOrigin.PHONE, paired.zone)
        val household = SearchShelf()
        household.initialSource(false, true)
        Assert.assertEquals(MusicOrigin.NAS, household.zone)
        Assert.assertTrue(household.results.isEmpty())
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
            waitFor("网易云收藏")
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
            ui.onNodeWithText("手机").performClick()
            waitFor("从手机开始")
            tab(0)
            waitFor("收藏专辑")
            // Home search now starts the fixed phone + NAS + NetEase query page; saved search lives beside local favorites.
            ui.onNodeWithContentDescription("搜索音乐").performClick()
            ui.waitUntil(6_000) { ui.onAllNodesWithTag("music-finder-query").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("music-finder-query").assertIsDisplayed()
            ui.onNodeWithText("搜索范围  ·  手机").assertIsDisplayed()
            ui.onNodeWithText("一次查看多个版本").assertIsDisplayed()
            ui.onNodeWithText("点搜索后联查手机、飞牛和网易云", substring = true).assertExists()
            ui.onNodeWithText("分源搜索").assertExists()
            tab(1)
            ui.waitUntil(6_000) { ui.onAllNodesWithContentDescription("查找收藏").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("查找收藏").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithTag("saved-filter").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("saved-filter").performTextInput("桥与月")
            val result = hasText("桥与月") and hasAnyAncestor(hasTestTag("saved-results"))
            ui.waitUntil(8_000) { ui.onAllNodes(result).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(result).assertExists().performClick()
            waitFor("取消收藏专辑")
        } finally {
            previous.save(c)
            runBlocking { ListeningLibrary.bookmark(c, song, LibraryFacet.ALBUM, false) }
        }
    }

    @Test fun homeSearchUsesTheFixedThreeSourcesAndShowsSingleSourceFailure() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val previousHome = NasAccess.read(c, NasRoute.HOME)
        val previousFixture = PlaybackTransport.fixture
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        val term = "联航$token"
        val phoneKey = (token + "p".repeat(24)).take(24)
        val phone = Track(phoneKey, term + "手机曲", "手机乐手", "手机合辑", "本机", 190,
            "song", "", "", 1_000_000, "", "content://fixture.invalid/" + token)
        val profile = NasProfile(NasRoute.HOME, "https://fixture.invalid", "listener", "x", "", false)
        val nasTitle = term + "云端曲"
        PlaybackTransport.fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "fixture.invalid")
            val song = JSONObject().put("id", "fixture-song").put("title", nasTitle)
                .put("artist", "飞牛乐手").put("album", "云端合辑").put("duration", 177)
                .put("suffix", "flac").put("contentType", "audio/flac").put("size", 2_000_000)
            val root = JSONObject().put("subsonic-response", JSONObject().put("status", "ok")
                .put("version", "1.16.1")
                .put("searchResult3", JSONObject().put("song", JSONArray().put(song))))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(root.toString().toResponseBody()).build()
        }.build()
        try {
            runBlocking { ListeningLibrary.register(c, listOf(phone)) }
            NasAccess.select(c, profile)
            val paired = SettingsState(pairing = Pairing("https://fixture.invalid", "", ""))
            ui.setContent { ChajianTheme { MusicDesk(paired, false) } }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithContentDescription("搜索音乐").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithContentDescription("搜索音乐").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithTag("music-search").fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText("搜索范围  ·  手机、飞牛、网易云").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("搜索范围  ·  手机、飞牛、网易云").assertIsDisplayed()
            ui.onNodeWithText("一次查看多个版本").assertIsDisplayed()
            ui.onNodeWithTag("music-finder-query").performTextInput(term)
            val searchAll = hasContentDescription("在全部搜索") and isEnabled()
            ui.waitUntil(10_000) { ui.onAllNodes(searchAll).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("在全部搜索").performClick()
            ui.waitUntil(20_000) {
                ui.onAllNodesWithText("手机  ·  1 项").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("飞牛  ·  1 项").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("网易云  ·  失败 · 暂时不可用").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("手机  ·  1 项").assertIsDisplayed()
            ui.onNodeWithText("飞牛  ·  1 项").assertIsDisplayed()
            ui.onNodeWithText("网易云  ·  失败 · 暂时不可用").assertIsDisplayed()
            ui.onNodeWithText(term + "手机曲").assertExists()
            ui.onNodeWithText(nasTitle).assertExists()
        } finally {
            PlaybackTransport.fixture = previousFixture
            if (previousHome != null) NasAccess.select(c, previousHome) else NasAccess.forget(c, NasRoute.HOME)
            cleanupLocalSongs(listOf(phone.key))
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
                val picker = hasAnyAncestor(hasTestTag("songs-to-add"))
                val row = hasText(t.name) and picker
                val other = hasText(if (t == a) b.name else a.name) and picker
                // The first unfiltered lookup may already contain both songs.
                ui.waitUntil(8_000) {
                    ui.onAllNodes(row).fetchSemanticsNodes().size == 1 &&
                        ui.onAllNodes(other).fetchSemanticsNodes().isEmpty()
                }
                ui.onNode(row).assertIsDisplayed().performClick()
            }
            fun append(count: Int, total: Int) {
                // The keyboard moves the add button. The editor behind the picker
                // remains in the semantics tree even while the picker is open.
                Espresso.closeSoftKeyboard()
                ui.waitForIdle()
                ui.onNodeWithText("添加 $count 首").assertIsDisplayed().assertIsEnabled().performClick()
                ui.waitUntil(8_000) { ui.onAllNodesWithTag("songs-to-add").fetchSemanticsNodes().isEmpty() }
                waitFor("手机 · $total 项 · 版本 " + seed.version)
            }
            choose(b)
            choose(a)
            append(2, 2)
            waitFor("编辑手机歌单")
            ui.onNodeWithText("添加歌曲").performScrollTo().performClick()
            choose(b)
            append(1, 3)
            ui.onNodeWithText("保存").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
            waitFor("编辑")
            runBlocking {
                val mix = ListeningLibrary.mixes(c).single { it.id == seed.id }
                Assert.assertTrue(mix.version > seed.version)
                Assert.assertEquals(3, mix.size)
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
            ui.runOnIdle {
                dispatcher.dispatchOnBackStarted(event(0f))
                Assert.assertTrue(motion.active)
                Assert.assertEquals(0f, motion.fraction, 0f)
            }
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
        ui.runOnIdle {
            fun event(f: Float) = BackEventCompat(300f * f, 400f, f, BackEventCompat.EDGE_LEFT,
                SystemClock.uptimeMillis())
            dispatcher.dispatchOnBackStarted(event(0f))
            dispatcher.dispatchOnBackProgressed(event(.67f))
            dispatcher.dispatchOnBackProgressed(event(.28f))
            Assert.assertEquals(.28f, motion.fraction, .001f)
            Assert.assertEquals(0, completed)
            dispatcher.onBackPressed()
            // No delayed pop, no settle animation after the navigation event.
            Assert.assertEquals(1, completed)
            Assert.assertFalse(motion.active)
        }
        ui.waitForIdle()
        Assert.assertEquals(1, completed)
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.waitUntil(5_000) { completed == 2 }
    }

    @Test fun longTrackDetailOpensPlayableArtistSongsWithoutGuessingMerges() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        val title = "一段需要完整折行显示而不截断的合成录音标题"
        val credit = "甲、乙-" + token.take(8)
        val local = Track(token.take(22) + "a1", title, credit, "合辑", "本机", 205, "song", "", "",
            1_000_000, "", "content://fixture.invalid/artist/" + token)
        val otherCredit = local.copy(key = token.take(22) + "a2", name = "只署名甲", artist = "甲")
        val otherSource = local.copy(key = token.take(22) + "a3", name = "网易云同名", document = "", source = "netease")
        val sameSource = local.copy(key = token.take(22) + "a4", name = "同署名另一首")
        val played = mutableStateOf<List<Track>?>(null)
        var open by mutableStateOf(true)
        try {
            runBlocking { ListeningLibrary.register(c, listOf(local, otherCredit, otherSource, sameSource)) }
            ui.setContent {
                ChajianTheme {
                    if (open) TrackSheet(local, { open = false },
                        artistPlay = { list, _ -> played.value = list }) {
                        played.value = listOf(local)
                        open = false
                    }
                }
            }
            ui.waitUntil(8_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            val metrics = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(title, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(metrics) }
            Assert.assertFalse("long title must be shown in full", metrics.single().hasVisualOverflow)
            val minimum = 48 * c.resources.displayMetrics.density - 1
            val splitArtists = listOf("甲", "乙-" + token.take(8))
            splitArtists.forEach { name ->
                val artistBounds = ui.onNodeWithText(name).assertHasClickAction().fetchSemanticsNode().boundsInRoot
                Assert.assertTrue("artist touch target $name $artistBounds", artistBounds.width >= minimum &&
                    artistBounds.height >= minimum)
            }
            ui.onNodeWithText("乙-" + token.take(8)).performClick()
            waitFor("歌手曲目")
            ui.waitUntil(20_000) {
                ui.onAllNodesWithTag("artist-tracks-loading").fetchSemanticsNodes().isEmpty()
            }
            ui.onNodeWithTag("artist-tracks-list").performScrollToNode(hasText("同署名另一首"))
            ui.onNodeWithText("同署名另一首").assertIsDisplayed()
            ui.onNodeWithText("不代表完整目录", substring = true).assertExists()
            Assert.assertTrue("exact phone page should contain 2 songs",
                ui.onAllNodesWithText("2 首").fetchSemanticsNodes().isNotEmpty())
            Assert.assertTrue(
                "网易云同名 must stay excluded",
                ui.onAllNodesWithText("网易云同名").fetchSemanticsNodes().isEmpty(),
            )
            Assert.assertTrue(
                "只署名甲 must stay excluded",
                ui.onAllNodesWithText("只署名甲").fetchSemanticsNodes().isEmpty(),
            )
            ui.onNodeWithText("播放全部").performClick()
            ui.waitUntil(5_000) { played.value != null }
            Assert.assertEquals(setOf(local.key, sameSource.key), played.value!!.map { it.key }.toSet())
        } finally {
            cleanupLocalSongs(listOf(local.key, otherCredit.key, otherSource.key, sameSource.key))
        }
    }

    @Test fun remoteOnlyArtistTracksAreReachableAndSourcesFailIndependently() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        val artist = "远岸乐队$token"
        val remoteTitle = "远端独有曲$token"
        val currentTitle = "打开用远端曲$token"
        val previousFixture = PlaybackTransport.fixture
        val previousHome = NasAccess.read(c, NasRoute.HOME)
        val profile = NasProfile(NasRoute.HOME, "https://fixture.invalid", "listener", "x", "", false)
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        PlaybackTransport.fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requested += path
            check(request.url.host == "fixture.invalid")
            val song = JSONObject().put("id", "remote-only-$token").put("title", remoteTitle)
                .put("artist", artist).put("album", "远岸合辑").put("duration", 183)
                .put("suffix", "flac").put("contentType", "audio/flac").put("size", 2_000_000)
            val root = JSONObject().put("subsonic-response", JSONObject().put("status", "ok")
                .put("version", "1.16.1")
                .put("searchResult3", JSONObject().put("song", JSONArray().put(song))))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(root.toString().toResponseBody()).build()
        }.build()
        val current = Track((token + "e".repeat(24)).take(24), currentTitle, artist, "远端专辑", "netease", 190,
            "song", "", "", 0, "", "")
        val listened = mutableStateOf<Track?>(null)
        val pairing = Pairing("https://fixture.invalid", "", "")
        try {
            NasAccess.select(c, profile)
            ui.setContent {
                ChajianTheme {
                    TrackSheet(current, {}, artistPlay = { _, start -> listened.value = start }, pairing = pairing) {
                        listened.value = current
                    }
                }
            }
            ui.waitUntil(8_000) { ui.onAllNodesWithText(artist).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(artist).performClick()
            waitFor("歌手曲目")
            ui.waitUntil(20_000) {
                ui.onAllNodesWithTag("artist-tracks-loading").fetchSemanticsNodes().isEmpty()
            }
            waitFor(remoteTitle)
            ui.waitUntil(12_000) { ui.onAllNodesWithText("暂时不可用").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("没有找到匹配的曲目").assertExists()
            ui.onNodeWithText("手机").assertExists()
            ui.onNodeWithText("飞牛").assertExists()
            ui.onNodeWithText("网易云").assertExists()
            ui.onNodeWithText("暂时不可用").assertExists()
            Assert.assertTrue("NAS search request", requested.any { it.endsWith("search3.view") })
            ui.onNodeWithText(remoteTitle).performClick()
            ui.waitUntil(5_000) { listened.value?.name == remoteTitle }
            Assert.assertEquals(remoteTitle, listened.value?.name)
        } finally {
            PlaybackTransport.fixture = previousFixture
            restoreHome(previousHome)
        }
    }

    @Test fun nasArtistTracksUseStableArtistIdAndLoadMoreAlbums() = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        val artist = "稳定歌手$token"
        val artistId = "artist-$token"
        val firstTitle = "首张专辑曲$token"
        val secondTitle = "次张专辑曲$token"
        val previousFixture = PlaybackTransport.fixture
        val previousHome = NasAccess.read(c, NasRoute.HOME)
        val profile = NasProfile(NasRoute.HOME, "https://fixture.invalid", "listener", "x", "", false)
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        val albumCalls = java.util.concurrent.atomic.AtomicInteger(0)
        PlaybackTransport.fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requested += path
            check(request.url.host == "fixture.invalid")
            val root = when {
                path.endsWith("search3.view") -> JSONObject().put("subsonic-response",
                    JSONObject().put("status", "ok").put("version", "1.16.1").put("searchResult3",
                        JSONObject().put("artist", JSONArray().put(JSONObject().put("id", artistId)
                            .put("name", artist).put("albumCount", 2)))))
                path.endsWith("getArtist.view") -> JSONObject().put("subsonic-response",
                    JSONObject().put("status", "ok").put("version", "1.16.1").put("artist",
                        JSONObject().put("id", artistId).put("name", artist).put("album", JSONArray()
                            .put(JSONObject().put("id", "album-a-$token").put("name", "首张")
                                .put("artist", artist).put("songCount", 1))
                            .put(JSONObject().put("id", "album-b-$token").put("name", "次张")
                                .put("artist", artist).put("songCount", 1)))))
                path.endsWith("getAlbum.view") -> {
                    val title = if (albumCalls.incrementAndGet() == 1) firstTitle else secondTitle
                    val song = JSONObject().put("id", "stable-$token-${albumCalls.get()}").put("title", title)
                        .put("artist", artist).put("album", "专辑").put("duration", 180)
                        .put("suffix", "flac").put("contentType", "audio/flac").put("size", 1_500_000)
                    JSONObject().put("subsonic-response", JSONObject().put("status", "ok")
                        .put("version", "1.16.1").put("album", JSONObject().put("id", "album")
                            .put("name", "专辑").put("artist", artist)
                            .put("song", JSONArray().put(song))))
                }
                else -> error("Unexpected request $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(root.toString().toResponseBody()).build()
        }.build()
        try {
            NasAccess.select(c, profile)
            val client = NasMusic(profile)
            val search = SongSearch(c, { client }, { _, _ -> emptyList() })
            val page = search.artist(MusicTarget(MusicScope.NAS), artist)
            Assert.assertEquals(artistId, page.stableId)
            Assert.assertEquals(listOf(firstTitle), page.exact.map { it.name })
            Assert.assertTrue(page.possible.isEmpty())
            val more = checkNotNull(page.more)
            val next = more()
            Assert.assertEquals(listOf(secondTitle), next.exact.map { it.name })
            Assert.assertTrue(requested.any { it.endsWith("getArtist.view") })
            Assert.assertEquals(2, requested.count { it.endsWith("getAlbum.view") })
        } finally {
            PlaybackTransport.fixture = previousFixture
            restoreHome(previousHome)
        }
    }

    @Test fun nasStableArtistFiltersCompilationsNearNamesAndUnrelatedAcrossAlbumsInUi() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        val artist = "海风$token"
        val artistId = "artist-$token"
        val albumUnrelated = "album-unrelated-$token"
        val albumMixed = "album-mixed-$token"
        val albumLater = "album-later-$token"
        val unrelatedTitle = "无关曲$token"
        val unrelatedTitle2 = "无关合辑曲$token"
        val collabTitle = "合唱曲$token"
        val nearTitle = "相近曲$token"
        val laterTitle = "续载曲$token"
        val requestedAlbums = java.util.concurrent.CopyOnWriteArrayList<String>()
        var duplicateArtistNames = true
        val previousFixture = PlaybackTransport.fixture
        val previousHome = NasAccess.read(c, NasRoute.HOME)
        val profile = NasProfile(NasRoute.HOME, "https://fixture.invalid", "listener", "x", "", false)
        fun song(id: String, title: String, credit: String) = JSONObject()
            .put("id", id).put("title", title).put("artist", credit).put("album", "合成专辑")
            .put("duration", 180).put("suffix", "flac").put("contentType", "audio/flac").put("size", 1_500_000)
        PlaybackTransport.fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "fixture.invalid")
            val path = request.url.encodedPath
            val form = okio.Buffer().apply { request.body?.writeTo(this) }.readUtf8()
            val id = form.split('&').firstOrNull { it.startsWith("id=") }?.substring(3).orEmpty()
            val root = when {
                path.endsWith("search3.view") -> {
                    val artists = JSONArray()
                    if (duplicateArtistNames) artists.put(JSONObject().put("id", "other-$token")
                        .put("name", artist).put("albumCount", 1))
                    artists.put(JSONObject().put("id", artistId).put("name", artist).put("albumCount", 3))
                    JSONObject().put("subsonic-response", JSONObject().put("status", "ok")
                        .put("version", "1.16.1").put("searchResult3", JSONObject().put("artist", artists)))
                }
                path.endsWith("getArtist.view") -> JSONObject().put("subsonic-response",
                    JSONObject().put("status", "ok").put("version", "1.16.1")
                        .put("artist", JSONObject().put("id", artistId).put("name", artist)
                            .put("album", JSONArray()
                                .put(JSONObject().put("id", albumUnrelated).put("name", "无关专辑")
                                    .put("artist", artist).put("songCount", 1))
                                .put(JSONObject().put("id", albumMixed).put("name", "合辑专辑")
                                    .put("artist", artist).put("songCount", 3))
                                .put(JSONObject().put("id", albumLater).put("name", "续载专辑")
                                    .put("artist", artist).put("songCount", 1)))))
                path.endsWith("getAlbum.view") -> {
                    requestedAlbums += id
                    val songs = when (id) {
                        albumUnrelated -> JSONArray().put(song("u-$token", unrelatedTitle, "别人$token"))
                        albumMixed -> JSONArray()
                            .put(song("c-$token", collabTitle, "$artist、合作者$token"))
                            .put(song("n-$token", nearTitle, "${artist}现场"))
                            .put(song("x-$token", unrelatedTitle2, "别人$token"))
                        albumLater -> JSONArray().put(song("l-$token", laterTitle, artist))
                        else -> JSONArray()
                    }
                    JSONObject().put("subsonic-response", JSONObject().put("status", "ok")
                        .put("version", "1.16.1").put("album", JSONObject().put("id", id)
                            .put("name", "合成专辑").put("artist", artist).put("song", songs)))
                }
                else -> JSONObject().put("subsonic-response", JSONObject().put("status", "failed"))
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(root.toString().toResponseBody()).build()
        }.build()
        try {
            NasAccess.select(c, profile)
            runBlocking {
                val client = NasMusic(profile)
                val search = SongSearch(c, { client }, { _, _ -> emptyList() })
                val first = search.artist(MusicTarget(MusicScope.NAS), artist, stableId = artistId)
                Assert.assertEquals(artistId, first.stableId)
                Assert.assertEquals(listOf(collabTitle), first.exact.map { it.name })
                Assert.assertEquals(listOf(nearTitle), first.possible.map { it.name })
                Assert.assertEquals(listOf(albumUnrelated, albumMixed), requestedAlbums.toList())
                val more = checkNotNull(first.more)
                val second = more()
                Assert.assertEquals(artistId, second.stableId)
                Assert.assertEquals(listOf(laterTitle), second.exact.map { it.name })
                Assert.assertTrue(second.exact.none { it.name == unrelatedTitle || it.name == unrelatedTitle2 })
                Assert.assertTrue(second.possible.isEmpty())
                Assert.assertNull(second.more)
                Assert.assertEquals(listOf(albumUnrelated, albumMixed, albumLater), requestedAlbums.toList())
            }

            requestedAlbums.clear()
            duplicateArtistNames = false
            val current = Track((token + "e".repeat(24)).take(24), "打开用远端曲$token", artist, "合成专辑",
                "netease", 180, "song", "", "", 0, "", "")
            val pairing = Pairing("https://fixture.invalid", "", "")
            ui.setContent {
                ChajianTheme {
                    TrackSheet(current, {}, artistPlay = { _, _ -> }, pairing = pairing) {}
                }
            }
            ui.waitUntil(8_000) { ui.onAllNodesWithText(artist).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(artist).performClick()
            waitFor("歌手曲目")
            ui.waitUntil(20_000) {
                ui.onAllNodesWithTag("artist-tracks-loading").fetchSemanticsNodes().isEmpty()
            }
            Assert.assertTrue("artist page must stay free of implementation jargon",
                ui.onAllNodesWithText("来源桶", substring = true).fetchSemanticsNodes().isEmpty())
            Assert.assertTrue("exact list header should report one matched song",
                ui.onAllNodesWithText("1 首").fetchSemanticsNodes().isNotEmpty())
            ui.onNodeWithTag("artist-tracks-list").performScrollToNode(hasText(collabTitle))
            ui.onNodeWithText(collabTitle).assertIsDisplayed()
            ui.onNodeWithTag("artist-tracks-list").performScrollToNode(hasText(nearTitle))
            ui.onNodeWithText(nearTitle).assertIsDisplayed()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("可能匹配").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("artist-tracks-list").performScrollToNode(hasText("加载更多"))
            ui.onNodeWithText("加载更多").performClick()
            ui.waitUntil(12_000) {
                requestedAlbums.contains(albumLater) &&
                    ui.onAllNodesWithText("2 首").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("artist-tracks-list").performScrollToNode(hasText(laterTitle))
            ui.onNodeWithText(laterTitle).assertIsDisplayed()
            Assert.assertTrue("unrelated album track must stay out of UI",
                ui.onAllNodesWithText(unrelatedTitle).fetchSemanticsNodes().isEmpty())
            Assert.assertTrue("unrelated compilation track must stay out of UI",
                ui.onAllNodesWithText(unrelatedTitle2).fetchSemanticsNodes().isEmpty())
        } finally {
            PlaybackTransport.fixture = previousFixture
            restoreHome(previousHome)
        }
    }

    @Test fun onlineArtistLookupSeparatesExactCreditFromPossibleAndTitleMatches() = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val target = "同名乐手" + java.util.UUID.randomUUID().toString().replace("-", "").take(6)
        fun song(suffix: String, name: String, artist: String) = Track(
            ("1".repeat(20) + suffix).take(24), name, artist, "专辑", "netease", 180,
            "song", "", "", 0, "", "",
        )
        val exact = song("01", "精确署名曲", target)
        val possible = song("02", "相近署名曲", target + "乐队")
        val titleOnly = song("03", target, "别人")
        val seen = java.util.concurrent.atomic.AtomicReference<SongQuery?>(null)
        val search = SongSearch(c, { null }) { q, _ ->
            seen.set(q)
            listOf(titleOnly, possible, exact)
        }
        val page = search.artist(MusicTarget(MusicScope.ONLINE, "netease"), target)
        Assert.assertEquals(listOf(exact.key), page.exact.map { it.key })
        Assert.assertEquals(listOf(possible.key), page.possible.map { it.key })
        Assert.assertEquals(target, seen.get()?.term)
        Assert.assertEquals("netease", seen.get()?.provider)
        Assert.assertEquals("song", seen.get()?.kind?.api)
        Assert.assertFalse(page.exact.any { it.key == titleOnly.key })
        Assert.assertFalse(page.possible.any { it.key == titleOnly.key })
    }

    @Test fun listeningReportOffersMonthAndYearWithLocalHistoryLimits() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val closed = mutableStateOf(false)
        ui.setContent { ChajianTheme { ListeningReportSheet { closed.value = true } } }
        waitFor("听歌报告")
        waitFor("本月有效播放")
        waitFor("统计范围与边界")
        ui.onNodeWithText("关闭「记录听歌」期间不新增记录", substring = true).assertExists()
        ui.onNodeWithText("年报").performClick()
        waitFor("本年有效播放")
        ui.onNodeWithText("备份与恢复也不保留", substring = true).assertExists()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.waitUntil(5_000) { closed.value }
    }

    @Test fun listeningReportShowsFailureAndRetriesWithoutHanging() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val closed = mutableStateOf(false)
        val today = java.time.LocalDate.now()
        val from = today.withDayOfMonth(1)
        val to = from.plusMonths(1).minusDays(1)
        val report = aggregateListening(
            ListeningReportSpan.MONTH, from, to,
            listOf(ListeningLedgerRow("synthetic-failure-retry", today, 65_000L, null)),
        )
        ui.setContent {
            ChajianTheme {
                ListeningReportSheet(load = { _, _ ->
                    if (attempts.getAndIncrement() == 0) error("synthetic database failure")
                    report
                }) { closed.value = true }
            }
        }
        waitFor("听歌报告")
        waitFor("暂时无法读取本机听歌记录，请稍后重试")
        ui.onNodeWithText("重试").assertIsDisplayed().assertHasClickAction().performClick()
        waitFor("本月有效播放")
        waitFor("1 分 5 秒")
        Assert.assertEquals(2, attempts.get())
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.waitUntil(5_000) { closed.value }
    }

    @Test fun savedFinderRefreshesAfterNestedBookmarkEditReturns() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        val song = Track((token + "f".repeat(24)).take(24), "潮声收藏曲$token", "潮声乐手$token",
            "潮声专辑$token", "本机", 180, "song", "", "", 0, "", "content://fixture.invalid/" + token)
        try {
            runBlocking {
                ListeningLibrary.register(c, listOf(song))
                ListeningLibrary.bookmark(c, song, LibraryFacet.ALBUM, true)
            }
            ui.setContent {
                ChajianTheme {
                    SavedFinder(close = {}, play = { _, _ -> }, openFavorites = {})
                }
            }
            ui.waitUntil(8_000) { ui.onAllNodesWithTag("saved-filter").fetchSemanticsNodes().isNotEmpty() }
            val album = song.album
            val albumRow = hasText(album) and hasAnyAncestor(hasTestTag("saved-results"))
            ui.onNodeWithTag("saved-filter").performTextInput(album)
            ui.waitUntil(8_000) { ui.onAllNodes(albumRow).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(albumRow).performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("取消收藏专辑").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("取消收藏专辑").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("取消收藏专辑").fetchSemanticsNodes().isEmpty() }
            ui.onAllNodes(hasContentDescription("关闭面板") or hasContentDescription("返回上一级"))
                .onLast().performClick()
            ui.waitUntil(8_000) { ui.onAllNodes(albumRow).fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText("没有匹配的收藏，试试其他名称").assertExists()
        } finally {
            runBlocking { ListeningLibrary.bookmark(c, song, LibraryFacet.ALBUM, false) }
            cleanupLocalSongs(listOf(song.key))
        }
    }
}
