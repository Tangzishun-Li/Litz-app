package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.*
import site.litzs.pulse.reader.digest

internal data class IndexChoices(val related:List<Track>,val match:Track?,val more:Boolean)

/** No polling and no inferred filesystem path. A match is scoped to a server
 * and a particular NAS login. Re-pairing cannot silently reuse these pointers. */
internal object DownloadReview {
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
    suspend fun verify(c:Context,api:NasMusic,song:Track,value:Track)=withContext(Dispatchers.IO) {
        require(Part.MUSIC.enabled(c) && song.state=="done" && value.onNas)
        MusicRoutes.ensureNetwork(c)
        api.confirmAudio(value)
        ensureActive()
        check(NasAccess.read(c)?.identity==api.profile.identity && Part.MUSIC.enabled(c))
        ListeningLibrary.register(c,listOf(value))
        store(c).edit().putString(prefix(api.profile)+song.key,value.key).apply()
    }
    suspend fun detach(c:Context,song:Track)=withContext(Dispatchers.IO) {
        val profile=NasAccess.read(c)?:return@withContext
        store(c).edit().remove(prefix(profile)+song.key).apply()
    }
}
