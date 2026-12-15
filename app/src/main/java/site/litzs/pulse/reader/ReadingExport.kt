package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.*
import java.nio.charset.Charset
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.zip.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*
import site.litzs.pulse.data.ReaderStore.data

internal enum class BookOutput(val label:String,val ext:String) {
    ORIGINAL("保留原格式",""), TEXT("TXT","txt"), MARKDOWN("Markdown","md"), EPUB("纯文字 EPUB","epub"),
    COMIC("CBZ","cbz"), IMAGES("原图 ZIP","zip"), MARKS("书签 JSON","json"), NOTES("笔记 Markdown","md")
}
internal data class BookOutputOptions(val type:BookOutput=BookOutput.ORIGINAL,val start:Int=1,val finish:Int?=null,
    val charset:String="UTF-8",val headings:Boolean=true,val clean:Boolean=false,val title:String="") {
    val text get()=type in setOf(BookOutput.TEXT,BookOutput.MARKDOWN,BookOutput.EPUB)
    val images get()=type==BookOutput.COMIC || type==BookOutput.IMAGES
    fun range(v:Volume):IntRange {
        if(type==BookOutput.ORIGINAL)return v.pages.indices
        val a=start-1
        val end=minOf(v.pages.size,finish?:v.pages.size)
        require(a in 0 until end){"超出这本书的章节范围"}
        return a until end
    }
    fun name(v:Volume):String {
        val suffix=when {
            type!=BookOutput.ORIGINAL->type.ext
            v.comic->"cbz"
            v.online->"txt"
            else->v.kind.lowercase()
        }
        val base=title.ifBlank {"{书名}"}.replace("{书名}",v.title).replace("{作者}",v.author)
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""),"_").trim(' ','.').take(68).ifBlank {"书籍"}
        return base+"."+suffix
    }
}
internal data class ExportEntry(val book:Volume,val name:String,val range:IntRange,val problem:String="")
internal object ReadingExport {
    val encodings=listOf("UTF-8","UTF-16LE","GB18030","Big5")
    fun canText(v:Volume)=!v.comic && v.kind in listOf("TXT","连载","MD","HTML","EPUB")
    fun allowed(all:List<Volume>)=BookOutput.entries.filter {t->
        when(t) {
            BookOutput.ORIGINAL,BookOutput.MARKS,BookOutput.NOTES->true
            BookOutput.COMIC,BookOutput.IMAGES->all.all {it.comic}
            else->all.all(::canText)
        }
    }
    suspend fun plan(c:Context,books:List<Volume>,options:BookOutputOptions)=withContext(Dispatchers.IO) {
        val names=mutableSetOf<String>()
        books.distinctBy {it.id}.map {v->
            val name=options.name(v)
            val extension=name.substringAfterLast('.')
            var actual=name
            var copy=2
            while(!names.add(actual.lowercase()))actual=name.substringBeforeLast('.')+" ("+(copy++)+")."+extension
            try{
                val range=options.range(v)
                val missing=if(v.online && options.type !in setOf(BookOutput.MARKS,BookOutput.NOTES))
                    range.count {i->File(ReaderStore.folder(c,v.id),v.pages[i].src).length()<=0} else 0
                val problem=when {
                    missing>0->"缺少 "+missing+(if(v.comic)" 页" else " 章")+"，请先缓存"
                    options.type !in allowed(listOf(v))->"该格式不适用于本书"
                    options.text && range.any {v.pages[it].picture}->"包含纯图片页，请选原格式"
                    options.type==BookOutput.MARKS && Notebook.all(c,v).none {it.bookmark && it.point.section in range}->"所选范围没有书签"
                    options.type==BookOutput.NOTES && Notebook.all(c,v).none {it.point.section in range}->"所选范围没有批注"
                    else->""
                }
                ExportEntry(v,actual,range,problem)
            }catch(e:IllegalArgumentException){ExportEntry(v,actual,IntRange.EMPTY,"请检查范围")}
        }
    }
    suspend fun used(c:Context,books:List<Volume>):List<ReadingSource> = withContext(Dispatchers.IO){
        val keys=linkedSetOf<String>()
        for(v in books.filter {it.online && !it.secret && !it.archived}){
            val root=Serials.exclusive(v.id){Serials.exportIndex(c,v)}
            keys+=root.field("site")
            root.getJSONArray("chapters").objects().forEach {ch->ch.optJSONObject("using")?.let {keys+=it.field("site")}}
        }
        Sources.list(c).filter {it.id in keys}
    }
    private suspend fun chapter(c:Context,v:Volume,i:Int,raw:BookOutputOptions):Pair<String,String> {
        val leaf=v.pages[i]
        val content=when(v.kind) {
            "连载","TXT"->{
                require(leaf.src.matches(Regex("(?:web-|part-)[0-9a-f]+")))
                File(ReaderStore.folder(c,v.id),leaf.src).readText()
            }
            else->ReaderStore.content(c,v,i)
        }
        val body=if(content.substringBefore('\n').trim()==leaf.title)content.substringAfter('\n',"") else content
        if(!raw.clean)return leaf.title to body
        val adjusted=if(v.online || v.kind=="TXT") {
            val input=ChapterInput(leaf.title,content)
            input.text(input.change(ReadingCleanup.plan(c,v)))
        }else body
        return ReadingCleanup.apply(c,v,leaf.title,true) to ReadingCleanup.apply(c,v,adjusted,false)
    }

