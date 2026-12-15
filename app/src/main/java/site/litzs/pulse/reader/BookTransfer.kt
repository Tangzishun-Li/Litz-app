package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.*
import org.json.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.BookFiles.readLimited

/**
 * A portable archive of publications and reading data. No app credentials or network configuration.
 */
internal object BookTransfer {
    private const val VERSION = 1
    private val keys =
        setOf(
            "opened",
            "at",
            "seconds",
            "location",
            "percent",
            "offset",
            "page",
            "shelf","series","plate","volume","tags","memo","summary","noWatch","noSync","quiet","noRecord","pinned","searchName","searchAuthor",
            "finished",
            "favorite",
        )

    private fun supported(k: String) =
        k in keys || k.matches(Regex("(?:day-\\d{4}-\\d{2}-\\d{2}|chapter-\\d{1,6})"))

    private fun ext(v: Volume) = if (v.online) "txt" else v.kind.lowercase()

    fun original(c: Context, v: Volume, out: OutputStream) {
        val file = ReaderStore.file(c, v.id)
        if (file.isFile) file.inputStream().use { it.copyTo(out) }
        else {
            require(v.kind == "TXT" || v.kind == "连载") { "此书没有原件" }
            val writer = out.bufferedWriter()
            for (leaf in v.pages) {
                val part = File(ReaderStore.folder(c, v.id), leaf.src)
                if (!part.isFile) continue
                val txt = part.readText()
                if (txt.lineSequence().firstOrNull() != leaf.title) writer.appendLine(leaf.title)
                writer.appendLine(txt)
            }
            writer.flush()
        }
    }

    suspend fun pack(c: Context, volumes: List<Volume>, dest: Uri): String =
        withContext(Dispatchers.IO) {
            requireNotNull(c.contentResolver.openOutputStream(dest, "wt")).use { stream ->
                packInto(c,volumes,stream)
            }
        }

    internal suspend fun packInto(c:Context,volumes:List<Volume>,output:OutputStream):String=
        withContext(Dispatchers.IO) {
            val list = volumes.filterNot { it.online || it.secret || it.archived || ShelfFolders.isPrivate(c,it.id) }
            require(list.isNotEmpty()) { "书架中还没有本地书" }
            val prefs = ReaderStore.prefs(c).all
            ZipOutputStream(object:FilterOutputStream(output) {
                    override fun write(b:ByteArray,off:Int,len:Int)=out.write(b,off,len)
                    override fun close()=flush()
                }.buffered())
                .use { zip ->
                    fun bytes(key: String, valBytes: ByteArray) {
                        zip.putNextEntry(ZipEntry(key))
                        zip.write(valBytes)
                        zip.closeEntry()
                    }
                    bytes(
                        "pulse-library.json",
                        JSONObject().put("version", VERSION).put("groupLayout",ShelfFolders.transfer(c)).put("typography",TypePresets.archive(c))
                            .put("txtRules",TxtRules.archive(c)).toString().toByteArray(),
                    )
                    for (v in list) {
                        ensureActive()
                        val p = JSONObject()
                        prefs.forEach { (key, value) ->
                            if (key.startsWith(v.id) && supported(key.drop(v.id.length)))
                                p.put(key.drop(v.id.length), value)
                        }
                        val obj =
                            JSONObject()
                                .put("ext", ext(v))
                                .put("title", v.title)
                                .put("author", v.author)
                                .put("state", p)
                                .put("groups",JSONArray(ShelfFolders.groups(ReaderStore.prefs(c), v.id)))
                                .put("marks",JSONArray(ReaderStore.prefs(c).getStringSet(v.id+"marks",emptySet()).orEmpty().mapNotNull(String::toIntOrNull)))
                                .put(
                                    "notes",
                                    JSONArray().apply {
                                        Notebook.all(c, v).forEach { put(it.json()) }
                                    },
                                )
                        if (ReadingStyle.hasBook(c, v.id))
                            obj.put("style", ReadingStyle.load(c, v.id).json())
                BookTurns.get(c,v.id)?.let {obj.put("turns",it.json())}
                ChapterPace.load(c,v.id).takeUnless {it==ChapterPace()}?.let {obj.put("pace",it.json())}
                        if (v.kind == "TXT") {
                        obj.put("division", TextIndex.setting(c, v).json())
                        FilterPlan.load(c,v.id).takeUnless {it==FilterPlan()}?.let {obj.put("filters",it.json())}
                    }
                        val root = v.id + "/"
                        bytes(root + "state.json", obj.toString().toByteArray())
                        val poster = File(ReaderStore.folder(c, v.id), "poster")
                        if (poster.isFile) bytes(root + "cover.jpg", poster.readBytes())
                        zip.putNextEntry(ZipEntry(root + "source"))
                        original(c, v, zip)
                        zip.closeEntry()
                    }
                }
            "已备份 " + list.size + " 本本地书及其笔记"
        }

