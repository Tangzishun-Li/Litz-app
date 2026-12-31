package site.litzs.pulse

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme
import site.litzs.pulse.widget.Board
import site.litzs.pulse.widget.ReadingFace
import site.litzs.pulse.widget.WidgetSizing
import site.litzs.pulse.widget.reading
import site.litzs.pulse.widget.readingCardPlan
import site.litzs.pulse.widget.readingContinuationGeometry
import site.litzs.pulse.widget.readingExcerptGeometry
import site.litzs.pulse.widget.readingFootprintGeometry

class MusicShelfUiTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    // Keep the failing dialog for FailureFrame, then release it while the Compose rule is still active.
    private var releaseNasTrail: (() -> Unit)? = null
    @get:Rule(order = 0) val afterFrame: TestRule = object : TestWatcher() {
        override fun finished(description: Description) {
            val release = releaseNasTrail ?: return
            releaseNasTrail = null
            release()
        }
    }
    // NAS loading resumes after Dispatchers.IO. Use the v2 scheduled test
    // dispatcher so recomposition stays on the main-looper thread instead of
    // resuming inline on the IO worker.
    @get:Rule val ui = createComposeRule()
    private val key = "a".repeat(24)
    private val list = "b".repeat(24)

    private fun artPng(color:Int)=java.io.ByteArrayOutputStream().use {buffer->
        val bitmap=Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,buffer))
            buffer.toByteArray()
        }finally {bitmap.recycle()}
    }

    private fun expectBlueCover(tag:String) {
        ui.waitUntil(10_000) {
            val nodes=ui.onAllNodesWithTag(tag,useUnmergedTree=true)
            val visible=nodes.fetchSemanticsNodes().indices.firstOrNull { nodes[it].isDisplayed() }
            if(visible==null)false else {
                val pixels=nodes[visible].captureToImage().asAndroidBitmap()
                val color=pixels.getPixel(pixels.width/2,pixels.height/2)
                android.graphics.Color.blue(color)>230 && android.graphics.Color.red(color)<30
            }
        }
    }

    @Test fun navidromeKeepsCredentialsOutOfUrisAndReadsCues():Unit = kotlinx.coroutines.runBlocking {
        val gate="g".repeat(42)
        val password="test password for an offline fixture"
        val direct=NasProfile(NasRoute.HOME,"http://192.168.3.4:4533","player",password,"",true)
        val remote=NasProfile(NasRoute.RELAY,"https://music.example.org","",password,gate,false)
        fun invalid(address:String,mode:NasRoute=NasRoute.HOME,consent:Boolean=true)=
            runCatching { NasProfile(mode,address,"reader",password,if(mode==NasRoute.HOME) "" else gate,consent) }.isFailure
        assertTrue(invalid("http://192.168.0.2",consent=false))
        assertTrue(invalid("http://192.168.0.2",mode=NasRoute.RELAY))
        assertTrue(invalid("http://example.com"))
        assertTrue(invalid("http://169.254.169.254"))
        assertTrue(invalid("https://someone@example.org"))
        assertTrue(invalid("https://music.example.org/?secret=123"))
        fun body(r:okhttp3.Request)=okio.Buffer().apply { checkNotNull(r.body).writeTo(this) }.readUtf8()
        val a=direct.request("ping")
        assertNull(a.url.query)
        assertNull(a.header("X-Litz-Gate"))
        assertFalse(body(a).contains("password"))
        assertNotEquals(body(a),body(direct.request("ping")))
        val id="e".repeat(32)
        val song=JSONObject().put("id",id).put("title","一段录音").put("artist","合唱团").put("duration",88)
        val paths=mutableListOf<String>()
        val network=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val r=chain.request()
            assertEquals("POST",r.method)
            assertEquals(gate,r.header("X-Litz-Gate"))
            assertNull(r.url.query)
            assertEquals("music.example.org",r.url.host)
            assertTrue(body(r).contains("apiKey="))
            val api=r.url.encodedPath.removePrefix("/rest/").removeSuffix(".view")
            paths+=api
            val root=JSONObject().put("status","ok")
            when(api) {
                "ping" -> root.put("serverVersion","fixture")
                "getPlaylists" -> root.put("playlists",JSONObject().put("playlist",
                    JSONArray().put(JSONObject().put("name","午间").put("id","one").put("songCount",1))))
                "getPlaylist" -> root.put("playlist",JSONObject().put("entry",JSONArray().put(song)))
                "getSong" -> root.put("song",song)
                "search3" -> root.put("searchResult3",JSONObject().put("song",JSONArray().put(song)))
                "getLyricsBySongId" -> root.put("lyricsList",JSONObject().put("structuredLyrics",JSONArray()
                    .put(JSONObject().put("synced",true).put("line",JSONArray()
                        .put(JSONObject().put("start",12345).put("value","潮声"))))))
                else -> error("Unexpected resource")
            }
            okhttp3.Response.Builder().request(r).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(JSONObject().put("subsonic-response",root).toString().toResponseBody()).build()
        }.build()
        val manager=NasMusic(remote,network)
        assertEquals("fixture",manager.verify())
        val list=manager.browse(NasList.PLAYLISTS,0).groups.single()
        assertEquals("午间",list.title)
        val track=manager.browse(NasList.PLAYLISTS,0,group=list).tracks.single()
        assertTrue(track.onNas)
        assertFalse(track.document.contains(password))
        assertEquals(track,manager.browse(NasList.SEARCH,0,"一段").tracks.single())
        val stream=manager.stream(track)
        assertNull(stream.url.query)
        assertEquals("/rest/stream.view",stream.url.encodedPath)
        assertEquals(gate,stream.header("X-Litz-Gate"))
        assertTrue(body(stream).contains("id="+id))
        val line=LyricTimeline.parse(manager.lyrics(track)).single()
        assertEquals(12345,line.at)
        assertEquals("潮声",line.text)
        assertTrue(runCatching { NasMusic(direct).stream(track) }.isFailure)
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        assertNull(NasAccess.read(c,NasRoute.RELAY))
        assertNull(NasAccess.read(c,NasRoute.HOME))
        try {
            NasAccess.select(c,remote)
            val done=track.copy(key=key,document="",state="done",bytes=2048)
            val twin=track.copy(key="twin",document=track.document+"b")
            assertTrue(DownloadReview.candidates(done,NasPage()).related.isEmpty())
            assertNull(DownloadReview.candidates(done,NasPage(tracks=listOf(track,twin))).match)
            assertNull(DownloadReview.candidates(done,NasPage(tracks=listOf(track),more=true)).match)
            assertNull(DownloadReview.candidates(done,NasPage(tracks=listOf(track.copy(artist="别人")))).match)
            assertEquals(track,DownloadReview.candidates(done,NasPage(tracks=listOf(track))).match)
            var corrupt=true
            val verify=NasMusic(remote,okhttp3.OkHttpClient.Builder().addInterceptor {chain->
                assertEquals("bytes=0-511",chain.request().header("Range"))
                val sample=if(corrupt)"<html>invalid index</html>" else "ID3"+"x".repeat(509)
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(206).header("Content-Range","bytes 0-511/2048").message("Range")
                    .body(sample.toResponseBody("audio/mpeg".toMediaType())).build()
            }.build())
            assertTrue(runCatching {DownloadReview.verify(c,verify,done,track)}.isFailure)
            assertTrue(DownloadReview.indexed(c,listOf(done)).isEmpty())
            corrupt=false
            val streamed=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val req=chain.request()
                if(req.url.encodedPath.endsWith("stream.view")) {
                    assertEquals("bytes=0-511",req.header("Range"))
                    okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(206)
                        .header("Content-Range","bytes 0-511/2048").message("OK")
                        .body(("ID3"+"x".repeat(509)).toResponseBody("audio/mpeg".toMediaType())).build()
                } else network.newCall(req).execute()
            }.build()
            val watched=NasMusic(remote,streamed)
            assertEquals(ReceiptState.READY,DownloadReview.automatic(c,watched,done))
            assertEquals(ReceiptState.READY,DownloadReview.automatic(c,watched,done))
            assertEquals(track,DownloadReview.indexed(c,listOf(done))[key])
            DownloadReview.detach(c,done)
            assertEquals(ReceiptState.DETACHED,DownloadReview.automatic(c,watched,done))
            DownloadReview.verify(c,verify,done,track)
            DownloadReview.detach(c,done)
            assertTrue(DownloadReview.indexed(c,listOf(done)).isEmpty())
            NasAccess.select(c,direct)
            assertEquals(NasRoute.HOME,NasAccess.route(c))
            assertEquals(gate,NasAccess.resolve(c,track).stream(track).header("X-Litz-Gate"))
            assertFalse(MusicRoutes.paired(c))
            assertTrue(runCatching {MusicRoutes.change(c,RoutePreference.HOME)}.isFailure)
            MusicRoutes.pair(c,true)
            assertTrue(MusicRoutes.paired(c))
            MusicRoutes.change(c,RoutePreference.HOME)
            val viaDirect=NasAccess.resolve(c,track).stream(track)
            assertEquals(direct.url.host,viaDirect.url.host)
            assertNull(viaDirect.header("X-Litz-Gate"))
            assertFalse(body(viaDirect).contains("apiKey="))
            val duplicate=track.copy(document="litz-nas:"+direct.identity+":"+id,
                key="nas-"+site.litzs.pulse.reader.digest("litz-nas:"+direct.identity+":"+id))
            MusicRoutes.change(c,RoutePreference.RELAY)
            assertEquals(remote.identity,NasAccess.browse(c)?.identity)
            DownloadReview.verify(c,verify,done,track)
            MusicRoutes.change(c,RoutePreference.HOME)
            assertEquals(track,DownloadReview.indexed(c,listOf(done))[key])
            DownloadReview.detach(c,done)
            MusicRoutes.change(c,RoutePreference.RELAY)
            assertTrue(DownloadReview.indexed(c,listOf(done)).isEmpty())
            assertEquals(ReceiptState.DETACHED,DownloadReview.automatic(c,watched,done))
            MusicRoutes.change(c,RoutePreference.AUTO)
            val relayClient=NasMusic(remote,network,direct.identity)
            assertFalse(MusicRoutes.editAllowed(c,direct))
            assertTrue(runCatching {relayClient.verifyRecording(duplicate.copy(artist="另一个合唱团"))}.isFailure)
            relayClient.verifyRecording(duplicate)
            val viaRelay=NasAccess.resolve(c,duplicate,NasRoute.RELAY).stream(duplicate)
            assertEquals(gate,viaRelay.header("X-Litz-Gate"))
            assertTrue(body(viaRelay).contains("apiKey="))
            assertTrue(runCatching {remote.request("updatePlaylist")}.isFailure)
            assertTrue(runCatching {relayClient.star(c,duplicate,true)}.isFailure)
            NasAccess.select(c,NasProfile(NasRoute.HOME,"https://library.invalid","other",password,"",false))
            assertFalse(MusicRoutes.paired(c))
            assertTrue(runCatching {NasAccess.resolve(c,duplicate)}.isFailure)
            assertEquals(NasRoute.RELAY,NasAccess.resolve(c,track).profile.mode)
            val data=File(c.noBackupFilesDir,"litz-private-playback-relay.bin").readBytes().decodeToString()
            assertFalse(data.contains(password))
            assertFalse(data.contains(gate))
        } finally {
            NasAccess.forget(c,NasRoute.HOME)
            NasAccess.forget(c,NasRoute.RELAY)
        }
    }

    @Test fun queueSkipsRemoteJacketsAndNowPlayingCachesOneAuthorizedCover():Unit=kotlinx.coroutines.runBlocking {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val nas=NasProfile(NasRoute.HOME,"https://album.example","listener","fixture","",false)
        val ref="litz-nas:"+nas.identity+":track-1"
        val album=Track("nas-"+site.litzs.pulse.reader.digest(ref),"冬日","河岸","小径","飞牛",140,
            "song","","",100,"",ref,"art-1")
        val png=artPng(android.graphics.Color.BLUE)
        val fetched=java.util.concurrent.atomic.AtomicInteger()
        assertNull(NasAccess.read(c,NasRoute.HOME))
        try {
            NasAccess.select(c,nas)
            PlaybackTransport.fixture=okhttp3.OkHttpClient.Builder().addInterceptor { chain->
                val request=chain.request()
                assertEquals("album.example",request.url.host)
                assertEquals("/rest/getCoverArt.view",request.url.encodedPath)
                assertNull(request.url.query)
                fetched.incrementAndGet()
                okhttp3.Response.Builder().code(200).message("OK").protocol(okhttp3.Protocol.HTTP_1_1)
                    .request(request).body(png.toResponseBody("image/png".toMediaType())).build()
            }.build()
            assertNull(PhoneAudio.artwork(c,album))
            assertEquals(0,fetched.get())
            val saved=checkNotNull(PhoneAudio.playingArt(c,album))
            assertArrayEquals(png,saved.readBytes())
            assertEquals(saved,PhoneAudio.playingArt(c,album))
            assertEquals(saved,PhoneAudio.artwork(c,album))
            assertEquals(1,fetched.get())
            PhoneAudio.clearCovers(c)
            assertFalse(saved.exists())
            assertNull(PhoneAudio.artwork(c,album))
            assertEquals(1,fetched.get())
        } finally {
            PlaybackTransport.radio=null
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.HOME)
            PhoneAudio.cover(c,album).delete()
        }
    }

    @Test fun flyoutOffersBothPlaybackRoutesWithoutConnecting() {
        ui.setContent { ChajianTheme { NasListening({}) { _,_ -> } } }
        ui.waitUntil(5000) { ui.onAllNodesWithText("家庭直连").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("家庭直连").performClick()
        ui.onNodeWithText("Navidrome 根地址").assertExists()
        ui.onNodeWithText("服务器中转").performClick()
        ui.onNodeWithText("中转地址").assertExists()
        ui.onNodeWithText("中转访问码").assertExists()
        ui.onNodeWithText("测试连接并保存").assertIsNotEnabled()
    }

    @Test fun nasSongTabPlaysAcrossAlbumsAndCombinesPagesIntoOneMix() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val profile = NasProfile(NasRoute.RELAY, "https://music.invalid", "", "fixture", "k".repeat(40), false)
        val reads = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val artReads = java.util.concurrent.atomic.AtomicInteger()
        val jacket = artPng(android.graphics.Color.BLUE)
        val rejected = java.util.concurrent.atomic.AtomicBoolean(false)
        val played = java.util.concurrent.atomic.AtomicReference<List<Track>>()
        PlaybackTransport.fixture = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.query != null || req.method!="POST" || req.header("X-Litz-Gate") != "k".repeat(40)) {
                rejected.set(true)
                throw java.io.IOException()
            }
            val form = req.body as okhttp3.FormBody
            val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
            if (req.url.encodedPath=="/rest/getCoverArt.view") {
                if (fields["id"]!="al-blue_v1" || fields["size"]!="164") rejected.set(true)
                artReads.incrementAndGet()
                return@addInterceptor okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1)
                    .request(req).code(200).message("OK").body(jacket.toResponseBody("image/png".toMediaType())).build()
            }
            if (!req.url.encodedPath.endsWith("search3.view"))rejected.set(true)
            if (fields["query"] != "\"\"" || fields["albumCount"] != "0" || fields["artistCount"] != "0")
                rejected.set(true)
            val offset = fields.getValue("songOffset").toInt()
            reads.add(offset)
            val songs = JSONArray()
            for (i in offset until minOf(127, offset + fields.getValue("songCount").toInt())) {
                songs.put(JSONObject().put("id","track" + i).put("title", "音轨 " + i)
                    .also { if(i==0)it.put("coverArt","al-blue_v1") }
                    .put("artist", "歌手 " + i).put("album", "唱片 " + i).put("duration", 180))
            }
            val root = JSONObject().put("status", "ok").put("searchResult3", JSONObject().put("song", songs))
            okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1).request(req).code(200).message("OK")
                .body(JSONObject().put("subsonic-response",root).toString().toResponseBody()).build()
        }.build()
        fun shown(value: String) {
            ui.waitUntil(14_000) { ui.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(value).assertIsDisplayed()
        }
        try {
            NasAccess.select(c, profile)
            ui.setContent { ChajianTheme { NasListening({}) { rows, _ -> played.set(rows) } } }
            shown("音轨 0")
            expectBlueCover("track-art")
            assertEquals(1,artReads.get())
            ui.onNodeWithTag("nas-song-0").performClick()
            assertEquals(120, played.get().size)
            assertEquals(120, played.get().map { it.album }.distinct().size)
            val first = Deck(played.get())
            val guard = NasQueueTail(first.ids, first.songs)
            assertTrue(guard.matches(first))
            assertFalse(guard.matches(Deck(played.get())))
            val page = NasPage(tracks = first.songs, more = true)
            assertTrue(runCatching { page.followedBy(page.copy(songPage = 1)) }.isFailure)
            ui.onNodeWithContentDescription("多选歌曲").performClick()
            ui.onNodeWithTag("nas-song-0").performClick()
            ui.onNodeWithTag("nas-recordings").performScrollToIndex(118)
            shown("音轨 118")
            ui.waitUntil(12_000) { reads.size >= 2 }
            ui.waitUntil(12_000) {
                ui.onAllNodesWithText("停止读取").fetchSemanticsNodes().isEmpty()
            }
            ui.onNodeWithTag("nas-recordings").performScrollToIndex(126)
            shown("音轨 126")
            ui.onNodeWithTag("nas-song-126").performClick()
            ui.onNodeWithContentDescription("所选加入歌单").performClick()
            shown("保存到手机歌单")
            ui.onNode(hasSetTextAction()).performTextInput("跨专辑选曲")
            ui.onNodeWithText("新建").performClick()
            ui.waitUntil(12_000) {
                ui.onAllNodesWithText("已复制到「跨专辑选曲」").fetchSemanticsNodes().isNotEmpty()
            }
            kotlinx.coroutines.runBlocking {
                val saved = ListeningLibrary.mixes(c).single { it.title == "跨专辑选曲" }
                assertEquals(listOf("音轨 0", "音轨 126"), ListeningLibrary.tracks(c, saved).map { it.name })
                ListeningLibrary.remove(c, saved)
            }
            assertFalse(rejected.get())
            assertEquals(listOf(0, 120), reads.toList())
        } finally {
            PlaybackTransport.fixture = null
            NasAccess.forget(c, NasRoute.RELAY)
        }
    }

    @Test fun nasTrailKeepsAlbumAndScrollOnlyForOriginalLibrary() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val home=NasProfile(NasRoute.HOME,"https://home.invalid","listener","offline-profile","",false)
        val cursor=NasTrail()
        val stream=androidx.compose.runtime.mutableStateOf(true)
        var firstFailure: Throwable? = null
        fun record(stage: String, error: Throwable) {
            val first = firstFailure
            if (first != null) {
                if (first !== error) first.addSuppressed(error)
                return
            }
            firstFailure = error
            // Activity destruction can abort the runner before JUnit prints the first failure.
            // Send only fixed stage names, exception type and a line number, never the UI tree.
            try {
                val line = error.stackTrace.firstOrNull { it.fileName == "MusicShelfUiTest.kt" && it.lineNumber > 0 }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("nasTrailStage", stage)
                    putString("nasTrailFailure", error.javaClass.name)
                    putInt("nasTrailLine", line?.lineNumber ?: -1)
                })
            } catch (diagnostic: Throwable) {
                if (diagnostic !== error) error.addSuppressed(diagnostic)
            }
        }
        val catalogCount=java.util.concurrent.atomic.AtomicInteger()
        val jacket=artPng(android.graphics.Color.BLUE)
        val artReads=java.util.concurrent.atomic.AtomicInteger()
        PlaybackTransport.fixture=okhttp3.OkHttpClient.Builder().addInterceptor { chain->
            val req=chain.request()
            val root=JSONObject().put("status","ok")
            if(req.url.encodedPath.endsWith("getCoverArt.view")) {
                artReads.incrementAndGet()
                return@addInterceptor okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1)
                    .request(req).code(200).message("OK").body(jacket.toResponseBody("image/png".toMediaType())).build()
            } else if(req.url.encodedPath.endsWith("getAlbumList2.view")) {
                val albums=JSONArray()
                repeat(36) { i->albums.put(JSONObject().put("id","r"+i).put("name","唱片 $i").put("songCount",128)
                    .put("coverArt","al-shared_v1")) }
                root.put("albumList2",JSONObject().put("album",albums))
                catalogCount.incrementAndGet()
            } else {
                val tracks=JSONArray()
                repeat(128) {i->tracks.put(JSONObject().put("id","s"+i).put("title","歌曲 $i").put("artist","春日乐队"))}
                root.put("album",JSONObject().put("song",tracks))
            }
            okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1).request(req).code(200).message("OK")
                .body(JSONObject().put("subsonic-response",root).toString().toResponseBody()).build()
        }.build()
        releaseNasTrail = {
            val bodyFailed = firstFailure != null
            fun clean(stage: String, action: () -> Unit) {
                try { action() } catch (error: Throwable) { record(stage, error) }
            }
            // Forgetting a profile emits a new revision to every still-mounted artwork producer.
            clean("dismiss") {
                ui.runOnUiThread { stream.value = false }
                ui.waitForIdle()
                ui.onNodeWithTag("nas-recordings").assertDoesNotExist()
            }
            clean("forget") { NasAccess.forget(c, NasRoute.HOME) }
            clean("radio") { PlaybackTransport.radio = null }
            clean("fixture") { PlaybackTransport.fixture = null }
            if (!bodyFailed) firstFailure?.let { throw it }
        }
        var stage = "mount"
        try {
            NasAccess.select(c,home)
            ui.setContent {ChajianTheme {
                if(stream.value)NasListening({stream.value=false},cursor){_,_->}
            }}
            fun loaded(text:String) {
                ui.waitUntil(12000){ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()}
                ui.onNodeWithText(text).assertIsDisplayed()
            }
            stage = "albums"
            loaded("专辑")
            ui.onNodeWithText("专辑").performClick()
            loaded("唱片 0")
            stage = "album-art"
            expectBlueCover("nas-group-art")
            stage = "album-scroll"
            ui.onNodeWithTag("nas-recordings").performScrollToIndex(20)
            loaded("唱片 20")
            stage = "album-open"
            ui.onNodeWithText("唱片 20").performClick()
            loaded("歌曲 0")
            stage = "track-art"
            expectBlueCover("track-art")
            assertEquals(1,artReads.get())
            stage = "collect"
            ui.onNodeWithContentDescription("收录飞牛曲库").performClick()
            ui.onNodeWithText("仅当前页 · 128 首").performClick()
            ui.onNodeWithText("确认收录").performClick()
            loaded("新增 128 首")
            ui.onNodeWithText("完成").performClick()
            stage = "track-scroll"
            ui.onNodeWithTag("nas-recordings").performScrollToIndex(70)
            loaded("歌曲 70")
            stage = "reopen"
            ui.runOnIdle {stream.value=false}
            ui.waitForIdle()
            ui.runOnIdle {stream.value=true}
            loaded("歌曲 70")
            assertEquals(1,catalogCount.get())
            repeat(3) { pass ->
                stage = "return-$pass"
                ui.onNodeWithContentDescription("返回专辑或歌单列表").performClick()
                loaded("唱片 20")
                if (pass < 2) {
                    stage = "revisit-$pass"
                    ui.onNodeWithText("唱片 20").performClick()
                    loaded("歌曲 70")
                }
            }
            stage = "close"
            ui.runOnIdle {stream.value=false}
            ui.waitForIdle()
            stage = "change-library"
            assertEquals(NasRoutePage(),cursor.read("new connection"))
            val albums=NasPage(groups=List(36){NasGroup("r"+it,"唱片 $it","",128,true)})
            assertEquals(0 to 0,cursor.place(NasRoutePage(),albums))
        } catch (error: Throwable) {
            record(stage, error)
            throw error
        }
    }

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
        val group=SongGroup(list,"出发",1000,"a".repeat(64))
        val rows=List(1000){first.copy(key=it.toString(16).padStart(24,'0'))}
        val order=ShelfRequest {path,data->
            assertEquals("/music/playlists",path)
            assertEquals(group.revision,data.getString("base"))
            assertTrue(data.toString().toByteArray().size<=4096)
            val raw=android.util.Base64.decode(data.getString("order"),android.util.Base64.NO_WRAP)
            val codes=java.nio.ByteBuffer.wrap(raw)
            assertEquals(2000,raw.size)
            for(i in 999 downTo 0)assertEquals(i,codes.short.toInt())
            JSONObject().put("selected",list).put("revision","b".repeat(64)).put("lists",
                JSONArray().put(JSONObject().put("id",list).put("title",group.title).put("count",group.count)))
        }
        assertNotEquals(group.revision,order.revise(group,rows,rows.reversed()).current?.revision)
        assertTrue(runCatching {order.revise(group,rows,listOf(first,first))}.isFailure)
    }

    @Test fun recordCardKeepsCurrentLineAndButtonsInTheSmallestSlotAndWithLargeFonts() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val track=Track(key,"海面与远处的山","沿岸录音室","海岸","本机",150,"song","","",0,"")
        val words=LyricTimeline.parse("[00:01]一条很长很长的歌词不该挤掉播放按钮和下一首"+"远方".repeat(16)+"\n[00:05]下一句")
        val on=c.getSharedPreferences("sections_v3",0)
        val previous=Part.MUSIC.enabled(c)
        try {
            on.edit().putBoolean(Part.MUSIC.name,true).apply()
            ui.runOnUiThread {
                for(style in site.litzs.pulse.widget.RecordStyle.entries) {
                    for((w,h,scale) in listOf(
                        Triple(208,102,1.7f), Triple(248,110,1f),
                        Triple(250,110,1f), Triple(340,150,1f),
                    )) {
                        val cfg=android.content.res.Configuration(c.resources.configuration).apply {fontScale=scale}
                        val context=c.createConfigurationContext(cfg)
                        val v=site.litzs.pulse.widget.RecordCards.content(context,style,82190,w,Deck(listOf(track)),
                            words,0,null,h).apply(context,android.widget.FrameLayout(context))
                        fun size(dp:Int)=android.view.View.MeasureSpec.makeMeasureSpec(
                            (dp*context.resources.displayMetrics.density).toInt(),android.view.View.MeasureSpec.EXACTLY)
                        v.measure(size(w),size(h))
                        v.layout(0,0,v.measuredWidth,v.measuredHeight)
                        val panel=v as android.view.ViewGroup
                        val title=panel.findViewById<android.widget.TextView>(R.id.playback_title)
                        val row=panel.findViewById<android.view.View>(R.id.playback_sub)
                        val badge=panel.findViewById<android.view.View>(R.id.music_badge)
                        assertEquals("$style $w×$h font$scale sub", android.view.View.VISIBLE, row.visibility)
                        assertEquals("$style $w×$h font$scale badge", android.view.View.VISIBLE, badge.visibility)
                        assertTrue(title.text.isNotBlank())
                        assertTrue(panel.findViewById<android.widget.TextView>(R.id.playback_sub).text.isNotBlank())
                        if(style==site.litzs.pulse.widget.RecordStyle.LYRICS)
                            assertEquals(if(h>=140)2 else 1,title.maxLines)
                        val checkedIds=mutableListOf<Int>().apply {
                            add(R.id.playback_title); add(R.id.playback_sub); add(R.id.music_badge)
                            add(R.id.playback_toggle); add(R.id.playback_next); add(R.id.playback_prev)
                        }
                        for(id in checkedIds) {
                            val target=panel.findViewById<android.view.View>(id)
                            val bounds=android.graphics.Rect()
                            target.getDrawingRect(bounds)
                            panel.offsetDescendantRectToMyCoords(target,bounds)
                            assertEquals("$style $w×$h font$scale $id", android.view.View.VISIBLE,target.visibility)
                            assertTrue("layout $style $w × $h font $scale $bounds",
                                !bounds.isEmpty && bounds.left>=0 && bounds.right<=panel.width &&
                                bounds.top>=0 && bounds.bottom<=panel.height)
                        }
                        if (style == site.litzs.pulse.widget.RecordStyle.ALBUM) {
                            val cover = panel.findViewById<android.view.View>(R.id.album_window)
                            assertEquals("$w×$h font$scale cover", android.view.View.VISIBLE, cover.visibility)
                            val bounds = android.graphics.Rect()
                            cover.getDrawingRect(bounds)
                            panel.offsetDescendantRectToMyCoords(cover, bounds)
                            assertFalse("$w×$h font$scale cover empty $bounds", bounds.isEmpty)
                            assertTrue("$w×$h font$scale cover inside $bounds",
                                bounds.left >= 0 && bounds.right <= panel.width &&
                                    bounds.top >= 0 && bounds.bottom <= panel.height)
                        }
                    }
                }
            }
        } finally {on.edit().putBoolean(Part.MUSIC.name,previous).apply()}
    }

    @Test fun desktopTransportHidesMetadataAndDoesNotStartPlayback() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=MusicRoutes.prefs(c)
        val prior=prefs.getBoolean("hide-song",false)
        val state=Part.MUSIC.enabled(c)
        val on=c.getSharedPreferences("sections_v3",0)
        val service=LitzPlayer.service
        val track=Track(key,"私密曲名","私人歌手","合辑","本机",45,"song","","",0,"")
        try {
            on.edit().putBoolean(Part.MUSIC.name,true).apply()
            ui.runOnUiThread {
                val container=android.widget.FrameLayout(c)
                fun title(width:Int):String {
                    val view=site.litzs.pulse.widget.PlaybackCard.view(c,Deck(listOf(track)),width).apply(c,container)
                    return view.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_title).text.toString()
                }
                prefs.edit().putBoolean("hide-song",false).apply()
                assertEquals(track.name,title(355))
                val style=site.litzs.pulse.widget.RecordStyle.LYRICS
                val words=LyricTimeline.parse("[00:01]第一行\n[00:02]第二行")
                fun lyrics(id:Int):String {
                    val view=site.litzs.pulse.widget.RecordCards.content(c,style,id,300,Deck(listOf(track)),words,1,null).apply(c,container)
                    return view.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_title).text.toString()
                }
                assertEquals("第二行",lyrics(82187))
                prefs.edit().putBoolean("hide-record-82187",true).apply()
                assertEquals(style.label,lyrics(82187))
                assertEquals("第二行",lyrics(82188))
                prefs.edit().remove("hide-record-82187").apply()
                val album=site.litzs.pulse.widget.RecordCards.content(c,site.litzs.pulse.widget.RecordStyle.ALBUM,82188,221,
                    Deck(listOf(track)),emptyList(),-1,null).apply(c,container)
                assertEquals(track.name,album.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_title).text.toString())

                prefs.edit().putBoolean("hide-song",true).apply()
                assertEquals("随身听",title(202))
                assertEquals(style.label,lyrics(82188))
                on.edit().putBoolean(Part.MUSIC.name,false).apply()
                assertEquals("音乐已关闭",title(290))
            }
            assertSame(service,LitzPlayer.service)
        } finally {
            prefs.edit().putBoolean("hide-song",prior).apply()
            on.edit().putBoolean(Part.MUSIC.name,state).apply()
        }
    }

    @Test fun playbackCardKeepsTransportAtMinimumSizeAndLargeFont() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = MusicRoutes.prefs(c)
        val priorHide = prefs.getBoolean("hide-song", false)
        val sections = c.getSharedPreferences("sections_v3", 0)
        val priorMusic = sections.getBoolean(Part.MUSIC.name, true)
        val track = Track(key, "海面与远处的山", "沿岸录音室", "海岸", "本机", 150, "song", "", "", 0, "")
        try {
            sections.edit().putBoolean(Part.MUSIC.name, true).apply()
            prefs.edit().putBoolean("hide-song", false).apply()
            ui.runOnUiThread {
                for ((w, h, scale) in listOf(
                    Triple(185, 48, 1f), Triple(185, 48, 1.7f),
                    Triple(250, 52, 1f), Triple(250, 52, 1.7f),
                    Triple(320, 64, 1.7f), Triple(340, 60, 1f),
                )) {
                    val cfg = android.content.res.Configuration(c.resources.configuration).apply { fontScale = scale }
                    val ctx = c.createConfigurationContext(cfg)
                    val panel = site.litzs.pulse.widget.PlaybackCard.view(ctx, Deck(listOf(track)), w, h)
                        .apply(ctx, android.widget.FrameLayout(ctx)) as android.view.ViewGroup
                    val density = ctx.resources.displayMetrics.density
                    val widthSpec = android.view.View.MeasureSpec.makeMeasureSpec(
                        (w * density).toInt(), android.view.View.MeasureSpec.EXACTLY,
                    )
                    val heightSpec = android.view.View.MeasureSpec.makeMeasureSpec(
                        (h * density).toInt(), android.view.View.MeasureSpec.EXACTLY,
                    )
                    panel.measure(widthSpec, heightSpec)
                    panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
                    val title = panel.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_title)
                    val toggle = panel.findViewById<android.view.View>(site.litzs.pulse.R.id.playback_toggle)
                    val next = panel.findViewById<android.view.View>(site.litzs.pulse.R.id.playback_next)
                    val prev = panel.findViewById<android.view.View>(site.litzs.pulse.R.id.playback_prev)
                    val sub = panel.findViewById<android.view.View>(site.litzs.pulse.R.id.playback_sub)
                    val disk = panel.findViewById<android.view.View>(site.litzs.pulse.R.id.playback_disk)
                    assertEquals("$w×$h font$scale", track.name, title.text.toString())
                    assertEquals("$w×$h font$scale", if (w == 185) 2 else 1, title.maxLines)
                    if (w == 185) {
                        assertTrue(
                            "$w×$h font$scale compact title width ${title.width}",
                            title.width >= (40 * density).toInt() - 1,
                        )
                    }
                    assertEquals("$w×$h font$scale title visible", android.view.View.VISIBLE, title.visibility)
                    val titleBounds = android.graphics.Rect()
                    title.getDrawingRect(titleBounds)
                    panel.offsetDescendantRectToMyCoords(title, titleBounds)
                    assertFalse("$w×$h font$scale title bounds $titleBounds", titleBounds.isEmpty)
                    assertTrue("$w×$h font$scale title bounds $titleBounds",
                        titleBounds.left >= 0 && titleBounds.right <= panel.width &&
                            titleBounds.top >= 0 && titleBounds.bottom <= panel.height)
                    for (target in listOf(prev, toggle, next)) {
                        assertEquals("$w×$h font$scale", android.view.View.VISIBLE, target.visibility)
                        assertTrue("$w×$h font$scale click target", target.hasOnClickListeners())
                        val bounds = android.graphics.Rect()
                        target.getDrawingRect(bounds)
                        panel.offsetDescendantRectToMyCoords(target, bounds)
                        assertFalse("$w×$h font$scale $bounds", bounds.isEmpty)
                        assertTrue("$w×$h font$scale $bounds", bounds.left >= 0 && bounds.right <= panel.width &&
                            bounds.top >= 0 && bounds.bottom <= panel.height)
                        if (w == 185 && target === prev) {
                            assertTrue("$w×$h font$scale title overlaps prev: $titleBounds / $bounds",
                                titleBounds.right <= bounds.left + 1)
                        }
                        assertTrue("touch target $w×$h font$scale ${bounds.width()}×${bounds.height()}",
                            bounds.width() >= (48 * density).toInt() - 1 &&
                                bounds.height() >= (48 * density).toInt() - 1)
                    }
                    if (w == 185) {
                        assertEquals(android.view.View.GONE, sub.visibility)
                        assertEquals(android.view.View.GONE, disk.visibility)
                    } else {
                        assertEquals(android.view.View.VISIBLE, sub.visibility)
                        val subBounds = android.graphics.Rect()
                        sub.getDrawingRect(subBounds)
                        panel.offsetDescendantRectToMyCoords(sub, subBounds)
                        assertFalse("$w×$h font$scale sub bounds", subBounds.isEmpty)
                        assertTrue("$w×$h font$scale sub inside $subBounds",
                            subBounds.left >= 0 && subBounds.right <= panel.width &&
                                subBounds.top >= 0 && subBounds.bottom <= panel.height)
                        assertEquals(
                            "$w×$h font$scale disk",
                            if (w >= 272) android.view.View.VISIBLE else android.view.View.GONE,
                            disk.visibility,
                        )
                        assertTrue("$w×$h font$scale sub text", panel.findViewById<android.widget.TextView>(
                            site.litzs.pulse.R.id.playback_sub).text.contains(track.artist))
                    }
                }
            }
        } finally {
            prefs.edit().putBoolean("hide-song", priorHide).apply()
            sections.edit().putBoolean(Part.MUSIC.name, priorMusic).apply()
        }
    }

    @Test fun recordCardTransportTargetsMeetMinimumAndStayClickable() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = MusicRoutes.prefs(c)
        val priorMusic = c.getSharedPreferences("sections_v3", 0).getBoolean(Part.MUSIC.name, true)
        val priorHide = prefs.getBoolean("hide-song", false)
        val track = Track(key, "海面与远处的山", "沿岸录音室", "海岸", "本机", 150, "song", "", "", 0, "")
        val words = LyricTimeline.parse("[00:01]一条很长很长的歌词不该挤掉播放按钮和下一首远方\n[00:05]下一句")
        try {
            c.getSharedPreferences("sections_v3", 0).edit().putBoolean(Part.MUSIC.name, true).apply()
            prefs.edit().putBoolean("hide-song", false).apply()
            ui.runOnUiThread {
                for (style in site.litzs.pulse.widget.RecordStyle.entries) {
                    for ((w, h, scale) in listOf(
                        Triple(208, 102, 1.7f), Triple(248, 110, 1f),
                        Triple(250, 110, 1f), Triple(340, 150, 1f),
                    )) {
                        val cfg = android.content.res.Configuration(c.resources.configuration).apply { fontScale = scale }
                        val ctx = c.createConfigurationContext(cfg)
                        val panel = site.litzs.pulse.widget.RecordCards.content(
                            ctx, style, 0, w, Deck(listOf(track)), words, 0, null, h,
                        ).apply(ctx, android.widget.FrameLayout(ctx)) as android.view.ViewGroup
                        val density = ctx.resources.displayMetrics.density
                        panel.measure(
                            android.view.View.MeasureSpec.makeMeasureSpec((w * density).toInt(), android.view.View.MeasureSpec.EXACTLY),
                            android.view.View.MeasureSpec.makeMeasureSpec((h * density).toInt(), android.view.View.MeasureSpec.EXACTLY),
                        )
                        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
                        val ids = listOf(
                            site.litzs.pulse.R.id.playback_toggle,
                            site.litzs.pulse.R.id.playback_next,
                            site.litzs.pulse.R.id.playback_prev,
                        )
                        for (id in ids) {
                            val target = panel.findViewById<android.view.View>(id)
                            assertEquals("$style ${w}×$h font$scale $id visibility",
                                android.view.View.VISIBLE, target.visibility)
                            assertTrue("$style ${w}×$h font$scale $id clickable", target.hasOnClickListeners())
                            val bounds = android.graphics.Rect()
                            target.getDrawingRect(bounds)
                            panel.offsetDescendantRectToMyCoords(target, bounds)
                            assertFalse("$style ${w}×$h font$scale bounds empty", bounds.isEmpty)
                            assertTrue("$style ${w}×$h font$scale touch ${bounds.width()}×${bounds.height()}",
                                bounds.width() >= (48 * density).toInt() - 1 &&
                                    bounds.height() >= (48 * density).toInt() - 1)
                            assertTrue("$style ${w}×$h font$scale inside panel $bounds",
                                bounds.left >= 0 && bounds.right <= panel.width &&
                                    bounds.top >= 0 && bounds.bottom <= panel.height)
                        }
                    }
                }
            }
        } finally {
            prefs.edit().putBoolean("hide-song", priorHide).apply()
            c.getSharedPreferences("sections_v3", 0).edit().putBoolean(Part.MUSIC.name, priorMusic).apply()
        }
    }

    @Test fun widgetResizeAndTransportRedrawStayCacheOnly() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val before = site.litzs.pulse.widget.RecordCards.refreshCount()
        val options = android.os.Bundle().apply {
            putInt(android.appwidget.AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 208)
            putInt(android.appwidget.AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 102)
        }
        site.litzs.pulse.widget.RecordCard().onAppWidgetOptionsChanged(
            c, android.appwidget.AppWidgetManager.getInstance(c), 999_999, options,
        )
        assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
        site.litzs.pulse.widget.PlaybackCard.redraw(c)
        assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
        site.litzs.pulse.widget.RecordCards.redrawCached(c)
        assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
    }

    @Test fun recordPrivacyToggleRedrawsMaskedStateFromCacheOnly() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = MusicRoutes.prefs(c)
        val id = 990001
        val sections = c.getSharedPreferences("sections_v3", 0)
        val priorMusic = sections.getBoolean(Part.MUSIC.name, true)
        val priorHideSong = prefs.getBoolean("hide-song", false)
        val priorHide = prefs.getBoolean("hide-record-$id", false)
        val track = Track(key, "隐藏测试曲名", "隐藏测试歌手", "隐藏测试专辑", "本机", 150, "song", "", "", 0, "")
        val words = LyricTimeline.parse("[00:01]不应泄露的歌词行")
        val lyricTitle = words.first().text.substringBefore('\n')
        fun title(context: android.content.Context): String {
            val panel = site.litzs.pulse.widget.RecordCards.content(
                context,
                site.litzs.pulse.widget.RecordStyle.LYRICS,
                id,
                300,
                Deck(listOf(track)),
                words,
                0,
                null,
                150,
            ).apply(context, android.widget.FrameLayout(context)) as android.view.ViewGroup
            return panel.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_title).text.toString()
        }
        try {
            sections.edit().putBoolean(Part.MUSIC.name, true).apply()
            prefs.edit().putBoolean("hide-song", false).remove("hide-record-$id").apply()
            val before = site.litzs.pulse.widget.RecordCards.refreshCount()
            assertEquals(lyricTitle, title(c))
            site.litzs.pulse.widget.setRecordHidden(c, id, true)
            assertTrue(site.litzs.pulse.widget.RecordCards.hidden(c, id))
            assertEquals(site.litzs.pulse.widget.RecordStyle.LYRICS.label, title(c))
            assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
            site.litzs.pulse.widget.setRecordHidden(c, id, false)
            assertFalse(site.litzs.pulse.widget.RecordCards.hidden(c, id))
            assertEquals(lyricTitle, title(c))
            assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
        } finally {
            prefs.edit().putBoolean("hide-song", priorHideSong)
                .let { if (priorHide) it.putBoolean("hide-record-$id", true) else it.remove("hide-record-$id") }
                .apply()
            sections.edit().putBoolean(Part.MUSIC.name, priorMusic).apply()
        }
    }

    @Test fun optionalIncrementalStylesAddRealInfoWithoutRefreshOrReplacingDefault() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = MusicRoutes.prefs(c)
        val recordId = 990101
        val playbackId = 990102
        val sections = c.getSharedPreferences("sections_v3", 0)
        val priorMusic = sections.getBoolean(Part.MUSIC.name, true)
        val keys = listOf("hide-song", "hide-record-$recordId", "detail-record-$recordId", "detail-playback-$playbackId")
        val prior = keys.associateWith { prefs.contains(it) to prefs.getBoolean(it, false) }
        val track = Track(key, "合成曲名", "合成歌手", "合成专辑", "本机", 150, "song", "", "", 0, "")
        val next = track.copy(key = "synthetic-next", name = "下一首合成歌曲")
        val deck = Deck(listOf(track, next))
        val words = LyricTimeline.parse("[00:01]当前合成歌词\n[00:05]下一句合成歌词")
        fun record(style: site.litzs.pulse.widget.RecordStyle): android.view.ViewGroup =
            site.litzs.pulse.widget.RecordCards.content(
                c, style, recordId, 340, deck, words, 0, null, 150,
            ).apply(c, android.widget.FrameLayout(c)) as android.view.ViewGroup
        fun playback(): android.view.ViewGroup =
            site.litzs.pulse.widget.PlaybackCard.view(c, deck, 340, 60, playbackId)
                .apply(c, android.widget.FrameLayout(c)) as android.view.ViewGroup
        try {
            sections.edit().putBoolean(Part.MUSIC.name, true).apply()
            prefs.edit().putBoolean("hide-song", false).apply()
            keys.forEach { prefs.edit().remove(it).apply() }
            val before = site.litzs.pulse.widget.RecordCards.refreshCount()

            val baseAlbum = record(site.litzs.pulse.widget.RecordStyle.ALBUM)
            assertEquals(android.view.View.GONE,
                baseAlbum.findViewById<android.view.View>(site.litzs.pulse.R.id.record_extra).visibility)
            assertFalse(baseAlbum.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.playback_sub).text.contains(next.name))

            site.litzs.pulse.widget.RecordCards.setRecordDetail(c, recordId, true)
            assertTrue(site.litzs.pulse.widget.recordDetail(c, recordId))
            assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
            val album = record(site.litzs.pulse.widget.RecordStyle.ALBUM)
            val albumExtra = album.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.record_extra)
            assertEquals(android.view.View.VISIBLE, albumExtra.visibility)
            assertTrue(albumExtra.text.contains("下一首") && albumExtra.text.contains(next.name))
            assertTrue(album.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.playback_title).text == track.name)
            val lyric = record(site.litzs.pulse.widget.RecordStyle.LYRICS)
            val lyricExtra = lyric.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.record_extra)
            assertEquals(android.view.View.VISIBLE, lyricExtra.visibility)
            assertTrue(lyricExtra.text.contains(track.artist) && lyricExtra.text.contains(track.album))

            prefs.edit().putBoolean("hide-record-$recordId", true).apply()
            val hidden = record(site.litzs.pulse.widget.RecordStyle.ALBUM)
            assertEquals(android.view.View.GONE,
                hidden.findViewById<android.view.View>(site.litzs.pulse.R.id.record_extra).visibility)
            assertEquals(site.litzs.pulse.widget.RecordStyle.ALBUM.label, hidden.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.playback_title).text.toString())
            assertFalse(hidden.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.playback_sub).text.contains(track.album))
            prefs.edit().putBoolean("hide-record-$recordId", false).apply()

            val basePlayback = playback()
            assertFalse(basePlayback.findViewById<android.widget.TextView>(
                site.litzs.pulse.R.id.playback_sub).text.contains(track.album))
            site.litzs.pulse.widget.PlaybackCard.setPlaybackDetail(c, playbackId, true)
            assertTrue(site.litzs.pulse.widget.PlaybackCard.playbackDetail(c, playbackId))
            assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
            val detailedPlayback = playback()
            val sub = detailedPlayback.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_sub)
            assertTrue(sub.text.contains(track.album) && sub.text.contains(track.artist))

            prefs.edit().putBoolean("hide-song", true).apply()
            val hiddenPlayback = playback()
            val hiddenSub = hiddenPlayback.findViewById<android.widget.TextView>(site.litzs.pulse.R.id.playback_sub)
            assertFalse(hiddenSub.text.contains(track.album) || hiddenSub.text.contains(track.name))
        } finally {
            keys.forEach { key ->
                val (had, value) = prior.getValue(key)
                val editor = prefs.edit()
                if (had) editor.putBoolean(key, value) else editor.remove(key)
                editor.apply()
            }
            sections.edit().putBoolean(Part.MUSIC.name, priorMusic).apply()
        }
    }

    @Test fun readingBoardPathUsesFinalTextScaleAndRendersAllFacesWithoutOverlap() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis() / 1000
        val g = Glimpse(
            title = "合成书名",
            note = "第二章 海岸与灯塔",
            at = now,
            a = 62,
            values = listOf(0, 120, 3600, 240, 0, 480, 60),
            labels = listOf("一", "二", "三", "四", "五", "六", "七"),
        )
        for ((w, h) in listOf(152f to 92f, 320f to 138f, 350f to 216f)) {
            for (fontScale in listOf(1.7f, 2.0f)) {
                val cfg = android.content.res.Configuration(base.resources.configuration).apply {
                    this.fontScale = fontScale
                }
                val ctx = base.createConfigurationContext(cfg)
                val finalScale = WidgetSizing.textScale(fontScale)
                val baseFaces = listOf(
                    ReadingFace(0, "synthetic-reading"),
                    ReadingFace(1, "synthetic-reading", "合成摘录正文保留原文"),
                    ReadingFace(2, "synthetic-reading"),
                )
                val faces =
                    baseFaces + if (w >= 150f && h >= 124f)
                        listOf(ReadingFace(0, "synthetic-reading", detail = true)) else emptyList()
                val signatures = mutableMapOf<Int, Int>()
                for (face in faces) {
                    val plan = readingCardPlan(w, h, finalScale, face.detail)
                    val continuation = readingContinuationGeometry(h, finalScale, plan)
                    for (slot in continuation.slots) {
                        assertTrue("$w×$h@$fontScale slot inside $slot",
                            slot.top >= -0.01f && slot.bottom <= h + 0.01f)
                    }
                    for ((a, b) in continuation.slots.zipWithNext()) {
                        assertTrue("$w×$h@$fontScale continuation overlap $a -> $b",
                            b.centerY - a.centerY >= (a.size + b.size) / 2f - 0.01f)
                    }
                    val excerpt = readingExcerptGeometry(h, finalScale, plan)
                    assertTrue(excerpt.rows >= 1)
                    assertTrue(excerpt.blockTop >= excerpt.textTop - 0.01f)
                    assertTrue(excerpt.blockTop + excerpt.blockHeight <= excerpt.textBottom + 0.01f)
                    assertTrue(excerpt.blockTop + excerpt.blockHeight <= excerpt.label.top + 0.01f)
                    assertTrue(excerpt.label.top >= 0f && excerpt.label.bottom <= h + 0.01f)
                    assertTrue(excerpt.barTop >= 0f && excerpt.barBottom > excerpt.barTop)
                    assertTrue(excerpt.barBottom <= h + 0.01f)
                    val footprint = readingFootprintGeometry(w, h, finalScale, plan)
                    assertTrue(footprint.label.top >= 0f && footprint.label.bottom <= h + 0.01f)
                    assertTrue(footprint.title.bottom <= h + 0.01f)
                    assertTrue(
                        "$w×$h@$fontScale footprint header overlap",
                        footprint.title.centerY - footprint.label.centerY >=
                            (footprint.title.size + footprint.label.size) / 2f - 0.01f,
                    )
                    assertTrue(footprint.barTopMin >= footprint.title.bottom - 0.01f)
                    assertTrue(footprint.barBottom >= footprint.barTopMin)
                    assertTrue(footprint.barMaxHeight <= footprint.barBottom - footprint.barTopMin + 0.01f)
                    footprint.day?.let { day ->
                        assertTrue(day.top >= footprint.barBottom)
                        assertTrue(day.bottom <= h + 0.01f)
                    }
                    val bmp = Board.render(ctx, w, h, 570_000) { reading(ctx, face, g) }
                    try {
                        assertTrue(bmp.width > 0 && bmp.height > 0)
                        assertEquals(
                            w.toDouble() / h.toDouble(),
                            bmp.width.toDouble() / bmp.height.toDouble(),
                            .06,
                        )
                        val pixels = IntArray(bmp.width * bmp.height)
                        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                        val hash = java.util.Arrays.hashCode(pixels)
                        signatures[face.kind * 2 + if (face.detail) 1 else 0] = hash
                    } finally {
                        bmp.recycle()
                    }
                }
                assertTrue(
                    "$w×$h@$fontScale three reading faces must render",
                    signatures.keys.containsAll(listOf(0, 2, 4)),
                )
                assertEquals(
                    "$w×$h@$fontScale three reading faces must render distinctly",
                    3,
                    setOf(signatures.getValue(0), signatures.getValue(2), signatures.getValue(4)).size,
                )
                if (faces.size == 4) {
                    assertTrue(
                        "$w×$h@$fontScale detail face must render its added information",
                        signatures.getValue(0) != signatures.getValue(1),
                    )
                }
            }
        }
    }

    @Test fun musicHideSongHelperWritesPreferenceAndKeepsCacheRedraw() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = MusicRoutes.prefs(c)
        val had = prefs.contains("hide-song")
        val prior = prefs.getBoolean("hide-song", false)
        try {
            val before = site.litzs.pulse.widget.RecordCards.refreshCount()
            setMusicHideSong(c, true)
            assertTrue(prefs.getBoolean("hide-song", false))
            assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
            setMusicHideSong(c, false)
            assertFalse(prefs.getBoolean("hide-song", true))
            assertEquals(before, site.litzs.pulse.widget.RecordCards.refreshCount())
        } finally {
            val editor = prefs.edit()
            if (had) editor.putBoolean("hide-song", prior) else editor.remove("hide-song")
            editor.apply()
        }
    }

    @Test fun musicFinderScopesNeverFallThroughOrSelectTheWrongEdition():Unit=kotlinx.coroutines.runBlocking {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val id=java.util.UUID.randomUUID().toString().take(9)
        val song=Track("local-"+id,"录音"+id,"歌者"+id,"专辑"+id,"手机",108,"song","","",1728000,"","content://example.invalid/"+id)
        val other=song.copy(key="online",source="qq",document="",artist="另一人")
        val exact=song.copy(key="same",source="netease",document="")
        val remix=exact.copy(key="remix",duration=170)
        val nas=song.copy(key="nas",document="litz-nas:source:track",source="飞牛")
        val mix=ListeningLibrary.save(c,"歌单"+id,listOf(song,song))
        try {
            var remotes=0
            var connections=0
            val finder=SongSearch(c,{connections++;null}) {q,_->
                remotes++
                if(q.provider=="mix")throw java.io.IOException()
                listOf(exact,other,remix,exact.copy(key="another",source="qq"))
            }
            val home=finder.submit(SongQuery(id))
            assertEquals(listOf(song),home.songs)
            assertEquals(setOf(SongKind.ARTIST,SongKind.ALBUM,SongKind.MIX),home.groups.map {it.kind}.toSet())
            assertEquals(listOf(song,song),home.groups.single{it.kind==SongKind.MIX}.open().songs)
            assertEquals(0,remotes);assertEquals(0,connections)
            assertTrue(runCatching {finder.submit(SongQuery(id,MusicScope.NAS))}.exceptionOrNull() is NasError)
            assertEquals(0,remotes);assertEquals(1,connections)
            assertTrue(runCatching {finder.submit(SongQuery(id,MusicScope.ONLINE))}.isFailure)
            assertEquals(1,remotes);assertEquals(listOf(song),home.songs)
            val web=finder.submit(SongQuery(id,MusicScope.ONLINE,SongKind.ARTIST,"qq"))
            assertEquals(2,web.groups.count {it.title==song.artist})
            assertFalse(song.sameRecording(other))
            assertFalse(song.sameRecording(remix))
            assertEquals(listOf(song,nas,remix,other,exact),musicVersionOrder(exact,listOf(other,remix,nas,exact,song)))
            assertTrue(song.soundInfo().contains("128 kbps"))
            val now=Deck(listOf(song,other,exact),2,82000L,108000L)
            val next=now.substitute(song,now.position)
            assertEquals(now.ids.take(2),next.ids.take(2))
            assertEquals(82000L,next.position)
            assertNotEquals(now.currentId,next.currentId)
        }finally {ListeningLibrary.remove(c,mix)}
    }

    @Test fun portableQueueRejectsPathsSkipsUnknownAndRemainsPaused():Unit=kotlinx.coroutines.runBlocking {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val song=Track(key,"桥下","初阳","落日","netease",163,"song","","",0,"https://images.invalid/?token=cover")
        val local=song.copy(key="local-key",document="content://private.invalid/tree/file",source="手机")
        val nas=local.copy(key="nas-key",document="litz-nas:ee3d0618-afac-4a9f-ad59-bfe1de41aa93:opaqueID")
        val d=Deck(listOf(local,song,nas,song),3,83000,163000,playing=true,mode=QueueMode.ALL)
        val data=MusicHandoff.encode(d)
        val text=data.toString()
        for(secret in listOf("private.invalid","images.invalid","token","local-key","nas-key","ee3d0618","opaqueID"))
            assertFalse(text.contains(secret))
        val remapped=MusicHandoff.preview(data,listOf(nas),true)
        assertEquals(1,remapped.unavailable)
        val paused=remapped.resume()
        assertEquals(2,paused.index)
        assertEquals(3,paused.ids.toSet().size)
        assertEquals(83000L,paused.position)
        assertFalse(paused.playing)
        assertEquals(QueueMode.ALL,paused.mode)
        val shuffled=d.copy(mode=QueueMode.RANDOM,shuffled=listOf(3,0,2,1).map(d.ids::get))
        val exported=MusicHandoff.encode(shuffled)
        assertFalse(exported.toString().contains(d.ids.first().toString()))
        val resumed=MusicHandoff.preview(exported,listOf(nas),true).resume()
        assertEquals(listOf(2,1,0),resumed.playbackIndices())
        assertEquals(83000L,resumed.position)
        assertFalse(resumed.playing)
        val invalid=exported.put("shuffle",JSONArray(listOf(0,0,2,3)))
        val safelyRestored=MusicHandoff.preview(invalid,listOf(nas),true).resume()
        assertEquals(safelyRestored.currentId,safelyRestored.shuffled.first())
        assertEquals(safelyRestored.ids.toSet(),safelyRestored.shuffled.toSet())
        assertEquals(4,MusicHandoff.preview(data,emptyList(),false).unavailable)
        val different=local.copy(key="different",artist="另一位歌手")
        assertNull(MusicHandoff.preview(data,listOf(different),true).entries.first().value)
        val skipped=MusicHandoff.preview(MusicHandoff.encode(d.copy(index=0)),emptyList(),true).resume()
        assertEquals(0L,skipped.position)
        val file=File(c.cacheDir,"portable.litz")
        val uri=android.net.Uri.fromFile(file)
        try {
            val password="synthetic secret only"
            MusicHandoff.saveFile(c,d,uri,password)
            assertFalse(file.readBytes().decodeToString().contains("桥下"))
            assertTrue(runCatching {MusicHandoff.loadFile(c,uri,"incorrect password")}.isFailure)
            assertEquals(text,MusicHandoff.loadFile(c,uri,password).toString())
        } finally {file.delete()}
    }

    @Test fun phoneMixesAreVersionedAndListeningIsSeparate():Unit=kotlinx.coroutines.runBlocking {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val token=java.util.UUID.randomUUID().toString()
        val a=Track("song-"+token,"桥下","初阳","冬季","本机",150,"song","","",0,"","content://example.invalid/"+token)
        val b=a.copy(key="other-"+token,name="旅人")
        val prefs=MusicRoutes.prefs(c)
        val record=prefs.getBoolean("record",true)
        val m=ListeningLibrary.save(c,"冬日",listOf(a,b,a))
        try {
            assertEquals(listOf(a,b,a),ListeningLibrary.tracks(c,m))
            val next=ListeningLibrary.save(c,"冬日回忆",listOf(a,a,b),m)
            assertTrue(runCatching {ListeningLibrary.save(c,"旧版本",listOf(b),m)}.exceptionOrNull() is MixConflict)
            assertEquals(listOf(a,a,b),ListeningLibrary.tracks(c,next))
            assertNotEquals(next.version,m.version)
            ListeningLibrary.pin(c,next)
            assertTrue(ListeningLibrary.mixes(c).single {it.id==m.id}.pinned)
            ListeningLibrary.like(c,a,true)
            val added=ListeningLibrary.lookup(c,a.key)!!.added
            assertTrue(ListeningLibrary.entries(c,MusicView.FAVORITES,"初阳").any {it.track.key==a.key})
            val midnight=java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            prefs.edit().putBoolean("record",true).apply()
            ListeningLibrary.record(c,a,5000,midnight+2000)
            val history=ListeningLibrary.history(c,a)
            assertEquals(5000L,history.millis)
            assertEquals(2000L,history.hours[0])
            assertEquals(added,ListeningLibrary.lookup(c,a.key)!!.added)
            assertTrue(ListeningLibrary.entries(c,MusicView.FREQUENT).any {it.track.key==a.key && it.millis==5000L})
            prefs.edit().putBoolean("record",false).apply()
            ListeningLibrary.record(c,a,5000,midnight+8000)
            assertEquals(5000L,ListeningLibrary.history(c,a).millis)
            ListeningLibrary.like(c,a,false)
            assertFalse(ListeningLibrary.lookup(c,a.key)!!.liked)
            assertTrue(ListeningLibrary.entries(c,MusicView.RECENT).any {it.track.key==a.key})
        } finally {
            ListeningLibrary.mixes(c).find {it.id==m.id}?.let {ListeningLibrary.remove(c,it)}
            prefs.edit().putBoolean("record",record).apply()
        }
    }

    @Test fun spokenBooksAreExplicitKeepEpisodesAndNeverGuessAfterAListEdit() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=c.getSharedPreferences("sections_v3",0)
        val reader=Part.READER.enabled(c)
        val music=Part.MUSIC.enabled(c)
        val a=Track("local-"+java.util.UUID.randomUUID(),"山顶来信","朗读者","雾灯","手机",128,"song","","",0,"")
        val b=a.copy(key="local-"+java.util.UUID.randomUUID(),name="渡口")
        val songs=listOf(a,b,a)
        val mix=kotlinx.coroutines.runBlocking {ListeningLibrary.save(c,"雾灯与山路",songs)}
        val previous=AudioBooks.ids(c)
        try {
            prefs.edit().putBoolean("READER",true).putBoolean("MUSIC",true).apply()
            assertFalse(mix.id in AudioBooks.ids(c))
            val d=Deck(songs,2,83_000L).copy(bookMix=BookMix(mix.id,mix.version))
            AudioBooks.capture(c,d)
            assertNull(AudioBooks.point(c,mix.id))
            AudioBooks.mark(c,mix.id,true)
            assertEquals(previous+mix.id,AudioBooks.ids(c))
            val restored=LitzPlayer.readQueue(LitzPlayer.savedQueue(d))
            assertEquals(d.bookMix,restored.bookMix)
            assertEquals(2,restored.index)
            AudioBooks.capture(c,restored)
            val saved=checkNotNull(AudioBooks.point(c,mix.id))
            assertEquals("1:23",saved.elapsed)
            assertEquals(2,saved.resolve(mix,songs))
            val changed=mix.copy(version=mix.version+1)
            assertNull(saved.resolve(changed,listOf(a,a,b)))
            assertNull(saved.resolve(changed,listOf(a,b)))
            assertNull(d.without(0).bookMix)
            assertNull(d.move(1,0).bookMix)
            assertNull(d.insert(listOf(a),true)!!.bookMix)
            val active=d.at(1,12600L)
            prefs.edit().putBoolean("READER",false).apply()
            AudioBooks.capture(c,active)
            assertEquals(saved,AudioBooks.point(c,mix.id))
            prefs.edit().putBoolean("READER",true).apply()
            AudioBooks.capture(c,active)
            val next=checkNotNull(AudioBooks.point(c,mix.id))
            assertEquals(2,next.resolve(changed,listOf(a,a,b)))
            assertNull(next.resolve(changed,listOf(a,a)))
            assertNull(next.resolve(changed,listOf(b,b)))
            AudioBooks.capture(c,d.copy(loading=true))
            assertEquals(next,AudioBooks.point(c,mix.id))
            ui.setContent {ChajianTheme {AudioShelf{}}}
            ui.waitUntil(8000){ui.onAllNodesWithText("雾灯与山路").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithText("选集").performClick()
            ui.waitUntil(8000){ui.onAllNodesWithText("从上次位置续听").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithText("渡口").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回有声书").performClick()
            ui.onNodeWithText("移出书房").performClick()
            ui.onNodeWithText("确认移出").performClick()
            ui.waitForIdle()
            assertNull(AudioBooks.point(c,mix.id))
            assertEquals(previous,AudioBooks.ids(c))
            assertEquals(songs,kotlinx.coroutines.runBlocking {ListeningLibrary.tracks(c,mix)})
            AudioBooks.mark(c,mix.id,true)
        } finally {
            kotlinx.coroutines.runBlocking {ListeningLibrary.remove(c,mix)}
            prefs.edit().putBoolean("READER",reader).putBoolean("MUSIC",music).apply()
        }
        assertEquals(previous,AudioBooks.ids(c))
    }

    @Test fun offlineBatchDeduplicatesKeepsSuccessAndRetriesOnlyMissingFiles() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        val folder=File(c.cacheDir,"install").apply {mkdirs()}
        val one=File(folder,"batch-one.wav")
        val two=File(folder,"batch-two.wav")
        val bytes=driver.context.assets.open("codec-fixture/Canyon.wav").use {it.readBytes()}
        one.writeBytes(bytes)
        two.writeBytes(bytes.copyOf(3000))
        fun song(file:File,id:Char)=Track("batch-"+id.toString().repeat(24),file.name,"试听","原件","本机",12,
            "song","","",bytes.size.toLong(),"",androidx.core.content.FileProvider.getUriForFile(c,c.packageName+".install",file).toString())
        val a=song(one,'a')
        val b=song(two,'b')
        val web=song(one,'c').copy(document="",source="online")
        fun waitText(text:String)=ui.waitUntil(14000) {ui.onAllNodesWithText(text,substring=true).fetchSemanticsNodes().isNotEmpty()}
        try {
            ui.setContent { ChajianTheme { OfflinePanel(listOf(a,b,a,web)){} } }
            waitText("排除 1 首")
            ui.onNodeWithText("全选").performClick()
            ui.onNodeWithText("保存到手机 2").performClick()
            waitText("1 首已保存")
            waitText("选择失败项")
            val saved=PhoneAudio.offline(c,a)
            assertArrayEquals(bytes,saved.readBytes())
            assertFalse(PhoneAudio.offline(c,b).isFile)
            assertFalse(PhoneAudio.offline(c,web).isFile)
            val version=saved.lastModified()
            two.writeBytes(bytes)
            ui.onNodeWithText("选择失败项").performClick()
            ui.onNodeWithText("保存到手机 1").performClick()
            waitText("2 首已保存")
            assertEquals(version,saved.lastModified())
            assertArrayEquals(bytes,PhoneAudio.offline(c,b).readBytes())
            ui.onNodeWithText("全选").performClick()
            ui.onNodeWithText("清除副本 2").performClick()
            ui.onNodeWithText("清除副本").performClick()
            waitText("0 首已保存")
            assertFalse(saved.exists())
            assertFalse(PhoneAudio.offline(c,b).exists())
            assertArrayEquals(bytes,one.readBytes())
            assertArrayEquals(bytes,two.readBytes())
        } finally {
            kotlinx.coroutines.runBlocking {
                listOf(a,b).forEach {runCatching{PhoneAudio.clear(c,it)}}
            }
            one.delete();two.delete()
        }
    }

    @Test fun editingOneDuplicateInPhonePlaylistPreservesOthers() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val item=Track("z"+"f".repeat(23),"纸窗","午后","山房","本机",14,"song","","",0,"")
        val different=item.copy(key="z"+"b".repeat(23),name="远行")
        val seed=kotlinx.coroutines.runBlocking { ListeningLibrary.save(c,"工作日",listOf(item,different,item)) }
        try {
            ui.setContent {ChajianTheme {LocalMixEditor(seed,{}){_,_->}}}
            ui.waitUntil(8000){ui.onAllNodesWithText("纸窗").fetchSemanticsNodes().size==2}
            ui.onNodeWithText("编辑").performClick()
            ui.onAllNodesWithText("纸窗")[0].performClick()
            ui.onNodeWithText("移除 1").performClick()
            ui.onNodeWithText("撤销移除").performScrollTo().performClick()
            ui.waitUntil(8000){ui.onAllNodesWithText("纸窗").fetchSemanticsNodes().size==2}
            ui.onAllNodesWithText("纸窗")[0].performClick()
            ui.onNodeWithText("移除 1").performScrollTo().performClick()
            ui.onNodeWithText("保存").performScrollTo().performClick()
            ui.waitUntil(8000){ui.onAllNodesWithText("编辑").fetchSemanticsNodes().isNotEmpty()}
            kotlinx.coroutines.runBlocking {
                val saved=ListeningLibrary.mixes(c).single {it.id==seed.id}
                assertEquals(listOf(different,item),ListeningLibrary.tracks(c,saved))
            }
        } finally {
            kotlinx.coroutines.runBlocking {ListeningLibrary.mixes(c).find {it.id==seed.id}?.let {ListeningLibrary.remove(c,it)}}
        }
    }

    @Test fun duplicateOccurrencesLongQueueAndWindowEdges() {
        val first=Track(key,"听潮","青山","合辑","网易云",45,"song","","",0,"")
        val second=first.copy(key="c".repeat(24),name="等风")
        val base=Deck(listOf(first,second,first),2,2540L)
        val reduced=base.without(0)
        assertEquals(1,reduced.index)
        assertEquals(base.ids.last(),reduced.currentId)
        assertEquals(2540L,reduced.position)
        val reordered=base.move(0,2)
        assertEquals(base.currentId,reordered.currentId)
        assertEquals(listOf(second,first,first),reordered.songs)
        val undo=base.undoAgainst(reordered.copy(position=4200L))
        assertEquals(base.ids,undo.ids)
        assertEquals(4200L,undo.position)
        val plus=requireNotNull(base.insert(listOf(second,first),true))
        assertEquals(plus.songs.size,plus.ids.distinct().size)
        val full=Deck(List(QueueIds.LIMIT){first})
        assertNull(full.insert(listOf(second),true))
        assertEquals(QueueIds.LIMIT,full.songs.size)
        for(n in listOf(999,1000,1001,1205)) {
            val items=List(n){i->first.copy(name="歌曲"+(i+1))}
            val test=Deck(items,998,7200)
            val moved=test.move(0,n-1)
            assertEquals(test.currentId,moved.currentId)
            assertEquals(997,moved.index)
            val path=PlaybackWindow(n,QueueMode.ORDERED,998)
            assertEquals(if(n==999)0 else 999,path.skip(998,1))
            assertTrue(998 in path.around(998))
            val next=test.insert(listOf(first),true)!!
            assertEquals(n+1,next.ids.distinct().size)
            assertEquals(test.currentId,next.currentId)
        }
        val songs=List(1205){i->first.copy(name="歌曲"+(i+1))}
        val saved=Deck(songs,998,83_000L,120_000L)
        val back=LitzPlayer.readQueue(LitzPlayer.savedQueue(saved))
        assertEquals(saved.ids,back.ids)
        assertEquals(1205,back.songs.size)
        assertEquals(83_000L,back.position)
        for(mode in QueueMode.entries) {
            val path=PlaybackWindow(songs.size,mode,998)
            var position=998
            val played=mutableSetOf<Int>()
            repeat(1205) {
                assertTrue(played.add(position))
                val sub=path.around(position)
                assertEquals(PlaybackWindow.SIZE,sub.size)
                val i=sub.indexOf(position)
                assertTrue(i>=0)
                val next=path.skip(position,1)
                if(i<sub.lastIndex)assertEquals(next,sub[i+1])
                if(mode!=QueueMode.RANDOM && position==999)assertEquals(1000,next)
                position=next
            }
            assertEquals(998,position)
        }
    }

    @Test fun restoredQueueSeeksBeforePlaybackWithoutStartingAService() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1" && PhoneIdentity.HUB == "https://test.invalid/pulse")
        assertNull(LitzPlayer.service)
        val old = LitzPlayer.state.value
        val a = Track(key,"晚风","树影","窗外","本机",0,"song","","",0,"","content://example.invalid/test")
        val b = a.copy(key="e".repeat(24),name="湖畔",duration=73)
        val deck = Deck(songs=listOf(a,b),duration=90_057L,position=12_000L,playing=true,mode=QueueMode.ALL)
        val record = LitzPlayer.savedQueue(deck)
        val restored = LitzPlayer.readQueue(record)
        assertFalse(restored.playing)
        assertEquals(90_057L,restored.duration)
        assertEquals(12_000L,restored.position)
        assertEquals(QueueMode.ALL,restored.mode)
        record.remove("durationMs")
        assertEquals(73_000L,LitzPlayer.readQueue(record.put("index",1)).duration)
        try {
            ui.runOnUiThread { LitzPlayer.publish(c,restored,true) }
            ui.setContent { ChajianTheme { PlayerRoom(null){} } }
            ui.onNodeWithText("已暂停").assertIsDisplayed()
            ui.onNodeWithText("正在播放").assertDoesNotExist()
            ui.onNodeWithContentDescription("播放进度").assertIsEnabled().performTouchInput {
                swipe(center.copy(x=width*.15f),center.copy(x=width*.68f),350)
            }
            ui.waitUntil(5_000) { LitzPlayer.state.value.position in 45_000L..78_000L }
            val newState = LitzPlayer.state.value
            assertEquals(newState.position, LitzPlayer.readQueue(LitzPlayer.savedQueue(newState)).position)
            ui.runOnIdle { LitzPlayer.remove(c,0) }
            assertEquals(0L,LitzPlayer.state.value.position)
            assertEquals(73_000L,LitzPlayer.state.value.duration)
            assertFalse(LitzPlayer.state.value.playing)
            assertNull(LitzPlayer.service)
        } finally { ui.runOnIdle { LitzPlayer.publish(c,old,true) } }
    }


    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun sixFormatsPlayThroughAPostOnlyNasWithRealDecoderAndRangeSeeks() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val formats=linkedMapOf("Cedar.flac" to ("audio/flac" to "FLAC"),"Moon.ogg" to ("audio/ogg" to "Vorbis"),
            "River.mp3" to ("audio/mpeg" to "MP3"),"Amber.opus" to ("audio/ogg" to "Opus"),
            "Glass.m4a" to ("audio/mp4" to "AAC"),"Canyon.wav" to ("audio/wav" to "PCM"))
        val home=NasProfile(NasRoute.HOME,"https://audio.invalid","listener","only-fixture","",false)
        val samples=formats.keys.mapIndexed { i,name ->
            val doc="litz-nas:"+home.identity+":demo"+i
            Track("nas-"+site.litzs.pulse.reader.digest(doc),name,"试音","合成曲集","飞牛",12,"song","","",0,"",doc,
                if(i==0)"al-session-blue" else "")
        }
        val jacket=artPng(android.graphics.Color.BLUE)
        val requests=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val ranges=java.util.concurrent.atomic.AtomicInteger()
        PlaybackTransport.fixture=okhttp3.OkHttpClient.Builder().addInterceptor { chain->
            val req=chain.request()
            check(req.url.host=="audio.invalid" && req.url.query==null && req.method=="POST")
            if(req.url.encodedPath=="/rest/getCoverArt.view") {
                return@addInterceptor okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1)
                    .request(req).code(200).message("OK").body(jacket.toResponseBody("image/png".toMediaType())).build()
            }
            check(req.url.encodedPath.endsWith("/stream.view"))
            val form=okio.Buffer().apply {req.body!!.writeTo(this)}.readUtf8().split('&')
            check("format=raw" in form)
            val index=form.single {it.startsWith("id=demo")}.substringAfter("demo").toInt()
            val name=samples[index].name
            val mime=formats.getValue(name).first
            val bytes=driver.context.assets.open("codec-fixture/$name").use {it.readBytes()}
            val range=req.header("Range")?.removePrefix("bytes=")
            val start=range?.substringBefore('-')?.toIntOrNull() ?: 0
            val end=minOf(bytes.lastIndex,range?.substringAfter('-')?.toIntOrNull() ?: bytes.lastIndex)
            requests.add(name)
            val reply=okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("NAS fixture").header("Accept-Ranges","bytes").header("Content-Type",mime)
            if(start>bytes.lastIndex) return@addInterceptor reply.code(416).header("Content-Range","bytes */"+bytes.size)
                .body(ByteArray(0).toResponseBody()).build()
            if(range!=null) {
                reply.header("Content-Range","bytes $start-$end/"+bytes.size)
                if(start>0)ranges.incrementAndGet()
            }
            reply.code(if(range==null)200 else 206).header("Content-Length",(end-start+1).toString())
                .body(bytes.copyOfRange(start,end+1).toResponseBody(mime.toMediaType())).build()
        }.build()
        try {
            NasAccess.select(c,home)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            samples.forEach { track->
                ui.runOnIdle { LitzPlayer.play(c,listOf(track)) }
                ui.waitUntil(15000) {
                    val deck=LitzPlayer.state.value
                    deck.track?.key==track.key && deck.playing && deck.position>50 && LitzPlayer.format.value?.key==track.key
                }
                val format=requireNotNull(LitzPlayer.format.value)
                assertEquals(track.name,formats.getValue(track.name).second,format.codec)
                assertEquals(NasRoute.HOME,LitzPlayer.route.value)
                assertTrue(track.name,format.seekable)
                if(track==samples.first()) {
                    val occurrence=LitzPlayer.state.value.currentId
                    ui.waitUntil(6000) {
                        ui.runOnIdle {
                            val player=LitzPlayer.service?.sessions?.singleOrNull()?.player
                            player?.mediaMetadata?.artworkData!=null
                        }
                    }
                    ui.runOnIdle {
                        val player=checkNotNull(LitzPlayer.service).sessions.single().player
                        assertEquals(occurrence.toString(),player.currentMediaItem?.mediaId)
                        assertNull(player.mediaMetadata.artworkUri)
                        val bytes=checkNotNull(player.mediaMetadata.artworkData)
                        assertTrue(bytes.size<=131072)
                        val image=checkNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size))
                        assertTrue(android.graphics.Color.blue(image.getPixel(0,0))>230)
                        image.recycle()
                    }
                } else ui.runOnIdle {
                    val player=checkNotNull(LitzPlayer.service).sessions.single().player
                    assertNull(player.currentMediaItem?.mediaMetadata?.artworkData)
                }
                ui.runOnIdle {LitzPlayer.seek(c,7250)}
                ui.waitUntil(8000) {LitzPlayer.state.value.let {it.track?.key==track.key && it.playing && it.position>=7000}}
                assertTrue(LitzPlayer.state.value.error.isEmpty())
            }
            assertEquals(formats.keys,requests)
            assertTrue("extractors opened an actual byte range",ranges.get()>0)
        } finally {
            ui.runOnIdle {LitzPlayer.stop(c,true)}
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.HOME)
        }
    }

    @Test fun registeredHomeToRelayPreserves83SecondsAndPausesOnUnverifiedAudio() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val point=ResumePoint("42",83000L,true)
        assertFalse(point.confirmed("42",0,false))
        assertFalse(point.confirmed("43",83000,true))
        assertFalse(point.confirmed("42",80999,true))
        assertTrue(point.confirmed("42",81000,true))
        val home=NasProfile(NasRoute.HOME,"https://home.invalid","listener","home-fixture","",false)
        val gate="f".repeat(40)
        val relay=NasProfile(NasRoute.RELAY,"https://relay.invalid","","relay-fixture",gate,false)
        val id="recording"
        val ref="litz-nas:"+home.identity+":"+id
        val tag="nas-"+site.litzs.pulse.reader.digest(ref)
        val seconds=145
        val n=16000*seconds
        val audio=java.nio.ByteBuffer.allocate(n+44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        audio.put("RIFF".toByteArray()).putInt(36+n).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2)
            .putShort(16).put("data".toByteArray()).putInt(n)
        val track=Track(tag,"山间回声","小乐团","海岸","飞牛",seconds,"song","","",n.toLong(),"",ref)
        val pref=c.getSharedPreferences("sections_v3",0)
        val before=Part.MUSIC.enabled(c)
        val code=java.util.concurrent.atomic.AtomicInteger(200)
        val homeCount=java.util.concurrent.atomic.AtomicInteger()
        val viaRelay=java.util.concurrent.atomic.AtomicInteger()
        val checked=java.util.concurrent.atomic.AtomicInteger()
        val mismatch=java.util.concurrent.atomic.AtomicBoolean()
        val bad=java.util.concurrent.atomic.AtomicBoolean()
        PlaybackTransport.fixture=okhttp3.OkHttpClient.Builder().addInterceptor { chain->
            val r=chain.request()
            val local=r.url.host=="home.invalid"
            val request=okio.Buffer().apply {r.body?.writeTo(this)}.readUtf8()
            if(r.url.query!=null || r.method!="POST" ||
                (local && ("apiKey=" in request || r.header("X-Litz-Gate")!=null || "u=listener" !in request)) ||
                (!local && (r.url.host!="relay.invalid" || "apiKey=relay-fixture" !in request ||
                    r.header("X-Litz-Gate")!=gate || "u=listener" in request)))bad.set(true)
            val reply=okhttp3.Response.Builder().request(r).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("Synthetic network")
            if(r.url.encodedPath.endsWith("getSong.view")) {
                checked.incrementAndGet()
                val song=JSONObject().put("id",id).put("title",track.name)
                    .put("artist",if(mismatch.get())"另一人" else track.artist).put("duration",seconds)
                val data=JSONObject().put("subsonic-response",JSONObject().put("status","ok").put("song",song))
                return@addInterceptor reply.code(200).body(data.toString().toResponseBody()).build()
            }
            if(local)homeCount.incrementAndGet() else viaRelay.incrementAndGet()
            if(local && code.get()==0)throw javax.net.ssl.SSLHandshakeException("fixture")
            if(local && code.get()!=200)return@addInterceptor reply.code(code.get()).body("".toResponseBody()).build()
            val first=r.header("Range")?.substringAfter("bytes=")?.substringBefore("-")?.toIntOrNull()?:0
            val body=audio.array().copyOfRange(first,n+44)
            if(first>0)reply.header("Content-Range","bytes "+first+"-"+(n+43)+"/"+(n+44))
            reply.code(if(first>0)206 else 200).header("Content-Type","audio/wav")
                .header("Content-Length",body.size.toString()).header("Accept-Ranges","bytes")
                .body(body.toResponseBody("audio/wav".toMediaType())).build()
        }.build()
        pref.edit().putBoolean(Part.MUSIC.name,true).apply()
        try {
            NasAccess.select(c,home)
            NasAccess.select(c,relay)
            MusicRoutes.pair(c,true)
            MusicRoutes.change(c,RoutePreference.AUTO)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.play(c,listOf(track)) }
            ui.waitUntil(15000){ LitzPlayer.state.value.playing && LitzPlayer.route.value==NasRoute.HOME }
            val current=LitzPlayer.state.value.currentId
            ui.waitUntil(9000){LitzPlayer.format.value?.sampleRate==8000}
            assertEquals("PCM",LitzPlayer.format.value?.codec)
            assertEquals(1,LitzPlayer.format.value?.channels)
            assertTrue(LitzPlayer.format.value?.seekable==true)
            ui.runOnIdle {LitzPlayer.seek(c,12500)}
            ui.waitUntil(9000){LitzPlayer.state.value.position>=12500 && LitzPlayer.state.value.playing}
            PlaybackTransport.radio=false
            ui.runOnIdle {LitzPlayer.service!!.transportChanged(false)}
            ui.waitUntil(13000){LitzPlayer.route.value==NasRoute.RELAY && LitzPlayer.state.value.playing}
            assertEquals(current,LitzPlayer.state.value.currentId)
            assertTrue(LitzPlayer.state.value.position>=12500)
            PlaybackTransport.radio=true
            ui.runOnIdle {LitzPlayer.service!!.transportChanged(true)}
            ui.waitUntil(13000){LitzPlayer.route.value==NasRoute.HOME && LitzPlayer.state.value.playing}
            assertEquals(current,LitzPlayer.state.value.currentId)
            PlaybackTransport.radio=null
            ui.runOnIdle {
                LitzPlayer.seek(c,21000)
                LitzPlayer.seek(c,17200)
                LitzPlayer.seek(c,83000)
            }
            ui.waitUntil(10000){ LitzPlayer.state.value.let{it.playing && it.position>=83000} }
            code.set(503)
            ui.runOnIdle { LitzPlayer.routeChanged() }
            ui.waitUntil(18000){ LitzPlayer.state.value.playing && LitzPlayer.route.value==NasRoute.RELAY }
            val continued=LitzPlayer.state.value
            assertEquals(current,continued.currentId)
            assertEquals(track,continued.track)
            assertTrue("Position after route change: "+continued.position,continued.position in 81000L..85000L)
            assertTrue(viaRelay.get()>0 && checked.get()>0)
            assertFalse(bad.get())
            // A paused player must stay paused during reconnection.
            ui.runOnIdle {LitzPlayer.toggle(c)}
            ui.waitUntil(5000){!LitzPlayer.state.value.playing}
            val count=viaRelay.get()
            ui.runOnIdle {LitzPlayer.routeChanged()}
            ui.waitUntil(16000){viaRelay.get()>count && LitzPlayer.state.value.seekable}
            assertFalse(LitzPlayer.state.value.playing)
            val previous=viaRelay.get()
            code.set(401)
            val oldHome=homeCount.get()
            ui.runOnIdle { LitzPlayer.play(c,listOf(track),offset=83000) }
            ui.waitUntil(12000){LitzPlayer.state.value.failure==PlaybackIssue.ACCOUNT}
            assertEquals(oldHome+1,homeCount.get())
            assertEquals(previous,viaRelay.get())
            code.set(0)
            ui.runOnIdle { LitzPlayer.play(c,listOf(track),offset=83000) }
            ui.waitUntil(12000){LitzPlayer.state.value.error.contains("证书")}
            assertEquals(oldHome+2,homeCount.get())
            assertEquals(previous,viaRelay.get())
            assertFalse(LitzPlayer.state.value.playing)
            mismatch.set(true)
            MusicRoutes.verified.clear()
            code.set(503)
            ui.runOnIdle { LitzPlayer.play(c,listOf(track),offset=83000) }
            ui.waitUntil(14000){LitzPlayer.state.value.failure==PlaybackIssue.TRACK}
            assertEquals(previous,viaRelay.get())
            assertFalse(LitzPlayer.state.value.playing)
            assertEquals(83000L,LitzPlayer.state.value.position)
            assertFalse(bad.get())
        } finally {
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            PlaybackTransport.radio=null
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.HOME)
            NasAccess.forget(c,NasRoute.RELAY)
            pref.edit().putBoolean(Part.MUSIC.name,before).apply()
        }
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
            ui.runOnIdle { LitzPlayer.toggle(c);LitzPlayer.seek(c,11200);LitzPlayer.changeMode(c) }
            ui.waitUntil(6000){ LitzPlayer.state.value.position in 11100L..11400L }
            assertFalse(LitzPlayer.state.value.playing)
            assertEquals(QueueMode.ALL,LitzPlayer.state.value.mode)
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(8000) { LitzPlayer.state.value.index==1 && LitzPlayer.state.value.playing }
            ui.onNodeWithText("南亭").assertIsDisplayed()
            kotlinx.coroutines.runBlocking {
                PhoneAudio.save(c,one)
                assertEquals(file.length(),PhoneAudio.offline(c,one).length())
                assertTrue(ListeningLibrary.lookup(c,one.key)!!.offline)
                // The backing content URI is now inaccessible. All subsequent playback must use the copy.
                assertTrue(file.delete())
            }
            val long=List(1205){n->one.copy(name="曲目"+(n+1))}
            ui.runOnIdle { LitzPlayer.play(c,long,long[998]) }
            ui.waitUntil(12000){ LitzPlayer.state.value.index==998 && LitzPlayer.state.value.playing }
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(8000){ LitzPlayer.state.value.index==999 && LitzPlayer.state.value.playing }
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(8000){ LitzPlayer.state.value.index==1000 && LitzPlayer.state.value.playing }
            val chosen=LitzPlayer.state.value.currentId
            ui.runOnIdle { LitzPlayer.seek(c,6200);LitzPlayer.relocate(c,0,1204) }
            ui.waitUntil(8000){ LitzPlayer.state.value.index==999 && LitzPlayer.state.value.position>=6200 }
            assertEquals(chosen,LitzPlayer.state.value.currentId)
            ui.runOnIdle { LitzPlayer.undo(c);LitzPlayer.sleep(-1) }
            ui.waitUntil(6000){ LitzPlayer.state.value.index==1000 && LitzPlayer.state.value.stopAfter }
            ui.runOnIdle { LitzPlayer.sleep(2) }
            assertFalse(LitzPlayer.state.value.stopAfter)
            assertTrue(LitzPlayer.state.value.stopAt>0)
            ui.runOnIdle { LitzPlayer.sleep(0) }
            assertEquals(0L,LitzPlayer.state.value.stopAt)
            pref.edit().putBoolean(Part.MUSIC.name,false).apply()
            ui.waitUntil(5000){ !LitzPlayer.state.value.playing && LitzPlayer.service==null }
        } finally {
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            pref.edit().putBoolean(Part.MUSIC.name,before).apply()
            kotlinx.coroutines.runBlocking {PhoneAudio.clear(c,one)}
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

    @Test fun aWrappedCueFillsOneRowAtATimeAndRewindsWhenPaused() {
        // The next timestamp closes a synthetic 12-second cue. Translation is a separate row.
        val main = "田".repeat(12)
        val raw = "[00:01]<00:01>$main\n[00:01]译文\n[00:13]末"
        val position = androidx.compose.runtime.mutableIntStateOf(1000)
        ui.setContent {
            ChajianTheme {
                Box(Modifier.width(154.dp)) {
                    TimedLyrics(raw, position.intValue, true, large = true, playing = false) {}
                }
            }
        }
        val row = ui.onNodeWithText(main, useUnmergedTree = true)
        ui.onAllNodesWithText("译文", useUnmergedTree = true).assertCountEquals(1)
        val results = mutableListOf<TextLayoutResult>()
        row.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        assertTrue(layout.lineCount >= 2)
        val boundary = layout.getLineEnd(0, visibleEnd = true)
        val second = layout.getLineEnd(1, visibleEnd = true)
        fun colors(image: Bitmap, line: Int): Pair<Boolean, Boolean> {
            val top = layout.getLineTop(line).toInt() + 1
            val bottom = minOf(image.height, layout.getLineBottom(line).toInt()) - 1
            assertTrue(bottom > top)
            val pixels = IntArray(image.width * (bottom - top))
            image.getPixels(pixels, 0, image.width, 0, top, image.width, bottom - top)
            // Tide is green-dominant and Copper red-dominant. Ignore antialiased edges.
            fun tint(pixel: Int) = android.graphics.Color.green(pixel) - android.graphics.Color.red(pixel)
            return pixels.any { tint(it) > 60 } to pixels.any { tint(it) < -60 }
        }
        fun checkFrame(at: Int, firstTint: Pair<Boolean, Boolean>, secondTint: Pair<Boolean, Boolean>) {
            ui.runOnIdle { position.intValue = at }
            ui.waitForIdle()
            val image = row.captureToImage().asAndroidBitmap()
            assertEquals(firstTint, colors(image, 0))
            assertEquals(secondTint, colors(image, 1))
        }
        val early = 1000 + boundary * 500
        checkFrame(early, true to true, false to true)
        checkFrame(1000 + (boundary + second) * 500, true to false, true to true)
        checkFrame(early, true to true, false to true)
    }

    @Test fun manualLyricsDoNotJumpBackUntilRequested() {
        val position=androidx.compose.runtime.mutableIntStateOf(2000)
        val raw=(0..48).joinToString("\n"){ "[00:"+it.toString().padStart(2,'0')+"]第 "+it+" 句" }
        var seek=-1
        ui.setContent {ChajianTheme { TimedLyrics(raw,position.intValue,true,adjust=200){seek=it} }}
        ui.onNode(hasScrollAction()).performTouchInput {swipeUp(durationMillis=520)}
        ui.onNodeWithText("回到当前").assertIsDisplayed()
        ui.runOnIdle {position.intValue=3000}
        ui.onNodeWithText("回到当前").assertIsDisplayed().performClick()
        ui.onNodeWithText("第 3 句").assertIsDisplayed().performClick()
        ui.runOnIdle {assertEquals(2800,seek)}
        ui.onNodeWithText("回到当前").assertDoesNotExist()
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
