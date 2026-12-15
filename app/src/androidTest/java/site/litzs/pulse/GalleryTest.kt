package site.litzs.pulse

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme
import site.litzs.pulse.reader.RuleStore
import site.litzs.pulse.reader.Sources
import site.litzs.pulse.reader.ReadingSource
import io.legado.app.data.entities.RuleSub
import site.litzs.pulse.widget.*

/** Capture actual Compose screens using the test fixtures, never a real phone profile. */
class GalleryTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui=createAndroidComposeRule<ComponentActivity>()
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
        check(RuleStore(c).all.isEmpty() && Sources.list(c).isEmpty())
        val library=listOf("林间书屋","云上书房","南岸文库","白桦书局","午后漫读")
        val groups=listOf("小说,旅行","小说","散文,纪实","散文","漫画")
        val today=java.time.LocalDate.now()
        val read=ReaderStore.prefs(c).edit()
        val play=ActivityTime.music(c).edit()
        listOf(22,12,43,56,17,46,38).forEachIndexed { i,t -> read.putLong("day-"+today.minusDays(6L-i),t*60L) }
        listOf(14,24,21,10,38,34,49).forEachIndexed { i,t -> play.putLong("ms-"+today.minusDays(6L-i),t*60_000L) }
        val bookHours = listOf(5,7,4,8,14)
        val songHours = listOf(8,10,13,7,11)
        read.putString("activity-hour-" + today, List(24) { h ->
            (bookHours.getOrNull(h-8) ?: 0) * 60_000L
        }.joinToString(","))
        play.putString("activity-hour-" + today, List(24) { h ->
            (songHours.getOrNull(h-10) ?: 0) * 60_000L
        }.joinToString(","))
        read.commit()
        play.commit()
        Sources.change(c,library.mapIndexed { i,name ->
            ReadingSource(fixtureBook("https://library-"+(i+1)+".example/",name)
                .put("bookSourceGroup",groups[i]).put("bookSourceType",if (i==4) 2 else 0).put("enabled",i!=2))
        })
        RuleStore(c).insert(*listOf("林间书单","旅行与随笔","世界文学","漫画集","晨间阅读","文字净化").mapIndexed { i,title ->
            RuleSub(2100L+i,name=title,url="https://books.example/set"+i,type=when(i){4->1;5->2;else->0})
        }.toTypedArray())
        val status=PulseUi(fresh=true,index=PulseService.cachedFeeds(c))
        val images=linkedMapOf("home" to Destination.HOME,"devices" to Destination.DEVICES,
            "library" to Destination.LIBRARY,"widgets" to Destination.WIDGETS,"settings" to Destination.SETTINGS,
            "feeds" to Destination.RSS,"books" to Destination.BOOKS,"traffic" to Destination.TRAFFIC)
        val refreshTaps = java.util.concurrent.atomic.AtomicInteger()
        var target by mutableStateOf(Destination.HOME)
        var start by mutableStateOf(false)
        var player by mutableStateOf(false)
        ui.runOnIdle { ui.activity.enableEdgeToEdge(statusBarStyle=SystemBarStyle.light(0,0)) }
        ui.setContent {
            ChajianTheme {
                if (start) StartingPanel()
                else if (player) PlayerRoom(null) { player=false }
                else key(target) {
                    Column(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.systemBars)) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (target) {
                                Destination.HOME, Destination.LIBRARY -> Workspace(state,status,{},target==Destination.LIBRARY)
                                Destination.DEVICES -> Monitors(state,status,{},{ refreshTaps.incrementAndGet() },{})
                                Destination.RSS -> FeedsScreen(state.pairing,status,0,{},{},{},{})
                                Destination.WIDGETS -> WidgetLibrary(state,{},{_,_,_->},0,{})
                                Destination.BOOKS -> Bookshelf{}
                                Destination.SETTINGS -> PreferencesDesk(state){}
                                Destination.TRAFFIC -> TrafficDesk(active=false)
                                else -> Unit
                            }
                        }
                        if(target in LocalDock.current) Dock(target){}
                    }
                }
            }
        }
        fun capture(name:String){
            // The source-management bottom sheet owns its own window and focus.
            if (name=="home") ui.waitUntil(12_000L) {
                ui.activity.hasWindowFocus() && ui.activity.window.decorView.isShown
            }
            ui.waitForIdle()
            // Bright edge-to-edge dialogs must keep the clock and system icons legible.
            val bar = ui.runOnIdle {
                if (name in setOf("time","schedule","player") && Build.VERSION.SDK_INT >= 30)
                    ui.activity.window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0
                else 0
            }
            fun readableStatus(image: Bitmap): Boolean {
                if (bar == 0) return true
                var ink = 0
                for (y in 0 until minOf(bar,image.height) step 2) {
                    for (x in 0 until image.width step 2) {
                        if (android.graphics.Color.luminance(image.getPixel(x,y)) < .23f && ++ink >= 16) return true
                    }
                }
                return false
            }
            // Some emulators still display the system launch surface while Compose is idle.
            repeat(12) {
                android.os.SystemClock.sleep(if(it==0) 850 else 280)
                val bmp=checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                try {
                    val colors=mutableSetOf<Int>()
                    for(y in 1..22) for(x in 1..14) colors+=bmp.getPixel(bmp.width*x/15,bmp.height*y/23)
                    if (colors.size>=6 && readableStatus(bmp)) {
                        File(output,"$name.png").outputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it)}
                        return
                    }
                } finally { bmp.recycle() }
            }
            error("Blank capture or unreadable status bar on $name")
        }
        for((name,screen) in images){
            ui.runOnIdle{target=screen}
            capture(name)
            if (screen == Destination.DEVICES) {
                val plan = RefreshPlan.DEVICES
                val original = plan.clock(c)
                val detached = plan.detached(c)
                try {
                    plan.save(c, Schedule(0), false)
                    ui.waitUntil(5_000) { ui.onAllNodesWithText("仅手动  ·  ",substring=true).fetchSemanticsNodes().isNotEmpty() }
                    ui.onNodeWithContentDescription("刷新设备读数").performClick()
                    ui.waitUntil(5_000) { refreshTaps.get() == 1 }
                    plan.save(c, Schedule(30,priority=Priority.LIVE,seconds=27),false)
                    ui.waitUntil(5_000) { ui.onAllNodesWithText("前台每 27 秒",substring=true).fetchSemanticsNodes().isNotEmpty() }
                    Assert.assertEquals(1,refreshTaps.get())
                } finally {
                    plan.save(c,original,detached)
                }
            }
        }
        ui.runOnIdle { start = true }
        capture("sunrise")
        val track = Track("123456789012345678901234", "潮汐信笺", "十二月的回声", "海边三重奏", "本机", 0, "song", "", "", 0, "", "")
        ui.runOnIdle {
            start = false
            LitzPlayer.publish(c, Deck(songs=listOf(track),position=91_000L, duration=245_000L, buffered=179_000L))
            player = true
        }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("潮汐信笺").fetchSemanticsNodes().isNotEmpty() }
        capture("player")
        ui.runOnIdle { player=false; LitzPlayer.publish(c,Deck()) }
        ui.runOnIdle { target = Destination.HOME }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("时光统计").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("时光统计").performScrollTo().performClick()
        ui.waitForIdle()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("每小时").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("1 小时 27 分").assertExists()
        ui.onNodeWithText("全屏").performClick()
        capture("time")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        ui.waitForIdle()
        // Simulate an unreadable hourly entry, then verify retry without relaunching.
        val prefs = ReaderStore.prefs(c)
        val bucket = "activity-hour-" + today
        val original = checkNotNull(prefs.getString(bucket, null))
        try {
            check(prefs.edit().putInt(bucket, 1).commit())
            ui.onNodeWithText("时光统计").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("重试读取").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            check(prefs.edit().putString(bucket, original).commit())
        }
        ui.onNodeWithText("重试读取").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("每小时").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("1 小时 27 分").assertExists()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.waitForIdle()
        ui.runOnIdle { target = Destination.RSS }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("刷新计划").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("刷新计划").performClick()
        ui.onNodeWithText("定时").performClick()
        ui.onNodeWithText("工作日").performClick()
        ui.onNodeWithText("全屏").performClick()
        capture("schedule")
        ui.onNodeWithText("点按调时").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("clock-dial").fetchSemanticsNodes().isNotEmpty() }
        capture("dial")
        ui.onNodeWithTag("dial-cancel").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("clock-dial").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithContentDescription("返回上一级").performClick()
        ui.waitForIdle()
        ui.runOnIdle{ target=Destination.BOOKS }
        ui.waitUntil(10000){ui.onAllNodesWithText("书源").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("书源").performClick()
        ui.waitForIdle()
        ui.waitUntil(10000){ui.onAllNodesWithText("林间书屋").fetchSemanticsNodes().isNotEmpty()}
        capture("book-sources")
        ui.onNodeWithText("书源订阅").performClick()
        ui.waitUntil(10000){ui.onAllNodesWithText("林间书单").fetchSemanticsNodes().isNotEmpty()}
        capture("book-subscriptions")
    }
}
