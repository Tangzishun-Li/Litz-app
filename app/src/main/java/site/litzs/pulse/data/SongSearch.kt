package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.*
import java.util.Locale

internal enum class MusicScope(val label:String) { PHONE("手机"), NAS("飞牛"), ONLINE("在线") }
internal enum class SongKind(val label:String,val api:String) {
    TRACK("歌曲","song"), ARTIST("歌手","song"), ALBUM("专辑","album"), MIX("歌单","playlist")
}

internal data class SongQuery(val term:String,val scope:MusicScope=MusicScope.PHONE,
    val kind:SongKind=SongKind.TRACK,val provider:String="mix")

internal class MusicGroup(val kind:SongKind,val title:String,val by:String,val count:Int,
    val open:suspend ()->MusicPage)
internal class MusicPage(val heading:String,val songs:List<Track>,val groups:List<MusicGroup> = emptyList(),
    val more:(suspend ()->MusicPage)?=null) {
    val size get()=songs.size+groups.size
    fun append(next:MusicPage)=MusicPage(heading,songs+next.songs,groups,next.more)
}

private val codecSuffixes = mapOf(
    "mp3" to "MP3", "flac" to "FLAC", "wav" to "WAV", "wave" to "WAV", "m4a" to "M4A", "aac" to "AAC",
    "ogg" to "Ogg", "oga" to "Ogg", "opus" to "Opus", "alac" to "ALAC", "aiff" to "AIFF", "aif" to "AIFF",
    "ape" to "APE", "wma" to "WMA", "dsf" to "DSF", "dff" to "DFF",
)

internal fun Track.declaredCodec(): String? {
    pressing.sourceCodec.trim().takeIf { it.isNotEmpty() }?.let { return it }
    if (!document.startsWith("content://") && !document.startsWith("file:")) return null
    val path = document.substringBefore('?').substringBefore('#')
    val suffix = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
    return codecSuffixes[suffix]
}

internal fun Track.soundInfo():String {
    val rate=if(bytes>0 && duration>0)(bytes.toDouble()*8/1000/duration).toInt() else 0
    val codec=declaredCodec()
    val kbps=rate.takeIf { it in 8..32000 }
    val quality=if(codec!=null || kbps!=null)audioQualityLabel(codec,bitrateKbps=kbps) else null
    return listOfNotNull(
        length.takeIf {it.isNotEmpty()},
        if(codec!=null || quality!=null)listOfNotNull(codec,quality).joinToString(" · ") else null,
        kbps?.let {"约 $it kbps"},
        if(bytes>0)String.format(Locale.ROOT,"%.1f MB",bytes/1048576.0) else null,
    ).joinToString(" · ")
}

internal fun musicVersionOrder(t:Track,songs:List<Track>):List<Track> {
    val artist=t.artist.musicKey()
    val name=t.name.musicKey()
    return songs.filter {it.song}.sortedBy {
        when {
            it.key==t.key -> 5
            it.sameRecording(t) && it.phoneAudio -> 0
            it.sameRecording(t) && it.onNas -> 1
            it.sameRecording(t) -> 2
            it.name.musicKey()==name && it.artist.musicKey()==artist -> 3
            else -> 4
        }
    }
}

/** Selecting a tab does no I/O. Only the explicitly submitted domain is queried.
 * Results retain their provider, including artists with the same display name. */
