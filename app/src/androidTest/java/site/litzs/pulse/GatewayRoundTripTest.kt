package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import site.litzs.pulse.data.*

/** Run only with selfhost/qa/roundtrip.py. Never send production URLs to the fixture. */
class GatewayRoundTripTest {
    @Test fun signedReadsAndRangeOnDisposableGateway() {
        val args=InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("roundtrip")=="1")
        check(Build.HARDWARE in setOf("goldfish","ranchu"))
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(android.provider.Settings.Global.getInt(c.contentResolver,"airplane_mode_on")==1)
        val hub="https://test.invalid/pulse"
        val edge="https://test.invalid/pulse-edge"
        check(ServiceProfile.routes==ServiceRoutes(hub,edge))
        val client=OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
        fun request(base:String,path:String,body:String?=null):Request {
            val signed=PhoneIdentity.request(base,path,body?.toByteArray())
            return signed.newBuilder().header("Connection","close").url("http://127.0.0.1:19838"+signed.url.encodedPath).build()
        }
        fun send(r:Request,code:Int):ByteArray = client.newCall(r).execute().use {
            assertEquals(code,it.code)
            it.body.bytes()
        }
        fun read(base:String,path:String)=JSONObject(send(request(base,path),200).decodeToString())
        assertEquals(0,send(request(hub,"/device/profile"),401).size)
        send(request(hub,"/device/activate","test-fixture-only"),204)
        val once=request(edge,"/device/check")
        send(once,204)
        send(once,401)
        val recovered=RecoveredProfile.read(hub) { routes,second ->
            read(if(second) routes.edge else routes.hub,"/device/profile")
        }
        assertEquals(edge,recovered.routes.edge)
        assertEquals("云港",recovered.labels["seoul"])
        assertFalse(recovered.defaults.containsKey("private"))
        val sample=NodeSample.parse(read(edge,"/node"))
        assertEquals(15.0,sample.cpu,0.01)
        val quota=providerReading(AiProvider.CODEX,read(edge,"/codex"),System.currentTimeMillis()/1000)
        assertEquals(63.0,quota.windows.single().remaining,0.01)
        val release=checkNotNull(Releases.parse(read(edge,"/updates/latest"),"4.0"))
        assertEquals(args.getString("targetDigest"),release.digest)
        val path="/updates/apk/"+release.digest
        val initial=request(edge,path)
        val offset=3565713L
        val digest=MessageDigest.getInstance("SHA-256")
        client.newCall(initial).execute().use { res ->
            assertEquals(200,res.code)
            assertEquals(release.bytes,res.body.contentLength())
            val input=res.body.byteStream()
            val buffer=ByteArray(65536)
            var left=offset
            while(left>0L) {
                val n=input.read(buffer,0,minOf(left,buffer.size.toLong()).toInt())
                check(n>0)
                digest.update(buffer,0,n)
                left-=n
            }
        }
        val resume=request(edge,path).newBuilder().header("Range","bytes=$offset-").build()
        client.newCall(resume).execute().use { res ->
            assertEquals(206,res.code)
            assertEquals("bytes "+offset+"-"+(release.bytes-1)+"/"+release.bytes,res.header("Content-Range"))
            assertEquals(release.bytes-offset,res.body.contentLength())
            val input=res.body.byteStream()
            val buffer=ByteArray(65536)
            while(true) {
                val n=input.read(buffer)
                if (n<0) break
                digest.update(buffer,0,n)
            }
        }
        assertEquals(release.digest,digest.digest().joinToString("") { "%02x".format(it) })
    }
}
