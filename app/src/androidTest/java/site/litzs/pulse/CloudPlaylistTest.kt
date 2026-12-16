package site.litzs.pulse

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class CloudPlaylistTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()

    private fun item(n: Int, title: String, kind: String = "song") =
        JSONObject().put("key", n.toString(16).padStart(24,'0')).put("source","netease")
            .put("kind",kind).put("name",title).put("duration",if(kind == "song") 210 else 3)
            .put("artist","海岸乐队").put("album","在晴天")
    private fun page(from:Int, to:Int, size:Int) = JSONObject().put("total",size).put("offset",from)
        .put("cursor",if(to<size) "e".repeat(32) else "").put("items",
            JSONArray().also { rows -> for(n in from until to) rows.put(item(n,"曲目 " + (n + 1))) })

    @Test fun shareTextAndPaginationOnlyTransmitAnIdAndTheReturnedCursor():Unit = runBlocking {
        val redacted = neteasePlaylistId("分享歌单 https://music.163.com/#/playlist?id=321&userid=99&code=private")
        assertEquals("321", redacted)
        assertEquals("321", neteasePlaylistId(" 321 "))
        assertEquals("321", neteasePlaylistId("http://y.music.163.com/m/playlist?id=321&user=42。"))
        listOf("file:///playlist?id=321", "https://music.163.com.invalid/playlist?id=321",
            "https://user@music.163.com/playlist?id=321", "https://music.163.com/artist?id=321",
            "https://music.163.com/playlist?id=321&id=123", "-1", "0").forEach { assertNull(neteasePlaylistId(it)) }
        val counts = mutableListOf<Int>()
        val account = AccountLibrary({ r ->
            assertEquals("netease", r.getString("source"))
            assertEquals("account_playlists", r.getString("kind"))
            when (r.getString("op")) {
                "shared" -> {
                    assertEquals(4, r.length())
                    assertEquals("321", r.getString("playlist"))
                    page(0,120,121)
                }
                "more" -> {
                    assertEquals(5,r.length())
                    assertEquals(120,r.getInt("offset"))
                    assertEquals("e".repeat(32),r.getString("cursor"))
                    page(120,121,121)
                }
                else -> error("unexpected operation")
            }
        }, { _, _ -> error("read only") })
        val card = AccountCard("分享歌单", publicId = redacted)
        account.tracks(card) { batch, total ->
            assertEquals(121, total)
            counts += batch.size
            assertEquals("曲目 " + batch.size, batch.last().name)
        }
        assertEquals(listOf(120,121), counts)
        val partial = AccountLibrary({ r -> if (r.optInt("offset") == 0) page(0,120,122) else page(120,121,121) },
            { _, _ -> error("read only") })
        counts.clear()
        assertTrue(runCatching { partial.tracks(card) { rows, _ -> counts += rows.size } }.isFailure)
        assertEquals(listOf(120),counts)
    }

    private fun frame(name: String) {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        ui.waitForIdle()
        android.os.SystemClock.sleep(500)
        val driver = InstrumentationRegistry.getInstrumentation()
        val folder = File(driver.targetContext.getExternalFilesDir(null),"cloud-fixtures").apply { mkdirs() }
        val bmp = checkNotNull(driver.uiAutomation.takeScreenshot())
        try {
            File(folder,"$name.png").outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG,100,it)) }
        } finally { bmp.recycle() }
    }

    @Test fun homeOpensAccountAndDropsPrivateResultsWhenUnpaired() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val client = AccountLibrary({ request ->
            assertEquals("lists", request.getString("op"))
            reads.incrementAndGet()
            JSONObject().put("items", JSONArray().put(item(804, "树梢的风", "playlist"))).put("state", "ready")
        }, { _, _ -> error("read only") })
        val settings = androidx.compose.runtime.mutableStateOf(
            SettingsState(pairing = Pairing("https://fixture.invalid", "", "")))
        ui.setContent { ChajianTheme { MusicDesk(settings.value, false, account = client) } }
        ui.onNodeWithText("网易云歌单").performClick()
        ui.waitUntil(12_000) { ui.onAllNodesWithText("树梢的风").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("树梢的风").assertIsDisplayed()
        ui.onNodeWithContentDescription("搜索公开歌单").assertHasClickAction()
        ui.runOnIdle { settings.value = SettingsState() }
        ui.waitUntil(12_000) { ui.onAllNodesWithText("查看我喜欢").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("树梢的风").assertDoesNotExist()
        assertEquals(1, reads.get())
    }

    @Test fun likesOpenAsTracksAndQueuingRequiresExplicitConfirmation() {
        val liked = item(801, "听众喜欢的音乐", "playlist")
        val cards = JSONArray().put(item(800, "公路傍晚", "playlist")).put(liked)
            .put(item(802, "给周末的信", "playlist"))
        val writes = CopyOnWriteArrayList<Pair<String,List<String>>>()
        val played = AtomicReference<List<Track>>()
        val tracks = JSONArray().put(item(901, "雨后")).put(item(902, "橘子汽水")).put(item(903, "天台"))
        val client = AccountLibrary({ r ->
            when (r.getString("op")) {
                "lists" -> JSONObject().put("items", cards).put("state","ready")
                "open" -> {
                    check(liked.getString("key") == r.getString("key"))
                    JSONObject().put("items", tracks).put("total",3).put("offset",0)
                }
                else -> error("unexpected operation")
            }
        }, { op, keys -> writes.add(op to keys); keys.size })
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(client,{}) { rows,_ -> played.set(rows) } } }
        fun shown(title: String) {
            ui.waitUntil(12_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(title).assertIsDisplayed()
        }
        shown("我喜欢的音乐")
        assertTrue(ui.onNodeWithText("我喜欢的音乐").fetchSemanticsNode().boundsInRoot.top <
            ui.onNodeWithText("公路傍晚").fetchSemanticsNode().boundsInRoot.top)
        frame("collections")
        ui.onNodeWithContentDescription("收藏歌单 我喜欢的音乐").performClick()
        shown("已加入服务器收藏")
        assertEquals(listOf("save" to listOf(liked.getString("key"))),writes.toList())
        ui.onNodeWithText("我喜欢的音乐").performClick()
        shown("橘子汽水")
        frame("songs")
        ui.onNodeWithTag("cloud-play").performClick()
        assertEquals(listOf("雨后","橘子汽水","天台"),played.get().map { it.name })
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("橘子汽水").performClick()
        ui.onNodeWithText("交给飞牛").performClick()
        ui.onNodeWithText("取消").performClick()
        assertEquals(1,writes.size)
        ui.onNodeWithText("交给飞牛").performClick()
        ui.onNodeWithText("加入队列").performClick()
        ui.waitUntil(5000) { writes.size == 2 }
        assertEquals("queue" to listOf(tracks.getJSONObject(1).getString("key")), writes.last())
    }

    @Test fun automaticFollowRequiresConsentAndManualHistoryStillNeedsASelection() {
        val liked = item(807, "我喜欢的音乐", "playlist")
        val changes = CopyOnWriteArrayList<String>()
        val tasks = CopyOnWriteArrayList<List<String>>()
        val revision = "f".repeat(32)
        var status = "off"
        val api = AccountLibrary(
            request = { input ->
                when (input.getString("op")) {
                    "lists" -> JSONObject().put("items", JSONArray().put(liked)).put("state", "ready")
                    "open" -> page(20, 23, 3).put("offset", 0)
                    else -> error("unexpected request")
                }
            },
            control = { action, keys ->
                assertEquals("queue", action)
                tasks.add(keys)
                keys.size
            },
            followRequest = { request ->
                val op = request.getString("op")
                assertTrue(request.toString().toByteArray().size < 4096)
                assertEquals(liked.getString("key"), request.getString("key"))
                if (op != "state") {
                    assertEquals(3, request.length())
                    assertEquals(revision, request.getString("revision"))
                    changes.add(op)
                    status = when (op) {
                        "start", "resume", "check" -> "active"
                        "pause" -> "paused"
                        "stop" -> "off"
                        else -> error("unexpected mutation")
                    }
                } else assertEquals(2, request.length())
                JSONObject().put("state", status).put("revision", revision)
                    .put("queuePaused", false).put("baseline", 3)
                    .put("checked", 1_780_000_000L).put("success", 1_780_000_000L)
                    .put("added", 0).put("skipped", 0).put("pending", 0)
            },
        )
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(api, {}) { _, _ -> } } }
        fun tap(title: String, scroll: Boolean = false) {
            ui.waitUntil(10_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            val node = ui.onNodeWithText(title)
            if (scroll) node.performScrollTo()
            node.performClick()
        }
        tap("我喜欢的音乐")
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("playlist-follow").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("playlist-follow").performClick()
        tap("收起")
        assertTrue(changes.isEmpty())
        ui.onNodeWithTag("playlist-follow").performClick()
        tap("仅同步新增歌曲")
        ui.waitUntil(10_000) { ui.onAllNodesWithText("立即检查").fetchSemanticsNodes().isNotEmpty() }
        frame("follow")
        tap("立即检查")
        tap("暂停检查", true)
        tap("恢复检查", true)
        tap("关闭同步", true)
        tap("返回")
        assertEquals(listOf("start", "check", "pause", "resume"), changes.toList())
        tap("关闭同步", true)
        tap("确认关闭")
        tap("选择历史歌曲", true)
        assertEquals("stop", changes.last())
        assertTrue(tasks.isEmpty())
        tap("曲目 21")
        tap("交给飞牛")
        tap("加入队列")
        ui.waitUntil(5_000) { tasks.isNotEmpty() }
        assertEquals(listOf(listOf(item(20, "曲目 21").getString("key"))), tasks.toList())
    }

    @Test fun missingReceiverRequiresAnExplicitPairingTapAndNeverStartsSync() {
        val requests = CopyOnWriteArrayList<String>()
        val codes = CopyOnWriteArrayList<String>()
        val card = item(808, "我的歌单", "playlist")
        val api = AccountLibrary(
            request = { input ->
                when (input.getString("op")) {
                    "lists" -> JSONObject().put("items", JSONArray().put(card)).put("state", "ready")
                    "open" -> page(0, 3, 3)
                    else -> error("unexpected request")
                }
            },
            control = { _, _ -> error("unused") },
            followRequest = { request ->
                requests.add(request.getString("op"))
                JSONObject().put("state", "pair")
            },
            issueNasCode = {
                codes.add("pair")
                LinkCode("fixture", "A".repeat(20), 1_800_000_000L)
            },
        )
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(api, {}) { _, _ -> } } }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("我的歌单").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("我的歌单").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("playlist-follow").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("playlist-follow").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("生成飞牛配对码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("生成飞牛配对码").performScrollTo().assertIsDisplayed().assertHasClickAction()
        frame("receiver")
        ui.onNodeWithText("仅同步新增歌曲").assertDoesNotExist()
        assertTrue(codes.isEmpty())
        ui.onNodeWithText("生成飞牛配对码").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("复制配对码").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("pair"), codes.toList())
        assertTrue(requests.isNotEmpty() && requests.all { it == "state" })
    }
}
