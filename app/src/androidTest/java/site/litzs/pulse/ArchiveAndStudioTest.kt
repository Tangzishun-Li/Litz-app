package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.*
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.sample
import site.litzs.pulse.widget.*

class ArchiveAndStudioTest {
    private val ctx=InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun safe(){
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && Build.HARDWARE in setOf("goldfish","ranchu"))
        check(TrafficVault(ctx).load().all{it.address.startsWith("https://example.invalid/")})
    }
    @Test fun totalsAreOptInAndIdempotent():Unit=runBlocking {
        val p=ActivityTime.music(ctx)
        val key="ms-2025-09-10"
        val before=p.all[key] as? Long
        val password="test archive only".toCharArray()
        try{
            p.edit().putLong(key,56_000L).commit()
            fun bytes()=ByteArrayOutputStream()
            val ordinary=bytes()
            LocalArchive.write(ctx,ordinary,password,ArchiveOptions(books=false))
            LocalArchive.inspect(ctx,ordinary.toByteArray().inputStream(),password).use {
                assertFalse(it.index.has("timeTotals"))
            }
            val withTime=bytes()
            val options=ArchiveOptions(books=false,totals=true)
            LocalArchive.write(ctx,withTime,password,options)
            p.edit().putLong(key,18_000L).commit()
            LocalArchive.inspect(ctx,withTime.toByteArray().inputStream(),password).use {
                val data=it.index.getJSONObject("timeTotals")
                assertEquals(56_000L,data.getJSONObject("listening").getLong("2025-09-10"))
                assertTrue(data.keys().asSequence().all { key -> key in setOf("reading","listening") })
                LocalArchive.apply(ctx,it,options)
                ActivityTime.merge(ctx,data)
                assertEquals(56_000L,p.getLong(key,0L))
                p.edit().putLong(key,59_000L).commit()
                ActivityTime.merge(ctx,data)
                assertEquals(59_000L,p.getLong(key,0L))
                assertTrue(runCatching { ActivityTime.merge(ctx,JSONObject().put("listening",
                    JSONObject().put("2025-09-10",100_000_000L))) }.isFailure)
            }
        } finally {
            if (before==null) p.edit().remove(key).commit() else p.edit().putLong(key,before).commit()
            password.fill(' ')
        }
    }
    @Test fun hourlyTimeRequiresSeparateConsentAndMergesOnlyOnce(): Unit = runBlocking {
        val date = java.time.LocalDate.of(2025,7,14)
        val end = date.atTime(12,0,5).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val day = "ms-" + date
        val hours = "activity-hour-" + date
        val p = ActivityTime.music(ctx)
        val saved = p.getString(hours, null)
        val total = p.all[day] as? Long
        val password = "time only fixture".toCharArray()
        try {
            p.edit().remove(hours).putLong(day, 5000L).commit()
            ActivityTime.heard(ctx, 12000L, end)
            val opt = ArchiveOptions(books=false, totals=true)
            val output = ByteArrayOutputStream()
            LocalArchive.write(ctx, output, password, opt)
            LocalArchive.inspect(ctx,output.toByteArray().inputStream(),password).use {
                assertFalse(it.index.has("timeHours"))
            }
            val chosen = opt.copy(hours=true)
            output.reset()
            LocalArchive.write(ctx, output, password, chosen)
            p.edit().remove(hours).commit()
            LocalArchive.inspect(ctx,output.toByteArray().inputStream(),password).use {
                assertTrue(it.index.has("timeHours"))
                LocalArchive.apply(ctx,it,opt)
                assertFalse(p.contains(hours))
                LocalArchive.apply(ctx,it,chosen)
                LocalArchive.apply(ctx,it,chosen)
            }
            val result = ActivityTime.report(ctx, DateWindow(date,date),setOf(Part.MUSIC))
            assertEquals(17000L, result.total.music)
            assertEquals(7000L, result.hourly[11].value.music)
            assertEquals(5000L, result.hourly[12].value.music)
            assertEquals(5000L, result.unplaced.music)
            val invalid = JSONObject().put("listening",JSONObject().put(date.toString(),"1,2,3"))
            assertThrows(IllegalArgumentException::class.java) { ActivityTime.validateHours(invalid,ActivityTime.export(ctx)) }
        } finally {
            val editor = p.edit()
            if (total == null) editor.remove(day) else editor.putLong(day,total)
            if (saved == null) editor.remove(hours) else editor.putString(hours,saved)
            editor.commit()
            password.fill(' ')
        }
    }


    @Test fun previewOnlySlotsSurviveSettingsSnapshotsWithoutReplacingTheirNeighbours(): Unit = runBlocking {
        val tabs = site.litzs.pulse.ui.ModuleLayout
        val pref = ctx.getSharedPreferences("sections_v3", 0)
        val original = pref.getString("dock", null)
        val layout = "RSS,INTERESTS,BOOKS"
        try {
            tabs.restore(ctx, layout)
            val shown = tabs.saved(ctx).map { it.name }
            assertEquals("RSS", shown.first())
            assertEquals("BOOKS", shown.last())
            assertEquals(3, shown.toSet().size)
            assertEquals(shown[1] != "INTERESTS", tabs.temporarilyReplaced(ctx))
            val state = LibrarySettings.snapshot(ctx, true)
            tabs.store(ctx, tabs.defaults)
            LibrarySettings.apply(ctx, state, true)
            assertEquals(layout, pref.getString("dock", null))
            for (bad in listOf("RSS,UNKNOWN,BOOKS", "RSS,RSS,BOOKS", "RSS,BOOKS,MUSIC,AI")) {
                tabs.restore(ctx, bad)
                assertEquals(tabs.defaults, tabs.saved(ctx))
            }
        } finally {
            pref.edit().putString("dock", original).commit()
        }
    }

    @Test fun settingDefaultsCanBeRecovered():Unit=runBlocking {
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val pref=ctx.getSharedPreferences("appearance",0)
        val dock=ctx.getSharedPreferences("sections_v3",0)
        val saved=LibrarySettings.snapshot(ctx,true)
        val refresh=site.litzs.pulse.widget.RefreshPlan.RSS
        try {
            pref.edit().remove("wenkai").commit()
            dock.edit().remove("dock").commit()
            refresh.setRss(ctx,47,true,false)
            val origin=LibrarySettings.snapshot(ctx,true)
            assertFalse(LibrarySettings.snapshot(ctx).getJSONObject("refresh").has("rss_grab"))
            pref.edit().putBoolean("wenkai",false).commit()
            dock.edit().putString("dock","BOOKS,RSS,MUSIC").commit()
            refresh.setRss(ctx,0,false,false)
            LibrarySettings.apply(ctx,origin,true)
            assertTrue(pref.getBoolean("wenkai",false))
            assertEquals("BOOKS,LIBRARY,MUSIC",dock.getString("dock",null))
            assertEquals(47,refresh.minutes(ctx))
            assertTrue(refresh.rssOption(ctx,"background"))
        } finally { LibrarySettings.apply(ctx,saved,true) }
    }

    @Test fun portableRestoreRespectsLocalDeviceAndPermissions():Unit=runBlocking {
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        val original=LibrarySettings.snapshot(ctx,true)
        val repo=SettingsRepository(ctx)
        val plan=RefreshPlan.RSS
        val password="fixture portable backup".toCharArray()
        try {
            repo.setNode("demo-host",NodeOptions(label="旧设备",memoryLimit=68))
            repo.setNode("missing-host",NodeOptions(label="补充",memoryLimit=80))
            plan.setRss(ctx,47,true,true)
            val out=ByteArrayOutputStream()
            LocalArchive.write(ctx,out,password,ArchiveOptions(books=false,links=false))
            repo.setNode("demo-host",NodeOptions(label="保留本机",memoryLimit=89))
            repo.setNode("missing-host",null)
            repo.setNode("this-host",NodeOptions(label="新设备"))
            plan.setRss(ctx,0,false,false)
            LocalArchive.inspect(ctx,out.toByteArray().inputStream(),password).use { archive ->
                val imported=archive.index.getJSONObject("settings").getJSONObject("refresh")
                assertFalse(imported.has("rss_grab"))
                // Even a specially crafted archive cannot grant background write permission.
                imported.put("rss_grab",true).put("rss_background",true)
                LocalArchive.apply(ctx,archive,ArchiveOptions(books=false,links=false))
            }
            val nodes=repo.current().nodeOptions
            assertEquals("保留本机",nodes["demo-host"]?.label)
            assertEquals(89,nodes["demo-host"]?.memoryLimit)
            assertEquals("补充",nodes["missing-host"]?.label)
            assertEquals("新设备",nodes["this-host"]?.label)
            assertEquals(47,plan.minutes(ctx))
            assertFalse(plan.rssOption(ctx,"grab"))
            assertFalse(plan.rssOption(ctx,"background"))
        } finally {
            password.fill('\u0000')
            LibrarySettings.apply(ctx,original,true)
        }
    }

    @Test fun backupAndTamper():Unit=runBlocking{
        sample(ctx)
        val p="test password 加密".toCharArray()
        val probe=File(ctx.cacheDir,"fixture.zip")
        val draft=Article(title="Local test",text=UUID.randomUUID().toString()+"\n# offline")
        Drafts.save(ctx,draft)
        val repo=SettingsRepository(ctx)
        val marker=PhoneIdentity.fingerprint()
        val current=repo.current().pairing
        val vault=TrafficVault(ctx)
        val previous=vault.load()
        val account=StoredTraffic(TrafficLine(UUID.randomUUID().toString(),"test",TrafficRoute.AUTO,3,
            manualExpiry=1920000000,client=TrafficClient.GENERIC),"https://example.invalid/keep-private")
        try{
            vault.save(listOf(account))
            probe.outputStream().use{LocalArchive.write(ctx,it,p,ArchiveOptions(books=true,links=true))}
            val bytes=probe.readBytes()
            assertFalse(bytes.decodeToString().contains("keep-private"))
            assertFalse(bytes.decodeToString().contains(draft.text))
            assertFalse(bytes.decodeToString().contains(marker))
            Drafts.discard(ctx,draft)
            vault.save(emptyList())
            assertTrue(runCatching{LocalArchive.inspect(ctx,bytes.inputStream(),"wrong password".toCharArray())}.isFailure)
            val tamper=bytes.clone().apply{set(size/2,(this[size/2].toInt() xor 1).toByte())}
            assertTrue(runCatching{LocalArchive.inspect(ctx,tamper.inputStream(),p)}.isFailure)
            assertTrue(runCatching{LocalArchive.inspect(ctx,bytes.copyOf(bytes.size/2).inputStream(),p)}.isFailure)
            assertTrue(Drafts.list(ctx).none{it.local==draft.local})
            assertTrue(vault.load().isEmpty())
            val was=ctx.getSharedPreferences("appearance",0).getBoolean("wenkai",true)
            ctx.getSharedPreferences("appearance",0).edit().putBoolean("wenkai",was).commit()
            val point=UpdatePoints.save(ctx)
            ctx.getSharedPreferences("appearance",0).edit().putBoolean("wenkai",!was).commit()
            UpdatePoints.recover(ctx,point)
            assertEquals(was,ctx.getSharedPreferences("appearance",0).getBoolean("wenkai",!was))
            LocalArchive.inspect(ctx,probe.inputStream(),p).use{invoice->
                assertTrue(invoice.books>0)
                assertEquals(1,invoice.accounts)
                assertFalse(invoice.index.toString().contains("authorized_installation"))
                assertTrue(invoice.index.getJSONObject("settings").toString().let{
                    "pulse_pairing" !in it && "server_url" !in it && "keep-private" !in it
                })
                ZipFile(invoice.file).use{z->assertNotNull(z.getEntry("library.zip"))}
                assertFalse(LocalArchive.apply(ctx,invoice,ArchiveOptions(true,true)).contains("失败"))
            }
            assertTrue(Drafts.list(ctx).any{it.text==draft.text})
            val restored=vault.load().single()
            assertEquals(account.address,restored.address)
            assertEquals(TrafficRoute.PHONE,restored.line.route)
            assertEquals(1920000000L,restored.line.expires)
            assertEquals(marker,PhoneIdentity.fingerprint())
            assertEquals(current,repo.current().pairing)
        } finally {
            TrafficAlerts.clear(ctx,account.line.id)
            vault.save(previous)
            TrafficStore.load(ctx)
            Drafts.discard(ctx,draft)
            probe.delete()
        }
    }

    @Test fun remoteIsEncryptedAndCredentialsAreScoped():Unit=runBlocking{
        var content=byteArrayOf()
        val engine=OkHttpClient.Builder().addInterceptor{chain->
            val r=chain.request()
            check(r.url.toString()=="https://example.invalid/backup/Litz-backup.zip")
            check(r.header("Authorization")=="Bearer test-access")
            if(r.method=="PUT"){
                check(r.header("If-None-Match")=="*")
                val out=okio.Buffer()
                r.body!!.writeTo(out)
                content=out.readByteArray()
                check(content.isNotEmpty() && !content.decodeToString().contains("records"))
            }
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(content.toResponseBody()).build()
        }.build()
        val p="another long secret".toCharArray()
        val service=ArchiveServer("https://example.invalid/backup/","","test-access",engine)
        service.upload(ctx,p,ArchiveOptions(false,false))
        service.download(ctx,p).use{
            assertEquals(0,it.books);assertEquals(0,it.accounts)
            assertFalse(it.index.has("traffic"))
        }
        assertTrue(runCatching{ArchiveServer("http://example.invalid/","","x")}.isFailure)
    }

    @Test fun loginReadSavePublishConflictAndLogout():Unit=runBlocking{
        val base="https://example.invalid"
        var code=200
        var acted=""
        val engine=OkHttpClient.Builder().addInterceptor{chain->
            val r=chain.request()
            check(r.header("Origin")==base && r.header("X-Studio")=="1")
            val path=r.url.encodedPath.removePrefix("/api/studio")
            val reply=Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            if(path!="/login")check(r.header("Cookie")=="studio_session=fixture")
            else reply.header("Set-Cookie","studio_session=fixture; Secure; HttpOnly; Path=/")
            val article=JSONObject().put("id","sample-1").put("version",9).put("title","本地案例").put("body","无外部写入")
            val content=when{
                r.method=="PUT"->{val data=okio.Buffer();r.body!!.writeTo(data)
                    val obj=JSONObject(data.readUtf8());acted=obj.getString("action")
                    check(obj.getInt("version")==9);article.toString()}
                path=="/documents"->"{\"items\":["+article+"]}"
                path.endsWith("revisions")->"{\"items\":[{\"id\":8,\"version\":4}]}"
                path.endsWith("revisions/8")->article.put("body","历史版本").toString()
                else->article.toString()
            }
            reply.body(content.toResponseBody()).build()
        }.build()
        val blog=BlogStudio.create(base,engine)
        blog.login("test","123456")
        val d=blog.read(blog.articles().single())
        val old=blog.revision(d,blog.versions(d).single().first)
        assertEquals("历史版本",old.text)
        blog.submit(d,false)
        assertEquals("save",acted)
        blog.submit(d,true)
        assertEquals("publish",acted)
        code=409
        assertTrue(runCatching{blog.submit(old,true)}.exceptionOrNull() is StudioError)
        code=200
        blog.logout()
        assertNull(BlogStudio.active)
    }

    @Test fun scheduleAndModes():Unit=runBlocking{
        val rss=RefreshPlan.RSS
        val prior=rss.minutes(ctx)
        try{
            rss.setRss(ctx,73,true,false)
            assertEquals("每 1 小时 13 分钟",interval(rss.minutes(ctx)))
            assertTrue(rss.installed(ctx))
            assertFalse(rss.rssOption(ctx,"grab"))
            assertThrows(IllegalArgumentException::class.java){rss.set(ctx,14)}
            rss.setRss(ctx,0,true,true)
            assertFalse(rss.rssOption(ctx,"grab"))
            assertEquals("仅手动",interval(rss.minutes(ctx)))
        }finally{rss.setRss(ctx,prior,false,false)}
    }
}
