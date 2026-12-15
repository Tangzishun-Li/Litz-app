package site.litzs.pulse.data

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.digest

internal val Track.phoneAudio get()=document.startsWith("content://")
internal data class MusicSpace(val copies:Long,val covers:Long,val free:Long)
internal data class FolderScan(val label:String,val added:Int,val skipped:Int,val limited:Boolean)

internal object PhoneAudio {
    private const val MAX_COPY=2_147_483_648L
    private val formats=setOf("mp3","flac","ogg","opus","m4a","wav","aac","amr","aiff","mid","mka","mp4","alac","oga","weba")
    private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(10,TimeUnit.SECONDS).readTimeout(35,TimeUnit.SECONDS).build()
    private fun art(c:Context)=File(c.cacheDir,"song-art")
    private fun audio(c:Context)=File(c.noBackupFilesDir,"personal-audio")
    fun cover(c:Context,t:Track)=File(art(c),digest(t.key))
    fun offline(c:Context,t:Track)=File(audio(c),digest(t.key))
    private val artwork=MutableArtwork()
    private class MutableArtwork {
        private val files=object:android.util.LruCache<String,File>(512){}
        fun remember(t:Track,file:File)=files.put(t.key,file)
        fun find(t:Track)=files.get(t.key)
        fun clear()=files.evictAll()
    }
    fun cached(t:Track)=artwork.find(t)
    suspend fun space(c:Context)=withContext(Dispatchers.IO) {
        MusicSpace(audio(c).listFiles().orEmpty().sumOf {it.length()},art(c).listFiles().orEmpty().sumOf {it.length()},c.filesDir.usableSpace)
    }
    suspend fun clearCovers(c:Context)=withContext(Dispatchers.IO) {
        art(c).listFiles().orEmpty().filter {it.isFile}.forEach { it.delete() }
        artwork.clear()
    }
    private fun readCover(c:Context,t:Track,raw:ByteArray?) {
        if(raw==null || raw.size !in 1..(6 shl 20))return
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        BitmapFactory.decodeByteArray(raw,0,raw.size,bounds)
        if(bounds.outWidth !in 1..8000 || bounds.outHeight !in 1..8000)return
        val f=cover(c,t)
        f.parentFile?.mkdirs()
        BookFiles.atomic(f,raw)
        artwork.remember(t,f)
    }
    suspend fun artwork(c:Context,t:Track,small:Boolean=false):File? = withContext(Dispatchers.IO) {
        if(t.pressing.art.isNotEmpty()) {
            val personal=ReleaseLookup.coverFile(c,t.pressing.art)
            if(personal.isFile)return@withContext personal
        }
        val f=cover(c,t)
        if(f.isFile) {artwork.remember(t,f);return@withContext f}
        if(small && t.onNas && t.nasCover.isNotEmpty()) {
            val owner=t.document.removePrefix("litz-nas:").substringBefore(':')
            val group=groupFile(c,owner,t.nasCover)
            if(group.isFile)return@withContext group
        }
        if(!t.phoneAudio && !offline(c,t).isFile)return@withContext null
        runCatching {
            val media=MediaMetadataRetriever()
            try{
                if(offline(c,t).isFile)media.setDataSource(offline(c,t).path)
                else media.setDataSource(c,Uri.parse(t.document))
                readCover(c,t,media.embeddedPicture)
            }finally{media.release()}
        }
        f.takeIf {it.isFile}
    }
    // The current song's sleeve and its album widget share one request. Lists remain local.
    private val groupLimit=Semaphore(2)
    private fun groupFile(c:Context,owner:String,id:String)=File(art(c),"group-"+digest(owner+"|"+id))
    suspend fun groupArt(c:Context,profile:NasProfile,group:NasGroup):File?=withContext(Dispatchers.IO) {
        if(group.cover.isEmpty() || !Part.MUSIC.enabled(c))return@withContext null
        val file=groupFile(c,profile.identity,group.cover)
        if(file.isFile)return@withContext file
        if(!MusicRoutes.prefs(c).getBoolean("showNasArt",true))return@withContext null
        // Skip transient items when the user flings a large list. Only visible groups fetch.
        delay(300)
        groupLimit.withPermit {
            coverRequests[group.cover.hashCode() and 7].withLock {
                if(file.isFile)return@withLock file
                if(!Part.MUSIC.enabled(c) || NasAccess.read(c,profile.mode)?.identity!=profile.identity)return@withLock null
                MusicRoutes.ensureNetwork(c)
                val bytes=NasMusic(profile).thumbnail(group)
                ensureActive()
                if(!Part.MUSIC.enabled(c) || NasAccess.read(c,profile.mode)?.identity!=profile.identity)return@withLock null
                file.parentFile?.mkdirs()
                BookFiles.atomic(file,bytes)
                file
            }
        }
    }
    private val coverRequests=Array(8){Mutex()}
    suspend fun playingArt(c:Context,t:Track):File? = withContext(Dispatchers.IO) {
        coverRequests[t.key.hashCode() and 7].withLock {
            artwork(c,t)?.let { return@withLock it }
            if(!t.onNas || t.nasCover.isBlank() || offline(c,t).isFile || !Part.MUSIC.enabled(c))
                return@withLock null
            try {
                MusicRoutes.ensureNetwork(c)
                val library=NasAccess.resolve(c,t,LitzPlayer.route.value.takeIf {LitzPlayer.state.value.track?.key==t.key})
                library.verifyRecording(t)
                val data=library.coverBytes(t)
                ensureActive()
                if(!Part.MUSIC.enabled(c))return@withLock null
                readCover(c,t,data)
                cached(t)
            } catch(e:CancellationException){throw e} catch(_:Exception){null}
        }
    }

