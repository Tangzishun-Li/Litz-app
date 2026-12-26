package site.litzs.pulse

import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.*
import java.net.*
import java.util.zip.*
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.sample
import site.litzs.pulse.ui.PageAnchor

class ReadingLibraryTest {
    private val c = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun isolated() {
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
                Build.HARDWARE in listOf("goldfish", "ranchu")
        )
    }

    private suspend fun local(name: String, value: String): Volume {
        val f = File(c.cacheDir, name)
        f.writeText(value)
        ReaderStore.importBook(c, Uri.fromFile(f))
        return ReaderStore.books(c).first {
            it.title == name.substringBeforeLast('.') ||
                it.title == value.substringBefore('\n').removePrefix("# ")
        }
    }

    @Test fun singleOriginalIsBoundToOneComputerAndVersion(): Unit = runBlocking {
        val a = local("甲-单本授权.txt", "甲-单本授权\n这是甲的合成正文。")
        val b = local("乙-未授权.txt", "乙-未授权\n这是乙的合成正文。")
        try { verifyDesktopBookApproval(c, a, b) }
        finally { ReaderStore.remove(c, a); ReaderStore.remove(c, b) }
    }

    @Test fun olderLibraryIsPromotedOnlyOnExplicitWriteAndAFutureOneRemainsIntact():Unit=runBlocking {
        val legacy=File.createTempFile("v1-", ".zip",c.cacheDir)
        val dest=File.createTempFile("v2-", ".book",c.cacheDir)
        val plain=File.createTempFile("index-", ".zip",c.cacheDir)
        val pass="fixed-fixture-only".toCharArray()
        try {
            ZipOutputStream(legacy.outputStream()).use {z->
                z.putNextEntry(ZipEntry("index"))
                z.write(JSONObject().put("version",1).put("books",JSONArray())
                    .put("folders",JSONArray().put("旧书组")).toString().toByteArray())
                z.closeEntry()
            }
            val first=LibraryBooks.readIndex(legacy)
            assertEquals(1,first.getInt("version"))
            first.put("groupLayout",JSONObject().put("test",1))
            first.put("nowPlaying",JSONObject().put("spot",83000))
            LibraryBooks.saveIndex(dest,first,pass)
            dest.inputStream().use {ArchiveCipher.open(it,plain,pass)}
            val saved=LibraryBooks.readIndex(plain)
            assertEquals(2,saved.getInt("version"))
            assertEquals("旧书组",saved.getJSONArray("folders").getString(0))
            assertEquals(1,saved.getJSONObject("groupLayout").getInt("test"))
            assertEquals(83000,saved.getJSONObject("nowPlaying").getInt("spot"))
            assertEquals(1,LibraryBooks.readIndex(legacy).getInt("version"))
            val bytes=dest.readBytes()
            saved.put("version",3)
            assertTrue(runCatching {LibraryBooks.validate(saved)}.exceptionOrNull() is LibraryIssue)
            assertTrue(runCatching {LibraryBooks.saveIndex(dest,saved,pass)}.exceptionOrNull() is LibraryIssue)
            assertArrayEquals(bytes,dest.readBytes())
        } finally {
            pass.fill('\u0000')
            legacy.delete()
            dest.delete()
            plain.delete()
        }
    }

    @Test
    fun originalEpubAndFormats() = runBlocking {
        val book = sample(c)
        assertEquals("EPUB", book.kind)
        assertEquals(4, book.pages.size)
        assertFalse(book.pages.any { it.picture })
        assertNotNull(BookFiles.cover(c, book, 250))
        assertTrue(ReaderStore.content(c, book, 0).contains("邮局"))
        val md =
            local(
                "札记.md",
                "# 札记\n\n> 试读引文\n\n- 一行\n- 两行\n\n|书|页|\n|---|---|\n|甲|丙|\n\n**粗体**和~~划去~~",
            )
        val html = BookFiles.html(c, md, 0)
        assertTrue(html, html.contains("<table>") && html.contains("<strong>粗体"))
        val article =
            local(
                "本地文章.html",
                "<h1>本地文章</h1><p>一棵树</p><script>bad()</script><img src='https://test.invalid/a'/>",
            )
        assertFalse(BookFiles.html(c, article, 0).contains("bad()"))
        assertFalse(BookFiles.html(c, article, 0).contains("test.invalid"))
        val pdf = PdfDocument()
        repeat(3) { idx ->
            val p = pdf.startPage(PdfDocument.PageInfo.Builder(430, 620, idx + 1).create())
            p.canvas.drawColor(Color.WHITE)
            val paint =
                Paint().apply {
                    color = Color.rgb(36, 85, 77)
                    textSize = 34f
                }
            p.canvas.drawText("Read ${idx+1}", 45f, 120f, paint)
            pdf.finishPage(p)
        }
        val src = File(c.cacheDir, "手册.pdf")
        try {
            src.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        ReaderStore.importBook(c, Uri.fromFile(src))
        val doc = ReaderStore.books(c).first { it.kind == "PDF" && it.title == "手册" }
        assertEquals(3, doc.pages.size)
        assertEquals(640, ReaderStore.image(c, doc, "1", 640)!!.width)
        assertFalse(doc.comic)
        assertTrue(doc.fixed)
        if (Build.VERSION.SDK_INT >= 35) {
            val actual = ReaderStore.content(c, doc, 1)
            assertTrue(actual, actual.contains("Read"))
            val results = mutableListOf<Int>()
            BookFiles.pdfPages(c, doc, 0..2).collect { (i, chunk) ->
                if ("Read" in chunk) results.add(i)
            }
            assertEquals(listOf(0, 1, 2), results)
        }
        assertNotNull(c.resources.getFont(R.font.lxgw_wenkai_regular))
        assertNotNull(c.resources.getFont(R.font.lxgw_wenkai_medium))
    }

    @Test
    fun albumSortNoMutationAndEmbeddedPictures() = runBlocking {
        val images =
            listOf(10, 2, 1).map { n ->
                val f = File(c.cacheDir, "image-$n.png")
                f.outputStream().use { out ->
                    Bitmap.createBitmap(250, 300, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(Color.rgb(8 * n, 128, 90)) }
                        .compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                "第1卷/" + n + ".png" to Uri.fromFile(f)
            }
        BookFiles.assembleComic(c, "漫游", images) {}
        val all = ReaderStore.books(c)
        val v = all.first { it.title == "漫游" }
        assertEquals(3, v.pages.size)
        for ((i, n) in listOf(1, 2, 10).withIndex()) {
            val page = ReaderStore.image(c, v, v.pages[i].src, 250)
            assertEquals(8 * n, Color.red(page!!.getPixel(2, 2)))
        }
        val state = BookFiles.assembleComic(c, "漫游再版", images.reversed()) {}
        assertTrue(state, state.startsWith("已在书架"))
        ReaderStore.remove(c, v)
        val bytes = File(images[0].second.path!!).readBytes()
        val data = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        val article =
            local(
                "配图.html",
                "<h1>配图</h1><img src='data:image/png;base64,$data'/><img alt='图二' src='file:///x.png'/>",
            )
        val html = BookFiles.html(c, article, 0)
        assertTrue(html.contains("data:image/png;base64,"))
        assertFalse(html.contains("file:///"))
        assertTrue(html.contains("图二"))
        ReaderStore.remove(c, article)
        Unit
    }

    @Test
    fun backupJourney() = runBlocking {
        val sessionKey = java.util.UUID.randomUUID().toString().take(8)
        val book = local("往返录-$sessionKey.txt", "第一章 夜\n林中有一条小路。\n第二章 晨\n小路上落满了叶子。$sessionKey")
        val note = Jot(Pointer(1, "epubcfi(/6/4)", 71, "晨"), "叶子", "随笔", 2)
        Notebook.save(c, book, listOf(note))
        val reading = ReadingSession(c, book, this)
        val defaults = reading.style
        reading.preview(defaults.copy(size=24))
        reading.set(reading.style.copy(tap=3,side=9))
        assertEquals(defaults,ReadingSession(c,book,this).style)
        reading.cancelPreview()
        assertEquals(defaults,reading.style)
        reading.preview(defaults.copy(size=27))
        reading.acceptPreview(true)
        assertEquals(27,ReadingStyle.load(c,book.id).size)
        assertEquals(defaults,ReadingStyle.load(c,"main").copy(original=false))
        reading.leftReserve=.04f;reading.rightReserve=.05f
        assertTrue(reading.reserved(.012f))
        assertTrue(reading.reserved(.98f))
        assertFalse(reading.reserved(.09f))
        reading.isolate(true)
        reading.set(reading.style.copy(size = 32, side = 12))
        assertEquals(32, ReadingSession(c, book, this).style.size)
        reading.isolate(false)
        assertEquals(defaults, reading.style)
        reading.isolate(true)
        reading.set(reading.style.copy(size = 30, side = 12))
        reading.set(reading.style.copy(volume = true, pageKeys = false))
        val localKeys = reading.style
        reading.preview(ReadingStyle())
        assertTrue(reading.style.volume)
        assertFalse(reading.style.pageKeys)
        reading.set(reading.style.copy(volume = false, pageKeys = true))
        assertEquals(localKeys, ReadingSession(c, book, this).style)
        reading.cancelPreview()
        assertEquals(localKeys, reading.style)
        assertEquals(defaults, ReadingStyle.load(c).copy(original = false))
        Notebook.update(c, book, group = "私人书架", fav = true)
        ReaderStore.rememberAt(c, book, 1, location = "epubcfi(/6/4)", percent = 71, opened = true)
        Notebook.log(c, book, 0, 38)
        val day = "day-" + java.time.LocalDate.now()
        val original = ReaderStore.prefs(c).getLong(day, 0L)
        val stylePreset=TypePresets.copy(c,book,"小径-"+sessionKey,reading.style.copy(clean="隐私词=>另一词"))
        assertFalse(TypePresets.archive(c).toString().contains("隐私词"))
        val schedule=ChapterPace(java.time.LocalDate.of(2026,1,31),1,3,true)
        reading.setSchedule(schedule)
        val localPlan=FilterPlan(own=listOf(BookFilter("路径","小路","小径")))
        localPlan.save(c,book.id)
        ShelfFolders.flags(c,listOf(book),"pinned",true)
        BookFiles.chooseJacket(c,book,16)
        val zip = File(c.cacheDir, "往返.zip")
        BookTransfer.pack(c, listOf(book), Uri.fromFile(zip))
        assertTrue(
            ZipFile(zip).use { z ->
                z.entries().asSequence().all {
                    it.name == "pulse-library.json" || it.name.startsWith(book.id + "/")
                }
            }
        )
        TypePresets.remove(c,stylePreset.id)
        ReaderStore.remove(c, book)
        assertFalse(ReaderStore.meta(c, book.id).isFile)
        assertFalse(ReadingStyle.hasBook(c, book.id))
        val report = BookTransfer.restore(c, Uri.fromFile(zip))
        val restored = ReaderStore.load(c, book.id)
        assertEquals(report, "私人书架", restored.shelf)
        assertTrue(restored.favorite)
        assertTrue(restored.pinned)
        assertEquals(16,restored.plate)
        assertTrue(File(ReaderStore.folder(c,restored.id),"widget-cover").length()>0)
        assertEquals(localPlan,FilterPlan.load(c,restored.id))
        assertEquals(schedule,ChapterPace.load(c,restored.id))
        assertEquals(stylePreset,TypePresets.all(c).single {it.id==stylePreset.id})
        assertEquals(71, restored.progress)
        assertEquals(38L, restored.seconds)
        assertEquals(original, ReaderStore.prefs(c).getLong(day, 0L))
        assertEquals(30, ReadingSession(c, restored, this).style.size)
        assertEquals(localKeys, ReadingSession(c, restored, this).style)
        assertEquals(note.point.cfi, restored.location)
        assertEquals(note.note, Notebook.all(c, restored).single().note)
        assertTrue(Notebook.export(restored, listOf(note)).contains("随笔"))
        Notebook.update(c, restored, group = "改名")
        BookTransfer.restore(c, Uri.fromFile(zip))
        assertEquals("改名", ReaderStore.load(c, book.id).shelf)
        assertEquals(1,TypePresets.all(c).count {it.id==stylePreset.id})
        TypePresets.remove(c,stylePreset.id)
        ReaderStore.remove(c, restored)
        Unit
    }

    private fun site(base: String = "https://library.example.org/", comic: Boolean = false) =
        ReadingSource(
            JSONObject()
                .put("bookSourceName", "试读馆")
                .put("bookSourceUrl", base)
                .put("bookSourceType", if (comic) 2 else 0)
                .put("searchUrl", "/find?q={{key}}&page={{page}}")
                .put(
                    "ruleSearch",
                    JSONObject()
                        .put("bookList", ".book")
                        .put("name", "a@text")
                        .put("author", "class.author.0@text")
                        .put("bookUrl", "a@href"),
                )
                .put(
                    "ruleToc",
                    JSONObject()
                        .put("chapterList", "@css:#toc a")
                        .put("chapterName", "text")
                        .put("chapterUrl", "href"),
                )
                .put(
                    "ruleContent",
                    JSONObject()
                        .put("content", if (comic) "article img@src" else "article p@text")
                        .put("replaceRegex", "##移除这一段##"),
                )
        )

    @Test
    fun opdsAccountStaysOnItsOriginAndOutOfExports() {
        val site = ReadingSource.opds("试验书库", "https://private.example.org/opds/")
        val name = "reader-test"
        val secret = java.util.UUID.randomUUID().toString()
        val encoded = okhttp3.Credentials.basic(name, secret, Charsets.UTF_8)
        try {
            Sources.change(c, listOf(site))
            CatalogAccess.save(c, site, name, secret)
            assertTrue(CatalogAccess.saved(c, site))
            val exported = Sources.list(c).first { it.id == site.id }.raw.toString()
            assertFalse(
                exported.contains(secret) || exported.contains(encoded) || exported.contains(name)
            )
            assertTrue(
                CatalogAccess.header(c, site, "https://private.example.org:443/file.epub") ==
                    encoded
            )
            for (other in
                listOf(
                    "https://private.example.org:444/opds",
                    "https://other.example.org/",
                    "http://private.example.org/",
                    "https://private.example.org.bad.test/",
                )) assertNull(CatalogAccess.header(c, site, other))
            val dst = site.modified { put("bookSourceUrl", "https://public.example.org/opds") }
            Sources.change(c, listOf(dst))
            assertFalse(CatalogAccess.saved(c, site))
            CatalogAccess.save(c, dst, name, secret)
            Sources.change(c, emptyList(), setOf(site.id))
            assertFalse(CatalogAccess.saved(c, dst))
            val plain = ReadingSource.opds("未加密", "http://private.example.org/opds/")
            assertTrue(runCatching { CatalogAccess.save(c, plain, name, secret) }.isFailure)
        } finally {
            CatalogAccess.clear(c, site)
            Sources.change(c, emptyList(), setOf(site.id))
        }
    }

    @Test
    fun ruleAndOpdsFormats() {
        val source = site()
        val base = source.url
        val saved = Sources.fromText("[" + source.raw.toString() + "]").single()
        val hits =
            WebRules.searchResults(
                DocumentPage(
                    base,
                    "<div class='book'><a href='/s'>白夜</a><i class='author'>小树</i></div>",
                ),
                saved,
            )
        assertEquals("小树", hits.first().author)
        assertEquals(base + "s", hits.first().url)
        val xpath =
            source.modified {
                put(
                    "ruleSearch",
                    JSONObject()
                        .put("bookList", "@xpath://article")
                        .put("name", "@xpath:.//a/text()")
                        .put("bookUrl", "@xpath:.//a/@href"),
                )
            }
        val matches =
            WebRules.searchResults(
                DocumentPage(
                    base,
                    "<article><a href='/1'>甲</a></article><article><a href='/2'>乙</a></article>",
                ),
                xpath,
            )
        assertEquals(listOf("甲", "乙"), matches.map { it.title })
        assertEquals(base + "2", matches.last().url)
        val json =
            source.modified {
                put(
                    "ruleSearch",
                    JSONObject()
                        .put("bookList", "$.list[*]")
                        .put("name", "$.name")
                        .put("bookUrl", "$.link"),
                )
            }
        val page = DocumentPage(base, """{"list":[{"name":"绿林","link":"/b"}]}""")
        assertEquals("绿林", WebRules.searchResults(page, json).single().title)
        val unsafe =
            site().modified { put("ruleContent", JSONObject().put("content", "@js:document.body")) }
        assertTrue(unsafe.problem.contains("脚本"))
        assertFalse(BookNet.mayUse(source, "http://another.test/"))
        assertFalse(BookNet.mayUse(source, "file:///local"))
        assertFalse(BookNet.mayUse(source, "https://someone:secret@library.test/"))
        val atom =
            Catalog.parseOPDS(
                DocumentPage(
                    base,
                    """<feed xmlns="http://www.w3.org/2005/Atom"><title>我的书库</title><link rel="next" href="/page2"/><entry><title>图册</title><author><name>河间</name></author><link href="/a.epub" type="application/epub+zip" rel="http://opds-spec.org/acquisition"/></entry><entry><title>下一层</title><link href="/nav" type="application/atom+xml"/></entry></feed>""",
                )
            )
        assertEquals(base + "page2", atom.next)
        assertEquals("epub", atom.items.first().file)
        assertTrue(atom.items.last().sub)
        val opds =
            Catalog.parseOPDS(
                DocumentPage(
                    base,
                    """{"metadata":{"title":"书库"},"publications":[{"metadata":{"title":"白夜","author":[{"name":"小山"}]},"links":[{"href":"vol.pdf","type":"application/pdf","rel":"http://opds-spec.org/acquisition/open-access"}]}]}""",
                )
            )
        assertEquals("小山", opds.items.single().author)
        assertEquals(base + "vol.pdf", opds.items.single().url)
        val booklet =
            Catalog.gutenberg(
                DocumentPage(
                    base,
                    """{"results":[{"copyright":false,"title":"古诗","formats":{"application/epub+zip":"https://example.org/poem.epub"}}]}""",
                )
            )
        assertEquals("古诗", booklet.items.single().title)
    }

    @Test
    fun localSerialCacheRecheckOfflineAndComic() = runBlocking {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:" + server.localPort + "/"
        val source = site(base)
        val comic = site(base + "comic/", true)
        val next = java.util.concurrent.atomic.AtomicBoolean(false)
        val image =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap.createBitmap(390, 610, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(Color.BLUE) }
                        .compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                .toByteArray()
        val worker =
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket =
                        try {
                            server.accept()
                        } catch (_: IOException) {
                            break
                        }
                    runCatching {
                        socket.use { connection ->
                            val input = connection.getInputStream().bufferedReader()
                            val path =
                                input.readLine()?.split(" ")?.getOrNull(1)?.substringBefore('?')
                                    ?: return@use
                            while (!input.readLine().isNullOrEmpty()) {}
                            val body =
                                when (path) {
                                    "/find" ->
                                        "<div class='book'><a href='/entry'>风起</a><i class='author'>小树</i></div>"
                                    "/entry" ->
                                        "<section id='toc'><a href='/one'>一</a><a href='/two'>二</a>" +
                                            if (next.get()) "<a href='/three'>三</a></section>"
                                            else "</section>"
                                    "/one" ->
                                        "<article><p>风起了。移除这一段</p><img src='/a.png'/><img src='/b.png'/></article>"
                                    "/two" -> "<article><p>船靠岸。</p><img src='/c.png'/></article>"
                                    else -> "<article><p>月亮出来了。</p></article>"
                                }
                            val bytes = if (path.endsWith(".png")) image else body.toByteArray()
                            val out = connection.getOutputStream()
                            out.write(
                                ("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                                        bytes.size +
                                        "\r\n\r\n")
                                    .toByteArray()
                            )
                            out.write(bytes)
                            out.flush()
                        }
                    }
                }
            }
        try {
            Sources.change(c, listOf(source, comic))
            val gathered = mutableMapOf<String, Int>()
            val disabled = site(base + "disabled/").modified { put("enabled", false) }
            Catalog.federated(c, listOf(source, disabled, comic, source), "风") { s, l, e ->
                assertNull(e)
                gathered[s.id] = l!!.items.size
            }
            assertEquals(mapOf(source.id to 1, comic.id to 1), gathered)
            val hit = Catalog.find(c, source, "风").items.single()
            val toc = WebRules.chapters(c, source, hit.url)
            assertEquals(2, toc.size)
            val novel = Serials.add(c, source, hit, toc, 0)
            assertTrue(ReaderStore.content(c, novel, 0).contains("风起了。"))
            assertFalse(ReaderStore.content(c, novel, 0).contains("移除"))
            ReaderStore.remember(c, novel, 1)
            next.set(true)
            assertEquals(1, Serials.update(c, novel.id))
            val updated = ReaderStore.load(c, novel.id)
            assertEquals(1, updated.page)
            assertEquals(3, updated.pages.size)
            Serials.cache(c, updated, -1) {}
            val pic = Serials.add(c, comic, hit.copy(title = "蓝色海岸"), toc, 0)
            Serials.cache(c, pic, -1) {}
            val complete = ReaderStore.load(c, pic.id)
            assertEquals(3, complete.pages.size)
            val broken=File(ReaderStore.folder(c,complete.id),complete.pages[1].src)
            broken.writeBytes(byteArrayOf(9,8,7))
            assertNull(ReaderStore.image(c,complete,complete.pages[1].src,180))
            Serials.page(c,complete,1)
            assertEquals(image.size.toLong(),broken.length())
            server.close()
            assertTrue(ReaderStore.content(c, updated, 2).contains("月亮"))
            assertNotNull(ReaderStore.image(c, complete, complete.pages[1].src, 240))
            val out = File(c.cacheDir, "离线测试.cbz")
            Serials.export(c, complete, Uri.fromFile(out))
            assertEquals(3, ZipFile(out).use { it.size() })
            ReaderStore.rememberAt(c,complete,page=1,offset=480,location="strip/1080",percent=66)
            ShelfFolders.assign(c,listOf(complete),"图漫离线回归",Membership.ADD)
            val reopened=ReaderStore.load(c,complete.id)
            assertEquals(1,reopened.page)
            assertEquals(320,PageAnchor.offset(Pointer(1,reopened.location,offset=reopened.offset),720))
            assertEquals(1,PageAnchor.keepPage(0,2,reopened.page,3))
            assertEquals(2,PageAnchor.keepPage(2,2,1,3))
            ShelfFolders.assign(c,listOf(complete),"图漫离线回归",Membership.REMOVE)
            ReaderStore.remove(c, updated)
            ReaderStore.remove(c, complete)
        } finally {
            server.close()
            worker.join(2500)
            Sources.change(c, emptyList(), setOf(source.id, comic.id))
        }
        Unit
    }

    @Test fun legadoDivisionRulesAndScopedSelection():Unit=runBlocking {
        val example=JSONArray()
            .put(JSONObject().put("id",19).put("name","中文").put("rule","^第.{1,3}章.*")
                .put("volumeRule","^卷.{1,5}$").put("example","第一章").put("serialNumber",2))
            .put(JSONObject().put("id",19).put("name","数字").put("chapterRule","^第[0-9]章.*").put("serialNumber",0))
            .put(JSONObject().put("name","重复").put("chapterRule","^第[0-9]章.*"))
            .put(JSONObject().put("name","不完整").put("chapterRule","("))
            .put(JSONObject().put("name","空匹配").put("chapterRule",".*"))
        val preview=TxtRules.read(c,example.toString())
        val items=preview.rules
        assertEquals(5,preview.total)
        assertEquals(2,preview.skipped)
        assertEquals(1,preview.duplicate)
        assertEquals(listOf("数字","中文"),items.map {it.name})
        assertEquals(2,items.map {it.id}.distinct().size)
        assertEquals(items,TxtRules.parse(TxtRules.export(items).toString()).rules)
        assertEquals(items,TxtRules.combine(items,items))
        val sample="第1章 山水\n"+"风".repeat(1150)+"\n第2章 春日\n"+"风".repeat(1150)
        assertEquals("数字",TxtRules.select(items,sample)?.first?.name)
        assertEquals("中文",TxtRules.select(items.mapIndexed {i,t->t.copy(enable=i!=0)},sample)?.first?.name)
        assertNull(TxtRules.select(items,"第1章 山水\n第2章 春日"))
        val before=TxtRules.saved(c)
        try {
            TxtRules.save(c,before,items)
            TxtRules.merge(c,TxtRules.archive(c))
            assertEquals(items,TxtRules.saved(c))
            assertTrue(runCatching{TxtRules.save(c,emptyList(),emptyList())}.isFailure)
        }finally{TxtRules.save(c,TxtRules.saved(c),before)}
    }

    @Test fun splitAndRejoinKeepTheExactParagraphAndRepeatedQuote():Unit=runBlocking {
        val quote="湖面倒映着小舟"
        val raw="第一章 日光\n"+(1..500).joinToString("\n"){n->
            "第"+n+"行，"+quote+"。一叶轻帆在远处，一行白鹭飞向山谷。"
        }
        val book=local("重新分章锚点.txt",raw)
        try{
            val text=ChapterText.read(c,book,0)
            val start=text.body.indexOf(quote,text.body.indexOf("第439行"))
            assertTrue(start>8000)
            val mark=Jot(Pointer(0,text.cfi(start,start+quote.length)),quote,note="仅这一处")
            Notebook.save(c,book,listOf(mark))
            ReaderStore.rememberAt(c,book,0,location=text.cfi(start),percent=82)
            val split=Division("UTF-8","^第.{1,3}章.*",4000,"^卷.+")
            val divided=TextIndex.apply(c,book,split)
            assertTrue(divided.page>=2)
            assertEquals(split,TextIndex.setting(c,divided))
            fun verify(v:Volume) {
                val output=ChapterText.read(c,v,v.page)
                val here=requireNotNull(output.range(v.location)).first
                val note=Notebook.all(c,v).single()
                val range=requireNotNull(output.range(note.point.cfi))
                assertEquals(v.page,note.point.section)
                assertEquals(here,range.first)
                assertTrue(output.body.substring(0,here).endsWith("第439行，"))
                assertEquals(quote,output.body.substring(range))
                assertEquals(mark.id,note.id)
                assertEquals(82,v.percent)
            }
            verify(divided)
            val joined=TextIndex.apply(c,divided,Division("UTF-8"))
            assertEquals(1,joined.pages.size)
            verify(joined)
            assertEquals(raw,ReaderStore.file(c,joined.id).readText())
        }finally{ReaderStore.remove(c,book)}
    }

    @Test
    fun txtRebuildAndInvalidRuleRollback() = runBlocking {
        val v = local("分章检验.txt", "01. 雨天\n长街在雨中。\n02. 清晨\n早餐在车站。\n03. 午后\n日影向西。")
        val split=Division("UTF-8","",4000)
        assertEquals(split,Division.parse(split.json()))
        assertEquals(48000,Division.parse(null).limit)
        val long=local("长章检验.txt","第一章 开篇\n"+"雨".repeat(12200)+"尾声")
        try {
            assertTrue(TextIndex.preview(c,long,split).size>=4)
            val divided=TextIndex.apply(c,long,split)
            assertTrue(ReaderStore.content(c,divided,divided.pages.lastIndex).contains("尾声"))
        }finally { ReaderStore.remove(c,long) }
        val setting = Division("UTF-8", TextIndex.presets[1].second)
        assertEquals(3, TextIndex.preview(c, v, setting).size)
        Notebook.save(c, v, listOf(Jot(Pointer(), "早餐在车站。", "笔记")))
        val new = TextIndex.apply(c, v, setting)
        assertEquals(3, new.pages.size)
        assertEquals(1, Notebook.all(c, new).single().point.section)
        assertTrue(runCatching { TextIndex.apply(c, new, Division("自动", "(")) }.isFailure)
        assertTrue(ReaderStore.content(c, ReaderStore.load(c, v.id), 2).contains("日影向西"))
        ReaderStore.remove(c, new)
        Unit
    }
    @Test fun substitutionsKeepRawAnchorsThroughRemovalReorderAndRestore():Unit=runBlocking {
        val v=local("替换定位回归.txt","第一章 漫步\n开头的标识前言，林间的小径尽头有一只灰鸽。\n雨落在屋顶上。\n最后一行")
        val first=BookFilter("清理前言","开头的标识前言，","")
        val later=BookFilter("补充","林间","绿意融融的树林中")
        val same=BookFilter("另一处","林间","远处")
        val original=ChapterText.read(c,v,0)
        val start=original.body.indexOf("灰鸽")
        assertTrue(start>=0)
        val at=original.cfi(start,start+2)
        val note=Jot(Pointer(0,at),text="灰鸽",note="锚点")
        Notebook.save(c,v,listOf(note))
        val exact=ChapterInput.load(c,v,0)
        val plan=FilterPlan(own=listOf(first,later,same),priority=listOf(first.id,later.id,same.id))
        try {
            assertEquals(later.name,ReadingCleanup.visible(c,v,plan).single {it.id==same.id}.conflict)
            assertEquals(plan,FilterPlan.read(plan.json()))
            fun assertQuote() {
                val shown=ChapterText.read(c,v,0)
                val span=checkNotNull(shown.range(Notebook.all(c,v).single().point.cfi))
                assertEquals("灰鸽",shown.body.substring(span))
                assertEquals(at,shown.cfi(span.first,span.last+1))
            }
            plan.save(c,v.id)
            val view=ChapterText.read(c,v,0)
            assertTrue(view.body.contains("绿意融融的树林中"))
            assertFalse(view.body.contains("前言"))
            assertQuote()
            val edited=plan.copy(fixes=mapOf(exact.id to ChapterFix(true,mapOf(1 to "雨声未歇。"))))
            edited.save(c,v.id)
            assertQuote()
            assertTrue(ChapterText.read(c,v,0).body.indexOf("最后一行")<ChapterText.read(c,v,0).body.indexOf("灰鸽"))
            assertTrue(BookFiles.html(c,v,0,reading=true).contains("雨声未歇"))
            assertTrue(BookFiles.html(c,v,0).contains("雨落在屋顶上"))
            assertNull(ChapterInput(exact.title,exact.content+"更新").change(edited))
            plan.copy(blocked=setOf(later.id)).save(c,v.id)
            assertTrue(ChapterText.read(c,v,0).body.contains("远处"))
            assertQuote()
            plan.copy(enabled=false).save(c,v.id)
            assertEquals(original.body,ChapterText.read(c,v,0).body)
            assertQuote()
            assertTrue(runCatching { BookFilter("不合法","a*","b",true).checked() }.isFailure)
        }finally {ReaderStore.remove(c,v)}
    }
    @Test fun activeClockDoesNotReplayTimeAcrossPauses():Unit=runBlocking {
        val v=local("时长暂停测试.txt","第一章 小溪\n是日天晴。\n第二章 远岸\n芦苇正绿。")
        try {
            var credited=0L
            val ledger=ReadingClock {section,seconds->
                credited+=seconds
                ActivityTime.read(c,v.id,section,seconds)
            }
            ledger.sample(0L,0)
            ledger.sample(5300L,1)
            ledger.sample(8100L,null)
            ledger.sample(8100L,null)
            ledger.sample(98100L,1)
            ledger.sample(100100L,1)
            ledger.sample(100100L,null)
            assertEquals(10L,credited)
            val p=ReaderStore.prefs(c)
            assertEquals(10L,p.getLong(v.id+"seconds",0))
            assertEquals(5L,p.getLong(v.id+"chapter-0",0))
            assertEquals(5L,p.getLong(v.id+"chapter-1",0))
            ShelfFolders.flags(c,listOf(v),"noRecord",true)
            ReaderStore.rememberAt(c,v,page=1,percent=65)
            ActivityTime.read(c,v.id,1,12)
            assertEquals(10L,ReaderStore.load(c,v.id).seconds)
            assertEquals(65,ReaderStore.load(c,v.id).progress)
            ShelfFolders.flags(c,listOf(v),"noRecord",false)
            PrivateShelf.open()
            ShelfFolders.flags(c,listOf(v),"private",true)
            ActivityTime.read(c,v.id,1,12)
            assertEquals(10L,ReaderStore.load(c,v.id).seconds)
            assertFalse(ReaderStore.books(c).any {it.id==v.id})
        }finally {
            ReaderStore.remove(c,v)
            PrivateShelf.lock()
        }
    }
    @Test fun dailyChapterLimitUsesCalendarDaysAndDoesNotTruncateBooks():Unit=runBlocking {
        val day=java.time.LocalDate.of(2024,1,31)
        val pace=ChapterPace(day,3,2,true)
        assertEquals(3,pace.limit(100,0,day.minusDays(5)))
        assertEquals(5,pace.limit(100,0,day))
        assertEquals(65,pace.limit(100,0,java.time.LocalDate.of(2024,3,1)))
        assertEquals(67,pace.limit(100,66,day))
        assertEquals(100,pace.limit(100,0,day.plusYears(8)))
        val full=local("阅读步调.txt",(1..8).joinToString("\n"){ "第"+it+"章 雨天\n新的一天，又下起了雨。" })
        try {
            assertTrue(full.pages.size>=8)
            val book=full.copy(page=1)
            val r=ReadingSession(c,book,this)
            val defaults=r.style
            val now=java.time.LocalDate.now()
            val schedule=ChapterPace(now,0,1,true)
            r.setSchedule(schedule)
            assertEquals(2,r.available)
            assertEquals(2,r.displayCopy().pages.size)
            assertNull(r.adjacentChapter(true))
            r.jump(Pointer(2))
            assertEquals(-1,r.pendingSection)
            assertEquals(r.paceBoundary,r.notice)
            r.event(JSONObject().put("type","toc").put("count",2).put("items",JSONArray()))
            assertEquals(book.pages.size,r.count)
            assertEquals(book.pages.size,ReaderStore.load(c,book.id).pages.size)
            val own=Jot(Pointer(1),note="我的批注")
            r.save(listOf(own,Jot(Pointer(2),note="别章"),Jot(Pointer(1),bookmark=true,note="书签")))
            assertEquals(listOf(own),r.chapterComments())
            r.updatePace(now.plusDays(2))
            assertEquals(3,r.available)
            assertEquals(2,r.adjacentChapter(true)?.index)
            r.separateTurns(true)
            r.set(r.style.copy(animate=!defaults.animate,scrolling=!defaults.scrolling))
            assertEquals(defaults.animate,ReadingStyle.load(c,"main").animate)
            val record=LibraryBooks.record(c,book)
            assertEquals(schedule,ChapterPace.read(record.getJSONObject("pace")))
            assertEquals(BookTurns.from(r.style),BookTurns.read(record.getJSONObject("turns")))
            val reopened=ReadingSession(c,book,this)
            assertEquals(!defaults.animate,reopened.style.animate)
            reopened.separateTurns(false)
            assertEquals(defaults,reopened.style)
            reopened.setSchedule(ChapterPace())
            assertEquals(book.pages,reopened.displayCopy().pages)
            assertEquals(3,Notebook.all(c,book).size)
        } finally {ReaderStore.remove(c,full)}
    }
}
