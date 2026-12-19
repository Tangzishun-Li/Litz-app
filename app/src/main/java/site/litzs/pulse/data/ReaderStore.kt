package site.litzs.pulse.data

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import site.litzs.pulse.reader.IncomingBook
import android.text.Html
import android.util.AtomicFile
import android.util.Xml
import java.io.*
import java.net.URI
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.zip.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import site.litzs.pulse.reader.*

internal data class Leaf(val title: String, val src: String, val picture: Boolean = false)

internal data class Volume(
    val id: String,
    val title: String,
    val author: String,
    val kind: String,
    val at: Long,
    val pages: List<Leaf>,
    val cover: String = "",
    val marks: Set<Int> = emptySet(),
    val page: Int = 0,
    val offset: Int = 0,
    val location: String = "",
    val percent: Int = -1,
    val shelf: String = "",
    val favorite: Boolean = false,
    val finished: Boolean = false,
    val opened: Long = 0,
    val seconds: Long = 0,
    val customCover: Boolean = false,
    val newChapters: Int = 0,
    val groups:List<String> = listOfNotNull(shelf.takeIf(String::isNotBlank)),
    val series:String = "", val volume:Int=0,
    val archived:Boolean=false, val secret:Boolean=false, val quiet:Boolean=false,
    val updatedAt:Long=0, val failed:Boolean=false, val watch:Boolean=true,
    val sourceName:String="", val tags:String="", val memo:String="", val summary:String="",
    val recordTime:Boolean=true, val syncBook:Boolean=true, val pinned:Boolean=false,
    val plate:Int=-1,
) {
    val progress
        get() =
            when {
                finished -> 100
                percent >= 0 -> percent.coerceAtMost(100)
                pages.isEmpty() -> 0
                else -> (page * 100 / pages.size).coerceIn(0, 100)
            }

    val unread get() = if(finished) 0 else if(opened==0L && progress==0) pages.size else (pages.lastIndex-page).coerceAtLeast(0)
    val online
        get() = kind in setOf("连载", "图漫")

    val fixed
        get() = kind == "PDF" || comic

    val comic
        get() =
            kind != "PDF" &&
                (kind in setOf("CBZ", "图漫") || pages.isNotEmpty() && pages.all { it.picture })
}

internal object ReaderStore {
    val rev = MutableStateFlow(0)
    private const val MB = 1024 * 1024
    private const val MAX_FILE = 640L * MB
    private const val ENTRY = 4 * MB
    private const val LIMIT = 7000

    internal fun root(c: Context) = File(c.filesDir, "shelf").apply { mkdirs() }

    internal fun folder(c: Context, id: String): File {
        require(id.matches(Regex("[0-9a-f]{32}")))
        return File(root(c), id)
    }

    internal fun prefs(c: Context) = c.getSharedPreferences("shelf", 0)

    fun last(c: Context) = prefs(c).getString("current", "").orEmpty()

    internal fun file(c: Context, id: String) = File(folder(c, id), "source")

    internal fun meta(c: Context, id: String) = File(folder(c, id), "book.json")

