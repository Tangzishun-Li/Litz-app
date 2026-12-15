package site.litzs.pulse.data

import android.content.Context
import android.net.Uri
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.digest

internal data class VaultMix(val title:String,val pinned:Boolean,val keys:List<String>)
internal class VaultLibrary(val stamp:Long,val rows:List<LabelRow>,val likes:Set<String>,
    val mixes:List<VaultMix>,val marks:List<MusicBookmark>)
internal class VaultWords(val track:Track,val offset:Int?,val instrumental:Boolean?,val custom:String)
internal class VaultPlan(val checksum:String,val stamp:Long,val profile:Long,val total:Int,val matched:Int,val missingMixes:Int,
    val conflicts:Int,val edits:List<LabelChange>,val likes:Set<String>,val marks:List<MusicBookmark>,
    val mixes:List<VaultMix>,val words:List<VaultWords>) {
    val count get()=edits.size+likes.size+marks.size+mixes.size+words.size
}

/** A new device has new random route IDs. Use a per-archive lookup for the same server,
 * named music account and song ID, not any login secret. Anonymous API keys have no stable
 * user name and need the explicitly paired home identity, or the original local reference. */
internal class VaultNas(private val salt:String,profiles:List<NasProfile>,paired:Boolean) {
    private val owners=profiles.associateBy { it.identity }
    private val canonical=profiles.firstOrNull {paired && it.mode==NasRoute.HOME && !it.useKey}
    fun token(t:Track):String? {
        if(!t.onNas || salt.isBlank() || t.originalLabel.artist.isBlank() || t.duration<=0)return null
        val item=t.document.removePrefix("litz-nas:")
        val route=owners[item.substringBefore(':')] ?: return null
        val profile=canonical ?: route
        val id=item.substringAfter(':',"")
        if(profile.useKey || id.isBlank() || id.length>240 || t.key!="nas-"+digest(t.document))return null
        return digest(JSONArray(listOf("song-v1",salt,profile.url.toString(),profile.account,id)).toString())
    }
    companion object {
        fun read(c:Context,salt:String)=VaultNas(salt,NasRoute.entries.mapNotNull {NasAccess.read(c,it)},MusicRoutes.paired(c))
    }
}

/** The encrypted archive stores relationships, never the media URI, stream, login or NAS account.
 * Never collapse two different recordings or pick one of several possible destinations. */
internal object MusicVault {
    private const val INDEX="records-v1.json"
    private const val MAX=256L*1024*1024
    private const val INDEX_MAX=16*1024*1024
    private const val IMAGE_MAX=5*1024*1024
    private val hash=Regex("[a-f0-9]{64}")
    private val idPattern=Regex("[a-fA-F0-9]{32}")
    private fun sha(value:ByteArray)=MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString(""){"%02x".format(it)}
    private fun signature(t:Track)=with(t.originalLabel) {
        digest(JSONArray(listOf(title.musicKey(),artist.musicKey(),album.musicKey(),t.duration,t.source)).toString())
    }
    private fun local(t:Track):String? = if(t.phoneAudio && t.duration>0 && t.originalLabel.artist.isNotBlank())
        signature(t) else null
    private fun ids(values:List<String>)=JSONArray().apply { values.forEach {put(digest(it))} }
    private fun File.limited(size:Int):ByteArray {
        require(length() in 1..size.toLong())
        return readBytes().also { require(it.size in 1..size) }
    }
    private inline fun <T> JSONArray.mapRows(max:Int,read:(Int)->T):List<T> {
        require(length()<=max)
        return List(length()){read(it)}
    }
    private fun ZipFile.bytes(name:String,limit:Int):ByteArray {
        val entry=requireNotNull(getEntry(name))
        require(entry.size in 1..limit.toLong())
        val bytes=ByteArray(entry.size.toInt())
        DataInputStream(getInputStream(entry)).use { it.readFully(bytes); require(it.read()==-1) }
        return bytes
    }

