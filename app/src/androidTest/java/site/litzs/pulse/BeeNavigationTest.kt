package site.litzs.pulse

import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.ModuleLayout

class BeeNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitFor(matcher: SemanticsMatcher) {
        ui.waitUntil(16_000) {
            ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        ui.waitForIdle()
    }

    @Test fun moduleSwitchAndBackLeaveDockUntouched() {
        beeSandbox()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("sections_v3", 0)
        val part = Part.BEECOUNT
        val hadKey = prefs.contains(part.name)
        val before = part.enabled(context)
        val dock = ModuleLayout.saved(context)
        val places = context.getSharedPreferences("bee-workspace", 0)
        val priorLocal = places.getBoolean("local", false).takeIf { places.contains("local") }
        fun secure() = ui.runOnIdle {
            (ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        }
        val wasSecure = secure()
        try {
            runBlocking { part.change(context, false) }
            waitFor(hasContentDescription("打开设置"))
            ui.onNodeWithTag("dock-SETTINGS").performClick()
            waitFor(hasTestTag("litz-settings-list"))
            ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText("模块与底部导航"))
            ui.onNodeWithText("模块与底部导航").performClick()
            waitFor(hasTestTag("litz-modules-list"))
            val scroll = ui.onNodeWithTag("litz-modules-list")
            scroll.performScrollToNode(hasTestTag("module-switch-BEECOUNT"))
            ui.onNodeWithTag("module-switch-BEECOUNT").performScrollTo().assertIsOff().performClick()
            waitFor(hasTestTag("module-open-BEECOUNT") and isEnabled())
            assertTrue(part.enabled(context))
            ui.onNodeWithTag("module-open-BEECOUNT").performScrollTo().performClick()
            waitFor(hasText("BeeCount 云端") and isEnabled())
            assertTrue(secure())
            ui.onNodeWithText("BeeCount 云端").performClick()
            waitFor(hasTestTag("bee-desk"))
            waitFor(hasText("连接自建账本"))
            assertTrue(secure())
            ui.onNodeWithTag("bee-url").performScrollTo().performTextInput("https://example.invalid/")
            ui.onNodeWithTag("bee-pat").performScrollTo().performTextInput("bcmcp_disposable_fixture")
            ui.onNodeWithTag("bee-link").assertIsEnabled()
            val scenario = ui.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitFor(hasTestTag("bee-link") and isNotEnabled())
            ui.onNodeWithTag("bee-link").assertIsNotEnabled()
            assertTrue(secure())
            ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasTestTag("litz-modules-list"))
            scroll.performScrollToNode(hasTestTag("module-switch-BEECOUNT"))
            ui.onNodeWithTag("module-switch-BEECOUNT").performScrollTo().assertIsOn().performClick()
            ui.waitUntil(8_000) { !part.enabled(context) }
            assertEquals(wasSecure, secure())
            assertEquals(dock, ModuleLayout.saved(context))
        } finally {
            runBlocking { part.change(context, before) }
            if (!hadKey) prefs.edit().remove(part.name).commit()
            if (priorLocal == null) places.edit().remove("local").commit()
            else places.edit().putBoolean("local", priorLocal).commit()
        }
    }
}