internal class SongSearch(private val c:Context,
    private val nas:()->NasMusic?={ NasAccess.browse(c)?.let { NasMusic(it) } },
    private val online:suspend (SongQuery,String?)->List<Track>) {
    suspend fun submit(q:SongQuery):MusicPage=withContext(Dispatchers.IO) {
        require(q.term.length<=72)
        when(q.scope) {
            MusicScope.PHONE -> phone(q)
            MusicScope.NAS -> {
                require(q.term.isNotBlank())
                val client=nas()?:throw NasError("请先在音乐设置中连接飞牛")
                searchNas(client,q.term,0)
            }
            MusicScope.ONLINE -> {
                require(q.term.isNotBlank() && q.provider in Track.origins)
                val items=online(q,null)
                val groups=items.filterNot {it.song}.map {v->
                    MusicGroup(if(v.kind=="album")SongKind.ALBUM else SongKind.MIX,v.name,v.subtitle,v.duration) {
                        MusicPage(v.name,online(q,v.key).filter {it.song})
                    }
                }
                val songs=items.filter {it.song}
                val artists=songs.filter {it.artist.isNotBlank()}.groupBy {it.source to it.artist.musicKey()}.values.map {batch->
                    val sample=batch.first()
                    MusicGroup(SongKind.ARTIST,sample.artist,sample.provider,batch.size) {artist(sample.artist,batch)}
                }
                MusicPage(q.term,songs,artists+groups)
            }
        }
    }
    private fun albums(songs:List<Track>):List<MusicGroup> = songs.filter { it.album.isNotBlank() }
        .groupBy {Triple(it.source,it.album.musicKey(),it.artist.musicKey())}.values.map {batch->
            val sample=batch.first()
            MusicGroup(SongKind.ALBUM,sample.album,sample.artist,batch.size) {MusicPage(sample.album,batch)}
        }
    private fun artist(name:String,songs:List<Track>)=MusicPage(name,songs,albums(songs))
    private suspend fun phone(q:SongQuery):MusicPage {
        val term=q.term.musicKey()
        val songs=ListeningLibrary.entries(c,MusicView.ALL,q.term).filter {it.track.phoneAudio || it.offline}.map {it.track}
        val artists=songs.filter {it.artist.isNotBlank() && it.artist.musicKey().contains(term)}
            .groupBy {it.artist.musicKey()}.values.map {batch->
                val name=batch.first().artist
                MusicGroup(SongKind.ARTIST,name,"手机",batch.size){artist(name,batch)}
            }
        val albums=albums(songs).filter { it.title.musicKey().contains(term) || it.by.musicKey().contains(term) }
        val lists=ListeningLibrary.mixes(c).filter {it.title.musicKey().contains(term)}.map {m->
            MusicGroup(SongKind.MIX,m.title,"手机歌单",m.size){MusicPage(m.title,ListeningLibrary.tracks(c,m))}
        }
        return MusicPage(q.term,songs,artists+albums+lists)
    }
    private fun group(client:NasMusic,g:NasGroup):MusicGroup {
        val kind=when {g.performer->SongKind.ARTIST;g.album->SongKind.ALBUM;else->SongKind.MIX}
        return MusicGroup(kind,g.title,g.by,g.count) {
            val (served,page)=NasAccess.page(c,client,NasList.SEARCH,0,group=g)
            MusicPage(g.title,page.tracks,page.groups.map {group(served,it)})
        }
    }
    private suspend fun searchNas(client:NasMusic,term:String,page:Int):MusicPage {
        val (served,results)=NasAccess.page(c,client,NasList.SEARCH,page,term)
        val lists=if(page==0)try {
            served.browse(NasList.PLAYLISTS,0).groups.filter {it.title.musicKey().contains(term.musicKey())}
        }catch(e:CancellationException){throw e}catch(_:Exception){emptyList()} else emptyList()
        val next:(suspend ()->MusicPage)?=if(results.more && page<999) {
            {searchNas(served,term,page+1)}
        } else null
        return MusicPage(term,results.tracks,(results.groups+lists).map {group(served,it)},next)
    }

    /** Artist tracks reuse the same phone, NAS and online domains as search. */
    suspend fun artist(target: MusicTarget, artist: String, stableId: String? = null): ArtistTracksPage =
        withContext(Dispatchers.IO) {
            val name = artist.trim()
            require(name.isNotEmpty() && name.length <= 200)
            when (target.scope) {
                MusicScope.PHONE -> phoneArtist(name)
                MusicScope.NAS -> {
                    val client = nas() ?: throw NasError("请先在音乐设置中连接飞牛")
                    nasArtist(client, name, stableId)
                }
                MusicScope.ONLINE -> {
                    require(target.provider in Track.origins)
                    onlineArtist(target.provider, name)
                }
            }
        }

    private suspend fun phoneArtist(name: String): ArtistTracksPage {
        val tracks = ListeningLibrary.entries(c, MusicView.ALL, name).asSequence()
            .filter { it.track.phoneAudio || it.offline }
            .map { it.track }
            .filter { it.song }
            .toList()
        return splitArtist(name, tracks)
    }

    private fun splitArtist(name: String, tracks: List<Track>, stableId: String? = null): ArtistTracksPage {
        val exact = mutableListOf<Track>()
        val possible = mutableListOf<Track>()
        for (track in tracks) {
            if (track.artistExactCredit(name)) exact.add(track)
            else if (track.artistPossibleCredit(name)) possible.add(track)
        }
        return ArtistTracksPage(
            name,
            exact.distinctBy { it.source to it.key },
            possible.distinctBy { it.source to it.key },
            stableId,
        )
    }

    private suspend fun onlineArtist(provider: String, name: String): ArtistTracksPage {
        val tracks = online(SongQuery(name.take(72), MusicScope.ONLINE, SongKind.TRACK, provider), null)
            .filter { it.song }
        return splitArtist(name, tracks)
    }

    private suspend fun nasArtist(client: NasMusic, name: String, stableId: String?): ArtistTracksPage {
        val query = name.take(72)
        val (served, first) = NasAccess.page(c, client, NasList.SEARCH, 0, query)
        val exactGroups = first.groups.filter { it.performer && it.title.musicKey() == name.musicKey() }
        val chosen = stableId?.trim()?.takeIf { it.isNotEmpty() } ?: exactGroups.singleOrNull()?.id
        if (chosen != null) {
            val artistGroup = exactGroups.firstOrNull { it.id == chosen }
                ?: NasGroup(chosen, name, "歌手", 0, false, true)
            val albums = try {
                NasAccess.page(c, served, NasList.SEARCH, 0, group = artistGroup).second.groups.filter { it.album }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (albums.isNotEmpty()) {
                val initial = splitArtist(name, first.tracks, chosen)
                val stable = try {
                    nasStableBatch(served, name, albums, 0, chosen, initial.possible)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (stable != null && (stable.exact.isNotEmpty() || stable.more != null ||
                        (stable.possible.isNotEmpty() && initial.exact.isEmpty()))) return stable
            }
        }
        return nasStringPage(
            served, name, query, first, 0,
            chosen?.takeIf { exactGroups.singleOrNull()?.id == it },
        )
    }

    private suspend fun nasStableBatch(
        client: NasMusic, name: String, albums: List<NasGroup>, start: Int,
        stableId: String, possible: List<Track>,
    ): ArtistTracksPage {
        var index = start
        val exact = mutableListOf<Track>()
        val near = possible.toMutableList()
        var lastError: Exception? = null
        while (index < albums.size && exact.isEmpty()) {
            val album = albums[index++]
            try {
                val result = NasAccess.page(c, client, NasList.SEARCH, 0, group = album).second
                val split = splitArtist(name, result.tracks.filter { it.song }, stableId)
                exact += split.exact
                near += split.possible
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (exact.isEmpty() && lastError != null && index >= albums.size) throw lastError!!
        val next = index
        val more: (suspend () -> ArtistTracksPage)? = if (next < albums.size) {
            { nasStableBatch(client, name, albums, next, stableId, emptyList()) }
        } else null
        return ArtistTracksPage(
            name,
            exact.distinctBy { it.source to it.key },
            near.distinctBy { it.source to it.key },
            stableId,
            more,
        )
    }

    private suspend fun nasStringPage(
        client: NasMusic, name: String, query: String, result: NasPage, page: Int, stableId: String?,
    ): ArtistTracksPage {
        val split = splitArtist(name, result.tracks.filter { it.song }, stableId)
        val more: (suspend () -> ArtistTracksPage)? = if (result.more && page < 999) {
            {
                val (served, next) = NasAccess.page(c, client, NasList.SEARCH, page + 1, query)
                nasStringPage(served, name, query, next, page + 1, null)
            }
        } else null
        return split.copy(more = more)
    }
}
