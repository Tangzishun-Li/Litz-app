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
import site.litzs.pulse.reader.*
import io.legado.app.data.entities.RuleSub
import android.net.Uri
import java.io.File
import kotlinx.coroutines.*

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
        assertEquals(0,send(request(edge,"/gateway/status"),401).size)
        send(request(hub,"/device/activate","test-fixture-only"),204)
        val once=request(edge,"/device/check")
        send(once,204)
        send(once,401)
        val signedStatus = Seoul.gatewayCall(ServiceProfile.routes).request()
        assertNull(signedStatus.header("Authorization"))
        val statusCall = signedStatus.newBuilder().header("Connection", "close")
            .url("http://127.0.0.1:19838" + signedStatus.url.encodedPath).build()
        val status = GatewayParser.parse(send(statusCall, 200).decodeToString())
        assertEquals("线路甲", status.current?.name)
        assertEquals(170.5, requireNotNull(status.snapshot?.containers?.single()?.cpu), 0.01)
        send(statusCall, 401)
        send(request(hub, "/gateway/status"), 404)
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
        val version = checkNotNull(args.getString("targetVersion"))
        val choices = Releases.parsePreviews(org.json.JSONArray(
            send(request(edge, "/updates/previews"), 200).decodeToString()))
        val release = if (checkNotNull(LitzVersion.read(version)).channel != null) {
            send(request(edge, "/updates/latest"), 404)
            choices.single()
        } else {
            assertTrue(choices.isEmpty())
            checkNotNull(Releases.parse(read(edge,"/updates/latest"),"4.0"))
        }
        assertEquals(version, release.name)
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
        runBlocking(Dispatchers.IO) {
            var lost = false
            val ledger = DeliveryLedger()
            var bookRoute = "north"
            var rename = false
            val fixture = client.newBuilder().addInterceptor { chain ->
                val r = chain.request()
                check(r.url.host=="test.invalid" && r.url.encodedPath.startsWith("/pulse-edge/library/"))
                val mapped = r.newBuilder().header("Connection","close")
                    .url("http://127.0.0.1:19838"+r.url.encodedPath).build()
                val res = client.newCall(mapped).execute()
                if (!lost && r.url.encodedPath.contains("/put/")) {
                    res.close()
                    lost = true
                    throw java.io.IOException("lost acknowledgement")
                }
                // This interceptor is the fixture transport. Preserve the logical signed request.
                check(res.request.url == mapped.url && res.priorResponse == null)
                val reply = res.newBuilder().request(r)
                if (r.url.encodedPath.contains("/library/get/")) {
                    if (rename) {
                        rename = false
                        ServiceProfile.updateLabels(mapOf("seoul" to "合成主机改名"))
                    }
                    reply.header("X-Litz-Book-Route", bookRoute)
                }
                reply.build()
            }.build()
            val net = LibraryNet(edge, fixture, evidence = ledger)
            val sync = LibrarySync(c,net)
            val password = "fixture 秘密 phrase only"
            assertTrue(sync.poll().editions.isEmpty())
            val spare = File(c.cacheDir,"opaque.bin")
            spare.writeBytes(kotlin.random.Random(41).nextBytes(524288+1802))
            val upload = net.upload(spare,"分块")
            assertTrue(lost)
            assertEquals(BlobId.identify(spare),upload)
            val binding = ServiceProfile.bindingRevision.value
            val labelRevision = ServiceProfile.revision.value
            val previous = ServiceProfile.previous("label_seoul")
            fun observeRevision(revision: Int): GatewayResult {
                val data = DeliveryParser.parse("""{"version":2,"services":[{"service":"books",
                    "revision":$revision,"expiresAt":4600,"observedAt":1000,"startedAtMs":901000,
                    "selected":"","lastDelivered":"","lastDeliveredAt":0,"switchFrom":"","switchTo":"",
                    "switchReason":"","switchedAt":0,"routes":[]}]}""")
                return ledger.finishQuery(requireNotNull(ledger.startQuery(binding)), data, true)
            }
            val file = File(c.cacheDir,"original.txt")
            file.writeText("第一章 开篇\n测试藏书\n第二章 后记\n阅读进度落在这里。\n")
            ReaderStore.importBook(c,Uri.fromFile(file),"测试藏书.txt")
            val v = checkNotNull(ReaderStore.current(c))
            ReaderStore.prefs(c).edit().putBoolean(v.id+"favorite",true)
                .putString(v.id+"shelf","随身").putInt(v.id+"percent",31).putInt(v.id+"plate",18)
                .putLong(v.id+"at",1700000000L).apply()
            ShelfFolders.save(c,setOf("随身","空架"))
            val note = Jot(Pointer(0,"",2,"第一章"),note="批注",bookmark=true)
            Notebook.save(c,v,listOf(note))
            val site = ReadingSource.opds("临时测试","https://reader.example/catalog")
            Sources.change(c,listOf(site))
            val rule = RuleSub(name="订阅网站",url="https://reader.example/rules.json")
            val dao = RuleStore(c)
            dao.insert(rule)
            val options = LibraryOptions()
            val first = sync.upload(password,options)
            assertEquals(1,first.count)
            assertEquals(1,first.state.editions.first().files)
            assertEquals(first.state.head,sync.upload(password,options).state.head)
            ReaderStore.prefs(c).edit().putInt(v.id+"percent",64).putInt(v.id+"offset",4)
                .putLong(v.id+"at",1700000100L).apply()
            val second = sync.upload(password,options)
            assertEquals(0,second.count)
            assertEquals(2,second.state.editions.size)
            assertNotEquals(first.state.head,second.state.head)
            val conflict = runCatching {
                net.publish(BlobId(upload.id,upload.size),first.state.head,emptyList())
            }.exceptionOrNull()
            assertEquals(409,(conflict as LibraryHttp).status)
            assertEquals(second.state.head,sync.poll().head)
            sync.auto(true,password,options)
            assertTrue(sync.automatic)
            assertEquals(password,sync.savedPassword())
            sync.auto(false)
            assertFalse(sync.automatic)
            ReaderStore.remove(c,v)
            dao.delete(rule)
            Sources.change(c,emptyList(),setOf(site.id))
            ShelfFolders.save(c,emptySet())
            val newest = second.state.editions.first()
            assertTrue(runCatching { sync.merge("wrong passphrase",newest) }.isFailure)
            assertFalse(ReaderStore.meta(c,v.id).isFile)
            assertNull(dao.findByUrl(rule.url))
            try {
                assertTrue(observeRevision(13) is GatewayDelivery)
                rename = true
                assertEquals(1,sync.merge(password,newest).count)
                assertFalse(rename)
                assertEquals("north", ledger.actual(Transfer.BOOK))
                assertTrue(ServiceProfile.revision.value > labelRevision)
                assertEquals(binding, ServiceProfile.bindingRevision.value)
                assertEquals(DeliveryIssue.OLDER, observeRevision(12))
            } finally {
                ServiceProfile.updateLabels(mapOf("seoul" to previous))
            }
            val restored = ReaderStore.load(c,v.id)
            assertTrue(restored.favorite)
            assertEquals(64,restored.percent)
            assertEquals(18,restored.plate)
            assertTrue(File(ReaderStore.folder(c,v.id),"widget-cover").length()>0)
            assertEquals(4,restored.offset)
            assertEquals("随身",restored.shelf)
            assertTrue("空架" in ShelfFolders.names(c))
            assertEquals("批注",Notebook.all(c,restored).single().note)
            assertNotNull(dao.findByUrl(rule.url))
            assertTrue(Sources.list(c).any { it.id==site.id })
            assertEquals(file.readText(),ReaderStore.file(c,v.id).readText())
            sync.merge(password,first.state.editions.first())
            assertEquals(64,ReaderStore.load(c,v.id).percent)
            assertEquals(1,Notebook.all(c,restored).size)
            check(sync.poll().head==newest.head)
            assertEquals(1,dao.all.count { it.url==rule.url })

            val track=Track("a".repeat(24),"fixture-handoff","歌手","专辑","netease",224,"song","","",0,"")
            val queue=Deck(listOf(track,track),1,83000L)
            assertTrue(runCatching {sync.publishQueue("incorrect password",queue,newest.head)}.isFailure)
            val third=sync.publishQueue(password,queue,newest.head)
            assertEquals(1,third.editions.first().files)
            assertEquals(3,third.editions.size)
            val stale=runCatching {sync.publishQueue(password,queue,newest.head)}.exceptionOrNull()
            assertEquals(409,(stale as LibraryHttp).status)
            assertEquals(third.head,sync.publishQueue(password,queue,third.head).head)
            assertEquals(0,sync.merge(password,third.editions.first()).count)
            assertEquals("north", ledger.actual(Transfer.BOOK))
            bookRoute = "east"
            assertEquals(1,ReaderStore.books(c).count {it.id==v.id})
            assertEquals(64,ReaderStore.load(c,v.id).percent)
            ReaderStore.prefs(c).edit().putInt(v.id+"percent",81).putLong(v.id+"at",1800000100L).apply()
            val fourth=sync.upload(password,options)
            assertEquals(4,fourth.state.editions.size)
            assertEquals("north", ledger.actual(Transfer.BOOK))
            val value=sync.readQueue(password,fourth.state.editions.first())
            assertEquals("north", ledger.actual(Transfer.BOOK))
            assertEquals(83000L,MusicHandoff.preview(value,emptyList(),true).resume().position)
            assertEquals(2,value.getJSONArray("songs").length())
            val fifth=sync.publishQueue(password,null,fourth.state.head)
            assertEquals("north", ledger.actual(Transfer.BOOK))
            assertTrue(runCatching {sync.readQueue(password,fifth.editions.first())}.isFailure)
            assertEquals(fifth.head,sync.musicStatus().head)
            assertEquals(1,fifth.editions.first().files)
            ReaderStore.remove(c,ReaderStore.load(c,v.id))
            assertFalse(ReaderStore.meta(c,v.id).exists())
            assertEquals(1,sync.merge(password,fifth.editions.first()).count)
            assertEquals("east", ledger.actual(Transfer.BOOK))
            assertEquals(file.readText(),ReaderStore.file(c,v.id).readText())
            assertEquals(81,ReaderStore.load(c,v.id).percent)
            assertNotNull(dao.findByUrl(rule.url))
            val unchanged=ReaderStore.load(c,v.id).at
            ReaderStore.updated(c)
            assertEquals(unchanged,ReaderStore.load(c,v.id).at)
            val sixth=sync.publishQueue(password,queue,fifth.head)
            val prefs=ReaderStore.prefs(c)
            prefs.edit().putInt(v.id+"percent",42).putInt(v.id+"offset",7).apply()
            val diff=sync.compareBook(password,v.id,sixth.head)
            assertTrue("Reimport of the same TXT must align",diff.compatible)
            assertFalse("Progress values are different",diff.same)
            assertEquals(81,diff.remote?.percent)
            assertEquals(42,diff.local.percent)
            val snapshot=sync.choosePosition(password,diff,true).state
            assertTrue(snapshot.head!=sixth.head)
            assertEquals(1,snapshot.editions.first().files)
            assertEquals(83000L,MusicHandoff.preview(sync.readQueue(password,snapshot.editions.first()),emptyList(),true).resume().position)
            assertTrue(runCatching{sync.choosePosition(password,diff,false)}.exceptionOrNull() is LibraryHttp)
            prefs.edit().putInt(v.id+"percent",74).apply()
            val pull=sync.compareBook(password,v.id,snapshot.head)
            prefs.edit().putInt(v.id+"offset",14).apply()
            assertTrue(runCatching{sync.choosePosition(password,pull,false)}.isFailure)
            assertEquals(74,ReaderStore.load(c,v.id).percent)
            val activeReader=ReadingSession(c,ReaderStore.load(c,v.id),this)
            assertEquals(74,activeReader.position.percent)
            val fresh=sync.compareBook(password,v.id,snapshot.head)
            assertEquals(snapshot.head,sync.choosePosition(password,fresh,false).state.head)
            activeReader.acceptProgress(checkNotNull(fresh.remote))
            assertEquals(42,activeReader.position.percent)
            assertEquals(7,activeReader.position.offset)
            activeReader.persist(true)
            assertEquals(42,ReaderStore.load(c,v.id).percent)
            assertEquals(7,ReaderStore.load(c,v.id).offset)
            assertEquals("批注",Notebook.all(c,ReaderStore.load(c,v.id)).single().note)
            assertEquals("随身",ReaderStore.load(c,v.id).shelf)
            val reimported=ReaderStore.load(c,v.id)
            val oldRow=LibraryBooks.record(c,reimported).put("section",v.pages[reimported.page].src)
            assertNotEquals(v.pages[reimported.page].src,reimported.pages[reimported.page].src)
            assertTrue(ProgressReview.inspect(c,reimported,snapshot.head,oldRow).compatible)
            oldRow.put("division",Division(limit=8000).json())
            assertFalse(ProgressReview.inspect(c,reimported,snapshot.head,oldRow).compatible)
            val different=LibraryBooks.record(c,reimported).put("section","different-file")
            assertFalse(ProgressReview.inspect(c,ReaderStore.load(c,v.id),snapshot.head,different).compatible)
            prefs.edit().putBoolean(v.id+"noSync",true).apply()
            assertTrue(runCatching{sync.compareBook(password,v.id,snapshot.head)}.isFailure)
            prefs.edit().remove(v.id+"noSync").apply()
            val standalone=File(c.cacheDir,"single-book.txt")
            standalone.writeText("第一章 船灯\n岸边有一盏灯。\n第二章 冬夜\n寒风里的灯。")
            ReaderStore.importBook(c,Uri.fromFile(standalone),"单本上传.txt")
            val added=checkNotNull(ReaderStore.current(c))
            val single=sync.compareBook(password,added.id,snapshot.head)
            assertNull(single.remote)
            val twoBooks=sync.choosePosition(password,single,true).state
            assertEquals(2,twoBooks.editions.first().files)
            assertTrue(sync.compareBook(password,v.id,twoBooks.head).same)
            assertTrue(sync.compareBook(password,added.id,twoBooks.head).same)
            assertEquals(83000L,MusicHandoff.preview(sync.readQueue(password,twoBooks.editions.first()),emptyList(),true).resume().position)
            // An unresolved division must not be silently replaced by the next scheduled upload.
            val split=TextIndex.apply(c,added,Division(limit=8000))
            prefs.edit().putInt(split.id+"percent",37).putLong(split.id+"at",1).apply()
            val activeHead=twoBooks.editions.first()
            sync.merge(password,activeHead)
            assertEquals(setOf(split.id),sync.pendingReview)
            assertEquals(37,ReaderStore.load(c,split.id).percent)
            val both=options.copy(all=true)
            assertTrue(runCatching{sync.upload(password,both)}.exceptionOrNull() is LibraryIssue)
            sync.auto(true,password,both)
            try {
                assertTrue(runCatching{sync.automaticUpload()}.exceptionOrNull() is LibraryIssue)
            } finally {sync.auto(false)}
            assertEquals(twoBooks.head,sync.poll().head)
            TextIndex.apply(c,ReaderStore.load(c,split.id),Division())
            sync.merge(password,activeHead)
            assertTrue(sync.pendingReview.isEmpty())
            ReaderStore.remove(c,added)
        }
        send(Request.Builder().url("http://127.0.0.1:19838/fixture/finished").build(),204)
    }
}
