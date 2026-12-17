package site.litzs.pulse.reader

import site.litzs.pulse.reader.cast.BrowserProgress

import android.content.Context
import androidx.compose.runtime.*
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.*
import site.litzs.pulse.data.*

internal data class Chapter(
    val index: Int,
    val title: String,
    val href: String = "",
    val depth: Int = 0,
)

internal data class Found(val dest: Pointer, val content: String, val excerpt: String = "",
    val anchor: io.legado.app.feature.reader.core.selection.ReaderSearchRequest? = null,
    val expression: Boolean = false)

internal enum class ReaderSheet {
    CONTENTS,
    NOTES,
    LOOKUP,
    SETTINGS,
    TOOLS,
    INFO,
    PACE,
    COMMENTS,
}

internal class ReadingSession(val context: Context, initial: Volume, val scope: CoroutineScope) {
    private var browserRevision = BrowserProgress.revision(initial.id)
    private var preserveAnchor = false
    private var followedPage: Pointer? = null

    // A stale onPause/onDispose (and the 550 ms layout debounce) must not rewind
    // another reader. Consume the new position only with an unobstructed reader.
    fun receiveBrowserPosition() = synchronized(BrowserProgress) {
        val current = BrowserProgress.revision(book.id)
        if (current != browserRevision && !savingEdition) {
            val target = ReadingLocation.of(ReaderStore.progress(context, book))
            acceptProgress(target)
            browserRevision = current
            preserveAnchor = true
            followedPage = null
            rememberFollowedPage()
            message("已接续网页阅读进度")
        }
    }

    fun rememberFollowedPage() {
        if (preserveAnchor && !busy && followedPage == null) followedPage = layoutPoint
    }

