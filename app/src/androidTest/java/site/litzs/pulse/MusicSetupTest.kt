package site.litzs.pulse

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class MusicSetupTest {
    @get:Rule val ui=createComposeRule()
    private fun code(relay:String="https://relay.invalid",home:String="https://home.invalid",
        user:String="听歌",key:String="demo-only-password",gate:String="g".repeat(44)) =
        "LITZ-MUSIC/1|"+listOf(relay,home,user,key,gate).joinToString("|") {
            Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray())
        }

    @Test fun invalidPayloadCannotGrantHttpOrBorrowPreviousCredentials() {
        val raw=code()
        for (text in listOf("", "https://example.org", "{}", raw+"|identity",raw.dropLast(1),
            raw.replace("/1|","/3|"),code(gate=""),code(gate="a".repeat(31)),code(key=""),
            code(relay="http://relay.invalid"),code(home="http://example.org"),
            code(home="http://127.0.0.1"),code(home="http://10.0.0.3",user=""),
            code(relay="https://user@site.invalid"),code(relay="https://site.invalid/?q=value"),
            code(relay="https://site.invalid/#anchor"),code(key="a\nb"),code().repeat(30))) {
            assertNull(MusicSetupCode.decode(text))
        }
        val relay=checkNotNull(MusicSetupCode.decode(code(home="",user="")))
        assertEquals("API 密钥",relay.method)
        assertFalse(relay.hasBoth)
        val direct=checkNotNull(MusicSetupCode.decode(code(relay="",gate="",home="http://192.168.8.5:4533")))
        assertTrue(direct.localHttp)
        assertNull(direct.relayAddress)
        assertFalse(relay.toString().contains("demo-only-password"))
    }

    @Test fun lumaReaderHandlesRotationOffsetPixelStrideAndShortLastRow() {
        val expected=code()
        val image=BookCode.encode(expected)
        val n=image.width
        val a=IntArray(n*n)
        image.getPixels(a,0,n,0,0,n,n)
        image.recycle()
        val offset=17
        val stride=n*2+24
        val pixels=ByteBuffer.allocate(offset+stride*(n-1)+n*2-1)
        for (y in 0 until n) for(x in 0 until n)
            pixels.put(offset+y*stride+x*2,(a[(n-1-x)*n+y] and 255).toByte())
        pixels.position(offset)
        val scanner=ScanLuma()
        assertEquals(expected,scanner.read(pixels,stride,2,0,0,n))
        assertEquals(offset,pixels.position())
        pixels.limit(pixels.limit()-1)
        assertNull(scanner.read(pixels,stride,2,0,0,n))
        scanner.release()
        assertTrue(runCatching { BookCode.accepted(expected) }.isFailure)
    }

    @Test fun visiblePreviewHandlesWideAndRotatedMonitorCodes() {
        val payload=code()
        val source=BookCode.encode(payload)
        val rotation=android.graphics.Matrix().apply {postRotate(90f)}
        val wide=android.graphics.Bitmap.createScaledBitmap(source,720,416,false)
        val frame=android.graphics.Bitmap.createBitmap(wide,0,0,wide.width,wide.height,rotation,false)
        try {
            assertEquals(payload,PreviewScan.read(frame))
            assertFalse(frame.isRecycled)
        } finally { frame.recycle();wide.recycle();source.recycle() }
    }

    @Test fun reviewNeverDisplaysSecretsAndLocalHttpRequiresConsent() {
        val parsed=checkNotNull(MusicSetupCode.decode(code(relay="",gate="",home="http://192.168.8.5:4533")))
        ui.setContent { ChajianTheme { MusicSetupReview(parsed,{},{}) {} } }
        ui.onNodeWithText("http://192.168.8.5:4533").assertExists()
        ui.onNodeWithText("demo-only-password",substring=true).assertDoesNotExist()
        ui.onNodeWithTag("music-scan-save").assertIsNotEnabled()
        ui.onNodeWithText("允许家庭 HTTP").performClick()
        ui.onNodeWithTag("music-scan-save").assertIsEnabled()
    }

    @Test fun pairedVerificationIsAllOrNothingAndOldScansNeverWin():Unit=runBlocking {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val old=NasProfile(NasRoute.RELAY,"https://old.invalid","demo","old","a".repeat(40),false)
        val pair=checkNotNull(MusicSetupCode.decode(code()))
        try {
            NasAccess.forget(c,NasRoute.HOME)
            NasAccess.select(c,old)
            val before=NasAccess.changes.value
            val checked=mutableListOf<NasRoute>()
            val fail=runCatching {
                pair.install(c,true,before) {
                    checked.add(it.mode)
                    if(it.mode==NasRoute.HOME)throw NasError("fixture")
                }
            }
            assertTrue(fail.exceptionOrNull() is NasError)
            assertEquals(listOf(NasRoute.RELAY,NasRoute.HOME),checked)
            assertEquals(old.identity,NasAccess.read(c)?.identity)
            assertNull(NasAccess.read(c,NasRoute.HOME))
            pair.install(c,false,before) {}
            assertNull(NasAccess.read(c,NasRoute.HOME))
            assertFalse(MusicRoutes.paired(c))
            val saved=checkNotNull(NasAccess.read(c))
            assertEquals("听歌",saved.account)
            assertTrue(runCatching {pair.install(c,true,before){}}.isFailure)
            pair.install(c,true,NasAccess.changes.value) {}
            assertTrue(MusicRoutes.paired(c))
            assertEquals(RoutePreference.AUTO,MusicRoutes.preference(c))
            assertEquals(saved.identity,NasAccess.read(c,NasRoute.RELAY)?.identity)
            assertFalse(MusicRoutes.editAllowed(c,checkNotNull(NasAccess.read(c,NasRoute.HOME))))
        } finally {
            NasAccess.forget(c,NasRoute.RELAY)
            NasAccess.forget(c,NasRoute.HOME)
        }
    }

    @Test fun rawJpegFallbackIsScaledBeforeCachingAndTinyCoversStayUntouched():Unit=runBlocking {
        val profile=NasProfile(NasRoute.RELAY,"https://art.invalid","demo","demo","r".repeat(48),false)
        val row=NasGroup("album","example","offline",1,true,cover="album-cover")
        fun make(width:Int,height:Int):ByteArray {
            val bitmap=android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.RGB_565)
            try {
                bitmap.eraseColor(0xff336688.toInt())
                val out=java.io.ByteArrayOutputStream()
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,out))
                return out.toByteArray()
            } finally {bitmap.recycle()}
        }
        suspend fun fetch(raw:ByteArray):ByteArray {
            val client=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val req=chain.request()
                if(req.url.encodedPath!="/rest/getCoverArt.view") throw java.io.IOException("fixture")
                okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK").body(raw.toResponseBody()).build()
            }.build()
            return NasMusic(profile,client).thumbnail(row)
        }
        val small=make(164,164)
        assertArrayEquals(small,fetch(small))
        val limited=fetch(make(2048,1024))
        val opt=android.graphics.BitmapFactory.Options().apply {inJustDecodeBounds=true}
        android.graphics.BitmapFactory.decodeByteArray(limited,0,limited.size,opt)
        assertEquals(164,opt.outWidth)
        assertEquals(82,opt.outHeight)
        assertTrue(runCatching {fetch(byteArrayOf(1,2,3))}.isFailure)
        assertTrue(runCatching {fetch(ByteArray((2 shl 20)+1))}.isFailure)
    }

    @Test fun leavingAnAlbumCancelsTheInFlightCoverRequest():Unit=runBlocking {
        val profile=NasProfile(NasRoute.RELAY,"https://art.invalid","demo","demo","r".repeat(48),false)
        val group=NasGroup("album","sample","demo",1,true,cover="sample-id")
        val started=CompletableDeferred<okhttp3.Call>()
        val release=java.util.concurrent.CountDownLatch(1)
        val client=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.await(10,java.util.concurrent.TimeUnit.SECONDS)
            throw java.io.IOException("fixture closed")
        }.build()
        val reader=launch { NasMusic(profile,client).thumbnail(group) }
        try {
            val request=withTimeout(8000) { started.await() }
            withTimeout(3000) {reader.cancelAndJoin()}
            assertTrue(request.isCanceled())
        } finally { release.countDown(); reader.cancel() }
    }

    @Test fun nasSongsKeepTheirOwnArtAndAnAlbumFallbackAcrossQueueRestores():Unit=runBlocking {
        val home=NasProfile(NasRoute.HOME,"https://fixture.invalid","demo","fixture","",false)
        val songs=JSONArray()
            .put(JSONObject().put("id","a").put("albumId","A").put("coverArt","mf-a_v3"))
            .put(JSONObject().put("id","b").put("albumId","A").put("coverArt",JSONObject.NULL))
            .put(JSONObject().put("id","c").put("coverArt","https://ignored.invalid/image"))
        val api=NasMusic(home,okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request=chain.request()
            val root=JSONObject().put("status","ok")
            when(request.url.encodedPath) {
                "/rest/search3.view" -> root.put("searchResult3",JSONObject().put("song",songs))
                "/rest/getAlbum.view" -> root.put("album",JSONObject().put("song",songs).put("coverArt","al-A_v2"))
                "/rest/getPlaylist.view" -> root.put("playlist",JSONObject().put("entry",songs).put("coverArt","pl-mix"))
                "/rest/getAlbumList2.view" -> root.put("albumList2",JSONObject().put("album",
                    JSONArray().put(JSONObject().put("id","A"))))
                else -> throw java.io.IOException("unexpected request")
            }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(JSONObject().put("subsonic-response",root).toString().toResponseBody()).build()
        }.build())
        val flat=api.browse(NasList.TRACKS,0).tracks
        assertEquals(listOf("mf-a_v3","A",""),flat.map {it.nasCover})
        val group=api.browse(NasList.RECENT,0).groups.single()
        assertEquals("A",group.cover)
        val album=api.browse(NasList.RECENT,0,group=group).tracks
        assertEquals(listOf("mf-a_v3","al-A_v2","al-A_v2"),album.map {it.nasCover})
        val mixed=api.browse(NasList.PLAYLISTS,0,group=group.copy(album=false,cover="pl-mix")).tracks
        assertEquals(flat,mixed)
        val saved=LitzPlayer.savedQueue(Deck(album))
        val restored=LitzPlayer.readQueue(saved)
        assertEquals("al-A_v2",restored.songs.first().pressing.nasAlbumArt)
        assertEquals("mf-a_v3",restored.songs.first().nasCover)
        saved.getJSONArray("items").getJSONObject(0).getJSONObject("pressing").remove("nasAlbumArt")
        assertEquals("",LitzPlayer.readQueue(saved).songs.first().pressing.nasAlbumArt)
        assertFalse(saved.toString().contains("fixture.invalid"))
    }

    @Test fun sharedArtRejectsPlaceholdersAndStaleWritesWithoutCrossingAccounts():Unit=runBlocking {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val profile=NasProfile(NasRoute.HOME,"https://covers.invalid","demo","sample","",false)
        val other=NasProfile(NasRoute.HOME,"https://covers.invalid","other","sample","",false)
        val prefs=MusicRoutes.prefs(c)
        val show=prefs.getBoolean("showNasArt",true)
        val log=java.util.concurrent.CopyOnWriteArrayList<String>()
        val started=CompletableDeferred<Unit>()
        val release=java.util.concurrent.CountDownLatch(1)
        fun art(color:Int):ByteArray {
            val bitmap=android.graphics.Bitmap.createBitmap(18,18,android.graphics.Bitmap.Config.ARGB_8888)
            val out=java.io.ByteArrayOutputStream()
            try {
                bitmap.eraseColor(color)
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out))
                return out.toByteArray()
            } finally {bitmap.recycle()}
        }
        val real=art(android.graphics.Color.BLUE)
        val standIn=art(android.graphics.Color.GRAY)
        fun song(p:NasProfile,cover:String,second:String=""):Track {
            val doc="litz-nas:"+p.identity+":item"
            return Track("nas-"+site.litzs.pulse.reader.digest(doc),"样音","合成","曲集","飞牛",60,
                "song","","",1200,"",doc,cover,Pressing(nasAlbumArt=second))
        }
        val first=song(profile,"album")
        val group=NasGroup("group","测试","合成",1,true,cover="album")
        PlaybackTransport.fixture=okhttp3.OkHttpClient.Builder().addInterceptor {chain->
            val r=chain.request()
            val f=r.body as okhttp3.FormBody
            val fields=(0 until f.size).associate {f.name(it) to f.value(it)}
            val id=fields.getValue("id")
            log.add(id+"-"+fields["size"])
            val response=okhttp3.Response.Builder().request(r).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
            val data=when(id) {
                "pending"->{response.header("Cache-Control","no-store");standIn}
                "broken"->byteArrayOf(2,4,5)
                "forbidden"->{response.code(403);standIn}
                "late"->{started.complete(Unit);release.await(12,java.util.concurrent.TimeUnit.SECONDS);real}
                else->real
            }
            response.body(data.toResponseBody()).build()
        }.build()
        try {
            NasAccess.select(c,profile)
            PhoneAudio.clearCovers(c)
            val directory=java.io.File(c.cacheDir,"song-art").apply {mkdirs()}
            // Legacy 5.3.1 paths can contain valid, but unrelated, placeholder PNGs.
            java.io.File(directory,site.litzs.pulse.reader.digest(first.key)).writeBytes(standIn)
            java.io.File(directory,"group-"+site.litzs.pulse.reader.digest(profile.identity+"|album")).writeBytes(standIn)
            prefs.edit().putBoolean("showNasArt",false).apply()
            assertNull(PhoneAudio.listArt(c,first))
            assertNull(PhoneAudio.groupArt(c,profile,group))
            assertTrue(log.isEmpty())
            prefs.edit().putBoolean("showNasArt",true).apply()
            val shared=listOf(async {PhoneAudio.listArt(c,first)},async {PhoneAudio.groupArt(c,profile,group)},
                async {PhoneAudio.listArt(c,first)}).awaitAll()
            val thumb=checkNotNull(shared.first())
            assertTrue(shared.all {it==thumb})
            assertArrayEquals(real,thumb.readBytes())
            assertEquals(listOf("album-164"),log.toList())
            thumb.writeBytes(byteArrayOf(1,2,3))
            assertArrayEquals(real,checkNotNull(PhoneAudio.listArt(c,first)).readBytes())
            assertEquals(2,log.size)
            val full=checkNotNull(PhoneAudio.playingArt(c,first))
            assertEquals("album-560",log.last())
            assertNotEquals(full,thumb)
            assertEquals(full,PhoneAudio.listArt(c,first))
            assertEquals(full,PhoneAudio.groupArt(c,profile,group))
            assertEquals(3,log.size)
            val own=song(profile,"own","album")
            assertNotEquals(full,checkNotNull(PhoneAudio.listArt(c,own)))
            assertEquals("own-164",log.last())
            assertNull(PhoneAudio.listArt(c,song(profile,"pending")))
            assertNull(PhoneAudio.listArt(c,song(profile,"pending")))
            assertEquals(1,log.count {it=="pending-164"})
            PhoneAudio.retryListArt()
            val alternate=song(profile,"pending","album-2")
            assertArrayEquals(real,checkNotNull(PhoneAudio.listArt(c,alternate)).readBytes())
            assertEquals(listOf("pending-164","album-2-164"),log.takeLast(2))
            assertNull(PhoneAudio.listArt(c,song(profile,"broken")))
            assertNull(PhoneAudio.listArt(c,song(profile,"forbidden","unused")))
            assertEquals("forbidden-164",log.last())
            val inflight=async { PhoneAudio.listArt(c,song(profile,"late")) }
            withTimeout(8000){started.await()}
            val files=directory.list().orEmpty().toSet()
            NasAccess.select(c,other)
            release.countDown()
            assertNull(inflight.await())
            assertEquals(files,directory.list().orEmpty().toSet())
            assertNull(PhoneAudio.listArt(c,first))
            assertNull(PhoneAudio.playingArt(c,first))
            assertNull(PhoneAudio.groupArt(c,profile,group))
            assertEquals("late-164",log.last())
            val newFile=checkNotNull(PhoneAudio.listArt(c,song(other,"album")))
            assertNotEquals(thumb,newFile)
            assertEquals(3,log.count {it=="album-164"})
        } finally {
            release.countDown()
            prefs.edit().putBoolean("showNasArt",show).apply()
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.HOME)
            PhoneAudio.clearCovers(c)
        }
    }

    @Test fun pagePreviewIsBoundedAndNeverFollowsAnotherUser() {
        val trail=NasTrail()
        val first=NasRoutePage()
        val result=NasPage(groups=listOf(NasGroup("a","sample","fixture",3,true)))
        trail.read("one")
        trail.rememberPage("one",first,4,100,result)
        assertSame(result,trail.preview("one",first,4,200))
        assertNull(trail.preview("one",first,4,90100))
        assertNull(trail.preview("one",first,5,200))
        assertNull(trail.preview("two",first,4,200))
        assertNull(trail.preview("one",first.copy(page=1),4,200))
        for(i in 1..10)trail.rememberPage("one",first.copy(page=i),4,100,result)
        assertNull(trail.preview("one",first,4,200))
        trail.read("two")
        trail.read("one")
        assertNull(trail.preview("one",first.copy(page=2),4,200))
    }
}
