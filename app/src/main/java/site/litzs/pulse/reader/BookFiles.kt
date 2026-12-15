package site.litzs.pulse.reader

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import site.litzs.pulse.ui.ShelfLandscapes
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.AtomicFile
import java.io.*
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOn
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.jsoup.Jsoup
import org.jsoup.safety.Safelist
import site.litzs.pulse.data.*

internal data class ScanInfo(val folder:String,val bytes:Long,val modified:Long)

internal object BookFiles {
    val formats =
        setOf(
            "txt",
            "epub",
            "cbz",
            "zip",
            "pdf",
            "html",
            "htm",
            "md",
            "markdown",
            "fb2",
            "mobi",
            "azw3",
            "azw",
        )
    val reflow = setOf("MOBI", "AZW", "AZW3", "FB2")
    val supported = "TXT · EPUB · PDF · CBZ / ZIP · MOBI / AZW3 · FB2 · Markdown · HTML"
    private val mdExt = listOf(TablesExtension.create(), StrikethroughExtension.create())
    private val md by lazy { Parser.builder().extensions(mdExt).build() }
    private val writer by lazy {
        HtmlRenderer.builder().extensions(mdExt).escapeHtml(true).sanitizeUrls(true).build()
    }
    private val safe by lazy {
        Safelist.relaxed()
            .addTags(
                "aside",
                "figure",
                "figcaption",
                "section",
                "article",
                "ruby",
                "rp",
                "rt",
                "del",
                "s",
                "sup",
                "sub",
                "hr",
                "details",
                "summary",
                "mark",
                "kbd",
                "main",
                "small",
            )
            .addAttributes(":all", "id", "lang", "dir")
            .addAttributes("a", "name")
            .addProtocols("img", "src", "data")
            .addProtocols("a", "href", "#")
    }

    fun escape(value: String) = android.text.TextUtils.htmlEncode(value)

    fun atomic(to: File, bytes: ByteArray) {
        val atomic = AtomicFile(to)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (t: Throwable) {
            atomic.failWrite(stream)
            throw t
        }
    }

