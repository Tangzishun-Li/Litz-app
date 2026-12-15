package site.litzs.pulse.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import org.json.*
import site.litzs.pulse.reader.digest

internal data class QueueChoice(val title:String,val artist:String,val kind:String,val value:Track?)
internal data class QueuePreview(val entries:List<QueueChoice>,val selected:Int,val offset:Long,val mode:QueueMode,
    val shuffle:List<Int> = emptyList()) {
    val unavailable=entries.count {it.value==null}
    fun resume():Deck {
        val available=entries.mapNotNull {it.value}
        require(available.isNotEmpty()){"这台设备还没有可用的版本"}
        val index=entries.indices.firstOrNull {it>=selected && entries[it].value!=null}
            ?:entries.indexOfFirst {it.value!=null}
        val slot=entries.take(index).count {it.value!=null}
        val song=available[slot]
        val start=if(index==selected)offset.coerceIn(0,if(song.duration>0)song.duration*1000L else Long.MAX_VALUE) else 0L
        val deck=Deck(available,slot,start,song.duration*1000L,mode=mode)
        if(shuffle.isEmpty())return deck.prepared()
        val present=entries.indices.filter {entries[it].value!=null}.zip(deck.ids).toMap()
        return deck.copy(shuffled=shuffle.mapNotNull(present::get)).prepared()
    }
}

/** Portable listening state uses an allowlist. Never copy track URIs, artwork URLs,
 * account names, route identities or authorization. A missing reference is not a playable song. */