    suspend fun save(c:Context,uri:Uri,password:String)=withContext(Dispatchers.IO) {
        require(uri.scheme=="content" && password.length in 10..256 && Part.MUSIC.enabled(c))
        val data=ListeningLibrary.forVault(c)
        val salt=java.util.UUID.randomUUID().toString()
        val nas=VaultNas.read(c,salt)
        require(data.mixes.size<=4000 && data.mixes.sumOf {it.keys.size.toLong()}<=200000)
        val linked=data.mixes.flatMapTo(mutableSetOf()) {it.keys}
        linked+=data.likes
        data.marks.forEach {linked+=it.cover.key}
        val prefs=SongLyrics.prefs(c).all
        val attachments=linkedMapOf<String,File>()
        val songs=JSONArray()
        val mixes=JSONArray()
        val marks=JSONArray()
        for (row in data.rows) {
            ensureActive()
            val t=row.track
            val personal=SongLyrics.personal(c,t)
            val offset=prefs[t.key] as? Int
            val instrumental=prefs["no-words:"+t.key] as? Boolean
            if (t.key !in linked && row.changed==0L && offset==null && instrumental==null && !personal.isFile)continue
            val j=JSONObject().put("id",digest(t.key)).put("record",signature(t))
                .put("local",local(t)!=null).put("like",t.key in data.likes)
            nas.token(t)?.let { j.put("nas",it) }
            if(offset!=null) j.put("offset",offset.coerceIn(-30000,30000))
            if(instrumental!=null) j.put("instrumental",instrumental)
            if(personal.isFile) {
                val checksum=sha(personal.limited(LyricTimeline.LIMIT))
                j.put("text",checksum)
                attachments["words/$checksum"]=personal
            }
            if (row.changed!=0L) {
                val fields=JSONObject()
                LabelField.entries.forEach { field->fields.put(field.name,t.field(field)) }
                j.put("fields",fields).put("locks",JSONArray(row.locked.map {it.name}))
                val art=t.pressing.art
                if (art.isNotBlank()) attachments["art/$art"]=ReleaseLookup.coverFile(c,art)
            }
            songs.put(j)
        }
        data.mixes.forEach { mixes.put(JSONObject().put("title",it.title).put("pin",it.pinned).put("items",ids(it.keys))) }
        data.marks.forEach { marks.put(JSONObject().put("id",digest(it.cover.key)).put("type",it.id.facet.name).put("pin",it.pinned)) }
        val index=JSONObject().put("version",1).put("salt",salt).put("songs",songs).put("mixes",mixes).put("marks",marks).toString().toByteArray()
        require(songs.length()<=QueueIds.LIMIT && index.size<=INDEX_MAX && marks.length()<=QueueIds.LIMIT*2)
        require(attachments.values.sumOf {it.length()}+index.size<=MAX)
        val pass=password.toCharArray()
        try {
            requireNotNull(c.contentResolver.openOutputStream(uri,"wt")).use {stream->
                ArchiveCipher.seal(stream,pass) { zip->
                    zip.putNextEntry(ZipEntry(INDEX));zip.write(index);zip.closeEntry()
                    attachments.forEach {(name,file)->
                        ensureActive()
                        val bytes=file.limited(if(name.startsWith("art/"))IMAGE_MAX else LyricTimeline.LIMIT)
                        require(sha(bytes)==name.substringAfter('/'))
                        zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry()
                    }
                }
            }
        }finally { pass.fill('\u0000') }
        songs.length()
    }

