package site.litzs.pulse.data

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.digest

internal val Track.phoneAudio get()=document.startsWith("content://")
internal data class MusicSpace(val copies:Long,val covers:Long,val free:Long)
internal data class FolderScan(val label:String,val added:Int,val skipped:Int,val limited:Boolean)

internal object PhoneAudio {
    private const val MAX_COPY=2_147_483_648L
    private const val MAX_ONLINE_ART=2*1024*1024
    private const val MAX_ONLINE_EDGE=4096
    private const val MAX_ONLINE_PIXELS=16_000_000L
    private const val MAX_ONLINE_CACHED=512*1024
    private const val ONLINE_ART_EDGE=560
    private const val ONLINE_COVER_HOST="music.126.net"
    private val onlineCoverPath=Regex("[A-Za-z0-9._~!\\$&'()*+,;=:@/-]+")
    private val hostLabel=Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val formats=setOf("mp3","flac","ogg","opus","m4a","wav","aac","amr","aiff","mid","mka","mp4","alac","oga","weba")
    private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(10,TimeUnit.SECONDS).readTimeout(35,TimeUnit.SECONDS).build()
    private val coverClient=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(8,TimeUnit.SECONDS)
        .readTimeout(15,TimeUnit.SECONDS).callTimeout(20,TimeUnit.SECONDS).build()
    private fun art(c:Context)=File(c.cacheDir,"song-art")
    private fun audio(c:Context)=File(c.noBackupFilesDir,"personal-audio")
    // 5.3.1 used the song key alone for both embedded and network images. A
    // previously cached server placeholder cannot be distinguished from a cover.
    // Keep phone files as-is, re-extract offline artwork and start a fresh NAS cache.
    private fun embedded(c:Context,t:Track)=File(art(c), (if(t.onNas)"embedded-" else "")+digest(t.key))
    fun cover(c:Context,t:Track):File {
        val local=embedded(c,t)
        if(!t.onNas || local.isFile || t.nasCover.isBlank())return local
        return remoteFile(c,owner(t),t.nasCover,560)
    }
    fun offline(c:Context,t:Track)=File(audio(c),digest(t.key))

    /** Only public cover hosts are fetchable. Never keep credentials, query tokens,
     * fragments, redirects or user-controlled paths on the way to MediaSession. */
    internal fun safeOnlineCover(raw:String):String? {
        val text=raw.trim()
        if(text.length !in 12..350 || !text.startsWith("https://",ignoreCase=true))return null
        if(text.any { it.code !in 0x21..0x7e || it=='\\' })return null
        if('?' in text || '#' in text)return null
        val slash=text.indexOf('/',8)
        if(slash<=8)return null
        val authority=text.substring(8,slash)
        if(authority.isEmpty() || '@' in authority || ':' in authority)return null
        val path=text.substring(slash)
        if(path.length !in 2..301 || "//" in path)return null
        val body=path.substring(1)
        if(!onlineCoverPath.matches(body))return null
        val segments=body.split('/')
        if(segments.any { it.isEmpty() || it=="." || it==".." })return null
        val parsed=text.toHttpUrlOrNull() ?: return null
        if(!parsed.isHttps || parsed.port!=443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            parsed.query!=null || parsed.fragment!=null || parsed.encodedPath!=path)return null
        val host=parsed.host.lowercase()
        if(host.length>253 || '.' !in host)return null
        val labels=host.split('.')
        if(labels.any { !hostLabel.matches(it) })return null
        if(!host.endsWith("."+ONLINE_COVER_HOST))return null
        return parsed.toString()
    }

