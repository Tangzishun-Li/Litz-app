package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.reader.digest

internal data class IndexChoices(val related:List<Track>,val match:Track?,val more:Boolean)

/** No inferred filesystem paths. A match is scoped to a server
 * and a particular NAS login. Re-pairing cannot silently reuse these pointers. */
internal object DownloadReview {
    val revision=MutableStateFlow(0L)
    private val gate=Mutex()
    private fun store(c:Context)=c.getSharedPreferences("verified-receipts",0)
    private fun prefix(profile:NasProfile)=digest(PhoneIdentity.EDGE+"|"+profile.identity)+"-"
    fun candidates(t:Track,page:NasPage):IndexChoices {
        val related=page.tracks.filter {it.onNas}.distinctBy {it.document}
        val exact=related.filter {s->
            t.sameRecording(s) && (t.album.isBlank() || s.album.isBlank() || t.album.musicKey()==s.album.musicKey()) &&
                (t.bytes<=0 || s.bytes<=0 || t.bytes==s.bytes)
        }
        return IndexChoices(musicVersionOrder(t,related),if(page.more)null else exact.singleOrNull(),page.more)
    }
    suspend fun indexed(c:Context,songs:List<Track>):Map<String,Track> = withContext(Dispatchers.IO) {
        val profile=NasAccess.read(c)?:return@withContext emptyMap()
        val prefix=prefix(profile)
        val prefs=store(c)
        buildMap {
            for(song in songs.filter {it.state=="done"}) {
                val value=prefs.getString(prefix+song.key,null)?:continue
                val ref=ListeningLibrary.lookup(c,value)?.track?:continue
                if(ref.document.startsWith("litz-nas:"+profile.identity+":"))put(song.key,ref)
            }
        }
    }
    suspend fun verify(c:Context,api:NasMusic,song:Track,value:Track) = gate.withLock {
        confirm(c,api,song,value,false)
    }

    private suspend fun confirm(c:Context,api:NasMusic,song:Track,value:Track,auto:Boolean) = withContext(Dispatchers.IO) {
        require(Part.MUSIC.enabled(c) && song.state=="done" && value.onNas)
        MusicRoutes.ensureNetwork(c)
        val binding=prefix(api.profile)
        if(auto) check(InboxMonitor.enabled(c))
        api.confirmAudio(value)
        ensureActive()
        check(NasAccess.read(c)?.identity==api.profile.identity && Part.MUSIC.enabled(c) &&
            prefix(api.profile)==binding && (!auto || InboxMonitor.enabled(c)))
        ListeningLibrary.register(c,listOf(value))
        check(NasAccess.read(c)?.identity==api.profile.identity && prefix(api.profile)==binding &&
            Part.MUSIC.enabled(c) && (!auto || InboxMonitor.enabled(c)))
        store(c).edit().putString(binding+song.key,value.key).remove("skip:"+binding+song.key).apply()
        revision.update {it+1}
    }

    /** Stop when there is any ambiguity, including an incomplete search page. */
    suspend fun automatic(c:Context,api:NasMusic,song:Track):ReceiptState=withContext(Dispatchers.IO) {
        gate.withLock {
            require(song.state=="done" && song.song)
            val profile=api.profile
            val binding=prefix(profile)
            val id=binding+song.key
            if(!InboxMonitor.enabled(c) || NasAccess.read(c)?.identity!=profile.identity) return@withLock ReceiptState.PAUSED
            if(store(c).getBoolean("skip:"+id,false))return@withLock ReceiptState.DETACHED
            if(indexed(c,listOf(song)).isNotEmpty())return@withLock ReceiptState.READY
            if(song.name.isBlank() || song.artist.isBlank() || song.duration<=0)return@withLock ReceiptState.CHOOSE
            try {
                MusicRoutes.ensureNetwork(c)
                val choices=candidates(song,api.browse(NasList.SEARCH,0,song.name.take(100)))
                ensureActive()
                if (choices.match==null) return@withLock if(choices.related.isEmpty())ReceiptState.INDEX else ReceiptState.CHOOSE
                if(binding!=prefix(profile))return@withLock ReceiptState.PAUSED
                confirm(c,api,song,choices.match,true)
                ReceiptState.READY
            } catch(e:CancellationException){throw e}
              catch(_:StreamRestricted){ReceiptState.WIFI}
              catch(e:NasError){if(e.code==401 || e.code==403 || e.hint.contains("权限") || e.hint.contains("账号"))
                  ReceiptState.AUTH else ReceiptState.UNREACHABLE}
              catch(_:Exception){ReceiptState.UNREACHABLE}
        }
    }
    suspend fun detach(c:Context,song:Track)=withContext(Dispatchers.IO) {
        gate.withLock {
            val profile=NasAccess.read(c)?:return@withLock
            val key=prefix(profile)+song.key
            store(c).edit().remove(key).putBoolean("skip:"+key,true).apply()
            revision.update {it+1}
        }
    }
}
