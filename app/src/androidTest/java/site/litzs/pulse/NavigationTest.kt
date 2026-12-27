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
        waitFor("打开设置", true)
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
            waitFor("未固定到底部")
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
        waitFor("打开设置", true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = ModuleLayout.saved(context)
        val selected = listOf(Destination.BOOKS, Destination.READ_YOU, Destination.MUSIC)
        try {
            ui.runOnIdle { ModuleLayout.store(context, ModuleLayout.defaults) }
            ui.onNodeWithTag("dock-SETTINGS").performClick()
            ui.waitUntil(14000) { ui.onAllNodesWithTag("litz-settings-list").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText("模块与底部导航"))
            ui.onNodeWithText("模块与底部导航").performClick()
            waitFor("点名称进入")
            check(ModuleLayout.saved(context) == ModuleLayout.defaults)
            ui.onNodeWithTag("dock-reader-preset").performScrollTo().assertIsEnabled().performClick()
            ui.onNodeWithTag("dock-reader-preset").assertIsNotEnabled()
            check(ModuleLayout.saved(context) == selected)
            ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
            ui.waitUntil(14000) { ui.onAllNodesWithTag("dock-READ_YOU").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("dock-READ_YOU").assertTextContains("RSS 阅读").assertIsDisplayed()
            ui.onNodeWithTag("dock-HOME").performClick()
            waitFor("打开设置", true)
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
        waitFor("打开设置",true)
        move(true,true)
        ui.onNodeWithContentDescription("打开设置").assertExists()
        ui.onNodeWithTag("dock-HOME").assertTextContains("首页").assertIsSelected()
        move(true)
        waitForShelf()
        move(true)
        waitFor("未固定到底部的模块")
        ui.onNodeWithTag("dock-LIBRARY").assertIsSelected()
        move(false)
        waitForShelf()
        ui.runOnUiThread{ui.activity.onBackPressedDispatcher.onBackPressed()}
        waitFor("打开设置",true)
    }
    private fun waitFor(label:String,desc:Boolean){
        if(!desc) waitFor(label) else ui.waitUntil(14000){
            ui.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