    fun InputStream.readLimited(n: Int): ByteArray {
        val buf = ByteArray(32768)
        val out = ByteArrayOutputStream()
        while (true) {
            val read = read(buf)
            if (read < 0) break
            require(out.size() + read <= n) { "文件超过可用大小" }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private inline fun <T> pdf(file: File, block: (PdfRenderer) -> T): T {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer =
            try {
                PdfRenderer(fd)
            } catch (e: Exception) {
                fd.close()
                error("无法打开 PDF，请检查文件或密码保护")
            }
        return renderer.use(block)
    }

    fun pdfImage(c: Context, v: Volume, index: Int, width: Int): Bitmap =
        pdf(ReaderStore.file(c, v.id)) { renderer ->
            renderer.openPage(index).use { page ->
                val scale =
                    min(
                        width.coerceIn(100, 3600).toFloat() / page.width,
                        sqrt(6600000f / page.width / page.height),
                    )
                val image =
                    Bitmap.createBitmap(
                        max(1, (page.width * scale).roundToInt()),
                        max(1, (page.height * scale).roundToInt()),
                        Bitmap.Config.ARGB_8888,
                    )
                image.eraseColor(android.graphics.Color.WHITE)
                page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                image
            }
        }

    fun pdfPages(c: Context, v: Volume, pages: IntRange) =
        kotlinx.coroutines.flow
            .flow {
                if (Build.VERSION.SDK_INT < 35) return@flow
                pdf(ReaderStore.file(c, v.id)) { doc ->
                    for (index in pages) {
                        currentCoroutineContext().ensureActive()
                        val text =
                            doc.openPage(index).use { p ->
                                p.textContents.joinToString("\n") { it.text }
                            }
                        emit(index to text)
                    }
                }
            }
            .flowOn(Dispatchers.IO)

    fun pdfText(c: Context, v: Volume, index: Int): String {
        if (Build.VERSION.SDK_INT < 35) return ""
        return pdf(ReaderStore.file(c, v.id)) { renderer ->
            renderer.openPage(index).use { p -> p.textContents.joinToString("\n") { it.text } }
        }
    }

    fun bitmap(file: File, width: Int): Bitmap? {
        if (!file.isFile) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var scale = 1
        while (
            o.outWidth / scale > width * 1.6 ||
                o.outWidth.toLong() * o.outHeight / scale / scale > 5800000
        ) scale *= 2
        o.inJustDecodeBounds = false
        o.inSampleSize = scale
        return BitmapFactory.decodeFile(file.path, o)
    }

    fun parse(
        folder: File,
        source: File,
        label: String,
        id: String,
        time: Long,
        ext: String,
    ): Volume {
        val kind = ext.uppercase()
        val header = source.inputStream().use { input -> ByteArray(100).also { input.read(it) } }
        return when (ext) {
            "pdf" ->
                pdf(source) { p ->
                    require(p.pageCount in 1..30000) { "PDF 没有可阅读页面或超过 3 万页" }
                    Volume(
                        id,
                        label,
                        "",
                        "PDF",
                        time,
                        List(p.pageCount) { Leaf("第 " + (it + 1) + " 页", it.toString(), true) },
                        "0",
                    )
                }
            "azw",
            "azw3",
            "mobi",
            "fb2" -> {
                require(source.length() in 1..(160L shl 20)) { "Kindle 或 FB2 单本限 160 MB" }
                if (ext != "fb2") {
                    require(String(header, 60, 8, Charsets.US_ASCII) == "BOOKMOBI") {
                        "无法识别这本 Kindle 电子书"
                    }
                    val offset = java.nio.ByteBuffer.wrap(header, 78, 4).int
                    RandomAccessFile(source, "r").use { f ->
                        require(offset >= 0 && offset + 16L <= f.length()) { "Kindle 文件不完整" }
                        f.seek(offset + 12L)
                        require(f.readUnsignedShort() == 0) { "本书有 DRM 保护，请导入无加密版本" }
                    }
                } else {
                    val tag =
                        source.inputStream().use { stream ->
                            ByteArray(8192).also { stream.read(it) }
                        }
                    require(ReaderStore.decodeText(tag).contains("FictionBook", true)) {
                        "无法识别 FB2 文档"
                    }
                }
                Volume(id, label, "", kind, time, listOf(Leaf("正文", "0")))
            }
            else -> {
                require(source.length() in 1..(8L shl 20)) { "单篇 Markdown 或 HTML 限 8 MB" }
                val raw = ReaderStore.decodeText(source.readBytes())
                val isMd = ext in setOf("md", "markdown")
                val html = if (isMd) writer.render(md.parse(raw)) else raw
                val doc = Jsoup.parse(html)
                val title = doc.title().ifBlank { doc.selectFirst("h1")?.text() ?: label }.take(100)
                val author =
                    doc.selectFirst("meta[name=author]")?.attr("content").orEmpty().take(80)
                val embedded =
                    Regex(
                        "^data:image/(?:jpeg|jpg|png|webp|gif|avif);base64,",
                        RegexOption.IGNORE_CASE,
                    )
                for (img in doc.select("img")) {
                    if (!embedded.containsMatchIn(img.attr("src"))) {
                        val alt = img.attr("alt").trim()
                        if (alt.isNotEmpty())
                            img.after(org.jsoup.nodes.TextNode("〔" + alt.take(200) + "〕"))
                        img.remove()
                    }
                }
                val body = Jsoup.clean(doc.body().html(), "", safe)
                require(Jsoup.parse(body).text().isNotBlank() || body.contains("<img ")) { "正文为空" }
                File(folder, "article").writeText(body)
                Volume(
                    id,
                    title,
                    author,
                    if (isMd) "MD" else "HTML",
                    time,
                    listOf(Leaf(title, "article")),
                )
            }
        }
    }

    fun html(c: Context, book: Volume, i: Int, reading:Boolean=false): String {
        val leaf = book.pages[i]
        val dir = ReaderStore.folder(c, book.id)
        return when (book.kind) {
            "TXT",
            "连载" -> {
                require(leaf.src.matches(Regex("(?:part-|web-)[0-9a-f]+")))
                val raw = File(dir, leaf.src).readText()
                val text =
                    if (raw.lineSequence().firstOrNull()?.trim() == leaf.title)
                        raw.substringAfter('\n', "")
                    else raw
                buildString {
                    val heading=if(reading)ReadingCleanup.apply(c,book,leaf.title,true) else leaf.title
                    val body=if(reading) {
                        val input=ChapterInput(leaf.title,raw)
                        ReadingCleanup.apply(c,book,input.text(input.change(ReadingCleanup.plan(c,book))),false)
                    } else text
                    append("<h2>").append(escape(heading)).append("</h2>")
                    for (line in body.lineSequence()) {
                        if (line.isNotBlank())
                            append("<p>").append(escape(line.trim())).append("</p>")
                        else append("<br>")
                    }
                }
            }
            "MD",
            "HTML" -> File(dir, "article").readText()
            else -> error("正文由排版引擎处理")
        }
    }

    private val covers=object:android.util.LruCache<String,Bitmap>(16*1024*1024) {
        override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount.coerceAtLeast(1)
    }
    val coverVersion=kotlinx.coroutines.flow.MutableStateFlow(0L)
    fun invalidateCover(id:String) {
        covers.snapshot().keys.filter {it.startsWith(id+":")}.forEach {covers.remove(it)}
        coverVersion.value++
    }
    suspend fun shelfCover(c:Context,v:Volume,width:Int):Bitmap? {
        val key=v.id+":"+width+":"+v.cover+":"+v.customCover
        covers.get(key)?.let {return it}
        if(v.cover.isEmpty() && !v.customCover && !v.online && v.kind!="PDF")return null
        val bitmap=cover(c,v,width) ?: return null
        if(bitmap.allocationByteCount<=4*1024*1024)covers.put(key,bitmap)
        return bitmap
    }
    suspend fun chooseJacket(c:Context,v:Volume,plate:Int)=withContext(Dispatchers.IO) {
        require(plate in -1 until ShelfLandscapes.count && ReaderStore.meta(c,v.id).isFile)
        ReaderStore.prefs(c).edit().putInt(v.id+"plate",plate).apply()
        invalidateCover(v.id)
        File(ReaderStore.folder(c,v.id),"widget-cover").delete()
        thumbnail(c,v.copy(plate=plate))
        site.litzs.pulse.widget.ShelfCards.redraw(c,Part.READER)
        ReaderStore.rev.value++
    }
    suspend fun restoreCover(c:Context,v:Volume)=withContext(Dispatchers.IO) {
        val dir=ReaderStore.folder(c,v.id)
        val original=File(dir,"poster-original")
        val poster=File(dir,"poster")
        if(original.isFile) { atomic(poster,original.readBytes()); original.delete() }
        else if(v.customCover)poster.delete()
        File(dir,"widget-cover").delete()
        ReaderStore.prefs(c).edit().putBoolean(v.id+"customCover",false).remove(v.id+"plate").apply()
        invalidateCover(v.id)
        thumbnail(c,v.copy(plate=-1))
        site.litzs.pulse.widget.ShelfCards.redraw(c,Part.READER)
        ReaderStore.rev.value++
    }
    suspend fun cover(c: Context, v: Volume, width: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val local = File(ReaderStore.folder(c, v.id), "poster")
            if (local.exists())
                bitmap(local, width)?.let {
                    return@withContext it
                }
            if (v.cover.isBlank()) null else ReaderStore.image(c, v, v.cover, width)
        }

    suspend fun thumbnail(c: Context, v: Volume) =
        withContext(Dispatchers.IO) {
            val target = File(ReaderStore.folder(c, v.id), "widget-cover")
            if (
                !target.exists() &&
                    (v.plate>=0 || v.cover.isNotBlank() || File(target.parentFile, "poster").isFile)
            ) {
                try {
                    val src = if(v.plate>=0)ShelfLandscapes.get(v.plate).asAndroidBitmap()
                    else cover(c, v, 230) ?: return@withContext
                    val scale = minOf(280f / src.width, 440f / src.height, 1f)
                    val lite =
                        Bitmap.createScaledBitmap(
                            src,
                            max(1, (src.width * scale).toInt()),
                            max(1, (src.height * scale).toInt()),
                            true,
                        )
                    val b = ByteArrayOutputStream()
                    lite.compress(Bitmap.CompressFormat.JPEG, 90, b)
                    atomic(target, b.toByteArray())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
            }
        }

    suspend fun setCover(c: Context, v: Volume, uri: Uri) =
        withContext(Dispatchers.IO) {
            val dir = ReaderStore.folder(c, v.id)
            val tmp = File.createTempFile("cover", ".tmp", dir)
            try {
                tmp.writeBytes(
                    requireNotNull(c.contentResolver.openInputStream(uri)).use {
                        it.readLimited(24 shl 20)
                    }
                )
                val image = bitmap(tmp, 900) ?: error("无法解码封面")
                val out = ByteArrayOutputStream()
                image.compress(Bitmap.CompressFormat.JPEG, 90, out)
                val original=File(dir,"poster-original")
                val existing=File(dir,"poster")
                if(!v.customCover && existing.isFile && !original.exists()) atomic(original,existing.readBytes())
                atomic(existing, out.toByteArray())
                invalidateCover(v.id)
                File(dir, "widget-cover").delete()
                thumbnail(c, v.copy(plate=-1))
                ReaderStore.prefs(c).edit().putBoolean(v.id + "customCover", true).remove(v.id+"plate").apply()
                site.litzs.pulse.widget.ShelfCards.redraw(c, Part.READER)
                ReaderStore.rev.value++
            } finally {
                tmp.delete()
            }
        }

    suspend fun font(c: Context, uri: Uri) =
        withContext(Dispatchers.IO) {
            val tmp = File.createTempFile("type-", ".font", c.cacheDir)
            try {
                tmp.writeBytes(
                    requireNotNull(c.contentResolver.openInputStream(uri)).use {
                        it.readLimited(64 shl 20)
                    }
                )
                val header = DataInputStream(tmp.inputStream()).use { it.readInt() }
                require(header == 0x00010000 || header == 0x4F54544F) { "请选择 TTF 或 OTF 字体" }
                require(android.graphics.Typeface.Builder(tmp).build() != null) { "系统无法加载该字体" }
                atomic(File(c.filesDir, "reader-font"), tmp.readBytes())
            } finally {
                tmp.delete()
            }
        }

    suspend fun comicFolder(c: Context, tree: Uri, status: (String) -> Unit): String =
        withContext(Dispatchers.IO) {
            val parent =
                DocumentsContract.buildDocumentUriUsingTree(
                    tree,
                    DocumentsContract.getTreeDocumentId(tree),
                )
            val title =
                c.contentResolver
                    .query(
                        parent,
                        arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    .orEmpty()
                    .take(95)
                    .ifBlank { "漫画册" }
            assembleComic(c, title, scan(c, tree, true), status)
        }

    suspend fun assembleComic(
        c: Context,
        title: String,
        images: List<Pair<String, Uri>>,
        status: (String) -> Unit,
    ): String =
        withContext(Dispatchers.IO) {
            require(images.size in 1..7000) { "请选择包含 1 至 7000 张漫画图片的文件夹" }
            val tmp = File.createTempFile("album-", ".cbz", c.cacheDir)
            try {
                var total = 0L
                java.util.zip.ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                    zip.setLevel(0)
                    val buffer = ByteArray(65536)
                    for ((i, item) in
                        images.sortedBy { ReaderStore.natural(it.first) }.withIndex()) {
                        ensureActive()
                        val ext = item.first.substringAfterLast('.').lowercase()
                        require(ReaderStore.picture(item.first))
                        if (i % 8 == 0 || i == images.lastIndex)
                            withContext(Dispatchers.Main) {
                                status("整理图片  " + (i + 1) + " / " + images.size)
                            }
                        val frame =
                            java.util.zip.ZipEntry((i + 1).toString().padStart(5, '0') + "." + ext)
                        frame.time = 0
                        zip.putNextEntry(frame)
                        var size = 0
                        requireNotNull(c.contentResolver.openInputStream(item.second)).use { stream
                            ->
                            while (true) {
                                ensureActive()
                                val count = stream.read(buffer)
                                if (count < 0) break
                                size += count
                                total += count
                                require(size <= 32 * 1024 * 1024) {
                                    "第 " + (i + 1) + " 张图片超过 32 MB"
                                }
                                require(total <= 640L * 1024 * 1024) { "单册限 640 MB，请分册导入" }
                                zip.write(buffer, 0, count)
                            }
                        }
                        require(size > 0) { "第 " + (i + 1) + " 张图片为空" }
                        zip.closeEntry()
                    }
                }
                ReaderStore.importBook(c, Uri.fromFile(tmp), title + ".cbz")
            } finally {
                tmp.delete()
            }
        }

    /** The user explicitly selects a tree. We never enumerate storage beyond that grant. */
    suspend fun scan(c: Context, tree: Uri, images: Boolean = false,
                     records:MutableMap<Uri,ScanInfo>?=null): List<Pair<String, Uri>> =
        withContext(Dispatchers.IO) {
            val cr = c.contentResolver
            val books = mutableListOf<Pair<String, Uri>>()
            val ids = ArrayDeque<Pair<String, String>>()
            ids.add(DocumentsContract.getTreeDocumentId(tree) to "")
            val seen = mutableSetOf<String>()
            while (ids.isNotEmpty()) {
                ensureActive()
                val (parent, prefix) = ids.removeFirst()
                if (!seen.add(parent)) continue
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
                val fields =
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    )
                cr.query(children, fields, null, null, null)?.use { cur ->
                    fun number(i:Int):Long {
                        val col=cur.getColumnIndex(fields[i])
                        return if(col<0 || cur.isNull(col))0L else cur.getLong(col)
                    }
                    while (cur.moveToNext()) {
                        ensureActive()
                        val id = cur.getString(0) ?: continue
                        val name = cur.getString(1) ?: continue
                        if (images && (name.startsWith(".") || name == "__MACOSX")) continue
                        if (cur.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
                            ids.add(id to (prefix + name + "/"))
                        else if (
                            if (images) ReaderStore.picture(name)
                            else name.substringAfterLast('.', "").lowercase() in formats
                        ) {
                            if (images) require(books.size < 7000) { "一本漫画至多 7000 张图，请分册导入" }
                            val uri=DocumentsContract.buildDocumentUriUsingTree(tree,id)
                            if(!images && records!=null){
                                if(uri in records)continue
                                records[uri]=ScanInfo(prefix,number(3),number(4))
                            }
                            books.add((if(images)prefix+name else name) to uri)
                        }
                    }
                }
            }
            books.sortedBy { ReaderStore.natural(it.first) }
        }
}