internal object MusicHandoff {
    private const val FILE="listening.json"
    private val remote=Regex("[a-f0-9]{24}")
    private val identity=Regex("[A-Za-z0-9_-]{1,128}")
    private val unsafe=Regex("""(?i)(?:://|^/|[A-Z]:\\|[?&](?:key|access_token|auth|token|pass|password)=)""")
    private fun safe(s:String)=s.take(160).takeUnless {unsafe.containsMatchIn(it)}.orEmpty()
    private fun code(t:Track)=t.document.substringAfter("litz-nas:","").substringAfter(':',"")
        .takeIf {it.matches(identity)}.orEmpty()
    private fun kind(t:Track)=when {t.onNas->"nas";t.phoneAudio->"local";else->"station"}
    fun encode(d:Deck):JSONObject {
        require(d.index in d.songs.indices && d.songs.size<=QueueIds.LIMIT)
        return JSONObject().put("version",1).put("position",if(d.ended)0 else d.position)
            .put("mode",d.mode.name).put("index",d.index)
            // Optional zero-based slots. The sender's occurrence IDs never leave the phone.
            .also {if(d.mode==QueueMode.RANDOM && d.shuffled.isNotEmpty())it.put("shuffle",JSONArray(d.playbackIndices()))}
            .put("songs",JSONArray().apply {
                for(t in d.songs){
                    val kind=kind(t)
                    val data=JSONObject().put("kind",kind).put("title",safe(t.originalLabel.title).ifBlank {"无标题"})
                        .put("artist",safe(t.originalLabel.artist)).put("album",safe(t.originalLabel.album)).put("seconds",t.duration)
                    if(kind=="station" && t.key.matches(remote)) {
                        data.put("ref",t.key).put("provider",t.source.takeIf {it in Track.origins}.orEmpty())
                    }
                    // Hash personal library IDs. Only a phone that has independently opened
                    // this recording can use this fast path. No foreign path becomes a URI.
                    if(kind=="nas" && code(t).isNotEmpty()) data.put("ref",digest("nas|"+code(t)))
                    put(data)
                }
            })
    }
    private fun matchKey(t:Track)=t.originalLabel.title.musicKey()+"\u0000"+t.originalLabel.artist.musicKey()
    fun preview(input:JSONObject,known:List<Track>,connected:Boolean):QueuePreview {
        val values=input.getJSONArray("songs")
        require(input.getInt("version")==1 && values.length() in 1..QueueIds.LIMIT)
        val local=known.filter {it.onNas || it.phoneAudio}.groupBy(::matchKey)
        val result=List(values.length()) {i->
            val row=values.getJSONObject(i)
            val key=row.optString("ref")
            val kind=row.getString("kind")
            require(kind in setOf("nas","local","station"))
            val source=row.optString("provider").takeIf {it in Track.origins}?:"在线"
            val ref=Track(key,safe(row.getString("title")),safe(row.optString("artist")),safe(row.optString("album")),
                source,row.optInt("seconds").coerceIn(0,604800),"song","","",0,"")
            val options=local[matchKey(ref)].orEmpty().filter {it.sameRecording(ref)}
            val song=when(kind) {
                "station"->if(connected && key.matches(remote))ref else null
                "nas"->options.filter {it.onNas && key==digest("nas|"+code(it))}.singleOrNull()
                else->options.filter {it.phoneAudio && it.album.musicKey()==ref.album.musicKey()}.singleOrNull()
            }
            QueueChoice(ref.name,ref.artist,kind,song)
        }
        val index=input.getInt("index")
        require(index in result.indices)
        val mode=QueueMode.valueOf(input.getString("mode"))
        val order=input.optJSONArray("shuffle")?.takeIf {mode==QueueMode.RANDOM && it.length()==result.size}
            ?.let {array->result.indices.map {array.optInt(it,-1)}}
            ?.takeIf {it.all {i->i in result.indices} && it.distinct().size==result.size}.orEmpty()
        return QueuePreview(result,index,input.getLong("position").coerceIn(0,604800000L),mode,order)
    }
    suspend fun inspect(c:Context,input:JSONObject,station:Boolean)=withContext(Dispatchers.IO) {
        val known=ListeningLibrary.entries(c,MusicView.ALL).map {it.track}
        val grants=c.contentResolver.persistedUriPermissions.filter {it.isReadPermission}.map {it.uri.toString()}
        val routes=NasRoute.entries.mapNotNull {NasAccess.read(c,it)?.identity}
        preview(input,known.filter {t->
            (t.onNas && routes.any {t.document.startsWith("litz-nas:$it:")}) ||
                (t.phoneAudio && grants.any {it==t.document || t.document.startsWith(it.trimEnd('/')+"/document/")}) ||
                ((t.phoneAudio || t.onNas) && PhoneAudio.offline(c,t).isFile)
        },station)
    }
    suspend fun saveFile(c:Context,d:Deck,uri:Uri,password:String)=withContext(Dispatchers.IO) {
        require(password.length in 10..256)
        val pass=password.toCharArray()
        try {
            val content=encode(d).toString().toByteArray()
            require(content.size<=20*1024*1024)
            requireNotNull(c.contentResolver.openOutputStream(uri,"wt")).use {out->
                ArchiveCipher.seal(out,pass) {zip->
                    zip.putNextEntry(ZipEntry(FILE));zip.write(content);zip.closeEntry()
                }
            }
        }finally{pass.fill('\u0000')}
    }
    suspend fun loadFile(c:Context,uri:Uri,password:String):JSONObject=withContext(Dispatchers.IO) {
        val pass=password.toCharArray()
        val tmp=File.createTempFile("listen-",".tmp",c.cacheDir)
        try {
            requireNotNull(c.contentResolver.openInputStream(uri)).use {ArchiveCipher.open(it,tmp,pass)}
            ZipFile(tmp).use {zip->
                val item=requireNotNull(zip.getEntry(FILE))
                require(zip.size()==1 && item.size in 1L..20L*1024*1024)
                val bytes=ByteArray(item.size.toInt())
                java.io.DataInputStream(zip.getInputStream(item)).use {it.readFully(bytes);require(it.read()==-1)}
                JSONObject(bytes.decodeToString())
            }
        }finally{tmp.delete();pass.fill('\u0000')}
    }
}
