package site.litzs.pulse

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.PreviewDesk
import site.litzs.pulse.ui.theme.ChajianTheme

class PreviewDeskTest {
    @get:Rule val ui = createComposeRule()

    @Test fun onlyExplicitConfirmationCanChooseAValidSibling() {
        val builds = PreviewChannel.entries.filterNot { it == PreviewChannel.INTEGRATED }.map {
            Release("5.2.4-" + it.suffix, "https://example.invalid", "0".repeat(64), 1234)
        }
        val installed = mutableStateOf("5.2.4-music")
        val catalog = mutableStateOf(PreviewStatus(builds, queried = true))
        var picked: Release? = null
        ui.setContent {
            ChajianTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PreviewDesk(installed.value, catalog.value, false, {}, { picked = it })
                }
            }
        }
        fun item(name: String) = ui.onNodeWithTag("preview-" + name)
        item("music").assertIsNotEnabled()
        item("reader").performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertNull(picked) }
        item("rss").performScrollTo().performClick()
        ui.onNodeWithText("下载并校验").performClick()
        ui.runOnIdle {
            assertEquals(builds.last(), picked)
            catalog.value = catalog.value.copy(unavailable = true)
        }
        item("interests").assertIsNotEnabled()
        ui.runOnIdle {
            installed.value = "5.3.0"
            catalog.value = catalog.value.copy(unavailable = false)
        }
        for (build in builds) item(requireNotNull(build.channel).suffix).assertIsNotEnabled()
    }
}