    private fun state(c: Context, v: Volume, info: JSONObject, poster: File?) {
        val p = ReaderStore.prefs(c)
        val fields = info.optJSONObject("state") ?: JSONObject()
        val notes = info.optJSONArray("notes") ?: JSONArray()
        val newTitle = info.optString("title").trim().take(150)
        if (newTitle.isNotEmpty())
            ReaderStore.write(
                c,
                v.copy(title = newTitle, author = info.optString("author").take(120)),
            )
        val e = p.edit()
        for (key in fields.keys()) {
            if (!supported(key)) continue
            val field = v.id + key
            when (key) {
                "plate" -> e.putInt(field,fields.optInt(key,-1).takeIf { it in 0..24 }?:-1)
                "volume" -> e.putInt(field,fields.optInt(key).coerceIn(0,100000))
                "noWatch","noSync","quiet","noRecord","pinned" -> e.putBoolean(field,fields.optBoolean(key))
                "series","tags","memo","summary","shelf","searchName","searchAuthor",
                "location" -> e.putString(field, fields.optString(key).take(8192))
                "finished",
                "favorite" -> e.putBoolean(field, fields.optBoolean(key))
                "offset",
                "page",
                "percent" -> e.putInt(field, fields.optInt(key).coerceIn(-1, 50000000))
                else -> {
                    val value = fields.optLong(key).coerceIn(0, 8_000_000_000)
                    e.putLong(field, value)
                    if (key.startsWith("day-")) {
                        val existing = p.getLong("counted-" + field, 0L)
                        e.putLong(key, p.getLong(key, 0) + (value - existing).coerceAtLeast(0L))
                        if (existing > value) e.putLong("counted-" + field, existing - value)
                        else e.remove("counted-" + field)
                    }
                }
            }
        }
        if (info.has("groups")) ShelfFolders.put(e,v.id,info.optJSONArray("groups").strings())
        info.optJSONArray("marks")?.let { a ->
            val marks=(0 until minOf(30000,a.length())).map {a.optInt(it,-1)}.filter {it in v.pages.indices}
            e.putStringSet(v.id+"marks",marks.mapTo(mutableSetOf()){it.toString()})
        }
        if (poster != null && poster.isFile && BookFiles.bitmap(poster, 160) != null) {
            BookFiles.atomic(File(ReaderStore.folder(c, v.id), "poster"), poster.readBytes())
            e.putBoolean(v.id + "customCover", true)
        }
        e.apply()
        val restored =
            (0 until minOf(notes.length(), 30000))
                .mapNotNull { i ->
                    runCatching { Jot.read(notes.getJSONObject(i)) }
                        .getOrNull()
                        ?.takeIf { it.point.section in 0..30000 }
                }
                .distinctBy { it.id }
        info.optJSONObject("style")?.let { ReadingStyle.load(c, v.id, it).save(c, v.id) }
        info.optJSONObject("turns")?.let {BookTurns.read(it).save(c,v.id)}
        info.optJSONObject("pace")?.let {ChapterPace.read(it).save(c,v.id)}
        info.optJSONObject("filters")?.let { FilterPlan.read(it).save(c,v.id) }
        Notebook.save(c, v, restored)
    }

