package site.litzs.pulse

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.runBlocking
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
