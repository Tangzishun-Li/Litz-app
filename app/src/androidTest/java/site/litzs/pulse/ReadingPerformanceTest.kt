package site.litzs.pulse

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.*
import android.view.KeyEvent
import android.webkit.WebView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import android.content.res.Configuration
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.feature.reader.core.gesture.ReaderTapAction
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class ReadingPerformanceTest {
    @get:Rule(order=1) val failureFrame=FailureFrame()
    // Queue composition work on the test clock. Reader searches and group
    // previews both resume from background dispatchers during UI assertions.
    @get:Rule val ui=createComposeRule()
    private val ctx=InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun hosted() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1" &&
            Build.HARDWARE in listOf("goldfish","ranchu"))
    }
    private val volume=Volume(digest("bench-book"),"山野札记","星河","TXT",1L,
        List(3){ Leaf("章节 "+it,"part-"+it) })
    private val volumePageKey = "音量键翻页"
    private val hardwarePageKey = "方向键与翻页器"
    private val pageKeySwitches = isToggleable() and (hasText(volumePageKey) or hasText(hardwarePageKey))
    private val settingsHome = hasTestTag("litz-settings-list")
    private val inSettingsHome = hasAnyAncestor(settingsHome)
    private val pageKeyPanelTitle = hasText("按键翻页") and !inSettingsHome

    // Only the hosted, seeded emulator reaches these synthetic scenes.
    private fun capture(name:String, verify:((Bitmap)->Unit)? = null) {
        ui.waitForIdle()
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.waitForIdle(250,5000)
        readScreen(name, verify)
    }

    private fun saveFrame(name: String, frame: Bitmap) {
        val directory = File(ctx.getExternalFilesDir(null), "reader-gallery").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { output ->
            check(frame.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    private fun readScreen(name: String? = null, inspect: ((Bitmap) -> Unit)?) {
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            if (name != null) saveFrame(name, bitmap)
            if (inspect == null) return
            if (bitmap.config == Bitmap.Config.HARDWARE) {
                val pixels = checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
                try { inspect(pixels) } finally { pixels.recycle() }
            } else inspect(bitmap)
        } finally {bitmap.recycle()}
    }

    @Test fun homeBookContinuesOnlyTheDisplayedPublicBookAndKeepsShelfAccess() {
        val prefs = ReaderStore.prefs(ctx)
        val prior = prefs.getString("current", null)
        val id = digest("home-continue-test")
        val quiet = id + "quiet"
        var selected: Destination? = null
        var summary by mutableStateOf(Glimpse("山野札记", a = 32))
        try {
            prefs.edit().putString("current", id).apply()
            ui.setContent {
                ChajianTheme {
                    Box(Modifier.width(280.dp)) {
                        ListenAndRead(setOf(Part.READER), summary) { selected = it }
                    }
                }
            }
            val card = ui.onNodeWithTag("home-book")
            card.assertIsDisplayed().assertTextContains("继续看").assertTextContains("山野札记").performClick()
            ui.runOnIdle { assertEquals(Destination.READING, selected) }
            ui.onNodeWithTag("home-book-action").assertIsDisplayed().performClick()
            ui.runOnIdle {
                assertEquals(Destination.BOOKS, selected)
                selected = null
                prefs.edit().putBoolean(quiet, true).apply()
            }
            // The card was composed before privacy changed. The click must still recheck it.
            card.performClick()
            ui.runOnIdle {
                assertEquals(Destination.BOOKS, selected)
                selected = null
                prefs.edit().remove(quiet).putString("current", digest("different-book")).apply()
            }
            card.performClick()
            ui.runOnIdle {
                assertEquals(Destination.BOOKS, selected)
                selected = null
                prefs.edit().remove("current").apply()
                summary = Glimpse()
            }
            ui.onNodeWithTag("home-book-action").assertDoesNotExist()
            ui.onNodeWithText("山野札记").assertDoesNotExist()
            card.assertTextContains("阅读").performClick()
            ui.runOnIdle { assertEquals(Destination.BOOKS, selected) }
        } finally {
            prefs.edit().remove(quiet).putString("current", prior).apply()
        }
    }

    @Test fun chooseOneOfHundredsOfGroupsAndRetryOnlyTheFailedBook() {
        val folders=List(350){FOLDER+"书单 "+(it+1)}
        val tabs=listOf("全部","在读","收藏")+folders
        val rows=listOf("雪线以北","花窗下的雨","手写的时间","一盏茶","山路弯弯","岛屿图志").mapIndexed {i,name->
            volume.copy(id=digest("shelf-sample-"+i),title=name,kind=if(i<2)"连载" else "TXT",
                groups=listOf("书单 350"),author=listOf("竹影","月白","泉石")[i%3],
                failed=i==0,newChapters=if(i==1)2 else 0,percent=if(i==0)45 else 0,plate=i)
        }
        var current by mutableStateOf("全部")
        var opened:Volume?=null
        var retried:Volume?=null
        val actions=mutableListOf<ShelfPanel>()
        val mode=ShelfOptions(portrait=3)
        ui.setContent {
            ChajianTheme {
                Column(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
                    ShelfHeader(rows,rows,current,tabs,mode,FolderStyle(),false,false,emptyList(),false,"",false,
                        select={},manage={},sortMode={},categoryChange={current=it},show={actions.add(it)},
                        keyword={},search={},update={},unlock={},recent=rows.first(),read={opened=it})
                    ShelfGrid(rows,rows,emptyList(),current,mode,false,false,false,false,emptyList(),false,
                        {},{},{opened=it},{},{},{},{},retry={retried=it})
                }
            }
        }
        val retry=ui.onNodeWithText("重试查更").assertIsDisplayed()
        capture("shelf")
        retry.performTouchInput {click(center)}
        ui.runOnIdle {assertEquals(rows.first(),retried);assertNull(opened)}
        listOf("导入","找书","书源","订阅","足迹").forEach {label->
            ui.onNodeWithText(label).assertIsDisplayed().performTouchInput {click(center)}
        }
        ui.runOnIdle {
            assertEquals(listOf(ShelfPanel.ADD,ShelfPanel.REMOTE,ShelfPanel.SOURCES,ShelfPanel.RULES,ShelfPanel.HISTORY),actions)
        }
        ui.onNodeWithContentDescription("切换书组").performClick()
        ui.onNodeWithText("自建 350").performClick()
        ui.onNode(hasText("在读") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        capture("groups")
        ui.onNodeWithTag("shelf-group-query").performTextInput("350")
        ui.onNode(hasText("书单 350") and hasAnyAncestor(isDialog())).assertIsDisplayed().performClick()
        ui.runOnIdle {assertEquals(folders.last(),current)}
        ui.onNodeWithText("书单 350").assertIsDisplayed()
    }

    @Test fun toolsKeepCatalogActionsHelpAndStatisticsReachable() {
        val v=volume.copy(kind="连载",sourceName="合成书站")
        ui.setContent {
            ChajianTheme {
                val scope=rememberCoroutineScope()
                val session=remember {ReadingSession(ctx,v,scope).apply {page=ReaderSheet.TOOLS}}
                Box(Modifier.fillMaxSize().background(Paper)){ReadingPanels(session)}
            }
        }
        listOf("当前书源","换源","更新目录","目录日志","自动翻页").forEach {label->
            ui.onNodeWithText(label).assertIsDisplayed().assertHasClickAction()
        }
        capture("tools")
        ui.onNodeWithText("阅读帮助").performScrollTo().performClick()
        ui.onNodeWithText("翻页与返回").assertIsDisplayed()
        ui.onNodeWithText("知道了").performClick()
        ui.onNodeWithText("快速替换").performScrollTo().performClick()
        ui.onNodeWithText("应用替换").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("阅读统计").performScrollTo().performClick()
        ui.onNodeWithText("阅读记录").assertIsDisplayed()
    }

    @Test fun previewOnTheRealPageThenResetCancelAndSaveOnlyThisBook() {
        val file=File(ctx.cacheDir,"溪畔手记.txt")
        file.writeText("第一章　归途\n"+List(70){"山道转弯，远处传来一声钟响。溪水从石缝间流过，竹影落在桥上。"}.joinToString("\n"))
        val v=runBlocking {
            ReaderStore.importBook(ctx,Uri.fromFile(file))
            ReaderStore.books(ctx).first {it.title=="溪畔手记"}
        }
        val shared=ReadingStyle.load(ctx)
        lateinit var r:ReadingSession
        lateinit var dispatcher: OnBackPressedDispatcher
        try {
            ReadingStyle().save(ctx,v.id)
            ui.setContent {
                ChajianTheme {
                    val scope=rememberCoroutineScope()
                    r=remember {ReadingSession(ctx,v,scope)}
                    val owner = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
                    SideEffect { dispatcher = owner.onBackPressedDispatcher }
                    ReaderSurface(r){}
                    ReadingPanels(r)
                }
            }
            ui.waitUntil(12000){!r.busy && r.position.cfi.isNotEmpty()}
            val first=ui.runOnIdle {r.position}
            ui.runOnIdle {r.turn(true)}
            ui.waitUntil(6000){r.position!=first}
            val point=ui.runOnIdle {r.position}
            ui.runOnIdle { r.visible = true }
            val exit = ui.onNodeWithContentDescription("退出阅读")
            val button = exit.getUnclippedBoundsInRoot()
            val footer = ui.onNodeWithText("音量键翻页")
            val bottom = footer.getUnclippedBoundsInRoot()
            capture("back-controls-start")
            fun event(f: Float) = BackEventCompat(f * 300f, 350f, f, BackEventCompat.EDGE_LEFT,
                SystemClock.uptimeMillis())
            ui.runOnIdle {
                dispatcher.dispatchOnBackStarted(event(0f))
                dispatcher.dispatchOnBackProgressed(event(.62f))
            }
            assertTrue(exit.getUnclippedBoundsInRoot().left > button.left)
            val raised = exit.getUnclippedBoundsInRoot().top
            val lowered = footer.getUnclippedBoundsInRoot().top
            assertTrue(raised < button.top && lowered > bottom.top)
            capture("back-controls-during")
            ui.runOnIdle { dispatcher.dispatchOnBackProgressed(event(.25f)) }
            val returningTop = exit.getUnclippedBoundsInRoot().top
            val returningBottom = footer.getUnclippedBoundsInRoot().top
            assertTrue(returningTop > raised && returningTop < button.top)
            assertTrue(returningBottom < lowered && returningBottom > bottom.top)
            ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            ui.waitForIdle()
            assertEquals(button.left.value, exit.getUnclippedBoundsInRoot().left.value, 1f)
            assertEquals(button.top.value, exit.getUnclippedBoundsInRoot().top.value, 1f)
            assertEquals(bottom.top.value, footer.getUnclippedBoundsInRoot().top.value, 1f)
            ui.runOnIdle {
                assertTrue(r.visible)
                assertEquals(point.cfi, r.position.cfi)
                dispatcher.dispatchOnBackStarted(event(0f))
                dispatcher.dispatchOnBackProgressed(event(.66f))
                dispatcher.onBackPressed()
                assertFalse(r.visible)
                assertEquals(point.cfi, r.position.cfi)
            }
            ui.runOnIdle {r.page=ReaderSheet.SETTINGS}
            ui.onNodeWithText("开始试调").performClick()
            ui.onNodeWithText("页面").performClick()
            capture("page-settings")
            ui.onNodeWithText("对称边距").performScrollTo().performClick()
            ui.onNodeWithContentDescription("增大右边距").performScrollTo().performClick()
            ui.onNodeWithText("细分隔线").performScrollTo().performClick()
            ui.onNodeWithText("时间").performScrollTo().performClick()
            ui.onNodeWithText("整页预览").performClick()
            ui.onNodeWithContentDescription("返回试调").assertIsDisplayed()
            ui.runOnIdle {
                assertEquals(25,r.style.rightInset)
                assertTrue(r.style.rules)
                assertFalse(r.style.showTime)
                assertEquals(point,r.layoutPoint)
                r.persist(false)
            }
            assertEquals(point.cfi,ReaderStore.progress(ctx,v).location)
            assertEquals(ReadingStyle(),ReadingStyle.load(ctx,v.id))
            ui.waitUntil(5000){ui.onAllNodesWithText("轻点返回试调").fetchSemanticsNodes().isEmpty()}
            capture("page-preview")
            ui.onNodeWithContentDescription("返回试调").performTouchInput {click(center)}
            ui.waitUntil(6000){ui.onAllNodesWithText("页面").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithText("页面").assertIsSelected()
            ui.onNodeWithText("细分隔线").assertIsDisplayed().assertIsOn()
            ui.onNodeWithText("试调默认页面").performScrollTo().performClick()
            ui.runOnIdle {assertEquals(ReadingStyle(),r.style)}
            ui.onNodeWithContentDescription("增大左右").performScrollTo().performClick()
            ui.onNodeWithText("放弃").performClick()
            ui.runOnIdle {assertEquals(ReadingStyle(),r.style);assertFalse(r.previewing)}
            ui.onNodeWithText("开始试调").performClick()
            ui.onNodeWithText("间距").performClick()
            ui.onNodeWithContentDescription("减小字距").performScrollTo().performClick()
            ui.onNodeWithContentDescription("减小字距").performClick()
            ui.onNodeWithText("-4%").assertIsDisplayed()
            ui.onNodeWithText("仅应用本书").performScrollTo().performClick()
            assertEquals(-1,ReadingStyle.load(ctx,v.id).spacing)
            assertEquals(shared,ReadingStyle.load(ctx))
        } finally {
            ReadingStyle.remove(ctx,v.id)
            runBlocking {ReaderStore.remove(ctx,v)}
            file.delete()
        }
    }

    @Test fun pagePressFinishesWithItsDeviceEvenIfTheMenuOpens() {
        val dispatcher = ReadingKeyDispatcher()
        val time = SystemClock.uptimeMillis()
        fun down(device: Int, at: Long = time) =
            KeyEvent(at, at, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0, 0, device, 0)
        val phone = down(1)
        val remote = down(2)
        var turns = 0
        assertFalse(dispatcher.dispatch(phone))
        dispatcher.onPress = { turns++; true }
        assertFalse(dispatcher.dispatch(KeyEvent.changeAction(phone, KeyEvent.ACTION_UP)))
        assertFalse(dispatcher.dispatch(KeyEvent.changeTimeRepeat(phone, time + 1, 1)))
        assertFalse(dispatcher.dispatch(KeyEvent.changeFlags(phone, KeyEvent.FLAG_CANCELED)))
        assertTrue(dispatcher.dispatch(phone))
        assertTrue(dispatcher.dispatch(remote))
        dispatcher.onPress = null
        assertTrue(dispatcher.dispatch(KeyEvent.changeTimeRepeat(phone, time + 500, 2)))
        assertFalse(dispatcher.dispatch(KeyEvent.changeAction(down(1, time - 1), KeyEvent.ACTION_UP)))
        assertTrue(dispatcher.dispatch(KeyEvent.changeAction(phone, KeyEvent.ACTION_UP)))
        assertTrue(dispatcher.dispatch(KeyEvent.changeAction(remote, KeyEvent.ACTION_UP)))
        assertFalse(dispatcher.dispatch(down(1, time + 600)))
        assertEquals(2, turns)
    }

    @Test fun physicalPageKeysRespectFocusDirectionLongPressAndBoundaries() {
        val v=volume.copy(id=digest("reader-key-fixture"),kind="PDF")
        lateinit var session:ReadingSession
        lateinit var window:android.view.Window
        try {
            ReadingStyle().save(ctx,v.id)
            ui.setContent {
                window=fixtureWindow(androidx.compose.ui.platform.LocalView.current.context)
                val scope=rememberCoroutineScope()
                session=remember {ReadingSession(ctx,v,scope)}
                Column(Modifier.fillMaxSize().readingKeys(session).safeDrawingPadding()) {
                    androidx.compose.material3.OutlinedTextField("编辑",{},singleLine=true)
                }
            }
            fun press(code:Int,repeat:Int=0,modifiers:Int=0)=ui.runOnIdle {
                val time=SystemClock.uptimeMillis()
                val down=KeyEvent(time,time,KeyEvent.ACTION_DOWN,code,repeat,modifiers)
                val used=window.superDispatchKeyEvent(down)
                window.superDispatchKeyEvent(KeyEvent.changeAction(down,KeyEvent.ACTION_UP))
                used
            }
            fun expect(section:Int?) {
                ui.runOnIdle {
                    assertEquals(section,session.jumping?.section)
                    session.jumping=null
                }
            }
            assertTrue(press(KeyEvent.KEYCODE_PAGE_DOWN))
            expect(1)
            assertTrue(press(KeyEvent.KEYCODE_PAGE_DOWN,3))
            expect(null)
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            expect(null)
            ui.runOnIdle {assertEquals("已经在首页",session.notice)}
            press(KeyEvent.KEYCODE_VOLUME_DOWN)
            expect(null)
            ui.runOnIdle {
                session.set(session.style.copy(volume=true,reverse=true))
                session.position=Pointer(1)
            }
            press(KeyEvent.KEYCODE_VOLUME_DOWN)
            expect(2)
            press(KeyEvent.KEYCODE_VOLUME_UP)
            expect(0)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            expect(0)
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            expect(2)
            press(KeyEvent.KEYCODE_SPACE,modifiers=KeyEvent.META_SHIFT_ON)
            expect(0)
            press(KeyEvent.KEYCODE_PAGE_DOWN,modifiers=KeyEvent.META_CTRL_ON)
            expect(null)
            ui.runOnIdle {session.position=Pointer(2)}
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            expect(null)
            ui.runOnIdle {
                assertEquals("已经到末页",session.notice)
                session.page=ReaderSheet.TOOLS
            }
            press(KeyEvent.KEYCODE_VOLUME_UP)
            expect(null)
            ui.runOnIdle {session.page=null;session.visible=true}
            press(KeyEvent.KEYCODE_PAGE_UP)
            expect(null)
            ui.runOnIdle {session.visible=false}
            ui.onNode(hasSetTextAction()).performClick().assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_PAGE_UP)
            press(KeyEvent.KEYCODE_VOLUME_UP)
            expect(null)
        } finally {ReadingStyle.remove(ctx,v.id)}
        // This method is also scheduled on the Android 17 emulator. The real Activity,
        // shelf, native text and focused scrolling WebView must all agree with the fixture.
        novelPageKeysFromSettingsToReadingRoom()
        compactPageKeySettings()
    }

    private fun withSettingsActivity(failureFrameName: String, block: (MainActivity) -> Unit) {
        val intent = Intent(ctx, MainActivity::class.java).setAction(Destination.SETTINGS.action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            try {
                ui.waitUntil(15_000) {
                    ui.onAllNodes(settingsHome).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
                }
                lateinit var host: MainActivity
                scenario.onActivity { host = it }
                block(host)
            } catch (failure: Throwable) {
                // Capture the real window before the nested ActivityScenario closes.
                runCatching { capture(failureFrameName) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun settingOnHome(label: String): SemanticsNodeInteraction {
        ui.onNode(settingsHome).performScrollToNode(hasText(label))
        return ui.onNode(inSettingsHome and hasText(label)).assertIsDisplayed()
    }

    private fun assertSettingsHomeOmits(matcher: SemanticsMatcher) {
        val list = ui.onNode(settingsHome).assertIsDisplayed()
        list.performScrollToIndex(0)
        // A LazyColumn only composes nearby items. Check overlapping viewports all the way down.
        repeat(24) {
            ui.onNode(inSettingsHome and matcher).assertDoesNotExist()
            val node = list.fetchSemanticsNode()
            val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
            if (ui.runOnIdle { range.value() >= range.maxValue() }) return
            val step = node.boundsInRoot.height * .7f
            list.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> assertTrue(scroll(0f, step)) }
        }
        fail("未能滚动到设置首页底部")
    }

    private fun openPageKeySettings(entry: SemanticsNodeInteraction = settingOnHome("阅读器设置")) {
        entry.assertIsEnabled().assertHasClickAction().performTouchInput { click(center) }
        ui.onNode(pageKeyPanelTitle).assertIsDisplayed()
    }

    private fun backFromPageKeySettings() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitPageKeySettingsClosed()
    }

    private fun awaitPageKeySettingsClosed() {
        ui.waitUntil(8_000) {
            ui.onAllNodes(pageKeyPanelTitle or pageKeySwitches)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() &&
                ui.onAllNodes(settingsHome).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        ui.onNode(settingsHome).assertIsDisplayed()
    }

    private fun exercisePageKeySettings() {
        assertSettingsHomeOmits(pageKeySwitches or hasText("小说按键翻页"))
        settingOnHome("RSS 阅读")
        settingOnHome("数据与版本")
        settingOnHome("阅读")
        val entry = settingOnHome("阅读器设置").assertHasClickAction()
        capture("page-keys-entry")
        openPageKeySettings(entry)
        val volumeSwitch = ui.onNodeWithText(volumePageKey)
        val hardwareSwitch = ui.onNodeWithText(hardwarePageKey)
        volumeSwitch.assertIsDisplayed().assertIsOff().performClick().assertIsOn()
        hardwareSwitch.assertIsDisplayed().assertIsOn().performClick().assertIsOff()
        volumeSwitch.assertIsOn()
        capture("page-keys-settings")

        backFromPageKeySettings()
        val saved = ReadingStyle.load(ctx)
        assertTrue(saved.volume)
        assertFalse(saved.pageKeys)
        openPageKeySettings()
        volumeSwitch.assertIsDisplayed().assertIsOn()
        hardwareSwitch.assertIsDisplayed().assertIsOff()

        val parts = ctx.getSharedPreferences("sections_v3", 0)
        val hadReaderFlag = parts.contains(Part.READER.name)
        try {
            runBlocking { Part.READER.change(ctx, false) }
            awaitPageKeySettingsClosed()
            assertSettingsHomeOmits(pageKeySwitches or hasText("阅读") or hasText("阅读器设置"))
            settingOnHome("RSS 阅读")
            settingOnHome("数据与版本")
        } finally {
            runBlocking { Part.READER.change(ctx, true) }
            if (!hadReaderFlag) parts.edit().remove(Part.READER.name).apply()
        }
        awaitPageKeySettingsClosed()
        openPageKeySettings()
        volumeSwitch.assertIsDisplayed().assertIsOn()
        hardwareSwitch.assertIsDisplayed().assertIsOff()
        backFromPageKeySettings()
    }

    private fun compactPageKeySettings() {
        val driver = InstrumentationRegistry.getInstrumentation()
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            driver.uiAutomation.executeShellCommand(command),
        ).bufferedReader().use { it.readText().trim() }

        // Apply the fixture to the whole hosted display so dialog windows receive the same configuration.
        val original = Configuration(ctx.resources.configuration)
        val sizeOverride = shell("wm size").lineSequence()
            .firstOrNull { it.startsWith("Override size: ") }?.substringAfter(": ")
        val fontOverride = shell("settings get system font_scale").toFloatOrNull()
        val density = ctx.resources.displayMetrics.density
        val widthDp = 312
        val heightDp = 512
        val fontScale = 1.5f
        fun awaitDisplay(widthDp: Int, scale: Float) {
            ui.waitUntil(10_000) {
                val config = ctx.resources.configuration
                config.screenWidthDp == widthDp && config.fontScale == scale
            }
        }
        fun assertReadable(label: String, within: SemanticsMatcher) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNode(hasText(label) and within, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(label, fontScale, layout.layoutInput.density.fontScale, .01f)
            val details = "$label size=${layout.size} lines=${layout.lineCount} " +
                "widthOverflow=${layout.didOverflowWidth} heightOverflow=${layout.didOverflowHeight}"
            assertFalse(details, layout.hasVisualOverflow)
            assertEquals(label, label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        }
        try {
            shell("wm size ${(widthDp * density).toInt()}x${(heightDp * density).toInt()}")
            shell("settings put system font_scale $fontScale")
            awaitDisplay(widthDp, fontScale)
            withSettingsActivity("page-keys-settings-large-type-failure") { host ->
                assertEquals(widthDp, host.resources.configuration.screenWidthDp)
                val entry = settingOnHome("阅读器设置")
                assertReadable("阅读器设置", inSettingsHome)
                ui.onNode(hasText("音量键、方向键和翻页器") and inSettingsHome).assertDoesNotExist()
                entry.assertHasClickAction()
                openPageKeySettings(entry)
                assertReadable("按键翻页", !inSettingsHome)
                for (label in listOf(volumePageKey, hardwarePageKey)) {
                    val switch = ui.onNode(pageKeySwitches and hasText(label))
                    val node = switch.fetchSemanticsNode()
                    if (node.boundsInRoot.height + 1f < node.size.height) switch.performScrollTo()
                    val shown = switch.assertIsDisplayed().assertIsEnabled().assertHasClickAction().fetchSemanticsNode()
                    assertTrue("$label 开关显示不完整", shown.boundsInRoot.height + 1f >= shown.size.height &&
                        shown.boundsInRoot.width + 1f >= shown.size.width)
                    assertReadable(label, !inSettingsHome)
                }
                capture("page-keys-settings-large-type")
                backFromPageKeySettings()
            }
        } finally {
            shell(sizeOverride?.let { "wm size $it" } ?: "wm size reset")
            shell(fontOverride?.let { "settings put system font_scale $it" } ?: "settings delete system font_scale")
            awaitDisplay(original.screenWidthDp, original.fontScale)
        }
    }

    private fun novelPageKeysFromSettingsToReadingRoom() {
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val prefs = ctx.getSharedPreferences("reader_settings", 0)
        val previous = prefs.getString("edition-main", null)
        val file = File(ctx.cacheDir, "听潮小记.txt")
        file.writeText("第一章　海岸\n" + List(120) { index ->
            "海风拂过第${index + 1}排松树。林间的小径通向白色的灯塔，远处传来几声汽笛。"
        }.joinToString("\n"))
        val book = runBlocking {
            ReaderStore.importBook(ctx, Uri.fromFile(file))
            ReaderStore.books(ctx).single { it.title == "听潮小记" }
        }
        try {
            val old = ReadingStyle(animate = false, original = true).json().apply {
                remove("pageKeys")
                put("anotherOption", 7)
            }
            prefs.edit().putString("edition-main", old.toString()).apply()
            ReaderStore.rememberAt(ctx, book, opened = true)
            withSettingsActivity("page-keys-failure") { host -> exerciseNovelKeys(host, book) }
        } finally {
            prefs.edit().putString("edition-main", previous).apply()
            runBlocking { ReaderStore.remove(ctx, book) }
            file.delete()
        }
    }

    private fun exerciseNovelKeys(host: MainActivity, book: Volume) {
        fun await(matcher: SemanticsMatcher) {
            ui.waitUntil(15_000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(matcher).assertIsDisplayed()
        }
        fun page(n: Int) = await(hasText("本节  $n / ", substring = true))
        fun menu() {
            ui.onNodeWithContentDescription("海风拂过", substring = true).performTouchInput { click(center) }
            await(hasContentDescription("退出阅读"))
            ui.runOnIdle { assertNull(host.pageKeys.onPress) }
        }
        fun closeSheet() {
            ui.onNode(hasAnyAncestor(isDialog()) and
                (hasContentDescription("关闭面板") or hasContentDescription("返回上一级"))).performClick()
            ui.onNodeWithText("收起").performClick()
            ui.waitUntil(20_000) {
                ui.runOnUiThread {
                    val insets = ViewCompat.getRootWindowInsets(host.window.decorView)
                    host.hasWindowFocus() && host.pageKeys.onPress != null &&
                        insets?.isVisible(WindowInsetsCompat.Type.ime()) != true
                }
            }
        }
        fun press(code: Int, hold: Boolean = false) = ui.runOnIdle {
            val time = SystemClock.uptimeMillis()
            val down = KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0)
            val window = checkNotNull(host.window.callback)
            assertTrue("未接收按键 $code", window.dispatchKeyEvent(down))
            if (hold) assertTrue(window.dispatchKeyEvent(KeyEvent.changeTimeRepeat(down, time + 500, 2)))
            assertTrue(window.dispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP)))
        }
        val volume = volumePageKey
        val hardware = hardwarePageKey
        val shelf = hasTestTag("shelf-volume-" + book.id)
        exercisePageKeySettings()
        ui.onNodeWithTag("dock-SETTINGS").assertIsSelected()
        ui.onNodeWithTag("dock-HOME").performClick()
        await(hasTestTag("dock-HOME") and isSelected())
        ui.onNodeWithTag("dock-BOOKS").performClick()
        await(shelf)
        val originalCallback = ui.runOnIdle { host.window.callback }
        ui.onNode(shelf).performClick()
        page(1)
        ui.runOnIdle {
            assertFalse(host.pageKeys.dispatch(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)))
        }
        press(KeyEvent.KEYCODE_VOLUME_DOWN, hold = true)
        page(2)
        menu()
        ui.onNodeWithText(volume).assertIsOn()
        capture("page-keys-toolbar")
        ui.onNodeWithContentDescription("书内搜索").performClick()
        val field = hasSetTextAction() and hasAnyAncestor(isDialog())
        await(field)
        ui.onNode(field).performClick().performTextInput("灯塔")
        ui.runOnIdle {
            assertNull(host.pageKeys.onPress)
            assertFalse(host.pageKeys.dispatch(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        }
        closeSheet()
        page(2)
        press(KeyEvent.KEYCODE_VOLUME_UP)
        page(1)
        menu()
        ui.onNodeWithText(volume).performClick()
        await(hasText("音量键已恢复调音量"))
        assertFalse(ReadingStyle.load(ctx).volume)
        ui.runOnIdle {
            assertFalse(host.pageKeys.dispatch(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)))
        }
        menu()
        ui.onNodeWithText(volume).assertIsOff().performClick()
        await(hasText(VOLUME_PAGE_HINT))
        val profile = JSONObject(ctx.getSharedPreferences("reader_settings", 0).getString("edition-main", null)!!)
        assertTrue(profile.getBoolean("original"))
        assertEquals(7, profile.getInt("anotherOption"))
        press(KeyEvent.KEYCODE_VOLUME_DOWN)
        page(2)
        menu()
        ui.onNodeWithContentDescription("退出阅读").performClick()
        await(shelf)
        ui.runOnIdle {
            assertNull(host.pageKeys.onPress)
            assertSame(originalCallback, host.window.callback)
        }
        assertTrue(ReaderStore.progress(ctx, book).location.isNotEmpty())
        ui.onNode(shelf).performClick()
        page(2)
        press(KeyEvent.KEYCODE_VOLUME_UP)
        page(1)
        menu()
        ui.onNodeWithText("排版").performClick()
        ui.onNodeWithText("翻页").performClick()
        ui.onNodeWithText(hardware).assertIsOff().performClick().assertIsOn()
        ui.onNode(hasText(volume) and hasAnyAncestor(isDialog())).assertIsOn()
        capture("page-keys-layout")
        closeSheet()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        page(2)
        press(KeyEvent.KEYCODE_PAGE_UP)
        page(1)
        menu()
        ui.onNodeWithText("排版").performClick()
        ui.onNodeWithText("翻页").performClick()
        ui.onNodeWithText("纵向滚动").performScrollTo().performClick()
        closeSheet()
        fun scrolled(): Int? = ui.onAllNodesWithText("本节  ", substring = true).fetchSemanticsNodes()
            .flatMap { it.config[SemanticsProperties.Text] }.mapNotNull {
                it.text.removePrefix("本节  ").removeSuffix("%").toIntOrNull()
            }.singleOrNull()
        ui.waitUntil(20_000) { scrolled() != null && host.pageKeys.onPress != null }
        val start = checkNotNull(scrolled())
        val paper = ui.runOnIdle {
            host.window.decorView.allViews.filterIsInstance<WebView>().single().also {
                assertTrue(it.requestFocus())
                assertTrue(it.isFocused)
            }
        }
        // The footer can update before the WebView has painted its new viewport.
        fun awaitPaint() {
            val drawn = CountDownLatch(1)
            ui.runOnIdle {
                paper.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        paper.postOnAnimation { drawn.countDown() }
                    }
                })
            }
            assertTrue("等待滚动正文绘制超时", drawn.await(10, TimeUnit.SECONDS))
        }
        fun sampleBody(frame: Bitmap, inspect: (band: Int, ink: Int, visible: Boolean) -> Unit) {
            // The synthetic TXT uses dark text on light paper. Exclude headers and progress.
            for (band in 1..3) {
                var ink = 0
                var background = 0
                for (y in frame.height * band / 5 until frame.height * (band + 1) / 5 step 8) {
                    for (x in frame.width / 5 until frame.width * 4 / 5 step 8) {
                        val red = android.graphics.Color.red(frame.getPixel(x, y))
                        if (red < 160) ink++
                        if (red > 220) background++
                    }
                }
                inspect(band, ink, ink > 20 && background > ink)
            }
        }
        awaitPaint()
        // Observe the first viewport without sending input or requesting a redraw.
        // Save the exact frame that passed, even when it is also the first sample.
        var initialAt = 0L
        var waitMs = 0L
        var samples = 0
        var ready = false
        val timeoutMs = 3_000L
        do {
            readScreen { frame ->
                val now = SystemClock.elapsedRealtime()
                samples++
                if (samples == 1) {
                    initialAt = now
                    saveFrame("page-keys-scroll-initial", frame)
                }
                waitMs = now - initialAt
                ready = waitMs <= timeoutMs
                sampleBody(frame) { _, _, visible -> if (!visible) ready = false }
                if (ready) saveFrame("page-keys-scroll-start", frame)
            }
            if (ready) break
            val remaining = timeoutMs - (SystemClock.elapsedRealtime() - initialAt)
            if (remaining <= 0) break
            SystemClock.sleep(minOf(100L, remaining))
        } while (SystemClock.elapsedRealtime() - initialAt < timeoutMs)
        if (!ready) waitMs = SystemClock.elapsedRealtime() - initialAt
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "page-keys-scroll waitMs=$waitMs samples=$samples ready=$ready")
        })
        assertTrue("按键前滚动正文持续空白，等待 ${waitMs}ms，采样 $samples 次", ready)
        press(KeyEvent.KEYCODE_VOLUME_DOWN)
        ui.waitUntil(10_000) { (scrolled() ?: start) > start }
        val next = checkNotNull(scrolled())
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
        ui.waitUntil(10_000) { (scrolled() ?: next) > next }
        awaitPaint()
        val viewport = ui.runOnIdle {
            val bounds = android.graphics.Rect()
            assertTrue(paper.getGlobalVisibleRect(bounds))
            bounds
        }
        capture("page-keys-scroll") { frame ->
            sampleBody(frame) { band, ink, visible ->
                assertTrue("滚动后第 $band 段正文未显示，区域 $viewport，深色采样 $ink", visible)
            }
        }
        press(KeyEvent.KEYCODE_DPAD_UP)
        ui.waitUntil(10_000) { (scrolled() ?: Int.MAX_VALUE) <= next }
    }

    @Test fun realAudioTransportStaysInTheFooterAndDisappearsWhenDisabled() {
        val directory=File(ctx.cacheDir,"install").apply {mkdirs()}
        val sample=File(directory,"reader-transport.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open("codec-fixture/Canyon.wav").use {input->
            sample.outputStream().use {input.copyTo(it)}
        }
        val uri=androidx.core.content.FileProvider.getUriForFile(ctx,ctx.packageName+".install",sample).toString()
        val tracks=listOf("溪流","黄昏").mapIndexed {i,name->
            Track((490+i).toString().padStart(24,'7'),name,"合成乐队","四季","本机",12,"song","","",
                sample.length(),"",uri)
        }
        val text=File(ctx.cacheDir,"雨后山林.txt")
        text.writeText("第一章　山中\n"+List(50){"清溪边的青苔还带着雨水，山里传来一声鸟鸣。沿着石阶向前，便能看见远处的村落。"}.joinToString("\n"))
        val v=runBlocking {
            ReaderStore.importBook(ctx,Uri.fromFile(text))
            ReaderStore.books(ctx).first {it.title=="雨后山林"}
        }
        var enabled by mutableStateOf(true)
        val old=LitzPlayer.state.value
        val window=MusicWindow(-1)
        lateinit var session:ReadingSession
        fun awaitTrack(index:Int,playing:Boolean) {
            ui.waitUntil(15000) {
                val state=LitzPlayer.state.value
                state.track?.key==tracks[index].key && state.playing==playing && !state.loading &&
                    (!playing || state.position>0)
            }
        }
        try {
            ReadingStyle().save(ctx,v.id)
            ui.setContent {
                val scope=rememberCoroutineScope()
                session=remember {ReadingSession(ctx,v,scope)}
                val parts=if(enabled)Part.entries.toSet() else Part.entries.toSet()-Part.MUSIC
                CompositionLocalProvider(LocalParts provides parts, LocalMusicWindow provides window) {
                    ChajianTheme {
                        Box(Modifier.fillMaxSize()) {
                            ReaderSurface(session){}
                            if(Part.MUSIC in parts && window.page>=0)
                                PlayerRoom(null,initialPage=window.page,close=window::close)
                        }
                    }
                }
            }
            ui.waitUntil(12000){!session.busy && session.position.cfi.isNotEmpty()}
            ui.runOnIdle {LitzPlayer.adopt(ctx,Deck(tracks))}
            val expand=ui.onNodeWithContentDescription("展开阅读音乐")
            ui.waitUntil(6000){ui.onAllNodesWithContentDescription("展开阅读音乐").fetchSemanticsNodes().isNotEmpty()}
            val minimum=48*ctx.resources.displayMetrics.density-1
            val expandBounds=expand.fetchSemanticsNode().boundsInRoot
            assertTrue("expand touch target $expandBounds", expandBounds.width>=minimum && expandBounds.height>=minimum)
            val paper=ui.onNodeWithContentDescription("清溪边",substring=true)
            val bounds=paper.fetchSemanticsNode().boundsInRoot
            val point=ui.runOnIdle {session.position}
            expand.performTouchInput {click(center)}
            val play=ui.onNodeWithContentDescription("继续播放音乐")
            assertTrue(play.fetchSemanticsNode().boundsInRoot.top>=bounds.bottom)
            assertEquals(bounds,paper.fetchSemanticsNode().boundsInRoot)
            val openBounds=ui.onNodeWithTag("reading-open-player").assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertTrue("open player touch target $openBounds", openBounds.width>=minimum && openBounds.height>=minimum)
            val playBounds=play.fetchSemanticsNode().boundsInRoot
            assertTrue("transport touch target $playBounds", playBounds.width>=minimum && playBounds.height>=minimum)
            val downBounds=ui.onNodeWithContentDescription("收起阅读音乐").fetchSemanticsNode().boundsInRoot
            assertTrue("collapse touch target $downBounds", downBounds.width>=minimum && downBounds.height>=minimum)
            play.performTouchInput {click(center)}
            awaitTrack(0,true)
            ui.onNodeWithContentDescription("暂停音乐").performClick()
            awaitTrack(0,false)
            capture("music")
            play.performClick()
            awaitTrack(0,true)
            ui.onNodeWithContentDescription("播放下一首").performClick()
            awaitTrack(1,true)
            ui.onNodeWithText("黄昏").assertIsDisplayed()
            val beforePlayer=paper.fetchSemanticsNode().boundsInRoot
            val beforePosition=ui.runOnIdle {session.position}
            ui.onNodeWithTag("reading-open-player").assertIsDisplayed().assertHasClickAction().performClick()
            ui.waitUntil(10_000){ui.onAllNodesWithTag("player-stage").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag("player-stage").assertIsDisplayed()
            assertEquals(0,window.page)
            assertTrue(LitzPlayer.state.value.playing)
            assertEquals(tracks[1].key,LitzPlayer.state.value.track?.key)
            ui.onNodeWithContentDescription("收起播放器").performClick()
            ui.waitUntil(10_000){ui.onAllNodesWithTag("player-stage").fetchSemanticsNodes().isEmpty()}
            assertEquals(-1,window.page)
            assertEquals(beforePlayer,paper.fetchSemanticsNode().boundsInRoot)
            assertEquals(beforePosition,ui.runOnIdle {session.position})
            assertTrue(LitzPlayer.state.value.playing)
            assertEquals(tracks[1].key,LitzPlayer.state.value.track?.key)
            ui.onNodeWithContentDescription("收起阅读音乐").performClick()
            expand.assertIsDisplayed()
            assertEquals(bounds,paper.fetchSemanticsNode().boundsInRoot)
            ui.runOnIdle {assertEquals(point,session.position);enabled=false}
            expand.assertDoesNotExist()
            ui.runOnIdle {session.visible=true}
            ui.onNodeWithContentDescription("播放下一首").assertDoesNotExist()
            ui.runOnIdle {enabled=true;session.set(session.style.copy(footer=false))}
            ui.onNodeWithContentDescription("播放下一首").assertIsDisplayed()
        } finally {
            ui.runOnIdle {
                LitzPlayer.stop(ctx,true)
                if(old.track!=null)LitzPlayer.adopt(ctx,old)
            }
            ReadingStyle.remove(ctx,v.id)
            runBlocking {ReaderStore.remove(ctx,v)}
            sample.delete()
            text.delete()
        }
    }

    @Test fun compactEditionPickerKeepsMatchAndActionsAtReducedHeight() {
        val source=ReadingSource(fixtureBook("https://lake.invalid/","湖畔书屋"))
        val hit=ShelfHit(volume.title,volume.author,"https://lake.invalid/book")
        val old=OriginalWork(volume,volume.title,volume.author,"first","",volume.pages.map {it.title},1,1,"","",false)
        val chapters=List(90){WebChapter("山行 "+(it+1),hit.url+"/"+it)}
        val preview=EditionPreview(old,SearchEdition(source,hit),chapters,17)
        var chosen by mutableIntStateOf(17)
        var trial=-1
        var confirmed=""
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
                    val scale=LocalDensity.current.density*390f/640f
                    CompositionLocalProvider(LocalDensity provides Density(scale,1.15f)) {
                        // Available content after the landscape sheet and keyboard take their insets.
                        Column(Modifier.size(640.dp,224.dp).background(Panel)) {
                            EditionChapterPicker(preview,chosen,enabled=true,saveAs=true,
                                choose={chosen=it},confirm={confirmed=it},read={trial=chosen})
                        }
                    }
                }
            }
        }
        ui.waitUntil(5000){ui.onAllNodesWithText("18   山行 18").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("18   山行 18").assertIsDisplayed()
        ui.onNodeWithText("试读").assertIsDisplayed().performTouchInput {click(center)}
        ui.runOnIdle {assertEquals(17,trial)}
        ui.onNode(hasSetTextAction()).performTextReplacement("无匹配章节")
        ui.waitUntil(5000){ui.onAllNodesWithText("18   山行 18").fetchSemanticsNodes().isEmpty()}
        ui.onNodeWithText("将从「山行 18」继续").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextReplacement("")
        ui.waitUntil(5000){ui.onAllNodesWithText("18   山行 18").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("18   山行 18").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextReplacement("29")
        ui.waitUntil(5000){ui.onAllNodesWithText("29   山行 29").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("29   山行 29").assertIsDisplayed().performTouchInput {click(center)}
        ui.onNodeWithText("整本换源").assertIsDisplayed().performTouchInput {click(center)}
        ui.runOnIdle {assertEquals(28,chosen);assertEquals("整本换源",confirmed)}
    }

    @Test fun keepReadingDuringEditionDiscoveryThenAlignTheNewCurrentChapter() {
        val previous=Sources.list(ctx)
        val spacing=Editions.spacing(ctx)
        val stored=ReaderStore.prefs(ctx).contains("edition-spacing-ms")
        ShelfFixture().use {fixture->
            val first=ReadingSource(fixtureBook(fixture.origin+"/","山间书屋"))
            val other=ReadingSource(fixtureBook(fixture.origin+"/second/","湖畔书屋")
                .put("searchUrl","/alternates?q={{key}}"))
            val savedRatings=SourceRatings.read(ctx)
            Sources.change(ctx,listOf(other,first))
            val v=runBlocking {
                val hit=Catalog.find(ctx,first,"远山").items.single()
                val book=Serials.add(ctx,first,hit,WebRules.chapters(ctx,first,hit.url),0)
                Serials.page(ctx,book,1)
            }
            lateinit var session:ReadingSession
            var lookup:EditionLookup?=null
            fun visible(label:String) {
                ui.waitUntil(12000){ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()}
                ui.onNodeWithText(label).assertIsDisplayed()
            }
            try {
                ReadingStyle().save(ctx,v.id)
                // The first source answers immediately. Hold the second in the real rate limiter.
                Editions.setSpacing(ctx,30000)
                ui.setContent {
                    val scope=rememberCoroutineScope()
                    session=remember {ReadingSession(ctx,v,scope)}
                    ChajianTheme {
                        ReaderSurface(session){}
                        SerialReader(session)
                        ReadingPanels(session)
                    }
                }
                ui.waitUntil(12000){!session.busy && session.position.cfi.isNotEmpty()}
                lookup=session.editions
                val firstPage=ui.onNodeWithContentDescription("初夏的风",substring=true)
                firstPage.performTouchInput {click(center)}
                ui.onNodeWithText("笔记").assertDoesNotExist()
                ui.onNodeWithText("更多").assertIsDisplayed()
                capture("reader-serial-controls")
                ui.onNodeWithText("换源").performClick()
                visible("找版本")
                val revision=Sources.revision.value
                ui.onNodeWithContentDescription("踩 当前书源 山间书屋").assertIsDisplayed().performClick()
                ui.onNodeWithContentDescription("撤回踩 当前书源 山间书屋").assertIsOn()
                assertEquals(-1,SourceRatings.read(ctx)[first.id])
                assertEquals(revision,Sources.revision.value)
                assertEquals(0,fixture.requests.count {it=="/alternates"})
                ui.onNodeWithText("找版本").performClick()
                ui.waitUntil(12000){session.editions.running && session.editions.choices.size==1}
                ui.onNodeWithText("另一作者",substring=true).assertDoesNotExist()
                ui.onNodeWithText("另一本书").assertDoesNotExist()
                visible("阿青 · 湖畔书屋")
                ui.onNodeWithContentDescription("赞 候选书源 湖畔书屋").assertIsDisplayed().performClick()
                assertEquals(1,SourceRatings.read(ctx)[other.id])
                ui.onNodeWithContentDescription("撤回赞 候选书源 湖畔书屋").assertIsOn().performClick()
                assertFalse(other.id in SourceRatings.read(ctx))
                ui.runOnIdle {assertTrue(session.editions.running);assertEquals(1,session.editions.choices.size)}
                capture("edition-search")
                ui.onNodeWithText("继续阅读").performClick()
                firstPage.performTouchInput {click(Offset(width*.82f,center.y))}
                ui.waitUntil(8000){session.position.section==1}
                ui.runOnIdle {assertTrue(session.editions.running);assertEquals(-1,session.changeAt)}
                ui.onNodeWithContentDescription("树梢藏着",substring=true).performTouchInput {click(center)}
                visible("搜索中")
                ui.onNodeWithText("换源").performClick()
                visible("停止")
                ui.onNodeWithContentDescription("撤回踩 当前书源 山间书屋").assertIsOn().performClick()
                assertFalse(first.id in SourceRatings.read(ctx))
                ui.onNodeWithText("停止").performClick()
                ui.runOnIdle {assertFalse(session.editions.running)}
                visible("阿青 · 湖畔书屋")
                ui.onNodeWithText("阿青 · 湖畔书屋").performClick()
                visible("已匹配「第四章 山风」")
                assertEquals(1,fixture.requests.count {it=="/alternates"})
                assertFalse(fixture.requests.contains("/alt"))
                capture("edition-aligned")
                ui.onNodeWithText("5   第五章 海面").assertIsDisplayed().performClick()
                ui.onNodeWithText("试读").performClick()
                visible("收起试读")
                ui.onNodeWithText("海面上的灯塔",substring=true).assertIsDisplayed()
                ui.onNodeWithContentDescription("踩 试读书源 湖畔书屋").performClick()
                ui.onNodeWithContentDescription("撤回踩 试读书源 湖畔书屋").assertIsOn()
                assertEquals(-1,SourceRatings.read(ctx)[other.id])
                assertEquals(revision,Sources.revision.value)
                capture("edition-trial")
                ui.onNodeWithText("收起试读").performClick()
                assertEquals(1,ReaderStore.load(ctx,v.id).page)
                assertFalse(fixture.requests.contains("/alt"))
                ui.onNodeWithText("4   第四章 山风").performClick()
                visible("将从「第四章 山风」继续")
                ui.onNodeWithText("整本换源").performClick()
                ui.onNodeWithText("确认").performClick()
                ui.waitUntil(12000){session.changeAt<0 && session.position.section==3 && !session.busy}
                ui.runOnIdle {
                    assertEquals(v.id,session.book.id)
                    assertTrue(session.editions.choices.isEmpty())
                }
                val changed=ReaderStore.load(ctx,v.id)
                assertEquals(3,changed.page)
                assertEquals("湖畔书屋",changed.sourceName)
                assertEquals(1,fixture.requests.count {it=="/alt"})
                assertFalse(fixture.requests.contains("/wrong"))
                assertFalse(fixture.requests.contains("/unrelated"))
                Sources.change(ctx,previous,setOf(first.id,other.id))
                assertTrue(runBlocking {ReaderStore.content(ctx,changed,3)}.contains("新版本"))
            } finally {
                ui.runOnIdle {lookup?.clear()}
                listOf(first,other).forEach {SourceRatings.set(ctx,it.id,savedRatings[it.id] ?: 0)}
                ReadingStyle.remove(ctx,v.id)
                runBlocking {ReaderStore.remove(ctx,v)}
                Sources.change(ctx,previous,setOf(first.id,other.id))
                if(stored)Editions.setSpacing(ctx,spacing)
                else ReaderStore.prefs(ctx).edit().remove("edition-spacing-ms").apply()
            }
        }
    }

    private fun fixtureWindow(ctx:android.content.Context):android.view.Window {
        var c=ctx
        while(c is android.content.ContextWrapper) {
            if(c is android.app.Activity)return c.window
            c=c.baseContext
        }
        error("Compose host has no window")
    }

    @Test fun accessSourceAndCatalogJournalWithoutLoadingAnotherChapter() {
        val original=Sources.list(ctx)
        ShelfFixture().use {fixture->
            val source=ReadingSource(fixtureBook(fixture.origin+"/","本地书站"))
            Sources.change(ctx,listOf(source))
            var opened:Volume?=null
            try {
                val v=runBlocking {
                    val hit=Catalog.find(ctx,source,"远山").items.single()
                    Serials.add(ctx,source,hit,WebRules.chapters(ctx,source,hit.url),0)
                }
                opened=v
                val count=fixture.requests.size
                ui.setContent {
                    val scope=rememberCoroutineScope()
                    val session=remember {ReadingSession(ctx,v,scope)}
                    SerialTools(session,true)
                }
                fun visible(text:String) {
                    ui.waitUntil(12000){ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()}
                    ui.waitForIdle()
                }
                ui.onNodeWithText("当前书源").performClick()
                visible("本地书站")
                ui.onNodeWithText("站点登录").assertExists()
                ui.onNodeWithText("原站阅读与购买").assertDoesNotExist()
                ui.onNodeWithContentDescription("关闭面板").performClick()
                ui.waitUntil(6000){ui.onAllNodesWithText("本地书站").fetchSemanticsNodes().isEmpty()}
                assertEquals(count,fixture.requests.size)
                fixture.extraChapter=true
                ui.onNodeWithText("更新目录").performClick()
                visible("新增 1 章")
                assertEquals(3,ReaderStore.load(ctx,v.id).pages.size)
                val after=fixture.requests.size
                ui.onNodeWithText("目录日志").performClick()
                visible("导出当前")
                ui.onNodeWithText("导出当前").assertIsEnabled()
                assertEquals(after,fixture.requests.size)
            } finally {
                opened?.let {runBlocking {ReaderStore.remove(ctx,it)}}
                Sources.change(ctx,original,setOf(source.id))
            }
        }
    }

    @Test fun largeTypeWhileSwitchingTwoDeepGroupsAndFilteringDoesNotLoseTheFirstRow(){
        val rows=List(720){i->volume.copy(id=digest("group-book-"+i),
            title="山林间的月光与海岸的札记 "+(i+1),author="甲乙丙丁",percent=10)}
        val spring=FOLDER+"春日手抄"
        val autumn=FOLDER+"秋夜"
        var group by mutableStateOf(spring)
        var loading by mutableStateOf(false)
        var searching by mutableStateOf(false)
        var query by mutableStateOf("札记")
        var width by mutableIntStateOf(320)
        var height by mutableIntStateOf(688)
        var font by mutableFloatStateOf(1.45f)
        var mode by mutableStateOf(ShelfOptions(layout=1))
        ui.setContent {
            val metrics=LocalDensity.current
            val configuration=Configuration(LocalConfiguration.current).apply {
                fontScale=font
                screenHeightDp=height
                screenWidthDp=width
                orientation=if(width>height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            }
            val px=metrics.density*minOf(1f,390f/width)
            CompositionLocalProvider(LocalConfiguration provides configuration,LocalDensity provides Density(px,font)) {
                Column(Modifier.size(width.dp,height.dp)){
                    val results=when {loading->emptyList();searching && query=="札记"->rows.take(3);else->rows}
                    ShelfHeader(rows,results,group,listOf("全部",spring,autumn),mode,FolderStyle(),
                        false,false,emptyList(),false,"",false,
                        select={},manage={},sortMode={},categoryChange={group=it},show={},keyword={},search={},
                        update={mode=it},unlock={},recent=null,read={})
                    ShelfGrid(results,rows,listOf("春日手抄","秋夜"),group,mode,false,false,false,false,emptyList(),
                        false,{},{},{},{},{},{},{},preparing=loading,searching=searching,query=query)
                }
            }
        }
        fun see(i:Int) {
            val tag="shelf-volume-"+rows[i].id
            ui.waitUntil(8000){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag(tag).assertIsDisplayed()
        }
        fun scroll(i:Int) {
            ui.onNodeWithTag("shelf-catalog").performScrollToIndex(i)
            see(i)
        }
        fun enter(category:String) {
            ui.runOnIdle {loading=true;group=category}
            ui.onNodeWithTag("shelf-catalog").assertDoesNotExist()
            ui.runOnIdle {loading=false}
        }
        ui.onNodeWithContentDescription("管理书架").assertIsDisplayed()
        ui.onNodeWithText("找书").assertIsDisplayed()
        scroll(599)
        enter(autumn)
        scroll(90)
        enter(spring)
        see(599)
        ui.runOnIdle {searching=true}
        see(0)
        ui.runOnIdle {query="山林"}
        scroll(530)
        ui.runOnIdle {loading=true;query="海岸"}
        ui.onNodeWithTag("shelf-catalog").assertDoesNotExist()
        ui.runOnIdle {loading=false}
        see(0)
        ui.runOnIdle {searching=false}
        see(599)
        ui.runOnIdle {width=720;height=340;font=1.25f}
        see(599)
        ui.onNodeWithContentDescription("切换封面墙").performClick()
        see(599)
        ui.runOnIdle {width=760;height=960;font=1.10f}
        see(599)
        ui.onNodeWithContentDescription("切换列表").performClick()
        enter(autumn)
        see(90)
    }

    @Test fun workAndResumeHaveSeparateTouchTargetsOnANarrowScreen() {
        val sources=listOf("山间","海岸").mapIndexed {i,name->ReadingSource(fixtureBook("https://work$i.invalid/",name))}
        val hit=ShelfHit("远山来信","阿青","/title")
        val owned=volume.copy(id=Serials.id(sources.first(),hit),title=hit.title,author=hit.author,kind="连载",percent=71)
        val index=SourceIndex(sources)
        val shelf=ShelfWorkIndex(ctx,listOf(owned))
        val search=AcrossLibraries(SearchScope(all=true))
        search.sent="远山"
        search.total=sources.size
        // Reproduce the gap between background indexing and delivery of the second page.
        for(site in sources) search.works.add(site,listOf(hit))
        search.pages[sources.first().id]=SearchPage(sources.first(),Listing(listOf(hit)))
        val actions=mutableListOf<String>()
        ui.setContent {
            Column(Modifier.size(320.dp,640.dp)) {
                SearchLibraries(search,index,shelf,onList={fail("Unexpected catalog")},
                    onBook={page,_->actions.add(page.site.id)},onLocal={actions.add(it.id)},
                    onSources={},onRules={},onEdit={},onAccess={_,_->},onLogin={},discover={_,_->})
            }
        }
        // The second page is indexed off the UI thread. Observe publication on
        // main before inspecting semantics, so a poll cannot race relayout.
        fun awaitEditions(count: Int) {
            ui.waitUntil(8000) {
                ui.runOnUiThread { search.lastResults.singleOrNull()?.editions?.size == count }
            }
            ui.waitForIdle()
        }
        awaitEditions(1)
        ui.onAllNodesWithTag("result-work").assertCountEquals(1)
        val work=ui.onNodeWithTag("result-work")
        val resume=ui.onNodeWithTag("result-on-shelf")
        work.assertTextContains(sources.first().name,substring=true)
        ui.runOnIdle {
            search.pages[sources.last().id]=SearchPage(sources.last(),Listing(listOf(hit)))
            search.revision++
        }
        awaitEditions(2)
        ui.onAllNodesWithText("2 个版本",substring=true).assertCountEquals(1)
        work.assertIsDisplayed().assertTextContains(hit.title).performTouchInput {click(center)}
        val alternate=ui.onNodeWithTag("result-edition-"+sources.last().id)
        alternate.assertIsDisplayed()
        ui.runOnIdle {assertTrue(actions.isEmpty())}
        work.performTouchInput {click(center)}
        alternate.assertDoesNotExist()
        ui.runOnIdle {assertTrue(actions.isEmpty())}
        resume.assertIsDisplayed().assertTextContains("在架").performTouchInput {click(center)}
        ui.runOnIdle {assertEquals(listOf(owned.id),actions)}
        work.performTouchInput {click(center)}
        alternate.assertIsDisplayed().performTouchInput {click(center)}
        ui.runOnIdle {assertEquals(listOf(owned.id,sources.last().id),actions)}
    }

    @Test fun sourceToolbarWith455RowsCanFilterSeveralGroupsAndPreviewBeforeWriting() {
        val before=Sources.list(ctx)
        val saved=SourceGrouping.load(ctx)
        val batch=List(455){i-> ReadingSource(fixtureBook("https://group$i.invalid/","溪谷 "+(i+1))
            .put("bookSourceGroup",when(i) {0 -> ""; 1 -> "冬日,故事";2 -> "冬日";else -> "书单 "+(i+1)})) }
        var open by mutableStateOf(true)
        fun visible(value:String) {
            ui.waitUntil(12000){ui.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithText(value).assertIsDisplayed()
        }
        fun tap(value:String) {visible(value);ui.onNodeWithText(value).performClick()}
        try {
            SourceGrouping(emptyList()).save(ctx)
            Sources.change(ctx,batch,before.mapTo(hashSetOf()){it.id})
            ui.setContent { ChajianTheme { if(open)OnlineLibrary(true,{open=false},{fail("Unexpected book")}) } }
            visible("溪谷 1")
            ui.onNode(hasSetTextAction()).assertDoesNotExist()
            capture("source-manager")
            ui.onNodeWithContentDescription("搜索书源").performClick()
            ui.onNode(hasSetTextAction()).performTextReplacement("溪谷 455")
            val lastRow=hasText("溪谷 455") and hasAnyAncestor(hasTestTag("litz-source-list"))
            ui.waitUntil(12000){ui.onAllNodes(lastRow).fetchSemanticsNodes().size==1}
            ui.onNode(lastRow).assertIsDisplayed().assertIsEnabled()
            visible("当前 1  ·  全部状态")
            ui.onNodeWithText("溪谷 1").assertDoesNotExist()
            ui.onNodeWithContentDescription("收起书源搜索").performClick()
            visible("溪谷 1")
            ui.onNodeWithContentDescription("筛选分组").performClick()
            tap("未分组")
            tap("冬日")
            capture("source-groups")
            ui.onNode(hasSetTextAction()).performTextReplacement("455")
            tap("书单 455")
            tap("确定分组")
            visible("当前 4  ·  全部状态")
            visible("溪谷 455")
            tap("批量")
            tap("全选当前")
            visible("已选 4")
            ui.onNodeWithText("分组").performScrollTo().performClick()
            visible("整理 4 个书源")
            ui.onNode(hasSetTextAction()).performTextReplacement("选读，选读")
            tap("保存")
            visible("已更新 4 个书源")
            assertEquals("冬日,故事,选读",Sources.list(ctx)[1].group)
            assertEquals(4,Sources.list(ctx).count {"选读" in it.groups})
            tap("自动分组")
            visible("添加规则")
            ui.waitUntil(8000){ui.onAllNodes(hasText("添加规则") and isEnabled()).fetchSemanticsNodes().size==1}
            tap("添加规则")
            visible("添加分组规则")
            ui.onAllNodes(hasSetTextAction())[0].performTextReplacement("^溪谷 45[0-5]$")
            ui.onAllNodes(hasSetTextAction())[1].performTextReplacement("近读")
            tap("预览命中")
            visible("命中 6 个")
            assertTrue(Sources.list(ctx).none { "近读" in it.groups })
            tap("同时整理已有书源")
            capture("source-rule-preview")
            tap("保存并整理")
            visible("已整理 6 个书源")
            assertEquals(6,Sources.list(ctx).count {"近读" in it.groups})
            assertEquals("书单 455,选读,近读",Sources.list(ctx).last().group)
        } finally {
            try {
                ui.runOnUiThread { open=false }
                ui.waitForIdle()
            } finally {
                SourceGrouping(saved).save(ctx)
                Sources.change(ctx,before,batch.mapTo(hashSetOf()){it.id})
            }
        }
    }

    @Test fun pastedSourceCanPickExistingGroupsAndReviewMatchesBeforeImport() {
        val before=Sources.list(ctx)
        val saved=SourceGrouping.load(ctx)
        val local=ReadingSource(fixtureBook("https://pebble.invalid/","青石书屋",1L)
            .put("pulseId",digest("retained-stone")).put("bookSourceGroup","常用")
            .put("enabled",false))
        val other=ReadingSource(fixtureBook("https://river-bank.invalid/","山野小馆").put("bookSourceGroup","河畔"))
        val item=fixtureBook(local.url,"新版书屋",2L)
        val json=JSONArray().put(item).put(item).toString()
        var open by mutableStateOf(true)
        fun clickText(label:String) {
            ui.waitUntil(12000){ui.onAllNodes(hasText(label) and isEnabled()).fetchSemanticsNodes().size==1}
            ui.onNodeWithText(label).performClick()
        }
        try {
            SourceGrouping(listOf(SourceGroupRule(SourceField.NAME,"^青石","本地精选"))).save(ctx)
            Sources.change(ctx,listOf(local,other))
            ui.setContent {ChajianTheme {if(open)OnlineLibrary(true,{open=false},{fail("Unexpected book")})}}
            ui.waitUntil(12000){ui.onAllNodesWithContentDescription("导入与更多书源操作").fetchSemanticsNodes().size==1}
            ui.onNodeWithContentDescription("导入与更多书源操作").performClick()
            ui.onNodeWithText("导入文件").assertHasClickAction()
            clickText("新建 / 粘贴")
            clickText("导入 JSON")
            ui.onNode(hasSetTextAction()).performTextReplacement(json)
            ui.onNodeWithText("检查并选择").performScrollTo().performClick()
            clickText("导入选项")
            ui.onNodeWithContentDescription("选择已有分组").performScrollTo().performClick()
            clickText("河畔")
            clickText("确定分组")
            ui.onNodeWithText("预览自动分组 · 1 条规则").performScrollTo().performClick()
            val summary="本次命中 1 个 · 追加 1 个"
            ui.waitUntil(12000){ui.onAllNodesWithText(summary).fetchSemanticsNodes().size==1}
            ui.onNodeWithText(summary).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("示例  青石书屋").performScrollTo().assertIsDisplayed()
            capture("source-import-options")
            assertEquals(local.raw.toString(),Sources.list(ctx).first().raw.toString())
            clickText("确定")
            clickText("导入所选  1")
            ui.waitUntil(12000){ui.onAllNodesWithText("已保存 1 个书源").fetchSemanticsNodes().size==1}
            val imported=Sources.list(ctx).single {it.url==local.url}
            assertEquals(local.id,imported.id)
            assertEquals("青石书屋",imported.name)
            assertFalse(imported.enabled)
            assertEquals("常用,小说,旅行,河畔,本地精选",imported.group)
            assertEquals(2L,imported.raw.getLong("lastUpdateTime"))
        } finally {
            // Dispose the dialog and its preview job before changing the sources
            // it observes. Restore the fixtures even when disposal itself fails.
            try {
                ui.runOnUiThread { open=false }
                ui.waitForIdle()
            } finally {
                SourceGrouping(saved).save(ctx)
                Sources.change(ctx,before,setOf(local.id,other.id))
            }
        }
    }

    @Test fun shortPreviewCanReachTheLastSourceAndSubmitTheRemainingSelection() {
        val items=List(64){i->RuleItem.from(fixtureBook("https://s$i.invalid/","清单书源 "+(i+1)),"books")}
        val doc=RuleDocument(io.legado.app.data.entities.RuleSubType.BOOK_SOURCE,items)
        val plan=RulePlan(null,doc,items.map {RuleChoice(it,null,RuleStatus.NEW)},0)
        var submitted=emptySet<String>()
        ui.setContent {
            Column(Modifier.size(320.dp,265.dp)) {
                RulePreview(plan,true,{}) { ids,_->submitted=ids }
            }
        }
        ui.onNodeWithTag("rule-preview-rows").performScrollToIndex(items.size)
        ui.onNodeWithText("清单书源 64").assertIsDisplayed().performClick()
        ui.onNodeWithText("导入所选  63").assertIsDisplayed().performClick()
        ui.runOnIdle {assertEquals(plan.selected-items.last().id,submitted)}
    }

    @Test fun shelfThousandThroughTheActualGrid(){
        lateinit var window:android.view.Window
        val rows=List(1000){i->volume.copy(id=digest("shelf-bench-"+i),title="山野札记 "+(i+1),
            author="虚构作者 "+(i%30),page=i%3,percent=i%100)}
        ui.setContent {
            window=fixtureWindow(androidx.compose.ui.platform.LocalView.current.context)
            Column(Modifier.fillMaxSize()){
                ShelfGrid(rows,rows,emptyList(),"全部",ShelfOptions(portrait=3,landscape=5),
                    false,false,false,false,emptyList(),false,{},{},{},{},{},{},{})
            }
        }
        ui.waitForIdle()
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(55)
        ui.waitForIdle()
        repeat(5){trial->observe("shelf1000 round="+(trial+1),window){times->
            val grid=ui.onAllNodes(hasScrollToIndexAction()).onFirst()
            grid.performTouchInput {swipeUp(durationMillis=240)}
            ui.waitForIdle()
            repeat(2){
                for (i in listOf(211,532,932,999,16,0)) {
                    val t=SystemClock.elapsedRealtime()
                    grid.performScrollToIndex(i)
                    ui.waitUntil(8000){ui.onAllNodesWithTag("shelf-volume-"+rows[i].id).fetchSemanticsNodes().isNotEmpty()}
                    times.add(SystemClock.elapsedRealtime()-t)
                }
            }
            ui.onNodeWithTag("shelf-volume-"+rows[0].id).assertIsDisplayed()
        }}
    }

}
