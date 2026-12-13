package site.litzs.pulse

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme
import site.litzs.pulse.widget.*

/** Capture actual Compose screens using the test fixtures, never a real phone profile. */
class GalleryTest {
    @get:Rule val ui=createComposeRule()
    private val c=InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun renderGallery(){
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("gallery")=="1")
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val output=File(c.getExternalFilesDir(null),"gallery").apply{mkdirs()}
        val repo=SettingsRepository(c)
        val state=runBlocking {
            TrafficStore.load(c)
            val book=sample(c)
            ReaderStore.rememberAt(c,book,1,0,percent=32)
            repo.current()
        }
        check(state.fleet?.linked?.size==2)
        val status=PulseUi(fresh=true,index=PulseService.cachedFeeds(c))
        val images=linkedMapOf("home" to Destination.HOME,"devices" to Destination.DEVICES,
            "library" to Destination.LIBRARY,"widgets" to Destination.WIDGETS,"settings" to Destination.SETTINGS,
            "feeds" to Destination.RSS,"books" to Destination.BOOKS,"traffic" to Destination.TRAFFIC)
        var target by mutableStateOf(Destination.HOME)
        ui.setContent {
            ChajianTheme {
                key(target) {
                    Column(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.systemBars)) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (target) {
                                Destination.HOME, Destination.LIBRARY -> Workspace(state,status,{},target==Destination.LIBRARY)
                                Destination.DEVICES -> Monitors(state,status,{},{})
                                Destination.RSS -> FeedsScreen(state.pairing,status,0,{},{},{},{})
                                Destination.WIDGETS -> WidgetLibrary(state,{},{_,_,_->},0,{})
                                Destination.BOOKS -> Bookshelf{}
                                Destination.SETTINGS -> PreferencesDesk{}
                                Destination.TRAFFIC -> TrafficDesk(active=false)
                                else -> Unit
                            }
                        }
                        if(target in LocalDock.current) Dock(target){}
                    }
                }
            }
        }
        for((name,screen) in images){
            ui.runOnIdle{target=screen}
            ui.waitForIdle()
            android.os.SystemClock.sleep(440)
            val bmp=checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try { File(output,"$name.png").outputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it)} }
            finally { bmp.recycle() }
        }
    }
}
