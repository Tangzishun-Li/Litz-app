package site.litzs.pulse

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.BackEventCompat
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*
import site.litzs.pulse.ui.AppIcon
import site.litzs.pulse.ui.LauncherIcons

/** Exercise the actual screens which previously lost state, bounced or had no way in. */
class InteractionRegressionTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun checkSandbox() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("bookWidgets") == "1")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        check(runBlocking { SettingsRepository(c).registered() })
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("home-date").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("home-date").assertIsDisplayed()
    }

    private fun see(text: String, partial: Boolean = false) {
        try {
            ui.waitUntil(15_000) {
                ui.onAllNodesWithText(text, substring = partial).fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitForIdle()
        } catch (error: Throwable) {
            throw AssertionError("Missing screen content $text", error)
        }
    }

    private fun tap(text: String) {
        see(text)
        ui.onAllNodesWithText(text).onFirst().performClick()
        ui.waitForIdle()
    }

    private fun reveal(text: String) {
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText(text))
        ui.waitForIdle()
        ui.onAllNodesWithText(text).onFirst().assertIsDisplayed()
    }

    private fun setting(label: String) {
        ui.onNodeWithTag("dock-SETTINGS").performClick()
        see("账号设置")
        reveal(label)
        tap(label)
    }

    @Test fun launcherShapesStayInsideTheAdaptiveMaskAndThemedCatEyesStayClear() {
        val context = c
        fun render(id: Int): android.graphics.Bitmap {
            val pixels = android.graphics.Bitmap.createBitmap(324, 324, android.graphics.Bitmap.Config.ARGB_8888)
            val icon = requireNotNull(context.getDrawable(id))
            icon.setBounds(0, 0, pixels.width, pixels.height)
            icon.draw(android.graphics.Canvas(pixels))
            return pixels
        }
        val art = render(R.drawable.ic_launcher_foreground)
        val mono = render(R.drawable.ic_launcher_mono)
        val notification = render(R.drawable.ic_litz_notification)
        for (bitmap in listOf(
            art, mono,
            render(R.drawable.litz_flowers_foreground), render(R.drawable.litz_flowers_mono),
            render(R.drawable.litz_music_foreground), render(R.drawable.litz_music_mono),
            render(R.drawable.litz_stretch_foreground), render(R.drawable.litz_stretch_mono),
        )) {
            var visible = 0
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) < 128) continue
                visible++
                val dx = x + .5 - 162
                val dy = y + .5 - 162
                // The adaptive safe circle has a radius of 33 dp. Allow an antialiased edge pixel.
                assertTrue(dx * dx + dy * dy <= 100 * 100)
            }
            assertTrue(visible > 5000)
        }
        // Full-colour cat eye stays opaque; the monochrome silhouette keeps the
        // same eye as a clear cutout while preserving opaque head/star pixels.
        assertTrue(android.graphics.Color.alpha(art.getPixel(155, 147)) > 200)
        assertTrue(android.graphics.Color.alpha(mono.getPixel(155, 147)) < 16)
        assertTrue(android.graphics.Color.alpha(mono.getPixel(151, 98)) > 200)
        assertTrue(android.graphics.Color.alpha(art.getPixel(151, 98)) > 200)
        var notificationVisible = 0
        for (y in 0 until notification.height) for (x in 0 until notification.width) {
            if (android.graphics.Color.alpha(notification.getPixel(x, y)) >= 128) notificationVisible++
        }
        assertTrue(notificationVisible > 5000)
        assertTrue(android.graphics.Color.alpha(notification.getPixel(0, 0)) < 16)
    }

    @Test fun iconSettingsKeepOneLauncherAndRestoreTheOriginalEntry() {
        val original = LauncherIcons.current(c)
        val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(c.packageName)
        fun verify(icon: AppIcon) {
            val entries = c.packageManager.queryIntentActivities(launcher, android.content.pm.PackageManager.GET_META_DATA)
            assertEquals(1, entries.size)
            val info = entries.single().activityInfo
            assertEquals(icon.component(c).className, info.name)
            assertEquals(MainActivity::class.java.name, info.targetActivity)
            assertEquals(R.xml.shortcuts, info.metaData.getInt("android.app.shortcuts"))
            assertEquals(icon, LauncherIcons.current(c))
        }
        try {
            verify(original)
            setting("应用图标")
            for (icon in listOf(AppIcon.FLOWERS, AppIcon.MUSIC, AppIcon.STRETCH, AppIcon.PAWS)) {
                val option = hasText(icon.title) and isSelectable()
                ui.onNode(option).performScrollTo().performClick()
                ui.waitForIdle()
                ui.onNode(option).assertIsSelected()
                verify(icon)
            }
        } finally {
            LauncherIcons.select(c, original)
            verify(original)
        }
    }

    @Test fun providerListSettlesAndAbandonedKeyIsNotRetained() {
        ui.onNodeWithTag("home-list").performScrollToNode(hasText("AI 订阅"))
        ui.onNode(hasText("AI 订阅") and hasAnyAncestor(hasTestTag("home-list"))).assertIsDisplayed().performClick()
        tap("＋ 添加订阅")
        see("Codex")
        // Reproduce dragging to the bottom then back. After each drag the list
        // should settle without jumping to the top or showing a second picker.
        val list = ui.onAllNodes(hasScrollToIndexAction()).onFirst()
        repeat(3) {
            list.performTouchInput { swipeUp() }
            reveal("MiMo Token Plan")
            val bottom = ui.onNodeWithText("MiMo Token Plan")
            val position = bottom.fetchSemanticsNode().boundsInRoot.top
            SystemClock.sleep(300)
            ui.waitForIdle()
            bottom.assertIsDisplayed()
            assertEquals(position, bottom.fetchSemanticsNode().boundsInRoot.top, 1f)
            list.performTouchInput { swipeDown() }
            reveal("Codex")
        }
        ui.onAllNodesWithText("连接").onFirst().assertIsEnabled().performClick()
        see("连接 DeepSeek")
        ui.onNodeWithText("验证并保存").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement("offline-dummy")
        ui.onNodeWithText("验证并保存").assertIsEnabled()
        tap("取消")
        ui.onAllNodesWithText("连接").onFirst().performClick()
        see("连接 DeepSeek")
        ui.onNodeWithText("验证并保存").assertIsNotEnabled()
        tap("取消")
        tap("完成")
        see("＋ 添加订阅")
        assertEquals(listOf(AiProvider.CODEX.id),
            runBlocking { SettingsRepository(c).current().visibleSubscriptions.map { it.id } })
    }

    @Test fun offlineResumeAndBackCancellationKeepTheCurrentPage() {
        val key = PhoneIdentity.fingerprint()
        setting("账号设置")
        see("已绑定这台手机")
        val scenario = ui.activityRule.scenario
        repeat(3) {
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            see("已绑定这台手机")
            ui.onNodeWithText("测试连接").assertIsEnabled()
            ui.onNodeWithText("重新绑定这台手机").assertDoesNotExist()
        }
        scenario.recreate()
        see("已绑定这台手机")
        fun gesture(right: Boolean, cancel: Boolean) {
            val edge = if (right) BackEventCompat.EDGE_RIGHT else BackEventCompat.EDGE_LEFT
            fun event(progress: Float) = BackEventCompat(
                if (right) 850f - progress * 280 else progress * 280, 440f, progress, edge, SystemClock.uptimeMillis()
            )
            val current = ui.onNodeWithTag("litz-current-page")
            val before = current.getUnclippedBoundsInRoot()
            ui.runOnIdle { ui.activity.onBackPressedDispatcher.dispatchOnBackStarted(event(0f)) }
            // START alone prepares the real previous page. Do not wait for release or a first drag.
            ui.onNodeWithTag("litz-return-destination").assertExists()
            for (value in listOf(.15f, .35f, .62f)) {
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.dispatchOnBackProgressed(event(value)) }
            }
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("litz-return-destination").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("litz-return-destination").assertExists()
            val during = current.getUnclippedBoundsInRoot()
            assertTrue("The current page should move down", during.top > before.top)
            if (right) assertTrue("Right edge should reveal the right side", during.left < before.left)
            else assertTrue("Left edge should reveal the left side", during.left > before.left)
            if (cancel) {
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.dispatchOnBackProgressed(event(.24f)) }
                val returning = current.getUnclippedBoundsInRoot()
                assertTrue("Motion follows a reversal before release",
                    returning.top > before.top && returning.top < during.top)
            }
            ui.runOnIdle {
                val back = ui.activity.onBackPressedDispatcher
                if (cancel) back.dispatchOnBackCancelled() else back.onBackPressed()
            }
            ui.waitForIdle()
            ui.onNodeWithTag("litz-return-destination").assertDoesNotExist()
            if (cancel) {
                val after = current.getUnclippedBoundsInRoot()
                assertEquals(before.left.value,after.left.value,1f)
                assertEquals(before.top.value,after.top.value,1f)
            }
        }
        gesture(right = false, cancel = true)
        see("已绑定这台手机")
        gesture(right = true, cancel = true)
        see("已绑定这台手机")
        gesture(right = false, cancel = false)
        see("账号设置")
        ui.onNodeWithTag("dock-SETTINGS").assertIsSelected()
        ui.onNodeWithText("已绑定这台手机").assertDoesNotExist()
        check(PhoneIdentity.fingerprint() == key)
        assertTrue(runBlocking { SettingsRepository(c).registered() })
    }

    @Test fun rssPresetsCustomIntervalAndManualModePersist() {
        val plan = RefreshPlan.RSS
        val before = plan.minutes(c)
        val background = plan.rssOption(c, "background")
        val grab = plan.rssOption(c, "grab")
        fun expectRss(value: String) {
            see(value)
            ui.onNode(hasText("订阅维护") and hasText(value)).assertIsDisplayed()
        }
        try {
            setting("刷新与提醒")
            see("自动刷新")
            tap("订阅维护")
            see("RSS 刷新计划")
            // Use explicit expected captions rather than the UI's own formatter.
            for (choice in listOf("15 分钟", "30 分钟", "1 小时", "2 小时", "6 小时",
                "12 小时", "每天", "手动")) {
                tap(choice)
                val expected = when (choice) {
                    "手动" -> "仅手动"
                    "每天" -> choice
                    else -> "每 $choice"
                }
                ui.onNodeWithText("保存 · $expected").assertIsEnabled()
            }
            val field = ui.onNode(hasSetTextAction())
            for (bad in listOf("14", "10081")) {
                field.performTextReplacement(bad)
                ui.onNodeWithText("保存").assertIsNotEnabled()
            }
            field.performTextReplacement("95")
            ui.onNodeWithText("保存 · 每 1 小时 35 分钟").assertIsDisplayed().assertIsEnabled().performClick()
            ui.waitUntil(5000) { plan.minutes(c) == 95 }
            expectRss("每 1 小时 35 分钟")
            ui.activityRule.scenario.recreate()
            expectRss("每 1 小时 35 分钟")
            tap("订阅维护")
            see("RSS 刷新计划")
            tap("手动")
            tap("保存 · 仅手动")
            ui.waitUntil(5000) { plan.minutes(c) == 0 }
            expectRss("仅手动")
            assertFalse(plan.rssOption(c, "background"))
            assertFalse(plan.rssOption(c, "grab"))
        } finally {
            plan.setRss(c, before, background, grab)
        }
    }
    @Test fun clockDialAndWeekdaySelectionRoundTrip() {
        val plan = RefreshPlan.RSS
        val original = plan.clock(c)
        val bg = plan.detached(c)
        val grab = plan.rssOption(c,"grab")
        try {
            plan.setRss(c, 30, false, false)
            setting("刷新与提醒")
            tap("订阅维护")
            tap("定时")
            tap("工作日")
            ui.onNodeWithContentDescription("星期五").performClick()
            tap("点按调时")
            see("选择时刻")
            fun dialTime() = ui.onNodeWithTag("clock-dial").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
            assertEquals("09:00", dialTime())
            // The vertical M3 picker places its circular dial in the lower square.
            // A horizontal drag inside the circle avoids the parent's vertical scroll.
            ui.onNodeWithTag("clock-dial").performTouchInput {
                val y = height - width * .5f
                swipe(androidx.compose.ui.geometry.Offset(width * .12f,y),
                    androidx.compose.ui.geometry.Offset(width * .89f,y), 480)
            }
            ui.waitUntil(5_000) { dialTime() != "09:00" }
            ui.onNodeWithTag("dial-cancel").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("clock-dial").fetchSemanticsNodes().isEmpty() }
            tap("点按调时")
            see("选择时刻")
            assertEquals("09:00", dialTime())
            tap("键盘输入")
            see("拖动表盘")
            tap("拖动表盘")
            tap("使用此时刻")
            tap("保存 · 每周一、二、三、四 09:00")
            ui.waitUntil(5_000) { plan.clock(c).fixed }
            assertEquals(15,plan.clock(c).days)
            assertEquals(540,plan.clock(c).at)
            assertTrue("A new weekday plan must also run without a widget", plan.detached(c))
            assertTrue(plan.installed(c))
            assertFalse(plan.rssOption(c,"grab"))
        } finally { plan.save(c, original, bg, grab) }
    }


    @Test fun anotherCardCanBeStartedWithoutEditingTheFirstOne() {
        val host = AppWidgetHost(c, 4093)
        val id = host.allocateAppWidgetId()
        val manager = AppWidgetManager.getInstance(c)
        val provider = ShelfCards.provider(c, Part.READER)
        try {
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, provider))
            BookWidgets.save(c, id, ReadingFace(2))
            setting("桌面小组件")
            see("1 张已添加", partial = true)
            tap("已在桌面")
            see("管理桌面卡片")
            ui.onNodeWithContentDescription("新增小组件").performClick()
            see("新增小组件")
            val addReading = hasText(Part.READER.title) and hasText("添加") and hasClickAction()
            ui.onNode(addReading).performClick()
            see("添加阅读卡")
            ui.onNodeWithText("添加到桌面").assertIsEnabled()
            ui.onNodeWithText("保存这张卡").assertDoesNotExist()
            // Stop before asking the launcher to pin. Verify the original ID
            // and the existing weekly reading face survive cancelling the new one.
            ui.onNodeWithContentDescription("关闭面板").performClick()
            see("管理桌面卡片")
            assertEquals(listOf(id), manager.getAppWidgetIds(provider).toList())
            assertEquals(2, BookWidgets.face(c, id).kind)
        } finally {
            BookWidgets.forget(c, id)
            host.deleteAppWidgetId(id)
            host.deleteHost()
        }
    }
}