    private suspend fun <T> open(c:Context,uri:Uri,password:String,action:suspend (ZipFile,ByteArray)->T):T=withContext(Dispatchers.IO) {
        require(uri.scheme=="content" && password.length in 10..256 && Part.MUSIC.enabled(c))
        val tmp=File.createTempFile("records-",".tmp",c.cacheDir)
        val pass=password.toCharArray()
        try {
            requireNotNull(c.contentResolver.openInputStream(uri)).use {
                ArchiveCipher.open(it,tmp,pass,limit=MAX+24L*1024*1024)
            }
            ZipFile(tmp).use {zip->
                require(zip.size() in 1..(QueueIds.LIMIT*2+1))
                val names=mutableSetOf<String>()
                var size=0L
                for (entry in zip.entries()) {
                    val name=entry.name
                    require(names.add(name))
                    val max=when {
                        name==INDEX -> INDEX_MAX
                        name.startsWith("art/") && hash.matches(name.drop(4))->IMAGE_MAX
                        name.startsWith("words/") && hash.matches(name.drop(6))->LyricTimeline.LIMIT
                        else->error("不支持的备份内容")
                    }
                    require(entry.size in 1..max.toLong())
                    size+=entry.size
                    require(size<=MAX)
                }
                action(zip,zip.bytes(INDEX,INDEX_MAX))
            }
        } finally {tmp.delete();pass.fill('\u0000')}
    }
    suspend fun inspect(c:Context,uri:Uri,password:String)=open(c,uri,password) { zip,index->
        val root=JSONObject(index.decodeToString())
        require(root.getInt("version")==1)
        val profile=NasAccess.changes.value
        val nas=VaultNas.read(c,root.optString("salt").take(64))
        val catalog=ListeningLibrary.forVault(c)
        val reconnected=catalog.rows.mapNotNull {row->nas.token(row.track)?.let {it to row}}
            .groupBy({it.first},{it.second})
        val exact=catalog.rows.associateBy {digest(it.track.key)}
        val rescanned=catalog.rows.filter { local(it.track)!=null }.groupBy {signature(it.track)}
        val prefs=SongLyrics.prefs(c).all
        val edits=mutableListOf<LabelChange>()
        val likes=linkedSetOf<String>()
        val words=mutableListOf<VaultWords>()
        val matches=mutableMapOf<String,Track>()
        val rows=root.getJSONArray("songs").run {mapRows(QueueIds.LIMIT){getJSONObject(it)}}
        val targeted=rows.filter {it.has("nas")}.groupingBy {it.getString("nas")}.eachCount()
        val counts=rows.filter {it.getBoolean("local")}.groupingBy {it.getString("record")}.eachCount()
        val all=mutableSetOf<String>()
        val assigned=mutableSetOf<String>()
        var conflicts=0
        for (j in rows) {
            currentCoroutineContext().ensureActive()
            val id=j.getString("id")
            require(idPattern.matches(id) && all.add(id))
            val sig=j.getString("record")
            val lookup=j.optString("nas")
            val row=exact[id]?.takeIf {
                val t=it.track
                signature(t)==sig && (lookup.isEmpty() || nas.token(t)==lookup || PhoneAudio.offline(c,t).isFile)
            } ?: when {
                j.getBoolean("local") && counts[sig]==1 -> rescanned[sig]?.singleOrNull()
                lookup.isNotEmpty() && targeted[lookup]==1 -> reconnected[lookup]?.singleOrNull { signature(it.track)==sig }
                else -> null
            }
            if(row==null || !assigned.add(row.track.key))continue
            val t=row.track
            var next=t
            if(j.getBoolean("like") && t.key !in catalog.likes)likes+=t.key
            j.optJSONObject("fields")?.let {fields->
                val locks=j.getJSONArray("locks").run {mapRows(LabelField.entries.size){LabelField.valueOf(getString(it))}}.toSet()
                val values=LabelField.entries.associateWith {fields.getString(it.name)}
                if(row.changed!=0L) {
                    if (locks!=row.locked || values.any {t.field(it.key)!=it.value})conflicts++
                } else {
                    row.change(values,locks,origin="恢复音乐备份")?.let {change->
                        val art=change.after.pressing.art
                        if(art.isNotBlank())require(zip.getEntry("art/$art")!=null)
                        edits+=change
                        next=change.after
                    }
                }
            }
            matches[id]=next
            val offset=if(j.has("offset") && t.key !in prefs)j.getInt("offset").also {require(it in -30000..30000)} else null
            val noWords=if(j.has("instrumental") && "no-words:"+t.key !in prefs && !SongLyrics.personal(c,t).exists())
                j.getBoolean("instrumental") else null
            val custom=j.optString("text").takeIf { !SongLyrics.personal(c,t).exists() && prefs["no-words:"+t.key]!=true }.orEmpty()
            if(custom.isNotEmpty())require(hash.matches(custom) && zip.getEntry("words/$custom")!=null)
            if(offset!=null || noWords!=null || custom.isNotEmpty())words+=VaultWords(t,offset,noWords,custom)
        }
        val marked=catalog.marks.mapTo(mutableSetOf()) {it.id}
        val marks=mutableListOf<MusicBookmark>()
        root.getJSONArray("marks").apply {
            mapRows(QueueIds.LIMIT*2) {i->
                val j=getJSONObject(i)
                require(j.getString("id") in all)
                matches[j.getString("id")]?.let {t->
                    val key=t.collectionKey(LibraryFacet.valueOf(j.getString("type")))
                    if(key!=null && marked.add(key))marks+=MusicBookmark(key,t,j.getBoolean("pin"))
                }
            }
        }
        var missing=0
        var entries=0
        val added=mutableListOf<VaultMix>()
        val existing=catalog.mixes.groupingBy { it.title to it.keys }.eachCount().toMutableMap()
        val titles=catalog.mixes.mapTo(mutableSetOf()){it.title}
        root.getJSONArray("mixes").apply {
            mapRows(4000) {i->
                val j=getJSONObject(i)
                val title=j.getString("title").trim()
                require(title.length in 1..80)
                val refs=j.getJSONArray("items").run {mapRows(QueueIds.LIMIT){getString(it).also {ref->require(ref in all)}}}
                entries+=refs.size
                require(entries<=200000)
                // If a version is absent, keep the whole list pending, never silently shorten it.
                val keys=refs.mapNotNull {matches[it]?.key}
                if(keys.size!=refs.size)missing++
                else {
                    var suffix=0
                    var name=title
                    while(name in titles && existing.getOrDefault(name to keys,0)==0) {
                        val tail=if(++suffix==1)"（恢复）" else "（恢复 $suffix）"
                        name=title.take(80-tail.length)+tail
                    }
                    if(titles.add(name))added+=VaultMix(name,j.getBoolean("pin"),keys)
                    else existing[name to keys]=existing.getValue(name to keys)-1
                }
            }
        }
        if(profile!=NasAccess.changes.value)throw LabelConflict()
        VaultPlan(sha(index),catalog.stamp,profile,rows.size,matches.size,missing,conflicts,edits,likes,marks,added,words)
    }

