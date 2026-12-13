package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*

class StartupAndCardsTest {
    @Test fun localIdentitySurvivesFailedInputAndRecreation() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val repo=SettingsRepository(context)
        // Fresh, isolated test install only. Never replace an actual user's local state.
        if(InstrumentationRegistry.getArguments().getString("emptyEmulator")!="1")return@runBlocking
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.HARDWARE in listOf("ranchu","goldfish"))
        assertFalse(repo.registered())
        repo.useLocally()
        repo.desktop(true,false,false,"333222111")
        assertNull(repo.current().pairing)
        assertEquals("333222111",repo.current().desktopRoute?.id)
        assertTrue(repo.current().desktopRoute?.server.isNullOrBlank())
        repo.desktop(false,false,true)
        assertNull(repo.current().desktopRoute)
        repo.desktop(false,true,true,"")
        if (!ServiceProfile.routes.ready) ServiceProfile.install(ServiceRoutes.from("https://test.invalid"))
        val phone=PhoneIdentity.fingerprint()
        repo.authorizePhone(phone)
        assertTrue(SettingsRepository(context).registered())
        assertFalse(PhoneIdentity.activate(repo,"bad"))
        assertTrue(repo.registered())
        val now=System.currentTimeMillis()/1000
        repo.saveProviderReading(Subscription(AiProvider.CODEX.id,"Codex","",windows=listOf(QuotaWindow("7d",68.0,now+380000)),measuredAt=now,source="模拟测试"))
        assertEquals(1,repo.current().visibleSubscriptions.size)
    }
}
