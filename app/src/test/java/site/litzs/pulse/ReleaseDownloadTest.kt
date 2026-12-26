package site.litzs.pulse

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import site.litzs.pulse.data.*

class ReleaseDownloadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val content = ByteArray(203401) { (it * 37 + it / 256).toByte() }
    private fun release(data: ByteArray = content, version: String = "9.1.2"): Release {
        val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        return Release(version, Releases.PAGE + "/download/v$version/Litz-$version.apk", hash, data.size.toLong())
    }
    private fun engine(block: (Request) -> Response) = OkHttpClient.Builder()
        .addInterceptor { block(it.request()) }.build()
    private fun reply(request: Request, data: ByteArray, code: Int = 200, range: String? = null,
                      unknown: Boolean = false): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { if (range != null) header("Content-Range",range) }
            .body(if (unknown) Buffer().write(data).asResponseBody(null,-1) else data.toResponseBody())
            .build()

    private fun valid(file: File) = assertArrayEquals(content, file.readBytes())
    private fun stopEarly(bytes: Int) {
        val transfer = ReleaseDownload(tmp.root, release(), engine {
            reply(it, content.copyOf(bytes), unknown = true)
        })
        val error = runCatching { transfer.fetch({}, { fail("Incomplete APK reached verification") }) }.exceptionOrNull()
        assertTrue(error is IOException && error !is ReleaseMismatch)
        assertEquals(bytes.toLong(), transfer.present())
        assertFalse(File(tmp.root,"install/Litz-9.1.2.apk").exists())
    }

    @Test fun mirrorCannotReplacePublicEvidenceOrInjectOtherUrls() {
        val official = release().copy(versionCode = 54, asset = 123)
        val mirror = release().copy(asset = 456)
        assertEquals(official, Releases.matchMirror(mirror, official))
        assertThrows(ReleaseBlocked::class.java) { Releases.matchMirror(mirror, null) }
        assertThrows(ReleaseBlocked::class.java) { Releases.matchMirror(mirror.copy(digest = "a".repeat(64)), official) }
        assertThrows(IllegalArgumentException::class.java) {
            ReleaseDownload(tmp.root, mirror.copy(download = "https://invalid.example/other.apk"), engine { error("no network") })
        }
        val dl = ReleaseDownload(tmp.root, official, engine { reply(it, content) })
        val file = dl.fetch({}, ::valid)
        assertTrue(dl.ready(file))
        file.writeBytes(content.reversedArray())
        assertFalse(dl.ready(file))
    }

    @Test fun onlyGitHubAssetHostsCanReceivePublicRedirects() {
        assertTrue(ReleaseRedirects.allowed("https://release-assets.githubusercontent.com/asset?part=one"))
        assertTrue(ReleaseRedirects.allowed("https://objects.githubusercontent.com/asset"))
        for (bad in listOf("http://objects.githubusercontent.com/asset", "https://github.com/other",
            "https://objects.githubusercontent.com.invalid.example/", "https://user@objects.githubusercontent.com/",
            "https://objects.githubusercontent.com:7777/", "https://objects.githubusercontent.com/#fragment",
            "file:///asset", "javascript:example", "/redirect")) assertFalse(bad, ReleaseRedirects.allowed(bad))
    }

    @Test fun resumesAfterPauseAndProcessRestart() {
        val size = content.size
        lateinit var download: ReleaseDownload
        download = ReleaseDownload(tmp.root, release(), engine {
            assertNull(it.header("Range"))
            reply(it,content)
        })
        assertTrue(runCatching {
            download.fetch({ if (it > 0) download.pause() }, { fail() })
        }.isFailure)
        val n = download.present().toInt()
        assertTrue(n in 1 until size)
        val resumed = ReleaseDownload(tmp.root, release(), engine {
            assertEquals("bytes=$n-",it.header("Range"))
            assertEquals("identity",it.header("Accept-Encoding"))
            reply(it,content.copyOfRange(n,size),206,"bytes $n-" + (size-1) + "/$size")
        })
        valid(resumed.fetch({},::valid))
        val cache = ReleaseDownload(tmp.root, release(), engine { error("unexpected network use") })
        var authorized = false
        valid(cache.fetch({}, { valid(it); authorized = true }))
        assertTrue(authorized)
    }

    @Test fun isolatedTransfersCannotConsumeOrPruneTheRegularDownload() {
        stopEarly(5017)
        val part = File(tmp.root, "update-parts/transfer-" + release().digest + ".apk")
        val other = File(tmp.root, "install/Litz-9.1.1.apk").apply { writeBytes(content) }
        repeat(2) {
            val scope = java.util.UUID.randomUUID()
            val isolated = ReleaseDownload(tmp.root, release(), engine {
                assertNull(it.header("Range"))
                reply(it, content)
            }, cacheScope = scope)
            assertEquals(0L, isolated.present())
            val done = isolated.fetch({}, ::valid)
            assertEquals(File(tmp.root, "install/$scope/Litz-9.1.2.apk"), done)
            assertTrue(isolated.ready(done))
            valid(other)
            assertArrayEquals(content.copyOf(5017), part.readBytes())
        }
        val resumed = ReleaseDownload(tmp.root, release(), engine {
            assertEquals("bytes=5017-", it.header("Range"))
            reply(it, content.copyOfRange(5017, content.size), 206, "bytes 5017-203400/203401")
        })
        assertEquals(5017L, resumed.present())
        val done = resumed.fetch({}, ::valid)
        assertEquals(File(tmp.root, "install/Litz-9.1.2.apk"), done)
        valid(done)
    }

    @Test fun changingPreviewDoesNotLoseAnotherChannelsIncompleteBytes() {
        val song = release(version = "5.2.4-music")
        val clip = ReleaseDownload(tmp.root, song, engine { reply(it, content.copyOf(2083), unknown = true) })
        assertThrows(IOException::class.java) { clip.fetch({}, { fail() }) }
        val other = content.reversedArray()
        val book = release(other, "5.2.4-reader")
        val read = ReleaseDownload(tmp.root, book, engine {
            assertNull(it.header("Range"))
            reply(it, other)
        }).fetch({}, { assertArrayEquals(other, it.readBytes()) })
        assertEquals("Litz-5.2.4-reader.apk", read.name)
        assertEquals(2083L, clip.present())
        val songFile = ReleaseDownload(tmp.root, song, engine {
            assertEquals("bytes=2083-", it.header("Range"))
            reply(it, content.copyOfRange(2083,content.size),206,
                "bytes 2083-" + (content.size - 1) + "/" + content.size)
        }).fetch({}, ::valid)
        assertEquals("Litz-5.2.4-music.apk", songFile.name)
        assertFalse(read.exists())
        valid(songFile)
    }

    @Test fun replacesPartialWhenServerIgnoresRange() {
        stopEarly(5017)
        val resumed = ReleaseDownload(tmp.root, release(), engine {
            assertEquals("bytes=5017-",it.header("Range"))
            reply(it,content)
        })
        valid(resumed.fetch({},::valid))
    }

    @Test fun retriesOnceWhenRangeRejected() {
        stopEarly(118)
        var calls = 0
        val retry = ReleaseDownload(tmp.root, release(), engine {
            calls++
            if (calls == 1) reply(it,byteArrayOf(),416)
            else {
                assertNull(it.header("Range"))
                reply(it,content)
            }
        })
        valid(retry.fetch({},::valid))
        assertEquals(2,calls)
    }

    @Test fun removesMismatchedRangeAndContent() {
        stopEarly(119)
        val malformed = ReleaseDownload(tmp.root,release(),engine {
            reply(it,content.copyOfRange(119,content.size),206,"bytes 118-203400/203401")
        })
        assertTrue(runCatching { malformed.fetch({},::valid) }.exceptionOrNull() is ReleaseMismatch)
        assertEquals(0L,malformed.present())
        for (bad in listOf(content.copyOf().apply{this[2]++},content+byteArrayOf(0))) {
            val altered = ReleaseDownload(tmp.root,release(),engine { reply(it,bad) })
            assertTrue(runCatching { altered.fetch({}, { fail() }) }.exceptionOrNull() is ReleaseMismatch)
            assertEquals(0L,altered.present())
        }
    }

    @Test fun requiresPackageApprovalEvenAfterHashPasses() {
        val download = ReleaseDownload(tmp.root, release(),engine { reply(it,content) })
        assertTrue(runCatching { download.fetch({}, { error("wrong signing certificate") }) }
            .exceptionOrNull() is ReleaseMismatch)
        assertEquals(0L,download.present())
        stopEarly(20000)
        val changed = content.copyOf().apply { this[100]++ }
        val newer = ReleaseDownload(tmp.root,release(changed),engine {
            assertNull(it.header("Range"))
            reply(it,changed)
        })
        assertEquals(0L,newer.present())
        assertArrayEquals(changed,newer.fetch({},{}).readBytes())
    }

    @Test fun signedDownloadCannotRedirectAndKeepsPrefix() {
        stopEarly(1705)
        val routes=mutableListOf<UpdateSource>()
        val mirror = "private.example"
        val client=engine { request ->
            assertEquals("bytes=1705-",request.header("Range"))
            if (request.url.host==mirror) {
                assertEquals("temporary",request.header("X-Pulse-Sig"))
                reply(request,byteArrayOf(),302).newBuilder().header("Location","https://elsewhere.example/").build()
            } else {
                assertEquals("github.com",request.url.host)
                assertNull(request.header("X-Pulse-Sig"))
                reply(request,content.copyOfRange(1705,content.size),206,"bytes 1705-203400/203401")
            }
        }
        val download=ReleaseDownload(tmp.root,release(),client,
            server={Request.Builder().url("https://private.example/asset").header("X-Pulse-Sig","temporary").build()},
            onRoute={route,_,_->routes+=route})
        valid(download.fetch({},::valid))
        assertEquals(listOf(UpdateSource.SERVER,UpdateSource.RELEASE),routes)
    }

    @Test fun firstByteDeadlineSwitchesAndDoesNotLeakProof() {
        var calls=0
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            val request=chain.request()
            calls++
            if (calls==1) {
                val start=System.nanoTime()
                while (!chain.call().isCanceled() && System.nanoTime()-start<2_000_000_000) Thread.sleep(10)
                assertTrue(chain.call().isCanceled())
                throw IOException("no bytes")
            }
            assertNull(request.header("X-Pulse-Sig"))
            if (calls==2) throw IOException("unreachable")
            assertEquals("api.github.com",request.url.host)
            assertEquals("application/octet-stream",request.header("Accept"))
            reply(request,content)
        }.build()
        val dl=ReleaseDownload(tmp.root,release().copy(asset=123),client,server={
            Request.Builder().url("https://private.example/asset").header("X-Pulse-Sig","temporary").build()
        },firstByteMs=250)
        valid(dl.fetch({},::valid))
        assertEquals(3,calls)
    }

    @Test fun userPauseDoesNotFallThroughToAnotherChannel() {
        var calls=0
        val client=engine { calls++;reply(it,content) }
        val dl=ReleaseDownload(tmp.root,release().copy(asset=124),client,server={
            Request.Builder().url("https://private.example/asset").build()
        })
        assertTrue(runCatching { dl.fetch({ if (it>0) dl.pause() },::valid) }.isFailure)
        assertEquals(1,calls)
        assertTrue(dl.present() in 1 until content.size.toLong())
    }

    @Test fun stalledFullResponseDoesNotDiscardPreviousProgress() {
        stopEarly(13197)
        val calls=mutableListOf<String>()
        val dl=ReleaseDownload(tmp.root,release().copy(asset=10),engine {
            assertEquals("bytes=13197-",it.header("Range"))
            calls += it.url.host
            if(calls.size==1) reply(it,byteArrayOf(),unknown=true)
            else reply(it,content.copyOfRange(13197,content.size),206,"bytes 13197-203400/203401")
        })
        valid(dl.fetch({},::valid))
        assertEquals(listOf("github.com","api.github.com"),calls)
    }

    @Test fun signingFailureAndBadDigestFallBackToCleanSource() {
        var publicAttempts=0
        val dl=ReleaseDownload(tmp.root,release().copy(asset=10),engine {
            assertNull(it.header("Range"))
            assertNull(it.header("X-Pulse-Sig"))
            publicAttempts++
            if(publicAttempts==1) reply(it,content.copyOf().also { data -> data[3]=0 })
            else reply(it,content)
        },server={ throw java.security.KeyStoreException() })
        valid(dl.fetch({},::valid))
        assertEquals(2,publicAttempts)
    }
}
