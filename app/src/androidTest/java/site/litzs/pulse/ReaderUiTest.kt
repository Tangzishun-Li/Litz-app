package site.litzs.pulse

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class ReaderUiTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()
    private val c = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun guard() {
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
                Build.HARDWARE in listOf("goldfish", "ranchu")
        )
    }

    private fun visible(matcher: SemanticsMatcher) {
        ui.waitUntil(timeoutMillis = 11000) {
            ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun open() {
        ui.setContent { ChajianTheme { Box(Modifier.fillMaxSize()) { ReadingRoom({}) } } }
    }

    @Test fun processPanelOnlySamplesOnOpenOrManualRequest() {
        var calls=0
        val data = HostCosts(1700000000,false,2,0,283,listOf(ProgramCost("Archive",3.2,1400000,1),
            ProgramCost("Audio",9.9,880000,2)))
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize()) {
                    val open=androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    ProcessCard { open.value=true }
                    if (open.value) ProcessDesk("测试服务",{ calls++;data }) { open.value=false }
                }
            }
        }
        ui.waitForIdle()
        assertEquals(0,calls)
        ui.onNodeWithText("查看占用").performClick()
        visible(hasText("Archive"))
        ui.onNodeWithText("CPU").performClick()
        ui.waitForIdle()
        assertEquals(1,calls)
        ui.onNodeWithText("再取一次").performClick()
        ui.waitForIdle()
        assertEquals(2,calls)
    }

    @Test
    fun pdfToolbarSearchVisitSecondPageAndExtract() {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 35)
        val f = File(c.cacheDir, "画室日记.pdf")
        val pdf = PdfDocument()
        try {
            for ((i, name) in listOf("Seaside", "Pine", "Lake").withIndex()) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(460, 650, i + 1).create())
                val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.rgb(40, 86, 74)
                        textSize = 33f
                    }
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawText(name, 36f, 65f, paint)
                pdf.finishPage(page)
            }
            f.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        runBlocking {
            ReaderStore.importBook(c, Uri.fromFile(f), f.name, true)
            ReaderStore.rememberAt(
                c,
                ReaderStore.current(c)!!,
                0,
                offset = 0,
                location = "",
                percent = 0,
            )
        }
        open()
        visible(hasText("1 / 3"))
        ui.waitForIdle()
        Thread.sleep(500)
        ui.onRoot().performTouchInput { click() }
        visible(hasContentDescription("书内搜索"))
        ui.onNodeWithContentDescription("书内搜索").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("Pine")
        ui.onNodeWithText("查找").performClick()
        visible(hasText("找到 1 页"))
        ui.onNodeWithText("第 2 页").performClick()
        visible(hasText("2 / 3"))
        ui.waitForIdle()
        ui.onRoot().performTouchInput { click() }
        visible(hasText("更多"))
        ui.onNodeWithText("笔记").assertDoesNotExist()
        ui.onNodeWithText("自动翻页").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithText("更多").performClick()
        ui.onNodeWithText("书签与笔记").performScrollTo().assertHasClickAction().performClick()
        visible(hasText("查笔记与摘录"))
        ui.onNodeWithText("导出").assertExists()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.onNodeWithText("更多").performClick()
        ui.onNodeWithText("提取本页文字").performScrollTo().performClick()
        visible(hasText("Pine", substring = true))
        ui.onNodeWithText("摘录本页").performClick()
        visible(hasText("读书笔记"))
        ui.onNodeWithText("保存").performClick()
        assertTrue(
            Notebook.all(c, runBlocking { ReaderStore.current(c)!! }).any {
                it.text == "Pine" && it.point.section == 1
            }
        )
    }
}
