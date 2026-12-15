package site.litzs.pulse

import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.digest
import site.litzs.pulse.ui.PlayerStrip
import site.litzs.pulse.ui.theme.ChajianTheme

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicFastStartTest {
    @get:Rule val ui=createComposeRule()
    private val photo=2*1024*1024
    private val skip=42+4+photo
    private val ranges=CopyOnWriteArrayList<String>()
    private val audio by lazy {
        val original=InstrumentationRegistry.getInstrumentation().context.assets
            .open("codec-fixture/Cedar.flac").use { it.readBytes() }
        check(original.copyOfRange(0,4).decodeToString()=="fLaC" && original[7].toInt()==34)
        val header=original.copyOfRange(0,42)
        val last=header[4].toInt() and 128
        header[4]=0
        header + byteArrayOf((last or 6).toByte(),32,0,0) + ByteArray(photo){33} +
            original.copyOfRange(42,original.size)
    }

    private fun fixture(change:Boolean=false):OkHttpClient=OkHttpClient.Builder().addInterceptor { chain ->
        val r=chain.request()
        check(r.method=="POST" && r.url.host=="audio.invalid" && r.header("X-Litz-Gate")=="g".repeat(48))
        val range=r.header("Range")?.removePrefix("bytes=")
        ranges.add(range?:"full")
        val start=range?.substringBefore('-')?.toIntOrNull()?:0
        val end=minOf(range?.substringAfter('-')?.toIntOrNull()?:audio.lastIndex,audio.lastIndex)
        val bytes=audio.copyOfRange(start,end+1)
        Response.Builder().protocol(Protocol.HTTP_1_1).request(r).message("Offline music fixture")
            .code(if(range==null)200 else 206)
            .header("Content-Type","audio/flac").header("Content-Length",bytes.size.toString())
            .header("ETag",if(change && start>0) "\"second\"" else "\"fixture\"")
            .apply {if(range!=null)header("Content-Range","bytes "+start+"-"+end+"/"+audio.size)}
            .body(bytes.toResponseBody("audio/flac".toMediaType())).build()
    }.build()

    @Test fun playbackReusesCatalogTlsButNotItsWholeRequestDeadline() {
        val catalog=NasMusic.http
        val player=NasMusic.playerHttp
        assertSame(catalog.connectionPool,player.connectionPool)
        assertSame(catalog.sslSocketFactory,player.sslSocketFactory)
        assertEquals(21000,catalog.callTimeoutMillis)
        assertEquals(0,player.callTimeoutMillis)
        assertEquals(35000,player.readTimeoutMillis)
        assertFalse(player.followRedirects || player.followSslRedirects || player.retryOnConnectionFailure)
    }

    private fun request()=DataSpec.Builder().setUri(Uri.parse("https://audio.invalid/rest/stream.view"))
        .setHttpMethod(DataSpec.HTTP_METHOD_POST).setHttpBody("id=sample".toByteArray())
        .setHttpRequestHeaders(mapOf("X-Litz-Gate" to "g".repeat(48))).setCustomData(FlacLead).build()

    @Test fun ignoresUnsupportedRangesButNeverRetriesRejectedCredentials() {
        val raw=ByteArray(42000){(it%251).toByte()}
        for (code in listOf(200,400,416,501,401,403)) {
            ranges.clear()
            val network=OkHttpClient.Builder().addInterceptor { chain ->
                val req=chain.request()
                val range=req.header("Range")
                ranges.add(range?:"full")
                val status=if(range==null)200 else code
                val body=if(status==200)raw else byteArrayOf()
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("test")
                    .header("Content-Length",body.size.toString())
                    .body(body.toResponseBody("audio/flac".toMediaType())).build()
            }.build()
            val ds=RelayAudioSource(OkHttpDataSource.Factory(network).createDataSource())
            try {
                if (code==401 || code==403) {
                    val fail=runCatching {ds.open(request())}.exceptionOrNull()
                    assertEquals(code,(fail as androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException).responseCode)
                    assertEquals(listOf("bytes=0-32767"),ranges)
                } else {
                    assertEquals(raw.size.toLong(),ds.open(request()))
                    assertEquals(listOf("bytes=0-32767","full"),ranges)
                    val sample=ByteArray(32)
                    assertEquals(32,ds.read(sample,0,sample.size))
                    assertArrayEquals(raw.copyOf(32),sample)
                }
            } finally {ds.close()}
        }
    }

    @Test fun normalSeeksAndUnmarkedRequestsNeverStartThePictureProbe() {
        val ds=RelayAudioSource(OkHttpDataSource.Factory(fixture()).createDataSource())
        try {
            assertEquals(audio.size.toLong()-skip,ds.open(request().subrange(skip.toLong())))
            assertEquals(listOf("$skip-"),ranges)
        } finally {ds.close()}
        ranges.clear()
        try {
            assertEquals(audio.size.toLong(),ds.open(request().buildUpon().setCustomData(null).build()))
            assertEquals(listOf("full"),ranges)
        } finally {ds.close()}
    }

    @Test fun paddingPreservesEveryAudioByteAndChangedVersionsFallBackToFullRequest() {
        for (change in listOf(false,true)) {
            ranges.clear()
            val ds=RelayAudioSource(OkHttpDataSource.Factory(fixture(change)).createDataSource())
            val spec=request()
            val bytes=ByteArray(audio.size)
            try {
                assertEquals(audio.size.toLong(),ds.open(spec))
                var i=0
                while(i<bytes.size) {
                    val n=ds.read(bytes,i,minOf(4097,bytes.size-i))
                    check(n>0)
                    i+=n
                }
                assertEquals(-1,ds.read(ByteArray(1),0,1))
            } finally { ds.close() }
            assertEquals("0-32767",ranges[0])
            assertEquals("$skip-",ranges[1])
            val expected=audio.copyOf()
            if(change)assertEquals("full",ranges.last()) else {
                assertEquals(2,ranges.size)
                expected[42]=((expected[42].toInt() and 128) or 1).toByte()
                expected.fill(0,46,skip)
            }
            assertArrayEquals(expected,bytes)
        }
    }

    @Test fun playerDecodesAndSeeksWithoutFetchingLargeEmbeddedArtwork() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val relay=NasProfile(NasRoute.RELAY,"https://audio.invalid","demo","offline","g".repeat(48),false)
        val ref="litz-nas:"+relay.identity+":sample"
        val track=Track("nas-"+digest(ref),"Cedar","Synthetic","Example","飞牛",12,"song","","",
            audio.size.toLong(),"",ref,"",Pressing(sourceCodec="FLAC"))
        PlaybackTransport.fixture=fixture()
        try {
            NasAccess.select(c,relay)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.play(c,listOf(track)) }
            ui.waitUntil(18000) {
                val deck=LitzPlayer.state.value
                deck.track?.key==track.key && deck.playing && deck.position>50 && LitzPlayer.format.value?.key==track.key
            }
            assertTrue(ranges.contains("0-32767"))
            assertTrue(ranges.contains("$skip-"))
            assertFalse(ranges.contains("full"))
            assertEquals("FLAC",LitzPlayer.format.value?.codec)
            assertEquals(NasRoute.RELAY,LitzPlayer.route.value)
            ui.runOnIdle { LitzPlayer.seek(c,7250) }
            ui.waitUntil(8000) { LitzPlayer.state.value.let {it.playing && it.position>=7000} }
            assertTrue(LitzPlayer.state.value.error.isEmpty())
        } finally {
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.RELAY)
        }
    }
}