    /** Re-authenticate the selected file after the preview. Art is content-addressed. Lyrics
     * and offsets may only fill gaps. Roll back new files and keys if the DB write fails. */
    suspend fun restore(c:Context,uri:Uri,password:String,plan:VaultPlan)=open(c,uri,password) {zip,index->
        require(plan.count>0 && sha(index)==plan.checksum)
        if (ListeningLibrary.catalogRevision.value!=plan.stamp || NasAccess.changes.value!=plan.profile)throw LabelConflict()
        val prefs=SongLyrics.prefs(c)
        val newFiles=mutableListOf<File>()
        val newKeys=mutableListOf<String>()
        val editor=prefs.edit()
        val addedArt=plan.edits.map {it.after.pressing.art}.filter(String::isNotEmpty).distinct()
        for (id in addedArt) {
            currentCoroutineContext().ensureActive()
            val bytes=zip.bytes("art/$id",IMAGE_MAX)
            require(sha(bytes)==id && ReleaseLookup.store(c,bytes)==id)
        }
        SongLyrics.writing {
            var done=false
            try {
                var bytesWritten=0L
                for(choice in plan.words) {
                    currentCoroutineContext().ensureActive()
                    val t=choice.track
                    val key=t.key
                    choice.offset?.let { newKeys+=key;editor.putInt(key,it) }
                    choice.instrumental?.let {newKeys+="no-words:"+key;editor.putBoolean("no-words:"+key,it)}
                    if (choice.custom.isNotBlank()) {
                        val target=SongLyrics.personal(c,t)
                        if(target.exists() || prefs.getBoolean("no-words:"+key,false))throw LabelConflict()
                        val bytes=zip.bytes("words/"+choice.custom,LyricTimeline.LIMIT)
                        bytesWritten+=bytes.size
                        require(bytesWritten<=MAX && sha(bytes)==choice.custom)
                        SongLyrics.validate(bytes.decodeToString(throwOnInvalidSequence=true))
                        target.parentFile?.mkdirs()
                        BookFiles.atomic(target,bytes)
                        newFiles+=target
                    }
                }
                currentCoroutineContext().ensureActive()
                if(newKeys.any(prefs::contains))throw LabelConflict()
                withContext(NonCancellable) {
                    var attempted=false
                    try {
                        ListeningLibrary.recover(c,plan) {
                            if(!Part.MUSIC.enabled(c) || NasAccess.changes.value!=plan.profile || newKeys.any(prefs::contains))throw LabelConflict()
                            if(newKeys.isNotEmpty()) {
                                attempted=true
                                check(editor.commit())
                            }
                        }
                        done=true
                        SongLyrics.invalidate()
                    } finally {
                        if(!done && attempted) {
                            val remove=prefs.edit()
                            newKeys.forEach {remove.remove(it)}
                            remove.commit()
                        }
                    }
                }
            } finally { if(!done)newFiles.forEach {it.delete()} }
        }
    }
}
