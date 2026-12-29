package site.litzs.pulse

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

internal fun captureMusicFrame(name: String) {
    check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
    check(PhoneIdentity.HUB == "https://test.invalid/pulse")
    android.os.SystemClock.sleep(500)
    val driver = InstrumentationRegistry.getInstrumentation()
    val folder = File(driver.targetContext.getExternalFilesDir(null), "cloud-fixtures").apply { mkdirs() }
    val bmp = checkNotNull(driver.uiAutomation.takeScreenshot())
    try {
        File(folder, "$name.png").outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally { bmp.recycle() }
}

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
                    // Public links have no scope on the first page. A continuation can
                    // still include the gateway's active private authorization generation.
                    page(120,121,121).put("scope", "c".repeat(32))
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
        assertTrue(account.cache.hearts.value.isEmpty())
        assertNull(account.cache.catalog.value)
        val partial = AccountLibrary({ r -> if (r.optInt("offset") == 0) page(0,120,122) else page(120,121,121) },
            { _, _ -> error("read only") })
        counts.clear()
        assertTrue(runCatching { partial.tracks(card) { rows, _ -> counts += rows.size } }.isFailure)
        assertEquals(listOf(120),counts)
    }

    private fun frame(name: String) {
        ui.waitForIdle()
        captureMusicFrame(name)
    }

    private fun catalog(scope: String? = null) = JSONObject().put("state", "ready")
        .put("items", JSONArray().put(item(801, "我喜欢的音乐", "playlist"))
            .put(item(802, "窗外", "playlist"))).put("scope", scope)

    private fun single(n: Int, name: String) = JSONObject().put("total", 1).put("offset", 0)
        .put("items", JSONArray().put(item(n, name)))

    @Test fun encryptedCacheReopensWithoutNetworkAndNeverPersistsTransportFields(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "synthetic-cloud-playlists"
        val disk = PlaylistVault(context, owner)
        val instant = 1_780_000_000_000L
        val generation = "a".repeat(32)
        val calls = CopyOnWriteArrayList<String>()
        val api = AccountLibrary({ request ->
            val op = request.getString("op")
            calls.add(op)
            when (op) {
                "lists" -> catalog(generation)
                "open" -> page(0, 120, 121).put("scope", generation).also {
                    val songs = it.getJSONArray("items")
                    songs.getJSONObject(0).put("name", "回到海边").put("state", "working").put("size", 42L)
                        .put("stream", "discard").put("cover", "https://p1.music.126.net/a.jpg?token=discard")
                    songs.getJSONObject(1).put("cover", "https://p2.music.126.net/album.jpg")
                    songs.getJSONObject(2).put("cover", "https://p1.music.126.net/audio.mp3")
                }
                "more" -> page(120, 121, 121).put("scope", generation)
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") }, cache = CloudCache(disk, now = { instant }))
        disk.erase()
        try {
            api.syncHearts()
            repeat(5) { api.syncHearts() }
            assertEquals(listOf("lists","open","more"), calls.toList())
            assertEquals(121, api.cache.hearts.value.size)
            val another = PlaylistVault(context, owner + "-other")
            assertNull(another.index())
            val reopened = AccountLibrary({ error("warm cache must not need a connection") },
                { _, _ -> error("read only") },
                cache = CloudCache(PlaylistVault(context, owner), now = { instant + 5000L }))
            val index = reopened.directory()
            val shown = mutableListOf<CloudSongsPage>()
            reopened.songs(index.card(index.cards.first())) { shown.add(it) }
            val restored = shown.single()
            assertEquals(121, restored.rows.size)
            assertEquals("回到海边", restored.rows.first().name)
            assertEquals("曲目 121", restored.rows.last().name)
            assertEquals("", restored.rows.first().state)
            assertEquals(0L, restored.rows.first().bytes)
            assertEquals("", restored.rows.first().cover)
            assertEquals("https://p2.music.126.net/album.jpg", restored.rows[1].cover)
            assertEquals("", restored.rows[2].cover)
            assertEquals(api.cache.hearts.value, reopened.cache.hearts.value)
            val cached = File(context.cacheDir, "netease-lists-" + site.litzs.pulse.reader.digest(owner))
                .listFiles().orEmpty()
            assertEquals(2, cached.size)
            for (file in cached) {
                val raw = file.readBytes().decodeToString()
                assertFalse(raw.contains("回到海边") || raw.contains("我喜欢的音乐") || raw.contains(generation))
            }
        } finally { disk.erase() }
    }

    @Test fun refreshKeepsLastCompletePlaylistAcrossAPartialFailureAndCoalescesRequests(): Unit = runBlocking {
        var time = 1_780_000_000_000L
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val second = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> catalog() // previous service, without account generation
                "open" -> when (opens.incrementAndGet()) {
                    1 -> single(350, "上一版")
                    2 -> { second.complete(Unit); release.await(); page(0, 120, 121) }
                    else -> single(351, "完整新版")
                }
                "more" -> throw java.io.IOException()
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") }, cache = CloudCache(now = { time }))
        val index = api.directory()
        val card = index.card(index.cards.first())
        assertTrue(index.scope.isEmpty())
        api.songs(card) {}
        time += 61_000L
        val display = mutableListOf<List<String>>()
        val refresh = async { runCatching { api.songs(card) { display.add(it.rows.map(Track::name)) } } }
        withTimeout(8000) { second.await() }
        assertEquals(listOf(listOf("上一版")), display)
        release.complete(Unit)
        assertTrue(refresh.await().exceptionOrNull() is java.io.IOException)
        assertEquals(listOf(listOf("上一版")), display)
        assertEquals(setOf(item(350, "").getString("key")), api.cache.hearts.value)
        listOf(async { api.songs(card) {} }, async { api.songs(card) {} }).awaitAll()
        assertEquals(3, opens.get())
        assertEquals(setOf(item(351, "").getString("key")), api.cache.hearts.value)
    }

    @Test fun onlyVerifiedGenerationsCanReopenAndAnEmptyDirectoryDoesNotRevokeOne(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val disk = PlaylistVault(context, "synthetic-verified-generations")
        val scope = "f".repeat(32)
        var directory = catalog(scope)
        var pageScope: String? = scope
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> directory
                "open" -> single(opens.incrementAndGet(), "海风").put("scope", pageScope)
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") }, cache = CloudCache(disk))
        suspend fun readFirst(): CloudIndex {
            val index = api.directory(force = true)
            api.songs(index.card(index.cards.first())) {}
            return index
        }
        disk.erase()
        try {
            val first = readFirst()
            directory = JSONObject().put("state", "empty_or_signed_out").put("scope", scope)
                .put("items", JSONArray())
            assertTrue(runCatching { api.directory(force = true) }.exceptionOrNull() is CloudDirectoryEmpty)
            assertEquals(first, api.cache.catalog.value)
            assertEquals(scope, CloudCache(disk).restore()?.scope)
            assertEquals(1, api.cache.hearts.value.size)
            directory = catalog()
            pageScope = null
            val legacy = readFirst()
            api.songs(legacy.card(legacy.cards.first())) { assertEquals("海风", it.rows.single().name) }
            assertEquals(2, opens.get())
            assertEquals(1, api.cache.hearts.value.size)
            assertNull(CloudCache(disk).restore())
            for (invalid in listOf("short", "A".repeat(32), JSONObject.NULL)) {
                pageScope = scope
                directory = catalog(scope)
                readFirst()
                assertNotNull(CloudCache(disk).restore())
                directory = catalog().put("scope", invalid)
                assertTrue(runCatching { api.directory(force = true) }.exceptionOrNull() is CloudAccountChanged)
                assertNull(CloudCache(disk).restore())
                assertTrue(api.cache.hearts.value.isEmpty())
            }
            directory = catalog(scope)
            readFirst()
            directory = catalog("")
            assertTrue(api.directory(force = true).cards.isEmpty())
            assertNull(CloudCache(disk).restore())
            assertTrue(api.cache.hearts.value.isEmpty())
        } finally { disk.erase() }
    }

    @Test fun disablingMusicDuringARefreshCannotReplaceTheLastUsableSnapshot(): Unit = runBlocking {
        val generation = "c".repeat(32)
        val enabled = java.util.concurrent.atomic.AtomicBoolean(true)
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> catalog(generation)
                "open" -> {
                    val n = opens.incrementAndGet()
                    if (n == 2) enabled.set(false)
                    single(n, "版本 " + n).put("scope", generation)
                }
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") }, cache = CloudCache(active = { enabled.get() }))
        val index = api.directory()
        val card = index.card(index.cards.first())
        api.songs(card) {}
        val shown = mutableListOf<String>()
        val refresh = runCatching {
            api.songs(card, force = true) { shown.add(it.rows.single().name) }
        }
        assertTrue(refresh.exceptionOrNull() is CloudAccountChanged)
        assertEquals(listOf("版本 1"), shown)
        assertTrue(runCatching { api.directory() }.exceptionOrNull() is CloudAccountChanged)
        enabled.set(true)
        api.songs(card) { shown.add(it.rows.single().name) }
        assertEquals(listOf("版本 1", "版本 1"), shown)
        assertEquals(2, opens.get())
    }

    @Test fun differentOrMissingGenerationOnAContinuationDiscardsEveryPrivatePage(): Unit = runBlocking {
        val generation = "a".repeat(32)
        for (changed in listOf(null, "", "bad", "f".repeat(32))) {
            val api = AccountLibrary({ request ->
                when (request.getString("op")) {
                    "lists" -> catalog(generation)
                    "open" -> page(0,120,121).put("scope", generation)
                    "more" -> page(120,121,121).put("scope", changed)
                    else -> error("unexpected request")
                }
            }, { _, _ -> error("read only") })
            val index = api.directory()
            val result = runCatching {
                api.songs(index.card(index.cards.first())) { assertFalse(it.complete) }
            }
            assertTrue(result.exceptionOrNull() is CloudAccountChanged)
            assertNull(api.cache.catalog.value)
            assertTrue(api.cache.hearts.value.isEmpty())
        }
    }

    @Test fun accountRotationInvalidatesLatePagesAndAnUncertainRebindErasesBeforeSending(): Unit = runBlocking {
        var generation = "a".repeat(32)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> catalog(generation)
                "open" -> {
                    val original = generation
                    started.complete(Unit)
                    finish.await()
                    single(420, "仅属于之前的账号").put("scope", original)
                }
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") })
        val first = api.directory()
        val stale = async { runCatching { api.songs(first.card(first.cards.first())) { fail("late result") } } }
        withTimeout(8000) { started.await() }
        generation = "b".repeat(32)
        val next = api.directory(force = true)
        finish.complete(Unit)
        assertTrue(stale.await().exceptionOrNull() is CloudAccountChanged)
        assertTrue(api.cache.hearts.value.isEmpty())
        api.songs(next.card(next.cards.first())) {}
        assertEquals(1, api.cache.hearts.value.size)
        val link = NeteaseLink("https://fixture.invalid/pulse-edge", api.cache) {
            assertNull(api.cache.catalog.value)
            assertTrue(api.cache.hearts.value.isEmpty())
            assertTrue(runCatching { api.directory() }.exceptionOrNull() is CloudAccountChanged)
            throw java.io.IOException()
        }
        val status = NeteaseStatus(true, "f".repeat(64), 2L, false)
        assertTrue(runCatching { link.change(status, null) }.exceptionOrNull() is java.io.IOException)
        assertNull(api.cache.catalog.value)
        generation = ""
        assertTrue(api.directory().cards.isEmpty())
    }

    @Test fun exactProviderIdentityAndVerifiedNasCopiesOnlyUseOneRedHeart() {
        fun songKey(n: Int) = site.litzs.pulse.reader.digest("song|netease|" + n).take(24)
        fun songPage(n: Int) = single(n, "归途").also {
            it.getJSONArray("items").getJSONObject(0).put("key", songKey(n))
        }
        val id = songKey(944)
        val track = Track.parse(songPage(944)).single()
        val copy = track.copy(source = "飞牛", key = "nas-copy", document = "litz-nas:room:01")
        assertEquals(id, track.cloudSongKey(emptyMap()))
        assertNull(track.copy(source = "qq").cloudSongKey(emptyMap()))
        assertNull(copy.cloudSongKey(emptyMap()))
        assertEquals(id, copy.cloudSongKey(mapOf(id to copy.key)))
        assertNull(copy.cloudSongKey(mapOf(id to copy.key, "f".repeat(24) to copy.key)))
        val generation = "b".repeat(32)
        val card = item(801, "", "playlist").getString("key")
        val other = songKey(945)
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val opened = CopyOnWriteArrayList<String>()
        val remote = AtomicReference(944)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        ui.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        // Intercept the actual intent locally. No browser or provider app is launched.
        val context = object : ContextWrapper(c) {
            override fun startActivity(intent: Intent) {
                assertEquals(Intent.ACTION_VIEW, intent.action)
                opened.add(requireNotNull(intent.dataString))
            }
        }
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> catalog(generation).put("heartKey", card)
                "open" -> {
                    check(request.getString("key") == card)
                    songPage(remote.get()).put("scope", generation)
                }
                "song" -> {
                    assertEquals(generation, request.getString("scope"))
                    val key = request.getString("key")
                    val number = when (key) {
                        id -> "944"
                        other -> "945"
                        else -> error("wrong song")
                    }
                    JSONObject().put("scope", generation).put("key", key).put("songId", number)
                }
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") })
        val selected = androidx.compose.runtime.mutableStateOf(track)
        var panelClosed = false
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalLifecycleOwner provides owner) {
                ChajianTheme {
                    val favorite = rememberCloudFavorite(null, selected.value, api)
                    androidx.compose.foundation.layout.Column {
                        PlayerFavoriteButton(favorite)
                        PlayerFavoriteButton(favorite) { panelClosed = true }
                    }
                }
            }
        }
        val hearts = ui.onAllNodesWithContentDescription("已在网易云收藏")
        ui.waitUntil(8000) { hearts.fetchSemanticsNodes().size == 2 }
        hearts.assertCountEquals(2)
        assertTrue(opened.isEmpty())
        hearts[0].assertIsEnabled().performClick()
        ui.waitUntil(8000) { opened.size == 1 }
        ui.runOnIdle { assertFalse(panelClosed) }
        hearts[1].assertIsEnabled().performClick()
        ui.waitUntil(8000) { opened.size == 2 }
        ui.runOnIdle { assertTrue(panelClosed) }
        assertEquals(List(2) { "https://music.163.com/song?id=944" }, opened.toList())
        assertFalse(runBlocking { ListeningLibrary.lookup(c, id)?.liked == true })
        ui.runOnIdle { selected.value = track.copy(key = other) }
        val unliked = ui.onAllNodesWithContentDescription("去网易云收藏")
        ui.waitUntil(8000) { unliked.fetchSemanticsNodes().size == 2 }
        hearts.assertCountEquals(0)
        unliked[0].assertIsEnabled().performClick()
        ui.waitUntil(8000) { opened.size == 3 }
        assertEquals("https://music.163.com/song?id=945", opened.last())
        unliked[1].assertIsEnabled()
        assertFalse(runBlocking { ListeningLibrary.lookup(c, other)?.liked == true })
        assertEquals(setOf(id), api.cache.hearts.value)
        ui.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            remote.set(945)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        ui.waitUntil(8000) { api.cache.hearts.value == setOf(other) && hearts.fetchSemanticsNodes().size == 2 }
        unliked.assertCountEquals(0)
        assertFalse(runBlocking { ListeningLibrary.lookup(c, other)?.liked == true })
        ui.runOnIdle { selected.value = track.copy(source = "qq") }
        unliked.assertCountEquals(0)
        hearts.assertCountEquals(0)
        ui.onNodeWithContentDescription("喜欢").assertDoesNotExist()
        ui.onNodeWithContentDescription("加入本机收藏").assertDoesNotExist()
        assertEquals(3, opened.size)
    }

    @Test fun cloudHeartsShowInOtherListsAndRefreshDoesNotRedirectAMultiSelection() {
        val generation = "b".repeat(32)
        val cards = catalog(generation)
        val heart = cards.getJSONArray("items").getJSONObject(0).getString("key")
        val selected = CopyOnWriteArrayList<String>()
        val refreshed = CompletableDeferred<Unit>()
        val count = java.util.concurrent.atomic.AtomicInteger()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> cards
                "open" -> {
                    val row = if (request.getString("key") == heart || count.incrementAndGet() == 1)
                        single(177, "河岸")
                    else single(178, "长桥").also { refreshed.complete(Unit) }
                    row.put("scope", generation)
                }
                else -> error("unexpected request")
            }
        }, { action, keys -> assertEquals("queue", action); selected.addAll(keys); keys.size })
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(api, {}) { _, _ -> } } }
        ui.waitUntil(8000) { ui.onAllNodesWithText("窗外").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("窗外").performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithContentDescription("已在网易云收藏 河岸").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("已在网易云收藏 河岸").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithContentDescription("加入本机收藏 河岸").assertDoesNotExist()
        ui.onNodeWithText("写入位置", substring = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("河岸").performClick()
        ui.onNodeWithContentDescription("刷新歌单曲目").performClick()
        ui.waitUntil(8000) { refreshed.isCompleted && api.cache.hearts.value.isNotEmpty() }
        ui.onNodeWithText("河岸").assertIsDisplayed()
        ui.onNodeWithContentDescription("服务器收藏所选").assertDoesNotExist()
        ui.onNodeWithText("交给飞牛").assertIsEnabled().performClick()
        ui.waitUntil(8000) { ui.onAllNodes(hasText("加入队列") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("河岸 · 海岸乐队").assertExists()
        assertTrue(selected.isEmpty())
        ui.onNodeWithText("加入队列").performClick()
        ui.waitUntil(8000) { selected.isNotEmpty() }
        assertEquals(listOf(item(177, "").getString("key")), selected.toList())
        ui.onNodeWithContentDescription("完成多选").performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("长桥").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("河岸").assertDoesNotExist()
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
        ui.waitUntil(12_000) { ui.onAllNodesWithText("请先连接音乐服务并授权网易云").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("查看本机收藏").assertDoesNotExist()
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
        shown("网易云收藏")
        assertTrue(ui.onNodeWithText("网易云收藏").fetchSemanticsNode().boundsInRoot.top <
            ui.onNodeWithText("公路傍晚").fetchSemanticsNode().boundsInRoot.top)
        frame("collections")
        ui.onNodeWithContentDescription("收藏歌单", substring = true).assertDoesNotExist()
        ui.onNodeWithText("账号授权").assertIsEnabled()
        assertTrue(writes.isEmpty())
        ui.onNodeWithText("网易云收藏").performClick()
        shown("橘子汽水")
        ui.onNodeWithText("网易云收藏").assertIsDisplayed()
        ui.onNodeWithText("写入位置", substring = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("操作 橘子汽水").performClick()
        ui.onNodeWithText("添加到 Litz 歌单").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("加入服务器收藏").assertDoesNotExist()
        ui.onNodeWithText("移出本机收藏").assertDoesNotExist()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        frame("songs")
        ui.onNodeWithTag("cloud-play").performClick()
        assertEquals(listOf("雨后","橘子汽水","天台"),played.get().map { it.name })
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("橘子汽水").performClick()
        ui.onNodeWithText("交给飞牛").assertIsEnabled().performClick()
        shown("取消")
        ui.onNodeWithText("取消").performClick()
        assertTrue(writes.isEmpty())
        ui.onNodeWithText("交给飞牛").performClick()
        shown("加入队列")
        ui.waitUntil(5000) {
            ui.onAllNodes(hasText("加入队列") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("加入队列").performClick()
        ui.waitUntil(5000) { writes.size == 1 }
        assertEquals("queue" to listOf(tracks.getJSONObject(1).getString("key")), writes.single())
        ui.onNodeWithContentDescription("完成多选").performClick()
        ui.onNodeWithContentDescription("返回上一级").performClick()
        shown("公路傍晚")
        ui.onNode(hasText("网易云收藏") and hasAnyAncestor(hasTestTag("cloud-cards"))).assertIsDisplayed()
    }

    @Test fun manualQueueQualityOptionsSubmitChosenTierAndShowUnavailableReasons() {
        val liked = item(861, "听众喜欢的音乐", "playlist")
        val tracks = JSONArray().put(item(961, "雨后")).put(item(962, "橘子汽水"))
        val card = JSONObject().put("state", "ready").put("items", JSONArray().put(liked))
        val writes = CopyOnWriteArrayList<Triple<String, List<String>, String?>>()
        val probed = CopyOnWriteArrayList<String>()
        val support = MusicQualitySupport.parse(JSONObject()
            .put("manual", true)
            .put("note", "")
            .put("options", JSONArray()
                .put(JSONObject().put("value", "auto").put("available", true).put("maxDuration", 900))
                .put(JSONObject().put("value", "standard").put("available", true).put("maxDuration", 900))
                .put(JSONObject().put("value", "higher").put("available", true).put("maxDuration", 360))
                .put(JSONObject().put("value", "high").put("available", true).put("maxDuration", 360))
                .put(JSONObject().put("value", "lossless").put("available", true)))
            .put("receiver", JSONObject().put("formats", JSONArray().put("mp3"))))!!
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> card
                "open" -> JSONObject().put("items", tracks).put("total", 2).put("offset", 0)
                else -> error("unexpected operation")
            }
        }, { _, _ -> error("quality control should be used") },
            qualityKeysProbe = { keys -> probed.addAll(keys); support },
            qualityControl = { action, keys, quality ->
                writes.add(Triple(action, keys, quality))
                keys.size
            })
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(api, {}) { _, _ -> } } }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("网易云收藏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("网易云收藏").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("橘子汽水").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("橘子汽水").performClick()
        ui.onNodeWithText("交给飞牛").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("入库音质").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("较高品质 192k").assertExists()
        ui.onNodeWithText("无损音质").assertDoesNotExist()
        ui.onNodeWithTag("quality-lossless").assertDoesNotExist()
        ui.onNodeWithText("无损本批关闭", substring = true).assertExists()
        ui.onNodeWithTag("quality-higher").performScrollTo().performClick()
        ui.onNodeWithText("当前选择：较高品质 192k").assertExists()
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("加入队列") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("加入队列").performClick()
        ui.waitUntil(5_000) { writes.size == 1 }
        assertEquals(listOf(tracks.getJSONObject(1).getString("key")), probed.toList())
        assertEquals(Triple("queue", listOf(tracks.getJSONObject(1).getString("key")), "higher"),
            writes.single())
    }

    @Test fun legacyQueueDialogStatesNoManualQualityAndKeepsSafeAutoRequest() {
        val liked = item(871, "旧服务喜欢", "playlist")
        val tracks = JSONArray().put(item(971, "旧服务曲目"))
        val card = JSONObject().put("state", "ready").put("items", JSONArray().put(liked))
        val writes = CopyOnWriteArrayList<List<String>>()
        val qualityWrites = CopyOnWriteArrayList<String>()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> card
                "open" -> JSONObject().put("items", tracks).put("total", 1).put("offset", 0)
                else -> error("unexpected operation")
            }
        }, { _, keys -> writes.add(keys); keys.size },
            qualityControl = { _, _, _ -> qualityWrites.add("unexpected"); 0 })
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(api, {}) { _, _ -> } } }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("旧服务喜欢").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("旧服务喜欢").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("旧服务曲目").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("旧服务曲目").performClick()
        ui.onNodeWithText("交给飞牛").performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText("当前服务器不支持手动音质选择", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("较高品质 192k").assertDoesNotExist()
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("加入队列") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("加入队列").performClick()
        ui.waitUntil(5_000) { writes.size == 1 }
        assertEquals(listOf(tracks.getJSONObject(0).getString("key")), writes.single())
        assertTrue(qualityWrites.isEmpty())
    }

    @Test fun queueStatusKeepsSelectedActualDowngradeAndQualityFailureReasons() {
        val done = Track.parse(JSONObject().put("items", JSONArray().put(
            item(951, "降档曲目").put("state", "done").put("quality", "high")
                .put("actualQuality", "standard")
                .put("qualityNote", "已降档：所选 高品质 320k，实际 标准音质 128k")))).single()
        assertEquals("high", done.quality)
        assertEquals("standard", done.actualQuality)
        assertTrue(done.qualitySummary.contains("已降档"))
        assertTrue(done.qualitySummary.contains("标准音质 128k"))
        val auto = done.copy(quality = "auto", actualQuality = "high",
            qualityNote = "自动档：实际 高品质 320k")
        assertTrue(auto.qualitySummary.startsWith("自动档"))
        assertTrue(auto.qualitySummary.contains("高品质 320k"))
        val upgraded = done.copy(quality = "standard", actualQuality = "high", qualityNote = "")
        assertTrue(upgraded.qualitySummary.contains("已升档"))
        assertFalse(upgraded.qualitySummary.contains("已降档"))
        val downgraded = done.copy(quality = "high", actualQuality = "standard", qualityNote = "")
        assertTrue(downgraded.qualitySummary.contains("已降档"))
        assertFalse(downgraded.qualitySummary.contains("已升档"))
        listOf(
            "quality_rights" to "无权",
            "quality_paid" to "付费",
            "quality_preview" to "试听",
            "quality_limit" to "上限",
            "quality_receiver" to "接收端",
            "quality_format" to "格式",
            "quality_lossless_disabled" to "无损",
        ).forEach { (detail, expected) ->
            assertTrue(done.copy(state = "failed", detail = detail).issue.contains(expected))
        }
        val support = MusicQualitySupport.parse(JSONObject().put("manual", true)
            .put("options", JSONArray()
                .put(JSONObject().put("value", "auto").put("available", true))
                .put(JSONObject().put("value", "high").put("available", true))
                .put(JSONObject().put("value", "lossless").put("available", true))))!!
        assertNull(support.option("lossless"))
        assertTrue(support.options.none { it.value == "lossless" })
        assertEquals(listOf("auto", "high"), support.options.map { it.value })
        assertEquals("", musicQualityLabel("lossless"))
        assertTrue(musicQualityDowngraded("high", "standard"))
        assertFalse(musicQualityDowngraded("standard", "high"))
    }

    @Test fun cookieParsingIsBoundedAndOnlyRetainsLoginFieldsUntilConsumed() {
        val clip = "Cookie: MUSIC_U=demo+abc==; __csrf=s%2F1; ignored=do-not-forward; NMTID=t"
        val token = checkNotNull(NeteaseInput.parse(clip))
        assertEquals(3, token.fields)
        assertFalse(token.toString().contains("demo"))
        assertEquals("MUSIC_U=demo+abc==; __csrf=s%2F1; NMTID=t", token.consume())
        assertTrue(runCatching { token.consume() }.isFailure)
        val lines = "Set-Cookie: MUSIC_U=fixture; HttpOnly; Secure; Domain=.music.163.com\r\n__csrf=abc; Path=/"
        assertEquals("MUSIC_U=fixture; __csrf=abc", NeteaseInput.parse(lines)?.consume())
        val array = JSONArray().put(JSONObject().put("name", "MUSIC_U").put("value", "sample")
            .put("domain", ".music.163.com"))
        assertEquals("MUSIC_U=sample", NeteaseInput.parse(array.toString())?.consume())
        array.getJSONObject(0).put("domain", "music.163.com.invalid")
        listOf(null, "", "__csrf=only", "MUSIC_U=", "MUSIC_U=x; MUSIC_U=y",
            "MUSIC_U=x\r\nAuthorization: extra", "MUSIC_U=x\nHost: outside", "MUSIC_U=has spaces",
            array.toString(), "MUSIC_U=" + "x".repeat(3501)).forEach { assertNull(NeteaseInput.parse(it)) }
        assertEquals(NeteaseLink.UPGRADE, NeteaseLink.failure(404, ""))
        assertFalse(NeteaseLink.failure(500, "private").contains("private"))
    }

    @Test fun authorizationIsManualMaskedAndConfirmedForEachChange() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val writes = CopyOnWriteArrayList<String>()
        val captured = AtomicReference<ByteArray>()
        val linked = androidx.compose.runtime.mutableStateOf(false)
        val open = androidx.compose.runtime.mutableStateOf(true)
        val link = NeteaseLink("https://fixture.invalid/pulse-edge") { raw ->
            val request = JSONObject(raw.toString(Charsets.UTF_8))
            val reply = JSONObject().put("version", 1)
            if (request.getString("op") == "status") {
                check(request.length() == 1)
                reply.put("enabled", true).put("linked", linked.value).put("stamp", 71)
                    .put("ticket", "a".repeat(64))
            } else {
                check(request.getBoolean("confirm") && request.getLong("stamp") == 71L)
                check(request.getString("ticket") == "a".repeat(64))
                val bind = request.getString("op") == "bind"
                if (bind) check(request.getString("cookie") == "MUSIC_U=sample; __csrf=test")
                else check(!request.has("cookie"))
                captured.set(raw)
                writes.add(request.getString("op"))
                reply.put("linked", bind)
            }
        }
        ui.setContent {
            ChajianTheme {
                if (open.value) NeteaseAuthorization(link, close = { open.value = false },
                    changed = { linked.value = it; open.value = false }, paste = {
                        reads.incrementAndGet()
                        "cookie: MUSIC_U=sample; __csrf=test; other=private"
                    })
            }
        }
        fun tap(text: String) {
            ui.waitUntil(5000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(text).performClick()
            ui.waitForIdle()
        }
        ui.waitForIdle()
        assertEquals(0, reads.get())
        tap("粘贴 Cookie")
        ui.onNodeWithText("sample", substring = true).assertDoesNotExist()
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
        ui.onNodeWithText(link.destination).assertExists()
        assertEquals(1, reads.get())
        tap("取消")
        assertTrue(writes.isEmpty())
        ui.runOnIdle { open.value = true }
        tap("粘贴 Cookie")
        tap("确认绑定到此服务")
        assertEquals(listOf("bind"), writes.toList())
        assertTrue(captured.get().all { it == 0.toByte() })
        ui.runOnIdle { open.value = true }
        tap("解除授权")
        assertEquals(1, writes.size)
        tap("确认解除")
        assertEquals(listOf("bind", "unbind"), writes.toList())
        assertEquals(2, reads.get())
        assertTrue(captured.get().all { it == 0.toByte() })
    }

    @Test fun oldOrDisabledServerNeverAsksForClipboardContents() {
        val old = NeteaseLink("https://fixture.invalid/pulse-edge") { JSONObject() }
        ui.setContent { ChajianTheme {
            NeteaseAuthorization(old, {}, { error("no writes") }, { error("no paste") })
        } }
        ui.waitUntil(5000) { ui.onAllNodesWithText(NeteaseLink.UPGRADE).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("粘贴 Cookie").assertDoesNotExist()
        ui.onNodeWithText("确认绑定到此服务").assertDoesNotExist()
    }

    @Test fun interruptedUnlinkCanBeConfirmedWithoutRepastingOrRestoringASecret() {
        val completed = java.util.concurrent.atomic.AtomicInteger()
        val link = NeteaseLink("https://fixture.invalid/pulse-edge") { raw ->
            val request = JSONObject(raw.toString(Charsets.UTF_8))
            val reply = JSONObject().put("version", 1).put("linked", false)
            if (request.getString("op") == "status") {
                reply.put("enabled", true).put("review", true).put("stamp", 72).put("ticket", "a".repeat(64))
            } else {
                check(request.getString("op") == "unbind" && request.getBoolean("confirm") && !request.has("cookie"))
                reply
            }
        }
        ui.setContent { ChajianTheme {
            NeteaseAuthorization(link, {}, { check(!it); completed.incrementAndGet() }, { error("no paste") })
        } }
        ui.waitUntil(5000) { ui.onAllNodesWithText("解除授权").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("上次变更待核验", substring = true).assertExists()
        ui.onNodeWithText("服务已保存授权").assertDoesNotExist()
        ui.onNodeWithText("解除授权").performClick()
        assertEquals(0, completed.get())
        ui.onNodeWithText("确认解除").performClick()
        ui.waitUntil(5000) { completed.get() == 1 }
    }

    private fun backupReply(includeAudit: Boolean, added: Int = 0): JSONObject {
        val response = JSONObject().put("state", "off").put("revision", "c".repeat(32))
            .put("selective", true).put("queuePaused", false).put("added", added)
            .put("catalog", JSONObject().put("state", "idle").put("usable", true).put("updated", 1798013000L)
                .put("received", 12).put("detail", "").put("capable", true).put("online", true)
                .put("skipped", 0).put("truncated", false))
        if (!includeAudit) return response
        val groups = listOf("missing" to "", "failed" to "storage", "found" to "marker",
            "removed" to "", "manual" to "album_mismatch", "queued" to "waiting",
            "deferred" to "", "verify" to "written_after_scan")
        val rows = JSONArray()
        val audit = JSONObject().put("total", groups.size).put("examples", JSONArray())
            .put("proof", if (added == 0) "d".repeat(32) else "e".repeat(32)).put("items", rows)
        val titles = listOf("木窗", "晴日", "远山", "长廊", "小路", "风灯", "纸舟", "星河")
        groups.forEachIndexed { index, (reason, detail) ->
            val queued = added > 0 && index in 0..1
            rows.put(item(921 + index, titles[index]).put("reason", if (queued) "queued" else reason)
                .put("detail", if (queued) "waiting" else detail))
            audit.put(reason, if (queued) 0 else if (reason == "queued") 1 + added else 1)
        }
        return response.put("audit", audit)
    }

    @Test fun likesRepairOnlyCheckedSongsAfterFinalConsentAndNeverStartsFollow() {
        val generation = "a".repeat(32)
        val sent = CopyOnWriteArrayList<JSONObject>()
        val queued = CopyOnWriteArrayList<String>()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> catalog(generation)
                "open" -> JSONObject().put("items", JSONArray().put(item(921, "木窗"))
                    .put(item(922, "晴日")).put(item(923, "远山")))
                    .put("scope", generation).put("total", 3).put("offset", 0)
                else -> error("unexpected playlist request")
            }
        }, { _, _ -> error("must use scoped repair") }, followRequest = { request ->
            when (request.getString("op")) {
                "state" -> backupReply(false)
                "inspect" -> {
                    check(request.getBoolean("selective") && request.getString("scope") == generation)
                    check(request.getString("revision") == "c".repeat(32) && request.length() == 5)
                    backupReply(true)
                }
                "repair_selected" -> {
                    sent.add(request)
                    backupReply(true, 2)
                }
                else -> error("unrequested write")
            }
        })
        ui.setContent { ChajianTheme {
            CloudPlaylistBrowser(api, {}, likesFirst = true, queued = { queued.addAll(it) }) { _, _ -> }
        } }
        ui.waitUntil(8000) { ui.onAllNodesWithText("木窗").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("全选结果").performClick()
        ui.onNodeWithTag("cloud-backup-selection").assertIsEnabled().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("补入所选 · 2 首").fetchSemanticsNodes().isNotEmpty() }
        val list = ui.onNodeWithTag("backup-list")
        list.performScrollToNode(hasText("飞牛已有入库文件"))
        ui.onNodeWithText("飞牛已有入库文件").assertIsNotEnabled()
        ui.onNodeWithText("上次入库失败 · 检查飞牛目录和可用空间").assertIsOn().performClick()
        ui.onNodeWithText("补入所选 · 1 首").assertIsEnabled()
        ui.onNodeWithText("上次入库失败 · 检查飞牛目录和可用空间").assertIsOff().performClick()
        list.performScrollToIndex(0)
        frame("backup-selection")
        ui.onNodeWithTag("backup-next").assertIsEnabled().performClick()
        ui.onNodeWithText("确认补入 2 首？").assertIsDisplayed()
        ui.onNodeWithText("返回核对").performClick()
        assertTrue(sent.isEmpty() && queued.isEmpty())
        ui.onNodeWithTag("backup-next").performClick()
        frame("backup-confirmation")
        ui.onNodeWithText("确认交给飞牛").performClick()
        ui.waitUntil(8000) { queued.size == 2 }
        val request = sent.single()
        val ids = listOf(921, 922).map { item(it, "").getString("key") }
        assertEquals(6, request.length())
        assertEquals(item(801, "").getString("key"), request.getString("key"))
        assertEquals("c".repeat(32), request.getString("revision"))
        assertEquals("d".repeat(32), request.getString("proof"))
        assertEquals(generation, request.getString("scope"))
        assertEquals(JSONArray(ids).toString(), request.getJSONArray("keys").toString())
        assertEquals(ids, queued.toList())
        ui.onNodeWithText("已提交 2 首。", substring = true).assertExists()
        ui.onNodeWithTag("backup-next").assertDoesNotExist()
    }

    @Test fun savedListSingleRepairPreviewsOnlyThatSongAndOldServersRemainReadOnly() {
        val generation = "a".repeat(32)
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val operations = CopyOnWriteArrayList<String>()
        val api = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> catalog(generation)
                "open" -> single(924, "长廊").put("scope", generation)
                else -> error("unexpected playlist request")
            }
        }, { _, _ -> error("unexpected submission") }, followRequest = { request ->
            val op = request.getString("op")
            operations.add(op)
            check(request.getString("key") == item(802, "").getString("key"))
            check(op == "state" || op == "inspect" && current.get())
            backupReply(op == "inspect").also { if (!current.get()) it.remove("selective") }
        })
        ui.setContent { ChajianTheme { CloudPlaylistBrowser(api, {}) { _, _ -> } } }
        ui.waitUntil(8000) { ui.onAllNodesWithText("窗外").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("窗外").performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithContentDescription("操作 长廊").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("操作 长廊").performClick()
        ui.onNodeWithText("核库补入").performScrollTo().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("补入所选 · 1 首").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("曾经写入，本次扫描未找到原文件").assertIsOn()
        ui.onNodeWithTag("backup-next").performClick()
        ui.onNodeWithText("长廊 · 海岸乐队").assertExists()
        ui.onNodeWithText("木窗 · 海岸乐队").assertDoesNotExist()
        ui.onNodeWithText("返回核对").performClick()
        current.set(false)
        ui.onNodeWithText("刷新核对").performClick()
        ui.waitUntil(8000) {
            ui.onAllNodesWithText("音乐服务暂不支持逐首补入", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("backup-next").assertIsNotEnabled()
        assertEquals(1, operations.count { it == "inspect" })
        assertTrue(operations.all { it in setOf("state", "inspect") })
    }

    @Test fun selectedRepairRefusesForeignEntriesOldProofsAndIncompleteAudits(): Unit = runBlocking {
        val generation = "a".repeat(32)
        var writes = 0
        val api = AccountLibrary({ catalog(generation) }, { _, _ -> error("unexpected call") },
            followRequest = { writes++; error("invalid selection escaped") })
        val index = api.directory()
        val card = index.card(index.cards.last())
        val active = FollowState.parse(backupReply(true))
        val audit = requireNotNull(active.audit)
        assertTrue(active.mayRepairSelection)
        assertEquals(listOf("missing", "failed", "removed"), audit.items.filter { it.eligible }.map { it.reason })
        assertEquals("同名同歌手，专辑不同或缺失，请核对版本", audit.items.single { it.reason == "manual" }.explanation)
        val key = audit.items.first().key
        for (blocked in listOf(active.copy(selective = false), active.copy(state = "paused"),
            active.copy(queuePaused = true), active.copy(audit = audit.copy(proof = "")),
            active.copy(catalog = requireNotNull(active.catalog).copy(usable = false)))) {
            assertFalse(blocked.mayRepairSelection)
            assertTrue(runCatching { api.repairSelection(card, blocked, listOf(key)) }.isFailure)
        }
        for (keys in listOf(emptyList(), listOf(key, key), listOf("f".repeat(24)),
            listOf(audit.items[2].key), listOf(audit.items[4].key),
            List(101) { it.toString(16).padStart(24, '0') })) {
            assertTrue(runCatching { api.repairSelection(card, active, keys) }.isFailure)
        }
        assertTrue(runCatching { api.inspectSelection(card, active.copy(selective = false)) }.isFailure)
        assertTrue(runCatching { api.repairSelection(card.copy(scope = "b".repeat(32)), active, listOf(key)) }
            .exceptionOrNull() is CloudAccountChanged)
        assertEquals(0, writes)
        val bad = backupReply(true)
        val items = bad.getJSONObject("audit").getJSONArray("items")
        items.getJSONObject(1).put("key", key)
        assertTrue(runCatching { FollowState.parse(bad) }.isFailure)
        items.remove(1)
        assertTrue(runCatching { FollowState.parse(bad) }.isFailure)
    }

    @Test fun onlyUnambiguousCopiesInTheActiveLibraryCanReplaceAnOccurrence() {
        val song = Track.parse(JSONObject().put("items", JSONArray().put(item(111, "灯塔")))).single()
        val copy = song.copy(key = "copy", source = "飞牛", document = "litz-nas:home:01")
        val alternate = copy.copy(key = "alternate", document = "litz-nas:home:02")
        fun index(vararg tracks: Track, choices: Map<String, String> = emptyMap()) = CloudCopies(
            tracks.map { CollectionEntry(it, false, 0L, 0L, 0L) }, listOf("home"), choices)
        val known = index(copy)
        val library = MatchedLibrary(CloudCache(), 0, NasAccess.changes.value, ServiceProfile.revision.value)
        fun auto(vararg tracks: Track) = CloudCopies(
            tracks.map { CollectionEntry(it, false, 0L, 0L, 0L) }, listOf("home"),
            mapOf(song.key to copy.key), comparison = library)
        assertNotNull(auto(copy).preferred(song)?.matched)
        assertNull(auto(copy, alternate).preferred(song)?.matched)
        assertNull(known.preferred(song)?.matched)
        assertNull(auto(copy).preferred(song.copy(album = ""))?.matched)
        assertNull(auto(copy).preferred(song.copy(duration = 213))?.matched)
        assertNotNull(auto(copy).preferred(song.copy(duration = 212))?.matched)
        assertNull(auto(copy).preferred(song.copy(name = "灯塔现场"))?.matched)
        assertNull(auto(copy).preferred(song.copy(artist = "另一位歌手"))?.matched)
        assertNull(auto(copy).preferred(song.copy(album = "另一版"))?.matched)
        assertNull(auto(copy.copy(pressing = Pressing(recordingId = "a"))).preferred(
            song.copy(pressing = Pressing(recordingId = "b")))?.matched)
        val other = song.copy(key = "222", name = "风铃")
        val playback = cloudPlayback(listOf(song, other, song), known)
        assertEquals(listOf(copy, other, copy), playback)
        assertNotSame(playback.first(), playback.last())
        val originals = cloudPlayback(listOf(song, song), null)
        assertNotSame(originals.first(), originals.last())
        val offline = CloudCopies(listOf(CollectionEntry(song, true, 0L, 0L, 0L, true),
            CollectionEntry(copy, false, 0L, 0L, 0L)), listOf("home"), emptyMap())
        assertEquals(copy, offline.match(song))
        assertEquals(song, cloudPlayback(listOf(song), offline).single())
        assertTrue(cloudQueue(listOf(song), emptySet(), offline).isEmpty())
        assertNull(index(copy, alternate).match(song))
        assertNull(index(copy.copy(document = "litz-nas:other:01")).match(song))
        assertNull(index(copy.copy(album = "另一版")).match(song))
        assertNull(index(copy.copy(duration = 70)).match(song))
        assertNull(index(copy, choices = mapOf(song.key to "")).match(song))
        assertEquals(alternate, index(copy, alternate, choices = mapOf(song.key to alternate.key)).match(song))
        val rows = listOf(song, song, other, other, other.copy(key = "waiting", state = "waiting"),
            other.copy(key = "working", state = "working"), other.copy(key = "done", state = "done"),
            other.copy(key = "failed", state = "failed"), other.copy(key = "sent"))
        assertEquals(listOf(other), cloudQueue(rows, setOf("sent"), known))
        assertEquals(2, cloudQueue(rows, setOf("sent"), index()).size)
    }

    @Test fun existingNasRecordingNeedsAudioAndAnExplicitChoiceBeforeSuppressingImport(): Unit = runBlocking {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
            PhoneIdentity.HUB == "https://test.invalid/pulse")
        assertNull(NasAccess.read(c, NasRoute.HOME))
        assertNull(NasAccess.read(c, NasRoute.RELAY))
        val profile = NasProfile(NasRoute.HOME, "https://library.invalid", "sample", "fixture", "", false)
        val song = Track.parse(JSONObject().put("items", JSONArray().put(item(811, "街角")))).single()
        val document = "litz-nas:" + profile.identity + ":" + "c".repeat(32)
        val copy = song.copy(key = "nas-" + site.litzs.pulse.reader.digest(document), name = "街角（单曲）",
            source = "飞牛", document = document)
        var valid = false
        val client = NasMusic(profile, okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.header("Range") == "bytes=0-511")
            val body = if (valid) "ID3" + "a".repeat(509) else "<html>stale index</html>"
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(206).message("Range").header("Content-Range", "bytes 0-511/2048")
                .body(body.toResponseBody("audio/mpeg".toMediaType())).build()
        }.build())
        try {
            NasAccess.select(c, profile)
            assertTrue(runCatching { DownloadReview.linkExisting(c, client, song, copy) }.isFailure)
            assertNull(CloudCopies.read(c).match(song))
            valid = true
            assertTrue(runCatching { DownloadReview.verify(c, client, song, copy) }.isFailure)
            assertTrue(runCatching {
                DownloadReview.linkExisting(c, client, song.copy(source = "other"), copy)
            }.isFailure)
            DownloadReview.linkExisting(c, client, song, copy)
            val linked = CloudCopies.read(c)
            assertEquals(copy, linked.verified(song))
            assertEquals(copy, cloudPlayback(listOf(song), linked).single())
            assertTrue(cloudQueue(listOf(song), emptySet(), linked).isEmpty())
            DownloadReview.detach(c, song)
            assertFalse(linked.current())
            val unlinked = CloudCopies.read(c)
            assertNull(unlinked.match(song))
            assertEquals(listOf(song), cloudQueue(listOf(song), emptySet(), unlinked))
        } finally {
            NasAccess.forget(c, NasRoute.HOME)
        }
    }

    @Test fun ambiguousHeartsShowOriginalNamesAndWaitForAnExplicitSelection() {
        val cards = JSONArray().put(item(832, "夏日喜欢的音乐", "playlist"))
            .put(item(833, "春日喜欢的音乐", "playlist"))
        val calls = CopyOnWriteArrayList<String>()
        val api = AccountLibrary({ request ->
            calls.add(request.getString("op"))
            when (request.getString("op")) {
                "lists" -> JSONObject().put("state", "ready").put("items", cards)
                "open" -> {
                    check(request.getString("key") == cards.getJSONObject(1).getString("key"))
                    page(0, 1, 1)
                }
                else -> error("unexpected request")
            }
        }, { _, _ -> error("read only") })
        val paired = SettingsState(pairing = Pairing("https://fixture.invalid", "", ""))
        ui.setContent { ChajianTheme { MusicDesk(paired, false, account = api) } }
        ui.onNodeWithTag("cloud-heart").assertIsDisplayed()
        ui.onNodeWithText("我喜欢").assertDoesNotExist()
        assertTrue(calls.isEmpty())
        ui.onNodeWithTag("cloud-heart").performClick()
        ui.waitUntil(12_000) { ui.onAllNodesWithText("春日喜欢的音乐").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("未能唯一识别红心歌单，请按原名选择").assertExists()
        ui.onNodeWithText("夏日喜欢的音乐").assertIsDisplayed()
        ui.onNode(hasText("网易云收藏") and hasAnyAncestor(hasTestTag("cloud-cards"))).assertDoesNotExist()
        assertEquals(listOf("lists"), calls.toList())
        ui.onNodeWithText("春日喜欢的音乐").performClick()
        ui.waitUntil(12_000) { ui.onAllNodesWithText("曲目 1").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("lists", "open"), calls.toList())
    }

    @Test fun homeLikesShortcutKeepsBothCopiesAndQueuesOnlyOnce() {
        val lists = JSONArray().put(item(800, "自建", "playlist")).put(item(801, "合成喜欢的音乐", "playlist"))
        val track = item(911, "银色电台")
        val tracks = JSONArray().put(track).put(item(912, "树梢")).put(track)
        val writes = CopyOnWriteArrayList<List<String>>()
        val client = AccountLibrary({ request ->
            when (request.getString("op")) {
                "lists" -> JSONObject().put("state", "ready").put("items", lists)
                "open" -> {
                    check(request.getString("key") == lists.getJSONObject(1).getString("key"))
                    JSONObject().put("items", tracks).put("total", 3).put("offset", 0)
                }
                else -> error("unexpected operation")
            }
        }, { op, keys -> check(op == "queue"); writes.add(keys); keys.size })
        val paired = SettingsState(pairing = Pairing("https://fixture.invalid", "", ""))
        ui.setContent { ChajianTheme { MusicDesk(paired, false, account = client) } }
        ui.onNodeWithTag("cloud-heart").assertTextContains("网易云收藏").performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("银色电台").fetchSemanticsNodes().size == 2 }
        ui.onNode(hasText("网易云收藏") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithTag("cloud-cards").assertDoesNotExist()
        ui.onNodeWithContentDescription("多选歌曲").performClick()
        ui.onNodeWithText("全选结果").performClick()
        ui.onNodeWithText("交给飞牛").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("将 2 首", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(writes.isEmpty())
        ui.onNodeWithText("加入队列").performClick()
        ui.waitUntil(5000) { writes.size == 1 }
        assertEquals(listOf(track.getString("key"), tracks.getJSONObject(1).getString("key")), writes.single())
        ui.onNodeWithText("交给飞牛").performClick()
        ui.onNodeWithText("没有需要新增的任务", substring = true).assertExists()
        ui.onNodeWithText("加入队列").assertDoesNotExist()
        ui.onNodeWithText("取消").performClick()
        assertEquals(1, writes.size)
        ui.onNodeWithContentDescription("完成多选").performClick()
        ui.onNodeWithContentDescription("返回上一级").performClick()
        ui.waitUntil(8000) { ui.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("cloud-cards").assertDoesNotExist()
        ui.onNodeWithTag("music-tab-0").assertIsSelected()
        ui.onNodeWithTag("cloud-heart").assertIsDisplayed().assertTextContains("网易云收藏")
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
        tap("网易云收藏")
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("playlist-follow").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("playlist-follow").performClick()
        tap("收起")
        assertTrue(changes.isEmpty())
        ui.onNodeWithTag("playlist-follow").performClick()
        tap("仅同步新增歌曲")
        ui.waitUntil(10_000) { ui.onAllNodesWithText("只检查新增").fetchSemanticsNodes().isNotEmpty() }
        frame("follow")
        tap("只检查新增")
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
        ui.waitUntil(10_000) {
            ui.onAllNodes(hasText("加入队列") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("加入队列").assertIsEnabled().performClick()
        ui.waitUntil(5_000) { tasks.isNotEmpty() }
        assertEquals(listOf(listOf(item(20, "曲目 21").getString("key"))), tasks.toList())
    }

    @Test fun missingFilesOnlyQueueAfterAnExplicitPreviewAndConfirmation() {
        val calls = CopyOnWriteArrayList<String>()
        val revision = "f".repeat(32)
        val proof = "a".repeat(32)
        val api = AccountLibrary(
            request = { error("no automatic catalog fetch") },
            control = { _, _ -> error("not a manual selection") },
            followRequest = { data ->
                val op = data.getString("op")
                calls.add(op)
                if (op == "repair") {
                    assertEquals(proof, data.getString("proof"))
                    assertEquals(revision, data.getString("revision"))
                    assertEquals(4, data.length())
                }
                val result = JSONObject().put("state", "active").put("revision", revision)
                    .put("queuePaused", false).put("baseline", 3).put("checked", 1780000000L)
                    .put("success", 1780000000L).put("added", if (op == "repair") 2 else 0)
                    .put("skipped", 0).put("pending", 0)
                    .put("catalog", JSONObject().put("state", "idle").put("usable", true)
                        .put("capable", true).put("online", true).put("updated", 1780000000L)
                        .put("truncated", false).put("received", 0).put("skipped", 0))
                if (op == "inspect") result.put("audit", JSONObject().put("total", 3).put("found", 1)
                    .put("queued", 0).put("missing", 1).put("failed", 1).put("removed", 0)
                    .put("deferred", 0).put("verify", 0).put("manual", 0)
                    .put("examples", JSONArray()).put("proof", proof))
                result
            },
        )
        ui.setContent { ChajianTheme { PlaylistFollow(api, AccountCard("示例歌单", "1".repeat(24))) } }
        fun tap(label: String) {
            ui.waitUntil(10000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(label).performScrollTo().performClick()
        }
        ui.onNodeWithTag("playlist-follow").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("playlist-scan").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("playlist-scan").assertIsDisplayed()
        tap("按本次扫描核对歌单")
        ui.waitUntil(10000) { ui.onAllNodesWithTag("playlist-repair").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("补齐到飞牛  ·  2 首").assertIsDisplayed().performClick()
        assertFalse(calls.contains("repair"))
        ui.onNodeWithText("确认补齐").performClick()
        ui.waitUntil(10000) { calls.contains("repair") }
        assertEquals(listOf("inspect", "repair"), calls.filter { it != "state" })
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

    @Test fun favoritesOnlyOpenAvailableNeteaseSongsAndNeverToggleAnUnconfirmedState() {
        val launches = mutableListOf<Boolean>()
        for (liked in listOf(false, true)) {
            val unavailable = CloudFavorite(liked, available = false, enabled = true) { fail("no linked song") }
            val busy = CloudFavorite(liked, available = true, enabled = false) { fail("already opening") }
            val active = CloudFavorite(liked, available = true, enabled = true) { launches.add(liked) }
            unavailable.toggle()
            busy.toggle()
            assertEquals(if (liked) "已在网易云收藏" else "去网易云收藏", active.action)
            assertEquals(if (liked) "已收藏" else "未收藏", active.description)
            val before = launches.size
            active.toggle()
            assertEquals(before + 1, launches.size)
            assertEquals(liked, active.liked)
            assertEquals(liked, busy.liked)
            assertEquals(liked, unavailable.liked)
        }
        assertEquals(listOf(false, true), launches)
    }
}
