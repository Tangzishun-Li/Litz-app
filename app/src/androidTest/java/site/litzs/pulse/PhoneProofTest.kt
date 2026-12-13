package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.PhoneIdentity

class PhoneProofTest {
    @Test fun signaturesAreBoundToInstallationAndRequest(){
        val base=PhoneIdentity.HUB
        val a=PhoneIdentity.request(base,"/nodes")
        val b=PhoneIdentity.request(base,"/nodes")
        assertEquals(a.header("X-Pulse-Key"),b.header("X-Pulse-Key"))
        assertNotEquals(a.header("X-Pulse-Nonce"),b.header("X-Pulse-Nonce"))
        assertNull(a.header("Authorization"))
        assertTrue(runCatching{PhoneIdentity.request("https://example.com","/nodes")}.isFailure)
        if(InstrumentationRegistry.getArguments().getString("localVerifier")!="1")return
        // Only the test APK can redirect a proof to this isolated loopback fixture.
        val client=OkHttpClient.Builder().followRedirects(false).build()
        for((i,origin) in listOf(base,PhoneIdentity.EDGE).withIndex()){
            fun req(path:String,body:String?=null)=PhoneIdentity.request(origin,path,body?.toByteArray()).newBuilder().url("http://127.0.0.1:${19831+i}"+path).build()
            fun send(r:okhttp3.Request)=client.newCall(r).execute().use{it.code}
            assertEquals(401,send(req("/device/check")))
            assertEquals(401,send(req("/device/activate","invalid")))
            assertEquals(204,send(req("/device/activate","test-fixture-only")))
            val read=req("/device/check")
            assertEquals(204,send(read))
            assertEquals(401,send(read))
            assertEquals(204,send(req("/quota/fixture","temporary")))
            assertEquals(401,send(req("/device/activate","test-fixture-only")))
        }
    }
}