    fun progress(c: Context, v: Volume): Volume {
        val prefs = prefs(c)
        return v.copy(
            page = prefs.getInt(v.id + "page", 0).coerceIn(v.pages.indices),
            offset = prefs.getInt(v.id + "offset", 0).coerceAtLeast(0),
            marks =
                prefs
                    .getStringSet(v.id + "marks", emptySet())
                    .orEmpty()
                    .mapNotNull { it.toIntOrNull() }
                    .filter { it in v.pages.indices }
                    .toSet(),
            at = prefs.getLong(v.id + "at", v.at),
            location = prefs.getString(v.id + "location", "").orEmpty(),
            percent = prefs.getInt(v.id + "percent", -1),
            shelf = prefs.getString(v.id + "shelf", "").orEmpty(),
            favorite = prefs.getBoolean(v.id + "favorite", false),
            finished = prefs.getBoolean(v.id + "finished", false),
            opened = prefs.getLong(v.id + "opened", 0),
            seconds = prefs.getLong(v.id + "seconds", 0),
            customCover = prefs.getBoolean(v.id + "customCover", false),
            plate=prefs.getInt(v.id+"plate",-1).takeIf {it in 0..24}?:-1,
            newChapters = prefs.getInt(v.id + "new", 0),
            groups=ShelfFolders.groups(prefs,v.id),
            series=prefs.getString(v.id+"series","").orEmpty(),
            volume=prefs.getInt(v.id+"volume",0),
            secret=ShelfFolders.isPrivate(c,v.id), archived=prefs.getBoolean(v.id+"archived",false),
            quiet=prefs.getBoolean(v.id+"quiet",false), pinned=prefs.getBoolean(v.id+"pinned",false),
            updatedAt=prefs.getLong(v.id+"updateTime",0),
            failed=prefs.getBoolean(v.id+"updateFailed",false), watch=!prefs.getBoolean(v.id+"noWatch",false),
            sourceName=prefs.getString(v.id+"origin","").orEmpty(),
            tags=prefs.getString(v.id+"tags","").orEmpty(),memo=prefs.getString(v.id+"memo","").orEmpty(),
            summary=prefs.getString(v.id+"summary","").orEmpty(),
            recordTime=!prefs.getBoolean(v.id+"noRecord",false),syncBook=!prefs.getBoolean(v.id+"noSync",false),
        )
    }

    // Cache the immutable table of contents only. Every read re-applies current progress,
    // notes, groups and flags, even after a settings restore. Keep at most 4 MiB of indexed metadata.
    private class IndexEntry(val modified:Long,val bytes:Int,val book:Volume)
    private val indices=object : android.util.LruCache<String,IndexEntry>(4*1024*1024) {
        override fun sizeOf(key:String,value:IndexEntry)=value.bytes.coerceAtLeast(1_024)
    }
    internal fun load(c: Context, id: String): Volume = progress(c,index(c,id))

    @Synchronized private fun index(c: Context,id: String): Volume {
        EditionJournal.recover(c,id)
        val path=meta(c,id)
        val time=path.lastModified()
        val cached=indices.get(path.path)
        if (cached!=null && time!=0L && cached.modified==time && cached.bytes.toLong()==path.length())
            return cached.book
        val raw=AtomicFile(path).readFully()
        val json = JSONObject(raw.toString(Charsets.UTF_8))
        val arr = json.getJSONArray("pages")
        require(arr.length() in 1..30000)
        // Versions through 3.1 showed the end of the current chapter as progress.
        // Keep its estimate until we have a real position from the reflow engine.
        if (!json.has("storeVersion")) {
            val pref = prefs(c)
            if (!pref.contains(id + "percent")) {
                val oneBased = pref.getInt(id + "page", 0).coerceIn(0, arr.length() - 1) + 1
                pref.edit().putInt(id + "percent", oneBased * 100 / arr.length()).apply()
            }
        }
        val book=Volume(
            id,
            json.getString("title"),
            json.optString("author"),
            json.getString("kind"),
            json.getLong("at"),
            List(arr.length()) { i ->
                val entry = arr.getJSONArray(i)
                Leaf(entry.getString(0), entry.getString(1), entry.getBoolean(2))
            },
            json.optString("cover"),
        )
        if (raw.size<=indices.maxSize() && path.lastModified()==time && raw.size.toLong()==path.length())
            indices.put(path.path,IndexEntry(time,raw.size,book))
        return book
    }

    suspend fun books(c: Context) = inventory(c).filterNot { it.archived || it.secret }

