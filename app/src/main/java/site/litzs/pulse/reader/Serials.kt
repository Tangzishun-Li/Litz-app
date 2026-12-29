package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import androidx.work.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.ShelfCards

internal object Serials {
    private val locks = ConcurrentHashMap<String, Mutex>()

    private fun lock(id: String) = locks.computeIfAbsent(id) { Mutex() }

    suspend fun <T> exclusive(id: String, block: suspend () -> T): T = lock(id).withLock { block() }

    private fun file(c: Context, id: String) = File(ReaderStore.folder(c, id), "serial.json")

    private fun meta(c: Context, id: String) = JSONObject(file(c, id).readText())

    private fun write(c: Context, id: String, metadata: JSONObject) =
        BookFiles.atomic(file(c, id), metadata.toString().toByteArray())

    private fun source(c: Context, info: JSONObject) =
        Sources.list(c).firstOrNull { it.id == info.field("site") && it.enabled }
            ?: error("此书源已停用或移除，已缓存内容仍可阅读")

    private fun parts(info: JSONObject) = info.getJSONArray("chapters").objects()

    internal fun indexed(info: JSONObject, comic: Boolean): List<Leaf> =
        parts(info).flatMap { chapter ->
            val label = chapter.field("title")
            val active=Editions.effective(chapter)
            val images = active.optJSONArray("images")
            if (comic && images != null && images.length() > 0)
                List(images.length()) { i ->
                    Leaf(label + " · " + (i + 1), "web-" + digest(images.getString(i)), true)
                }
            else listOf(Leaf(label, Editions.fileKey(active), comic))
        }

    private fun record(ch: WebChapter) = JSONObject().put("title", ch.name).put("url", ch.url)

    internal fun indexOf(info: JSONObject, key: String) =
        parts(info).indexOfFirst { ch ->
            val active=Editions.effective(ch)
            val images = active.optJSONArray("images")
            key == Editions.fileKey(active) ||
                images != null &&
                    (0 until images.length()).any { key == "web-" + digest(images.getString(it)) }
        }

    private fun place(v: Volume, pages: List<Leaf>, key: String) =
        pages.indexOfFirst { it.src == key }.takeIf { it >= 0 } ?: v.page.coerceIn(pages.indices)

    private fun commit(c: Context, v: Volume, info: JSONObject) {
        val current = ReaderStore.progress(c, v)
        val pages = indexed(info, v.comic)
        require(pages.isNotEmpty() && pages.size <= 30000) { "目录为空或页数超过 3 万" }
        if (pages != v.pages) {
            val positions = pages.withIndex().associate { it.value.src to it.index }
            val notes = Notebook.all(c, v)
            if (notes.isNotEmpty())
                Notebook.save(
                    c,
                    v,
                    notes.map { entry ->
                        val original = v.pages.getOrNull(entry.point.section)?.src
                        val new = positions[original]
                        if (new != null && new != entry.point.section)
                            entry.copy(point = entry.point.copy(section = new, cfi = ""))
                        else entry
                    },
                )
            val slot = place(current, pages, v.pages[current.page].src)
            ReaderStore.prefs(c)
                .edit()
                .apply {
                    putInt(v.id + "page", slot)
                    if (slot != current.page) remove(v.id + "location")
                    if (slot != current.page || pages.size != v.pages.size) remove(v.id + "percent")
                }
                .apply()
            ReaderStore.write(c, v.copy(pages = pages))
        }
        write(c, v.id, info)
        ReaderStore.rev.value++
    }

    /** Caller holds the per-book writer lock and has checked the edition stamp. */
    internal fun storeImages(c:Context,id:String,info:JSONObject) {
        commit(c,ReaderStore.load(c,id),info)
    }

    /** Restore a catalog without starting any source request or granting script permissions. */
    internal fun exportIndex(c: Context, v: Volume): JSONObject {
        require(v.online)
        return JSONObject(android.util.AtomicFile(file(c,v.id)).readFully().decodeToString())
    }

