package site.litzs.pulse

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import okhttp3.ResponseBody.Companion.toResponseBody
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.FlagBatch
import site.litzs.pulse.rss.ReaderRemote
import site.litzs.pulse.rss.ReaderSession
import site.litzs.pulse.rss.readerDatabase
import site.litzs.pulse.rss.readerScope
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
    private fun ownedScreens(output: File, capture: (String) -> Unit) {
        val data = runBlocking { seedOwnedTraffic(c) }
        try {
            ui.waitUntil(12_000) {
                ui.onAllNodesWithContentDescription("配置自有节点桌面卡").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("海岸一号").assertIsDisplayed()
            ui.onNodeWithText("林间二号").assertIsDisplayed()
            capture("owned-nodes")
            ui.onNodeWithText("海岸一号").performClick()
            ui.onNodeWithText("本月上行", substring = true).assertIsDisplayed()
            capture("owned-details")
            ui.onNodeWithContentDescription("配置自有节点桌面卡").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("交换节点顺序").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("交换节点顺序").performScrollTo().performClick()
            val reversed = listOf("grove", "coast")
            val tick = System.currentTimeMillis() / 1000
            val expected = OwnedCards.face(data, reversed, tick).description
            ui.onNodeWithContentDescription(expected).performScrollTo().assertIsDisplayed()
            capture("owned-editor")
            ui.onNodeWithText("取消").performClick()
            ui.waitForIdle()
            val normal = OwnedCards.face(data, emptyList(), tick)
            val stale = normal.copy(rows = listOf(data.nodes[0], data.nodes[1].copy(at = tick - 301)))
            check(stale.description.contains("林间二号，等待新采样"))
            check(stale.description.contains("上行 " + volume(data.nodes[0].upload)))
            fun render(name: String, face: OwnedFace, width: Float, height: Float) {
                val bmp = Board.render(c, width, height, 520000) { owned(face) }
                File(output, name + ".png").outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                bmp.recycle()
            }
            render("owned-widget", normal, 320f, 144f)
            render("owned-compact", normal, 176f, 88f)
            render("owned-partial", stale, 320f, 144f)
            render("owned-disabled", OwnedCards.face(data, reversed, tick, false), 320f, 144f)
        } finally {
            runBlocking { OwnedTraffic.stop(c, forget = true) }
        }
    }

    private fun awaitHome() {
        ui.waitUntil(15_000L) {
            ui.onAllNodesWithTag("home-cover", useUnmergedTree = true).fetchSemanticsNodes().size >= 1 &&
                ui.onAllNodesWithTag("home-avatar", useUnmergedTree = true).fetchSemanticsNodes().size >= 1
        }
        ui.onNodeWithTag("home-music").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithTag("home-book").assertIsDisplayed().assertHasClickAction().assertTextContains("继续看")
        ui.onNodeWithTag("home-book-action").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithTag("home-date").assertIsDisplayed()
        ui.onNodeWithContentDescription("打开设置").assertDoesNotExist()
        ui.onNodeWithTag("home-radar").assertIsDisplayed()
        ui.onNodeWithTag("home-digest").assertIsDisplayed()
        ui.onNodeWithTag("home-radar-0").assertTextContains("今天晚间").assertHasClickAction()
        ui.onNodeWithTag("home-radar-1").assertTextContains("今天午间").assertHasClickAction()
        ui.onNodeWithTag("home-digest-0").assertTextContains("今天").assertHasClickAction()
        ui.onNodeWithTag("home-digest-1").assertTextContains("昨天").assertHasClickAction()
        ui.onNodeWithText("从清晨到黄昏", substring = true).assertDoesNotExist()
        listOf("工作台", "最新文章", "未读", "已星标", "主机负载", "台在线", "尚未开启").forEach {
            ui.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
    }

    private fun awaitExpandedStories() {
        ui.waitUntil(15_000L) {
            ui.onAllNodesWithTag("home-cover", useUnmergedTree = true).fetchSemanticsNodes().size == 4 &&
                ui.onAllNodesWithTag("home-avatar", useUnmergedTree = true).fetchSemanticsNodes().size == 5
        }
        ui.onAllNodesWithTag("home-follow-Bilibili").assertCountEquals(3)
        ui.onAllNodesWithTag("home-follow-YouTube").assertCountEquals(2)
        ui.onNodeWithTag("home-follow-Repository").assertHasClickAction()
        ui.onAllNodesWithTag("home-avatar", useUnmergedTree = true).assertCountEquals(5)
        ui.onAllNodesWithTag("home-cover", useUnmergedTree = true).assertCountEquals(4)
    }

    @Test fun renderGallery(){
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("gallery")=="1")
        // Only the development job supplies this argument. The workspace suite
        // still walks the entire gallery and checks all interactions below.
        val preview = InstrumentationRegistry.getArguments().getString("preview")
        check(preview == null || preview in setOf("preview-workspace", "preview-music", "preview-all", "preview-details", "preview-hosts"))
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val output=File(c.getExternalFilesDir(null),"gallery").apply{mkdirs()}
        val repo=SettingsRepository(c)
        val state=runBlocking {
            TrafficStore.load(c)
            val book=sample(c)
            // Synthetic editions with different jacket palettes. No private titles, files or accounts.
            val titles=listOf("暗礁以北","林中车站","松风记","月光的刻度","晚潮","空港手札","拾光集","远山来信","慢船到春天")
            val authors=listOf("林晚","陆行之","宋野","南桥","闻秋","徐知","顾时","卫川","陈舟")
            titles.forEachIndexed {i,name->
                val f=File(c.cacheDir,"volume-$i.txt")
                f.writeText((1..12).joinToString("\n"){"第$it 章  $name\n清晨，阳光沿着山脊慢慢升起。"})
                ReaderStore.importBook(c,android.net.Uri.fromFile(f),"$name.txt")
                val item=checkNotNull(ReaderStore.current(c))
                ReaderStore.write(c,item.copy(title=name,author=authors[i]))
                ReaderStore.prefs(c).edit().putLong(item.id+"at",1_700_000_000L-300*i)
                    .putLong(item.id+"opened",1_700_000_000L-300*i)
                    .putInt(item.id+"page",(i*5)%item.pages.size)
                    .putInt(item.id+"percent",listOf(71,26,39,16,96,54,85,20,9)[i])
                    .putInt(item.id+"plate",listOf(6,10,4,23,17,22,9,3,11)[i])
                    .putString(item.id+"shelf",if(i%2==0)"旅行" else "随笔").apply()
            }
            ReaderStore.rememberAt(c,book,1,0,percent=32,opened=true)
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
        val sites=Sources.list(c)
        RuleStore(c).edit { root->
            listOf(listOf(0,1),listOf(0,2,3),listOf(1,2),listOf(4)).forEachIndexed {i,indices->
                root.put("sync-"+(2100L+i),org.json.JSONObject()
                    .put("members",org.json.JSONArray(indices.map {sites[it].id})))
            }
        }
        val status=PulseUi(fresh=true,index=PulseService.cachedFeeds(c))
        val homeTarget = java.util.concurrent.atomic.AtomicReference<HomeUpdateTarget?>()
        val homeState = state.copy(reminders = listOf(Reminder("garden", "给阳台的植物浇水", "18:30"),
            Reminder("walk", "沿河散步", "20:00")))
        val rssAccount = readerScope("gallery", "synthetic", java.util.UUID.randomUUID().toString())
        lateinit var rssSession: ReaderSession
        val images=linkedMapOf("home" to Destination.HOME,"devices" to Destination.DEVICES,
            "library" to Destination.LIBRARY,"widgets" to Destination.WIDGETS,"settings" to Destination.SETTINGS,
            "feeds" to Destination.RSS,"books" to Destination.BOOKS,"interests" to Destination.INTERESTS,
            "traffic" to Destination.TRAFFIC,
            "previews" to Destination.UPDATES)
        val previewRows = PreviewStatus(PreviewChannel.entries.mapIndexed { i, channel ->
            Release("5.2.4-" + channel.suffix, "https://example.invalid", "0".repeat(64), 41100000L + i * 123410L)
        }, queried = true)
        val refreshTaps = java.util.concurrent.atomic.AtomicInteger()
        var target by mutableStateOf(Destination.HOME)
        var start by mutableStateOf(false)
        val musicWindow = MusicWindow()
        var narrowMusic by mutableStateOf(false)
        var extra by mutableStateOf(0)
        var demos by mutableStateOf(emptyList<Track>())
        ui.runOnIdle { ui.activity.enableEdgeToEdge(statusBarStyle=SystemBarStyle.light(0,0)) }
        ui.setContent {
            ChajianTheme {
                if (extra < 0) key(extra) {
                    Box(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.systemBars)) {
                        when (extra) {
                            -1 -> SchedulePreferences()
                            -2 -> OpsPreview542(backups = false)
                            -3 -> OpsPreview542(backups = true)
                            -4 -> WidgetsPreview542()
                            -5 -> DiscoveryPreview542(feedback = false)
                            -6 -> {
                                val client = remember { previewFavorites542() }
                                MusicDesk(state, active = false, account = client)
                            }
                            -7 -> PlayerRoom(null, 0) {}
                            else -> error("Unknown preview")
                        }
                    }
                }
                else if(extra==1) LabelStudio {}
                else if(extra==2) {
                    val deck=LitzPlayer.state.value
                    val parts=LyricTimeline.parse("[00:01]有一只小小的白船\n[00:02]绕过长满青草的岛屿")
                    Column(Modifier.fillMaxSize().background(Paper).systemBarsPadding().padding(22.dp),
                        verticalArrangement=Arrangement.spacedBy(21.dp)) {
                        Strong("桌面音乐",26)
                        for(style in RecordStyle.entries) {
                            Small(style.label+"  ·  4 × 2",Tide)
                            androidx.compose.ui.viewinterop.AndroidView(
                                factory={ app ->RecordCards.content(app,style,0,340,deck,parts,0,null).apply(app,android.widget.FrameLayout(app)) },
                                modifier=Modifier.fillMaxWidth().height(151.dp))
                        }
                        Small("随身听  ·  4 × 1",Tide)
                        androidx.compose.ui.viewinterop.AndroidView(
                            factory={ app->PlaybackCard.view(app,deck,340).apply(app,android.widget.FrameLayout(app)) },
                            modifier=Modifier.fillMaxWidth().height(76.dp))
                    }
                }
                else if(extra==3) NasListening({}) {_,_->}
                else if(extra==4) OfflinePanel(demos){}
                else if(extra==5) {
                    val now = remember { System.currentTimeMillis() / 1000 }
                    val received = remember { android.os.SystemClock.elapsedRealtime() }
                    Box(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.systemBars).testTag("b5-device-detail-page")) {
                        DeviceDetail(
                            SettingsState(
                                fleet = Fleet.parse(
                                    """{"now":$now,"nodes":{"seoul":{"seen":$now,"online":true,"cpu":37.5,"memory":62,"disk":48,"cores":8,"memory_gb":16,"disk_gb":512,"uptime":123456,"rx":1024,"tx":2048}}}"""
                                ).copy(receivedElapsed = received),
                                loaded = true,
                                serverLabels = mapOf("seoul" to "合成首尔节点"),
                            ),
                            "seoul",
                            {},
                            PulseUi(),
                        )
                    }
                }
                else if(extra==6) {
                    key("b5-playback-home") {
                        CompositionLocalProvider(LocalMusicWindow provides musicWindow) {
                            // Match MainActivity: the dock owns the bottom inset, below the player.
                            Column(Modifier.fillMaxSize().background(Paper)) {
                                GlobalPlayback(
                                    musicWindow, root = true, modifier = Modifier.weight(1f), musicPage = false,
                                ) {
                                    Box(
                                        Modifier.fillMaxSize().testTag("b5-playback-home")
                                            .windowInsetsPadding(WindowInsets.systemBars.only(
                                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                                    ) {
                                        Workspace(state, status, {}, false)
                                    }
                                }
                                Box(Modifier.fillMaxWidth().navigationBarsPadding().testTag("b5-playback-dock")) {
                                    Dock(Destination.HOME) {}
                                }
                            }
                        }
                    }
                }
                else if(extra==7) {
                    Box(
                        Modifier.fillMaxSize().background(Paper)
                            .windowInsetsPadding(WindowInsets.systemBars)
                            .testTag("b5-rss-list-page"),
                    ) {
                        ReaderInbox(rssSession, "合成阅读", back = null, embedded = true, resume = false,
                            syncFirst = false, consumed = {}, accounts = {})
                    }
                }
                else if (start) StartingPanel()
                else key(target) {
                    Column(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.systemBars)) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (target) {
                                Destination.HOME -> Workspace(homeState, status, {}, onUpdate = homeTarget::set)
                                Destination.LIBRARY -> Workspace(state, status, {}, true)
                                Destination.INTERESTS -> site.litzs.pulse.interests.InterestDesk(true, null, {})
                                Destination.DEVICES -> Monitors(state,status,{},{ refreshTaps.incrementAndGet() },{})
                                Destination.RSS -> FeedsScreen(state.pairing,status,0,{},{},{},{})
                                Destination.WIDGETS -> WidgetLibrary(state,{},{_,_,_->},0,{})
                                Destination.BOOKS -> Bookshelf{}
                                Destination.MUSIC -> BoxWithConstraints(Modifier.fillMaxSize()) {
                                    val metrics = if (narrowMusic) Density(constraints.maxWidth / 320f, 1.45f)
                                        else LocalDensity.current
                                    key(narrowMusic) {
                                        CompositionLocalProvider(LocalDensity provides metrics, LocalMusicWindow provides musicWindow) {
                                            GlobalPlayback(musicWindow, root = true, musicPage = true) {
                                                MusicDesk(state,active=false)
                                            }
                                            if (musicWindow.page >= 0) {
                                                PlayerRoom(null, musicWindow.page, musicWindow::close)
                                            }
                                        }
                                    }
                                }
                                Destination.SETTINGS -> PreferencesDesk(state){}
                                Destination.TRAFFIC -> TrafficDesk(active=false)
                                Destination.UPDATES -> UpdatesPage("5.2.4-music", previewRows)
                                else -> Unit
                            }
                        }
                        if(target in LocalDock.current) Dock(target){}
                    }
                }
            }
        }
        val capturedFrameDigests = mutableMapOf<String, String>()
        fun frameDigest(image: Bitmap): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val stepX = maxOf(1, image.width / 48)
            val stepY = maxOf(1, image.height / 80)
            val pixel = java.nio.ByteBuffer.allocate(4)
            for (y in 0 until image.height step stepY) {
                for (x in 0 until image.width step stepX) {
                    pixel.clear()
                    pixel.putInt(image.getPixel(x, y))
                    md.update(pixel.array())
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        fun capture(name:String){
            // The source-management bottom sheet owns its own window and focus.
            if (name=="home" || (name=="music-welcome" && preview=="preview-music")) ui.waitUntil(12_000L) {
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
                    val minimumColors = if (name.startsWith("b5-")) 12 else 6
                    if (colors.size >= minimumColors && readableStatus(bmp)) {
                        val digest = frameDigest(bmp)
                        if (name.startsWith("b5-")) {
                            val duplicate = capturedFrameDigests.entries.firstOrNull { it.value == digest }
                            check(duplicate == null) {
                                "Duplicate frame for $name matches ${duplicate?.key}"
                            }
                        }
                        capturedFrameDigests[name] = digest
                        File(output,"$name.png").outputStream().use {
                            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                                "PNG encode failed for $name"
                            }
                        }
                        return
                    }
                } finally { bmp.recycle() }
            }
            error("Blank capture or unreadable status bar on $name")
        }
        fun waitForFrame(label: String, ready: () -> Boolean) {
            try {
                ui.waitUntil(12_000L) { ready() }
            } catch (timeout: ComposeTimeoutException) {
                throw AssertionError("Preview timeout: " + label, timeout)
            }
        }
        fun readerShot() {
            rssSession = runBlocking {
                ReaderSession(c, GalleryRssRemote(rssAccount)).also {
                    it.sync(rssAccount, null)
                    it.open()
                }
            }
            ui.runOnIdle { extra = 7 }
            waitForFrame("rss-page") { ui.onAllNodesWithTag("b5-rss-list-page").fetchSemanticsNodes().isNotEmpty() }
            waitForFrame("rss-inbox") { ui.onAllNodesWithTag("rss-inbox").fetchSemanticsNodes().isNotEmpty() }
            waitForFrame("rss-article") { ui.onAllNodesWithText(GalleryRssRemote.TITLE).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("b5-rss-list-page").assertIsDisplayed()
            ui.onNodeWithTag("rss-inbox").assertIsDisplayed()
            ui.onNodeWithTag("rss-list-count").assertIsDisplayed().assertTextContains("1 未读 · 1 篇")
            ui.onNodeWithText(GalleryRssRemote.TITLE).assertIsDisplayed()
            ui.onAllNodesWithTag("rss-story-row").assertCountEquals(1)
            ui.onNodeWithText("这里还没有文章").assertDoesNotExist()
            ui.onNodeWithText("从喜欢的来源开始").assertDoesNotExist()
            ui.onNodeWithText("此范围暂时没有更多文章").assertDoesNotExist()
            ui.onNodeWithText("最新文章").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回上页").assertDoesNotExist()
            ui.onNodeWithContentDescription("搜索文章").assertIsDisplayed()
            waitForFrame("rss-alerts") { ui.onAllNodesWithTag("rss-refresh-alerts").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("rss-refresh-alerts").assertIsDisplayed()
            capture("b5-rss-list")
            ui.runOnIdle { extra = 0 }
            ui.waitForIdle()
            rssSession.stop()
            android.database.sqlite.SQLiteDatabase.deleteDatabase(readerDatabase(c, rssAccount))
        }
        fun hostShot() {
            ui.runOnIdle { extra = -2 }
            waitForFrame("host-grid") {
                ui.activity.hasWindowFocus() &&
                    ui.onAllNodesWithTag("ops-summary-card").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("ops-summary-card").assertIsDisplayed()
            ui.onNodeWithText("主机健康").assertIsDisplayed()
            val cards = listOf("seoul", "ca").map { id ->
                val card = ui.onNodeWithTag("ops-host-$id").assertIsDisplayed().getUnclippedBoundsInRoot()
                val bar = ui.onNodeWithTag("ops-disk-bar-$id", useUnmergedTree = true)
                    .assertIsDisplayed().assertHeightIsEqualTo(4.dp).getUnclippedBoundsInRoot()
                check(card.bottom - bar.bottom >= 11.dp) { "Disk bar cut off on $id" }
                card
            }
            check(cards[0].top == cards[1].top && cards[0].bottom == cards[1].bottom)
            capture("ops-overview")
        }
        if (preview == "preview-hosts") {
            hostShot()
            return
        }
        if (preview == "preview-details") {
            fun scene(number: Int) {
                ui.runOnIdle { extra = number }
                ui.waitForIdle()
            }
            fun frame(name: String) {
                println("Preview frame: $name")
                capture(name)
            }
            ui.runOnIdle { target = Destination.LIBRARY }
            waitForFrame("library") { ui.activity.hasWindowFocus() &&
                ui.onAllNodesWithTag("library-list").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("library-service-health").assertIsDisplayed()
            ui.onNodeWithTag("library-video-subscriptions").assertIsDisplayed()
            frame("library")
            readerShot()
            scene(-1)
            ui.onNodeWithText("全局计划").assertIsDisplayed()
            frame("refresh-plan")
            hostShot()
            scene(-3)
            ui.onNodeWithText("备份与留存").assertIsDisplayed()
            ui.onNodeWithText("来源异常 1 台").assertIsDisplayed()
            frame("ops-backup")
            scene(-4)
            ui.onNodeWithTag("widgets-preview-542").assertIsDisplayed()
            ui.onNodeWithText("唱片封面").assertIsDisplayed()
            frame("widgets-live")
            scene(-5)
            waitForFrame("discovery") { ui.onAllNodesWithTag("brief-all-head").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("brief-name").assertTextContains("GitHub 仓库发现").assertIsDisplayed()
            ui.onNodeWithTag("brief-all-head").assertTextContains("全部原刊 17 项", substring = true).assertIsDisplayed()
            ui.onNodeWithTag("brief-title-0").assertTextContains("paperkite/LeafPress", substring = true).assertIsDisplayed()
            frame("discovery")
            scene(-6)
            waitForFrame("heart") { ui.onAllNodesWithTag("cloud-heart").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("cloud-heart").assertTextContains("网易云收藏").performClick()
            waitForFrame("favorite-first-row") { ui.onAllNodesWithText("银色电台").fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(hasText("网易云收藏") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            ui.onNodeWithTag("cloud-tracks").assertIsDisplayed()
            frame("music-favorites")
            scene(0)
            // The phone picker only lists local documents or complete offline copies.
            // Use disposable FileProvider entries for metadata lookup, with no audio playback.
            fun document(n: Int): String {
                val entry = File(c.cacheDir, "install/preview-$n.txt").apply {
                    parentFile!!.mkdirs()
                    writeText("Offline preview metadata $n")
                }
                return androidx.core.content.FileProvider.getUriForFile(c, c.packageName + ".install", entry).toString()
            }
            val demo = Track("123456789012345678901234", "潮汐信笺", "十二月的回声", "海边三重奏",
                "本机", 245, "song", "", "", 0L, "", document(1))
            runBlocking {
                ListeningLibrary.register(c, listOf(demo,
                    demo.copy(key = "8".repeat(24), source = "本机副本", duration = 244, document = document(2)),
                    demo.copy(key = "9".repeat(24), artist = "海边乐队", document = document(3))))
                check(ListeningLibrary.entries(c, MusicView.ALL, demo.name).count { it.track.phoneAudio } == 3)
            }
            ui.runOnIdle {
                LitzPlayer.publish(c, Deck(songs = listOf(demo), position = 91_000L, duration = 245_000L))
            }
            scene(-7)
            ui.onNodeWithTag("player-song-details").assertTextContains(demo.name).performClick()
            waitForFrame("music-details") { ui.onAllNodesWithText("歌曲详情").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("写入位置", substring = true).assertDoesNotExist()
            frame("music-details")
            scene(0)
            scene(-7)
            ui.onNodeWithContentDescription("换源").assertIsDisplayed().performClick()
            waitForFrame("music-candidates") { ui.onAllNodesWithText("可选版本  2").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("续播").assertIsDisplayed()
            ui.onNodeWithText("核对版本").assertIsDisplayed()
            frame("music-candidates")
            return
        }
        for((name,screen) in images){
            if (preview == "preview-music") break
            if (preview != null && name !in setOf("home", "devices", "books", "feeds", "settings")) continue
            ui.runOnIdle{target=screen}
            if (screen == Destination.HOME) {
                val demo = HomeGallery(c)
                val initialDeck = LitzPlayer.state.value
                try {
                    demo.show()
                    val art = c.resources.openRawResource(R.drawable.art_coast).use { ReleaseLookup.store(c, it.readBytes()) }
                    val first = Track("816721478144508331956771", "潮汐信笺", "十二月的回声", "海边三重奏",
                        "本机", 245, "song", "", "", 0, "", pressing = Pressing(art = art))
                    val second = first.copy(key = "816721478144508331956772", name = "小城夜航",
                        album = "夜航", pressing = Pressing())
                    val deck = Deck(songs = listOf(first, second), position = 91_000L, duration = 245_000L)
                    ui.runOnIdle { LitzPlayer.publish(c, deck) }
                    awaitHome()
                    ui.waitUntil(8_000) {
                        ui.onAllNodesWithTag("home-song-art", useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }
                    ui.onNodeWithTag("home-music").assertTextContains(first.name)
                    ui.onNodeWithTag("home-music-action").assertIsDisplayed().assertHasClickAction()
                    ui.onNodeWithContentDescription("首页下一首").assertIsDisplayed()
                    val viewport = ui.onNodeWithTag("home-list").getUnclippedBoundsInRoot()
                    val bottom = ui.onNodeWithTag("home-activity").assertIsDisplayed().getUnclippedBoundsInRoot()
                    Assert.assertTrue("Default overview should fit above the dock", bottom.bottom <= viewport.bottom + 1.dp)
                    ui.onNodeWithTag("home-reminders").assertIsDisplayed()
                    capture(name)
                    // Advance the paused fixture without starting audio or touching a device library.
                    ui.runOnIdle { LitzPlayer.publish(c, deck.at(1)) }
                    ui.onNodeWithTag("home-music").assertTextContains(second.name)
                    ui.onNodeWithTag("home-song-art", useUnmergedTree = true).assertDoesNotExist()
                    ui.onNodeWithTag("home-sleeve-print", useUnmergedTree = true).assertIsDisplayed()
                    for ((tag, article) in listOf("home-radar-1" to "sample-7", "home-radar-0" to "sample-4",
                        "home-digest-1" to "sample-6", "home-digest-0" to "sample-5")) {
                        ui.onNodeWithTag(tag).assertIsDisplayed().performClick()
                        ui.waitUntil(8_000) { (homeTarget.get() as? HomeUpdateTarget.Article)?.entryId == article }
                    }
                    ui.onNodeWithTag("home-show-more").performClick()
                    awaitExpandedStories()
                    ui.onNodeWithTag("home-list").performScrollToNode(hasTestTag("home-following"))
                    ui.onNodeWithTag("home-following").performScrollTo().assertIsDisplayed()
                    capture("home-following")
                    ui.onNodeWithText("雨后的港口").performScrollTo().assertIsDisplayed()
                    ui.onNodeWithTag("home-show-more").performScrollTo().performClick()
                    ui.onNodeWithText("雨后的港口").assertDoesNotExist()
                    ui.onNodeWithTag("home-list").performScrollToNode(hasTestTag("home-reminders"))
                    ui.onNodeWithTag("home-reminders").performScrollTo().assertIsDisplayed()
                    ui.onNodeWithTag("home-reminders-details").performClick()
                    ui.onNodeWithTag("home-reminder-list").performScrollTo().assertIsDisplayed()
                    ui.onNodeWithText("沿河散步").assertIsDisplayed()
                    ui.onNodeWithTag("home-list").performScrollToNode(hasTestTag("home-activity"))
                    ui.onNodeWithTag("home-activity").performScrollTo().assertIsDisplayed()
                    capture("home-reminders")
                } finally {
                    ui.runOnIdle { LitzPlayer.publish(c, initialDeck) }
                    demo.close()
                }
                continue
            }
            if (screen == Destination.INTERESTS) {
                ui.waitUntil(12_000) { ui.onAllNodesWithContentDescription("添加收藏").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag("interests-desk").assertIsDisplayed()
                ui.onNodeWithText("收藏夹").assertDoesNotExist()
                ui.onNodeWithText("GitHub Stars").assertHasClickAction()
                ui.onNodeWithText("按加星时间同步公开项目").assertDoesNotExist()
                ui.onNodeWithText("从 GitHub 星标", substring = true).assertDoesNotExist()
                ui.onNodeWithText("把项目、视频和笔记", substring = true).assertDoesNotExist()
            }
            if (screen == Destination.BOOKS) {
                ui.onNodeWithTag("shelf-header").assertIsDisplayed()
                ui.onNodeWithText("本藏书", substring = true).assertDoesNotExist()
            }
            if (screen == Destination.LIBRARY) {
                ui.onNodeWithContentDescription("模块管理").assertDoesNotExist()
                ui.onNodeWithText("跨平台收藏", substring = true).assertDoesNotExist()
            }
            if (screen == Destination.SETTINGS) ui.onNodeWithText("Litz  ", substring = true).assertDoesNotExist()
            capture(name)
            if (preview != null) continue
            if (screen == Destination.TRAFFIC) ownedScreens(output, ::capture)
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
                    ui.waitUntil(5_000) { ui.onAllNodesWithText("查看时每 27 秒",substring=true).fetchSemanticsNodes().isNotEmpty() }
                    Assert.assertEquals(1,refreshTaps.get())
                } finally {
                    plan.save(c,original,detached)
                }
            }
        }
        if (preview == "preview-workspace") return
        ui.runOnIdle { start = true }
        capture("sunrise")
        ui.runOnIdle { start=false; target=Destination.MUSIC }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("cloud-heart").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("cloud-heart").assertTextContains("网易云收藏").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithText("在线收藏").assertDoesNotExist()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("在线发现与榜单").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("最近常听").assertDoesNotExist()
        capture("music-welcome")
        ui.onNodeWithText("在线发现与榜单").assertIsDisplayed().performClick()
        ui.onNodeWithText("在线发现").assertIsDisplayed()
        ui.onNodeWithText("榜单").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithContentDescription("返回音乐首页").performClick()
        ui.onNodeWithContentDescription("整理与任务").performClick()
        ui.onNodeWithText("导入与空间").assertIsDisplayed()
        ui.onNodeWithText("飞牛播放").assertHasClickAction()
        capture("music-manage")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.runOnIdle { start=true }
        val lyrics=File(c.cacheDir,"install/gallery.lrc").apply {
            parentFile!!.mkdirs()
            writeText(listOf("潮水写下一行字","搁浅在灯塔的影子里","我沿着弯曲的堤岸","听昨夜的风慢慢停","有一只小小的白船",
                "绕过长满青草的岛屿","你说海的那一边","也是这样明亮的清晨","信纸折成一只飞鸟","越过一片蓝色的屋顶","落在你的窗前")
                .mapIndexed { i,line->
                    val sec=(i+3)*4
                    val stamp="[01:$sec.00]"
                    val main=line.mapIndexed { k,letter->
                        val ms=k*450
                        "<01:"+ (sec+ms/1000) + "."+(ms%1000).toString().padStart(3,'0')+">"+letter
                    }.joinToString("")
                    val sub=listOf("The tide writes a line","Stranded in the light","Along the winding shore",
                        "Yesterday's wind falls silent","A little white boat","Around a grassy island",
                        "Across the water","The same bright morning","Folded paper wings","Over blue roofs","Outside your window")[i]
                    stamp+main+"\n"+stamp+sub
                }.joinToString("\n"))
        }
        val path=androidx.core.content.FileProvider.getUriForFile(c,c.packageName+".install",lyrics).toString()
        val track = Track("123456789012345678901234", "潮汐信笺", "十二月的回声", "海边三重奏", "本机", 245, "song", "", "", 0, "", path)
        val songs=listOf(track)+listOf("小城夜航","白昼漫游","山海明信片","无声的河","雨前慢车").mapIndexed {i,s->
            track.copy(key=(i+44).toString().padStart(24,'0'),name=s,artist=listOf("暮野","南山","阿野","水岸","春日乐队")[i],
                album=s,duration=191+i*13)
        }
        runBlocking {
            ListeningLibrary.register(c,songs,mapOf(track.key to path))
            ListeningLibrary.save(c,"潮间带",songs)
            val pinned=ListeningLibrary.save(c,"夜航电台",songs.reversed().take(4))
            ListeningLibrary.pin(c,pinned)
            ListeningLibrary.save(c,"午后散步",songs.drop(2))
            ListeningLibrary.save(c,"松间来信",songs.drop(4))
            ListeningLibrary.save(c,"春日来临",songs.drop(1))
            songs.take(4).forEach { t ->
                ListeningLibrary.like(c,t,true)
                ListeningLibrary.bookmark(c,t,LibraryFacet.ALBUM,true)
                ListeningLibrary.bookmark(c,t,LibraryFacet.ARTIST,true)
            }
            songs.forEachIndexed {i,t->ListeningLibrary.record(c,t,22500,System.currentTimeMillis()-i*5000)}
        }
        ui.runOnIdle {
            start=false
            target=Destination.MUSIC
            LitzPlayer.publish(c, Deck(songs=songs,position=91_000L, duration=245_000L, buffered=179_000L))
        }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("music-home-mixes").fetchSemanticsNodes().isNotEmpty() }
        val homePlaylists = ui.onNodeWithTag("music-home-mixes")
        homePlaylists.performScrollToNode(hasText("潮间带"))
        ui.waitUntil(10_000) {ui.onAllNodesWithText("潮间带").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("潮间带").assertIsDisplayed()
        homePlaylists.performScrollToIndex(0)
        ui.onNodeWithText("夜航电台").assertIsDisplayed()
        ui.onNodeWithTag("player-strip-meta", useUnmergedTree = true).assertIsDisplayed()
        capture("music")
        ui.runOnIdle { extra = 6 }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("b5-playback-home").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("music-strip").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("b5-playback-home").assertIsDisplayed()
        ui.onNodeWithTag("music-home-mixes").assertDoesNotExist()
        ui.onNodeWithTag("music-strip", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("player-strip-meta", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("player-strip-progress", useUnmergedTree = true).assertIsDisplayed()
        ui.onNode(
            hasText("潮汐信笺") and hasAnyAncestor(hasTestTag("music-strip")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        val playerBounds = ui.onNodeWithTag("music-strip", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val dockBounds = ui.onNodeWithTag("b5-playback-dock").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        Assert.assertTrue("Playback strip overlaps bottom dock", playerBounds.bottom <= dockBounds.top + 1f)
        val playingDemo = HomeGallery(c)
        try {
            playingDemo.show()
            awaitHome()
            ui.onNodeWithTag("home-music-action").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithContentDescription("首页上一首").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithContentDescription("首页下一首").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithTag("home-music").assertTextContains("潮汐信笺")
            capture("b5-playback-bar")
            ui.onNodeWithTag("home-show-more").performScrollTo().performClick()
            awaitExpandedStories()
            ui.onNodeWithTag("home-show-more").performScrollTo().performClick()
        } finally {
            playingDemo.close()
        }
        ui.runOnIdle { extra = 0 }
        ui.runOnIdle { musicWindow.hide() }
        ui.waitUntil(8_000) { ui.onAllNodesWithTag("music-strip").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("music-reveal").assertIsDisplayed()
        capture("music-floating-handle")
        ui.onNodeWithTag("music-reveal").performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithTag("music-strip").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { narrowMusic=true }
        capture("music-narrow")
        ui.runOnIdle { narrowMusic=false }
        ui.onNodeWithTag("music-tab-1").performClick()
        ui.onNodeWithText("单曲").assertExists()
        ui.waitUntil(10_000) {ui.onAllNodesWithTag("music-results").fetchSemanticsNodes().isNotEmpty()}
        capture("catalog")
        ui.onNodeWithText("专辑").performClick()
        ui.waitUntil(10_000) {ui.onAllNodesWithText("海边三重奏").fetchSemanticsNodes().isNotEmpty()}
        capture("albums")
        ui.onNodeWithTag("music-tab-2").performClick()
        // Wait for the paired default before selecting Phone. Only search the local fixtures.
        ui.waitUntil(10_000) {
            ui.onAllNodes(hasContentDescription("在全部搜索") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("手机").assertIsDisplayed().performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodes(hasContentDescription("在手机搜索") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("music-finder-query").performTextInput("潮汐")
        ui.onNodeWithContentDescription("在手机搜索").performClick()
        ui.waitUntil(10_000) {ui.onAllNodesWithText("潮汐信笺").fetchSemanticsNodes().size>=2}
        capture("music-search")
        ui.onNodeWithTag("music-tab-0").performClick()
        ui.onNodeWithTag("open-player").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("player-cover").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("潮汐信笺").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("player-song-details").assertTextContains(track.name).assertIsDisplayed()
        fun assertLegacyLikeHidden() {
            Assert.assertTrue(runBlocking { ListeningLibrary.lookup(c, track.key)?.liked == true })
            listOf("喜欢", "取消喜欢", "去网易云收藏", "已在网易云收藏").forEach {
                ui.onNodeWithContentDescription(it).assertDoesNotExist()
            }
        }
        assertLegacyLikeHidden()
        capture("player")
        if (preview != null) return
        val paused = LitzPlayer.state.value
        // Exercise the bitmap path, not only the turntable shown when no cover exists.
        val sleeve = Bitmap.createBitmap(600,600,Bitmap.Config.ARGB_8888)
        val hash = try {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            with(android.graphics.Canvas(sleeve)) {
                drawColor(0xff25445c.toInt())
                paint.color = 0xfff7b879.toInt()
                drawCircle(395f,230f,164f,paint)
                repeat(15) { i ->
                    paint.color = if (i%2==0) 0xffefdfbf.toInt() else 0xff418d8c.toInt()
                    drawCircle(140f+3f*i,760f,430f-19f*i,paint)
                }
            }
            val out = java.io.ByteArrayOutputStream()
            check(sleeve.compress(Bitmap.CompressFormat.PNG,100,out))
            ReleaseLookup.store(c,out.toByteArray())
        } finally { sleeve.recycle() }
        val jacket = track.copy(name="沿着灯塔的海岸线走到日落以后", pressing=Pressing(art=hash))
        ui.runOnIdle { LitzPlayer.publish(c,paused.copy(songs=listOf(jacket)+songs.drop(1))) }
        ui.onNode(hasTestTag("player-song-details") and hasText(jacket.name)).assertIsDisplayed()
        assertLegacyLikeHidden()
        capture("music-art")
        ui.runOnIdle {
            LitzPlayer.publish(c, paused.copy(failure=PlaybackIssue.NETWORK, seekable=false, error="网络连接中断，已为你保留进度"))
        }
        ui.onNodeWithText("从 1:31 重试").assertIsDisplayed()
        ui.onNodeWithText("当前音频不支持定位").assertDoesNotExist()
        capture("music-interrupted")
        ui.onNodeWithText("找其他版本").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("这里暂时没有其他版本").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("当前版本  ·  1:31").assertIsDisplayed()
        ui.onNodeWithText("可选版本  1").assertDoesNotExist()
        capture("music-versions")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.runOnIdle {
            LitzPlayer.publish(c, paused.copy(failure=PlaybackIssue.POSITION, seekable=false, error="无法恢复原位置"))
        }
        ui.onNodeWithText("从头播放").assertIsDisplayed()
        ui.onNodeWithText("找其他版本").assertIsDisplayed()
        capture("music-position")
        val interrupted = LitzPlayer.state.value
        runBlocking {
            ListeningLibrary.register(c, listOf(
                track.copy(key="8".repeat(24), source="本机副本", duration=244),
                track.copy(key="9".repeat(24), artist="海边乐队")
            ))
        }
        ui.onNodeWithText("找其他版本").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("续播").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("可选版本  2").assertIsDisplayed()
        ui.onNodeWithText("核对版本").assertIsDisplayed()
        capture("music-candidates")
        ui.onNodeWithContentDescription("比较版本").performClick()
        ui.onNodeWithText("接续位置  1:31").assertIsDisplayed()
        ui.onNodeWithText("保留位置").assertIsEnabled()
        capture("music-confirm")
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        Assert.assertEquals(interrupted, LitzPlayer.state.value)
        ui.runOnIdle { LitzPlayer.publish(c,paused) }
        ui.onNodeWithContentDescription("查看歌词").performClick()
        ui.waitUntil(10_000){ui.onAllNodesWithTag("lyric-lines").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("A little white boat").assertIsDisplayed()
        capture("lyrics")
        ui.onNodeWithContentDescription("全屏歌词").performClick()
        ui.onNodeWithContentDescription("歌词选项").performClick()
        ui.onNodeWithText("校准歌词").assertIsDisplayed()
        ui.onNodeWithTag("player-actions").assertIsDisplayed()
        capture("lyrics-actions")
        ui.onNodeWithText("歌词与翻译").performClick()
        ui.onNodeWithText("关闭副行").assertIsDisplayed()
        capture("lyrics-translation")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        ui.onNodeWithText("跟唱").performClick()
        ui.waitUntil(8000) {ui.onAllNodesWithText("跟唱").fetchSemanticsNodes().isEmpty()}
        capture("karaoke")
        ui.onNodeWithContentDescription("歌词选项").performClick()
        ui.onNodeWithText("标准模式").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("退出全屏歌词").performClick()
        val queueButton = ui.onNodeWithContentDescription("展开播放队列").assertIsDisplayed()
        Assert.assertTrue(queueButton.fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription].startsWith("6 首"))
        queueButton.performClick()
        ui.waitUntil(10_000){ui.onAllNodesWithText("小城夜航").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("queue-list").assertIsDisplayed()
        ui.onNodeWithText("回到歌词").assertIsDisplayed()
        ui.onNodeWithContentDescription("播放进度").assertIsEnabled()
        ui.onNodeWithContentDescription("保存").assertIsDisplayed()
        capture("queue")
        ui.runOnIdle { musicWindow.close();extra=2 }
        ui.waitUntil(8000){ui.onAllNodesWithText("桌面音乐").fetchSemanticsNodes().isNotEmpty()}
        capture("record-cards")
        ui.runOnIdle {extra=1}
        ui.waitUntil(8000){ui.onAllNodesWithText("雨前慢车").fetchSemanticsNodes().isNotEmpty()}
        capture("labels")
        ui.runOnIdle { demos=songs+track;extra=4 }
        ui.waitUntil(14000){ui.onAllNodesWithText("0 首已保存",substring=true).fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("全选").performClick()
        ui.onNodeWithText("保存到手机 6").assertIsDisplayed()
        capture("offline-audio")
        val playback=NasProfile(NasRoute.HOME,"https://shelf.invalid","mock","mock-gallery", "",false)
        PlaybackTransport.fixture=okhttp3.OkHttpClient.Builder().addInterceptor {chain->
            val req=chain.request()
            check(req.url.host=="shelf.invalid")
            val albums=org.json.JSONArray()
            songs.forEachIndexed {i,item->
                albums.put(org.json.JSONObject().put("id","art$i").put("name",item.name).put("artist",item.artist)
                    .put("songCount",6+i))
            }
            val data=org.json.JSONObject().put("subsonic-response",org.json.JSONObject().put("status","ok")
                .put("albumList2",org.json.JSONObject().put("album",albums))
                .put("searchResult3",org.json.JSONObject().put("song",org.json.JSONArray().apply {
                    songs.forEachIndexed { i, song -> put(org.json.JSONObject().put("id","song" + i)
                        .put("title", song.name).put("artist",song.artist).put("album",song.album)
                        .put("duration", 176 + i * 13)) }
                })))
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("fixture").body(data.toString().toResponseBody()).build()
        }.build()
        try {
            NasAccess.select(c,playback)
            ui.runOnIdle {extra=3}
            ui.waitUntil(14000) { ui.onAllNodesWithText("潮汐信笺").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("收录飞牛曲库").assertIsDisplayed()
            capture("nas-browse")
        } finally {
            ui.runOnIdle { extra=0; musicWindow.close(); LitzPlayer.publish(c,Deck()) }
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.HOME)
        }
        ui.runOnIdle { extra = 5 }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("b5-device-detail-page").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("device-detail").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("合成首尔节点").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("device-detail").assertIsDisplayed()
        // The page heading and summary card intentionally repeat the device name.
        val inSummary = hasAnyAncestor(hasTestTag("device-detail-summary"))
        ui.onNode(hasText("合成首尔节点") and inSummary, useUnmergedTree = true).assertIsDisplayed()
        ui.onNode(hasText("在线") and inSummary, useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("device-detail-summary").assertIsDisplayed()
        Assert.assertTrue(ui.onAllNodesWithText("在线").fetchSemanticsNodes().isNotEmpty())
        Assert.assertTrue(ui.onAllNodesWithText("在线").fetchSemanticsNodes().all { it.boundsInRoot.height > 0f })
        ui.onNodeWithText("已离线").assertDoesNotExist()
        ui.onNodeWithText("上次记录").assertDoesNotExist()
        ui.onNodeWithText("采样已过期").assertDoesNotExist()
        Assert.assertTrue(ui.onAllNodesWithText("8 核", substring = true).fetchSemanticsNodes().isNotEmpty())
        capture("b5-device-detail")
        ui.onNodeWithTag("device-detail").performScrollToNode(hasText("资源明细"))
        ui.onNodeWithText("资源明细").assertIsDisplayed()
        ui.onNodeWithTag("device-detail").performScrollToNode(hasText("处理器"))
        ui.onNodeWithText("处理器").assertIsDisplayed()
        Assert.assertTrue(ui.onAllNodesWithText("8 核", substring = true).fetchSemanticsNodes().isNotEmpty())
        ui.runOnIdle { extra = 0 }
        readerShot()
        ui.runOnIdle { target = Destination.HOME }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("home-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("home-list").performScrollToNode(hasTestTag("home-activity"))
        ui.onNodeWithText("查看统计").performScrollTo().performClick()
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
            ui.onNodeWithTag("home-list").performScrollToNode(hasTestTag("home-activity"))
            ui.onNodeWithText("查看统计").performScrollTo().performClick()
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
        ui.waitUntil(10000){ui.onAllNodesWithContentDescription("搜索订阅 林间书单").fetchSemanticsNodes().isNotEmpty()}
        capture("book-subscriptions")
    }

    /**
     * Synthetic 13-provider widget gallery for the combined candidate. Runs under
     * the existing workspace "screens -e gallery 1" launch and writes into the
     * directory the workflow already pulls (files/gallery -> report/gallery).
     * Engines are real Board/WidgetPlate Canvas and inflated RemoteViews only;
     * no AppWidgetHost, launcher, ColorOS, device or real account is involved.
     */
    @Test fun renderWidgetGallery() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("gallery") == "1")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val output = File(c.getExternalFilesDir(null), "gallery").apply { mkdirs() }
        ui.waitForIdle()
        ui.runOnUiThread { WidgetGalleryRenderer.render(c, output) }
        ui.waitForIdle()
        val manifest = File(output, "widget-gallery-manifest.txt")
        check(manifest.isFile && manifest.length() > 0) { "missing widget gallery manifest" }
        val text = manifest.readText()
        for (required in listOf(
            "widget-card-device-orbit-",
            "widget-card-device-paper-",
            "widget-card-device-terminal-",
            "widget-card-device-graph-",
            "widget-card-device-blocks-",
            "widget-card-device-table-",
            "widget-card-quota-",
            "widget-card-traffic-",
            "widget-card-traffic-group-",
            "widget-card-rss-",
            "widget-card-music-",
            "widget-card-reading-continue-132x72-fs1.0",
            "widget-card-reading-excerpt-132x72-fs1.0",
            "widget-card-reading-footprint-132x72-fs1.0",
            "widget-card-article-132x72-fs1.7-titles",
            "widget-card-article-320x140-fs1.7-privacy-off",
            "widget-card-article-320x140-fs1.0-scroll15",
            "widget-card-article-320x140-fs1.0-empty-zero",
            "widget-card-article-320x140-fs1.0-legacy-old",
            "widget-card-article-365x180-fs1.7-long-title",
            "widget-card-album-208x102-fs1.7-cover",
            "widget-card-album-340x150-fs1.0-detail",
            "widget-card-album-340x150-fs1.0-privacy",
            "widget-card-lyric-208x102-fs1.7",
            "widget-card-lyric-340x150-fs1.0-detail",
            "widget-card-playback-185x48-fs1.7-compact",
            "widget-card-playback-340x60-fs1.0",
            "widget-card-owned-242x110-fs1.0",
            "widget-card-owned-176x88-fs1.7-stale",
            "widget-card-ops-140x70-fs1.0-failed-old",
            "widget-card-ops-320x140-fs1.0-capacity-backup",
            "widget-card-ops-320x140-fs1.0-backup-issue",
            "widget-card-owned-242x110-fs1.7-failed-stale.png",
            "widget-card-rss-250x110-fs1.7-updating.png",
            "widget-card-rss-320x220-fs1.7.png",
            "widget-card-music-120x72-fs1.7.png",
            "widget-card-music-120x72-fs1.7-failed.png",
            "widget-card-traffic-320x160-fs1.7-failed-expired.png",
            "widget-card-traffic-250x110-fs1.7-updating.png",
            "widget-card-traffic-group-320x180-fs1.7-failed.png",
            "widget-card-traffic-group-160x105-fs1.7.png",
            "widget-card-quota-multi-250x110-fs1.7-failed.png",
            "widget-card-quota-multi-250x110-fs1.7-stale.png",
            "widget-card-quota-single-250x110-fs1.7-stale.png",
            "widget-card-quota-single-250x110-fs1.7-expired-failed.png",
        )) {
            check(text.contains(required)) { "widget gallery missing $required" }
        }
    }
}

private class GalleryRssRemote(override val account: String) : ReaderRemote {
    override var writable: Boolean = true
    override val localOnly: Boolean = true
    override fun current(): Boolean = true
    private val now = System.currentTimeMillis() / 1000
    private val story = RssEntry(
        "gallery-story-1", 81L, TITLE, "",
        now - 300, "合成摘要：沿着河岸记录清晨的光线与潮位。仅用于界面截图。", true, false,
    )

    override suspend fun directory() = RssSnapshot(
        listOf(FeedCategory(9, "自然笔记")),
        listOf(Feed(81, "河岸观察", "", 0, false, 9)),
        now,
    )
    override suspend fun fetch(query: RssQuery, directory: RssSnapshot) = RssBatch(listOf(story), null)
    override suspend fun submit(batch: FlagBatch): Set<String> = batch.ids

    companion object { const val TITLE = "初冬，跟着潮水去看白鹭" }
}