    val cast = site.litzs.pulse.reader.cast.ReadingCast()
    var book by mutableStateOf(initial)
    // Session-scoped and byte-bounded. Never keep a previous book in a process-wide cache.
    private val images = object : android.util.LruCache<String, android.graphics.Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).coerceIn(8L shl 20, 48L shl 20).toInt()
    ) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }
    suspend fun image(src: String, width: Int): android.graphics.Bitmap? {
        val key = "$version/$width/$src"
        return images.get(key) ?: ReaderStore.image(context, book, src, width)?.also { images.put(key, it) }
    }
    fun clearImages() { images.evictAll() }

    private val general =
        if (initial.kind == "PDF") "pdf" else if (initial.comic) "comic" else "main"
    var individual by mutableStateOf(ReadingStyle.hasBook(context, initial.id))
        private set

    private val profile
        get() = if (individual) book.id else general

    private fun readStyle() =
        ReadingStyle.load(context, profile).let {
            if (book.kind in listOf("TXT", "连载")) it.copy(original = false) else it
        }

    private var localTurns by mutableStateOf(if(individual)null else BookTurns.get(context,initial.id))
    val turnsOnly get()=localTurns!=null
    private var sharedTurns=BookTurns.from(ReadingStyle.load(context,general))
    var style by mutableStateOf(readStyle().let { base->localTurns?.applyTo(base)?:base })
        private set

    val native get()=book.kind in setOf("TXT","连载") && style.nativePages &&
        !style.scrolling && !style.vertical && !style.original && style.convert==0 && style.clean.isBlank()
    val moves = kotlinx.coroutines.channels.Channel<NativeMove>(48)
    private fun absoluteMove(dest:NativeMove){
        // Explicit seeks supersede older queued taps. Ordinary taps still run in order.
        while(moves.tryReceive().isSuccess){ }
        moves.trySend(dest)
    }
    var nativeMark by mutableStateOf<String?>(null)
    private val jumpStack = ArrayDeque<Pointer>()
    fun previousLocation() {
        if(!native)port.send("history")
        else jumpStack.removeLastOrNull()?.let{
            absoluteMove(NativeMove.To(it))
            history=jumpStack.isNotEmpty()
        }
    }
    var port by mutableStateOf(ReaderPort())
    var position by
        mutableStateOf(
            Pointer(
                initial.page,
                initial.location,
                initial.progress,
                initial.pages[initial.page].title,
                offset = initial.offset,
            )
        )
    var visible by mutableStateOf(false)
    var page by mutableStateOf<ReaderSheet?>(null)
    var busy by mutableStateOf(!initial.fixed)
    var error by mutableStateOf("")
    var notice by mutableStateOf("")
    var version by mutableIntStateOf(0)
    var fallback by mutableStateOf(false)
    var chapters by mutableStateOf(initial.pages.mapIndexed { i, leaf -> Chapter(i, leaf.title) })
    private var activeHref by mutableStateOf("")
    var count by mutableIntStateOf(initial.pages.size)
    val supportsPace get()=book.kind=="TXT" || book.kind=="连载"
    var pace by mutableStateOf(ChapterPace.load(context,initial.id))
        private set
    var available by mutableIntStateOf(if(supportsPace)pace.limit(count,initial.page) else count)
        private set
    val paced get()=supportsPace && pace.active
    val restricted get()=paced && available<count
    val lastPercent get()=if(restricted) available*100f/count else 100f
    val paceLabel get()=if(paced)"今日可读 "+available+" / "+count+" 章" else "已关闭"
    val paceBoundary get()="已读到今日开放的最后一章，可在阅读工具中调整模拟阅读"
    fun setSchedule(next:ChapterPace) {
        pace=next
        next.save(context,book.id)
        updatePace()
    }
    fun updatePace(date:java.time.LocalDate=java.time.LocalDate.now()) {
        if(!supportsPace)return
        val next=pace.limit(count,position.section,date)
        if(next==available)return
        available=next
        finishResults()
        results.clear()
        searchStatus=""
        auto=false
        reload(fallback)
    }
    // Render only today's pages. Do not pass this projection to the persistent store.
    fun displayCopy()=if(restricted)book.copy(pages=book.pages.take(available)) else book
    fun chapterComments()=notes.filter { !it.bookmark && it.note.isNotBlank() &&
        it.point.section==position.section }.sortedBy { it.created }

    // A single EPUB spine file can hold many anchored chapters. The physical section
    // is still used to store positions and annotations, never the menu row number.
    fun chapterIndex(): Int {
        if (activeHref.isNotBlank()) {
            chapters.indexOfFirst { it.href == activeHref }.takeIf { it >= 0 }?.let { return it }
        }
        if (book.kind == "EPUB" && activeHref.isEmpty() && position.title == "卷首") return -1
        chapters.indexOfFirst { it.index == position.section && it.title == position.title }
            .takeIf { it >= 0 }?.let { return it }
        return chapters.indexOfFirst { it.index == position.section }
    }

    fun adjacentChapter(forward: Boolean): Chapter? {
        if (book.kind == "EPUB" && !fallback && chapters.size > 1) {
            val here = chapterIndex()
            if (here >= 0) {
                chapters.getOrNull(here + if (forward) 1 else -1)?.let { return it }
            } else {
                (if (forward) chapters.firstOrNull { it.index >= position.section }
                    else chapters.lastOrNull { it.index < position.section })?.let { return it }
            }
        }
        val step = if (book.fixed && style.pair && !style.strip) 2 else 1
        val next = position.section + if (forward) step else -step
        return if (next in 0 until available) Chapter(next, "") else null
    }

    fun goChapter(chapter: Chapter?) {
        if (chapter == null) message("已到书籍边界")
        else jump(Pointer(chapter.index), chapter.href)
    }
    var notes by mutableStateOf(Notebook.all(context, initial))
    var draft by mutableStateOf<Jot?>(null)
    var filterSeed by mutableStateOf<String?>(null)
    var selection by mutableStateOf<Jot?>(null)
    var footnote by mutableStateOf<Pair<String, String>?>(null)
    var external by mutableStateOf("")
    var history by mutableStateOf(false)
    var auto by mutableStateOf(false)
    var jumping by mutableStateOf<Pointer?>(null)
    var query by mutableStateOf("")
    var matching by mutableStateOf(false)
    var results = mutableStateListOf<Found>()
    var resultIndex by mutableIntStateOf(-1)
        private set
    private var searchOrigin by mutableStateOf<Pointer?>(null)
    val browsingResults get()=searchOrigin!=null && resultIndex in results.indices

    fun finishResults(returnToOrigin:Boolean=false) {
        val dest=searchOrigin
        stopSearch()
        resultIndex=-1
        searchOrigin=null
        if(returnToOrigin && dest!=null) jump(dest,track=false)
    }

    fun stepResult(amount:Int) {
        if(!browsingResults || busy || pendingSection>=0)return
        val next=resultIndex+amount
        if(next in results.indices)openResult(results[next],next)
    }
    var searchStatus by mutableStateOf("")
    var searchHere by mutableStateOf(false)
    var matchCase by mutableStateOf(false)
    var regexSearch by mutableStateOf(false)
    var viewingPicture by mutableStateOf(false)
    var pendingSection by mutableIntStateOf(-1)
    var changeAt by mutableIntStateOf(-1)
    val editions=EditionLookup(context.applicationContext,scope,initial.id)
    var savingEdition=false
    fun swap(at:Int=position.section) {
        if(savingEdition || !book.online || at !in book.pages.indices)return
        auto=false
        visible=false
        page=null
        pendingSection=-1
        persist(false)
        changeAt=at
    }
    fun applyEdition(changed:Volume) {
        require(changed.id==book.id)
        editions.clear()
        finishResults()
        results.clear()
        searchStatus=""
        changeAt=-1
        book=changed
        chapters=changed.pages.mapIndexed {i,leaf->Chapter(i,leaf.title)}
        count=changed.pages.size
        pace=ChapterPace.load(context,changed.id)
        available=if(supportsPace)pace.limit(count,changed.page) else count
        position=Pointer(changed.page,changed.location,changed.progress,
            changed.pages[changed.page].title,offset=changed.offset)
        notes=Notebook.all(context,changed)
        visible=false
        pendingSection=-1
        clearImages()
        if(changed.fixed) {version++;jumping=position;busy=false;error=""} else reload(fallback)
        if(!java.io.File(ReaderStore.folder(context,changed.id),changed.pages[changed.page].src).isFile)
            pendingSection=changed.page
        message("已切换至 "+changed.pages[changed.page].title)
    }
    // A confirmed remote position takes effect immediately. Rebuild the renderer
    // from this anchor so a later onPause cannot persist the old visible page.
    fun acceptProgress(next:ReadingLocation) {
        if(next.page !in book.pages.indices || SectionKey.stable(book,next.page)!=next.section)return
        val fresh=ReaderStore.progress(context,book)
        if(ReadingLocation.of(fresh).copy(at=next.at)!=next)return
        auto=false
        finishResults()
        page=null
        visible=false
        pendingSection=-1
        book=fresh
        available=if(supportsPace)pace.limit(count,next.page) else count
        position=Pointer(next.page,next.cfi,next.percent,book.pages[next.page].title,offset=next.offset)
        if(book.fixed) {
            jumping=position
            error=""
            busy=false
        } else reload(fallback)
        if(book.online && !java.io.File(ReaderStore.folder(context,book.id),book.pages[next.page].src).isFile)
            pendingSection=next.page
        message("已定位到服务器上的阅读位置")
    }

    fun applyDirectory(fresh:Volume) {
        check(book.online && fresh.id==book.id && fresh.pages.isNotEmpty())
        val old=position
        val src=book.pages[old.section].src
        val dest=fresh.pages.indexOfFirst {it.src==src}.takeIf {it>=0}?:fresh.page
        val changed=fresh.pages!=book.pages
        book=fresh
        if(!changed)return
        editions.clear()
        finishResults()
        results.clear()
        searchStatus=""
        chapters=fresh.pages.mapIndexed {i,leaf->Chapter(i,leaf.title)}
        count=fresh.pages.size
        available=if(supportsPace)pace.limit(count,dest) else count
        position=old.copy(section=dest,title=fresh.pages[dest].title,percent=fresh.progress)
        notes=Notebook.all(context,fresh)
        if(fresh.fixed){version++;jumping=position} else reload(fallback)
    }

    private var token = 0
    private var searchJob: Job? = null
    private var oldCfi = ""
    val currentMark
        get() =
            notes.firstOrNull {
                it.bookmark &&
                    (it.point.same(position) || (native&&nativeMark==it.id) ||
                        (it.id.startsWith("legacy-") && it.point.section == position.section))
            }

    val foreground
        get() = if (book.fixed) androidx.compose.ui.graphics.Color.White else style.stock.foreground

    val background
        get() =
            if (book.fixed) androidx.compose.ui.graphics.Color(0xff17191d)
            else style.stock.background

    private fun paintNotes() =
        JSONArray().apply { notes.filterNot { it.bookmark }.forEach { put(it.json()) } }

    fun config() =
        packet(
            "init",
            "section" to layoutPoint.section,
            "location" to layoutPoint.cfi,
            "offset" to layoutPoint.offset,
            "style" to style.json(),
            "notes" to paintNotes(),
            "paint" to JSONArray(Notebook.paint),
            "fallback" to fallback,
        )

    private var trialStart by mutableStateOf<ReadingStyle?>(null)
    private var trialPoint:Pointer?=null
    // Reflow snaps to a page boundary. Always measure from the same original passage in a trial.
    val layoutPoint get()=trialPoint?:position
    var inspecting by mutableStateOf(false)
    val previewing get()=trialStart!=null
    var leftReserve=0f
    var rightReserve=0f
    fun reserved(x:Float)=x<leftReserve || x>1f-rightReserve

    fun preview(s:ReadingStyle=style){
        if(trialStart==null) {
            trialPoint=position
            trialStart=style
        }
        val adjusted=s.copy(clean=style.clean,original=s.original && book.kind !in setOf("TXT","连载"),
            volume=style.volume,pageKeys=style.pageKeys)
        set(adjusted)
    }
    fun cancelPreview(){
        val first=trialStart?:return
        inspecting=false
        position=layoutPoint
        set(first)
        trialPoint=null
        trialStart=null
    }
    fun acceptPreview(onlyHere:Boolean) {
        if(trialStart==null)return
        if(onlyHere){
            individual=true
            clearTurns()
        }
        saveProfile()
        inspecting=false
        trialPoint=null
        trialStart=null
    }
    fun set(s: ReadingStyle) {
        if (s == style) return
        // Key changes don't alter pagination. In particular, don't reflow a scrolling document.
        if (s.copy(volume=style.volume,pageKeys=style.pageKeys) == style) {
            style = s
            if (!previewing) s.saveKeys(context, profile)
            return
        }
        val wasNative=native
        val rotate = style.vertical != s.vertical || style.original != s.original
        style = s
        if(!previewing)saveProfile()
        if (!book.fixed) {
            if (rotate || wasNative!=native) reload(fallback) else if(!native)port.send("style", "style" to style.json())
        }
    }

    fun reset(s: ReadingStyle) {
        set(s)
    }

    private fun clearTurns() {
        localTurns=null
        BookTurns.remove(context,book.id)
    }
    fun separateTurns(enabled:Boolean) {
        if(individual || previewing || enabled==turnsOnly)return
        if(enabled) {
            sharedTurns=BookTurns.from(style)
            localTurns=sharedTurns
            sharedTurns.save(context,book.id)
        } else {
            clearTurns()
            set(sharedTurns.applyTo(style))
        }
    }
    private fun saveProfile() {
        if(!turnsOnly)style.save(context,profile)
        else {
            val changed=BookTurns.from(style)
            if(changed!=localTurns) {
                changed.save(context,book.id)
                localTurns=changed
            }
            sharedTurns.applyTo(style).save(context,general)
        }
    }

    fun isolate(enable: Boolean) {
        if (enable == individual || previewing) return
        individual = enable
        if (enable) { clearTurns();style.save(context, book.id) }
        else {
            ReadingStyle.remove(context, book.id)
            val previous = style
            val wasNative=native
            style = readStyle()
            if (!book.fixed) {
                if (wasNative!=native || style.vertical != previous.vertical || style.original != previous.original)
                    reload(fallback)
                else if(!native)port.send("style", "style" to style.json())
            }
        }
    }

    fun reload(plain: Boolean = false) {
        stopSearch()
        history=false
        jumpStack.clear()
        while(moves.tryReceive().isSuccess) { }
        fallback = plain
        error = ""
        busy = true
        port = ReaderPort()
        version++
    }

    fun message(text: String) {
        notice = text
    }

    fun persist(final: Boolean): Unit = synchronized(BrowserProgress) {
        if(savingEdition || BrowserProgress.revision(book.id) != browserRevision) return@synchronized
        val p = layoutPoint
        if (book.pages.isEmpty()) return@synchronized
        if (preserveAnchor) {
            if (busy || followedPage == null || followedPage?.same(p) == true) return@synchronized
            preserveAnchor = false
        }
        ReaderStore.rememberAt(
            context,
            book,
            p.section,
            p.offset,
            notify = final,
            location = p.cfi,
            percent = p.percent,
            opened = true,
        )
    }

    fun save(list: List<Jot>) {
        notes = list
        Notebook.save(context, book, notes)
        if (!book.fixed && !native) port.send("notes", "notes" to paintNotes())
        endSelection()
    }

    fun endSelection() {
        selection = null
        if (!book.fixed && !native) port.send("deselect")
    }

    fun mark() {
        val now = currentMark
        save(
            if (now != null) notes - now
            else notes + Jot(position, position.excerpt, bookmark = true)
        )
        message(if (now == null) "已添加书签" else "已移除书签")
    }

    fun jump(p: Pointer, href: String = "", hit: Boolean = false, track:Boolean=true) {
        if(restricted && p.section>=available) {
            auto=false
            message(paceBoundary)
            return
        }
        auto = false
        visible = false
        page = null
        if (
            book.online &&
                p.section in book.pages.indices &&
                !java.io
                    .File(ReaderStore.folder(context, book.id), book.pages[p.section].src)
                    .isFile
        ) {
            pendingSection = p.section
            return
        }
        if (native) {
            if(track){
                if(jumpStack.size >= 40)jumpStack.removeFirst()
                jumpStack.addLast(position)
                history=true
            }
            absoluteMove(NativeMove.To(p,hit))
        } else if (book.fixed) jumping = p.copy(section = p.section.coerceIn(0, count - 1))
        else
            port.send(
                "go",
                "section" to p.section.coerceIn(0, count - 1),
                "cfi" to p.cfi,
                "href" to href,
                "hit" to hit,
            )
    }

    fun seek(value: Int) {
        if(restricted && value>lastPercent.roundToInt()){message(paceBoundary);return}
        if (book.fixed) jump(Pointer(((count - 1) * value / 100f).roundToInt()))
        else if(native) {
            val fraction=value.coerceIn(0,100)*count/100f
            val i=fraction.toInt().coerceIn(0,available-1)
            absoluteMove(NativeMove.Fraction(i,fraction-i))
        } else port.send("percent", "value" to if(restricted)(value*100.0/lastPercent).coerceIn(0.0,100.0) else value)
    }

    fun turn(forward: Boolean) {
        if (
            page != null ||
                draft != null ||
                busy ||
                viewingPicture ||
                pendingSection >= 0 ||
                error.isNotEmpty()
        )
            return
        if (book.fixed) {
            val step = if (style.pair && !style.strip) 2 else 1
            val next = position.section + if (forward) step else -step
            if (next in 0 until count) jumping = Pointer(next)
            else {
                auto = false
                message(if (forward) "已经到末页" else "已经在首页")
            }
        } else if(native)moves.trySend(NativeMove.By(if(forward)1 else -1))
        else port.send("turn", "next" to forward)
    }

    fun tap(x: Float, y: Float) {
        if(reserved(x))return
        if (selection != null) {
            endSelection()
            return
        }
        if (auto) {
            auto = false
            visible = true
            return
        }
        if (visible) {
            visible = false
            return
        }
        if(style.tap==3){
            when(actionGrid(style.tapZones).actionAt(x,y,1f,1f).legacyValue){
                0 -> visible=true
                1 -> turn(true)
                2 -> turn(false)
                3,4 -> {
                    goChapter(adjacentChapter(actionGrid(style.tapZones).actionAt(x,y,1f,1f).legacyValue==3))
                }
                7 -> mark()
                10 -> page=ReaderSheet.CONTENTS
                11 -> page=ReaderSheet.LOOKUP
            }
            return
        }
        val fraction = if (style.tap == 1) y else x
        if (style.tap == 2 || fraction in 0.30f..0.70f || (book.fixed && style.strip))
            visible = true
        else {
            val reversed = if (book.fixed) style.reverse else style.vertical && !style.original
            turn((fraction > 0.5f) xor (style.tap == 0 && reversed))
        }
    }

    fun stopSearch() {
        token++
        matching = false
        searchJob?.cancel()
        if (!book.fixed && !native) port.send("stop")
    }

    fun openResult(row: Found,index:Int=results.indexOf(row)) {
        stopSearch()
        if(index !in results.indices)return
        val captured=book
        val stamp=token
        fun go(dest:Pointer) {
            if (stamp!=token || captured.id!=book.id)return
            if(searchOrigin==null)searchOrigin=position
            resultIndex=index
            jump(dest,hit=true,track=false)
        }
        if(!native || row.anchor==null){go(row.dest);return}
        searchJob=scope.launch {
            val result=try {
                withContext(Dispatchers.IO) { locateResult(ChapterText.read(context,captured,row.dest.section),row) }
            } catch (e:CancellationException) { throw e } catch (_:Exception) { null }
            if (book.id==captured.id && token==stamp) {
                if(result!=null)go(result)
                else {searchStatus="正文有变化，请重新查找";message(searchStatus)}
            }
        }
    }

    fun search() {
        val needle = query.trim().take(120)
        if (needle.isEmpty()) return
        finishResults()
        results.clear()
        matching = true
        searchStatus = "正在搜索…"
        if(native) {
            val stamp=token
            val range=if(searchHere)position.section..position.section else 0 until available
            searchJob=scope.launch {
                try{
                    val summary=findText(context,book,range,needle,matchCase,regexSearch) { hits ->
                        if(stamp==token)results.addAll(hits)
                    }
                    if(stamp==token)searchStatus=summary.label()
                } catch(e:CancellationException){throw e}
                catch(_:com.google.re2j.PatternSyntaxException){searchStatus="请检查正则表达式，使用 RE2 语法"}
                catch(_:Exception){searchStatus="无法读取本地章节"}
                finally {if(stamp==token)matching=false}
            }
            return
        }
        if (!book.fixed) {
            port.send(
                "search",
                "query" to needle,
                "here" to searchHere,
                "exact" to matchCase,
                "token" to token,
            )
            return
        }
        val exact = matchCase
        val stamp = token
        searchJob =
            scope.launch {
                try {
                    val range =
                        if (searchHere) position.section..position.section else book.pages.indices
                    BookFiles.pdfPages(context, book, range).collect { (i, text) ->
                        ensureActive()
                        val loc = text.indexOf(needle, ignoreCase = !exact)
                        if (loc >= 0)
                            results.add(
                                Found(
                                    Pointer(i, title = book.pages[i].title),
                                    text.substring(
                                        max(0, loc - 42),
                                        min(text.length, loc + needle.length + 55),
                                    ),
                                )
                            )
                        searchStatus = "正在检查第 " + (i + 1) + " 页"
                    }
                    searchStatus = "找到 " + results.size + " 页"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    searchStatus = "无法读取此 PDF 的文字层"
                } finally {
                    if (stamp == token) matching = false
                }
            }
    }

    fun event(j: JSONObject) {
        fun s(k: String) = j.optString(k)
        fun point() =
            Pointer(
                j.optInt("section").coerceIn(0, max(0, count - 1)),
                s("cfi"),
                (j.optInt("percent").coerceIn(0, 100)*lastPercent/100f).roundToInt(),
                s("title"),
                s("excerpt"),
                0,
                s("counter"),
            )
        when (s("type")) {
            "cast-page" -> {
                if (cast.active && j.optLong("sequence", -1) == cast.request &&
                    j.optInt("section") == position.section && s("cfi") == position.cfi) {
                    val photos = j.optJSONArray("images")
                    val images = List((photos?.length() ?: 0).coerceAtMost(2)) { i ->
                        photos?.optString(i).orEmpty()
                    }.filter { it.length in 1..1_300_000 }
                    cast.web = site.litzs.pulse.reader.cast.ReadingCast.WebPage(
                        position.section, position.cfi, s("body").take(48_000), images)
                }
            }
            "toc" -> {
                if(restricted)return // Never replace the real table of contents with a partial one.
                val arr = j.optJSONArray("items") ?: return
                count = j.optInt("count", count).coerceIn(1, 30000)
                available=count
                val new =
                    List(arr.length()) { i ->
                        val row = arr.getJSONObject(i)
                        Chapter(
                            row.optInt("i"),
                            row.optString("label"),
                            row.optString("href"),
                            row.optInt("depth"),
                        )
                    }
                if (new.isNotEmpty()) chapters = new
                if (book.kind in BookFiles.reflow && book.pages.size != count) {
                    val label = chapters.associateBy { it.index }
                    val loaded =
                        book.copy(
                            title =
                                if (book.pages.size == 1)
                                    s("title").ifBlank { book.title }.take(150)
                                else book.title,
                            author = book.author.ifEmpty { s("author").take(100) },
                            pages =
                                List(count) {
                                    Leaf(label[it]?.title ?: "第 " + (it + 1) + " 节", it.toString())
                                },
                        )
                    book = loaded
                    scope.launch(Dispatchers.IO) { ReaderStore.write(context, loaded) }
                }
            }
            "position" -> {
                activeHref = s("tocHref")
                position = point()
                history = j.optBoolean("canBack")
            }
            "selection" -> selection = Jot(point(), s("quote"))
            "unselect" -> selection = null
            "edit" -> draft = notes.find { !it.bookmark && it.point.cfi == s("cfi") }
            "footnote" -> footnote = s("text") to s("href")
            "external" -> external = s("href")
            "picture" -> {
                viewingPicture = j.optBoolean("active")
                visible = false
                auto = false
            }
            "tap" -> tap(j.optDouble("x", .5).toFloat(), j.optDouble("y", .5).toFloat())
            "ready" -> {
                busy = false
                error = ""
            }
            "error" -> {
                viewingPicture = false
                error = s("message")
                busy = false
            }
            "notice" -> message(s("message"))
            "missing" -> if(j.optInt("i") in 0 until available) pendingSection = j.optInt("i") else if(restricted)message(paceBoundary)
            "matches" ->
                if (j.optInt("token") == token) {
                    val rows = j.optJSONArray("rows") ?: return
                    results.addAll(
                        List(rows.length()) { i ->
                            val row = rows.getJSONObject(i)
                            Found(
                                Pointer(
                                    row.optInt("i"),
                                    row.optString("cfi"),
                                    title = row.optString("label"),
                                ),
                                row.optString("text"),
                            )
                        }
                    )
                    searchStatus = "已查 " + j.optInt("progress") + "%  ·  " + results.size + " 处"
                }
            "searched" ->
                if (j.optInt("token") == token) {
                    matching = false
                    searchStatus =
                        if (results.size >= 600) "仅展示前 600 处，请缩小范围"
                        else
                            "找到 " +
                                results.size +
                                " 处" +
                                if (j.optInt("skipped") > 0)
                                    "，" + j.optInt("skipped") + " 节未缓存或无法检索"
                                else ""
                }
        }
    }
}
