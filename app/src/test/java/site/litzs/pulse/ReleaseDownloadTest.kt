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
    private fun release(data: ByteArray = content): Release {
        val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        return Release("9.1.2", "https://example.invalid/Litz-9.1.2.apk", hash, data.size.toLong())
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
}