    // A chapter-only replacement can live on another site with another account.
    // Never offer credentials from the book's default source for that chapter.
    internal class Origin(val site:ReadingSource,val page:String?,val single:Boolean)
    internal fun origin(info:JSONObject,v:Volume,section:Int?,sources:List<ReadingSource>):Origin? {
        val target=section?.let {index->
            val key=v.pages.getOrNull(index)?.src ?: return null
            val entry=indexOf(info,key)
            if(entry<0)return null
            Editions.entry(info,entry)
        }
        val replacement=target?.optJSONObject("using")
        val active=replacement?:info
        val site=sources.firstOrNull { it.id==active.field("site") && it.mode=="legado" }?:return null
        val link=sequenceOf(target?.let {Editions.effective(it).field("url")},active.field("book"))
            .filterNotNull().firstOrNull {SourceSession.sameSite(site,it)}
        return Origin(site,link,replacement!=null)
    }

    internal suspend fun restoreIndex(c: Context, row: JSONObject) {
        val id = row.getString("id")
        val info = row.getJSONObject("serial")
        val comic = row.getString("kind") == "图漫"
        val initialSite=info.field("originSite").ifBlank {info.field("site")}
        val initialBook=info.field("originBook").ifBlank {info.field("book")}
        require(initialSite.matches(Regex("[0-9a-f]{32}")) && id==digest("serial:"+initialSite+"|"+initialBook))
        require(info.field("site").matches(Regex("[0-9a-f]{32}")))
        require(parts(info).size in 1..30000)
        lock(id).withLock {
            if (ReaderStore.meta(c,id).isFile) return@withLock
            val pages = indexed(info,comic)
            require(pages.size in 1..30000)
            val v = Volume(id,row.getString("title").take(150),row.optString("author").take(120),
                if (comic) "图漫" else "连载",row.getLong("at"),pages)
            val dir = ReaderStore.folder(c,id)
            check(dir.mkdirs() || dir.isDirectory)
            write(c,id,info)
            ReaderStore.write(c,v)
            EditionJournal.remember(c,info,id)
        }
    }

    fun id(site:ReadingSource,hit:ShelfHit)=digest("serial:"+site.id+"|"+hit.url)

    // A trial stays in this sheet's memory. Only an explicit add may promote it to a cache file.
    class Trial(val edition:SearchEdition,val chapter:WebChapter,val index:Int,val content:Segment)

    suspend fun trial(c:Context,edition:SearchEdition,chapters:List<WebChapter>,at:Int):Trial =
        withContext(Dispatchers.IO) {
            ensureActive()
            Editions.verify(c,edition.site)
            val chapter=chapters[at]
            val data=WebRules.read(c,edition.site,chapter,chapters.mapTo(hashSetOf()){it.url})
            ensureActive()
            Editions.verify(c,edition.site)
            Trial(edition,chapter,at,data)
        }

