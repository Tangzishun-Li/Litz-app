package site.litzs.pulse.data

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.BuildConfig
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.objects

internal data class ReleaseCandidate(
    val title:String,val artist:String,val album:String,val credit:String,val year:String,
    val seconds:Int,val disc:String,val number:String,val recording:String,val release:String,
    val remark:String=""
) {
    fun fields() = mapOf(LabelField.NAME to title,LabelField.ARTIST to artist,LabelField.ALBUM to album,
        LabelField.CREDIT to credit,LabelField.YEAR to year,LabelField.DISC to disc,LabelField.NUMBER to number)
        .filterValues { it.isNotBlank() }

    fun differentVersion(t:Track):Boolean {
        val original=t.originalLabel
        if (t.pressing.recordingId.isNotBlank() && recording.isNotBlank() && t.pressing.recordingId!=recording)return true
        if (!CreditRules.sameEdition(original.title+" "+original.album, "$title $remark $album"))return true
        return seconds>0 && t.duration>0 && kotlin.math.abs(seconds.toLong()-t.duration)>4
    }

    fun matches(t:Track):Boolean {
        if (differentVersion(t))return false
        if (t.pressing.recordingId.isNotBlank() && recording==t.pressing.recordingId)return true
        return seconds>0 && t.duration>0 && t.name.musicKey()==title.musicKey() && t.artist.isNotBlank() &&
            CreditRules.normalize(artist).musicKey()==CreditRules.normalize(t.artist).musicKey() &&
            (t.album.isBlank() || t.album.musicKey()==album.musicKey())
    }
}

internal class LookupIssue(val hint:String):IOException(hint)

/** Calls are explicit. Never attach a station cookie, a NAS token or a filename path. */
internal object ReleaseLookup {
    const val INFO="lookupMusic"
    const val IMAGES="lookupSleeve"
    private val id=Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val client=OkHttpClient.Builder().connectTimeout(7,TimeUnit.SECONDS).readTimeout(12,TimeUnit.SECONDS)
        .callTimeout(18,TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false)
        .followSslRedirects(false).build()
    private val mutex=Mutex()
    private var earliest=0L
    private var blockedUntil=0L
    private val cache=object:android.util.LruCache<String,String>(4*1024*1024) {
        override fun sizeOf(key:String,value:String)=value.length*2
    }
    fun allowed(c:Context,key:String)=MusicRoutes.prefs(c).getBoolean(key,false) && Part.MUSIC.enabled(c)
    fun allow(c:Context,key:String,on:Boolean) {
        MusicRoutes.prefs(c).edit().putBoolean(key,on).apply()
        if(!on && key==INFO)cache.evictAll()
    }
    private fun requirePolicy(c:Context,key:String) {
        if (!allowed(c,key))throw LookupIssue(if(key==INFO)"请先开启资料查询" else "请先开启封面查询")
        MusicRoutes.ensureNetwork(c)
    }
    private fun request(url:HttpUrl) = Request.Builder().url(url)
        .header("User-Agent","Litz/"+BuildConfig.VERSION_NAME+" ( https://github.com/Tangzishun-Li/Litz-app )")
        .build()
    private suspend fun fetch(c:Context,url:HttpUrl):JSONObject = withContext(Dispatchers.IO) {
        val raw=mutex.withLock {
            requirePolicy(c,INFO)
            cache.get(url.toString())?.let {return@withLock it}
            val now=SystemClock.elapsedRealtime()
            if(now<blockedUntil)throw LookupIssue("资料服务繁忙，请稍后再试")
            delay((earliest-now).coerceAtLeast(0))
            ensureActive()
            requirePolicy(c,INFO)
            earliest=SystemClock.elapsedRealtime()+1100
            client.newCall(request(url)).execute().use { response ->
                if(response.code==429 || response.code==503) {
                    blockedUntil=SystemClock.elapsedRealtime()+(response.header("Retry-After")?.toLongOrNull() ?: 60L)
                        .coerceIn(10,3600)*1000L
                    throw LookupIssue("资料服务限流，已暂停查询")
                }
                if(!response.isSuccessful)throw LookupIssue("没有找到这次发行资料，可换个关键词")
                val bytes=response.peekBody(2_097_153).bytes()
                require(bytes.size in 1..2_097_152)
                ensureActive()
                requirePolicy(c,INFO)
                bytes.decodeToString().also { cache.put(url.toString(),it) }
            }
        }
        JSONObject(raw)
    }
    private fun quoted(value:String)= "\""+value.trim().take(150).replace("\\","\\\\").replace("\"","\\\"")+"\""
    suspend fun suggestions(c:Context,t:Track,title:String,artist:String):List<ReleaseCandidate> {
        require(title.isNotBlank())
        val query="recording:"+quoted(title)+(if(artist.isNotBlank())" AND artist:"+quoted(artist) else "")
        val url="https://musicbrainz.org/ws/2/recording".toHttpUrl().newBuilder()
            .addQueryParameter("fmt","json").addQueryParameter("limit","12").addQueryParameter("query",query).build()
        val root=fetch(c,url)
        return withContext(Dispatchers.Default) {
            candidates(root).sortedBy { when { it.matches(t)->0; it.differentVersion(t)->2; else->1 } }
        }
    }
    private fun credit(o:JSONObject):String = o.optJSONArray("artist-credit")?.objects().orEmpty()
        .take(20).joinToString("") {
            it.optString("name").ifBlank { it.optJSONObject("artist")?.optString("name").orEmpty() }+
                it.optString("joinphrase")
        }.trim().take(180)
    private fun JSONObject.identifier()=optString("id").takeIf { it.matches(id) }.orEmpty()
    private fun JSONObject.year()=optString("date").take(4).takeIf { it.length==4 && it.all(Char::isDigit) }.orEmpty()
    private fun JSONObject.number()=optInt("position").takeIf { it in 1..9999 }?.toString().orEmpty()
    internal fun candidates(root:JSONObject):List<ReleaseCandidate> =
        root.optJSONArray("recordings")?.objects().orEmpty().take(12).flatMap { recording ->
            val editions=recording.optJSONArray("releases")?.objects().orEmpty()
            editions.take(6).ifEmpty { listOf(JSONObject()) }.map { release ->
                val disc=release.optJSONArray("media")?.optJSONObject(0)
                val track=disc?.optJSONArray("track")?.optJSONObject(0)
                ReleaseCandidate(recording.optString("title").take(180),credit(recording),release.optString("title").take(180),
                    credit(release),release.year(),recording.optInt("length")/1000,disc?.number().orEmpty(),
                    track?.number().orEmpty(),recording.identifier(),release.identifier(),recording.optString("disambiguation").take(100))
            }
        }.filter { it.title.isNotBlank() }.distinctBy { it.recording to it.release }.take(48)