    suspend fun inventory(c: Context) =
        withContext(Dispatchers.IO) {
            root(c)
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory }
                .mapNotNull { dir -> runCatching { load(c, dir.name) }.getOrNull() }
                .sortedByDescending { it.at }
        }

    suspend fun current(c: Context) =
        withContext(Dispatchers.IO) { runCatching { load(c, last(c)) }.getOrNull()?.takeUnless {
            it.archived || (it.secret && !PrivateShelf.unlocked.value)
        } }

    fun remember(
        c: Context,
        v: Volume,
        page: Int = v.page,
        offset: Int = v.offset,
        notify: Boolean = true,
    ) = rememberAt(c, v, page, offset, notify)

    @Synchronized fun rememberAt(
        c: Context,
        v: Volume,
        page: Int = v.page,
        offset: Int = v.offset,
        notify: Boolean = true,
        location: String = if (page == v.page) v.location else "",
        percent: Int = if (page == v.page) v.percent else -1,
        opened: Boolean = false,
    ) {
        val pos = page.coerceIn(v.pages.indices)
        val time = System.currentTimeMillis() / 1000
        val p = prefs(c)
        p.edit()
            .putString("current", v.id)
            .putInt(v.id + "page", pos)
            .putInt(v.id + "offset", offset.coerceAtLeast(0))
            .putLong(v.id + "at", time)
            .putString(v.id + "location", location)
            .putInt(v.id + "percent", percent.coerceIn(-1, 100))
            .apply {
                if (opened) {
                    putLong(v.id + "opened", time)
                    putInt(v.id + "new", 0)
                }
            }
            .apply()
        if (notify && ShelfFolders.hidden(c,v.id)) {
            p.edit().remove(v.id+"tiny").apply()
            Highlights.put(c,Part.READER,Glimpse())
            rev.update { it+1 }
            return
        }
        if (notify) {
            p.edit()
                .putString(
                    v.id + "tiny",
                    Glimpse(
                            v.title,
                            v.pages[pos].title,
                            time,
                            v.copy(page = pos, percent = percent).progress,
                        )
                        .json(),
                )
                .apply()
            val count = p.getInt("count", 1)
            Highlights.put(
                c,
                Part.READER,
                Glimpse(
                    v.title,
                    v.pages[pos].title,
                    time,
                    v.copy(page = pos, percent = percent).progress,
                    count,
                ),
            )
            rev.update { it + 1 }
        }
    }

    fun bookmark(c: Context, v: Volume, page: Int): Volume {
        val set = if (page in v.marks) v.marks - page else v.marks + page
        prefs(c).edit().putStringSet(v.id + "marks", set.map { it.toString() }.toSet()).apply()
        return v.copy(marks = set)
    }

    suspend fun remove(c: Context, v: Volume) =
        withContext(Dispatchers.IO) {
            Serials.exclusive(v.id) {
                val publicCopy = progress(c, v).let { !it.online && ProgressReview.enabled(it) }
                ChapterCache.forget(c,v.id)
                val dir = folder(c, v.id)
                require(dir.canonicalFile.parentFile == root(c).canonicalFile)
                require(dir.deleteRecursively()) { "移除失败" }
                if (publicCopy) site.litzs.pulse.sync.bookRemoved(c, v.id)
                if(v.online)site.litzs.pulse.reader.RuleVariables.removed(c,v.id)
            indices.remove(meta(c,v.id).path)
            BookFiles.invalidateCover(v.id)
                val p = prefs(c)
                val e = p.edit()
                p.all.keys
                    .filter { it.startsWith(v.id) }
                    .forEach {
                        if (it.startsWith(v.id + "day-"))
                            e.putLong(
                                "counted-" + it,
                                p.getLong(it, 0L) + p.getLong("counted-" + it, 0L),
                            )
                        e.remove(it)
                    }
                Notebook.erase(c, v.id)
                ReadingStyle.remove(c, v.id)
                if (last(c) == v.id) e.remove("current")
                e.apply()
                updated(c)
            }
        }

    internal suspend fun updated(c: Context) {
        val list = books(c)
        // Refresh the shelf without fabricating a read. A cover change, restore or
        // group edit must not win a progress conflict solely because it ran last.
        val first = list.find { it.id == last(c) } ?: list.firstOrNull()
        val edit=prefs(c).edit().putInt("count",list.size)
        if(first==null)edit.remove("current") else edit.putString("current",first.id)
        val card=first?.takeUnless {it.quiet || ShelfFolders.hidden(c,it.id)}?.let {
            Glimpse(it.title,it.pages[it.page].title,it.at,it.progress,list.size)
        }
        if(first!=null) {
            if(card==null)edit.remove(first.id+"tiny") else edit.putString(first.id+"tiny",card.json())
        }
        edit.apply()
        Highlights.put(c,Part.READER,card?:Glimpse())
        rev.update { it+1 }
    }

    private fun InputStream.bounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val block = ByteArray(24576)
        while (true) {
            val n = read(block)
            if (n < 0) break
            require(out.size() + n <= limit) { "文件内容过大" }
            out.write(block, 0, n)
        }
        return out.toByteArray()
    }

    internal fun archive(file: File) =
        try {
            ZipFile(file)
        } catch (e: ZipException) {
            ZipFile(file, Charset.forName("GB18030"))
        }

    internal fun ZipFile.data(path: String, limit: Int = ENTRY): ByteArray {
        val e = getEntry(path) ?: error("缺少书内文件")
        require(e.size in 0..limit.toLong()) { "单个章节或图片太大" }
        return getInputStream(e).use { it.bounded(limit) }
    }

    private fun parseXml(bytes: ByteArray, tag: (XmlPullParser) -> Unit) {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(bytes.inputStream(), null)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) tag(parser)
        }
    }

    private fun ZipFile.legacyEpub(label: String, id: String, time: Long): Volume {
        var opf = ""
        parseXml(data("META-INF/container.xml", 128 * 1024)) {
            if (it.name == "rootfile" && opf.isBlank())
                opf = it.getAttributeValue(null, "full-path").orEmpty()
        }
        require(opf.isNotBlank()) { "没有找到 EPUB 目录" }
        val manifest = mutableMapOf<String, String>()
        val spine = mutableListOf<String>()
        var title = label
        var author = ""
        var poster = ""
        var coverId = ""
        val opfPath = opf
        parseXml(data(opfPath)) { tag ->
            fun attr(key: String) = tag.getAttributeValue(null, key).orEmpty()
            when (tag.name) {
                "title" -> title = tag.nextText().trim().ifBlank { label }.take(96)
                "creator" -> if (author.isEmpty()) author = tag.nextText().trim().take(70)
                "meta" -> if (attr("name") == "cover") coverId = attr("content")
                "item" -> {
                    val path = resolve(opfPath, attr("href"))
                    manifest[attr("id")] = path
                    if ("cover-image" in attr("properties")) poster = path
                }
                "itemref" -> spine.add(attr("idref"))
            }
        }
        if (poster.isBlank()) poster = manifest[coverId].orEmpty()
        require(spine.size <= LIMIT) { "本书章节超过限制" }
        val list = mutableListOf<Leaf>()
        var processed = 0L
        for (key in spine) {
            val ref = manifest[key] ?: continue
            if (picture(ref)) {
                list.add(Leaf("第 " + (list.size + 1) + " 页", ref, true))
                continue
            }
            val entry = getEntry(ref) ?: continue
            processed += entry.size
            require(processed <= 100L * MB) { "书籍正文过大" }
            val html = data(ref).toString(Charsets.UTF_8)
            val header =
                Regex("(?is)<h[1-4][^>]*>(.*?)</h[1-4]>").find(html)?.groupValues?.get(1)
                    ?: Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)
            val caption =
                header?.let { plain(it) }?.take(60)?.takeIf { it.isNotBlank() }
                    ?: "第 " + (list.size + 1) + " 节"
            val images =
                Regex("(?i)<(?:img|image)\\s[^>]*?(?:src|href)=[\"']([^\"']+)[\"']")
                    .findAll(html)
                    .map { resolve(ref, it.groupValues[1]) }
                    .filter { picture(it) && getEntry(it) != null }
                    .take(100)
                    .toList()
            val body = plain(html)
            if (body.isNotBlank() && (images.isEmpty() || body.length > 8))
                list.add(Leaf(caption, ref))
            else if (images.size == 1) list.add(Leaf(caption, images.first(), true))
            else list.add(Leaf(caption, ref))
            require(list.size <= LIMIT) { "书内页数过多" }
        }
        require(list.isNotEmpty()) { "没有可读章节，请检查书籍格式或加密状态" }
        return Volume(id, title, author, "EPUB", time, list, poster)
    }

    private fun resolve(base: String, href: String): String =
        runCatching {
                val link = URI(href.replace(" ", "%20"))
                if (link.isAbsolute || link.rawAuthority != null) ""
                else
                    URI(null, null, "/" + base, null)
                        .resolve(link)
                        .normalize()
                        .path
                        .removePrefix("/")
            }
            .getOrDefault("")

    private fun plain(html: String): String {
        val body = html.replace(Regex("(?is)<(head|script|style)\\b[^>]*>.*?</\\1>"), "")
        return Html.fromHtml(body, Html.FROM_HTML_MODE_COMPACT)
            .toString()
            .replace("\uFFFC", "")
            .trim()
    }

    internal fun picture(name: String) =
        name.substringAfterLast('.', "").lowercase() in
            listOf("png", "jpg", "jpeg", "webp", "avif", "bmp", "gif")

    private val numberRun by lazy { Regex("[0-9]+") }
    internal fun natural(path: String) =
        numberRun.replace(path.lowercase()) { it.value.padStart(16, '0') }

    private fun comic(file: File, label: String, id: String, time: Long) =
        archive(file).use { z ->
            require(z.size() <= LIMIT * 2) { "压缩包文件过多" }
            val images =
                z.entries()
                    .asSequence()
                    .filter {
                        !it.isDirectory &&
                            picture(it.name) &&
                            !it.name.startsWith("__MACOSX") &&
                            it.size in 1..32L * MB
                    }
                    .map { it.name }
                    .sortedBy { natural(it) }
                    .toList()
            require(images.size in 1..LIMIT) { "未找到可显示的漫画图片，或文件过多" }
            Volume(
                id,
                label,
                "",
                "CBZ",
                time,
                images.mapIndexed { i, n -> Leaf("第 " + (i + 1) + " 页", n, true) },
                images.first(),
            )
        }

    internal fun decodeText(data: ByteArray): String {
        val charset =
            when {
                data.size > 2 && data[0] == (-1).toByte() && data[1] == (-2).toByte() ->
                    Charsets.UTF_16LE
                data.size > 2 && data[0] == (-2).toByte() && data[1] == (-1).toByte() ->
                    Charsets.UTF_16BE
                else ->
                    if (
                        Charsets.UTF_8.newDecoder()
                            .runCatching {
                                decode(java.nio.ByteBuffer.wrap(data, 0, minOf(data.size, 8192)))
                                true
                            }
                            .getOrDefault(false)
                    )
                        Charsets.UTF_8
                    else {
                        val probe = String(data, 0, minOf(8192, data.size), Charsets.UTF_8)
                        if (probe.count { it == '\uFFFD' } <= 1) Charsets.UTF_8
                        else Charset.forName("GB18030")
                    }
            }
        return String(data, charset)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
    }

    private val chapterPattern =
        Regex(
            "^(?:第[0-9零一二三四五六七八九十百千万两〇壹贰叁肆伍陆柒捌玖拾佰]+[章卷节回部集话篇]|序章|尾声|番外|前言|后记|[Cc]hapter +[0-9]+).*"
        )

    internal fun chapter(line: String) = line.length in 1..65 && chapterPattern.matches(line)

    suspend fun importBook(c: Context, uri: Uri): String = importBook(c, uri, null)

    suspend fun importBook(
        c: Context,
        uri: Uri,
        nameHint: String?,
        openDuplicate: Boolean = false,
        preferFileName: Boolean = false,
    ): String =
        withContext(Dispatchers.IO) {
            val resolver = c.contentResolver
            val name = nameHint ?: IncomingBook.resolve(resolver, uri)
                ?: throw IllegalArgumentException("暂不支持该格式")
            val label = name.substringBeforeLast('.').take(100)
            val ext = name.substringAfterLast('.', "").lowercase()
            require(ext in BookFiles.formats) { "暂不支持该格式" }
            val tmp = File.createTempFile("book-", ".part", root(c))
            val md = MessageDigest.getInstance("SHA-256")
            try {
                val input = resolver.openInputStream(uri) ?: error("无法读取文件")
                input.use { src ->
                    tmp.outputStream().use { dest ->
                        val bytes = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            ensureActive()
                            val count = src.read(bytes)
                            if (count < 0) break
                            total += count
                            require(total <= MAX_FILE) { "单本不超过 640 MB" }
                            md.update(bytes, 0, count)
                            dest.write(bytes, 0, count)
                        }
                    }
                }
                val id = md.digest().take(16).joinToString("") { "%02x".format(it) }
                if (meta(c, id).isFile) {
                    val present = load(c, id)
                    BookFiles.thumbnail(c, present)
                    if (openDuplicate) remember(c, present)
                    return@withContext "已在书架  ·  " + label
                }
                val folder = folder(c, id)
                require(folder.mkdir() || folder.isDirectory) { "本机空间不足" }
                val now = System.currentTimeMillis() / 1000
                try {
                    val v =
                        when (ext) {
                            "txt" -> Volume(id, label, "", "TXT", now, TextIndex.build(folder, tmp))
                            "epub" -> EpubLibrary.catalog(c, tmp, id, label, now)
                                ?: archive(tmp).use { it.legacyEpub(label, id, now) }
                            "cbz",
                            "zip" -> comic(tmp, label, id, now)
                            else -> BookFiles.parse(folder, tmp, label, id, now, ext)
                        }
                    require(tmp.renameTo(file(c, id))) { "无法保存书籍" }
                    val imported=if(preferFileName && label.isNotBlank())v.copy(title=label) else v
                    write(c,imported)
                    BookFiles.thumbnail(c,imported)
                    prefs(c).edit().putString("current", id).apply()
                    updated(c)
                    "已导入  ·  " + imported.title
                } catch (e: Exception) {
                    if (!meta(c, id).exists()) folder.deleteRecursively()
                    throw e
                }
            } finally {
                tmp.delete()
            }
        }

    @Synchronized internal fun write(c: Context, v: Volume) {
        require(v.pages.isNotEmpty() && v.pages.size <= 30000)
        val pages = JSONArray()
        v.pages.forEach { pages.put(JSONArray().put(it.title).put(it.src).put(it.picture)) }
        val metadata =
            JSONObject()
                .put("storeVersion", 4)
                .put("title", v.title)
                .put("author", v.author)
                .put("kind", v.kind)
                .put("at", v.at)
                .put("cover", v.cover)
                .put("pages", pages)
        val path=meta(c,v.id)
        BookFiles.atomic(path, metadata.toString().toByteArray())
        indices.remove(path.path)
        prefs(c).edit().remove(v.id + "tiny").apply()
    }

    suspend fun content(c: Context, v: Volume, i: Int): String =
        withContext(Dispatchers.IO) {
            val leaf = v.pages[i]
            require(v.kind == "PDF" || !leaf.picture)
            when (v.kind) {
                "TXT" -> File(folder(c, v.id), leaf.src).readText()
                "EPUB" ->
                    archive(file(c, v.id)).use { plain(it.data(leaf.src).toString(Charsets.UTF_8)) }
                "PDF" -> BookFiles.pdfText(c, v, i)
                else -> org.jsoup.Jsoup.parse(BookFiles.html(c, v, i)).text()
            }
        }

    suspend fun image(c: Context, v: Volume, path: String, width: Int) =
        withContext(Dispatchers.IO) {
            runCatching {
                    if (v.kind == "PDF")
                        return@runCatching BookFiles.pdfImage(c, v, path.toInt(), width)
                    if (v.online)
                        return@runCatching BookFiles.bitmap(File(folder(c, v.id), path), width)
                    archive(file(c, v.id)).use { z ->
                        val bytes = z.data(path, 32 * MB)
                        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                        require(o.outWidth > 0 && o.outHeight > 0)
                        var scale = 1
                        while (
                            o.outWidth / scale > width * 1.65 ||
                                o.outWidth.toLong() * o.outHeight / scale / scale > 5500000L
                        ) scale *= 2
                        o.inJustDecodeBounds = false
                        o.inSampleSize = scale
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    }
                }
                .getOrNull()
        }
}