    private fun onlineFile(c:Context,url:String)=File(art(c),"online-"+digest(url))
    private fun atomicSidecar(name:String)=name.endsWith(".new") || name.endsWith(".bak")
    private fun encodeOnlineCover(raw:ByteArray):ByteArray? {
        if(raw.isEmpty() || raw.size>MAX_ONLINE_ART)return null
        val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(raw,0,raw.size,bounds)
        val w=bounds.outWidth
        val h=bounds.outHeight
        if(w !in 1..MAX_ONLINE_EDGE || h !in 1..MAX_ONLINE_EDGE || w.toLong()*h>MAX_ONLINE_PIXELS)return null
        var sample=1
        while(maxOf(w,h)/sample>ONLINE_ART_EDGE)sample*=2
        val decoded=BitmapFactory.decodeByteArray(raw,0,raw.size,BitmapFactory.Options().apply {
            inSampleSize=sample
            inPreferredConfig=Bitmap.Config.ARGB_8888
        }) ?: return null
        try {
            val edge=maxOf(decoded.width,decoded.height)
            val scaled=if(edge>ONLINE_ART_EDGE)
                Bitmap.createScaledBitmap(decoded,
                    (decoded.width.toLong()*ONLINE_ART_EDGE/edge).toInt().coerceAtLeast(1),
                    (decoded.height.toLong()*ONLINE_ART_EDGE/edge).toInt().coerceAtLeast(1),true)
            else decoded
            try {
                val out=ByteArrayOutputStream()
                if(!scaled.compress(Bitmap.CompressFormat.JPEG,86,out))return null
                return out.toByteArray().takeIf { it.size in 1..MAX_ONLINE_CACHED }
            } finally { if(scaled!==decoded)scaled.recycle() }
        } finally { decoded.recycle() }
    }
    private suspend fun fetchOnlineCover(url:String):ByteArray?=suspendCancellableCoroutine { wait ->
        val request=Request.Builder().url(url)
            .header("Accept","image/jpeg,image/png,image/webp,image/gif")
            .header("Accept-Encoding","identity").build()
        val call=PlaybackTransport.use(coverClient).newCall(request)
        wait.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException) {
                if(wait.isActive)wait.resumeWith(Result.success<ByteArray?>(null))
            }
            override fun onResponse(call:Call,response:Response) {
                if(!wait.isActive){response.close();return}
                val value=try {
                    Result.success<ByteArray?>(response.use { res ->
                        if(res.code!=200)return@use null
                        if(res.body?.contentLength()?.let { it>MAX_ONLINE_ART.toLong() }==true)return@use null
                        val bytes=res.peekBody((MAX_ONLINE_ART+1).toLong()).bytes()
                        bytes.takeIf { it.isNotEmpty() && it.size<=MAX_ONLINE_ART }
                    })
                } catch(_:Exception) {
                    Result.success<ByteArray?>(null)
                }
                if(wait.isActive)wait.resumeWith(value)
            }
        })
    }
    private suspend fun onlineCover(c:Context,t:Track,network:Boolean):File? {
        if(!t.routeOnlineAudio)return null
        val url=safeOnlineCover(t.cover) ?: return null
        val file=onlineFile(c,url)
        if(usable(file))return file
        if(!network || offline(c,t).isFile)return null
        val version=cleared.value
        return requests[file.name.hashCode() and 31].withLock {
            if(!Part.MUSIC.enabled(c) || version!=cleared.value)return@withLock null
            if(usable(file))return@withLock file
            currentCoroutineContext().ensureActive()
            MusicRoutes.ensureNetwork(c)
            val raw=fetchOnlineCover(url) ?: return@withLock null
            currentCoroutineContext().ensureActive()
            if(!Part.MUSIC.enabled(c) || version!=cleared.value)return@withLock null
            val encoded=encodeOnlineCover(raw) ?: return@withLock null
            writes.withLock write@{
                if(!Part.MUSIC.enabled(c) || version!=cleared.value)return@write null
                file.parentFile?.mkdirs()
                BookFiles.atomic(file,encoded)
                validFiles.put(file.name,file.length() to file.lastModified())
                trimArtCache(c)
                file
            }
        }
    }
    private val artwork=MutableArtwork()
    private class MutableArtwork {
        private val files=object:android.util.LruCache<String,File>(512){}
        fun remember(t:Track,file:File)=files.put(t.key,file)
        fun find(t:Track)=files.get(t.key)
        fun clear()=files.evictAll()
    }
    fun cached(t:Track)=if(t.onNas || t.pressing.art.isNotEmpty())null else artwork.find(t)
    suspend fun space(c:Context)=withContext(Dispatchers.IO) {
        MusicSpace(audio(c).listFiles().orEmpty().sumOf {it.length()},art(c).listFiles().orEmpty().sumOf {it.length()},c.filesDir.usableSpace)
    }
    suspend fun clearCovers(c:Context)=withContext(Dispatchers.IO) {
        writes.withLock {
            art(c).listFiles().orEmpty()
                .filter { it.isFile && !atomicSidecar(it.name) }
                .forEach { it.delete() }
            artwork.clear()
            misses.evictAll()
            validFiles.evictAll()
            cleared.update { it+1L }
        }
    }
    private fun readCover(c:Context,t:Track,raw:ByteArray?) {
        if(raw==null || raw.size !in 1..(6 shl 20))return
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        BitmapFactory.decodeByteArray(raw,0,raw.size,bounds)
        if(bounds.outWidth !in 1..8000 || bounds.outHeight !in 1..8000)return
        val f=embedded(c,t)
        f.parentFile?.mkdirs()
        BookFiles.atomic(f,raw)
        artwork.remember(t,f)
    }
    private val writes=Mutex()
    private val cleared=MutableStateFlow(0L)
    val cacheVersion=cleared.asStateFlow()
    private val listChanges=MutableStateFlow(0L)
    val listVersion=listChanges.asStateFlow()
    fun retryListArt() {
        misses.evictAll()
        listChanges.update { it+1L }
    }

    private val requests=Array(32){Mutex()}
    private val groupLimit=Semaphore(3)
    private val misses=android.util.LruCache<String,Long>(384)
    private val validFiles=android.util.LruCache<String,Pair<Long,Long>>(512)
    private fun owner(t:Track)=t.document.removePrefix("litz-nas:").substringBefore(':')
    private fun remoteFile(c:Context,owner:String,id:String,edge:Int)=
        File(art(c),"nas2-"+edge+"-"+digest(owner+"|"+id))
    private fun ids(t:Track)=listOf(t.nasCover,t.pressing.nasAlbumArt)
        .map { it.artToken() }.filter { it.isNotEmpty() }.distinct()

    // Avoid a Keystore round trip per cached tile. Only non-secret identities
    // survive between requests and the snapshot is invalidated by any route change.
    @Volatile private var owners:Pair<Long,Set<String>>?=null
    private fun attached(c:Context,identity:String,revision:Long):Boolean {
        if(revision!=NasAccess.changes.value || !Part.MUSIC.enabled(c))return false
        val current=owners?.takeIf { it.first==revision } ?: synchronized(NasAccess) {
            owners?.takeIf { it.first==revision } ?: (revision to NasAccess.library(c).map {it.identity}.toSet())
                .also {owners=it}
        }
        return identity in current.second && revision==NasAccess.changes.value
    }

    // Only bounded, decodable images are admitted. A truncated or evicted
    // file is a cache miss, even when the old in-memory path still exists.
    private fun usable(file:File):Boolean {
        val size=file.length()
        if(size !in 1L..(2L shl 20))return false
        val stamp=size to file.lastModified()
        if(validFiles.get(file.name)==stamp)return true
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        BitmapFactory.decodeFile(file.path,bounds)
        if(bounds.outWidth !in 1..560 || bounds.outHeight !in 1..560)return false
        val bitmap=BitmapFactory.decodeFile(file.path,BitmapFactory.Options().apply {inSampleSize=4}) ?: return false
        bitmap.recycle()
        validFiles.put(file.name,stamp)
        return true
    }

    private suspend fun localArt(c:Context,t:Track):File? {
        if(t.pressing.art.isNotEmpty()) {
            val personal=ReleaseLookup.coverFile(c,t.pressing.art)
            if(personal.isFile)return personal
        }
        val f=embedded(c,t)
        if(f.isFile) { artwork.remember(t,f);return f }
        val copy=offline(c,t)
        if(!t.phoneAudio && !copy.isFile)return null
        val version=cleared.value
        return requests[f.name.hashCode() and 31].withLock {
            if(f.isFile)return@withLock f
            val media=MediaMetadataRetriever()
            val raw=try {
                if(copy.isFile)media.setDataSource(copy.path)
                else media.setDataSource(c,Uri.parse(t.document))
                media.embeddedPicture
            } catch(_:Exception){null} finally { runCatching {media.release()} }
            currentCoroutineContext().ensureActive()
            writes.withLock {
                if(version==cleared.value && Part.MUSIC.enabled(c))readCover(c,t,raw)
            }
            f.takeIf {it.isFile}
        }
    }

    // A privacy change may reuse a cover already on disk. Do not open a document
    // provider, extract embedded data, or fall through to a download on a miss.
    internal fun cachedArtwork(c: Context, t: Track): File? {
        if (!Part.MUSIC.enabled(c) || !t.song || t.key.isBlank()) return null
        if (t.onNas && (t.key != "nas-" + digest(t.document) ||
                !attached(c, owner(t), NasAccess.changes.value))) return null
        if (t.phoneAudio && t.key != digest(t.document)) return null
        if (t.pressing.art.isNotEmpty()) {
            ReleaseLookup.coverFile(c, t.pressing.art).takeIf { it.isFile }?.let { return it }
        }
        embedded(c, t).takeIf { it.isFile }?.let { return it }
        if (t.routeOnlineAudio) return safeOnlineCover(t.cover)?.let { onlineFile(c, it) }?.takeIf(::usable)
        if (!t.onNas) return null
        return ids(t).firstNotNullOfOrNull { id ->
            remoteFile(c, owner(t), id, 560).takeIf(::usable)
                ?: remoteFile(c, owner(t), id, 164).takeIf(::usable)
        }
    }

    // Local-only readers (notably an inactive widget) must never wake a NAS.
    suspend fun artwork(c:Context,t:Track,small:Boolean=false):File? =
        songArt(c,t,small,network=false)
    suspend fun listArt(c:Context,t:Track):File? = songArt(c,t,small=true,network=true)
    suspend fun playingArt(c:Context,t:Track):File? = songArt(c,t,small=false,network=true)

    // Give the media session only a small re-encoded bitmap. Never give it a
    // private path, the service URL, credentials or the original picture's EXIF.
    suspend fun notificationArt(c:Context,t:Track):ByteArray? = withContext(Dispatchers.IO) {
        val file=playingArt(c,t) ?: return@withContext null
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        BitmapFactory.decodeFile(file.path,bounds)
        val edge=maxOf(bounds.outWidth,bounds.outHeight)
        if(edge !in 1..8000)return@withContext null
        val settings=BitmapFactory.Options().apply {
            inSampleSize=1
            while(edge/inSampleSize>320)inSampleSize*=2
        }
        val image=BitmapFactory.decodeFile(file.path,settings) ?: return@withContext null
        try {
            ensureActive()
            val output=java.io.ByteArrayOutputStream()
            if(!image.compress(android.graphics.Bitmap.CompressFormat.JPEG,88,output))return@withContext null
            output.toByteArray().takeIf {it.size in 1..131072}
        } finally {image.recycle()}
    }

    private suspend fun songArt(c:Context,t:Track,small:Boolean,network:Boolean,
                                start: DeliveryLedger.Scope = deliveryEvidence.capture()):File? = withContext(Dispatchers.IO) {
        try {
            if(!Part.MUSIC.enabled(c))return@withContext null
            localArt(c,t)?.let {return@withContext it}
            // List thumbnails are not the current playback item: only reuse local
            // or already cached art unless the current track is being loaded.
            if(t.routeOnlineAudio)return@withContext onlineCover(c,t,network && !small)
            if(!t.onNas || t.key!="nas-"+digest(t.document))return@withContext null
            val candidates=ids(t)
            if(candidates.isEmpty())return@withContext null
            val proof = if (network && !small && Part.DEVICES.enabled(c))
                deliveryEvidence.begin(Transfer.COVER, t.key, scope = start) else null
            remoteArt(c,owner(t),candidates,small,network && !offline(c,t).isFile,proof) {
                val preferred=LitzPlayer.route.value.takeIf {LitzPlayer.state.value.track?.key==t.key}
                NasAccess.resolve(c,t,preferred).also {it.verifyRecording(t)}
            }
        } catch(e:CancellationException){throw e} catch(_:Exception){null}
    }

    suspend fun groupArt(c:Context,profile:NasProfile,group:NasGroup):File?=withContext(Dispatchers.IO) {
        val candidates=listOf(group.cover,if(group.album)group.id else "")
            .map { it.artToken() }.filter { it.isNotEmpty() }.distinct()
        try {
            remoteArt(c,profile.identity,candidates,small=true,network=true) { NasMusic(profile) }
        } catch(e:CancellationException){throw e} catch(_:Exception){null}
    }

    private suspend fun remoteArt(c:Context,identity:String,candidates:List<String>,small:Boolean,
                                  network:Boolean,proof: DeliveryLedger.Ticket? = null,
                                  client:suspend ()->NasMusic):File? {
        val version=cleared.value
        val revisions=NasAccess.changes.value
        val list=listChanges.value
        fun current()=version==cleared.value && attached(c,identity,revisions)
        fun canFetch()=network && current() && (!small || list==listChanges.value &&
            MusicRoutes.prefs(c).getBoolean("showNasArt",true))
        if(candidates.isEmpty() || !current())return null
        val edge=if(small)164 else 560
        fun cached(id:String):File? {
            val full=remoteFile(c,identity,id,560)
            if(usable(full))return full
            return if(small)remoteFile(c,identity,id,164).takeIf(::usable) else null
        }
        // An already cached album must not mask a different embedded song image.
        // When the reader is explicitly local, reuse any size already on disk.
        cached(candidates.first())?.let {return it.takeIf {current()}}
        if(!canFetch()) {
            for(id in candidates) {
                val saved=cached(id) ?: remoteFile(c,identity,id,164).takeIf(::usable)
                if(saved!=null)return saved.takeIf {current()}
            }
            return null
        }
        // Only tiles that survive a fling fetch art. Contention on one cover
        // does not take up the three download slots, or block audio streaming.
        if(small)delay(90)
        var api:NasMusic?=null
        for(id in candidates) {
            if(!canFetch())return null
            val file=remoteFile(c,identity,id,edge)
            val result=requests[file.name.hashCode() and 31].withLock {
                cached(id)?.let {return@withLock it}
                if((misses.get(file.name) ?: 0L)>android.os.SystemClock.elapsedRealtime())return@withLock null
                suspend fun fetch():File? {
                    if(!canFetch())return null
                    MusicRoutes.ensureNetwork(c)
                    val service=api ?: client().also {api=it}
                    if(!canFetch())return null
                    var route: String? = null
                    val bytes=try { service.image(id,edge) { route = it } } catch(_:MissingNasArt) {
                        if(canFetch())misses.put(file.name,android.os.SystemClock.elapsedRealtime()+30_000L)
                        return null
                    }
                    currentCoroutineContext().ensureActive()
                    return writes.withLock save@{
                        if(!canFetch())return@save null
                        file.parentFile?.mkdirs()
                        BookFiles.atomic(file,bytes)
                        deliveryEvidence.record(proof, route)
                        validFiles.put(file.name,file.length() to file.lastModified())
                        trimArtCache(c)
                        file
                    }
                }
                if(small)groupLimit.withPermit { fetch() } else fetch()
            }
            if(result!=null)return result.takeIf {current()}
        }
        return null
    }

    // Occasional maintenance on the I/O dispatcher. Never evict local labels,
    // phone artwork, offline audio or an AtomicFile that is being written.
    private var imageWrites=0
    private fun trimArtCache(c:Context) {
        if(++imageWrites%128!=0)return
        val files=art(c).listFiles().orEmpty().filter {
            it.isFile && !atomicSidecar(it.name) &&
                ((it.name.startsWith("nas2-") && '.' !in it.name) || it.name.startsWith("online-"))
        }
        var size=files.sumOf {it.length()}
        if(size<=64L*1024*1024)return
        for(f in files.sortedBy {it.lastModified()}) {
            val bytes=f.length()
            if(f.delete())size-=bytes
            if(size<=48L*1024*1024)break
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
    suspend fun save(c:Context,t:Track,progress:(Long)->Unit={}) =
        save(c, t, progress, deliveryEvidence.capture())

    private suspend fun save(c:Context,t:Track,progress:(Long)->Unit,start:DeliveryLedger.Scope)=withContext(Dispatchers.IO) {
        require(Part.MUSIC.enabled(c) && copying.add(t.key)){"已有任务或音乐模块已关闭"}
        try {
            when {
                t.phoneAudio->requireNotNull(c.contentResolver.openInputStream(Uri.parse(t.document))).use {
                    copyFile(c,t,it,t.bytes,progress)
                }
                t.onNas->{
                    MusicRoutes.ensureNetwork(c)
                    val ticket = if (Part.DEVICES.enabled(c)) deliveryEvidence.begin(Transfer.SAVE, scope = start) else null
                    val api=NasAccess.resolve(c,t)
                    api.verifyRecording(t)
                    val request = api.stream(t)
                    PlaybackTransport.use(client).newCall(request).execute().use {res->
                        val body=requireNotNull(res.body)
                        require(res.isSuccessful && body.contentType()?.let {it.type=="audio" || it.toString()=="application/octet-stream"}==true) {
                            "未收到可离线保存的音频"
                        }
                        val head=res.peekBody(128).bytes()
                        require(head.size>=16 && head.decodeToString().trimStart().firstOrNull() !in listOf('<','{','[')){"音频内容无效"}
                        body.byteStream().use {copyFile(c,t,it,body.contentLength(),progress)}
                        deliveryEvidence.record(ticket, Transfer.SAVE.route(request, res))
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
