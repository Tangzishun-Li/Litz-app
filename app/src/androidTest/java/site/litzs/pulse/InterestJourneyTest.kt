package site.litzs.pulse

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.PhoneIdentity
import site.litzs.pulse.interests.*
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.ui.ModuleLayout

/** Exercises real share routing, persistence, panel controls and module disable on isolated emulators. */
class InterestJourneyTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val c get() = driver.targetContext

    @Before fun sandbox() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        waitFor(hasTestTag("home-date"))
        ui.onNodeWithTag("home-date").assertIsDisplayed()
    }

    private fun waitFor(matcher: SemanticsMatcher) {
        try {
            // Android can briefly remove all Compose roots when delivering ACTION_SEND.
            // Wait through that gap, still requiring the destination and its exact payload.
            ui.waitUntil(16_000) {
                ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            ui.waitForIdle()
        } catch (error: Throwable) { throw AssertionError("Missing $matcher", error) }
    }

    private fun tap(label: String) {
        waitFor(hasText(label))
        ui.onAllNodesWithText(label).onFirst().performClick()
        ui.waitForIdle()
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("gallery") != "1") return
        ui.waitForIdle()
        SystemClock.sleep(450)
        val screen = checkNotNull(driver.uiAutomation.takeScreenshot())
        val out = File(c.getExternalFilesDir(null), "gallery").apply { mkdirs() }
        try { File(out, "interests-$name.png").outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { screen.recycle() }
    }

    @Test fun collectSearchReviewAndDisableFromARealShare() {
        val vault = InterestVault(c)
        val originalDock = ModuleLayout.saved(c)
        assertTrue(Destination.INTERESTS in ModuleLayout.choices)
        ui.onNodeWithTag("dock-LIBRARY").assertTextContains("工具组").performClick()
        waitFor(hasTestTag("library-list"))
        ui.onNodeWithTag("library-list").performScrollToNode(hasText("收藏夹"))
        tap("收藏夹")
        waitFor(hasTestTag("interests-desk"))
        waitFor(hasText("从一条收藏开始"))
        capture("empty")
        val old = LocalDate.now().minusYears(4)
        val text = "【北方摄影集】 https://www.xiaohongshu.com/explore/synthetic-lake"
        ui.runOnIdle {
            ui.activity.startActivity(Intent(c, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        waitFor(hasTestTag("interest-paste"))
        ui.runOnIdle { assertNull(ui.activity.intent.getCharSequenceExtra(Intent.EXTRA_TEXT)) }
        ui.onNodeWithTag("interest-paste").assertTextContains("北方摄影集", substring = true)
        tap("在本机预览")
        waitFor(hasTestTag("interest-preview"))
        assertTrue(runBlocking { vault.load().active.entries.isEmpty() })
        ui.onNodeWithTag("interest-commit").performClick()
        waitFor(hasText("新增 1 条", substring = true))
        waitFor(hasText("北方摄影集"))
        val stale = runBlocking { vault.load() }
        val first = stale.active.entries.single()
        assertEquals(Origin.RED, first.origin)
        assertNull(first.saved)
        waitFor(hasContentDescription("添加收藏"))
        ui.onNodeWithContentDescription("添加收藏").performClick()
        waitFor(hasTestTag("interest-paste"))
        val csv = "bvid,title,fav_time,folder\n" +
            "BV0000000001,摄影与慢门,$old,山野\n" +
            "BV0000000002,钢琴与和声,${old.plusYears(1)},练习\n" +
            "BV0000000003,钢琴即兴,${old.plusYears(2)},练习\n" +
            "BV0000000004,钢琴小曲,${LocalDate.now().minusDays(8)},练习\n" +
            "BV0000000004,钢琴小曲,${LocalDate.now().minusDays(8)},音乐"
        ui.onNodeWithTag("interest-paste").performTextReplacement(csv)
        ui.onNodeWithText("在本机预览").performScrollTo().performClick()
        waitFor(hasText("5 条原始  ·  4 条可选"))
        capture("preview")
        ui.onNodeWithTag("interest-commit").performClick()
        waitFor(hasText("5 条收藏"))
        assertTrue(runCatching { runBlocking { InterestVault(c).save(stale) } }
            .exceptionOrNull() is StaleInterestSnapshot)
        assertEquals(5, runBlocking { vault.load().active.entries.size })
        ui.onNodeWithTag("interest-query").performTextReplacement("慢门")
        waitFor(hasText("1 条收藏"))
        tap("摄影与慢门")
        waitFor(hasTestTag("interest-topics"))
        ui.onNodeWithTag("interest-topics").performScrollTo().performTextReplacement("旅行灵感")
        ui.onNodeWithTag("interest-note").performScrollTo().performTextReplacement("云层的边缘")
        tap("保存更改")
        waitFor(hasText("已保存在本机"))
        tap("清除")
        waitFor(hasText("5 条收藏"))
        capture("saved")
        tap("时光")
        waitFor(hasTestTag("interest-year-${old.year}"))
        ui.onNodeWithTag("interest-year-${old.year}").performScrollTo().performClick()
        waitFor(hasText("${old.year} 年收藏"))
        capture("timeline")
        tap("查看本月")
        waitFor(hasText("1 条收藏"))
        waitFor(hasText("摄影与慢门"))
        tap("时光")
        waitFor(hasTestTag("interest-history"))
        ui.onNodeWithTag("interest-history").performScrollToNode(hasText("持续多年"))
        tap("持续多年")
        waitFor(hasText("参与判断的收藏"))
        assertEquals(5, runBlocking { vault.load().active.entries.size })
        ui.onNode(hasContentDescription("关闭面板") or hasContentDescription("返回上一级")).performClick()
        tap("发现")
        waitFor(hasText("GitHub 仓库发现"))
        ui.onNodeWithText("搜索 GitHub").assertDoesNotExist()
        tap("动态")
        waitFor(hasText("暂无版本动态"))
        val inFlight = kotlinx.coroutines.Job()
        InterestSessions.register(inFlight)
        runBlocking { Part.INTERESTS.change(c, false) }
        assertTrue(inFlight.isCancelled)
        waitFor(hasText("收藏夹已关闭"))
        assertEquals(originalDock,ModuleLayout.saved(c))
        val stored = runBlocking { vault.load() }
        try {
            assertTrue(runCatching { runBlocking { vault.save(stored.change(Cabinet())) } }.isFailure)
            assertEquals(stored, runBlocking { vault.load() })
        } finally { runBlocking { Part.INTERESTS.change(c,true) } }
        waitFor(hasTestTag("interest-query"))
        ui.activityRule.scenario.recreate()
        waitFor(hasTestTag("interest-query"))
        ui.onNodeWithTag("interest-paste").assertDoesNotExist()
        ui.onNodeWithTag("interest-query").performTextReplacement("旅行灵感")
        waitFor(hasText("云层的边缘"))
        assertEquals(originalDock,ModuleLayout.saved(c))
        val bytes = File(c.noBackupFilesDir,"interest-atlas-v1.bin").readBytes()
        assertFalse(bytes.decodeToString().contains("旅行灵感"))
        ui.onNodeWithContentDescription("添加收藏").performClick()
        waitFor(hasTestTag("interest-paste"))
        val list = (10..24).joinToString("\n", prefix = "bvid,title,fav_time\n") {
            "BV00000000$it,新专题第${it}期,2024-03-18"
        }
        ui.onNodeWithTag("interest-paste").performTextReplacement(list)
        ui.onNodeWithText("在本机预览").performScrollTo().performClick()
        waitFor(hasTestTag("interest-preview-query"))
        ui.onNodeWithTag("interest-preview-query").performTextReplacement("第21期")
        tap("仅选匹配的 1 条")
        waitFor(hasText("保存 1 / 15 条"))
        ui.onNodeWithTag("interest-commit").performClick()
        waitFor(hasText("6 条收藏"))
        val last = runBlocking { vault.load().active }
        assertEquals(6, last.entries.size)
        assertEquals("新专题第21期", last.entries.single { it.key == "b:BV0000000021" }.title)
    }
}
