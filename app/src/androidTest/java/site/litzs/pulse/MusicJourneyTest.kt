package site.litzs.pulse

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class MusicJourneyTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun waitFor(title: String) {
        ui.waitUntil(12_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }
    private fun tab(i: Int) = ui.onNodeWithTag("music-tab-" + i).performClick()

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
            waitFor("桥与月")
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
        } finally {
            previous.save(c)
            runBlocking { ListeningLibrary.bookmark(c, song, LibraryFacet.ALBUM, false) }
        }
    }
}
