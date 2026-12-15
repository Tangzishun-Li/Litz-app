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

    // Only report aggregate brightness and frame size. No images, credentials or URIs.
    @android.annotation.SuppressLint("NewApi")
    private fun previewInfo():String {
        if(android.os.Build.VERSION.SDK_INT<29)return "legacy"
        fun find(v:android.view.View):androidx.camera.view.PreviewView? {
            if(v is androidx.camera.view.PreviewView)return v
            if(v is android.view.ViewGroup)for(i in 0 until v.childCount) {
                find(v.getChildAt(i))?.let {return it}
            }
            return null
        }
        return ui.runOnIdle {
            val view=android.view.inspector.WindowInspector.getGlobalWindowViews()
                .firstNotNullOfOrNull {find(it)} ?: return@runOnIdle "no view"
            val bitmap=view.bitmap ?: return@runOnIdle "no frame"
            try {
                var dark=0
                var bright=0
                var x0=64;var x1=0;var y0=64;var y1=0
                val area=IntArray(16)
                for (x in 0 until 64)for(y in 0 until 64) {
                    val g=android.graphics.Color.green(bitmap.getPixel(bitmap.width*x/64,bitmap.height*y/64))
                    if(g<64) {
                        dark++;x0=minOf(x0,x);x1=maxOf(x1,x);y0=minOf(y0,y);y1=maxOf(y1,y)
                        area[(x/16)+(y/16)*4]++
                    }
                    if(g>192)bright++
                }
                val found=runCatching { PreviewScan.read(bitmap)!=null }.getOrDefault(false)
                "size="+bitmap.width+"x"+bitmap.height+" dark="+dark+" bright="+bright+
                    " bounds="+listOf(x0,y0,x1,y1)+" distribution="+area.toList()+" qr="+found
            } finally { bitmap.recycle() }
        }
    }

    @Test fun cameraStopsAtReviewAndOnlyAuthenticatesAfterConfirmation() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
            c.checkSelfPermission(android.Manifest.permission.CAMERA))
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
            fun found(tag:String)=ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            fun says(part:String)=ui.onAllNodesWithText(part,substring=true).fetchSemanticsNodes().isNotEmpty()
            try {
                ui.waitUntil(24000) { found("music-scan-save") || says("相机暂时不可用") || says("相机权限未开启") }
            } catch (e:androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Camera timeout. surface="+found("camera-surface")+
                    " pending="+found("camera-waiting")+" rejected="+says("旧版单项码")+
                    " fixture="+previewInfo(),e)
            }
            assertFalse("Camera binding failed",says("相机暂时不可用"))
            assertFalse("Camera grant missing",says("相机权限未开启"))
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
