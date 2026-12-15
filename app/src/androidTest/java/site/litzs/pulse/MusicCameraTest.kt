package site.litzs.pulse

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

/** The hosted emulator's rear camera receives an offline, synthetic configuration. */
class MusicCameraTest {
    @get:Rule val ui = createComposeRule()

    @Test fun cameraStopsAtReviewAndOnlyAuthenticatesAfterConfirmation() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val calls=AtomicInteger(0)
        val connected=AtomicReference<NasProfile>()
        PlaybackTransport.fixture=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            check(req.url.host=="relay.invalid" && req.url.encodedPath=="/rest/ping.view")
            check(req.method=="POST" && req.url.query==null && req.header("X-Litz-Gate")=="g".repeat(48))
            calls.incrementAndGet()
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body("""{"subsonic-response":{"status":"ok","serverVersion":"offline"}}""".toResponseBody()).build()
        }.build()
        try {
            ui.setContent { ChajianTheme { MusicSetupButton { connected.set(it) } } }
            ui.onNodeWithText("扫码连接飞牛").performClick()
            ui.waitUntil(24000) { ui.onAllNodesWithTag("music-scan-save").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("camera-surface").assertDoesNotExist()
            ui.onNodeWithText("https://relay.invalid").assertExists()
            ui.onNodeWithText("offline-camera-fixture",substring=true).assertDoesNotExist()
            assertEquals(0,calls.get())
            ui.onNodeWithTag("music-scan-save").performClick()
            ui.waitUntil(8000){ connected.get()!=null }
            assertEquals(1,calls.get())
            assertEquals(NasRoute.RELAY,connected.get().mode)
            assertEquals("demo",NasAccess.read(c,NasRoute.RELAY)?.account)
        } finally {
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.RELAY)
        }
    }
}
