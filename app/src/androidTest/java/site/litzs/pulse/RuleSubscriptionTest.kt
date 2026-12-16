package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.RuleSubType
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import site.litzs.pulse.ui.AcrossLibraries
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.BookCode
import site.litzs.pulse.ui.sample

internal fun fixtureBook(url: String, name: String, stamp: Long = 0L) = JSONObject()
    .put("bookSourceUrl",url).put("bookSourceName",name)
    .put("bookSourceGroup","小说,旅行").put("lastUpdateTime",stamp)
    .put("searchUrl","/find?q={{key}}&page={{page}}")
    .put("ruleSearch",JSONObject().put("bookList",".book").put("name","a@text")
        .put("author","i@text").put("bookUrl","a@href"))
    .put("ruleToc",JSONObject().put("chapterList","@css:#toc a")
        .put("chapterName","text").put("chapterUrl","href"))
    .put("ruleContent",JSONObject().put("content","article p@text"))
    .put("customExtension",JSONObject().put("keep",true))

/** The fixture is reachable only through the test emulator's loopback interface. */
internal class ShelfFixture: Closeable {
    private val server=ServerSocket(0,12,InetAddress.getByName("127.0.0.1"))
    val origin="http://127.0.0.1:"+server.localPort
    val subscription=origin+"/subscriptions"
    val requests=java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile var stamp=1L
    @Volatile var extraChapter=false
    private val worker = thread(isDaemon=true) {
        while(!server.isClosed) {
            val socket=try {server.accept()} catch(_:IOException){break}
            runCatching { socket.use { client ->
                client.soTimeout=3000
                val input=client.getInputStream().bufferedReader()
                val path=input.readLine()?.split(" ")?.getOrNull(1)?.substringBefore('?') ?: return@use
                while (!input.readLine().isNullOrEmpty()) {}
                requests.add(path)
                val data=when (path) {
                    "/subscriptions" -> JSONObject().put("sourceUrls",
                        JSONArray().put(origin+"/novels").put(origin+"/extras")).toString()
                    "/novels" -> JSONArray().put(fixtureBook(origin+"/","林间书屋",stamp))
                        .put(fixtureBook(origin+"/second/","云上书房",stamp)).toString()
                    "/extras" -> JSONArray().put(fixtureBook(origin+"/","旧条目",0))
                        .put(fixtureBook(origin+"/script/","待适配的书源",stamp)
                            .put("searchUrl","@js:ignored")).toString()
                    "/versions/1" -> (1..351).joinToString("") {n->
                        "<div class='book'><a href='/v$n'>书籍 $n</a><i>青河</i><b>$n 万字</b></div>"
                    }
                    "/versions/2" -> "<div class='book'><a href='/v351'>书籍 351</a><i>青河</i></div>"+
                        "<div class='book'><a href='/v352'>书籍 352</a><i>青河</i></div>"
                    "/v352" -> "<h1>书籍 352</h1><b>三万字</b><p>雨夜的微光</p>"
                    "/find" -> "<div class='book'><a href='/title'>远山来信</a><i>阿青</i></div>"
                    "/alternates" -> "<div class='book'><a href='/wrong'>远山来信</a><i>另一作者</i></div>"+
                        "<div class='book'><a href='/unrelated'>另一本书</a><i>阿青</i></div>"+
                        "<div class='book'><a href='/edition'>远山来信</a><i>阿青</i></div>"
                    "/title" -> "<div id='toc'><a href='/one'>第一章 初夏</a><a href='/two'>第二章 山风</a>"+
                        (if(extraChapter)"<a href='/three'>第三章 海面</a>" else "")+"</div>"
                    "/edition" -> "<div id='toc'><a href='/front'>序</a><a href='/front2'>卷首</a><a href='/one'>第三章 初夏</a><a href='/alt'>第四章 山风</a><a href='/three'>第五章 海面</a></div>"
                "/alt" -> "<article><p>新版本的树梢藏着一封信。</p></article>"
                "/one" -> "<article><p>初夏的风从山谷穿过。</p></article>"
                    "/two" -> "<article><p>树梢藏着一封信。</p></article>"
                    "/three" -> "<article><p>入夜，海面上的灯塔亮了。</p></article>"
                    else -> "{}"
                }.toByteArray()
                val out=client.getOutputStream()
                out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "+data.size+"\r\n\r\n").toByteArray())
                out.write(data)
                out.flush()
            }}
        }
    }
    override fun close() { server.close();worker.join(3000) }
}

class RuleSubscriptionTest {
    private val c = InstrumentationRegistry.getInstrumentation().targetContext
    private val store=RuleStore(c)
    private lateinit var old: List<ReadingSource>
    private lateinit var original: JSONObject