    suspend fun restore(c: Context, uri: Uri): String =
        withContext(Dispatchers.IO) {
            var count = 0
            var dup = 0
            var failed = 0
            var id = ""
            var info: JSONObject? = null
            val poster = File.createTempFile("restore-cover-", ".tmp", c.cacheDir)
            val file = File.createTempFile("restore-book-", ".tmp", c.cacheDir)
            try {
                ZipInputStream(requireNotNull(c.contentResolver.openInputStream(uri)).buffered())
                    .use { z ->
                        require(z.nextEntry?.name=="pulse-library.json") { "请选择 Litz 导出的书库备份" }
                    val header=JSONObject(String(z.readLimited(4 shl 20)))
                    require(header.optInt("version")==VERSION) { "备份版本不支持" }
                    header.optJSONObject("groupLayout")?.let { ShelfFolders.restore(c,it) }
                    header.optJSONArray("typography")?.let {TypePresets.merge(c,it)}
                    header.optJSONArray("txtRules")?.let {TxtRules.merge(c,it)}
                        while (true) {
                            ensureActive()
                            val name = z.nextEntry?.name ?: break
                            require(
                                name.matches(
                                    Regex("[0-9a-f]{32}/(?:state\\.json|source|cover\\.jpg)")
                                )
                            ) {
                                "备份目录格式不正确"
                            }
                            val dir = name.substringBefore('/')
                            when (name.substringAfter('/')) {
                                "state.json" -> {
                                    id = dir
                                    info =
                                        JSONObject(
                                            z.readLimited(12 shl 20).toString(Charsets.UTF_8)
                                        )
                                    require(info!!.optString("ext") in BookFiles.formats)
                                    poster.delete()
                                }
                                "cover.jpg" -> {
                                    require(id == dir)
                                    poster.writeBytes(z.readLimited(24 shl 20))
                                }
                                "source" -> {
                                    require(id == dir)
                                    val j = requireNotNull(info)
                                    file.outputStream().use { out ->
                                        val buf = ByteArray(65536)
                                        var size = 0L
                                        while (true) {
                                            ensureActive()
                                            val n = z.read(buf)
                                            if (n < 0) break
                                            size += n
                                            require(size <= 640L * 1024 * 1024) { "单本超过 640 MB" }
                                            out.write(buf, 0, n)
                                        }
                                    }
                                    try {
                                        if (ReaderStore.meta(c, id).isFile) dup++
                                        else {
                                            val response =
                                                ReaderStore.importBook(
                                                    c,
                                                    Uri.fromFile(file),
                                                    "书籍." + j.getString("ext"),
                                                )
                                            if (response.startsWith("已在书架")) dup++
                                            else {
                                                val fresh = requireNotNull(ReaderStore.current(c))
                                                val rule =
                                                    Division.parse(j.optJSONObject("division"))
                                                val v =
                                                    if (fresh.kind == "TXT" && rule != Division())
                                                        TextIndex.apply(c, fresh, rule)
                                                    else fresh
                                                state(c, v, j, poster)
                                val restored=ReaderStore.progress(c,v)
                                if(restored.plate>=0 || restored.customCover){
                                    File(ReaderStore.folder(c,v.id),"widget-cover").delete()
                                    BookFiles.thumbnail(c,restored)
                                }
                                                count++
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        failed++
                                    }
                                    id = ""
                                    info = null
                                }
                            }
                        }
                    }
                require(info == null) { "备份文件不完整" }
                "恢复 " +
                    count +
                    " 本，保留已有 " +
                    dup +
                    " 本" +
                    if (failed > 0) "，失败 " + failed + " 本" else ""
            } finally {
                poster.delete()
                file.delete()
                ReaderStore.updated(c)
            }
        }
}
