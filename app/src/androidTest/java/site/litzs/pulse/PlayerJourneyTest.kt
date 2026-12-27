package site.litzs.pulse

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.upcomingIndex
import site.litzs.pulse.ui.switchOption
import site.litzs.pulse.ui.SwitchOption

/** Only runs on the isolated API 37 job. No remote requests, real headphones or private music. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerJourneyTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val c get() = driver.targetContext
    private val audio get() = c.getSystemService(AudioManager::class.java)
    private val power get() = c.getSystemService(PowerManager::class.java)
    private val file get() = File(c.cacheDir, "install/music-journey.wav")
    private val lyrics get() = File(c.cacheDir, "install/music-journey.lrc")
    private lateinit var songs: List<Track>

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(driver.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    }
    private fun until(phase: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15000L
        while (!check() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(80)
        assertTrue(phase, check())
    }
    private fun waitTag(tag: String, visible: Boolean = true) {
        ui.waitUntil(12000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() == visible }
        ui.waitForIdle()
    }
    private fun mediaKey(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
    private fun stopWithLateNotification(service: LitzPlaybackService) {
        driver.runOnMainSync {
            val before = LitzPlayer.state.value
            val player = service.sessions.single().player
            assertFalse(player.currentTimeline.isEmpty)
            LitzPlayer.stop(c)
            // Exercise a pending Media3 refresh and a redundant stop in the same main-loop turn.
            service.triggerNotificationUpdate()
            LitzPlayer.stop(c)
            assertTrue(player.currentTimeline.isEmpty)
            assertFalse(player.playWhenReady)
            assertNull(LitzPlayer.service)
            assertFalse(LitzPlayer.state.value.playing)
            assertEquals(before.ids, LitzPlayer.state.value.ids)
            assertEquals(before.currentId, LitzPlayer.state.value.currentId)
            assertEquals(before.position, LitzPlayer.state.value.position)
        }
        val manager = c.getSystemService(android.app.NotificationManager::class.java)
        until("the stopped session removes its media notification") {
            manager.activeNotifications.none {
                it.packageName == c.packageName && it.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
            }
        }
    }
    private fun uri(f: File) = FileProvider.getUriForFile(c, c.packageName + ".install", f).toString()

    @Before fun setup() {
        check(Build.VERSION.SDK_INT == 37 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(InstrumentationRegistry.getArguments().getString("hosted") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("home-date").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("home-date").assertIsDisplayed()
        file.parentFile!!.mkdirs()
        val n = 16000 * 120
        val buf = ByteBuffer.allocate(44+n).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36+n).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2)
            .putShort(16).put("data".toByteArray()).putInt(n)
        file.writeBytes(buf.array())
        lyrics.writeText((0..49).joinToString("\n") { "[00:" + it.toString().padStart(2, '0') + ".00]唱词 " + it })
        songs = listOf("雨前", "夜航", "岸边").mapIndexed { i, name ->
            Track((300+i).toString().padStart(24, '1'), name, "纸船", "清晨", "本机", 120, "song",
                "", "", file.length(), "", uri(file))
        }
        runBlocking { ListeningLibrary.register(c, songs, songs.associate { it.key to uri(lyrics) }) }
        ui.runOnIdle { LitzPlayer.adopt(c, Deck(songs, 1, 5200, 120_000)) }
        waitTag("music-strip")
    }

    @After fun cleanup() {
        if (!::songs.isInitialized) return
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        driver.runOnMainSync { LitzPlayer.stop(c, true) }
        file.delete()
        lyrics.delete()
    }

    @Test fun homeMiniPlayerControlsTheLiveOccurrenceAndHidesSongDetails() {
        val prefs = MusicRoutes.prefs(c)
        val before = prefs.getBoolean("hide-song", false)
        val duplicates = Deck(listOf(songs[0], songs[1], songs[0]), 1, 5200, 120_000)
        val button = ui.onNodeWithTag("home-music-action")
        try {
            ui.runOnIdle {
                prefs.edit().putBoolean("hide-song", false).apply()
                LitzPlayer.adopt(c, duplicates)
            }
            waitTag("home-music-action")
            button.assertIsDisplayed().performClick()
            until("play the displayed track") {
                val d = LitzPlayer.state.value
                d.playing && d.currentId == duplicates.currentId && d.position >= duplicates.position
            }
            val session = checkNotNull(LitzPlayer.service)
            fun tap(label: String) {
                val control = hasTestTag("home-music-action") and hasContentDescription(label)
                ui.waitUntil(12_000) { ui.onAllNodes(control).fetchSemanticsNodes().size == 1 }
                button.assertContentDescriptionEquals(label).performClick()
            }
            tap("暂停播放")
            until("pause from home") { !LitzPlayer.state.value.playing && !LitzPlayer.state.value.loading }
            val paused = LitzPlayer.state.value
            tap("播放")
            until("resume the same occurrence") {
                val d = LitzPlayer.state.value
                d.playing && d.currentId == paused.currentId && d.position >= paused.position
            }
            ui.onNodeWithContentDescription("首页下一首").assertIsDisplayed().performClick()
            until("skip to second copy") {
                val d = LitzPlayer.state.value
                d.playing && d.currentId == duplicates.ids.last()
            }
            ui.onNodeWithContentDescription("首页上一首").assertIsDisplayed().performClick()
            until("return to the middle occurrence") {
                val d = LitzPlayer.state.value
                d.playing && d.currentId == duplicates.currentId
            }
            assertSame(session, LitzPlayer.service)
            assertEquals(duplicates.ids, LitzPlayer.state.value.ids)
            ui.runOnIdle { prefs.edit().putBoolean("hide-song", true).apply() }
            waitTag("home-music-action", false)
            ui.onNodeWithTag("home-music").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithText(songs[1].name, useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText(songs[1].artist, useUnmergedTree = true).assertDoesNotExist()
            assertTrue(LitzPlayer.state.value.playing)
        } finally {
            ui.runOnIdle { prefs.edit().putBoolean("hide-song", before).apply() }
        }
    }

    @Test fun pullingDownKeepsMusicPlayingAndClosingRetainsTheQueueUntilExplicitResume() {
        val original = LitzPlayer.state.value
        ui.runOnIdle { LitzPlayer.toggle(c) }
        until("audio starts") { LitzPlayer.state.value.playing && LitzPlayer.state.value.position >= original.position }
        val strip = ui.onNodeWithTag("music-strip")
        strip.performTouchInput { down(center); moveBy(Offset(0f, height * .7f)); cancel() }
        strip.assertIsDisplayed()
        strip.performTouchInput { swipeLeft() }
        ui.onNodeWithTag("dock-HOME").assertIsSelected()
        strip.performTouchInput { swipeDown() }
        waitTag("music-reveal")
        waitTag("music-strip", false)
        val underlay = ui.onNodeWithTag("litz-current-page").fetchSemanticsNode().boundsInRoot
        val floating = ui.onNodeWithTag("music-reveal").fetchSemanticsNode().boundsInRoot
        assertTrue("the host page must run behind the whole handle", underlay.bottom >= floating.bottom - 1f)
        assertTrue("both sides must stay available", floating.width < underlay.width * .5f)
        ui.onNodeWithTag("player-stage").assertDoesNotExist()
        assertTrue(LitzPlayer.state.value.playing)
        assertEquals(original.currentId, LitzPlayer.state.value.currentId)
        ui.onNodeWithTag("music-reveal").performTouchInput { swipeUp() }
        waitTag("music-strip")
        strip.performTouchInput { swipeDown() }
        waitTag("music-reveal")
        ui.onNodeWithTag("music-reveal").performClick()
        waitTag("music-strip")
        val resumePoint = LitzPlayer.state.value.position
        ui.onNodeWithContentDescription("关闭播放器并停止播放").assertHasClickAction()
        ui.onNodeWithTag("music-close").performClick()
        waitTag("music-strip", false)
        ui.onNodeWithTag("music-reveal").assertDoesNotExist()
        ui.onNodeWithTag("music-restore").assertDoesNotExist()
        val closed = LitzPlayer.state.value
        assertTrue(closed.dismissed && !closed.loading && !closed.playing)
        assertNull(LitzPlayer.service)
        assertEquals(original.ids, closed.ids)
        assertEquals(original.currentId, closed.currentId)
        assertTrue(closed.position >= resumePoint)
        val saved = LitzPlayer.savedQueue(closed)
        val recovered = LitzPlayer.readQueue(saved)
        assertTrue(recovered.dismissed)
        assertEquals(closed.position, recovered.position)
        assertEquals(closed.ids, recovered.ids)
        saved.remove("playerClosed")
        assertFalse(LitzPlayer.readQueue(saved).dismissed)
        ui.onNodeWithTag("home-music").performClick()
        waitTag("music-restore")
        val music = ui.onNodeWithTag("litz-current-page").fetchSemanticsNode().boundsInRoot
        val restore = ui.onNodeWithTag("music-restore").fetchSemanticsNode().boundsInRoot
        assertTrue("restore is also an overlay", music.bottom >= restore.bottom - 1f)
        ui.onNodeWithTag("music-restore").performClick()
        waitTag("music-strip")
        assertEquals(closed.copy(dismissed = false), LitzPlayer.state.value)
        assertNull(LitzPlayer.service)
        ui.runOnIdle { LitzPlayer.toggle(c) }
        until("resume from saved progress") {
            val current = LitzPlayer.state.value
            current.playing && current.currentId == original.currentId && current.position >= closed.position
        }
    }

    @Test fun switchingRecordingsRechecksTheLiveOffsetAndOnlyReplacesTheSelectedCopy() {
        val original = songs[1].copy(key = "4".repeat(24), name = "南桥试音")
        val other = original.copy(key = "5".repeat(24), source = "手机", duration = 119)
        val different = original.copy(key = "6".repeat(24), artist = "另一位歌手")
        runBlocking { ListeningLibrary.register(c, listOf(other, different)) }
        val d = Deck(listOf(original, songs[0], original), 2, 5_200L, 120_000L)
            .copy(mode=QueueMode.RANDOM).prepared()
        assertEquals(SwitchOption.EXPIRED, d.switchOption(d.ids[0], original, other))
        assertEquals(SwitchOption.START, d.copy(position=119_500L).switchOption(d.currentId, original, other))
        assertEquals(SwitchOption.START, d.switchOption(d.currentId, original, different))
        assertEquals(SwitchOption.CONTINUE, d.switchOption(d.currentId, original, other))
        val known = original.copy(pressing=Pressing(recordingId="fixture-a"))
        val conflict = other.copy(pressing=Pressing(recordingId="fixture-b"))
        assertEquals(SwitchOption.START, Deck(listOf(known), position=900L).let {
            it.switchOption(it.currentId, known, conflict)
        })
        ui.runOnIdle { LitzPlayer.adopt(c, d) }
        ui.onNodeWithTag("open-player").performClick()
        waitTag("player-cover")
        fun select(label: String) {
            ui.onNodeWithContentDescription("换源").assertIsDisplayed().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(label).performClick()
        }
        select("资料匹配")
        ui.onNodeWithText("保留位置").assertIsDisplayed()
        ui.runOnIdle { LitzPlayer.seek(c, 119_500L) }
        ui.onNodeWithText("保留位置").assertIsNotEnabled()
        assertEquals(d.ids, LitzPlayer.state.value.ids)
        ui.runOnIdle { LitzPlayer.seek(c, 78_000L) }
        ui.onNodeWithText("接续位置  1:18").assertExists()
        ui.onNodeWithText("保留位置").performClick()
        val live = LitzPlayer.state.value
        assertEquals(listOf(original.key, songs[0].key, other.key), live.songs.map { it.key })
        assertEquals(d.ids.take(2), live.ids.take(2))
        assertNotEquals(d.currentId, live.currentId)
        assertEquals(d.shuffled.map { if (it == d.currentId) live.currentId else it }, live.shuffled)
        assertEquals(78_000L, live.position)
        assertFalse(live.playing)
        assertNull(LitzPlayer.service)
        val restored = LitzPlayer.readQueue(LitzPlayer.savedQueue(live))
        assertEquals(live.currentId, restored.currentId)
        assertEquals(live.position, restored.position)
        assertEquals(live.shuffled, restored.shuffled)
        select("核对版本")
        ui.onNodeWithText("保留位置").assertDoesNotExist()
        ui.onNodeWithText("从头替换").performClick()
        assertEquals(0L, LitzPlayer.state.value.position)
        assertEquals(different.key, LitzPlayer.state.value.track?.key)
        ui.runOnIdle { LitzPlayer.undo(c) }
        assertEquals(live.ids, LitzPlayer.state.value.ids)
        assertEquals(78_000L, LitzPlayer.state.value.position)
    }

    @Test fun switchingFilesWhilePlayingThenPausedKeepsTheServiceAndOnlyChangesOneOccurrence() {
        val copy = File(file.parentFile!!, "journey-second-source.wav")
        try {
            file.copyTo(copy, overwrite = true)
            val first = songs[0].copy(key = "27".repeat(12), name = "湖畔换源")
            val second = first.copy(key = "28".repeat(12), source = "本机副本", document = uri(copy))
            runBlocking { ListeningLibrary.register(c, listOf(first, second)) }
            val deck = Deck(listOf(first, songs[1], first), 2, 31_000L, 120_000L)
            ui.runOnIdle { LitzPlayer.adopt(c, deck) }
            ui.onNode(hasContentDescription("继续播放") and hasAnyAncestor(hasTestTag("music-strip"))).performClick()
            until("play before replacing a source") {
                val live = LitzPlayer.state.value
                live.currentId == deck.currentId && live.playing && live.position >= 31_000L
            }
            val service = requireNotNull(LitzPlayer.service)
            ui.onNodeWithTag("open-player").performClick()
            waitTag("player-cover")
            fun switchTo(target: Track, playing: Boolean) {
                ui.onNodeWithContentDescription("换源").assertIsDisplayed().performClick()
                ui.waitUntil(10_000) { ui.onAllNodesWithText("资料匹配").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("可选版本  1").assertIsDisplayed()
                ui.onNodeWithText("资料匹配").performClick()
                val before = LitzPlayer.state.value
                ui.onNodeWithText("保留位置").assertIsEnabled().performClick()
                until("replacement reaches the decoder with the original play intent") {
                    val live = LitzPlayer.state.value
                    live.track?.key == target.key && live.playing == playing &&
                        live.seekable && !live.loading && LitzPlayer.format.value?.key == target.key
                }
                val after = LitzPlayer.state.value
                assertSame(service, LitzPlayer.service)
                ui.runOnIdle { assertEquals(1, service.sessions.size) }
                assertEquals(deck.ids.take(2), after.ids.take(2))
                assertNotEquals(before.currentId, after.currentId)
                assertEquals(2, after.index)
                assertEquals(target.document, after.track?.document)
                assertEquals(first.document, after.songs[0].document)
                assertEquals(playing, after.playing)
                val tolerance = if (playing) 12_000L else 100L
                assertTrue(after.position in (before.position - 100L)..(before.position + tolerance))
            }
            switchTo(second, playing = true)
            ui.onNode(hasContentDescription("暂停播放") and hasAnyAncestor(hasTestTag("player-stage"))).performClick()
            until("pause on the alternate recording") { !LitzPlayer.state.value.playing }
            ui.runOnIdle { LitzPlayer.seek(c, 67_000L) }
            until("seek on the paused recording") { LitzPlayer.state.value.position in 66_900L..67_100L }
            switchTo(first, playing = false)
            assertTrue(LitzPlayer.state.value.position in 66_900L..67_100L)
            stopWithLateNotification(service)
        } finally {
            driver.runOnMainSync { LitzPlayer.stop(c, true) }
            copy.delete()
        }
    }

    @Test fun queuePreviewFollowsTheActualOrderEvenWithDuplicateSongs() {
        val d = Deck(listOf(songs[0], songs[1], songs[0]), 2)
        assertNull(d.upcomingIndex())
        assertEquals(0, d.copy(mode=QueueMode.ALL).upcomingIndex())
        assertEquals(2, d.copy(mode=QueueMode.ONE).upcomingIndex())
        val random = d.copy(mode=QueueMode.RANDOM, shuffled=listOf(d.ids[2],d.ids[1],d.ids[0]))
        assertEquals(1, random.upcomingIndex())
        assertEquals(2, random.copy(index=0).upcomingIndex())
        assertNull(random.copy(stopAfter=true).upcomingIndex())
        assertNull(Deck().upcomingIndex())
    }

    @Test fun interruptedPlaybackRetriesTheSameOccurrenceAndPositionWithoutReplacingTheQueue() {
        val d = Deck(listOf(songs[1], songs[0], songs[1]), 2, 31_000L, 120_000L)
            .copy(failure=PlaybackIssue.NETWORK, error="网络连接中断，已为你保留进度", seekable=false)
        ui.runOnIdle { LitzPlayer.adopt(c, d) }
        ui.onNodeWithContentDescription("查看播放中断原因").performClick()
        waitTag("player-cover")
        ui.onNodeWithText("当前音频不支持定位").assertDoesNotExist()
        ui.onNodeWithText("找其他版本").assertIsDisplayed()
        ui.onNodeWithText("从 0:31 重试").performClick()
        until("resume the interrupted occurrence") {
            val now = LitzPlayer.state.value
            now.playing && now.position >= 31_000L && now.position < 48_000L
        }
        assertEquals(d.ids, LitzPlayer.state.value.ids)
        assertEquals(d.currentId, LitzPlayer.state.value.currentId)
        ui.onNodeWithContentDescription("播放进度").assertIsEnabled()
        ui.onNodeWithContentDescription("播放选项").performClick()
        waitTag("player-actions")
        ui.onNodeWithTag("player-favorite-note").assertDoesNotExist()
        ui.onNodeWithText("写入位置", substring = true).assertDoesNotExist()
        ui.onNodeWithText("定时停止").performClick()
        ui.onNodeWithText("播完这首暂停").performClick()
        until("sleep at the end of the item") { LitzPlayer.state.value.stopAfter }
        ui.onNodeWithContentDescription("播放选项").performClick()
        ui.onNodeWithText("定时停止").performClick()
        ui.onNodeWithText("取消定时").performClick()
        until("clear the timer") { !LitzPlayer.state.value.stopAfter }
        ui.onNodeWithContentDescription("播放选项").performClick()
        ui.onNodeWithText("停止并清空队列").performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        assertEquals(d.ids, LitzPlayer.state.value.ids)
    }

    @Test fun reversingTheDockAndCancellingCoverGesturesKeepThePausedOccurrence() {
        val before = LitzPlayer.state.value
        val strip = ui.onNodeWithTag("music-strip")
        strip.performTouchInput {
            down(center)
            moveBy(Offset(0f, -height * 1.4f))
            moveTo(center)
            up()
        }
        ui.waitForIdle()
        ui.onNodeWithTag("player-stage").assertDoesNotExist()
        strip.performTouchInput { down(center); moveBy(Offset(0f, -height * 1.5f)); cancel() }
        ui.onNodeWithTag("player-stage").assertDoesNotExist()
        strip.performTouchInput { swipeUp() }
        waitTag("player-cover")
        ui.onNodeWithTag("player-cover").performTouchInput {
            down(center)
            moveBy(Offset(-width * .4f, 0f))
            cancel()
        }
        ui.onNodeWithTag("player-cover").performTouchInput {
            down(center)
            moveBy(Offset(0f, height * .35f))
            cancel()
        }
        ui.onNodeWithTag("player-cover").performTouchInput {
            down(center)
            moveBy(Offset(0f, -height * .55f))
        }
        ui.onNodeWithText("松开查看歌词").assertIsDisplayed()
        ui.onNodeWithTag("player-cover").performTouchInput { cancel() }
        ui.onNodeWithText("松开查看歌词").assertDoesNotExist()
        ui.onNodeWithTag("player-cover").assertIsDisplayed()
        assertEquals(before, LitzPlayer.state.value)
        assertNull(LitzPlayer.service)
    }

    @Test fun pullingTheQueueFromLyricsPreservesManualBrowsingWhenCancelledAndOnReturn() {
        val saved = LitzPlayer.state.value
        ui.onNodeWithTag("open-player").performClick()
        waitTag("player-cover")
        ui.onNodeWithContentDescription("查看歌词").assertIsDisplayed().performClick()
        waitTag("lyric-lines")
        ui.onNodeWithTag("player-lyrics").performTouchInput { swipeUp() }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("回到当前").fetchSemanticsNodes().isNotEmpty() }
        val peek = ui.onNodeWithTag("queue-button").assertIsDisplayed().assertHasClickAction()
        val button = peek.fetchSemanticsNode()
        val minimum = 48 * c.resources.displayMetrics.density - 1
        assertTrue(button.boundsInRoot.width >= minimum && button.boundsInRoot.height >= minimum)
        val hint = button.config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        assertTrue(hint.startsWith("3 首") && hint.contains(songs[2].name))
        ui.onNodeWithText("接下来").assertDoesNotExist()
        peek.performTouchInput { down(center); moveBy(Offset(0f, -height.toFloat())) }
        ui.onNodeWithText("松开展开队列").assertIsDisplayed()
        peek.performTouchInput { cancel() }
        ui.onNodeWithText("松开展开队列").assertDoesNotExist()
        ui.onNodeWithTag("queue-list").assertDoesNotExist()
        peek.performTouchInput { down(center); moveBy(Offset(0f, -height.toFloat())); moveTo(center); up() }
        ui.onNodeWithText("回到当前").assertIsDisplayed()
        peek.performTouchInput { swipeUp() }
        waitTag("queue-list")
        ui.onNodeWithContentDescription("返回歌词").assertIsDisplayed()
        driver.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitTag("queue-list", false)
        ui.waitUntil(8_000) { ui.onAllNodesWithText("回到当前").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("回到当前").assertIsDisplayed().performClick()
        ui.onNodeWithText("回到当前").assertDoesNotExist()
        assertEquals(saved.currentId, LitzPlayer.state.value.currentId)
        assertEquals(saved.position, LitzPlayer.state.value.position)
        assertFalse(LitzPlayer.state.value.playing)
        assertNull(LitzPlayer.service)
    }

    @Test fun oneDockAcrossTabsQueueBackCancelAndLyricsOwnTheirScroll() {
        val id = LitzPlayer.state.value.currentId
        for ((tag, label) in listOf("dock-LIBRARY" to "工具组", "dock-MUSIC" to "音乐", "dock-SETTINGS" to "设置", "dock-HOME" to "首页")) {
            ui.onNodeWithTag(tag).assertTextContains(label).performClick()
            ui.waitForIdle()
            ui.onNodeWithTag(tag).assertIsSelected()
            ui.onAllNodesWithTag("music-strip").assertCountEquals(1)
            assertEquals(id, LitzPlayer.state.value.currentId)
        }
        ui.onNodeWithContentDescription("打开播放队列").performClick()
        waitTag("player-stage")
        ui.onNodeWithText("播放队列").assertIsDisplayed()
        driver.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitTag("player-cover")
        ui.onNodeWithContentDescription("选择音频输出").assertExists()
        ui.onNodeWithTag("player-cover").performTouchInput {
            swipe(center, center + Offset(0f, 30f), durationMillis = 400)
        }
        ui.waitForIdle()
        ui.onNodeWithTag("player-cover").assertIsDisplayed()
        ui.onNodeWithTag("player-cover").performTouchInput { swipeUp() }
        waitTag("lyric-lines")
        ui.onNodeWithTag("player-lyrics").performTouchInput { swipeUp() }
        ui.waitUntil(8000) { ui.onAllNodesWithText("回到当前").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("回到当前").performClick()
        ui.onNodeWithContentDescription("返回封面").performClick()
        waitTag("player-cover")
        ui.onNodeWithTag("player-cover").performTouchInput { swipeDown() }
        waitTag("player-stage", false)
        assertEquals(id, LitzPlayer.state.value.currentId)
        assertEquals(5200L, LitzPlayer.state.value.position)
        assertNull(LitzPlayer.service)
        ui.onNodeWithTag("music-strip").performTouchInput { swipeUp() }
        waitTag("player-cover")
        driver.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitTag("player-stage", false)
        ui.onNodeWithTag("music-strip").assertIsDisplayed()
    }

    @Test fun immersiveBilingualLyricsStayWithTheRecordingAndDoNotRewriteTheFile() {
        val before=file.readBytes()
        lyrics.writeText((0 until 48).joinToString("\n") { index ->
            val stamp=index.toString().padStart(2,'0')
            "[00:$stamp.00]<00:$stamp.00>试<00:$stamp.50>字 $index\n[00:$stamp.00]副句 $index"
        })
        val song=songs[1]
        SongLyrics.invalidate()
        try {
            ui.onNodeWithTag("open-player").performClick()
            waitTag("player-cover")
            ui.onNodeWithContentDescription("查看歌词").assertIsDisplayed().performClick()
            waitTag("lyric-lines")
            val beforeExpand = ui.onNodeWithTag("lyric-lines").fetchSemanticsNode().boundsInRoot
            val stage = ui.onNodeWithTag("player-stage").fetchSemanticsNode().boundsInRoot
            assertTrue("Lyrics should have most of the portrait player", beforeExpand.height > stage.height * .55f)
            ui.onNodeWithText("校准歌词").assertDoesNotExist()
            ui.onNodeWithTag("player-song-details").assertDoesNotExist()
            ui.onNodeWithContentDescription("换源").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithContentDescription("全屏歌词").performClick()
            ui.waitUntil(8000) {ui.onAllNodesWithText("副句 5").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithText("副句 5").assertIsDisplayed().assertIsSelected()
            val expanded = ui.onNodeWithTag("lyric-lines").fetchSemanticsNode().boundsInRoot
            assertTrue(expanded.height > beforeExpand.height)
            ui.onNodeWithContentDescription("展开播放队列").performClick()
            waitTag("queue-list")
            ui.onNodeWithContentDescription("返回歌词").assertIsDisplayed().performClick()
            waitTag("lyric-lines")
            ui.onNodeWithContentDescription("退出全屏歌词").assertIsDisplayed()
            ui.onNodeWithText("副句 5").assertIsDisplayed()
            fun options() = ui.onNodeWithContentDescription("歌词选项").performClick()
            options()
            ui.onNodeWithText("校准歌词").assertIsDisplayed().performClick()
            ui.onNodeWithText("早 0.2 秒").performClick()
            ui.onNodeWithText("提前 200 ms").assertIsDisplayed()
            ui.onNodeWithText("复位").performClick()
            ui.onNodeWithContentDescription("完成校准").performClick()
            options()
            ui.onNodeWithText("跟唱").performClick()
            options()
            ui.onNodeWithText("标准模式").assertExists().performClick()
            options()
            ui.onNodeWithText("歌词与翻译").performClick()
            ui.onNodeWithText("关闭副行").performClick()
            ui.onNodeWithText("副句 5").assertDoesNotExist()
            options()
            ui.onNodeWithText("歌词与翻译").performClick()
            ui.onNodeWithText("自动匹配译文").performClick()
            ui.onNodeWithText("副句 5").assertIsDisplayed()
            driver.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.waitUntil(8000) {ui.onAllNodesWithContentDescription("全屏歌词").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithContentDescription("返回封面").performClick()
            waitTag("player-cover")
            assertEquals(song.key,LitzPlayer.state.value.track?.key)
            assertEquals(5200L,LitzPlayer.state.value.position)
            assertArrayEquals(before,file.readBytes())
        } finally {
            SongLyrics.invalidate()
        }
    }

    @Test fun localLyricOverrideAndInstrumentalRemainPrivateAndReversible() {
        val song=songs[0]
        val personal=File(c.cacheDir,"install/choice.yrc")
        personal.writeText("[3000,500](3000,200,0)甲(3200,300,0)乙")
        runBlocking {
            try {
                SongLyrics.replace(c,song,android.net.Uri.parse(uri(personal)))
                val original=SongLyrics.page(c,song)
                assertEquals(2,original.versions.first().lines.first().cues.size)
                assertEquals("唱词 0",SongLyrics.page(c,songs[1]).versions.first().lines.first().text)
                SongLyrics.instrumental(c,song,true)
                assertTrue(SongLyrics.page(c,song).instrumental)
                SongLyrics.instrumental(c,song,false)
                SongLyrics.replace(c,song,null)
                assertFalse(SongLyrics.page(c,song).custom)
                assertTrue(personal.exists())
            } finally {
                SongLyrics.instrumental(c,song,false)
                SongLyrics.replace(c,song,null)
                personal.delete()
            }
        }
    }

    @Test fun labelCorrectionKeepsCurrentPositionAndAudioBytes() {
        val before=file.readBytes()
        val current=songs[1]
        ui.onNodeWithTag("open-player").performClick()
        waitTag("player-cover")
        ui.onNodeWithTag("player-song-details").assertTextContains(current.name).performClick()
        ui.waitUntil(10000) {ui.onAllNodesWithText("整理歌曲资料").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("整理歌曲资料").performScrollTo().performClick()
        waitTag("label-editor")
        ui.onNodeWithTag("label-NAME").performTextReplacement("新夜航")
        ui.onNodeWithTag("label-NAME").assertTextContains("新夜航")
        // The IME animates the sheet independently of the Compose clock. A click at
        // the old coordinate can land behind the keyboard. Keep a real, single tap.
        val preview = ui.onNodeWithText("预览修改")
        var bounds = preview.fetchSemanticsNode().boundsInRoot
        var settledAt = SystemClock.elapsedRealtime()
        ui.waitUntil(6000) {
            val currentBounds = preview.fetchSemanticsNode().boundsInRoot
            if (currentBounds != bounds) {
                bounds = currentBounds
                settledAt = SystemClock.elapsedRealtime()
            }
            bounds.width > 0 && bounds.height > 0 && SystemClock.elapsedRealtime() - settledAt >= 500
        }
        preview.assertIsDisplayed().assertIsEnabled().performClick()
        waitTag("apply-labels")
        ui.onNodeWithTag("apply-labels").performClick()
        waitTag("label-editor",false)
        try {
            assertEquals("新夜航",LitzPlayer.state.value.track!!.name)
            assertEquals(5200L,LitzPlayer.state.value.position)
            assertEquals(current.document,LitzPlayer.state.value.track!!.document)
            assertArrayEquals(before,file.readBytes())
        } finally {
            runBlocking {
                val batch=ListeningLibrary.batches(c).first()
                ListeningLibrary.undoLabels(c,batch.id)
            }
        }
    }

    @Test fun cancelledAndInterruptedSeekOnlyPreviewLyricsThenExactSeekSurvivesRestore() {
        ui.onNodeWithTag("open-player").performClick()
        waitTag("player-cover")
        ui.onNodeWithContentDescription("查看歌词").assertIsDisplayed().performClick()
        waitTag("lyric-lines")
        val slider = ui.onNodeWithTag("music-seek")
        slider.performTouchInput {
            down(center)
            moveTo(Offset(width * .25f, center.y))
        }
        waitTag("lyric-preview")
        assertEquals(5200L, LitzPlayer.state.value.position)
        slider.performTouchInput { moveTo(Offset(center.x, -height * 2f)) }
        ui.onNodeWithText("松开取消").assertIsDisplayed()
        slider.performTouchInput { up() }
        waitTag("seek-hint", false)
        assertEquals(5200L, LitzPlayer.state.value.position)
        slider.performTouchInput { down(center); moveTo(centerRight); cancel() }
        waitTag("seek-hint", false)
        assertEquals(5200L, LitzPlayer.state.value.position)

        val copies = Deck(listOf(songs[1], songs[0], songs[1]), 2, 83000L, 120000L)
        slider.performTouchInput { down(center) }
        ui.runOnIdle { LitzPlayer.adopt(c, copies) }
        waitTag("seek-hint", false)
        slider.performTouchInput { up() }
        assertEquals(83000L, LitzPlayer.state.value.position)
        ui.onNodeWithTag("seek-exact").performClick()
        ui.onNodeWithTag("seek-time").performTextReplacement("1:04")
        ui.onNodeWithText("+1 秒").performClick()
        ui.onNodeWithText("跳转").performClick()
        until("explicit paused seek") { LitzPlayer.state.value.position == 65000L }
        val saved = LitzPlayer.readQueue(LitzPlayer.savedQueue(LitzPlayer.state.value))
        assertEquals(copies.ids[2], saved.currentId)
        assertEquals(65000L, saved.position)
        assertFalse(saved.playing)
        assertNull(LitzPlayer.service)
    }

    @Test fun scrubWhilePausedAndSwipeBothWaysKeepTheSameSessionAndQueue() {
        val original = LitzPlayer.state.value
        ui.onNodeWithTag("open-player").performClick()
        waitTag("player-cover")
        ui.onNodeWithContentDescription("播放进度").performTouchInput {
            swipe(Offset(width * .12f, center.y), Offset(width * .55f, center.y), durationMillis = 400)
        }
        until("the slider commits on release") { LitzPlayer.state.value.position in 45_000L..85_000L }
        assertFalse(LitzPlayer.state.value.playing)
        assertNull(LitzPlayer.service)
        fun localSong(track: Track, liked: Boolean) {
            ui.waitUntil(8_000) {
                ui.onAllNodes(hasTestTag("player-song-details") and hasText(track.name)).fetchSemanticsNodes().size == 1
            }
            ui.onNodeWithTag("player-song-details").assertIsDisplayed().assertTextContains(track.name)
            listOf("喜欢", "取消喜欢", "去网易云收藏", "已在网易云收藏").forEach {
                ui.onNodeWithContentDescription(it).assertDoesNotExist()
            }
            assertEquals(liked, runBlocking { ListeningLibrary.lookup(c, track.key)?.liked })
        }
        val oldLikes = runBlocking { songs.map { requireNotNull(ListeningLibrary.lookup(c, it.key)).liked } }
        val service = try {
            runBlocking {
                ListeningLibrary.like(c, songs[1], true)
                ListeningLibrary.like(c, songs[2], false)
            }
            localSong(songs[1], true)
            ui.onNodeWithTag("player-cover").assertIsDisplayed().performTouchInput { swipeLeft() }
            until("left plays the next track") {
                LitzPlayer.state.value.let { it.playing && it.currentId == original.ids[2] }
            }
            val playing = requireNotNull(LitzPlayer.service)
            localSong(songs[2], false)
            ui.onNodeWithTag("player-cover").performTouchInput { swipeRight() }
            until("right returns to previous track") {
                LitzPlayer.state.value.let { it.playing && it.currentId == original.ids[1] }
            }
            localSong(songs[1], true)
            playing
        } finally {
            runBlocking { for (i in 1..2) ListeningLibrary.like(c, songs[i], oldLikes[i]) }
        }
        ui.onNodeWithContentDescription("收起播放器").performClick()
        waitTag("player-stage", false)
        ui.onNodeWithTag("dock-LIBRARY").assertTextContains("工具组").performClick()
        ui.onNodeWithContentDescription("下一首").performClick()
        until("the other tab controls the same queue") {
            LitzPlayer.state.value.let { it.playing && it.currentId == original.ids[2] }
        }
        assertSame(service, LitzPlayer.service)
        assertEquals(original.ids, LitzPlayer.state.value.ids)
        ui.runOnIdle { assertEquals(1, service.sessions.size) }
    }

    @Test fun queueSearchPlaysTheSecondOccurrenceWithoutReplacingTheOtherSongs() {
        val d = Deck(listOf(songs[0], songs[1], songs[0], songs[2]), 1, 5200, 120000)
        ui.runOnIdle { LitzPlayer.adopt(c, d) }
        ui.onNodeWithContentDescription("打开播放队列").performClick()
        waitTag("queue-list")
        ui.onNodeWithContentDescription("搜索队列").performClick()
        ui.onNodeWithTag("queue-query").performTextReplacement("雨前")
        ui.waitUntil(6000) { ui.onAllNodesWithTag("queue-result-2").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("queue-result-0").assertExists()
        ui.onNodeWithTag("queue-result-1").assertDoesNotExist()
        ui.onNodeWithContentDescription("移到下一首").assertDoesNotExist()
        ui.onNodeWithTag("queue-result-2").performClick()
        waitTag("queue-list")
        ui.onNodeWithTag("queue-slot-2").assertIsDisplayed()
        val handle = hasContentDescription("拖动排序 雨前") and hasAnyAncestor(hasTestTag("queue-slot-2"))
        ui.onNode(handle).performClick()
        ui.onNodeWithText("移到末尾").performClick()
        assertEquals(d.ids[2], LitzPlayer.state.value.ids.last())
        ui.onNodeWithText("撤销").performScrollTo().performClick()
        assertEquals(d.ids, LitzPlayer.state.value.ids)
        assertEquals(d.currentId, LitzPlayer.state.value.currentId)
        assertEquals(5200L, LitzPlayer.state.value.position)
        assertNull(LitzPlayer.service)
        ui.onNodeWithContentDescription("搜索队列").performScrollTo().performClick()
        ui.onNodeWithTag("queue-query").performTextReplacement("雨前")
        waitTag("queue-play-2")
        ui.onNodeWithTag("queue-play-2").performClick()
        waitTag("player-cover")
        until("the second copy plays") { LitzPlayer.state.value.playing && LitzPlayer.state.value.currentId == d.ids[2] }
        assertEquals(d.ids, LitzPlayer.state.value.ids)
    }

    @Test fun queueBrowseDoesNotStealScrollAndDragCommitsOnceAgainstTheLiveItem() {
        val d = Deck(List(60) { songs[it % 3] }, 0, 5200, 120000)
        ui.runOnIdle { LitzPlayer.adopt(c, d) }
        ui.onNodeWithContentDescription("打开播放队列").performClick()
        waitTag("queue-list")
        ui.onNodeWithTag("queue-list").performTouchInput { swipeUp() }
        ui.waitForIdle()
        ui.onNodeWithContentDescription("↑ 回到当前").assertExists()
        ui.onNodeWithText("自由浏览", substring = true).assertDoesNotExist()
        val minimum = 48 * c.resources.displayMetrics.density - 1
        val saveButton = ui.onNodeWithContentDescription("保存").assertIsDisplayed().assertHasClickAction()
        val saveBounds = saveButton.fetchSemanticsNode().boundsInRoot
        assertTrue("save bounds $saveBounds minimum $minimum",
            saveBounds.width >= minimum && saveBounds.height >= minimum)
        val currentButton = ui.onNodeWithTag("queue-current").assertIsDisplayed().assertHasClickAction()
            .fetchSemanticsNode()
        assertTrue("current bounds ${currentButton.boundsInRoot} minimum $minimum",
            currentButton.boundsInRoot.width >= minimum && currentButton.boundsInRoot.height >= minimum)
        val searchButton = ui.onNodeWithContentDescription("搜索队列").assertIsDisplayed().assertHasClickAction()
            .fetchSemanticsNode()
        assertTrue("search bounds ${searchButton.boundsInRoot} minimum $minimum",
            searchButton.boundsInRoot.width >= minimum && searchButton.boundsInRoot.height >= minimum)
        ui.runOnIdle { LitzPlayer.publish(c, d.at(1, 12000L), true) }
        ui.onNodeWithTag("queue-slot-1").assertDoesNotExist()
        ui.onNodeWithTag("queue-current").performClick()
        waitTag("queue-slot-1")
        val first = ui.onNodeWithTag("queue-slot-0")
        fun pickup() {
            first.performTouchInput {
                down(Offset(height * .45f, center.y))
                advanceEventTime(900L)
                moveBy(Offset(0f, height * 2.35f))
            }
            waitTag("queue-drag")
            ui.waitUntil(3_000) {
                ui.onAllNodesWithText("移至第 3 项", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        pickup()
        first.performTouchInput { cancel() }
        waitTag("queue-drag", false)
        assertEquals(d.ids, LitzPlayer.state.value.ids)
        pickup()
        ui.runOnIdle { LitzPlayer.publish(c, d.at(3, 18000L), true) }
        waitTag("queue-drag")
        ui.onNodeWithText("移至第 3 项", substring = true).assertExists()
        assertEquals(d.ids[3], LitzPlayer.state.value.currentId)
        first.performTouchInput { up() }
        waitTag("queue-drag", false)
        val moved = LitzPlayer.state.value
        assertEquals(d.moveVisible(0, 2).ids, moved.ids)
        assertEquals(d.ids[3], moved.currentId)
        assertEquals(18000L, moved.position)
        ui.onNodeWithText("撤销").performScrollTo().performClick()
        assertEquals(d.ids, LitzPlayer.state.value.ids)
        assertEquals(d.ids[3], LitzPlayer.state.value.currentId)
        assertFalse(LitzPlayer.state.value.playing)
    }

    @Test fun queueDragContinuesAfterPublishingLiveItemAndAfterCancel() {
        val d = Deck(List(60) { songs[it % 3] }, 0, 5200, 120000)
        ui.runOnIdle { LitzPlayer.adopt(c, d) }
        ui.onNodeWithContentDescription("打开播放队列").performClick()
        waitTag("queue-list")
        val first = ui.onNodeWithTag("queue-slot-0")
        fun pickup() {
            first.performTouchInput {
                down(Offset(height * .45f, center.y))
                advanceEventTime(900L)
                moveBy(Offset(0f, height * 2.35f))
            }
            waitTag("queue-drag")
            ui.waitUntil(3_000) {
                ui.onAllNodesWithText("移至第 3 项", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        pickup()
        first.performTouchInput { cancel() }
        waitTag("queue-drag", false)
        assertEquals(d.ids, LitzPlayer.state.value.ids)

        pickup()
        ui.runOnIdle { LitzPlayer.publish(c, d.at(4, 24000L), true) }
        waitTag("queue-drag")
        assertEquals(d.ids[4], LitzPlayer.state.value.currentId)
        ui.onNodeWithText("移至第 3 项", substring = true).assertExists()
        first.performTouchInput { moveBy(Offset(0f, height * 1.1f)) }
        ui.waitUntil(3_000) {
            ui.onAllNodesWithText("移至第 4 项", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        first.performTouchInput { up() }
        waitTag("queue-drag", false)
        val moved = LitzPlayer.state.value
        assertEquals(d.moveVisible(0, 3).ids, moved.ids)
        assertEquals(d.ids[4], moved.currentId)
        assertEquals(24000L, moved.position)
        ui.onNodeWithText("撤销").performScrollTo().performClick()
        assertEquals(d.ids, LitzPlayer.state.value.ids)
        assertEquals(d.ids[4], LitzPlayer.state.value.currentId)
    }

    @Test fun openTheSecondCopyOfASongAndReturnToItsPlaylist() {
        val seed = runBlocking {
            ListeningLibrary.save(c, "雨后循环", listOf(songs[2], songs[0], songs[2]))
        }
        try {
            ui.onNodeWithTag("home-music").assertHasClickAction().performClick()
            waitTag("music-tab-1")
            ui.onNodeWithTag("music-tab-1").performClick()
            ui.onNodeWithText("歌单").performScrollTo().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(seed.title).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(seed.title).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("岸边").fetchSemanticsNodes().size == 2 }
            ui.onAllNodesWithText("岸边")[1].performClick()
            waitTag("player-cover")
            until("the later occurrence plays") {
                LitzPlayer.state.value.let { it.playing && it.index == 2 && it.track?.key == songs[2].key }
            }
            val chosen = LitzPlayer.state.value.currentId
            ui.onNodeWithContentDescription("收起播放器").performClick()
            waitTag("player-stage", false)
            ui.onNodeWithText("编辑").assertIsDisplayed()
            ui.onNodeWithContentDescription("关闭面板").performClick()
            waitTag("music-catalog")
            ui.onNodeWithTag("music-strip").assertIsDisplayed()
            assertEquals(chosen, LitzPlayer.state.value.currentId)
        } finally {
            runBlocking { ListeningLibrary.remove(c, seed) }
        }
    }

    @Test fun pausedServicePersistsSeekAndShuffleEditsWithoutWaitingForAnotherPlay() {
        val songsWithCopies = listOf(songs[0], songs[1], songs[0].copy(), songs[2])
        ui.runOnIdle { LitzPlayer.play(c, songsWithCopies, songsWithCopies[2]) }
        until("playing the later occurrence") { LitzPlayer.state.value.let { it.playing && it.index == 2 } }
        ui.runOnIdle { LitzPlayer.toggle(c) }
        until("paused service stays active") { !LitzPlayer.state.value.playing && LitzPlayer.service != null }
        val id = LitzPlayer.state.value.currentId
        val file = File(c.filesDir, "last_music_queue.json")
        fun saved() = runCatching { LitzPlayer.readQueue(org.json.JSONObject(file.readText())) }.getOrNull()
        ui.runOnIdle { LitzPlayer.seek(c, 42000L) }
        until("paused seek reached disk") {
            saved()?.let { it.currentId == id && it.position in 41900L..42100L } == true
        }
        ui.runOnIdle { repeat(3) { LitzPlayer.changeMode(c) } }
        until("shuffle order reached disk") { saved()?.shuffled?.firstOrNull() == id }
        val expected = LitzPlayer.state.value.moveVisible(1, 3)
        ui.runOnIdle { LitzPlayer.relocate(c, 1, 3) }
        until("paused reordering reached disk") { saved()?.shuffled == expected.shuffled }
        val restored = requireNotNull(saved())
        assertEquals(id, restored.currentId)
        assertEquals(2, restored.index)
        assertFalse(restored.playing)
        assertFalse(LitzPlayer.state.value.playing)
        assertTrue(restored.position in 41900L..42100L)
    }

    @Test fun waveformUsesDecodedLocalAudioAndRejectsPartialOrRemoteInput() = runBlocking {
        val single = songs.first()
        assertNull(MusicWaveform.load(c, single.copy(document = "", source = "mix"), 120000))
        assertNull(MusicWaveform.load(c, single, 5400000))
        val demo = File(file.parentFile!!, "waveform.wav")
        try {
            driver.context.assets.open("codec-fixture/Canyon.wav").use { source ->
                demo.outputStream().use { source.copyTo(it) }
            }
            val t = single.copy(document = uri(demo), duration = 12, bytes = demo.length())
            assertNull(MusicWaveform.load(c, t, 65000))
            val peaks = requireNotNull(MusicWaveform.load(c, t, 12000))
            assertTrue(peaks.size == 480 && peaks.all { it in 0f..1f })
            assertTrue(peaks.first() > 0 && peaks.last() > 0)
            driver.context.assets.open("codec-fixture/River.mp3").use { source ->
                demo.outputStream().use { source.copyTo(it) }
            }
            val decoded = requireNotNull(MusicWaveform.load(c, t.copy(bytes = demo.length()), 12000))
            assertTrue(decoded.count { it > 0f } > 450)
        } finally {
            demo.delete()
        }
    }

    @Test fun sixRealFormatsReachTheDecoderAndSeekWithoutReusingPreviousMetadata() {
        val samples=linkedMapOf("River.mp3" to "MP3","Glass.m4a" to "AAC","Cedar.flac" to "FLAC",
            "Amber.opus" to "Opus","Moon.ogg" to "Vorbis","Canyon.wav" to "PCM")
        val files=mutableListOf<File>()
        try {
            samples.entries.forEachIndexed {i,(name,codec)->
                val demo=File(file.parentFile!!,name)
                files+=demo
                driver.context.assets.open("codec-fixture/$name").use { source->demo.outputStream().use { source.copyTo(it) } }
                val track=songs[0].copy(name=name,document=uri(demo),duration=12,bytes=demo.length(),
                    key=(590+i).toString().padStart(24,'8'))
                driver.runOnMainSync {LitzPlayer.play(c,listOf(track))}
                until("playing $name through Media3") {
                    val state=LitzPlayer.state.value
                    state.track?.key==track.key && state.playing && state.position>80L &&
                        LitzPlayer.format.value?.key==track.key
                }
                val format=requireNotNull(LitzPlayer.format.value)
                assertEquals(name,codec,format.codec)
                assertTrue(name,format.sampleRate in setOf(44100,48000))
                assertTrue(name,format.seekable)
                driver.runOnMainSync {LitzPlayer.toggle(c)}
                until("pause $name") {!LitzPlayer.state.value.playing}
                driver.runOnMainSync {LitzPlayer.seek(c,6500)}
                until("seek $name while paused") {LitzPlayer.state.value.position in 5900L..7100L}
                assertFalse(LitzPlayer.state.value.playing)
                assertEquals(track.key,LitzPlayer.state.value.track!!.key)
            }
            assertTrue(MusicProbe.delivery("FLAC","MP3").contains("编码有变化"))
            assertFalse(MusicProbe.delivery("Ogg","Vorbis").contains("编码有变化"))
        } finally {
            driver.runOnMainSync { LitzPlayer.stop(c,true) }
            files.forEach {it.delete()}
        }
    }

    @Test fun transientAudioFocusAndScreenOffTransportKeepOneSession() {
        ui.onNode(hasContentDescription("继续播放") and hasAnyAncestor(hasTestTag("music-strip"))).performClick()
        until("local audio started") { LitzPlayer.state.value.playing }
        val service = requireNotNull(LitzPlayer.service)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).build())
            .setOnAudioFocusChangeListener { }.build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(focus))
            until("pause for temporary loss") { !LitzPlayer.state.value.playing }
        } finally { audio.abandonAudioFocusRequest(focus) }
        until("resume after focus returns") { LitzPlayer.state.value.playing }
        shell("input keyevent KEYCODE_SLEEP")
        until("display off") { !power.isInteractive }
        val start = LitzPlayer.state.value.position
        until("time advances while screen is off") {
            LitzPlayer.state.value.let { it.playing && it.position > start + 1400L }
        }
        mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        until("media next in background") { LitzPlayer.state.value.let { it.index == 2 && it.playing } }
        mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        until("media pause") { !LitzPlayer.state.value.playing }
        val paused = LitzPlayer.state.value.currentId
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        until("display on") { power.isInteractive }
        waitTag("music-strip")
        assertFalse(LitzPlayer.state.value.playing)
        assertEquals(paused, LitzPlayer.state.value.currentId)
        mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        until("explicit resume") { LitzPlayer.state.value.playing }
        assertSame(service, LitzPlayer.service)
        ui.runOnIdle { assertEquals(1, service.sessions.size) }
    }

    @Test fun mediaNotificationUsesMonochromeLitzSmallIconWithoutReplacingControls() {
        ui.runOnIdle { LitzPlayer.toggle(c) }
        until("local audio starts") { LitzPlayer.state.value.playing }
        val manager = c.getSystemService(android.app.NotificationManager::class.java)
        fun matches(sbn: android.service.notification.StatusBarNotification) =
            sbn.packageName == c.packageName &&
                sbn.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID &&
                sbn.notification.getSmallIcon()?.resId == R.drawable.ic_litz_notification &&
                sbn.notification.actions?.isNotEmpty() == true
        until("real media notification uses Litz icon and keeps controls") {
            manager.activeNotifications.any { matches(it) }
        }
        val posted = manager.activeNotifications.first { matches(it) }.notification
        val icon = requireNotNull(posted.getSmallIcon())
        assertEquals(R.drawable.ic_litz_notification, icon.resId)
        assertEquals(c.packageName, icon.resPackage)
        assertEquals(android.app.Notification.CATEGORY_TRANSPORT, posted.category)
        val actions = requireNotNull(posted.actions)
        assertTrue("real media controls must remain", actions.isNotEmpty())
        val service = requireNotNull(LitzPlayer.service)
        val occurrence = LitzPlayer.state.value.currentId
        stopWithLateNotification(service)
        driver.runOnMainSync { LitzPlayer.toggle(c) }
        until("explicit resume restores a single foreground notification for the same occurrence") {
            val live = LitzPlayer.state.value
            val notification = manager.activeNotifications.singleOrNull { matches(it) }?.notification
            live.playing && live.currentId == occurrence && notification != null &&
                (notification.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0
        }
        ui.runOnIdle {
            val restarted = requireNotNull(LitzPlayer.service)
            assertNotSame(service, restarted)
            assertEquals(1, restarted.sessions.size)
        }
    }
}
