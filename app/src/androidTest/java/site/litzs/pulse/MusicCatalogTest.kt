package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody
import site.litzs.pulse.data.*

class MusicCatalogTest {
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun song(n: Int) = Track(n.toString().padStart(24, '9'), "海岸 $n", "青色乐队", "夜的海岸", "本机",
        211, "song", "", "", 0, "", "content://demo.invalid/music/$n")

    @Test fun collectingAlbumAndArtistDoesNotLikeOrRemoveASong(): Unit = runBlocking {
        val a = song(1)
        val b = song(2)
        val other = song(3).copy(artist = "红色乐队")
        val tags = SongTags("爵士", "夜航", "folder-1")
        ListeningLibrary.registerIndexed(c, listOf(a,b,other), emptyMap(), mapOf(a.key to tags,b.key to tags))
        try {
            ListeningLibrary.bookmark(c, a, LibraryFacet.ALBUM, true)
            ListeningLibrary.bookmark(c, a, LibraryFacet.ARTIST, true)
            val bookmark = ListeningLibrary.bookmarks(c).first { it.id == a.collectionKey(LibraryFacet.ALBUM) }
            assertEquals(listOf(a,b), ListeningLibrary.group(c,bookmark.id))
            assertFalse(ListeningLibrary.lookup(c,a.key)!!.liked)
            ListeningLibrary.pinBookmark(c, bookmark)
            assertTrue(ListeningLibrary.home(c).saved.any { it.id == bookmark.id && it.pinned })
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,false)
            assertTrue(ListeningLibrary.bookmarks(c).any {it.id==a.collectionKey(LibraryFacet.ARTIST)})
            assertEquals(a, ListeningLibrary.lookup(c,a.key)!!.track)
            assertEquals(tags,ListeningLibrary.catalog(c).single {it.track.key==a.key}.tags)
        } finally {
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,false)
            ListeningLibrary.bookmark(c,a,LibraryFacet.ARTIST,false)
        }
    }

    @Test fun chineseIndexScopesAndIdenticalFolderNamesAreIndependent() {
        val all = listOf(
            CatalogSong(song(1),false,SongTags("爵士","现场","one")),
            CatalogSong(song(2),false,SongTags("爵士","现场","two")),
            CatalogSong(song(3).copy(document="litz-nas:sample",name="Amber"),true,SongTags()),
            CatalogSong(song(4).copy(document="",source="mix",name="Day"),false,SongTags())
        )
        fun build(f:LibraryFacet,s:MusicOrigin=MusicOrigin.ALL,q:String="")=LibraryIndex.build(all,f,s,q)
        assertEquals(2,build(LibraryFacet.FOLDER,q="现场").groups.size)
        assertEquals(2,build(LibraryFacet.GENRE,q="爵士").groups.single().songs.size)
        assertEquals(3,build(LibraryFacet.TRACK,MusicOrigin.PHONE).tracks.size)
        assertEquals("Amber",build(LibraryFacet.TRACK,MusicOrigin.NAS).tracks.single().name)
        assertEquals("Day",build(LibraryFacet.TRACK,MusicOrigin.ONLINE).tracks.single().name)
        val result = build(LibraryFacet.TRACK)
        assertEquals(setOf("A","D","H"),result.letters.keys)
        assertTrue(result.tracks[result.letters.getValue("H")].name.startsWith("海"))
    }

    @Test fun trackSortingUsesNumericDiscAndTrackAndPreservesTheSourceScope() {
        val songs = listOf("11", "2", "1").mapIndexed { i, number ->
            val track = song(500 + i).copy(duration = 200 + i,
                pressing = Pressing(disc = if (i == 2) "2" else "1", number = number))
            CatalogSong(track, false, SongTags())
        }
        val source = songs + CatalogSong(song(505).copy(document = "", duration = 300), false, SongTags())
        fun sorted(order: SongOrder) = LibraryIndex.build(source, LibraryFacet.TRACK, MusicOrigin.PHONE, "", order)
        assertEquals(listOf("2", "11", "1"), sorted(SongOrder.ALBUM).tracks.map { it.pressing.number })
        assertEquals(listOf(202, 201, 200), sorted(SongOrder.DURATION).tracks.map { it.duration })
        assertEquals(setOf("Q"), sorted(SongOrder.ARTIST).letters.keys)
        assertEquals(listOf("11", "2", "1"), songs.map { it.track.pressing.number })
    }

    @Test fun shelfPreferencesSurviveAndNeverDropNewSections() {
        val saved = ShelfPlan.read(c)
        try {
            val plan = ShelfPlan().move(ShelfSection.ALBUMS,-1).show(ShelfSection.ARTISTS,false)
            plan.save(c)
            assertEquals(plan,ShelfPlan.read(c))
            MusicRoutes.prefs(c).edit().putString("shelf","ADDED,ADDED,unknown").apply()
            assertEquals(ShelfSection.ADDED,ShelfPlan.read(c).order.first())
            assertEquals(ShelfSection.entries.size,ShelfPlan.read(c).order.size)
            MusicRoutes.prefs(c).edit().putString("shelf","RECENT,ADDED")
                .putStringSet("hidden-shelves", setOf("RECENT")).apply()
            val upgraded = ShelfPlan.read(c)
            assertTrue(ShelfSection.FREQUENT in upgraded.hidden)
            upgraded.show(ShelfSection.FREQUENT, true).save(c)
            assertFalse(ShelfSection.FREQUENT in ShelfPlan.read(c).hidden)
            assertTrue(ShelfSection.RECENT in ShelfPlan.read(c).hidden)
        } finally { saved.save(c) }
    }

    @Test fun locksOriginalRecordingStaleQueuesAndBatchRollback():Unit = runBlocking {
        val a=song(407).copy(name="海风",artist="Wave feat. Salt",album="")
        val b=song(408).copy(name="山风",album="")
        val mix=ListeningLibrary.save(c,"审校测试",listOf(a,b,a))
        try {
            val first=ListeningLibrary.label(c,a)
            val second=ListeningLibrary.label(c,b)
            val initial=first.change(mapOf(LabelField.ARTIST to "Wave、Salt"),setOf(LabelField.ARTIST))!!
            val batch=ListeningLibrary.applyLabels(c,listOf(initial))
            ListeningLibrary.register(c,listOf(a))
            ListeningLibrary.record(c,a,1020L,System.currentTimeMillis())
            val corrected=ListeningLibrary.label(c,a)
            assertEquals("Wave、Salt",corrected.track.artist)
            assertTrue(corrected.track.sameRecording(a))
            assertNull(corrected.change(mapOf(LabelField.ARTIST to "意外覆盖")))
            val change=second.change(mapOf(LabelField.ALBUM to "海边"))!!
            val stale=first.change(mapOf(LabelField.ALBUM to "旧值"))!!
            assertTrue(runCatching {ListeningLibrary.applyLabels(c,listOf(change,stale))}.exceptionOrNull() is LabelConflict)
            assertEquals("",ListeningLibrary.label(c,b).track.album)
            val album=mapOf(LabelField.ALBUM to "两岸",LabelField.ARTIST to "意外覆盖")
            val secondBatch=ListeningLibrary.applyLabels(c,listOf(corrected.change(album,fill=true)!!,second.change(album,fill=true)!!))
            assertTrue(runCatching { ListeningLibrary.undoLabels(c,batch) }.exceptionOrNull() is LabelConflict)
            val updated=ListeningLibrary.tracks(c,mix)
            assertEquals(listOf("两岸","两岸","两岸"),updated.map { it.album })
            assertEquals("Wave、Salt",updated[2].artist)
            val persisted=LitzPlayer.readQueue(LitzPlayer.savedQueue(Deck(updated,2,2000)))
            assertTrue(persisted.track!!.sameRecording(a))
            assertEquals("Wave feat. Salt",persisted.track!!.originalLabel.artist)
            ListeningLibrary.undoLabels(c,secondBatch)
            assertEquals("",ListeningLibrary.label(c,b).track.album)
            ListeningLibrary.undoLabels(c,batch)
            ListeningLibrary.register(c,updated)
            assertEquals(listOf(a,b,a),ListeningLibrary.tracks(c,mix))
            assertTrue(ListeningLibrary.label(c,a).locked.isEmpty())
        } finally { ListeningLibrary.remove(c,mix) }
    }

    @Test fun editionAwareLookupKeepsVersionsAndNeverFillsAConflict() {
        val t=song(409).copy(name="秋水",artist="落日",album="")
        val candidate=ReleaseCandidate("秋水","落日","浅滩","落日","2022",211,"1","2","one","edition")
        val stage=candidate.copy(remark="Live",recording="other")
        assertTrue(candidate.matches(t))
        assertFalse(stage.matches(t))
        assertFalse(candidate.copy(seconds=224).matches(t))
        assertEquals("AC/DC",CreditRules.normalize("AC/DC"))
        assertEquals("日、月",CreditRules.normalize("日 feat. 月"))
        val row=LabelRow(t,setOf(LabelField.YEAR))
        val diff=ReleaseLookup.albumEdits(listOf(row),listOf(candidate,stage)).single()
        assertEquals("浅滩",diff.after.album)
        assertEquals("",diff.after.pressing.year)
        assertEquals("2",diff.after.pressing.number)
        assertTrue(ReleaseLookup.albumEdits(listOf(row),listOf(candidate,candidate.copy(number="3"))).isEmpty())
        val linked = t.copy(pressing = Pressing(recordingId = "one"))
        assertTrue(ReleaseLookup.albumEdits(listOf(LabelRow(linked)), listOf(candidate.copy(seconds = 0))).isEmpty())
        assertTrue(ReleaseLookup.albumEdits(listOf(LabelRow(linked.copy(duration = 0))), listOf(candidate)).isEmpty())
        val differentRelease = linked.copy(pressing = linked.pressing.copy(releaseId = "other"))
        assertTrue(ReleaseLookup.albumEdits(listOf(LabelRow(differentRelease)), listOf(candidate)).isEmpty())
        assertFalse(ReleaseLookup.safeHost("archive.org.invalid"))
        assertFalse(ReleaseLookup.safeHost("private.invalid"))
        val response=org.json.JSONObject("""{"recordings":[{"id":"12345678-1234-1234-1234-123456789abc","title":"秋水","length":211000,"artist-credit":[{"name":"落日"}],"releases":[{"id":"a2345678-1234-1234-1234-123456789abc","title":"浅滩","date":"2022-07-01"}]}]}""")
        assertTrue(ReleaseLookup.candidates(response).single().matches(t))
    }

    @Test fun awayFromHomeWifiFallsBackForReadsButNotCredentialsOrTls():Unit=runBlocking {
        val home=NasProfile(NasRoute.HOME,"https://home.invalid","listener","unit-fixture","",false)
        val relay=NasProfile(NasRoute.RELAY,"https://relay.invalid","","unit-fixture","g".repeat(40),false)
        val alternate=java.util.concurrent.atomic.AtomicInteger()
        var status=503
        val network=okhttp3.OkHttpClient.Builder().addInterceptor {chain->
            val req=chain.request()
            val direct=req.url.host==home.url.host
            val response=okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).message("test")
            if(direct) {
                assertNull(req.header("X-Litz-Gate"))
                if(status==0)throw javax.net.ssl.SSLHandshakeException("test")
                response.code(status).body("".toResponseBody()).build()
            } else {
                assertEquals(relay.url.host,req.url.host)
                assertEquals("g".repeat(40),req.header("X-Litz-Gate"))
                alternate.incrementAndGet()
                response.code(200).body("""{"subsonic-response":{"status":"ok","albumList2":{"album":[{"id":"demo","name":"远航"}]}}}""".toResponseBody()).build()
            }
        }.build()
        try {
            PlaybackTransport.fixture=network
            PlaybackTransport.radio=true
            NasAccess.select(c,home)
            NasAccess.select(c,relay)
            MusicRoutes.pair(c,true)
            MusicRoutes.change(c,RoutePreference.HOME)
            val api=NasMusic(home)
            assertTrue(runCatching {NasAccess.page(c,api,NasList.RECENT,0)}.isFailure)
            MusicRoutes.change(c,RoutePreference.AUTO)
            assertEquals(home.identity,NasAccess.browse(c)?.identity)
            for(code in listOf(401,403,404,0)) {
                status=code
                assertTrue(runCatching {NasAccess.page(c,api,NasList.RECENT,0)}.isFailure)
            }
            assertEquals(0,alternate.get())
            status=503
            val (served,data)=NasAccess.page(c,api,NasList.RECENT,0)
            assertEquals("远航",data.groups.single().title)
            assertEquals(relay.identity,served.profile.identity)
            assertEquals(relay.identity,NasAccess.browse(c)?.identity)
            assertEquals(1,alternate.get())
            assertTrue(NasAccess.accepts(c,home))
            assertTrue(NasAccess.accepts(c,relay))
            assertFalse(NasAccess.accepts(c,NasProfile(NasRoute.HOME,"https://home.invalid","guest","test","",false)))
            MusicRoutes.change(c,RoutePreference.HOME)
            assertFalse(NasAccess.accepts(c,relay))
            assertEquals(home.identity,NasAccess.browse(c)?.identity)
        } finally {
            PlaybackTransport.radio=null
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.HOME)
            NasAccess.forget(c,NasRoute.RELAY)
        }
    }

    @Test fun pagedNasCollectionProtectsLockedLabelsAndRetainsOldRowsAfterInterruptedScan():Unit=runBlocking {
        val account=NasProfile(NasRoute.HOME,"https://catalog.invalid","listener","unit-fixture","",false)
        var fail=false
        var repeatPage=false
        val client=okhttp3.OkHttpClient.Builder().addInterceptor {chain->
            val req=chain.request()
            assertEquals("/rest/search3.view",req.url.encodedPath)
            val form=req.body as okhttp3.FormBody
            val params=(0 until form.size).associate {form.name(it) to form.value(it)}
            assertEquals("\"\"",params["query"])
            val offset=params.getValue("songOffset").toInt()
            val range=if(repeatPage)0 else offset
            val body=org.json.JSONArray()
            for(i in range until minOf(405,range+params.getValue("songCount").toInt())) {
                body.put(org.json.JSONObject().put("id","index-$i").put("artist","航海家")
                    .put("title","航行 $i").put("duration",173).put("suffix","flac"))
            }
            val page=org.json.JSONObject().put("subsonic-response",org.json.JSONObject()
                .put("status","ok").put("searchResult3",org.json.JSONObject().put("song",body)))
            okhttp3.Response.Builder().request(req).message("Fixture").protocol(okhttp3.Protocol.HTTP_1_1)
                .code(if(fail && offset>0)503 else 200).body(page.toString().toResponseBody()).build()
        }.build()
        val api=NasMusic(account,client)
        try {
            NasAccess.select(c,account)
            val pages=mutableListOf<Int>()
            val incoming=api.inventory(c){pages+=it}
            assertEquals(listOf(200,400,405),pages)
            assertEquals(405,ListeningLibrary.collectNas(c,account,incoming).added)
            val first=incoming.first()
            assertEquals("FLAC",first.pressing.sourceCodec)
            val edit=ListeningLibrary.label(c,first).change(mapOf(LabelField.NAME to "远海"),setOf(LabelField.NAME))!!
            val batch=ListeningLibrary.applyLabels(c,listOf(edit))
            try {
                assertEquals(405,ListeningLibrary.collectNas(c,account,incoming).existing)
                val collision=first.copy(name="航行 0 (Live)")
                assertEquals(1,ListeningLibrary.collectNas(c,account,listOf(collision)).conflict)
                fail=true
                assertTrue(runCatching {api.inventory(c){}}.isFailure)
                fail=false
                repeatPage=true
                assertTrue(runCatching {api.inventory(c){}}.isFailure)
                assertEquals("远海",ListeningLibrary.label(c,first).track.name)
                assertNotNull(ListeningLibrary.lookup(c,incoming.last().key))
            }finally{ListeningLibrary.undoLabels(c,batch)}
        }finally{NasAccess.forget(c,NasRoute.HOME)}
    }

    @Test fun nasReconnectionRecognizesNamedMusicAccountAndSongButNeverAnotherAccount() {
        fun login(name:String,password:String,base:String="https://library.invalid") =
            NasProfile(NasRoute.HOME,base,name,password,"",false)
        val old=login("listener","old-fixture")
        val current=login("listener","new-fixture")
        val other=login("another","new-fixture")
        val another=login("listener","new-fixture","https://other.invalid")
        val relay=NasProfile(NasRoute.RELAY,"https://relay.invalid","","fixture","f".repeat(40),false)
        fun linked(p:NasProfile,id:String="demo1"):Track {
            val doc="litz-nas:"+p.identity+":"+id
            return song(1713).copy(key="nas-"+site.litzs.pulse.reader.digest(doc),source="飞牛",document=doc)
        }
        fun lookup(p:NasProfile)=VaultNas("test salt",listOf(p),false).token(linked(p))
        assertNotEquals(old.identity,current.identity)
        assertEquals(old.identity,current.renew(old).identity)
        assertEquals(other.identity,other.renew(old).identity)
        assertEquals(another.identity,another.renew(old).identity)
        val nextKey=NasProfile(NasRoute.RELAY,"https://relay.invalid","","other-fixture","f".repeat(40),false)
        assertEquals(nextKey.identity,nextKey.renew(relay).identity)
        val ref=requireNotNull(lookup(old))
        assertEquals(ref,lookup(current))
        assertNotEquals(ref,lookup(other))
        assertNotEquals(ref,lookup(another))
        assertNull(lookup(relay))
        val same=VaultNas("test salt",listOf(current,relay),true)
        assertEquals(ref,same.token(linked(relay)))
        assertNotEquals(ref,same.token(linked(current,"demo2")))
        assertNull(same.token(linked(old)))
        assertNotEquals(ref,VaultNas("another backup",listOf(current),false).token(linked(current)))
    }

    @Test fun encryptedMusicBackupKeepsDuplicatesAndOnlyFillsConfirmedGaps():Unit=runBlocking {
        val a=song(1711).copy(artist="行舟",album="合成曲集")
        val b=song(1712).copy(artist="行舟",album="合成曲集")
        val folder=java.io.File(c.cacheDir,"install").apply {mkdirs()}
        val dest=java.io.File(folder,"record-fixture.litz")
        val file=java.io.File(folder,"record-fixture.lrc")
        fun uri(f:java.io.File)=androidx.core.content.FileProvider.getUriForFile(c,c.packageName+".install",f)
        val password=java.util.UUID.randomUUID().toString()
        val prefs=SongLyrics.prefs(c)
        val title="合成资料包"
        val mix=ListeningLibrary.save(c,title,listOf(a,b,a))
        try {
            ListeningLibrary.pin(c,mix)
            ListeningLibrary.like(c,b,true)
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,true)
            val change=ListeningLibrary.label(c,b).change(mapOf(LabelField.YEAR to "2020"),setOf(LabelField.YEAR))!!
            val id=ListeningLibrary.applyLabels(c,listOf(change))
            file.writeText("[00:00.03]留一首歌")
            SongLyrics.replace(c,b,uri(file))
            SongLyrics.instrumental(c,a,true)
            prefs.edit().putInt(b.key,-450).apply()
            MusicVault.save(c,uri(dest),password)
            assertFalse(dest.readBytes().decodeToString().contains("demo.invalid"))
            ListeningLibrary.undoLabels(c,id)
            ListeningLibrary.like(c,b,false)
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,false)
            ListeningLibrary.remove(c,ListeningLibrary.mixes(c).first {it.id==mix.id})
            val existing=ListeningLibrary.save(c,title,listOf(b))
            prefs.edit().remove("no-words:"+a.key).remove(b.key).apply()
            SongLyrics.replace(c,b,null)
            assertTrue(runCatching {MusicVault.inspect(c,uri(dest),password+"oops")}.isFailure)
            assertEquals(listOf(b),ListeningLibrary.tracks(c,existing))
            val preview=MusicVault.inspect(c,uri(dest),password)
            assertTrue(preview.likes.contains(b.key))
            assertTrue(preview.mixes.any {it.keys==listOf(a.key,b.key,a.key) && it.pinned})
            assertFalse(SongLyrics.personal(c,b).exists())
            assertEquals("",ListeningLibrary.label(c,b).track.pressing.year)
            MusicVault.restore(c,uri(dest),password,preview)
            assertEquals(-450,prefs.getInt(b.key,0))
            assertTrue(SongLyrics.page(c,a).instrumental)
            assertTrue(SongLyrics.personal(c,b).readText().endsWith("留一首歌"))
            assertTrue(ListeningLibrary.lookup(c,b.key)!!.liked)
            assertTrue(LabelField.YEAR in ListeningLibrary.label(c,b).locked)
            assertTrue(ListeningLibrary.bookmarks(c).any {it.id==a.collectionKey(LibraryFacet.ALBUM)})
            val added=ListeningLibrary.mixes(c).single {it.title==title+"（恢复）"}
            assertEquals(listOf(a.key,b.key,a.key),ListeningLibrary.tracks(c,added).map {it.key})
            assertEquals(listOf(b.key),ListeningLibrary.tracks(c,existing).map {it.key})
            prefs.edit().putInt(b.key,800).apply()
            val again=MusicVault.inspect(c,uri(dest),password)
            assertTrue(again.mixes.none {it.title.startsWith(title)})
            assertTrue(again.edits.none {it.after.key==b.key})
            assertTrue(again.words.none {it.track.key==b.key})
            assertEquals(800,prefs.getInt(b.key,0))
            ListeningLibrary.undoLabels(c,ListeningLibrary.batches(c).first().id)
        } finally {
            dest.delete();file.delete()
            SongLyrics.replace(c,b,null)
            prefs.edit().remove("no-words:"+a.key).remove(b.key).apply()
            ListeningLibrary.like(c,b,false)
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,false)
            ListeningLibrary.mixes(c).filter {it.title.startsWith(title)}.forEach {ListeningLibrary.remove(c,it)}
        }
    }
}
