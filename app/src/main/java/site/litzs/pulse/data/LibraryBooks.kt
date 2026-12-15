package site.litzs.pulse.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.reader.*

/** Cloud editions contain book metadata and notes, never execution grants or cached web pages. */
internal object LibraryBooks {
    // 5.1 readers require exactly version 1. They must not republish a reduced
    // snapshot after a 5.2 client adds groups, per-book settings or playback.
    const val VERSION=2
    private fun readable(root:JSONObject) {
        val value=root.opt("version")
        if(value !is Int || value !in 1..VERSION)
            throw LibraryIssue("此存档格式无法识别，请升级 Litz 后重试。未改写存档")
    }

    private const val CAP = 24 * 1024 * 1024

    fun record(c: Context, v: Volume) = JSONObject().apply {
        put("id",v.id)
        put("title",v.title)
        put("author",v.author)
        put("kind",v.kind)
        put("page",v.page)
        put("section",SectionKey.stable(v,v.page))
        put("offset",v.offset)
        put("location",v.location)
        put("percent",v.percent)
        put("at",v.at)
        put("opened",v.opened)
        put("seconds",v.seconds)
        put("shelf",v.shelf)
        put("groups",JSONArray(v.groups))
        put("series",v.series).put("volume",v.volume)
        put("tags",v.tags).put("memo",v.memo).put("summary",v.summary)
        put("marks",JSONArray(v.marks.toList()))
        put("favorite",v.favorite)
        put("pinned",v.pinned)
        if(v.plate>=0)put("plate",v.plate)
        put("quiet",v.quiet).put("noWatch",!v.watch).put("noRecord",!v.recordTime)
        put("finished",v.finished)
        put("notes",JSONArray(Notebook.all(c,v).map { it.json() }))
        if (v.online) put("serial",Serials.exportIndex(c,v))
        if (v.kind == "TXT") put("division",TextIndex.setting(c,v).json())
        BookTurns.get(c,v.id)?.let {put("turns",it.json())}
        ChapterPace.load(c,v.id).takeUnless {it==ChapterPace()}?.let {put("pace",it.json())}
        if (ReadingStyle.hasBook(c,v.id)) put("style",ReadingStyle.load(c,v.id).json())
    }

    fun validate(root: JSONObject): List<JSONObject> {
        readable(root)
        val entries = root.getJSONArray("books")
        val books = entries.objects()
        require(entries.length() == books.size && books.size <= 4096)
        val ids = mutableSetOf<String>()
        for (row in books) {
            val id = row.getString("id")
            check(id.matches(Regex("[a-f0-9]{32}")) && ids.add(id))
            require(row.getString("title").isNotBlank() && row.getLong("at") >= 0)
            row.optJSONObject("pace")?.let {ChapterPace.read(it)}
            row.optJSONObject("filters")?.let {FilterPlan.read(it)}
            val kind = row.getString("kind")
            if (kind in listOf("图漫","连载")) require(row.has("serial") && !row.has("file"))
            else {
                require(kind.lowercase() in BookFiles.formats)
                BlobId.read(row.getJSONObject("file"))
            }
        }
        root.optJSONObject("rules")?.let { RuleStore.validateTransfer(it) }
        return books
    }

    fun readIndex(plain: File): JSONObject {
        ZipFile(plain).use { z ->
            val entry = requireNotNull(z.getEntry("index"))
            require(z.size() == 1 && entry.size in 1..CAP.toLong())
            return JSONObject(z.getInputStream(entry).use { stream ->
                val data = ByteArray(entry.size.toInt())
                java.io.DataInputStream(stream).readFully(data)
                require(stream.read() == -1)
                data.decodeToString()
            }).also { validate(it) }
        }
    }

    suspend fun saveIndex(file: File, root: JSONObject, password: CharArray) {
        readable(root)
        val data = root.put("version",VERSION).toString().toByteArray()
        if (data.size > CAP) throw LibraryIssue("目录、规则和笔记合计超过 24 MB，请缩小范围")
        try {
            file.outputStream().use { stream ->
                ArchiveCipher.seal(stream,password) { z ->
                    z.putNextEntry(ZipEntry("index"))
                    z.write(data)
                    z.closeEntry()
                }
            }
        } finally { data.fill(0) }
    }

    suspend fun saveOriginal(c: Context, v: Volume, file: File, key: ByteArray) {
        val src = ReaderStore.file(c,v.id)
        if (!src.isFile) throw LibraryIssue("有旧书缺少原文件，请重新导入原件或只同步收藏")
        file.outputStream().use { stream ->
            ArchiveCipher.seal(stream,CharArray(0),key) { z ->
                z.putNextEntry(ZipEntry("original"))
                src.inputStream().use { it.copyTo(z,65536) }
                z.closeEntry()
            }
        }
    }