    suspend fun add(
        c: Context,
        site: ReadingSource,
        hit: ShelfHit,
        chapters: List<WebChapter>,
        start: Int,
        startReading:Boolean=true,
        trial:Trial?=null,
    ): Volume =
        withContext(Dispatchers.IO) {
            require(start in chapters.indices && chapters.size <= 30000) { "目录为空或章节太多" }
            val id = EditionJournal.resolve(c,id(site,hit))
            lock(id).withLock {
                check(Part.READER.enabled(c)) {"阅读模块已关闭"}
                if (ReaderStore.meta(c, id).exists()) {
                    val existing=ReaderStore.load(c,id)
                    require(!existing.secret || PrivateShelf.unlocked.value) { "请先解锁私密书架" }
                    require(!existing.archived) { "本书已下架，请在书架管理恢复" }
                    return@withLock existing
                }
                if(startReading)ReadingStep.BODY.requireReady(c,site)
                if(trial!=null) {
                    require(startReading && trial.index==start && trial.chapter==chapters[start] &&
                        trial.edition.site.id==site.id && trial.edition.site.ruleVersion==site.ruleVersion &&
                        trial.edition.hit.url==hit.url) {"试读版本已变化，请重新打开"}
                    Editions.verify(c,site)
                }
                val dir = ReaderStore.folder(c, id)
                require(dir.mkdirs() || dir.isDirectory)
                val info =
                    JSONObject()
                        .put("site", site.id)
                        .put("name", site.name)
                        .put("book", hit.url)
                        .put("chapters", JSONArray().apply { chapters.forEach { put(record(it)) } })
                val v =
                    Volume(
                        id,
                        hit.title.take(120),
                        hit.author.take(90),
                        if (site.comic) "图漫" else "连载",
                        System.currentTimeMillis() / 1000,
                        indexed(info, site.comic),
                    )
                if(trial!=null && !site.comic) {
                    val body=trial.content.body
                    require(body.isNotBlank()) {"试读内容为空，请重新打开"}
                    ensureActive()
                    BookFiles.atomic(File(dir,v.pages[start].src),body.toByteArray())
                }
                // Keep the catalog even if the first page is not currently available.
                write(c, id, info)
                ReaderStore.write(c, v)
                ReaderStore.prefs(c)
                    .edit()
                    .putInt(id + "page", start)
                    .putString(id+"origin",site.name).putString(id+"summary",hit.info.take(8192))
                    .putString(id+"searchName",hit.title).putString(id+"searchAuthor",hit.author)
                    .apply { if(startReading) putString("current",id) }
                    .apply()
                ReaderStore.updated(c)
                val ready = ReaderStore.progress(c, v)
                if(startReading && (trial==null || site.comic)) cacheChapter(c, ready, info, site, start, true)
                if (hit.cover.isNotEmpty() && BookNet.mayUse(site, hit.cover)) {
                    try {
                        BookNet.download(c, site, hit.cover, File(dir, "poster"), true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {}
                }
                ReaderStore.rev.value++
                ReaderStore.load(c, id)
            }
        }

    /** A fresh directory may have insertions. Resolve the requested URL against the saved edition
     * before touching progress. A chapter override still uses its own cached file and source. */
    suspend fun openLinkedChapter(c:Context,expected:Volume,edition:SearchEdition,chapter:WebChapter):Volume =
        withContext(Dispatchers.IO) {
            lock(expected.id).withLock {
                fun validate(book:Volume) {
                    check(Part.READER.enabled(c) && !book.secret && !book.archived) {"请重新打开书架"}
                    check(book.pages[book.page].src==expected.pages[expected.page].src &&
                        (book.comic || book.percent==expected.percent) &&
                        book.location==expected.location && book.offset==expected.offset && book.finished==expected.finished) {
                        "阅读位置已变化，请重新选择章节"
                    }
                }
                val book=ReaderStore.load(c,expected.id)
                validate(book)
                val info=meta(c,book.id)
                check(info.field("site")==edition.site.id && info.field("book")==edition.hit.url) {
                    "书架上的版本已变化，请先核对换源"
                }
                val entries=parts(info)
                val at=entries.indices.singleOrNull {entries[it].field("url")==chapter.url}
                    ?: error("本机目录无法唯一对应这一章，请先查更。原进度已保留")
                if(indexOf(info,book.pages[book.page].src)==at)return@withLock book
                val active=Editions.effective(entries[at])
                fun key():String {
                    val image=active.optJSONArray("images")?.optString(0).orEmpty()
                    return if(image.isEmpty())Editions.fileKey(active) else "web-"+digest(image)
                }
                val dir=ReaderStore.folder(c,book.id)
                if(File(dir,key()).length()==0L) {
                    val site=source(c,entries[at].optJSONObject("using") ?: info)
                    if(site.id==edition.site.id)Editions.verify(c,edition.site)
                    cacheChapter(c,book,info,site,at,true,entries)
                }
                ensureActive()
                val current=ReaderStore.load(c,book.id)
                validate(current)
                val target=key()
                val page=current.pages.indices.singleOrNull {current.pages[it].src==target}
                    ?: error("目录已变化，请重新选择")
                check(File(dir,target).length()>0L) {"本章尚未缓存，原进度已保留"}
                ReaderStore.rememberAt(c,current,page=page,offset=0,location="",percent=-1)
                ReaderStore.progress(c,current)
            }
        }

    suspend fun update(c:Context,id:String):Int = try {
        refresh(c,id)
    } catch(e:CancellationException) { throw e }
    catch(e:Exception) {
        ReaderStore.prefs(c).edit().putBoolean(id+"updateFailed",true).apply()
        ReaderStore.rev.value++
        throw e
    } finally {
        if (ReaderStore.prefs(c).getInt(id + "new", 0) > 0)
            ShelfCards.redrawReadingUpdates(c)
    }

    private suspend fun refresh(c: Context, id: String): Int =
        withContext(Dispatchers.IO) {
            lock(id).withLock {
                val v = ReaderStore.load(c, id)
                val info = meta(c, id)
                val site = source(c, info)
                val old = parts(info).associateBy { it.field("url") }
                val current = WebRules.chapters(c, site, info.field("book"),id)
                val added = current.filterNot { it.url in old }
                // Missing chapters can be transient. Do not discard previously downloaded material.
                val fresh = current.associateBy { it.url }
                val rows = JSONArray()
                old.forEach { (url, entry) ->
                    fresh[url]?.let { entry.put("title", it.name) }
                    rows.put(entry)
                }
                added.forEach { rows.put(record(it)) }
                info.put("chapters", rows).put("checked", System.currentTimeMillis())
                commit(c, v, info)
                ReaderStore.prefs(c).edit().putInt(id+"new",v.newChapters+added.size)
                    .putString(id+"origin",site.name).putBoolean(id+"updateFailed",false)
                    .apply {if (added.isNotEmpty())putLong(id+"updateTime",System.currentTimeMillis()/1000)}
                    .apply()
                ReaderStore.rev.value++
                added.size
            }
        }

    private suspend fun cacheChapter(
        c: Context,
        v: Volume,
        info: JSONObject,
        site: ReadingSource,
        i: Int,
        firstOnly: Boolean,
        entries: List<JSONObject> = parts(info),
        chapterUrls: Set<String> = entries.map { it.field("url") }.toSet(),
    ) {
        val dir = ReaderStore.folder(c, v.id)
        val entry = Editions.effective(entries[i])
        val actual=if (entry!==entries[i]) source(c,entry) else site
        val ch = WebChapter(entry.field("title"), entry.field("url"))
        val target = File(dir, Editions.fileKey(entry))
        if (!v.comic && target.isFile) return
        var images = entry.optJSONArray("images")
        if (images == null) {
            val segment = WebRules.read(c, actual, ch, chapterUrls,v.id)
            if (!v.comic) {
                BookFiles.atomic(target, segment.body.toByteArray())
                return
            }
            images = JSONArray(segment.images)
            entry.put("images", images)
            commit(c, v, info)
        }
        for (k in 0 until if (firstOnly) 1 else images.length()) {
            currentCoroutineContext().ensureActive()
            val href = images.getString(k)
            val local = File(dir, "web-" + digest(href))
            if (!local.isFile) {
                BookNet.download(c, actual, href, local, true)
                if (!firstOnly) delay(280)
            }
        }
    }

    suspend fun page(c: Context, v: Volume, i: Int): Volume =
        withContext(Dispatchers.IO) {
            lock(v.id).withLock {
                val info = meta(c, v.id)
                val key = v.pages[i].src
                val current = ReaderStore.load(c, v.id)
                require(current.pages.getOrNull(i)?.src==key) {"目录已更新，请重新打开"}
                val local=File(ReaderStore.folder(c,v.id),key)
                if (local.isFile && local.length()>0 &&
                    (!v.comic || runCatching { BookFiles.bitmap(local,80) }.getOrNull()!=null))return@withLock current
                // An undecodable page remains untouched until the new response was decoded.
                val n=if(v.comic)indexOf(info,key) else i
                require(n>=0) {"请更新目录后重试"}
                val source = source(c, Editions.entry(info,n).optJSONObject("using")?:info)
                if (!v.comic) cacheChapter(c, current, info, source, i, true)
                else {
                    val k = indexOf(info, key)
                    require(k >= 0) { "请更新目录后重试" }
                    val entry = Editions.effective(parts(info)[k])
                    val images = entry.optJSONArray("images")
                    if (images == null) cacheChapter(c, current, info, source, k, true)
                    else {
                        val url =
                            (0 until images.length())
                                .map { images.getString(it) }
                                .first { "web-" + digest(it) == key }
                        BookNet.download(
                            c,
                            source,
                            url,
                            File(ReaderStore.folder(c, v.id), key),
                            true,
                        )
                    }
                }
                ReaderStore.load(c, v.id)
            }
        }

    suspend fun cache(c: Context, v: Volume, n: Int, progress: (String) -> Unit): String =
        withContext(Dispatchers.IO) {
            lock(v.id).withLock {
                val info = meta(c, v.id)
                val site = source(c, info)
                val entries = parts(info)
                val urls = entries.map { it.field("url") }.toSet()
                val count = entries.size
                var current = ReaderStore.load(c, v.id)
                val start = if (n < 0) 0 else indexOf(info, v.pages[v.page].src).coerceAtLeast(0)
                val end = if (n < 0) count else minOf(count, start + n)
                for (i in start until end) {
                    ensureActive()
                    val needsIndex = v.comic && Editions.effective(entries[i]).optJSONArray("images") == null
                    val cached =
                        !v.comic &&
                            File(
                                    ReaderStore.folder(c, v.id),
                                    Editions.fileKey(Editions.effective(entries[i])),
                                )
                                .isFile
                    if (!cached || i % 40 == 0 || i + 1 == end)
                        withContext(Dispatchers.Main) {
                            progress("正在缓存 " + (i - start + 1) + " / " + (end - start))
                        }
                    if (!cached) {
                        cacheChapter(c, current, info, site, i, false, entries, urls)
                        if (needsIndex) current = ReaderStore.load(c, v.id)
                        if (i + 1 < end) delay(430)
                    }
                }
                ReaderStore.rev.value++
                "已缓存选定的 " + (end - start) + " 章"
            }
        }

    suspend fun status(c: Context, v: Volume): String =
        withContext(Dispatchers.IO) {
            val info = meta(c, v.id)
            val dir = ReaderStore.folder(c, v.id)
            val cached = v.pages.count { File(dir, it.src).isFile }
            info.field("name") +
                "  ·  已缓存 " +
                cached +
                " / " +
                v.pages.size +
                if (v.comic) " 页" else " 章"
        }

    suspend fun export(c: Context, v: Volume, uri: Uri) =
        withContext(Dispatchers.IO) {
            val dir = ReaderStore.folder(c, v.id)
            require(v.pages.all { File(dir, it.src).isFile }) { "请先缓存全本再导出" }
            val stream = requireNotNull(c.contentResolver.openOutputStream(uri, "wt"))
            if (!v.comic) stream.use { BookTransfer.original(c, v, it) }
            else
                ZipOutputStream(stream.buffered()).use { z ->
                    for ((i, leaf) in v.pages.withIndex()) {
                        ensureActive()
                        val file = File(dir, leaf.src)
                        val options =
                            android.graphics.BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                            }
                        android.graphics.BitmapFactory.decodeFile(file.path, options)
                        val ext =
                            options.outMimeType?.substringAfter('/')?.takeIf {
                                it.matches(Regex("[a-z]{3,5}"))
                            } ?: "jpg"
                        z.putNextEntry(ZipEntry((i + 1).toString().padStart(6, '0') + "." + ext))
                        file.inputStream().use { it.copyTo(z) }
                        z.closeEntry()
                    }
                }
        }

    fun monitoring(c: Context) = ReaderStore.prefs(c).getBoolean("subscriptions", false)

    fun schedule(c: Context, enable: Boolean = monitoring(c)) {
        ReaderStore.prefs(c).edit().putBoolean("subscriptions", enable).apply()
        val manager = WorkManager.getInstance(c)
        if (!enable || !Part.READER.enabled(c)) manager.cancelUniqueWork("book_updates")
        else
            manager.enqueueUniquePeriodicWork(
                "book_updates",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ChapterWatch>(8, TimeUnit.HOURS)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .setRequiresBatteryNotLow(true)
                            .build()
                    )
                    .addTag("part-READER")
                    .build(),
            )
    }
}

class ChapterWatch(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (!Part.READER.enabled(c) || !Serials.monitoring(c)) return Result.success()
        if (!isStopped) ShelfLogic.check(c,ReaderStore.books(c),scheduled=true)
        return Result.success()
    }
}