    suspend fun album(c:Context,release:String):List<ReleaseCandidate> {
        require(id.matches(release))
        val root=fetch(c,("https://musicbrainz.org/ws/2/release/$release?inc=recordings+artist-credits&fmt=json").toHttpUrl())
        require(root.identifier()==release)
        return withContext(Dispatchers.Default) { tracks(root) }
    }
    internal fun tracks(root:JSONObject):List<ReleaseCandidate> {
        val albumCredit=credit(root)
        return root.optJSONArray("media")?.objects().orEmpty().take(100).flatMap { medium ->
            medium.optJSONArray("tracks")?.objects().orEmpty().take(1000).mapNotNull { row ->
                val recording=row.optJSONObject("recording")?:return@mapNotNull null
                val artist=credit(row).ifBlank { credit(recording) }.ifBlank { albumCredit }
                ReleaseCandidate(row.optString("title").ifBlank {recording.optString("title")}.take(180),
                    artist,root.optString("title").take(180),albumCredit,root.year(),
                    row.optInt("length",recording.optInt("length"))/1000,medium.number(),row.number(),
                    recording.identifier(),root.identifier(),recording.optString("disambiguation").take(100))
            }
        }
    }
    fun albumEdits(rows:List<LabelRow>,tracks:List<ReleaseCandidate>,art:String=""):List<LabelChange> {
        val byTitle=tracks.groupBy { it.title.musicKey() }
        return rows.mapNotNull { row ->
            val choice=byTitle[row.track.name.musicKey()].orEmpty().singleOrNull { it.matches(row.track) }
                ?:return@mapNotNull null
            if (row.track.duration <= 0 || choice.seconds <= 0 ||
                row.track.pressing.releaseId.let { it.isNotBlank() && it != choice.release }) return@mapNotNull null
            row.change(choice.fields() + (LabelField.ART to art),fill=true,origin="MusicBrainz · 整张专辑",
                release=choice.release,recording=choice.recording)
        }
    }

    private val artLock=Mutex()
    private val covers=android.util.LruCache<String,String>(64)
    fun coverFile(c:Context,hash:String):File {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        return File(c.noBackupFilesDir,"music-art/$hash")
    }
    private const val MAX=5*1024*1024
    internal fun store(c:Context,bytes:ByteArray):String {
        require(bytes.size in 1..MAX)
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
        require(bounds.outWidth in 1..6000 && bounds.outHeight in 1..6000 &&
            bounds.outWidth.toLong()*bounds.outHeight<=24_000_000L)
        val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val target=coverFile(c,hash)
        if (!target.exists()) {target.parentFile?.mkdirs();BookFiles.atomic(target,bytes)}
        return hash
    }

    suspend fun importImage(c:Context,uri:Uri)=withContext(Dispatchers.IO) {
        require(uri.scheme=="content")
        requireNotNull(c.contentResolver.openInputStream(uri)).use { stream ->
            val bytes=java.io.ByteArrayOutputStream()
            val buffer=ByteArray(32*1024)
            while(true) {
                ensureActive()
                val n=stream.read(buffer)
                if(n<=0)break
                require(bytes.size()+n<=MAX)
                bytes.write(buffer,0,n)
            }
            store(c,bytes.toByteArray())
        }
    }
    internal fun safeHost(host:String)=host=="coverartarchive.org" || host=="archive.org" || host.endsWith(".archive.org")
    suspend fun cover(c:Context,release:String):String = withContext(Dispatchers.IO) {
        require(id.matches(release))
        artLock.withLock {
            requirePolicy(c,IMAGES)
            covers.get(release)?.let { if(coverFile(c,it).isFile)return@withLock it }
            var url="https://coverartarchive.org/release/$release/front-500".toHttpUrl()
            repeat(6) {
                ensureActive()
                requirePolicy(c,IMAGES)
                require(url.isHttps && url.port==443 && safeHost(url.host) && url.username.isEmpty() && url.password.isEmpty())
                val response=client.newCall(request(url)).execute()
                response.use {
                    if(it.isRedirect) {
                        val next=it.header("Location")?.let { value->url.resolve(value) } ?: throw IOException()
                        url=next.newBuilder().scheme("https").build()
                    } else {
                        if (!it.isSuccessful)throw LookupIssue("这个发行版暂时没有可用的正面封面")
                        val bytes=it.peekBody(MAX+1L).bytes()
                        ensureActive()
                        requirePolicy(c,IMAGES)
                        return@withLock store(c,bytes).also { saved -> covers.put(release,saved) }
                    }
                }
            }
            throw LookupIssue("封面跳转次数过多")
        }
    }
}