    suspend fun importOriginal(c: Context, row: JSONObject, plain: File) {
        val id = row.getString("id")
        val ext = row.getString("kind").lowercase()
        val temp = File.createTempFile("book-restore-",".source",c.cacheDir)
        try {
            ZipFile(plain).use { z ->
                val entry = requireNotNull(z.getEntry("original"))
                require(z.size()==1 && entry.size in 1..(640L shl 20))
                val hash = java.security.MessageDigest.getInstance("SHA-256")
                z.getInputStream(entry).use { src ->
                    temp.outputStream().use { out ->
                        val bytes = ByteArray(65536)
                        var size = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = src.read(bytes)
                            if (n < 0) break
                            size += n
                            require(size <= entry.size)
                            hash.update(bytes,0,n)
                            out.write(bytes,0,n)
                        }
                        require(size == entry.size)
                    }
                }
                check(hash.digest().take(16).joinToString("") { "%02x".format(it) } == id)
            }
            ReaderStore.importBook(c, Uri.fromFile(temp),"书籍."+ext)
            var book = ReaderStore.load(c,id)
            val division = Division.parse(row.optJSONObject("division"))
            if (ext == "txt" && division != Division()) book = TextIndex.apply(c,book,division)
            ReaderStore.write(c,book.copy(title=row.getString("title").take(150),
                author=row.optString("author").take(120)))
        } finally { temp.delete() }
    }

    fun merge(c: Context, row: JSONObject, fresh: Boolean):Boolean {
        val id = row.getString("id")
        val book = ReaderStore.load(c,id)
        val map=ChapterMap.resolve(c,book,row)?:return false
        val notes=row.optJSONArray("notes")?.objects().orEmpty().take(30000).map {value->
            val jot=Jot.read(value)
            val where=map[jot.point.section]?:return false
            if(where==jot.point.section)jot
            else jot.copy(point=jot.point.copy(section=where,title=book.pages[where].title,
                percent=where*100/book.pages.size))
        }
        val marks=row.optJSONArray("marks")
        val incoming=if(marks==null)emptyList() else
            (0 until minOf(30000,marks.length())).map {map[marks.optInt(it,-1)]?:return false}
        val at = row.getLong("at").coerceIn(0,8_000_000_000)
        val edit = ReaderStore.prefs(c).edit()
        if (fresh || at > book.at) {
            val remote=row.getInt("page")
            val page=map[remote]?:return false
            edit.putInt(id+"page",page).putLong(id+"at",at)
                .putInt(id+"offset",row.optInt("offset").coerceIn(0,50000000))
                .putInt(id+"percent",if(remote==page)row.optInt("percent",-1).coerceIn(-1,100) else -1)
                .putString(id+"location",row.optString("location").take(8192))
                .putBoolean(id+"finished",row.optBoolean("finished"))
                .remove(id+"tiny")
        }
        val remote=row.optJSONArray("groups")?.strings() ?: listOf(row.optString("shelf").take(40))
        ShelfFolders.put(edit,id,if(fresh)remote else book.groups+remote)
        if(fresh || book.series.isEmpty()) edit.putString(id+"series",row.field("series").take(60))
            .putInt(id+"volume",row.optInt("volume").coerceIn(0,100000))
        if(fresh || book.tags.isEmpty())edit.putString(id+"tags",row.field("tags").take(512))
        if(fresh || book.memo.isEmpty())edit.putString(id+"memo",row.field("memo").take(8192))
        if(fresh || book.summary.isEmpty())edit.putString(id+"summary",row.field("summary").take(8192))
        if(marks!=null) {
            edit.putStringSet(id+"marks",(book.marks+incoming).mapTo(hashSetOf()) { it.toString() })
        }
        edit.putBoolean(id+"favorite", book.favorite || row.optBoolean("favorite"))
            .putLong(id+"opened",maxOf(book.opened,row.optLong("opened").coerceIn(0,8_000_000_000)))
            .putLong(id+"seconds",maxOf(book.seconds,row.optLong("seconds").coerceIn(0,8_000_000_000)))
            .apply()
        if (notes.isNotEmpty()) Notebook.save(c,book,(Notebook.all(c,book)+notes).distinctBy { it.id })
        if(fresh) {
            ReaderStore.prefs(c).edit().putBoolean(id+"pinned",row.optBoolean("pinned"))
                .putInt(id+"plate",row.optInt("plate",-1).takeIf {it in 0..24}?:-1)
                .putBoolean(id+"quiet",row.optBoolean("quiet")).putBoolean(id+"noRecord",row.optBoolean("noRecord"))
                .putBoolean(id+"noWatch",row.optBoolean("noWatch")).apply()
            row.optJSONObject("turns")?.let {BookTurns.read(it).save(c,id)}
            row.optJSONObject("pace")?.let {ChapterPace.read(it).save(c,id)}
            row.optJSONObject("filters")?.let { FilterPlan.read(it).save(c,id) }
        }
        if (fresh) row.optJSONObject("style")?.let { ReadingStyle.load(c,id,it).save(c,id) }
        return true
    }

    fun mergeRules(c: Context, root: JSONObject) {
        root.optJSONObject("rules")?.let { RuleStore(c).restore(it) }
        root.optJSONArray("typography")?.let {TypePresets.merge(c,it)}
        root.optJSONArray("txtRules")?.let {TxtRules.merge(c,it)}
        val others = root.optJSONArray("sources")?.objects().orEmpty().map { ReadingSource(it) }
        if (others.isNotEmpty()) synchronized(Sources) {
            val known = Sources.list(c).map { it.id }.toHashSet()
            val missing = others.filter { it.name.isNotBlank() && it.url.isNotBlank() && known.add(it.id) }
            if (missing.isNotEmpty()) Sources.change(c,missing)
        }
        root.optJSONObject("groupLayout")?.let {ShelfFolders.restore(c,it)}
        val folders = root.optJSONArray("folders") ?: return
        val names = (0 until folders.length()).map { folders.getString(it) }
        ShelfFolders.save(c,ShelfFolders.names(c)+names)
    }
}
