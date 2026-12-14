package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*

class PhoneStudioTest {
    @Test fun groupedProcessesStayReadOnlyAndSortWithoutFurtherRequests() {
        val data=JSONObject().put("at",1700000000).put("total",2).put("ms",305).put("skipped",1)
        val music=JSONObject().put("name","Music").put("count",3).put("ram",21000000).put("cpu",5.1)
        val studio=JSONObject().put("name","Studio").put("count",1).put("ram",11000000).put("cpu",19.8)
        data.put("rows",org.json.JSONArray().put(music).put(studio))
        val view=HostCosts.parse(data)
        assertEquals("Music",view.ordered(false).first().name)
        assertEquals("Studio",view.ordered(true).first().name)
        assertEquals(PhoneIdentity.HUB,ProcessCosts.route("windows"))
        assertEquals(PhoneIdentity.EDGE,ProcessCosts.route("seoul"))
        assertTrue(runCatching { ProcessCosts.route("pc") }.isFailure)
        assertTrue(runCatching { ProcessCosts.route("n/other") }.isFailure)
        studio.put("name","bad/path")
        assertTrue(runCatching { HostCosts.parse(data) }.isFailure)
    }

    @Test fun signedPerRequestAndScopedToOriginalSite(): Unit = runBlocking {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        check(Build.HARDWARE in setOf("goldfish","ranchu"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=c.getSharedPreferences("litz_local_routes_v1",0)
        val saved=prefs.getString("blog",null)
        val origin="https://test.invalid"
        val nonces=mutableSetOf<String>()
        val methods=mutableListOf<String>()
        val engine=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            assertEquals(origin+"/api/studio/device-documents",req.url.toString())
            assertEquals(origin,req.header("Origin"))
            assertEquals("POST",req.method)
            assertNull(req.header("Cookie"))
            assertNull(req.header("Authorization"))
            fun field(name:String)=checkNotNull(req.header("X-Pulse-"+name))
            val buffer=okio.Buffer()
            req.body!!.writeTo(buffer)
            val content=JSONObject(buffer.readUtf8()).getString("document")
            fun digest(text:String) = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
            val document=JSONObject(content)
            val proof="litz-studio-v1\n"+origin+"\n"+digest(content)
            val nonce=field("Nonce")
            assertTrue(nonces.add(nonce))
            val message=listOf("pulse-1","hub","POST","/device/blog",field("Time"),nonce,digest(proof)).joinToString("\n")
            val pub=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(field("Key"))))
            val valid=Signature.getInstance("SHA256withECDSA").run {
                initVerify(pub)
                update(message.toByteArray())
                verify(Base64.getDecoder().decode(field("Sig")))
            }
            assertTrue(valid)
            assertEquals("/documents",document.getString("path"))
            methods+=document.getString("method")
            val body=if (methods.size==2) {
                val save=document.getJSONObject("payload")
                assertEquals("save",save.getString("action"))
                save.put("id","x").put("version",1)
            } else JSONObject().put("items",org.json.JSONArray())
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(if(methods.size>2)401 else 200).message("fixture").body(body.toString().toResponseBody()).build()
        }.build()
        try {
            prefs.edit().putString("blog","https://elsewhere.example").commit()
            assertNull(BlogStudio.phoneSite())
            assertTrue(runCatching { BlogStudio.connectPhone(c,engine) }.isFailure)
            assertTrue(methods.isEmpty())
            prefs.edit().putString("blog",origin).commit()
            assertTrue(BlogStudio.connectPhone(c,engine).isEmpty())
            val client=checkNotNull(BlogStudio.active)
            assertTrue(client.usingPhone)
            val post=client.submit(Article(site=origin,title="测试草稿",slug="paper",text="第一行\n第二行"),false)
            assertEquals(1,post.version)
            assertTrue(runCatching { client.articles() }.exceptionOrNull() is StudioError)
            assertNull(BlogStudio.active)
            assertFalse(client.usingPhone)
            assertEquals(listOf("GET","POST","GET"),methods)
        } finally {
            BlogStudio.forget()
            prefs.edit().putString("blog",saved).commit()
        }
    }
}