    @Before fun isolate() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        check(Build.HARDWARE in setOf("goldfish","ranchu"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        old=Sources.list(c)
        original=store.snapshot()
    }

    @After fun resetFixture() {
        if (!::old.isInitialized || !::original.isInitialized) return
        val ids=Sources.list(c).map { it.id }.toSet()
        Sources.change(c,old,ids)
        store.edit { root ->
            root.keys().asSequence().toList().forEach { root.remove(it) }
            original.keys().forEach { root.put(it,original.get(it)) }
        }
        RuleScheduler.schedule(c)
    }

    @Test fun compoundJsonPathsSupportFiltersSlicesAndLiteralKeysWithoutScripting() {
        val base="https://books.invalid/"
        val page=DocumentPage(base,"""{"rows":[
            {"book.name":"舟","enabled":true,"id":3,"authors":["甲","丙"]},
            {"book.name":"雨","enabled":false,"id":7,"authors":["庚"]},
            {"book.name":"海","enabled":true,"id":9,"authors":["乙"]}
        ]}""")
        fun from(select:String):List<ShelfHit> {
            val s=ReadingSource(fixtureBook(base,"筛选书库").put("ruleSearch",JSONObject()
                .put("bookList",select).put("name","$['book.name']")
                .put("bookUrl","/view/{{$.id}}").put("author","$.authors[-1]")))
            assertFalse(s.needsScript)
            return WebRules.searchResults(page,s)
        }
        val enabled=from("@json:$.rows[?(@.enabled == true)]")
        assertEquals(listOf("舟","海"),enabled.map { it.title })
        assertEquals(listOf("丙","乙"),enabled.map { it.author })
        assertEquals(listOf(3,9).map { base+"view/"+it },enabled.map { it.url })
        assertEquals(listOf("雨","海"),from("$.rows[1:3]").map { it.title })
        assertEquals(listOf("舟","海"),from("$.rows[0,2]").map { it.title })
        assertEquals(listOf("3","7","9"),RuleFields(JSONObject(page.text),base,null).read("$..id"))
        assertTrue(from("$.rows[?(@.id > 20)]").isEmpty())
        assertTrue(runCatching { from("$.rows[?(@.id =~ /.+/)]") }.isFailure)
        assertTrue(runCatching { from("$..authors..id") }.isFailure)
    }

    @Test fun inlineFieldsAndVariablesRemainLocalAcrossResultsAndChapters() {
        val base="https://books.invalid/"
        val source=ReadingSource(fixtureBook(base,"变量书库")
            .put("ruleSearch",JSONObject().put("bookList","""@put:{"tag":"$.section"}$.items[*]""")
                .put("name","""@put:{"uid":"$.id","note":"$.extra"}$.name""")
                .put("bookUrl","/@get:{tag}/@get:{uid}.html")
                .put("author","{{$.author}}##^作者[:：]")
                .put("intro","@get:{note}").put("lastChapter","{{key}} · {{page}}")
                .put("coverUrl","/covers/{$.id}.jpg"))
            .put("ruleToc",JSONObject().put("chapterList","$.chapters[*]")
                .put("chapterName","""@put:{"part":"$.cid"}$.name""")
                .put("chapterUrl","/read/@get:{part}").put("nextTocUrl","$.more"))
            .put("ruleContent",JSONObject().put("content","""@put:{"next":"$.next"}$.text""")
                .put("nextContentUrl","/read/@get:{next}")))
        assertFalse(source.needsScript)
        val response=DocumentPage(base,"""{"section":"story","items":[
            {"name":"春雨","id":7,"author":"作者：江舟","extra":"<js>throw 1</js>"},
            {"name":"秋月","id":9,"author":"作者:南山"}
        ]}""")
        val titles=WebRules.searchResults(response,source,keyword="小集",pageNumber=4)
        assertEquals(listOf("春雨","秋月"),titles.map { it.title })
        assertEquals(listOf("江舟","南山"),titles.map { it.author })
        assertEquals(listOf(base+"story/7.html",base+"story/9.html"),titles.map { it.url })
        assertEquals("<js>throw 1</js>",titles.first().info)
        assertEquals("",titles.last().info)
        assertEquals("小集 · 4",titles.first().latest)
        assertEquals(base+"covers/9.jpg",titles.last().cover)
        val toc=WebRules.toc(DocumentPage(base,"""{"chapters":[{"name":"风","cid":12},{"name":"雪","cid":17}],"more":"p2"}"""),source)
        assertEquals(listOf(base+"read/12",base+"read/17"),toc.first.map { it.url })
        assertEquals(base+"p2",toc.second)
        val part=WebRules.segment(DocumentPage(base,"""{"text":"行至水穷处","next":31}"""),source)
        assertEquals("行至水穷处",part.body)
        assertEquals(base+"read/31",part.next)
        val a=RuleFields(JSONObject("""{"id":3}"""),base,null)
        val b=a.row(JSONObject())
        val other=a.row(JSONObject())
        b.declare("""@put:{"local":"{{baseUrl}}"}""")
        assertEquals(base,b.first("@get:{local}"))
        assertEquals("",other.first("@get:{local}"))
        assertEquals("",a.first("@get:{local}"))
    }

    @Test fun htmlFieldsAndDetailScopeWorkWithoutGrantingScriptAccess() {
        val base="https://books.invalid/"
        val config=fixtureBook(base,"网页书库").put("ruleSearch",JSONObject()
            .put("bookList","@@.entry").put("name","{{@css:b@text}}").put("bookUrl","/view/{{@css:span@data-id}}")
            .put("author","{{@xpath:.//i/text()}}"))
            .put("ruleBookInfo",JSONObject().put("init","article")
                .put("name","""@put:{"id":"b@data-key"}b@text""").put("tocUrl","/chapters/@get:{id}"))
        val site=ReadingSource(config)
        assertFalse(site.needsScript)
        val page=DocumentPage(base,"""<div class="entry"><b>石桥</b><span data-id="20"></span><i>海棠</i></div>""")
        val item=WebRules.searchResults(page,site).single()
        assertEquals("石桥",item.title)
        assertEquals("海棠",item.author)
        assertEquals(base+"view/20",item.url)
        val profile=WebRules.profile(DocumentPage(item.url,"""<b>错误标题</b><article><b data-key="21">山河</b></article>"""),site)
        assertEquals("山河",profile.hit.title)
        assertEquals(base+"chapters/21",profile.toc)
        val dynamic=site.modified { getJSONObject("ruleSearch").put("name","{{result.toUpperCase()}}") }
        assertTrue(ReadingStep.SEARCH in dynamic.scriptedSteps)
        assertTrue(runCatching { WebRules.searchResults(page,dynamic) }.isFailure)
    }

    @Test fun sameBookWithMovedOrReplacedChaptersNeverTrustsAnOrdinal() {
        fun info(vararg ids:String)=JSONObject().put("chapters",JSONArray(ids.map {name->
            JSONObject().put("url","https://novel.invalid/"+name).put("title","同名章")
        }))
        fun local(vararg ids:String)=Volume(digest("mapped"),"同书","作者","连载",1L,
            Serials.indexed(info(*ids),false))
        val cloud=JSONObject().put("serial",info("a","b")).put("kind","连载")
            .put("page",1).put("section",local("a","b").pages[1].src)
        val chart=checkNotNull(ChapterMap.resolve(c,local("c","b","a"),cloud))
        assertEquals(2,chart[0])
        assertEquals(1,chart[1])
        assertNull(chart[2])
        assertNull(ChapterMap.resolve(c,local("b","b","a"),cloud))
        assertNull(ChapterMap.resolve(c,local("a","replacement"),cloud))
        assertNull(ChapterMap.resolve(c,local("b","a"),cloud.put("section","wrong")))
    }

    @Test fun websiteAndLoginFollowOnlyTheActiveChapterSource() {
        val first=ReadingSource(fixtureBook("https://novel.invalid/","初版"))
        val other=ReadingSource(fixtureBook("https://chapter.invalid/","替代站点"))
        val replacement=JSONObject().put("site",other.id).put("url",other.url+"part")
            .put("book",other.url+"other")
        val list=JSONArray().put(JSONObject().put("title","甲").put("url",first.url+"a"))
            .put(JSONObject().put("title","乙").put("url",first.url+"b").put("using",replacement))
        val info=JSONObject().put("site",first.id).put("chapters",list).put("book",first.url+"book")
        val sources=listOf(first,other)
        fun book()=Volume(digest("chapter-only"),"两站","作者","连载",1L,Serials.indexed(info,false))
        assertEquals(first.url+"book",Serials.origin(info,book(),null,sources)?.page)
        assertSame(first,Serials.origin(info,book(),0,sources)?.site)
        val origin=checkNotNull(Serials.origin(info,book(),1,sources))
        assertSame(other,origin.site)
        assertTrue(origin.single)
        assertEquals(other.url+"part",origin.page)
        assertNull(Serials.origin(info,book(),1,listOf(first)))
        replacement.put("url",first.url+"b")
        assertEquals(other.url+"other",Serials.origin(info,book(),1,sources)?.page)
        replacement.put("book","http://chapter.invalid/other")
        assertNull(Serials.origin(info,book(),1,sources)?.page)
        assertNull(Serials.origin(info,book(),-1,sources))
    }

    @Test fun isolatedSessionsBoundedRegexAndPostTemplates() {
        val site=ReadingSource(fixtureBook("https://fiction.invalid/","试读")
            .put("loginUrl","/user").put("ruleSearch",JSONObject()
                .put("bookList",":(\\w+):(\\d+);").put("name","$1").put("bookUrl","/book/$2")))
        assertEquals("https://fiction.invalid/user",SourceSession.startUrl(site))
        assertFalse(SourceSession.sameSite(site,"http://fiction.invalid/user"))
        assertFalse(SourceSession.sameSite(site,"https://fiction.invalid:8443/test"))
        assertFalse(SourceSession.sameSite(site,"https://other.invalid/"))
        assertTrue(runCatching {RuleAccess.check(c,site,"https://outside.invalid/")}.exceptionOrNull() is ExtraOrigin)
        try {
            SourceSession.enable(c,site)
            assertTrue(SourceSession.connected(c,site))
            assertFalse(SourceSession.connected(c,site.modified {put("loginUrl","/else")}))
            assertFalse(SourceSession.connected(c,site.modified {put("searchUrl","/else")}))
        } finally {SourceSession.revoke(c,site.id)}
        val hits=WebRules.searchResults(DocumentPage(site.url,"East:1;West:2;"),site)
        assertEquals(listOf("East","West"),hits.map { it.title })
        assertEquals("https://fiction.invalid/book/2",hits.last().url)
        val template="/find/{{page}},"+JSONObject().put("method","POST").put("charset","GBK")
            .put("headers",JSONObject().put("Cookie","discard").put("Host","discard")
                .put("Accept","application/json").put("Authorization","discard"))
            .put("body","k={{key}}&page={{page}}")
        val post=RuleRequests.prepare(site,template,"山",2)
        assertEquals("k=%C9%BD&page=2",post.body)
        assertEquals("https://fiction.invalid/find/2",post.url)
        assertEquals(mapOf("accept" to "application/json"),post.headers)
        val json=RuleRequests.prepare(site,"/q,"+JSONObject().put("method","POST")
            .put("body",JSONObject().put("name","{{key}}")),"冬\"日",1)
        assertEquals("冬\"日",JSONObject(requireNotNull(json.body)).getString("name"))
    }

    @Test fun legacyListOnlyTransfersThreeFieldsAndConfirmsIndependentDetailLinks() {
        val original=BookCard("小岛","临川","一段文字")
        val json=SharedBooks.export(listOf(original,original,original.copy(author="同名"),original.copy(author="")))
        val parsed=SharedBooks.parse(json)
        assertEquals(4,parsed.total)
        assertEquals(1,parsed.duplicates)
        assertEquals(3,parsed.books.size)
        assertEquals(original,parsed.books.first())
        assertEquals(setOf("name","author","intro"),JSONArray(json).getJSONObject(0).keys().asSequence().toSet())
        assertFalse(SharedBooks.export(listOf(original.copy(intro="说明 https://private.invalid/a?token=q"))).contains("private"))
        val suffix="https://stories.example"
        val source=ReadingSource(fixtureBook(suffix,"纸页")
            .put("ruleBookInfo",JSONObject().put("name","h1@text").put("author","em@text").put("tocUrl","a@href"))
            .put("header",JSONObject().put("Cookie","private-123"))
            .put("loginUrl","private-456").put("variable","private-789")
            .put("jsLib","let test='private-abc'"))
        val url=suffix+"/book?id=18&token=private-aa#hidden"
        val links=SharedBooks.previewLinks(listOf(url,url,"https://other.example/web").joinToString("\n"),listOf(source))
        assertEquals(source.id,links[0].matched.single().id)
        assertEquals("重复地址",links[1].problem)
        assertTrue(links[2].matched.isEmpty())
        assertEquals(suffix+"/book?id=18",SharedBooks.shareLink(url))
        val profile=WebRules.profile(DocumentPage(url,"<h1>小岛</h1><em>临川</em><a href='/list'>目录</a>"),source)
        assertEquals(original.name,profile.hit.title)
        assertEquals(suffix+"/list",profile.toc)
        val bad=ReadingSource(fixtureBook(suffix+"?token=private","私有"))
        val shared=SharedBooks.sources(listOf(source,bad))
        assertEquals(1,shared.accepted)
        assertEquals(1,shared.skipped)
        assertEquals(1,shared.stripped)
        assertEquals("纸页",Sources.fromText(shared.data).single().name)
        assertFalse(shared.data.contains("private"))
        assertFalse(shared.data.contains("Cookie"))
        assertTrue(source.raw.has("header"))
    }

    @Test fun sourceFormAndSharePreserveExtensionsWithoutPassingSecrets() {
        val base=fixtureBook("https://demo.invalid/","阅  ·  天海")
            .put("ruleBookInfo",JSONObject().put("intro","p@text").put("unknown",27))
            .put("header",JSONObject().put("Authorization","NeverShare"))
        base.put("ruleSearch",base.getJSONObject("ruleSearch").toString())
        val site=ReadingSource(base)
        val initial=SourceForm.fields(site)
        val unmodified=SourceForm.merge(site,initial,false,false)
        assertEquals(site.ruleVersion,unmodified.ruleVersion)
        assertTrue(unmodified.raw.opt("ruleSearch") is String)
        val edited=SourceForm.merge(site,initial+mapOf("info.name" to ".title@text","name" to "小书房"),false,false)
        assertEquals(site.id,edited.id)
        assertEquals("小书房",edited.name)
        assertEquals(27,edited.ruleInfo.getInt("unknown"))
        assertEquals(".title@text",edited.ruleInfo.getString("name"))
        assertTrue("p@text" in SourceForm.suggestions("info.intro","p@te",""))
        val export=SharedBooks.sources(listOf(edited))
        assertEquals(1,export.accepted)
        assertFalse(export.data.contains("NeverShare"))
        val qr=BookCode.encode(export.data)
        try {
            val decoded=BookCode.decode(qr)
            assertEquals("小书房",Sources.fromText(decoded).single().name)
        } finally {qr.recycle()}
        assertTrue(runCatching {BookCode.encode("大".repeat(800))}.isFailure)
    }

    @Test fun qrPreviewDoesNotFetchTheDecodedUrl() {
        val url="https://books.invalid/subscriptions"
        val code=com.google.zxing.qrcode.QRCodeWriter().encode(url,com.google.zxing.BarcodeFormat.QR_CODE,320,320)
        val bitmap=android.graphics.Bitmap.createBitmap(IntArray(320*320) {
            if(code[it%320,it/320]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        },320,320,android.graphics.Bitmap.Config.ARGB_8888)
        try { assertEquals(url,BookCode.decode(bitmap)) } finally {bitmap.recycle()}
    }

    @Test fun fileActivityNeverCopiesPathsOrServiceMessagesToTheJournal():Unit=runBlocking {
        ReadingJournal.clear(ReadingJournal.events.value)
        try {
            ReadingJournal.files(LibraryOperation.DAV) { listOf("https://example.invalid/books") }
            val failure=runCatching {
                ReadingJournal.files<Unit>(LibraryOperation.EXPORT,"hidden"){
                    throw IOException("file:///private/book.txt")
                }
            }
            assertTrue(failure.isFailure)
            val log=ReadingJournal.events.value
            assertEquals(2,log.size)
            assertEquals(LibraryOperation.DAV.label,log.single {it.belongs(null,null,setOf("open"))}.heading)
            assertEquals(Outcome.NET,log.single {it.belongs(null,"hidden",null)}.outcome)
            for(row in log) {
                assertFalse(row.line().contains("/"))
                assertFalse(row.line().contains("hidden"))
                assertFalse(row.line().contains("book"))
            }
        } finally {ReadingJournal.clear(ReadingJournal.events.value)}
    }

    @Test fun diagnosticsAreBoundedOptInAndExportsExcludePersonalContent():Unit=runBlocking {
        ReadingJournal.clear(ReadingJournal.events.value)
        ShelfFixture().use { local->
            val source=ReadingSource(fixtureBook(local.origin+"/","私密源"))
            val other=ReadingSource(fixtureBook(local.origin+"/second/","另一本"))
            val window=ResponseWindow(source.id)
            val title=Catalog.find(c,source,"敏感查询").items.single()
            assertTrue(window.samples().isEmpty())
            kotlinx.coroutines.withContext(window) {
                Catalog.find(c,other,"不应出现在响应里")
                assertTrue(window.samples().isEmpty())
                Catalog.find(c,source,"敏感查询")
                assertTrue(window.samples().single().text.contains("远山来信"))
                val sections=WebRules.chapters(c,source,title.url,"private")
                WebRules.read(c,source,sections.first(),emptySet(),"private")
            }
            repeat(10){window.take(source,"测".repeat(32_000),200)}
            assertEquals(4,window.samples().size)
            assertEquals(24*1024,window.samples().last().text.length)
            window.clear()
            assertTrue(window.samples().isEmpty())
            val rows=ReadingJournal.events.value
            assertEquals(listOf(ReadingStep.BODY,ReadingStep.TOC),
                rows.filter {it.belongs(null,"private",null)}.map {it.action})
            assertTrue(rows.none {it.belongs(null,null,setOf("public")) && it.action==ReadingStep.BODY})
            val printable=rows.joinToString {it.line()}
            listOf("测","远山","初夏","敏感查询","private",source.id,source.url,source.name).forEach {
                assertFalse(printable.contains(it))
            }
            assertEquals(Outcome.RULE,Outcome.from(IllegalArgumentException("token=Example")))
            assertEquals(Outcome.LOGIN,Outcome.from(IllegalArgumentException("HTTP 403 Cookie=Example")))
            ReadingJournal.clear(rows)
        }
    }

    @Test fun partialSourcesAreSearchableButOnlyTheirActualStageCanRun():Unit=runBlocking {
        ShelfFixture().use { fixture ->
            val source=ReadingSource(fixtureBook(fixture.origin+"/","静态搜索")
                .put("ruleContent",JSONObject().put("content","article p@text@js:result")))
            val broken=source.modified { remove("ruleToc") }
            assertEquals(setOf(ReadingStep.BODY),source.scriptedSteps)
            assertEquals(Participation.READY,broken.participation(c))
            val hit=Catalog.find(c,broken,"山").items.single()
            assertTrue(runCatching { WebRules.chapters(c,broken,hit.url) }.exceptionOrNull()?.message?.contains("目录")==true)
            val toc=WebRules.chapters(c,source,hit.url)
            val denied=runCatching { WebRules.read(c,source,toc.first(),emptySet()) }.exceptionOrNull()
            assertEquals(ReadingStep.BODY,(denied as? StepApproval)?.step)
            assertEquals(Participation.READY,source.participation(c))
            val ask=source.modified { put("searchUrl","@js: '/find'") }
            val discover=source.modified { remove("searchUrl");put("exploreUrl","连载::/list") }
            assertEquals(Participation.ASK,ask.participation(c))
            assertEquals(Participation.DISCOVER,discover.participation(c))
            assertEquals(Participation.OFF,source.modified {put("enabled",false)}.participation(c))
            assertEquals(Participation.MISSING,source.modified {remove("ruleSearch")}.participation(c))
        }
    }

    @Test fun overlappingFourByFourSubscriptionsIssueSixRequestsAndKeepThePin():Unit=runBlocking {
        ShelfFixture().use { local->
            val a=RuleSub(id=53231L,name="四本甲",url="https://alpha.invalid/list")
            val b=RuleSub(id=53232L,name="四本乙",url="https://beta.invalid/list")
            store.insert(a,b)
            assertTrue(local.requests.isEmpty())
            suspend fun apply(owner:RuleSub,n:IntRange){
                val json=JSONArray(n.map {fixtureBook(local.origin+"/books"+it+"/","书房 "+it)})
                val plan=RuleImport.preview(c,owner,RuleLinks.read(c,json.toString()))
                RuleImport.apply(c,plan,plan.choices.mapTo(hashSetOf()){it.item.id},KeepOptions())
            }
            apply(a,1..4);apply(b,3..6)
            val all=SourceIndex(Sources.list(c),c)
            val one=SearchScope.from(a).select(all)
            val two=SearchScope.from(b).select(all)
            assertEquals(4,one.size)
            assertEquals(4,two.size)
            assertEquals(2,one.intersect(two).size)
            val other=RuleSub(id=53233L,name="替换",url="https://other.invalid/list",type=RuleSubType.REPLACE_RULE)
            val empty=RuleSub(id=53234L,name="未导入",url="https://empty.invalid/list")
            store.insert(other,empty)
            val history=RuleImport.history(c)
            val chosen=SearchScope.linked(setOf(a.id,b.id,other.id,empty.id),history)
            assertEquals(setOf(a.id,b.id),chosen.batches)
            assertEquals(2,chosen.repeatedLinks(all))
            assertEquals(one+two,chosen.select(all))
            assertFalse(Catalog.guten.id in chosen.select(all))
            assertTrue(SearchScope.linked(setOf(other.id,empty.id),history).empty)
            val memory=SearchMemory(c)
            val before=memory.pinned
            try {
                memory.pinned=SearchScope(batches=setOf(a.id,b.id))
                val pinned=requireNotNull(SearchMemory(c).pinned)
                assertEquals(6,pinned.select(all).size)
                assertTrue(local.requests.isEmpty())
                val ids=mutableListOf<String>()
                Catalog.federated(c,(one.toList()+two.toList()).map {all.byId.getValue(it)},"远山") {s,r,x->
                    assertNull(x);assertEquals("远山来信",r!!.items.single().title);ids.add(s.id)
                }
                assertEquals(6,ids.distinct().size)
                assertEquals(6,local.requests.count {it=="/find"})
                store.delete(a)
                assertTrue(pinned.stale(SourceIndex(Sources.list(c),c)))
                assertTrue(Sources.list(c).map {it.id}.containsAll(one))
            } finally {memory.pinned=before}
        }
    }

    @Test fun previewFiltersUseWholeGroupNamesAndKeepLocalSourceIds():Unit=runBlocking {
        val a=RuleSub(id=54321L,name="出行",url="https://walk.invalid/list")
        val first=fixtureBook("https://island.invalid/","海岛").put("bookSourceGroup","旅行,长篇")
        val second=fixtureBook("https://boat.invalid/","泛舟").put("bookSourceGroup","旅行随笔")
        val third=fixtureBook("https://quiet.invalid/","山谷").put("bookSourceGroup","")
        val legacy=ReadingSource(JSONObject(first.toString()).put("pulseId",digest("old-id")))
        Sources.change(c,listOf(legacy))
        store.insert(a)
        val doc=RuleLinks.read(c,JSONArray(listOf(first,second,third,second)).toString())
        val plan=RuleImport.preview(c,a,doc)
        assertEquals(1,plan.groups["旅行"])
        assertEquals(1,plan.ungrouped)
        val island=plan.filter("island",RuleStatus.EXISTING,"旅行",null)
        assertEquals(1,island.rows.size)
        assertTrue(plan.filter("",RuleStatus.NEW,"旅行",null).rows.isEmpty())
        assertEquals("山谷",plan.filter("",null,"",plan.selected).rows.single().item.name)
        assertTrue(plan.filter("",null,"旅行",plan.selected).rows.isEmpty())
        assertEquals(setOf(legacy.id),plan.importedIds(island.ids))
        assertEquals(1,RuleImport.apply(c,plan,island.ids,KeepOptions()))
        val next=RuleImport.preview(c,a,doc)
        val boat=next.filter("",null,"旅行随笔",null)
        assertEquals(1,RuleImport.apply(c,next,boat.ids,KeepOptions()))
        val index=SourceIndex(Sources.list(c),c)
        val thisTime=SearchScope(sites=next.importedIds(boat.ids))
        assertEquals(setOf(ReadingSource(second).id),thisTime.select(index))
        assertEquals(thisTime.select(index)+legacy.id,SearchScope.from(a).select(index))
        assertEquals(setOf(legacy.id),SearchScope(groups=setOf("旅行","长篇")).select(index))
    }

    @Test fun exactParticipantsBeforeAndAfterIsolatedScriptGrant():Unit=runBlocking {
        ShelfFixture().use { local->
            fun src(i:Int,change:JSONObject.()->Unit={})=ReadingSource(
                fixtureBook(local.origin+"/rule"+i+"/","第 "+i+" 个").apply(change))
            val dynamic=src(5){put("searchUrl","@js:'/find?q='+encodeURIComponent(key)")}
            val batch=listOf(src(1),src(2),src(3){remove("ruleToc")},
                src(4){put("ruleContent",JSONObject().put("content","article@text@js:result"))},
                dynamic,src(6){put("enabled",false)},src(7){remove("searchUrl");put("exploreUrl","读书::/find")})
            val counts=batch.groupingBy {it.participation(c)}.eachCount()
            assertEquals(mapOf(Participation.READY to 4,Participation.OFF to 1,Participation.DISCOVER to 1,Participation.ASK to 1),counts)
            suspend fun verify(n:Int){
                val used=mutableSetOf<String>()
                local.requests.clear()
                Catalog.federated(c,batch,"旅行"){s,r,x->
                    assertNull(x)
                    assertTrue(r!!.items.isNotEmpty())
                    used.add(s.id)
                }
                assertEquals(batch.take(n).map {it.id}.toSet(),used)
                assertEquals(n,local.requests.size)
                assertTrue(local.requests.all {it=="/find"})
            }
            verify(4)
            try {
                RuleAccess.save(c,dynamic,true,emptySet())
                assertFalse(RuleAccess.granted(c,batch[3]))
                verify(5)
            }finally {RuleAccess.revoke(c,dynamic.id)}
        }
    }

    @Test fun twoSubscriptionsOneSourceChoicesRollbackAndOldMembership():Unit=runBlocking {
        val a=RuleSub(id=51001L,name="清泉",url="https://first.invalid/list")
        val b=RuleSub(id=51002L,name="晚山",url="https://second.invalid/list")
        store.insert(a,b)
        val item=fixtureBook("https://example.invalid/","原名",1)
        suspend fun plan(sub:RuleSub) = RuleImport.preview(c,sub,RuleLinks.read(c,item.toString()))
        val first=plan(a)
        val id=first.selected.single()
        RuleImport.apply(c,first,setOf(id),KeepOptions())
        store.edit { it.getJSONObject("sync-"+a.id).remove("members") }
        assertEquals(setOf(id),SearchScope.from(a).select(SourceIndex(Sources.list(c),c)))
        item.put("bookSourceName","新名").put("lastUpdateTime",2)
        val second=plan(b)
        assertEquals(setOf(id),second.conflicts)
        RuleImport.apply(c,second,setOf(id),KeepOptions(keepName=false))
        assertEquals("原名",Sources.list(c).single { it.id==id }.name)
        val all=SourceIndex(Sources.list(c),c)
        val both=SearchScope(batches=setOf(a.id,b.id))
        assertEquals(setOf(id),both.select(all))
        assertEquals(setOf(id),SearchScope.from(a).select(all))
        assertEquals(setOf(id),SearchScope.from(b).select(all))
        val memory=SearchMemory(c)
        val prior=memory.pinned
        try {
            memory.pinned=SearchScope(groups=setOf("小说","旅行"))
            val selected=requireNotNull(SearchMemory(c).pinned)
            assertTrue(id in selected.select(all))
            assertFalse(Catalog.guten.id in selected.select(all))
            assertTrue(selected.stale(SourceIndex()))
        } finally {memory.pinned=prior}
        val change=plan(b).apply { takeOver=true }
        RuleImport.apply(c,change,setOf(id),KeepOptions(keepName=false))
        assertEquals("新名",Sources.list(c).single { it.id==id }.name)
        assertEquals(1,RuleImport.rollback(c,b))
        assertEquals("原名",Sources.list(c).single { it.id==id }.name)
        store.delete(a)
        val after=SourceIndex(Sources.list(c),c)
        assertTrue(both.stale(after))
        assertEquals(setOf(id),SearchScope.from(b).select(after))
        store.delete(b)
        assertTrue(Sources.list(c).any { it.id==id })
    }

    @Test fun sourcesAndLocalToggleWithoutRequeryAndDoNotAcceptLatePages():Unit=runBlocking {
        val one=ReadingSource(fixtureBook("https://demo.invalid/","山色"))
        val two=ReadingSource(fixtureBook("https://demo2.invalid/","海天"))
        val incoming=AcrossLibraries()
        incoming.sent="旧关键词"
        incoming.terms=incoming.sent
        val entered=CompletableDeferred<Unit>()
        val late=CompletableDeferred<Unit>()
        incoming.fetch(c,this,listOf(SearchPage(one))) {_,_,_,_->
            entered.complete(Unit)
            withContext(NonCancellable){late.await()}
            Listing(listOf(ShelfHit("不应出现",url="/old")))
        }
        val previous=requireNotNull(incoming.running)
        entered.await()
        incoming.home()
        incoming.sent="新词";incoming.terms="新词"
        val requests=java.util.concurrent.ConcurrentLinkedQueue<String>()
        val load:suspend (ReadingSource,String,String,Int)->Listing={s,q,_,n->
            requests.add(s.name+"-"+n)
            if(s.id==two.id && requests.count {it=="海天-1"}==1)error("模拟单站错误")
            Listing(listOf(ShelfHit(q+"第"+n+"部",author="青河",url="/n"+n)),next=if(n==1)"page" else "")
        }
        incoming.fetch(c,this,listOf(SearchPage(one),SearchPage(two)),load)
        incoming.running?.join()
        late.complete(Unit);previous.join()
        assertEquals(1,incoming.works.results("新词",false).size)
        assertEquals("新词第1部",incoming.works.results("新词",false).first().editions.first().hit.title)
        val failed=incoming.pages.values.filter {it.problem.isNotBlank()}
        assertEquals(listOf(two.id),failed.map {it.site.id})
        incoming.fetch(c,this,failed,load);incoming.running?.join()
        assertEquals(2,incoming.works.results("新词",false).single().editions.size)
        incoming.fetch(c,this,incoming.pages.values.filter {it.hasNext},load);incoming.running?.join()
        assertEquals(1,requests.count {it=="山色-1"})
        assertEquals(2,requests.count {it=="海天-1"})
        assertEquals(5,requests.size)
        assertTrue(incoming.pages.values.all {it.number==2 && !it.hasNext})
        val old=incoming.scroll
        incoming.shelf();incoming.localTerm="仅查本机"
        incoming.sources(false)
        assertEquals("新词",incoming.sent)
        assertSame(old,incoming.scroll)
        assertEquals(2,incoming.works.results("新词",false).size)
        incoming.shelf();incoming.localTerm="带回书源"
        incoming.sources(true)
        assertEquals("",incoming.sent)
        assertEquals("带回书源",incoming.terms)
        assertEquals(5,requests.size)
    }

    @Test fun multiPageRankingDedupAndHistory() {
        val s=ReadingSource(fixtureBook("https://novel.invalid/","书房"))
        val html=buildString {
            repeat(365) { append("<div class='book'><a href='/"+it+"'>山"+it+"</a><i>青河</i></div>") }
        }
        val hits=WebRules.searchResults(DocumentPage(s.url,html),s)
        assertEquals(365,hits.size)
        val p=SearchPage(s).append(Listing(hits.take(350),"page"),10)
        val q=p.append(Listing(hits.drop(340),"page"),20)
        assertEquals(365,q.listing!!.items.size)
        assertFalse(q.append(Listing(hits,"page"),10).hasNext)
        val works=WorkIndex()
        repeat(3) { i ->
            val site=ReadingSource(fixtureBook("https://n"+i+".invalid/","源"+i))
            works.add(site,listOf(hits.first(),hits.first(),hits.last().copy(author="")))
        }
        works.add(s,listOf(hits.first().copy(author="谷雨")))
        assertEquals(5,works.results("山",false).size)
        assertEquals(2,works.results("山0",true).size)
        assertEquals(3,works.results("青河",true).single().editions.size)
        val memory=SearchMemory(c)
        val before=memory.recent
        val enabled=memory.rememberTerms
        try {
            memory.recent=emptyList()
            memory.rememberTerms=true
            memory.record("第一本")
            memory.record("第二本")
            memory.record("第一本")
            memory.rememberTerms=false
            memory.record("隐私")
            assertEquals(listOf("第一本","第二本"),memory.recent)
        } finally { memory.recent=before;memory.rememberTerms=enabled }
    }

    @Test fun scriptConsentIsPerRevisionAndAnIsolateCanTimeOut():Unit = runBlocking {
        val site=ReadingSource(fixtureBook("https://script.example/","脚本书屋")
            .put("searchUrl","@js:'/find?q='+encodeURIComponent(key)")
            .put("ruleContent",JSONObject().put("content","article p@text@js:result.replace('海','山')")))
        assertTrue(site.needsScript)
        assertFalse(SourceIndex(listOf(site),c).canRun(site))
        val page=DocumentPage(site.url,"<article><p>海上明月</p></article>")
        suspend fun parse(s:ReadingSource)=RuleScript.use(c,s,page.url) { js -> WebRules.segment(page,s,js).body }
        assertTrue(runCatching { parse(site) }.isFailure)
        try {
            RuleAccess.save(c,site,true,emptySet())
            assertTrue(SourceIndex(listOf(site),c).canRun(site))
            assertEquals("山上明月",parse(site))
            val renamed=site.modified { put("bookSourceGroup","书单") }
            assertTrue(RuleAccess.granted(c,renamed))
            val changed=site.modified { put("ruleContent",JSONObject().put("content","@js:'其他'")) }
            assertFalse(RuleAccess.granted(c,changed))
            assertTrue(runCatching { parse(changed) }.isFailure)
            assertEquals("undefined/undefined/undefined/undefined", RuleScript.use(c,site,page.url) { js ->
                js!!.run("[typeof fetch,typeof document,typeof java.ajax,typeof Android].join('/')","")
            })
            val id=digest("变量测试")
            try {
                val hints=RuleValues("""{"language":"zh","edition":"1"}""","""{"edition":"2"}""")
                RuleVariables.save(c,site,id,hints)
                assertEquals(hints,RuleVariables.load(c,renamed,id))
                assertEquals(RuleValues(),RuleVariables.load(c,changed,id))
                assertEquals("zh/2/1/ok",RuleScript.use(c,site,page.url,bookId=id) { js->
                    js!!.run("java.put('mark','ok')","")
                    js.run("[java.get('language'),java.get('edition'),source.getVariable('edition'),book.getVariable('mark')].join('/')","")
                })
                assertEquals("1/",RuleScript.use(c,site,page.url,bookId=digest("另一本")) { js ->
                    js!!.run("java.get('edition')+'/'+java.get('mark')","")
                })
                RuleVariables.removed(c,id)
                assertEquals(hints.copy(book=""),RuleVariables.load(c,site,id))
            }finally { RuleVariables.forget(c,site.id) }
            val time=android.os.SystemClock.elapsedRealtime()
            val timeout=runCatching {
                RuleScript.use(c,site,page.url) { it!!.run("while(true){}","") }
            }.exceptionOrNull()
            assertTrue(timeout?.message.orEmpty().contains("超时"))
            assertTrue(android.os.SystemClock.elapsedRealtime()-time < 10_000)
            assertEquals("山上明月",parse(site))
        } finally { RuleAccess.revoke(c,site.id) }
        assertFalse(RuleAccess.granted(c,site))
    }

    @Test fun disablingReadingDropsTheScriptProcessAndKeepsTheSavedChoice(): Unit = runBlocking {
        val engine = (c.applicationContext as LitzApplication).ruleEngine
        val site = ReadingSource(fixtureBook("https://idle.example/", "空闲测试")
            .put("searchUrl", "@js:'/search'"))
        suspend fun applyRule() = RuleScript.use(c, site, site.url) { it!!.run("result.trim()", " 测试 ") }
        try {
            RuleAccess.save(c,site,true, emptySet())
            assertEquals("测试",applyRule())
            assertTrue(engine.connected())
            Part.READER.change(c,false)
            assertFalse(engine.connected())
            assertTrue(runCatching { applyRule() }.isFailure)
            assertFalse(engine.connected())
            Part.READER.change(c,true)
            assertTrue(RuleAccess.granted(c,site))
            assertEquals("测试",applyRule())
        } finally {
            if (!Part.READER.enabled(c)) Part.READER.change(c,true)
            RuleAccess.revoke(c,site.id)
        }
    }

    @Test fun approvedRulesDriveSearchTocAndTextWithoutJavaBridge():Unit = runBlocking {
        ShelfFixture().use { local ->
            val site=ReadingSource(fixtureBook(local.origin+"/","试验")
                .put("searchUrl","@js:'/find?q='+encodeURIComponent(key)+'&page='+page")
                .put("ruleSearch",JSONObject().put("bookList",".book")
                    .put("name","a@text<js>result + '·集'</js>").put("bookUrl","a@href"))
                .put("ruleToc",JSONObject().put("chapterList","@css:#toc a")
                    .put("chapterName","text@js:result.trim()").put("chapterUrl","href"))
                .put("ruleContent",JSONObject().put("content","article p@text@js:result.replace('初夏','仲夏')")))
            try {
                RuleAccess.save(c,site,true,emptySet())
                val hit=WebRules.search(c,site,"山风",1,"").items.single()
                assertEquals("远山来信·集",hit.title)
                val toc=WebRules.chapters(c,site,hit.url)
                assertEquals("第一章 初夏",toc.first().name)
                assertEquals("仲夏的风从山谷穿过。",WebRules.read(c,site,toc.first(),emptySet()).body)
            } finally { RuleAccess.revoke(c,site.id) }
        }
    }

    @Test fun additionalCleartextPermissionMatchesOneOriginAndRuleRevision() {
        val site=ReadingSource(fixtureBook("https://pages.example/","云中"))
        val extra="http://stories.example:8080"
        assertTrue(runCatching { RuleAccess.check(c,site,extra+"/one") }.exceptionOrNull() is ExtraOrigin)
        try {
            RuleAccess.save(c,site,false,setOf(extra))
            assertTrue(RuleAccess.check(c,site,extra+"/two"))
            assertFalse(CatalogAccess.allowed(site,extra+"/two"))
            assertTrue(runCatching { RuleAccess.check(c,site,"http://stories.example/two") }.isFailure)
            assertTrue(runCatching { RuleAccess.check(c,site,"file:///bad") }.isFailure)
            assertTrue(runCatching { RuleAccess.check(c,site,"http://other.example/") }.isFailure)
            assertTrue(runCatching { RuleAccess.publicDns.lookup("127.0.0.1") }.isFailure)
            assertNull(RuleAccess.address("http://nickname@stories.example"))
            val changed=site.modified { put("searchUrl","/other") }
            assertTrue(RuleAccess.extras(c,changed).isEmpty())
        } finally { RuleAccess.revoke(c,site.id) }
    }

    @Test fun arbitraryJsonCountsWithoutTestingHosts():Unit = runBlocking {
        val raw = JSONArray()
            .put(fixtureBook("https://alpha.example/","甲",1))
            .put(fixtureBook("https://alpha.example/","新甲",2))
            .put(fixtureBook("https://beta.example/","乙"))
            .put(ReadingSource.opds("丙","https://books.example/catalog").raw)
            .put(JSONObject().put("name","其他").put("pattern","x"))
            .put(JSONObject.NULL)
        val doc = RuleLinks.read(c,raw.toString()) { _,_ -> error("本地预览不应请求任何网站") }
        assertEquals(6,doc.rawCount)
        assertEquals(1,doc.duplicates)
        assertEquals(2,doc.excluded)
        assertEquals(3,doc.items.size)
        assertEquals("新甲",doc.items.first().name)
        assertEquals("opds",doc.items.last().site?.mode)
        assertEquals(2f/3f,doc.fraction(2),0.001f)
        assertEquals(0f,doc.fraction(0),0.0f)
    }

    @Test fun shelfProjectionMultipleGroupsPrivacyAndOrdering() {
        val id=digest("shelf-5.1-projection")
        val book=Volume(id,"卷八","冬野","连载",2L,List(12){Leaf("第"+it+"章","c"+it)})
        val prefs=ReaderStore.prefs(c)
        val oldNames=ShelfFolders.names(c)
        val styles=listOf("长篇","通勤","改名")
        try {
            prefs.edit().putString(id+"shelf","长篇").putInt(id+"page",7).putLong(id+"opened",1L)
                .putInt(id+"new",2).apply()
            ShelfFolders.snapshotLegacy(c)
            ShelfFolders.snapshotLegacy(c)
            fun current()=ReaderStore.progress(c,book)
            assertEquals(listOf("长篇"),current().groups)
            assertEquals(4,current().unread)
            assertEquals(2,current().newChapters)
            ShelfFolders.assign(c,listOf(book),"通勤",Membership.ADD)
            assertEquals(listOf("长篇","通勤"),current().groups)
            ShelfFolders.move(c,listOf(current()),"改名","长篇")
            assertEquals(listOf("改名","通勤"),current().groups)
            ShelfFolders.customize(c,"改名",FolderStyle(watch=false))
            assertEquals(1,ShelfLogic.auto(c,listOf(current(),current())).size)
            ShelfFolders.assign(c,listOf(current()),"通勤",Membership.REMOVE)
            assertEquals(listOf("改名"),current().groups)
            assertTrue(ShelfLogic.auto(c,listOf(current())).isEmpty())
            assertEquals(7,current().page)
            PrivateShelf.open()
            ShelfFolders.privateGroup(c,"改名",true)
            assertTrue(current().secret && ShelfFolders.hidden(c,id))
            assertFalse("改名" in ShelfFolders.list(c,listOf(current())))
            assertFalse(ShelfFolders.transfer(c).toString().contains("改名"))
            ShelfFolders.privateGroup(c,"改名",false)
            val other=book.copy(id=digest("order2"),updatedAt=100)
            assertEquals(other.id,ShelfLogic.order(listOf(current(),other),"全部",6,false,FolderStyle()).first().id)
            assertEquals(id,ShelfLogic.order(listOf(current(),other),"全部",5,false,FolderStyle()).first().id)
            ShelfFolders.flags(c,listOf(current()),"pinned",true)
        assertEquals(id,ShelfLogic.order(listOf(current(),other),"全部",6,false,FolderStyle()).first().id)
        assertEquals(other.id,ShelfLogic.order(listOf(current(),other),"全部",8,false,
            FolderStyle(ids=listOf(other.id,id))).first().id)
        assertEquals(21,ShelfLogic.range(List(1000){it.toString()},9,29).size)
        } finally {
            if("改名" in ShelfFolders.confidential(c)) ShelfFolders.privateGroup(c,"改名",false)
            PrivateShelf.lock()
            ShelfFolders.save(c,oldNames)
            val editor=prefs.edit()
            prefs.all.keys.filter {it.startsWith(id)}.forEach {editor.remove(it)}
            styles.forEach {editor.remove("group_v2_"+digest(it))}
            editor.apply()
        }
    }

    @Test fun shelfFiltersAndSelectionKeepOtherQueriesAndTheLegacyPrimaryGroup() {
        val base=Volume(digest("reading-filter"),"海岸","青禾","连载",1L,listOf(Leaf("海风","a"),Leaf("雨","b")))
        val rows=List(1000) { i->
            base.copy(id=digest("reading-filter-"+i),title="海岸 "+i,opened=if(i%2==0)1L else 0L,
                sourceName=if(i%5==0)"南岛书房" else "林中",favorite=i%3==0,
                tags=if(i%2==0)"旅行、短篇，雨夜" else "短篇集")
        }
        val filter=ShelfFilter("在读","连载","收藏","短篇","南岛书房")
        val visible=ShelfLogic.search(rows,"青禾",filter)
        assertEquals((0 until 1000 step 30).map {rows[it].id},visible.map {it.id})
        assertEquals(500,ShelfLogic.search(rows,"",ShelfFilter(tag="短篇")).size)
        val start=listOf(rows[1].id,rows[0].id)
        val ids=visible.map {it.id}
        assertEquals(listOf(rows[1].id)+ids,ShelfLogic.selectVisible(start,ids))
        assertEquals(listOf(rows[1].id)+ids.drop(1),ShelfLogic.selectVisible(start,ids,true))
        val selected=rows.take(2)
        val before=ShelfFolders.names(c)
        val prefs=ReaderStore.prefs(c)
        val hidden="封存的组"
        try {
            val id=rows[0].id
            prefs.edit().putString(id+"shelf","原分组").putInt(id+"page",1).putInt(id+"offset",37)
                .putString(id+"location","anchor").putInt(id+"percent",63).apply()
            ShelfFolders.assign(c,selected,listOf("海边","旅行","海边"),Membership.ADD)
            assertEquals("原分组",prefs.getString(id+"shelf",""))
            assertEquals(listOf("原分组","海边","旅行"),ShelfFolders.groups(prefs,id))
            ShelfFolders.assign(c,selected,listOf("旅行","原分组"),Membership.REMOVE)
            assertEquals(listOf("海边"),ShelfFolders.groups(prefs,id))
            ShelfFolders.assign(c,selected,listOf("通勤","推荐"),Membership.MOVE)
            assertEquals(listOf("通勤","推荐"),ShelfFolders.groups(prefs,rows[1].id))
            PrivateShelf.open()
            ShelfFolders.privateGroup(c,hidden,true)
            ShelfFolders.assign(c,listOf(rows[1]),hidden,Membership.ADD)
            PrivateShelf.lock()
            assertTrue(runCatching {ShelfFolders.assign(c,selected,listOf("替换"),Membership.MOVE)}.isFailure)
            assertTrue(runCatching {ShelfFolders.assign(c,listOf(rows[0]),hidden,Membership.ADD)}.isFailure)
            assertEquals(listOf("通勤","推荐"),ShelfFolders.groups(prefs,id))
            assertTrue(ShelfFolders.isPrivate(c,rows[1].id))
            val progress=ReaderStore.progress(c,rows[0])
            assertEquals(1,progress.page)
            assertEquals(37,progress.offset)
            assertEquals("anchor",progress.location)
            assertEquals(63,progress.percent)
        } finally {
            PrivateShelf.open()
            ShelfFolders.privateGroup(c,hidden,false)
            PrivateShelf.lock()
            val e=prefs.edit()
            prefs.all.keys.filter {key->selected.any {key.startsWith(it.id)}}.forEach {e.remove(it)}
            e.apply()
            ShelfFolders.save(c,before)
        }
    }

    @Test fun emptyFoldersAndMovesPreserveProgressAndStars():Unit = runBlocking {
        val before=ShelfFolders.names(c)
        val v=Volume(digest("shelf-only"),"练习","作者","TXT",1L,listOf(Leaf("卷一","a")))
        val p=ReaderStore.prefs(c)
        try {
            p.edit().putBoolean(v.id+"favorite",true).putInt(v.id+"percent",47).apply()
            ShelfFolders.move(c,emptyList(),"待整理")
            assertTrue("待整理" in ShelfFolders.list(c,emptyList()))
            ShelfFolders.move(c,listOf(v),"待整理")
            assertEquals("待整理",ReaderStore.progress(c,v).shelf)
            ShelfFolders.move(c,listOf(ReaderStore.progress(c,v)),"短篇","待整理")
            assertFalse("待整理" in ShelfFolders.names(c))
            ShelfFolders.move(c,listOf(ReaderStore.progress(c,v)),"","短篇")
            val after=ReaderStore.progress(c,v)
            assertTrue(after.favorite)
            assertEquals("",after.shelf)
            assertEquals(47,p.getInt(v.id+"percent",0))
        } finally {
            p.edit().remove(v.id+"shelf").remove(v.id+"favorite").remove(v.id+"percent").apply()
            ShelfFolders.save(c,before)
        }
    }

    @Test fun davStaysUnderTheSelectedRootAndNeverReusesCredentialsOnEdit() {
        val profile=DavLibrary("书库","https://dav.example/library","reader","fixture-secret")
        val request=profile.listRequest(profile.base)
        assertEquals("1",request.header("Depth"))
        assertEquals("PROPFIND",request.method)
        assertNotNull(request.header("Authorization"))
        assertFalse(request.url.toString().contains("reader"))
        fun item(href:String,folder:Boolean=false)=
            "<D:response><D:href>"+href+"</D:href><D:propstat><D:prop>"+
                (if(folder)"<D:resourcetype><D:collection/></D:resourcetype>" else "<D:getcontentlength>2345</D:getcontentlength>")+
                "</D:prop></D:propstat></D:response>"
        val xml="""<D:multistatus xmlns:D="DAV:">"""+item("/library/",true)+item("/library/notes",true)+
            item("/library/a%20b.epub")+item("/library/info.bin")+item("/other/c.txt")+
            item("/library/escape%2Fetc.txt")+item("https://other.example/library/a.txt")+
            item("/library/notes/nested.txt")+"</D:multistatus>"
        val rows=profile.parse(profile.base,xml)
        assertEquals(listOf("notes","a b.epub"),rows.map {it.name})
        assertEquals(2345L,rows.last().bytes)
        assertTrue(rows.first().url.toString().endsWith("notes/"))
        assertTrue(runCatching {profile.parse(profile.base,"<!DOCTYPE html>"+xml)}.isFailure)
        assertTrue(runCatching {profile.edit("测试","https://other.example/","reader","",true)}.isFailure)
        assertTrue(runCatching {DavLibrary("测试","http://example.org/","reader","pass")}.isFailure)
        assertTrue(runCatching {profile.listRequest(profile.base.resolve("../")!!)}.isFailure)
        val file=File.createTempFile("dav-",".txt",c.cacheDir)
        try {
            file.writeText("sample")
            assertTrue(runCatching {profile.writeRequest(profile.base,"../book.txt",file)}.isFailure)
            assertEquals("*",profile.writeRequest(profile.base,"book.txt",file).header("If-None-Match"))
            DavLibrary.store(c,profile)
            assertTrue(DavLibrary.saved(c).single {it.id==profile.id}.protected)
            assertFalse(File(c.noBackupFilesDir,"litz-private-dav-libraries.bin").readBytes().decodeToString().contains("fixture-secret"))
        }finally {file.delete();DavLibrary.store(c,profile,true)}
    }

    @Test fun cacheResumesOnlyMissingChaptersAndNeverErasesNotes():Unit=runBlocking {
        val site=ReadingSource(fixtureBook("https://fixture.invalid/","离线测试"))
        Sources.change(c,listOf(site))
        val hit=ShelfHit("冬夜","文飞",site.url+"book")
        val list=List(3){WebChapter("章节 "+it,site.url+it)}
        val v=Serials.add(c,site,hit,list,1,startReading=false)
        try {
            val mark=Jot(Pointer(1,offset=4),"测试","保留笔记",bookmark=true)
            Notebook.save(c,v,listOf(mark))
            assertEquals(1,ChapterCache.range(c,v,null,null,false).request.start)
            val range=ChapterCache.range(c,v,0,3,false)
            assertTrue(range.estimate>0)
            assertEquals(0,range.cached)
            ChapterCache.enqueue(c,listOf(range.request),schedule=false)
            val calls=mutableListOf<String>()
            ChapterCache.drain(c,false){_,ch,_->
                calls+=ch.name
                if(calls.size==2)error("可恢复中断")
                Segment("缓存正文",emptyList(),"")
            }
            assertEquals(1,ChapterCache.range(c,v,0,3,false).cached)
            val skipped=findText(c,v,v.pages.indices,"无匹配",false){error("没有匹配文本")}
            assertEquals(ScanSummary(1,2,0,0),skipped)
            assertTrue(skipped.label().contains("2 节未缓存"))
            val failed=ChapterCache.list(c).single {it.id==v.id}
            assertEquals(CacheState.FAILED,failed.state)
            assertEquals(failed,CacheEntry.read(failed.json()))
            ChapterCache.enqueue(c,listOf(range.request),schedule=false)
            ChapterCache.pauseAll(c)
            ChapterCache.drain(c,false){_,_,_->error("不应触发下载")}
            assertEquals(CacheState.PAUSED,ChapterCache.list(c).first {it.id==v.id}.state)
            ChapterCache.enqueue(c,listOf(range.request),schedule=false)
            ChapterCache.drain(c,false){_,ch,_->
                calls+=ch.name
                Segment("正文 "+ch.name,emptyList(),"")
            }
            assertEquals(listOf("章节 0","章节 1","章节 1","章节 2"),calls)
            assertEquals(3,ChapterCache.range(c,v,0,3,false).cached)
            assertEquals(CacheState.COMPLETE,ChapterCache.list(c).first {it.id==v.id}.state)
            val options=BookOutputOptions(BookOutput.TEXT,2,3,"GB18030",false)
            val row=ReadingExport.plan(c,listOf(v),options).single()
            val plain=ReadingExport.stage(c,row,options)
            try {
                val out=plain.readText(java.nio.charset.Charset.forName("GB18030"))
                assertEquals("正文 章节 1\n\n正文 章节 2\n\n",out)
                assertFalse(out.contains("缓存正文"))
                assertEquals("冬夜.txt",row.name)
            }finally {plain.delete()}
            val epub=options.copy(type=BookOutput.EPUB,headings=true)
            val data=ReadingExport.stage(c,ReadingExport.plan(c,listOf(v),epub).single(),epub)
            try {
                java.util.zip.ZipFile(data).use {zip->
                    assertEquals("mimetype",zip.entries().nextElement().name)
                    assertEquals(java.util.zip.ZipEntry.STORED,zip.getEntry("mimetype").method)
                    assertNotNull(zip.getEntry("c2.xhtml"))
                    assertNull(zip.getEntry("c1.xhtml"))
                }
                val imported=EpubLibrary.catalog(c,data,"1".repeat(32),"冬夜",1L)
                assertEquals(2,checkNotNull(imported).pages.size)
            }finally{data.delete()}
            assertEquals(listOf(site.id),ReadingExport.used(c,listOf(v)).map {it.id})
            val projection=ChapterProjection.snapshot(c,v)
            assertEquals(listOf(0,1,2),v.pages.map {projection.getValue(it.src).number})
            assertTrue(projection.values.all {it.cached})
            assertTrue(ChapterProjection.characters(c,v,1)>0)
            ReadingStyle().save(c,v.id)
            val reader=ReadingSession(c,v,this)
            assertTrue(reader.native)
            reader.busy=false
            val original=Pointer(1,"/4/2/1:1",40,"中间章节","原段",1)
            reader.position=original
            val counts=findText(c,v,v.pages.indices,"正文",false){reader.results.addAll(it)}
            assertEquals(3,counts.hits)
            reader.openResult(reader.results.first())
            suspend fun reached(section:Int) {
                val move=kotlinx.coroutines.withTimeout(5000){reader.moves.receive()} as NativeMove.To
                reader.position=move.point
                assertEquals(section,move.point.section)
            }
            reached(0)
            reader.stepResult(1);reached(1)
            reader.stepResult(1);reached(2)
            reader.stepResult(-1);reached(1)
            reader.finishResults(true);reached(1)
            assertEquals(original,reader.position)
            assertFalse(reader.browsingResults)
            val update=ChapterCache.range(c,v,1,2,false).request.copy(mode=CacheMode.REFRESH)
            ChapterCache.enqueue(c,listOf(update),schedule=false)
            ChapterCache.drain(c,false){_,_,_->error("断线")}
            assertTrue(ChapterText.read(c,v,1).body.contains("正文 章节 1"))
            ChapterCache.enqueue(c,listOf(update),schedule=false)
            ChapterCache.drain(c,false){_,ch,_->
                assertEquals("章节 1",ch.name);Segment("重取正文",emptyList(),"")
            }
            assertTrue(ChapterText.read(c,v,1).body.contains("重取正文"))
            assertTrue(ChapterText.read(c,v,2).body.contains("正文 章节 2"))
            assertTrue(ChapterCache.clear(c,listOf(v))>0)
            assertTrue(ReadingExport.plan(c,listOf(v),options).single().problem.isNotEmpty())
            assertTrue(ChapterCache.list(c).none {it.id==v.id})
            assertEquals(0,ChapterCache.range(c,v,0,3,false).cached)
            assertEquals(3,ReaderStore.load(c,v.id).pages.size)
            assertEquals("保留笔记",Notebook.all(c,v).single().note)
            assertEquals(1,ReaderStore.load(c,v.id).page)
        }finally{ReaderStore.remove(c,v)}
    }

    @Test fun sourceRatingsRespectAuthorAndSavedOrderWithoutChangingRules() {
        val sites=List(4){ i->ReadingSource(fixtureBook("https://rate$i.invalid/","评分 "+i)) }
        val saved=SourceRatings.read(c)
        val hit=ShelfHit("纸船","林晓","https://novel.invalid/title")
        val book=Volume(digest("paper-boat"),hit.title,hit.author,"连载",1L,listOf(Leaf("上卷","one")))
        val old=OriginalWork(book,book.title,book.author,"first","",listOf("上卷"),0,0,"","",false)
        val order=sites.mapIndexed { i,s -> s.id to i }.toMap()
        val choices=sites.map { SearchEdition(it,hit) }
        val incomplete=SearchEdition(sites.last(),hit.copy(author=""))
        val original=Sources.change(c,sites)
        val revision=Sources.revision.value
        try {
            SourceRatings.set(c,sites[0].id,-1)
            SourceRatings.set(c,sites[3].id,1)
            val scores=SourceRatings.read(c)
            assertEquals(listOf(choices[3],choices[1],choices[2],choices[0],incomplete),
                (choices+incomplete).reversed().sortedWith(SourceRatings.rank(old,order,scores)))
            assertFalse(old.compatible(SearchEdition(sites.last(),hit.copy(author="另一位作者"))))
            assertEquals(1,scores[sites[3].modified {put("bookSourceName","改名")}.id])
            SourceRatings.set(c,sites[0].id,1)
            assertEquals(1,SourceRatings.read(c)[sites[0].id])
            sites.forEach {SourceRatings.set(c,it.id,0)}
            assertEquals(choices,choices.reversed().sortedWith(SourceRatings.rank(old,order,SourceRatings.read(c))))
            assertEquals(revision,Sources.revision.value)
            assertEquals(original,Sources.list(c))
            assertTrue(Sources.list(c).take(4).all {it.enabled})
        } finally {sites.forEach {SourceRatings.set(c,it.id,saved[it.id] ?: 0)}}
    }

    @Test fun repeatedFailuresDeferOnlyTheBrokenRuleAndRecoverAfterAManualSuccess() {
        val a=ReadingSource(fixtureBook("https://garden.invalid/","庭院"))
        val b=ReadingSource(fixtureBook("https://field.invalid/","原野"))
        var now=100L
        val health=EditionHealth {now}
        val feeds=listOf(a,b)
        val failure=SearchPage(a,problem=Outcome.SLOW.display)
        repeat(3){health.report(SearchPage(a,problem=Outcome.ACCESS.display))}
        assertEquals(feeds,health.order(feeds).first)
        health.report(failure)
        assertEquals(listOf(b,a),health.order(feeds).first)
        health.report(failure)
        assertEquals(listOf(a),health.order(feeds).second)
        val revised=a.modified {put("searchUrl","/fixed?q={{key}}")}
        assertEquals(listOf(revised,b),health.order(listOf(revised,b)).first)
        now+=60_001
        assertTrue(health.order(feeds).second.isEmpty())
        health.report(failure)
        assertEquals(listOf(b),health.order(feeds).first)
        health.report(SearchPage(a))
        assertEquals(feeds,health.order(feeds).first)
    }

    @Test fun editionLookupScopesResultsAndRejectsLateProgressOrAConflictingAuthor():Unit=runBlocking {
        ShelfFixture().use {local->
            val a=ReadingSource(fixtureBook(local.origin+"/","初本"))
            val b=ReadingSource(fixtureBook(local.origin+"/new/","校订本").put("searchUrl","/alternates?q={{key}}"))
            val locked=ReadingSource(fixtureBook(local.origin+"/script/","未授权").put("searchUrl","@js:ignored"))
            Sources.change(c,listOf(a,b,locked))
            val hit=Catalog.find(c,a,"远山").items.single()
            val book=Serials.add(c,a,hit,WebRules.chapters(c,a,hit.url),1)
            val search=EditionLookup(c,this,book.id)
            val before=Editions.spacing(c)
            val hasSpacing=ReaderStore.prefs(c).contains("edition-spacing-ms")
            try {
                val chapter=ChapterText.read(c,book,1)
                val at=chapter.body.indexOf("藏着")
                assertTrue(at>0)
                ReaderStore.rememberAt(c,book,1,location=chapter.cfi(at),percent=71)
                val old=Editions.details(c,ReaderStore.load(c,book.id))
                assertFalse(locked in Editions.available(c,old))
                assertFalse(old.compatible(SearchEdition(b,hit.copy(author="不同作者"))))
                assertFalse(old.compatible(SearchEdition(b,hit.copy(title="另一本书"))))
                search.bind(old)
                Editions.setSpacing(c,30000)
                search.find(old,listOf(b,a),old.title,true)
                withTimeout(7000){while(search.completed==0)delay(20)}
                assertTrue(search.running)
                assertEquals(listOf(b.id),search.choices.map {it.site.id})
                val candidate=search.choices.single()
                search.find(old,listOf(a),"新关键词",true)
                withTimeout(7000){while(search.running)delay(20)}
                assertEquals("新关键词",search.searched)
                assertEquals(setOf(a.id),search.pages.keys.toSet())
                assertTrue(search.choices.isEmpty())
                assertFalse(local.requests.contains("/wrong"))
                // Changing the source list must interrupt the 30-second interval immediately,
                // before the queued source receives the original title.
                search.find(old,listOf(b,a),old.title,true)
                withTimeout(7000){while(search.completed==0)delay(20)}
                assertTrue(search.running)
                assertEquals(1,search.choices.size)
                val sent=local.requests.size
                Sources.change(c,listOf(b,a))
                withTimeout(3000){while(search.running)delay(20)}
                assertEquals(sent,local.requests.size)
                assertTrue(search.pages.isEmpty() && search.choices.isEmpty())
                assertTrue(search.notice.contains("重新打开换源"))
                val plan=Editions.preview(c,old,candidate)
                assertEquals(3,plan.suggested)
                val reads=local.requests.size
                ReaderStore.rememberAt(c,book,1,location=chapter.cfi(at+1),percent=72)
                assertTrue(runCatching {Editions.replace(c,plan,3,false)}.isFailure)
                assertEquals(reads,local.requests.size)
                assertEquals(chapter.cfi(at+1),ReaderStore.load(c,book.id).location)
                ReaderStore.rememberAt(c,book,1,location=chapter.cfi(at),percent=71)
                Notebook.save(c,book,listOf(Jot(Pointer(1,chapter.cfi(at,at+2)),"藏着","随记")))
                val changed=Editions.replace(c,plan,3,false)
                val target=ChapterText.read(c,changed,3)
                val newAt=target.body.indexOf("藏着")
                assertTrue(newAt>at)
                assertEquals(target.cfi(newAt),changed.location)
                assertEquals(target.cfi(newAt,newAt+2),Notebook.all(c,changed).single().point.cfi)
                assertEquals(book.id,changed.id)
                val undo=Editions.revert(c,Editions.details(c,changed),false)
                assertEquals(chapter.cfi(at),undo.location)
                assertEquals(71,undo.percent)
            } finally {
                search.clear()
                if(hasSpacing)Editions.setSpacing(c,before)
                else ReaderStore.prefs(c).edit().remove("edition-spacing-ms").apply()
                ReaderStore.remove(c,book)
            }
        }
    }

    @Test fun editionCandidatePagingOffersAll351AndRechecksSourceBeforeFetching():Unit=runBlocking {
        ShelfFixture().use { local->
            val site=ReadingSource(fixtureBook(local.origin+"/","旧书巷").apply {
                put("searchUrl","/versions/{{page}}?q={{key}}")
                getJSONObject("ruleSearch").put("wordCount","b@text")
                put("ruleBookInfo",JSONObject().put("wordCount","b@text").put("intro","p@text"))
            })
            val other=ReadingSource(fixtureBook(local.origin+"/other/","静园"))
            Sources.change(c,listOf(other,site))
            val book=Volume(digest("v352"),"书籍 352","青河","连载",1L,listOf(Leaf("上卷","one")))
            val old=OriginalWork(book,book.title,book.author,other.id,local.origin+"/old",
                listOf("上卷"),0,0,"","",false)
            val all=mutableListOf<SearchEdition>()
            val pages=mutableMapOf<String,SearchPage>()
            repeat(2) {
                Editions.candidates(c,old,listOf(site),previous=pages.toMap()){items,page->
                    assertTrue(page.problem.isBlank())
                    all.addAll(items)
                    pages[site.id]=page
                }
                if(it==0)assertEquals(351,all.size)
            }
            assertEquals(352,all.size)
            assertEquals("351 万字",all[350].hit.words)
            assertEquals(1,all.count {old.matches(it)})
            assertEquals(listOf("/versions/1","/versions/2"),local.requests.toList())
            val profile=WebRules.details(c,site,all.last().hit.url)
            assertEquals("三万字",profile.hit.words)
            assertEquals("雨夜的微光",profile.hit.info)
            val previous=Editions.spacing(c)
            try {
                Editions.setSpacing(c,350)
                assertEquals(350,Editions.spacing(c))
                assertTrue(runCatching {Editions.setSpacing(c,30001)}.isFailure)
            }finally{Editions.setSpacing(c,previous)}
            val revised=site.modified {put("searchUrl","/find?q={{key}}")}
            val changed=Sources.replace(c,site,revised)
            assertEquals(other.id,changed.first().id)
            assertTrue(runCatching {Sources.replace(c,site,site)}.isFailure)
            assertTrue(runCatching {Editions.preview(c,old,all.last())}.isFailure)
            assertEquals(3,local.requests.size)
        }
    }

    @Test fun editionAlignmentInterruptionUndoAndChapterOverlay():Unit=runBlocking {
        assertNull(TocAlignment(listOf("序","结局"),listOf("结局","结局")).target(1))
        assertEquals(3,TocAlignment(listOf("初夏","山风","海面"),listOf("山风","序","初夏","山风","海面")).target(1))
        ShelfFixture().use {f->
            f.extraChapter=true
            val a=ReadingSource(fixtureBook(f.origin+"/","初版"))
            val b=ReadingSource(fixtureBook(f.origin+"/other/","修订版"))
            Sources.change(c,listOf(a,b))
            val hit=WebRules.search(c,a,"远山",1,"").items.single()
            val novel=Serials.add(c,a,hit,WebRules.chapters(c,a,hit.url),1)
            val previousSpacing=Editions.spacing(c)
            val hadSpacing=ReaderStore.prefs(c).contains("edition-spacing-ms")
            try {
                Editions.setSpacing(c,450)
                val page=ChapterText.read(c,novel,1)
                val at=page.body.indexOf("藏着")
                assertTrue(at>0)
                ShelfFolders.move(c,listOf(novel),"新旧")
                ReaderStore.rememberAt(c,novel,1,at)
                Notebook.save(c,novel,listOf(Jot(Pointer(1,offset=at),"藏着","换源笔记",bookmark=true)))
                Notebook.log(c,novel,1,32)
                val old=Editions.details(c,ReaderStore.load(c,novel.id))
                val choice=SearchEdition(b,hit.copy(url=f.origin+"/edition"))
                val plan=Editions.preview(c,old,choice)
                assertTrue(plan.exact)
                assertEquals(3,plan.suggested)
                assertFalse(plan.copy(edition=SearchEdition(b,hit.copy(author="同名异作"))).exact)
                assertTrue(runCatching{Editions.replace(c,plan,0,false)}.isFailure)
                assertEquals(novel.pages,ReaderStore.load(c,novel.id).pages)
                val alt=Editions.replace(c,plan,3,true)
                assertEquals(3,alt.pages.size)
                assertEquals("修订版",Editions.details(c,alt).overrideName)
                assertEquals(b.id,Editions.details(c,alt).chapterSite)
                assertEquals(a.id,Editions.details(c,alt,2).chapterSite)
                assertTrue(ReaderStore.content(c,alt,1).contains("新版本"))
                assertEquals(novel.pages[2],alt.pages[2])
                assertTrue(ReaderStore.content(c,Serials.page(c,alt,2),2).contains("灯塔"))
                val prior=Editions.revert(c,Editions.details(c,alt),true)
                assertFalse(ReaderStore.content(c,prior,1).contains("新版本"))
                val migrated=Editions.replace(c,plan,3,false)
                assertEquals(novel.id,migrated.id)
                assertEquals(novel.id,EditionJournal.resolve(c,Serials.id(b,choice.hit)))
                assertEquals(3,migrated.page)
                assertEquals("新旧",migrated.shelf)
                assertEquals(32L,migrated.seconds)
                assertEquals(3,Notebook.all(c,migrated).single().point.section)
                assertTrue(ChapterText.read(c,migrated,3).body.substring(migrated.offset).startsWith("藏着"))
                val undone=Editions.revert(c,Editions.details(c,migrated),false)
                assertEquals(1,undone.page)
                assertEquals(450,Editions.spacing(c))
                val otherId=Serials.id(b,choice.hit)
                assertEquals(otherId,EditionJournal.resolve(c,otherId))
                assertEquals(novel.pages,undone.pages)
                assertEquals("换源笔记",Notebook.all(c,undone).single().note)
                val draft=Editions.replace(c,plan,3,false)
                val folder=ReaderStore.folder(c,draft.id)
                java.io.File(folder,"previous-edition.json").copyTo(java.io.File(folder,"edition-pending.json"))
                val recovered=ReaderStore.load(c,draft.id)
                assertEquals(prior.pages,recovered.pages)
                assertEquals(1,recovered.page)
                assertEquals("初版",recovered.sourceName)
                assertEquals(450,Editions.spacing(c))
                assertFalse(ReaderStore.prefs(c).contains("edition-"+otherId))
            } finally {
                if(hadSpacing)Editions.setSpacing(c,previousSpacing)
                else ReaderStore.prefs(c).edit().remove("edition-spacing-ms").apply()
                ReaderStore.remove(c,novel)
            }
        }
    }

    @Test fun promoteTrialOnceAndFollowChapterIdentityEvenAfterReordering():Unit=runBlocking {
        ShelfFixture().use {f->
            val site=ReadingSource(fixtureBook(f.origin+"/","山下书房"))
            Sources.change(c,listOf(site))
            val hit=Catalog.find(c,site,"远山").items.single()
            val edition=SearchEdition(site,hit)
            val toc=WebRules.chapters(c,site,hit.url)
            val trial=Serials.trial(c,edition,toc,1)
            val id=Serials.id(site,hit)
            assertFalse(ReaderStore.meta(c,id).exists())
            assertTrue(runCatching {Serials.add(c,site,hit,toc,0,trial=trial)}.isFailure)
            Sources.change(c,listOf(site.modified {put("searchUrl","/changed")}))
            assertTrue(runCatching {Serials.add(c,site,hit,toc,1,trial=trial)}.isFailure)
            assertFalse(ReaderStore.meta(c,id).exists())
            Sources.change(c,listOf(site))
            val book=Serials.add(c,site,hit,toc,1,trial=trial)
            try {
                assertEquals(1,f.requests.count {it=="/two"})
                assertEquals(1,book.page)
                ReaderStore.rememberAt(c,book,page=1,offset=4,location="chapter-anchor",percent=71)
                val repeated=Serials.add(c,site,hit,toc,0)
                assertEquals(1,repeated.page)
                assertEquals(4,repeated.offset)
                val same=Serials.openLinkedChapter(c,repeated,edition,toc.reversed().first())
                assertEquals("chapter-anchor",same.location)
                assertEquals(71,same.percent)
                val missing=WebChapter("新增章",f.origin+"/three")
                assertTrue(runCatching {Serials.openLinkedChapter(c,same,edition,missing)}.isFailure)
                assertEquals(0,f.requests.count {it=="/three"})
                Sources.change(c,emptyList(),setOf(site.id))
                assertTrue(runCatching {Serials.openLinkedChapter(c,same,edition,toc.first())}.isFailure)
                val kept=ReaderStore.load(c,id)
                assertEquals(4,kept.offset)
                assertEquals(71,kept.percent)
                assertTrue(ReaderStore.content(c,kept,1).contains("树梢藏着"))
                Sources.change(c,listOf(site))
                val first=Serials.openLinkedChapter(c,kept,edition,toc.reversed().last())
                assertEquals(0,first.page)
                assertEquals("",first.location)
                assertTrue(ReaderStore.content(c,first,0).contains("初夏的风"))
                assertTrue(runCatching {Serials.openLinkedChapter(c,kept,edition,toc[1])}.isFailure)
                Sources.change(c,emptyList(),setOf(site.id))
                val offline=Serials.openLinkedChapter(c,first,edition,toc[1])
                assertEquals(1,offline.page)
                assertEquals(1,f.requests.count {it=="/two"})
            } finally {ReaderStore.remove(c,book)}
        }
    }

    @Test fun compareFromTheSearchResultReusesTheDirectoryAndRejectsStaleProgress():Unit=runBlocking {
        ShelfFixture().use {f->
            val a=ReadingSource(fixtureBook(f.origin+"/","旧版"))
            val b=ReadingSource(fixtureBook(f.origin+"/new/","新版"))
            Sources.change(c,listOf(a,b))
            val hit=Catalog.find(c,a,"远山").items.single()
            val book=Serials.add(c,a,hit,WebRules.chapters(c,a,hit.url),1)
            val savedGroups=ShelfFolders.names(c)
            try {
                val next=SearchEdition(b,hit.copy(url=f.origin+"/edition",author="作者：阿青"))
                val other=SearchEdition(b,next.hit.copy(author="其他作者"))
                val shelf=ShelfWorkIndex(c,listOf(book,book.copy(id=digest("private"),secret=true),
                    book.copy(id=digest("archive"),archived=true),book.copy(id=digest("quiet"),quiet=true)))
                assertEquals(listOf(book),shelf.alternatives(next))
                assertTrue(shelf.alternatives(other).isEmpty())
                assertTrue(shelf.alternatives(SearchEdition(b,next.hit.copy(author=""))).isEmpty())
                val toc=WebRules.chapters(c,b,next.hit.url)
                val requests=f.requests.size
                assertTrue(runCatching {Editions.compare(c,book.id,other,toc)}.isFailure)
                val stale=Editions.compare(c,book.id,next,toc)
                assertEquals(3,stale.suggested)
                ShelfFolders.assign(c,listOf(book),listOf("通勤","旅行"),Membership.ADD)
                ReaderStore.rememberAt(c,book,page=1,offset=3,percent=65)
                Notebook.save(c,book,listOf(Jot(Pointer(1,offset=3),"树梢","随读",bookmark=true)))
                assertTrue(runCatching {Editions.replace(c,stale,3,false)}.isFailure)
                assertEquals(3,ReaderStore.load(c,book.id).offset)
                val fresh=Editions.compare(c,book.id,next,toc)
                assertEquals(requests,f.requests.size)
                val changed=Editions.replace(c,fresh,3,false)
                assertEquals(book.id,changed.id)
                assertEquals(3,changed.page)
                assertEquals(listOf("通勤","旅行"),changed.groups)
                assertEquals(3,Notebook.all(c,changed).single().point.section)
                assertTrue(runCatching {Serials.openLinkedChapter(c,changed,SearchEdition(a,hit),toc[0])}.isFailure)
                Sources.change(c,emptyList(),setOf(a.id,b.id))
                assertTrue(ReaderStore.content(c,changed,changed.page).contains("新版本"))
                val restored=Editions.revert(c,Editions.details(c,changed),false)
                assertEquals(1,restored.page)
                assertEquals(3,restored.offset)
                assertEquals(65,restored.percent)
                assertEquals(listOf("通勤","旅行"),restored.groups)
                assertEquals(1,Notebook.all(c,restored).single().point.section)
                assertTrue(ReaderStore.content(c,restored,restored.page).contains("树梢藏着"))
            } finally {ReaderStore.remove(c,book);ShelfFolders.save(c,savedGroups)}
        }
    }

    @Test fun subscribedBookThroughSearchShelfOfflineAndRecheck(): Unit = runBlocking {
        ShelfFixture().use { fixture ->
            val item=RuleSub(name="山间藏书",url=fixture.subscription)
            store.insert(item)
            val sub=checkNotNull(store.findByUrl(item.url))
            assertFalse(sub.autoUpdate)
            val link="legado://import/bookSource?src="+encode(sub.url)
            val doc=RuleLinks.read(c,link)
            assertEquals(3,doc.items.size)
            assertEquals(1,doc.skipped)
            val plan=RuleImport.preview(c,sub,doc)
            assertEquals(2,plan.visible.compatible.size)
            val first=doc.items.first()
            assertEquals("林间书屋",first.name)
            assertEquals(1,RuleImport.apply(c,plan,setOf(first.id),KeepOptions(group="书房")))
            val source=Sources.list(c).single { it.id==first.id }
            assertTrue(source.raw.obj("customExtension").getBoolean("keep"))
            assertEquals(listOf("小说","旅行","书房"),source.groups)
            val hit=Catalog.find(c,source,"远山").items.single()
            assertEquals("远山来信",hit.title)
            val chapters=WebRules.chapters(c,source,hit.url)
            assertEquals(2,chapters.size)
            val novel=Serials.add(c,source,hit,chapters,0)
            try {
                assertTrue(ReaderStore.content(c,novel,0).contains("初夏的风"))
                ReaderStore.remember(c,novel,1)
                Notebook.save(c,novel,listOf(Jot(Pointer(1,percent=0,title="山风"),"一封信","离线笔记",bookmark=true)))
                fixture.stamp=2
                val update=RuleImport.preview(c,sub,RuleLinks.read(c,sub.url))
                assertEquals(RuleStatus.UPDATE,update.choices.first().status)
                assertEquals(1,RuleImport.apply(c,update,setOf(first.id),KeepOptions()))
                fixture.extraChapter=true
                val session=ReadingSession(c,ReaderStore.load(c,novel.id),this)
                session.position=session.position.copy(cfi="anchor",offset=127)
                assertEquals(1,Serials.update(c,novel.id))
                session.applyDirectory(ReaderStore.load(c,novel.id))
                assertEquals(3,session.available)
                assertEquals(1,session.position.section)
                assertEquals("anchor",session.position.cfi)
                assertEquals(127,session.position.offset)
                assertEquals("离线笔记",session.notes.single().note)
                val current=ReaderStore.load(c,novel.id)
                Serials.cache(c,current,-1) {}
                assertEquals(3,current.pages.size)
                assertEquals(1,current.page)
                store.delete(sub)
                assertNull(store.findByUrl(item.url))
                val visible=SourceIndex(Sources.list(c))
                assertTrue(visible.enabled.any { it.id==first.id })
                SourceChanges(remove=true).apply(c,visible,setOf(first.id))
                assertFalse(Sources.list(c).any { it.id==first.id })
                assertTrue(ReaderStore.books(c).any { it.id==current.id })
                assertTrue(ReaderStore.content(c,current,2).contains("灯塔"))
                assertEquals("离线笔记",Notebook.all(c,current).single().note)
            } finally { ReaderStore.remove(c,novel) }
        }
    }

    @Test fun noRepeatImportNoSilentOverwriteAndNoDeletion(): Unit=runBlocking {
        val url="https://library.example/rules?sample=private"
        val rule=RuleSub(name="长河",url=url,autoUpdate=true)
        store.insert(rule)
        val sub=checkNotNull(store.findByUrl(url))
        assertTrue(sub.autoUpdate)
        assertFalse(File(c.noBackupFilesDir,"reading-rules-v1.bin").readBytes().decodeToString().contains("library.example"))
        assertTrue(runCatching { store.insert(sub.copy(id=rule.id+7)) }.isFailure)
        val originalBook=fixtureBook("https://source.example/","海边").put("enabled",false)
            .put("enabledExplore",false).put("customOrder",3)
        val extra=fixtureBook("https://other.example/","新增")
        suspend fun plan(vararg items:JSONObject)=RuleImport.preview(c,sub,RuleLinks.read(c,JSONArray(items.toList()).toString()))
        val first=plan(originalBook)
        val id=first.choices.single().item.id
        RuleImport.apply(c,first,setOf(id),KeepOptions())
        assertTrue(plan(originalBook).selected.isEmpty())
        val edited=fixtureBook("https://source.example/","新版名称",2)
            .put("bookSourceGroup","替换").put("enabled",true).put("enabledExplore",true).put("customOrder",70)
        val second=plan(edited,extra)
        assertEquals(1,RuleImport.apply(c,second,emptySet(),KeepOptions(),true))
        val saved=Sources.list(c).single { it.id==id }
        assertEquals("海边",saved.name)
        assertEquals("小说,旅行",saved.group)
        assertFalse(saved.enabled || saved.raw.getBoolean("enabledExplore"))
        assertEquals(3,saved.raw.getInt("customOrder"))
        assertTrue(Sources.list(c).none { it.url=="https://other.example/" })
        assertEquals(1,RuleImport.history(c,listOf(sub)).getValue(sub.id).needsReview)
        val newer=fixtureBook(saved.url,"再更新",3)
        val stale=plan(newer)
        Sources.change(c,listOf(saved.modified { put("bookSourceName","自己改过的名字") }))
        assertTrue(runCatching { RuleImport.apply(c,stale,setOf(id),KeepOptions()) }.isFailure)
        val protected=plan(newer)
        assertEquals(RuleStatus.EDITED,protected.choices.single().status)
        assertTrue(protected.selected.isEmpty())
        assertEquals(0,RuleImport.apply(c,protected,emptySet(),KeepOptions(),true))
        assertEquals(1,plan(extra).missing)
        assertEquals("自己改过的名字",Sources.list(c).first { it.id==id }.name)
        assertEquals(1,RuleImport.apply(c,protected,setOf(id),KeepOptions(keepName=false,group="新组",append=false)))
        val savedNew=Sources.list(c).single { it.id==id }
        assertEquals("再更新",savedNew.name)
        assertEquals("新组",savedNew.group)
        store.update(sub.copy(autoUpdate=false))
        assertTrue(runCatching { RuleImport.apply(c,plan(newer),emptySet(),KeepOptions(),true) }.isFailure)
        val backup=store.transfer()
        assertTrue(backup.keys().asSequence().none { it.startsWith("sync-") })
        store.delete(sub)
        store.restore(backup)
        assertFalse(store.findByUrl(url)!!.autoUpdate)
    }

    @Test fun verifiedRuleTypesAndUnsafeManifests(): Unit=runBlocking {
        listOf("javascript:alert(1)","file:///private/file","https://user@example.org/","legado://import/unsupported?src=test")
            .forEach { assertTrue(runCatching { RuleLinks.parse(it) }.isFailure) }
        fun manifest(url:String)=JSONObject().put("sourceUrls",JSONArray().put(url)).toString()
        assertTrue(runCatching { RuleLinks.read(c,"https://example.org/a") { url,_-> manifest(url) } }.isFailure)
        assertTrue(runCatching { RuleLinks.read(c,"https://example.org/a") { _,_-> manifest("http://example.org/b") } }.isFailure)
        val rss=JSONObject().put("sourceUrl","https://feed.example/").put("sourceName","刊物")
        val d=RuleLinks.read(c,rss.toString(),RuleSubType.AUTO)
        assertEquals(RuleSubType.RSS_SOURCE,d.type)
        val row=d.items.single()
        val feed=ReadingFeeds.parse(row,DocumentPage("https://feed.example/","<feed><entry><title>清晨</title><link href='/post'/></entry></feed>"))
        assertEquals("https://feed.example/post",feed.single().url)
        val cleanup=JSONObject().put("name","测试净化").put("pattern","[尾注]").put("isRegex",false).put("replacement","")
        val rule=RuleLinks.read(c,cleanup.toString(),RuleSubType.AUTO)
        assertEquals(RuleSubType.REPLACE_RULE,rule.type)
        val plan=RuleImport.preview(c,null,rule)
        assertEquals(1,RuleImport.apply(c,plan,plan.selected,KeepOptions()))
        val book=sample(c)
        val page="天色渐晚。[尾注]"
        assertEquals("天色渐晚。",ReadingCleanup.apply(c,book,page,false))
        assertEquals(page,ReadingCleanup.apply(c,book,page,true))
        RuleImport.manage(c,rule.items.single(),remove=false)
        assertEquals(page,ReadingCleanup.apply(c,book,page,false))
    }

    @Test fun multiGroupFilteringRulePreviewAndStaleBatchKeepTheLibrary():Unit=runBlocking {
        val prior=SourceGrouping.load(c)
        val sites=List(455) { i->
            ReadingSource(fixtureBook("https://s$i.river.invalid/novel/?q=secret#part","晨读 "+(i+1))
                .put("bookSourceGroup",when(i%5) {
                    0 -> ""
                    1 -> "远行,冬日,远行"
                    2 -> "冬日"
                    else -> "小组 "+i
                }))
        }
        try {
            Sources.change(c,sites)
            val index=SourceIndex(sites)
            assertEquals(91,index.ungroupedCount)
            val subset=index.filter("晨读",SiteFilter.ALL,setOf("","远行","冬日"),SiteOrder.SAVED)
            assertEquals(sites.filterIndexed { i,_->i%5<3 },subset)
            val rules=listOf(
                SourceGroupRule(SourceField.NAME,"^晨读 [0-9]+","手边"),
                SourceGroupRule(SourceField.HOST,"RIVER\\.invalid$","手边"),
                SourceGroupRule(SourceField.ADDRESS,"river\\.invalid/novel/","故事"),
                SourceGroupRule(SourceField.ADDRESS,"secret|part","不应命中"),
            )
            val engine=SourceGrouping(rules)
            val all=Sources.list(c)
            val before=all.map { it.raw.toString() }
            val inspected=engine.preview(all)
            assertEquals(listOf(455,455,455,0),inspected.results.map { it.count })
            assertEquals(listOf("晨读 1","晨读 2","晨读 3"),inspected.results.first().samples)
            assertEquals(455,inspected.matches)
            assertEquals(455,inspected.changed)
            assertEquals(before,Sources.list(c).map { it.raw.toString() })
            val ids=subset.mapTo(hashSetOf()) { it.id }
            val adjusted=SourceChanges(group="春日；春日").apply(c,SourceIndex(all,c,false),ids)
            assertFalse(adjusted.includeBatches)
            assertTrue(runCatching { inspected.save(c,true) }.isFailure)
            assertEquals(prior,SourceGrouping.load(c))
            assertTrue(Sources.list(c).none { it.id in ids && "手边" in it.groups })
            val now=engine.preview(Sources.list(c))
            now.save(c,true)
            val applied=Sources.list(c)
            assertEquals(all.map { it.id },applied.map { it.id })
            assertEquals(listOf("远行","冬日","春日","手边","故事"),applied[1].groups)
            assertEquals("远行,冬日,春日,手边,故事",applied[1].group)
            assertEquals(sites[1].ruleVersion,applied[1].ruleVersion)
            assertTrue(applied[1].raw.obj("customExtension").getBoolean("keep"))
            assertEquals(rules,SourceGrouping.load(c))
            assertEquals(0,SourceGrouping(SourceGrouping.load(c)).preview(applied).changed)
            SourceGrouping(emptyList()).preview(applied).save(c,false)
            assertTrue(SourceGrouping.load(c).isEmpty())
            assertEquals("远行,冬日,春日,手边,故事",Sources.list(c)[1].group)
        } finally { SourceGrouping(prior).save(c) }
    }

    @Test fun automaticGroupsAreBoundedAndRespectImportOptionsIdsAndUndo():Unit=runBlocking {
        val prior=SourceGrouping.load(c)
        val valid=SourceGroupRule(SourceField.NAME,"山色|海岸","风景")
        listOf("[","(?=书)","(a+)+","x{900}","a".repeat(161),".*","").forEach { bad->
            assertTrue(runCatching { SourceGrouping(listOf(valid.copy(expression=bad))) }.isFailure)
        }
        assertTrue(runCatching { SourceGrouping(listOf(valid,valid)) }.isFailure)
        assertTrue(runCatching { SourceGrouping(listOf(valid.copy(group="分组,多个"))) }.isFailure)
        assertTrue(runCatching { SourceGrouping(List(21){valid.copy(group="组 "+it)}) }.isFailure)
        assertEquals(prior,SourceGrouping.load(c))
        val site=ReadingSource(fixtureBook("https://walk.invalid/","山色",1L)
            .put("pulseId",digest("stable-id")).put("bookSourceGroup","本地")
            .put("enabled",false).put("enabledExplore",false).put("customOrder",71))
        val other=ReadingSource(fixtureBook("https://keep.invalid/","原顺序"))
        try {
            Sources.change(c,listOf(other,site))
            SourceGrouping(listOf(valid)).preview(Sources.list(c)).save(c,false)
            assertEquals("本地",Sources.list(c)[1].group)
            val updated=fixtureBook(site.url,"清单名",2L).put("bookSourceGroup","原组,原组")
            val repeated=fixtureBook(site.url,"旧版本",1L)
            val doc=RuleLinks.read(c,JSONArray().put(repeated).put(updated).toString())
            assertEquals(1,doc.duplicates)
            val local=RuleImport.preview(c,null,doc)
            assertEquals(listOf(valid),local.automaticRules)
            val pending=local.previewGroups(local.selected,KeepOptions(group="指定"),false)
            assertEquals(listOf("山色"),pending.results.single().samples)
            assertEquals(1,pending.changed)
            assertEquals(0,local.previewGroups(local.selected,KeepOptions(keepName=false),false).matches)
            assertEquals(0,local.previewGroups(emptySet(),KeepOptions(),false).matches)
            assertEquals("本地",Sources.list(c)[1].group)
            assertTrue("本地" in local.knownGroups)
            assertEquals(setOf(site.id),local.importedIds(local.selected))
            assertEquals(1,RuleImport.apply(c,local,local.selected,KeepOptions(group="本地，指定;指定")))
            val fresh=Sources.list(c)[1]
            assertEquals(site.id,fresh.id)
            assertEquals(other.id,Sources.list(c).first().id)
            assertEquals(1,Sources.list(c).count { it.url==site.url })
            assertEquals("山色",fresh.name)
            assertEquals("本地,原组,指定,风景",fresh.group)
            assertFalse(fresh.enabled || fresh.raw.getBoolean("enabledExplore"))
            assertEquals(71,fresh.raw.getInt("customOrder"))
            assertEquals(2L,fresh.raw.getLong("lastUpdateTime"))
            assertTrue(runCatching { RuleImport.apply(c,local,local.selected,KeepOptions()) }.isFailure)
            val again=RuleImport.preview(c,null,doc)
            assertTrue(again.selected.isEmpty())
            assertTrue(runCatching {
                RuleImport.apply(c,again,again.visible.ids,KeepOptions(group="组".repeat(512)))
            }.isFailure)
            assertEquals(fresh.raw.toString(),Sources.list(c)[1].raw.toString())
            val owner=RuleSub(id=51004L,name="星光",url="https://coast.invalid/list",autoUpdate=true)
            store.insert(owner)
            val incoming=fixtureBook("https://shore.invalid/","海岸",1L)
            fun find()=Sources.list(c).single { it.url=="https://shore.invalid/" }
            suspend fun preview()=RuleImport.preview(c,owner,RuleLinks.read(c,incoming.toString()))
            val first=preview()
            assertEquals(1,RuleImport.apply(c,first,first.selected,KeepOptions(group="自选")))
            assertEquals("小说,旅行,自选,风景",find().group)
            assertEquals(RuleStatus.EXISTING,preview().choices.single().status)
            val serial=Sources.revision.value
            SourceChanges(group="风景").apply(c,SourceIndex(Sources.list(c)),setOf(find().id))
            SourceChanges(group="没有此组",subtract=true).apply(c,SourceIndex(Sources.list(c)),setOf(find().id))
            assertEquals(serial,Sources.revision.value)
            assertEquals(RuleStatus.EXISTING,preview().choices.single().status)
            incoming.put("lastUpdateTime",2L)
            val stale=preview()
            SourceGrouping(listOf(valid,valid.copy(group="海边"))).save(c)
            assertTrue(runCatching { RuleImport.apply(c,stale,stale.selected,KeepOptions()) }.isFailure)
            assertEquals(1L,find().raw.getLong("lastUpdateTime"))
            assertEquals(1,RuleImport.apply(c,preview(),emptySet(),KeepOptions(),true))
            assertEquals("小说,旅行,自选,风景,海边",find().group)
            assertEquals(1,RuleImport.rollback(c,owner))
            assertEquals("小说,旅行,自选,风景",find().group)
            assertEquals(1L,find().raw.getLong("lastUpdateTime"))
        } finally { SourceGrouping(prior).save(c) }
    }

    @Test fun largeSubscriptionFilteringAndBatchEdits(): Unit=runBlocking {
        val n=1800
        val json=JSONArray()
        repeat(n) { i-> json.put(fixtureBook("https://s$i.example/","书房 "+i,i.toLong()).put("bookSourceGroup",if(i%2==0)"白昼" else "夜晚")) }
        val start=android.os.SystemClock.elapsedRealtime()
        val plan=RuleImport.preview(c,null,RuleLinks.read(c,json.toString()))
        val parsed=android.os.SystemClock.elapsedRealtime()
        assertEquals(n,plan.visible.compatible.size)
        val previewSelection=plan.filter("",RuleStatus.NEW,"白昼",plan.selected).ids
        assertEquals(n/2,previewSelection.size)
        assertEquals(n,RuleImport.apply(c,plan,plan.selected,KeepOptions()))
        val all=SourceIndex(Sources.list(c))
        val loaded=android.os.SystemClock.elapsedRealtime()
        val hits=all.filter("",SiteFilter.AVAILABLE,"白昼",SiteOrder.LAST)
        assertEquals(n/2,hits.size)
        val initialIds=hits.map { it.id }.toSet()
        assertEquals(previewSelection,initialIds)
        assertEquals(initialIds,SearchScope(groups=setOf("白昼")).select(all))
        val updated=SourceChanges(enabled=false,group="归档").apply(c,all,initialIds)
        assertEquals(n/2,updated.filter("",SiteFilter.OFF,"归档",SiteOrder.SAVED).size)
        assertTrue(runCatching { SourceChanges(remove=true).apply(c,all,initialIds) }.isFailure)
        assertEquals(1,updated.filter("s1738.example",SiteFilter.ALL,"归档",SiteOrder.NAME).size)
        val reloaded=Sources.list(c)
        repeat(50) { assertSame(reloaded,Sources.list(c)) }
        val stats=android.os.Bundle()
        assertTrue("Subscription preview stalled", parsed-start < 15_000)
        assertTrue("Subscription import stalled", loaded-parsed < 15_000)
        stats.putString("stream","sources=$n previewMs="+(parsed-start)+" importMs="+(loaded-parsed)+" batchMs="+(android.os.SystemClock.elapsedRealtime()-loaded))
        InstrumentationRegistry.getInstrumentation().sendStatus(2,stats)
        val night=updated.filter("",SiteFilter.ON,"夜晚",SiteOrder.SAVED)
        assertEquals(n/2,night.size)
        val ordered=night.map {it.id}
        val selected=ShelfLogic.range(ordered,599,612)
        val moved=SourceChanges(group="晚读").apply(c,updated,selected)
        assertEquals(14,moved.filter("",SiteFilter.ALL,"晚读",SiteOrder.SAVED).size)
        val keys=ordered.asReversed()
        val sorted=SourceChanges(orderKeys=keys).apply(c,moved,keys.toSet())
        assertEquals(keys,sorted.filter("",SiteFilter.ON,"夜晚",SiteOrder.SAVED).map {it.id})
        val moving=keys.toSet()
        assertEquals(moved.sites.filter {it.id !in moving}.map {it.id},
            sorted.sites.filter {it.id !in moving}.map {it.id})
        assertTrue(runCatching {SourceChanges(orderKeys=ordered).apply(c,moved,keys.toSet())}.isFailure)
        val clean=SourceChanges(group="晚读",subtract=true).apply(c,sorted,selected)
        assertTrue(clean.sites.none {"晚读" in it.groups})
        assertTrue(clean.sites.filter {it.id in selected}.all {it.groups==listOf("夜晚")})
        val first=SourceChanges(position=0).apply(c,clean,selected)
        val wanted=keys.filter {it in selected}
        assertEquals(wanted,first.sites.take(14).map {it.id})
        val end=SourceChanges(position=Int.MAX_VALUE).apply(c,first,selected)
        assertEquals(wanted,end.sites.takeLast(14).map {it.id})
    }

    @Test fun duplicateLoginAndDiscoveryFiltersAreOnlyLocal() {
        val a=ReadingSource(fixtureBook("https://one.invalid/","共同").put("loginUrl","/account")
            .put("exploreUrl","分类::/all"))
        val b=ReadingSource(fixtureBook("https://two.invalid/","共同").put("enabledExplore",false)
            .put("exploreUrl","分类::/index"))
        val d=ReadingSource(fixtureBook("https://two.invalid/book","同站").put("enabled",false))
        val z=ReadingSource(fixtureBook("https://other.invalid/","独立"))
        val index=SourceIndex(listOf(z,d,b,a))
        fun hits(kind:SiteFilter)=index.filter("",kind,null,SiteOrder.HOST).map {it.id}.toSet()
        assertEquals(setOf(a.id,b.id,d.id),hits(SiteFilter.DUPLICATE))
        assertEquals(setOf(a.id),hits(SiteFilter.NEED_LOGIN))
        assertEquals(setOf(a.id),hits(SiteFilter.DISCOVERY))
        assertEquals(setOf(b.id),hits(SiteFilter.HIDDEN_DISCOVERY))
        assertEquals(d.id,index.filter("",SiteFilter.ALL,null,SiteOrder.ENABLED).last().id)
    }
}
