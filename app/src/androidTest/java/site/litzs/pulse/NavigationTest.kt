package site.litzs.pulse

import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

class NavigationTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui=createAndroidComposeRule<MainActivity>()
    private fun present(label:String) = ui.onAllNodesWithText(label,substring=true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(label:String) = ui.waitUntil(14000){present(label)}
    private fun waitForShelf() {
        ui.waitUntil(14000) { ui.onAllNodesWithTag("shelf-header").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        ui.onNodeWithTag("shelf-header").assertIsDisplayed()
        ui.onNodeWithTag("dock-BOOKS").assertIsSelected()
    }
    private fun gate(){
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
    }
    private fun move(left:Boolean,small:Boolean=false){
        ui.onRoot().performTouchInput {
            val a=Offset(width*(if(left).82f else .17f),height*.57f)
            swipe(a,Offset(a.x+width*(if(small).08f else .63f)*(if(left)-1 else 1),a.y+height*.017f),360)
        }
        ui.waitForIdle()
    }
    @Test fun customDockRetainsVisibleContentEntrances() {
        gate()
        waitTag("home-date")
        val driver = InstrumentationRegistry.getInstrumentation()
        val context = driver.targetContext
        val before = ModuleLayout.saved(context)
        val rssWasEnabled = Part.RSS.enabled(context)
        val readingWasEnabled = Part.READ_YOU.enabled(context)
        val custom = listOf(Destination.DEVICES, Destination.BOOKS, Destination.MUSIC)
        fun home() {
            ui.waitUntil(14000) { ui.onAllNodesWithTag("home-library").fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        fun back() {
            ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
            home()
        }
        try {
            ui.runOnIdle { ModuleLayout.store(context, custom) }
            home()
            ui.onNodeWithTag("home-library").assertIsDisplayed()
            ui.onNodeWithTag("home-open-RSS").assertIsDisplayed()
            ui.onNodeWithTag("home-open-READ_YOU").assertIsDisplayed()
            ui.onNodeWithTag("home-resume-READ_YOU").assertIsDisplayed()
            ui.onNodeWithTag("home-open-INTERESTS").assertIsDisplayed()
            if (InstrumentationRegistry.getArguments().getString("dockGallery") == "1") {
                val image = checkNotNull(driver.uiAutomation.takeScreenshot())
                try {
                    java.io.File(context.getExternalFilesDir(null), "custom-dock.png").outputStream().use {
                        check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { image.recycle() }
            }
            ui.onNodeWithTag("home-open-RSS").performClick()
            waitFor("订阅源")
            ui.onNodeWithText("服务健康").assertIsDisplayed()
            ui.onNodeWithText("视频订阅").assertIsDisplayed()
            back()
            ui.onNodeWithTag("home-open-INTERESTS").performClick()
            waitFor("从一条收藏开始")
            ui.onNodeWithTag("interests-desk").assertIsDisplayed()
            back()
            ui.onNodeWithTag("home-library").performClick()
            waitTag("library-list")
            ui.onNodeWithTag("library-open-READ_YOU").assertIsDisplayed()
            ui.onNodeWithTag("library-resume-READ_YOU").assertIsDisplayed()
            back()
            ui.runOnIdle { ModuleLayout.store(context, custom.toMutableList().apply { set(0, Destination.RSS) }) }
            ui.onNodeWithTag("home-open-RSS").assertDoesNotExist()
            ui.onNodeWithTag("dock-RSS").assertTextContains("RSS").assertIsDisplayed()
            ui.runOnIdle { ModuleLayout.store(context, custom) }
            kotlinx.coroutines.runBlocking { Part.RSS.change(context, false) }
            ui.onNodeWithTag("home-open-RSS").assertDoesNotExist()
            ui.onNodeWithTag("home-open-INTERESTS").assertIsDisplayed()
            check(ModuleLayout.saved(context) == custom)
            ui.onNodeWithTag("home-open-READ_YOU").assertIsDisplayed()
            val pinned = ModuleLayout.change(custom, 0, Destination.READ_YOU)
            ui.runOnIdle { ModuleLayout.store(context, pinned) }
            ui.onNodeWithTag("dock-READ_YOU").assertIsDisplayed().assertTextContains(Destination.READ_YOU.dockName)
            kotlinx.coroutines.runBlocking { Part.READ_YOU.change(context, false) }
            ui.onNodeWithTag("home-open-READ_YOU").assertDoesNotExist()
            ui.onNodeWithTag("dock-READ_YOU").assertDoesNotExist()
            check(ModuleLayout.saved(context) == pinned)
            kotlinx.coroutines.runBlocking { Part.READ_YOU.change(context, true) }
            ui.onNodeWithTag("dock-READ_YOU").assertIsDisplayed()
            check(!Part.RSS.enabled(context))
            check(Destination.AI.dockMark == Mark.QUOTA && Part.AI.mark == Mark.QUOTA)
        } finally {
            if (Part.READ_YOU.enabled(context) != readingWasEnabled) {
                kotlinx.coroutines.runBlocking { Part.READ_YOU.change(context, readingWasEnabled) }
            }
            if (Part.RSS.enabled(context) != rssWasEnabled) {
                kotlinx.coroutines.runBlocking { Part.RSS.change(context, rssWasEnabled) }
            }
            ui.runOnIdle { ModuleLayout.store(context, before) }
        }
    }

    @Test fun readingAndMusicPresetRequiresAnExplicitChoiceAndSupportsDockSwipes() {
        gate()
        waitTag("home-date")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = ModuleLayout.saved(context)
        val selected = listOf(Destination.BOOKS, Destination.READ_YOU, Destination.MUSIC)
        try {
            ui.runOnIdle { ModuleLayout.store(context, ModuleLayout.defaults) }
            ui.onNodeWithTag("dock-SETTINGS").performClick()
            ui.waitUntil(14000) { ui.onAllNodesWithTag("litz-settings-list").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText("模块与底部导航"))
            ui.onNodeWithText("模块与底部导航").performClick()
            waitFor("底部导航")
            check(ModuleLayout.saved(context) == ModuleLayout.defaults)
            ui.onNodeWithTag("dock-reader-preset").performScrollTo().assertIsEnabled().performClick()
            ui.onNodeWithTag("dock-reader-preset").assertIsNotEnabled()
            check(ModuleLayout.saved(context) == selected)
            ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
            ui.waitUntil(14000) { ui.onAllNodesWithTag("dock-READ_YOU").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("dock-READ_YOU").assertTextContains("RSS 阅读").assertIsDisplayed()
            ui.onNodeWithTag("dock-HOME").performClick()
            waitTag("home-date")
            ui.onNodeWithTag("litz-dock").performTouchInput {
                down(Offset(width * .8f, center.y))
                moveBy(Offset(-width * .45f, 0f))
                cancel()
            }
            ui.waitForIdle()
            ui.onNodeWithTag("dock-HOME").assertIsSelected()
            ui.onNodeWithTag("litz-dock").performTouchInput {
                swipe(Offset(width * .8f, center.y), Offset(width * .2f, center.y), 340)
            }
            waitForShelf()
            check(ModuleLayout.saved(context) == selected)
        } finally {
            ui.runOnIdle { ModuleLayout.store(context, before) }
        }
    }

    @Test fun swipeAndRestore(){
        gate()
        waitTag("home-date")
        move(true,true)
        ui.onNodeWithTag("home-date").assertIsDisplayed()
        ui.onNodeWithContentDescription("打开设置").assertDoesNotExist()
        ui.onNodeWithTag("dock-HOME").assertTextContains("首页").assertIsSelected()
        move(true)
        waitForShelf()
        move(true)
        waitTag("library-list")
        ui.onNodeWithTag("dock-LIBRARY").assertIsSelected()
        move(false)
        waitForShelf()
        ui.runOnUiThread{ui.activity.onBackPressedDispatcher.onBackPressed()}
        waitTag("home-date")
    }
    private fun waitTag(tag: String) {
        ui.waitUntil(14_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    @Test fun orbitShowsFiveSlotsAndWrapsInBothDirections() {
        gate()
        waitTag("home-date")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val roots = ModuleLayout.visible(context, Part.active(context))
        check(roots == ModuleLayout.standard)
        fun centered(dest: Destination) {
            ui.waitForIdle()
            ui.onAllNodes(hasAnyAncestor(hasTestTag("litz-dock")) and hasClickAction()).assertCountEquals(5)
            val box = ui.onNodeWithTag("litz-dock").fetchSemanticsNode().boundsInRoot
            val tab = ui.onNodeWithTag("dock-" + dest.name).assertIsSelected().assertIsDisplayed()
            check(kotlin.math.abs(tab.fetchSemanticsNode().boundsInRoot.center.x - box.center.x) < 2f)
        }
        centered(Destination.HOME)
        ui.onNodeWithTag("dock-MUSIC").assertDoesNotExist()
        for (step in listOf(-1, 1)) for (i in 1..roots.size) {
            ui.onNodeWithTag("litz-dock").performTouchInput {
                swipe(Offset(width * .5f, center.y), Offset(width * (.5f - .24f * step), center.y), 280)
            }
            centered(roots[Math.floorMod(i * step, roots.size)])
        }
        ui.onNodeWithTag("dock-SETTINGS").performClick()
        centered(Destination.SETTINGS)
        ui.onNodeWithTag("dock-HOME").performClick()
        centered(Destination.HOME)
    }

    @Test fun customOrderSurvivesArchiveWhileLegacyAndDisabledModulesStayIndependent() {
        gate()
        waitTag("home-date")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("sections_v3", 0)
        val previous = ModuleLayout.saved(context).joinToString(",") { it.name }
        val record = prefs.getString(ModuleLayout.RING, null)
        try {
            val order = ModuleLayout.standard + Destination.INTERESTS
            ui.runOnIdle { ModuleLayout.storeOrder(context, order) }
            val settings = kotlinx.coroutines.runBlocking { LibrarySettings.snapshot(context) }.getJSONObject("sections_v3")
            val old = settings.getString("dock")
            val extra = settings.getString(ModuleLayout.RING)
            check(ModuleLayout.parse(old) == ModuleLayout.defaults)
            check(ModuleLayout.visible(context, Part.active(context) - Part.INTERESTS) == ModuleLayout.standard)
            check(ModuleLayout.decodeRing(old, extra + ",HOME") == null)
            check(ModuleLayout.decodeRing(old, extra + ",UNKNOWN") == null)
            check(ModuleLayout.decodeRing("MUSIC,BOOKS,LIBRARY", extra) == null)
            ui.runOnIdle { ModuleLayout.restore(context, old) }
            check(ModuleLayout.order(context) == ModuleLayout.standard)
            ui.runOnIdle { ModuleLayout.restore(context, old, extra) }
            check(ModuleLayout.order(context) == order)
            ui.runOnIdle { ModuleLayout.storeOrder(context, listOf(Destination.HOME, Destination.SETTINGS)) }
            ui.onNodeWithTag("dock-HOME").assertIsSelected()
            ui.onNodeWithTag("dock-SETTINGS").assertHasClickAction()
            ui.onNodeWithTag("home-library").assertIsDisplayed()
        } finally {
            ui.runOnIdle { ModuleLayout.restore(context, previous, record) }
        }
    }
}
