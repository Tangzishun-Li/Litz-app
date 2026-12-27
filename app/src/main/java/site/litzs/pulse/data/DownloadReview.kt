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
    internal fun linked(c: Context, profiles: List<NasProfile>, key: String, nas: Track): Boolean {
        val owner = profiles.singleOrNull { nas.document.startsWith("litz-nas:" + it.identity + ":") }
            ?: return false
        val prefs = store(c)
        return profiles.none { prefs.getBoolean("skip:" + prefix(it) + key, false) } &&
            prefs.getString(prefix(owner) + key, null) == nas.key
    }
    // A manually detached receipt is a negative choice, even if a local title matches.
    internal fun cloudPointers(c: Context, profiles: List<NasProfile>): Map<String, String> {
        if (profiles.isEmpty()) return emptyMap()
        val saved = store(c).all
        return buildMap {
            for (profile in profiles) {
                val key = prefix(profile)
                for ((name, value) in saved) when {
                    name.startsWith("skip:" + key) && value == true -> put(name.removePrefix("skip:" + key), "")
                    name.startsWith(key) && value is String -> {
                        val song = name.removePrefix(key)
                        if (song !in this) put(song, value)
                    }
                }
            }
        }
    }
    fun candidates(t:Track,page:NasPage):IndexChoices {
        val related=page.tracks.filter {it.onNas}.distinctBy {it.document}
        val exact=related.filter {s->
            t.sameRecording(s) && (t.album.isBlank() || s.album.isBlank() || t.album.musicKey()==s.album.musicKey()) &&
                (t.bytes<=0 || s.bytes<=0 || t.bytes==s.bytes)
        }
        return IndexChoices(musicVersionOrder(t,related),if(page.more)null else exact.singleOrNull(),page.more)
    }
    suspend fun indexed(c:Context,songs:List<Track>):Map<String,Track> = withContext(Dispatchers.IO) {
        val profiles=NasAccess.library(c)
        val prefs=store(c)
        val prefixes=profiles.map {prefix(it) to "litz-nas:"+it.identity+":"}
        buildMap {
            for(song in songs.filter {it.state=="done"}) {
                for ((key,owner) in prefixes) {
                    val value=prefs.getString(key+song.key,null)?:continue
                    val ref=ListeningLibrary.lookup(c,value)?.track?:continue
                    if(ref.document.startsWith(owner)){put(song.key,ref);break}
                }
            }
        }
    }
    suspend fun verify(c:Context,api:NasMusic,song:Track,value:Track) = gate.withLock {
        require(song.state == "done")
        confirm(c,api,song,value,false)
    }

    /** Explicitly link an existing recording without creating a receipt or an import job. */
    suspend fun linkExisting(c: Context, api: NasMusic, song: Track, value: Track) = gate.withLock {
        require(song.song && song.source == "netease" && song.document.isEmpty() &&
            song.key.matches(Regex("[0-9a-f]{24}")))
        confirm(c, api, song, value, false)
    }

    private suspend fun confirm(c:Context,api:NasMusic,song:Track,value:Track,auto:Boolean) = withContext(Dispatchers.IO) {
        require(Part.MUSIC.enabled(c) && value.onNas && value.song)
        if (auto) require(song.state == "done")
        MusicRoutes.ensureNetwork(c)
        val binding=prefix(api.profile)
        if(auto) check(InboxMonitor.enabled(c))
        api.confirmAudio(value)
        ensureActive()
        check(NasAccess.accepts(c,api.profile) && Part.MUSIC.enabled(c) &&
            prefix(api.profile)==binding && (!auto || InboxMonitor.enabled(c)))
        ListeningLibrary.register(c,listOf(value))
        check(NasAccess.accepts(c,api.profile) && prefix(api.profile)==binding &&
            Part.MUSIC.enabled(c) && (!auto || InboxMonitor.enabled(c)))
        val edit=store(c).edit()
        NasAccess.library(c).forEach {
            val key=prefix(it)+song.key
            edit.remove(key).remove("skip:"+key)
        }
        edit.putString(binding+song.key,value.key).apply()
        revision.update {it+1}
    }

    /** Stop when there is any ambiguity, including an incomplete search page. */
    suspend fun automatic(c:Context,api:NasMusic,song:Track):ReceiptState=withContext(Dispatchers.IO) {
        gate.withLock {
            require(song.state=="done" && song.song)
            val profile=api.profile
            val binding=prefix(profile)
            if(!InboxMonitor.enabled(c))return@withLock ReceiptState.PAUSED
            if(NasAccess.browse(c)?.identity!=profile.identity)return@withLock ReceiptState.UNREACHABLE
            if(NasAccess.library(c).any {store(c).getBoolean("skip:"+prefix(it)+song.key,false)})return@withLock ReceiptState.DETACHED
            if(indexed(c,listOf(song)).isNotEmpty())return@withLock ReceiptState.READY
            if(song.name.isBlank() || song.artist.isBlank() || song.duration<=0)return@withLock ReceiptState.CHOOSE
            try {
                MusicRoutes.ensureNetwork(c)
                val (served,page)=NasAccess.page(c,api,NasList.SEARCH,0,song.name.take(100))
                val choices=candidates(song,page)
                ensureActive()
                if (choices.match==null) return@withLock if(choices.related.isEmpty())ReceiptState.INDEX else ReceiptState.CHOOSE
                if(binding!=prefix(profile))return@withLock ReceiptState.PAUSED
                confirm(c,served,song,choices.match,true)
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
            val edit=store(c).edit()
            NasAccess.library(c).forEach {profile->
                val key=prefix(profile)+song.key
                edit.remove(key).putBoolean("skip:"+key,true)
            }
            edit.apply()
            revision.update {it+1}
        }
    }
}