    private fun ZipOutputStream.entry(name:String,data:ByteArray,plain:Boolean=false) {
        val item=ZipEntry(name)
        if(plain) {
            item.method=ZipEntry.STORED
            item.crc=CRC32().apply {update(data)}.value
            item.size=data.size.toLong()
            item.compressedSize=item.size
        }
        putNextEntry(item);write(data);closeEntry()
    }
    private fun escape(s:String)=BookFiles.escape(s.filter { it>=' ' || it in "\t\n\r" })
    private suspend fun epub(c:Context,row:ExportEntry,options:BookOutputOptions,z:ZipOutputStream) {
        val v=row.book
        val title=escape(v.title)
        val nav=StringBuilder()
        val manifest=StringBuilder()
        val spine=StringBuilder()
        z.entry("mimetype","application/epub+zip".toByteArray(),true)
        z.entry("META-INF/container.xml",("""<?xml version="1.0" encoding="UTF-8"?>
<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles>
<rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""").toByteArray())
        for(i in row.range) {
            currentCoroutineContext().ensureActive()
            val (name,text)=chapter(c,v,i,options)
            val label=escape(name).ifBlank {"第 "+(i+1)+" 章"}
            val id="c"+(i+1)
            val file=id+".xhtml"
            nav.append("""<li><a href="$file">$label</a></li>""")
            manifest.append("""<item id="$id" href="$file" media-type="application/xhtml+xml"/>""")
            spine.append("""<itemref idref="$id"/>""")
            val body=buildString {
                append("""<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh"><head><title>$label</title></head><body>""")
                if(options.headings)append("<h1>$label</h1>")
                for(line in text.lineSequence())append("<p>"+escape(line)+"</p>")
                append("</body></html>")
            }
            z.entry(file,body.toByteArray())
        }
        val uuid=UUID.randomUUID()
        val whenMade=Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val author=if(v.author.isNotBlank())"<dc:creator>"+escape(v.author)+"</dc:creator>" else ""
        z.entry("nav.xhtml","""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>目录</title></head><body><nav epub:type="toc"><h1>目录</h1><ol>$nav</ol></nav></body></html>""".toByteArray())
        z.entry("content.opf","""<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="uid">urn:uuid:$uuid</dc:identifier><dc:title>$title</dc:title>$author<dc:language>zh</dc:language>
<meta property="dcterms:modified">$whenMade</meta></metadata>
<manifest><item id="navigation" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>$manifest</manifest>
<spine>$spine</spine></package>""".toByteArray())
    }
    private suspend fun comic(c:Context,row:ExportEntry,z:ZipOutputStream) {
        val v=row.book
        require(v.comic)
        val local=if(v.online)null else ReaderStore.archive(ReaderStore.file(c,v.id))
        try {
            for(i in row.range){
                currentCoroutineContext().ensureActive()
                val src=v.pages[i].src
                val raw=if(local!=null)local.data(src,32*1024*1024) else {
                    require(src.matches(Regex("web-[0-9a-f]{32}")))
                    File(ReaderStore.folder(c,v.id),src).readBytes()
                }
                val info=android.graphics.BitmapFactory.Options().apply {inJustDecodeBounds=true}
                android.graphics.BitmapFactory.decodeByteArray(raw,0,raw.size,info)
                require(info.outWidth>0 && info.outHeight>0){"图片不可读，请重新缓存"}
                val ext=info.outMimeType?.substringAfter('/')?.takeIf {it.matches(Regex("[a-z0-9]{3,5}"))}?:"jpg"
                z.entry((i+1).toString().padStart(6,'0')+"."+ext,raw,true)
            }
        }finally {local?.close()}
    }
    suspend fun stage(c:Context,row:ExportEntry,options:BookOutputOptions):File=withContext(Dispatchers.IO) {
        val v=row.book
        require(row.problem.isEmpty() && row.range==options.range(v)){"请先重新预览"}
        require(!ShelfFolders.isPrivate(c,v.id) || PrivateShelf.unlocked.value){"请先解锁私密书架"}
        val temp=File.createTempFile("reading-export-",".part",c.cacheDir)
        try {
            temp.outputStream().buffered().use {out->
                when {
                    options.type==BookOutput.MARKS || options.type==BookOutput.NOTES->{
                        val notes=Notebook.all(c,v).filter {it.point.section in row.range}
                        val data=if(options.type==BookOutput.MARKS)JSONArray(notes.filter {it.bookmark}.map {it.json()}).toString(2)
                            else Notebook.export(v,notes)
                        out.write(data.toByteArray())
                    }
                    options.type==BookOutput.ORIGINAL && !v.online->BookTransfer.original(c,v,out)
                    options.images || v.comic->ZipOutputStream(out).use {comic(c,row,it)}
                    options.type==BookOutput.EPUB->ZipOutputStream(out).use {epub(c,row,options,it)}
                    else->{
                        require(options.charset in encodings && canText(v))
                        val encoder=Charset.forName(options.charset).newEncoder()
                        OutputStreamWriter(out,encoder).buffered().use {writer->
                            val markdown=options.type==BookOutput.MARKDOWN
                            if(markdown)writer.appendLine("# "+v.title).appendLine()
                            for(i in row.range){
                                ensureActive()
                                val (title,body)=chapter(c,v,i,options)
                                if(options.headings)writer.appendLine((if(markdown)"## " else "")+title)
                                writer.appendLine(body).appendLine()
                            }
                        }
                    }
                }
            }
            require(temp.length()>0){"导出文件为空"}
            temp
        }catch(e:Throwable){temp.delete();throw e}
    }
    suspend fun save(c:Context,from:File,target:Uri)=withContext(Dispatchers.IO){
        requireNotNull(c.contentResolver.openOutputStream(target,"wt")).use {out->
            from.inputStream().use {src->src.copyTo(out)}
        }
        Unit
    }
    suspend fun createIn(c:Context,folder:Uri,name:String,from:File):String=withContext(Dispatchers.IO){
        val root=DocumentsContract.buildDocumentUriUsingTree(folder,DocumentsContract.getTreeDocumentId(folder))
        val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.'))?:"application/octet-stream"
        val target=requireNotNull(DocumentsContract.createDocument(c.contentResolver,root,mime,name)){"请选择可写文件夹"}
        save(c,from,target)
        runCatching {c.contentResolver.query(target,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)
            ?.use {if(it.moveToFirst())it.getString(0) else null}}.getOrNull()?:name
    }
}