    private fun metadata(c:Context,uri:Uri,name:String,bytes:Long,tags:MutableMap<String,SongTags>):Track? {
        if(uri.scheme!="content")return null
        val fileLabel=name.substringBeforeLast('.').take(180).ifBlank {"本地音频"}
        val key=digest(uri.toString())
        val reader=MediaMetadataRetriever()
        try {
            reader.setDataSource(c,uri)
            fun text(id:Int)=reader.extractMetadata(id)?.trim()?.take(180).orEmpty()
            if(text(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)=="no")return null
            val duration=(text(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull()?:0L)/1000
            fun number(id:Int)=text(id).substringBefore('/').toIntOrNull()?.takeIf {it in 1..9999}?.toString().orEmpty()
            val pressing=Pressing(year=number(MediaMetadataRetriever.METADATA_KEY_YEAR),
                credit=text(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                number=number(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
                disc=number(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
                embeddedCover=runCatching { reader.embeddedPicture!=null }.getOrDefault(false))
            val t=Track(key,text(MediaMetadataRetriever.METADATA_KEY_TITLE).ifBlank {fileLabel},
                text(MediaMetadataRetriever.METADATA_KEY_ARTIST),text(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                "本机",duration.coerceIn(0,Int.MAX_VALUE.toLong()).toInt(),"song","","",bytes,"",uri.toString(),pressing=pressing)
            tags[key]=SongTags.from(uri,runCatching {text(MediaMetadataRetriever.METADATA_KEY_GENRE)}.getOrDefault(""))
            return t
        } catch(e:SecurityException){throw e}
        catch(_:Exception) {
            // Keep a file usable by Media3 when the platform metadata reader does not know its tags.
            c.contentResolver.openFileDescriptor(uri,"r")?.use {return Track(key,fileLabel,"","","本机",0,"song","","",bytes,"",uri.toString())}
            return null
        } finally{runCatching {reader.release()}}
    }
    suspend fun readDocuments(c:Context,uris:List<Uri>):List<Track> = withContext(Dispatchers.IO) {
        require(uris.size<=QueueIds.LIMIT)
        val resolver=c.contentResolver
        val tags=hashMapOf<String,SongTags>()
        val list=uris.distinct().mapNotNull {uri->
            ensureActive()
            if(uri.scheme!="content")return@mapNotNull null
            runCatching {
                runCatching {resolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)}
                val data=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)?.use {
                    if(it.moveToFirst())it.getString(0).orEmpty() to it.getLong(1) else null
                }
                metadata(c,uri,data?.first.orEmpty(),data?.second?:0L,tags)
            }.getOrNull()
        }
        if(list.isNotEmpty())ListeningLibrary.registerIndexed(c,list,emptyMap(),tags)
        list
    }
    suspend fun scan(c:Context,tree:Uri,progress:(Int)->Unit={}):FolderScan = withContext(Dispatchers.IO) {
        require(tree.scheme=="content" && DocumentsContract.isTreeUri(tree))
        val resolver=c.contentResolver
        val flags=Intent.FLAG_GRANT_READ_URI_PERMISSION
        if(resolver.persistedUriPermissions.none { it.uri==tree && it.isReadPermission })
            resolver.takePersistableUriPermission(tree,flags)
        val root=DocumentsContract.getTreeDocumentId(tree)
        val label=root.substringAfterLast('/').substringAfterLast(':').take(72).ifBlank {"音乐文件夹"}
        val dirs=ArrayDeque<Pair<String,String>>()
        val tags=hashMapOf<String,SongTags>()
        dirs.add(root to label)
        val seen=hashSetOf<String>()
        var count=0
        var skipped=0
        val pending=mutableListOf<Track>()
        val texts=hashMapOf<String,String>()
        suspend fun flush() {
            if(pending.isEmpty())return
            ListeningLibrary.registerIndexed(c,pending.toList(),texts.toMap(),tags.toMap())
            pending.clear();texts.clear();tags.clear()
            withContext(Dispatchers.Main){progress(count)}
        }
        val projection=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE)
        var visited=0
        var limited=false
        while(dirs.isNotEmpty() && !limited){
            ensureActive()
            val (id,directory)=dirs.removeFirst()
            if(!seen.add(id))continue
            val uri=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id)
            val local=mutableListOf<Triple<Uri,String,Long>>()
            val lrc=mutableMapOf<String,MutableMap<String,Uri>>()
            val children=resolver.query(uri,projection,null,null,null)?:error("音乐目录暂时不可用")
            children.use {cursor->
                while(cursor.moveToNext()){
                    ensureActive()
                    if(++visited>75000 || count+local.size>=QueueIds.LIMIT) {limited=true;break}
                    val row=cursor.getString(0)?:continue
                    val name=cursor.getString(1).orEmpty()
                    val type=cursor.getString(2).orEmpty()
                    if(type==Document.MIME_TYPE_DIR){dirs.add(row to name.take(120).ifBlank {"音乐文件夹"});continue}
                    val f=DocumentsContract.buildDocumentUriUsingTree(tree,row)
                    val ext=name.substringAfterLast('.',"").lowercase()
                    when {
                        ext in setOf("lrc","yrc","ttml")->{
                            val base=name.substringBeforeLast('.').lowercase()
                            lrc.getOrPut(base){mutableMapOf()}[ext]=f
                        }
                        type.startsWith("audio/") || ext in formats->local.add(Triple(f,name,cursor.getLong(3)))
                    }
                }
            }
            for ((uriSong,name,size) in local) {
                ensureActive()
                val t=try {metadata(c,uriSong,name,size,tags)}catch(e:SecurityException){throw e}catch(_:Exception){null}
                if(t==null)skipped++ else {
                    tags[t.key]=(tags[t.key]?:SongTags()).copy(folder=directory,folderKey=tree.authority+"|"+id)
                    pending+=t
                    count++
                    val stem=name.substringBeforeLast('.').lowercase()
                    val sources=buildList {
                        for((suffix,label) in listOf("" to "本机",".zh" to "译词",".translation" to "译词",
                            ".roma" to "音译",".romaji" to "音译")) {
                            val files=lrc[stem+suffix] ?: continue
                            for (ext in listOf("ttml","yrc","lrc")) files[ext]?.let {
                                add(label+" "+ext.uppercase() to it.toString())
                            }
                        }
                    }
                    if(sources.isNotEmpty())texts[t.key]=SongLyrics.references(sources)
                    if(pending.size>=32)flush()
                }
            }
        }
        flush()
        ListeningLibrary.rememberFolder(c,tree.toString(),label)
        SongLyrics.invalidate()
        FolderScan(label,count,skipped,limited)
    }
    suspend fun lyrics(c:Context,t:Track):String = SongLyrics.sidecars(c,t).firstOrNull()?.second.orEmpty()

    private suspend fun copyFile(c:Context,t:Track,input:InputStream,total:Long,onBytes:(Long)->Unit) {
        require(total<=MAX_COPY && total.coerceAtLeast(0)+16_777_216<c.filesDir.usableSpace){"空间不足或单首超过 2 GB"}
        val path=offline(c,t)
        path.parentFile?.mkdirs()
        val file=AtomicFile(path)
        val out=file.startWrite()
        try {
            val buf=ByteArray(64*1024)
            var count=0L
            while(true){
                currentCoroutineContext().ensureActive()
                check(Part.MUSIC.enabled(c)) { "音乐模块已关闭" }
                if(t.onNas)MusicRoutes.ensureNetwork(c)
                val n=input.read(buf)
                if(n<0)break
                count+=n
                require(count<=MAX_COPY){"单首超过 2 GB"}
                out.write(buf,0,n)
                if(count%(512*1024)<n)withContext(Dispatchers.Main){onBytes(count)}
            }
            require(count>0 && (total<=0 || total==count)){"音频不完整，请重试"}
            currentCoroutineContext().ensureActive()
            file.finishWrite(out)
        }catch(e:Throwable){file.failWrite(out);throw e}
        ListeningLibrary.local(c,t,true)
    }
    private val copying=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    suspend fun save(c:Context,t:Track,progress:(Long)->Unit={})=withContext(Dispatchers.IO) {
        require(Part.MUSIC.enabled(c) && copying.add(t.key)){"已有任务或音乐模块已关闭"}
        try {
            when {
                t.phoneAudio->requireNotNull(c.contentResolver.openInputStream(Uri.parse(t.document))).use {
                    copyFile(c,t,it,t.bytes,progress)
                }
                t.onNas->{
                    MusicRoutes.ensureNetwork(c)
                    val api=NasAccess.resolve(c,t)
                    api.verifyRecording(t)
                    PlaybackTransport.use(client).newCall(api.stream(t)).execute().use {res->
                        val body=requireNotNull(res.body)
                        require(res.isSuccessful && body.contentType()?.let {it.type=="audio" || it.toString()=="application/octet-stream"}==true) {
                            "未收到可离线保存的音频"
                        }
                        val head=res.peekBody(128).bytes()
                        require(head.size>=16 && head.decodeToString().trimStart().firstOrNull() !in listOf('<','{','[')){"音频内容无效"}
                        body.byteStream().use {copyFile(c,t,it,body.contentLength(),progress)}
                    }
                }
                else->error("仅可保存已授权的个人文件和飞牛音频")
            }
        } finally{copying.remove(t.key)}
    }
    suspend fun clear(c:Context,t:Track)=withContext(Dispatchers.IO) {
        val file=offline(c,t)
        check(copying.add(t.key)){"副本正在处理"}
        try {
            check(!file.exists() || file.delete()){"暂时无法清除此副本"}
            ListeningLibrary.local(c,t,false)
        } finally {copying.remove(t.key)}
    }
}
