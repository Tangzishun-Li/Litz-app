package site.litzs.pulse

import android.graphics.Bitmap
import androidx.compose.material3.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class MusicShelfUiTest {
    @get:Rule val ui = createComposeRule()
    private val key = "a".repeat(24)
    private val list = "b".repeat(24)

    @Test fun playQueuePreservesSelectionAndLoadsEverySongPage():Unit = kotlinx.coroutines.runBlocking {
        val first=Track(key,"听潮","青山","合辑","网易云",45,"song","","",0,"")
        val second=first.copy(key="c".repeat(24),name="等风")
        val third=first.copy(key="d".repeat(24),name="山房")
        val deck=Deck(listOf(first,second,third),1,4210)
        assertEquals(listOf(second,first,third),deck.withNext(first))
        assertEquals(deck.songs,deck.withNext(second))
        var pages=0
        val test=ShelfRequest { _,body ->
            val page=body.getInt("page")
            assertEquals(pages++,page)
            val items=JSONArray()
            (if(page==0)listOf(first,second) else listOf(third)).forEach {
                items.put(JSONObject().put("key",it.key).put("name",it.name).put("kind","song"))
            }
            JSONObject().put("items",items).put("more",page==0).put("selected",list)
                .put("lists",JSONArray().put(JSONObject().put("id",list).put("title","出发").put("count",3)))
        }
        assertEquals(listOf(first.name,second.name,third.name),test.wholePlaylist(SongGroup(list,"出发",3),null,1).map{it.name})
        assertEquals(2,pages)
    }

    @Test fun musicServiceSeeksPausesAndStopsWithModule() {
        val driver=InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val c=driver.targetContext
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val file=File(c.cacheDir,"install/silent-player-test.wav")
        file.parentFile!!.mkdirs()
        // Generate a silent local PCM fixture, no network or music account.
        val n=16000*30
        val bytes=java.nio.ByteBuffer.allocate(44+n).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36+n).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2)
            .putShort(16).put("data".toByteArray()).putInt(n)
        file.writeBytes(bytes.array())
        val uri=androidx.core.content.FileProvider.getUriForFile(c,c.packageName+".install",file)
        val one=Track(key,"听潮","林间","海岸","本机",0,"song","","",0,"",uri.toString())
        val two=one.copy(key="d".repeat(24),name="南亭")
        val pref=c.getSharedPreferences("sections_v3",0)
        val before=Part.MUSIC.enabled(c)
        pref.edit().putBoolean(Part.MUSIC.name,true).apply()
        try {
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.play(c,listOf(one,two)) }
            ui.waitUntil(15000){ LitzPlayer.state.value.duration==30000L && LitzPlayer.state.value.playing }
            ui.onNodeWithText("听潮").assertIsDisplayed()
            ui.runOnIdle { LitzPlayer.toggle(c);LitzPlayer.seek(11200);LitzPlayer.changeMode(c) }
            ui.waitUntil(6000){ LitzPlayer.state.value.position in 11100L..11400L }
            assertFalse(LitzPlayer.state.value.playing)
            assertEquals(QueueMode.ALL,LitzPlayer.state.value.mode)
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(8000) { LitzPlayer.state.value.index==1 && LitzPlayer.state.value.playing }
            ui.onNodeWithText("南亭").assertIsDisplayed()
            pref.edit().putBoolean(Part.MUSIC.name,false).apply()
            ui.waitUntil(5000){ !LitzPlayer.state.value.playing && LitzPlayer.service==null }
        } finally {
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            pref.edit().putBoolean(Part.MUSIC.name,before).apply()
            file.delete()
        }
    }

    private fun snap(label: String) {
        if (InstrumentationRegistry.getArguments().getString("sandbox") != "1") return
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(ctx.getExternalFilesDir(null), "music-$label.png")
        val img = ui.onRoot().captureToImage().asAndroidBitmap()
        file.outputStream().use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun catalogRequiresConfirmation() {
        val calls = mutableListOf<String>()
        val test = ShelfRequest { path, d ->
            assertEquals("/music/catalog", path)
            calls += d.getString("op")
            JSONObject(
                """{"paired":true,"seen":1797106560,"updated":1797106400,"state":"idle","capable":true,"count":158,"matches":158,"size":4389078441,"more":true,"items":[
            {"pos":1,"name":"沿岸","artist":"测试乐团","album":"夏日","format":"flac","bytes":31244832},
            {"pos":2,"name":"慢慢走","artist":"午后","album":"山风","format":"mp3","bytes":9100123},
            {"pos":3,"name":"听潮","artist":"海边","album":"夏日","format":"m4a","bytes":3242334}]}"""
            )
        }
        var searched = ""
        ui.setContent {
            ChajianTheme { Surface(color = Paper) { NasPanel(test, {}) { searched = it } } }
        }
        ui.waitForIdle()
        ui.onNodeWithText("沿岸").assertIsDisplayed()
        snap("nas")
        ui.onNodeWithText("重新扫描").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertEquals(listOf("list"), calls) }
        ui.onNodeWithText("重新扫描").performClick()
        ui.onNodeWithText("同意并扫描一次").performClick()
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(listOf("list", "scan"), calls) }
        ui.onNodeWithText("沿岸").performClick()
        ui.onNodeWithText("查找其他版本").performClick()
        ui.runOnIdle { assertEquals("沿岸 测试乐团", searched) }
        ui.onNodeWithText("清除索引").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertFalse("clear" in calls) }
    }

    @Test
    fun addsSelectionOnce() {
        var saved = ""
        var adds = 0
        val test = ShelfRequest { path, d ->
            assertEquals("/music/playlists", path)
            val put = d.getString("op") == "add"
            if (put) {
                adds++
                assertEquals(key, d.getJSONArray("keys").getString(0))
                assertEquals(list, d.getString("list"))
            }
            JSONObject()
                .put("selected", if (put) list else "")
                .put("added", if (put) 1 else 0)
                .put(
                    "lists",
                    JSONArray().put(JSONObject().put("id", list).put("title", "通勤").put("count", 3)),
                )
        }
        ui.setContent {
            ChajianTheme {
                Surface(color = Paper) {
                    PlaylistsPanel(test, null, listOf(key), {}, { saved = it }, {}, {})
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithText("通勤").performClick()
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(1, adds)
            assertTrue(saved.contains("通勤"))
        }
    }

    @Test
    fun viewSongsAndHandleQueue() {
        var queue = emptyList<String>()
        val test = ShelfRequest { _, d ->
            val k = d.getString("list")
            JSONObject()
                .put("selected", k)
                .put(
                    "lists",
                    JSONArray().put(JSONObject().put("id", list).put("title", "通勤").put("count", 2)),
                )
                .put(
                    "items",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("key", key)
                                .put("name", "沿岸")
                                .put("kind", "song")
                                .put("source", "qq")
                        )
                        .put(
                            JSONObject()
                                .put("key", "c".repeat(24))
                                .put("name", "听潮")
                                .put("artist", "海边")
                                .put("kind", "song")
                                .put("source", "netease")
                        ),
                )
        }
        ui.setContent {
            ChajianTheme {
                Surface(color = Paper) {
                    PlaylistsPanel(test, null, emptyList(), {}, {}, { queue = it }, {})
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithText("通勤").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("听潮").performClick()
        ui.onNodeWithText("换源").assertIsDisplayed()
        ui.mainClock.advanceTimeBy(580)
        ui.waitForIdle()
        snap("list")
        ui.onNodeWithText("整张歌单交给飞牛").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertTrue(queue.isEmpty()) }
        ui.onNodeWithText("整张歌单交给飞牛").performClick()
        ui.onNodeWithText("加入队列").performClick()
        ui.runOnIdle { assertEquals(listOf(key, "c".repeat(24)), queue) }
    }

    @Test
    fun lyricsSeekByTap() {
        var where = -1
        ui.setContent {
            ChajianTheme { TimedLyrics("[00:00]甲\n[00:02.55]乙", 100, true) { where = it } }
        }
        ui.onNodeWithText("乙").performClick()
        ui.runOnIdle { assertEquals(2550, where) }
    }
}
