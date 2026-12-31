package site.litzs.pulse.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.R
import site.litzs.pulse.MainActivity

/** Keep the unsigned IDs and labels only. Every open and every range seek gets
 * a fresh short-lived proof on the media loader thread, never in a playlist URI. */
internal object LitzPlayer {
    private val updates = MutableStateFlow(Deck())
    internal val route = MutableStateFlow<NasRoute?>(null)
    internal val format = MutableStateFlow<PlayingFormat?>(null)
    val state = updates.asStateFlow()
    @Volatile internal var service: LitzPlaybackService? = null
    internal var pending: Deck? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = kotlinx.coroutines.channels.Channel<Pair<Context, Deck>>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private fun refreshWidget(c:Context) {
        val app=c.applicationContext
        scope.launch {
            site.litzs.pulse.widget.PlaybackCard.redraw(app,includeRecordCards=false)
            site.litzs.pulse.widget.RecordCards.ensure(app)
        }
    }
    private var loaded = false
    internal fun hasQueue(c: Context): Boolean =
        updates.value.track != null || (!loaded && queue(c).baseFile.isFile)
    private var prior:Deck?=null
    private val reversible=MutableStateFlow(false)
    val canUndo=reversible.asStateFlow()
    private fun undoPoint(d:Deck?) {prior=d;reversible.value=d!=null}
    private var lastSave = 0L

    init {
        scope.launch {
            for ((c,deck) in writes) runCatching { save(c,deck) }
        }
    }

    private fun queue(c:Context)=AtomicFile(File(c.filesDir,"last_music_queue.json"))

    internal fun savedQueue(deck: Deck): JSONObject {
        requireNotNull(deck.track)
        val tracks=JSONArray()
        deck.songs.forEachIndexed {i,t->
            tracks.put(JSONObject().put("occurrence",deck.ids[i]).put("key",t.key).put("name",t.name.take(240))
                .put("artist",t.artist.take(200)).put("album",t.album.take(160))
                .put("source",t.source.take(50)).put("duration",t.duration)
                .put("kind","song").put("cover",t.cover.take(800)).put("document",t.document)
                .put("nasCover",t.nasCover).put("size",t.bytes)
                .also { if(t.pressing!=Pressing.Empty)it.put("pressing",t.pressing.json()) })
        }
        return JSONObject().put("items",tracks).put("mode",deck.mode.name)
            .put("index",deck.index).put("position",if (deck.ended) 0L else deck.position)
            .put("durationMs", deck.duration)
            .also { if (deck.dismissed) it.put("playerClosed", true) }
            .also { if(deck.shuffled.isNotEmpty()) it.put("shuffleIds",JSONArray(deck.shuffled)) }
            .also { obj->deck.bookMix?.let {obj.put("spokenId",it.id).put("spokenVersion",it.version)} }
    }

    internal fun readQueue(j: JSONObject): Deck {
        val items = j.getJSONArray("items")
        require(items.length() in 1..QueueIds.LIMIT)
        val songs = Track.parse(j).mapIndexed { i,t ->
            t.copy(document = items.getJSONObject(i).optString("document"),
                nasCover = items.getJSONObject(i).optString("nasCover"),
                pressing=Pressing.read(items.getJSONObject(i).optJSONObject("pressing")))
        }
        val selected = j.getInt("index").coerceIn(songs.indices)
        val duration = j.optLong("durationMs").takeIf { it > 0 }
            ?: songs[selected].duration.coerceAtLeast(0) * 1000L
        val position = j.optLong("position").coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val ids=QueueIds.restore(songs.indices.map {items.getJSONObject(it).optLong("occurrence")})
        val version=j.optLong("spokenVersion",0L)
        val book=j.optString("spokenId").takeIf {version>0L && runCatching {
            java.util.UUID.fromString(it).toString()==it
        }.getOrDefault(false)}?.let { BookMix(it,version) }
        return Deck(songs,selected,position,duration,mode=QueueMode.valueOf(j.getString("mode")))
            .copy(ids=ids,bookMix=book,dismissed=j.optBoolean("playerClosed", false),shuffled=j.optJSONArray("shuffleIds")
                ?.takeIf {it.length()==ids.size}?.let {array->ids.indices.map {array.optLong(it)}}.orEmpty())
            .prepared()
    }

    private fun save(c:Context,deck:Deck) {
        if (deck.track==null) { queue(c).delete(); return }
        val data = savedQueue(deck)
        val file=queue(c)
        val stream=file.startWrite()
        try {
            stream.write(data.toString().toByteArray())
            file.finishWrite(stream)
        } catch(e:Exception) { file.failWrite(stream); throw e }
    }

    suspend fun restore(c:Context) {
        if (loaded || !Part.MUSIC.enabled(c)) return
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                val snapshot = JSONObject(queue(c).readFully().toString(Charsets.UTF_8))
                val deck = readQueue(snapshot)
                // A 5.2 snapshot lacks the upcoming shuffle. Commit it once, even when the
                // user only opens the queue. Never rewrite an invalid or unfamiliar order.
                val legacy = deck.mode == QueueMode.RANDOM && !snapshot.has("shuffleIds") &&
                    snapshot.getInt("index") == deck.index &&
                    deck.ids.indices.all { i ->
                        snapshot.getJSONArray("items").getJSONObject(i).optLong("occurrence") == deck.ids[i]
                    }
                deck to legacy
            }.getOrNull()
        }
        if (loaded || !Part.MUSIC.enabled(c)) return
        loaded = true
        if (saved != null) {
            val (deck, legacy) = saved
            updates.value = deck
            if (legacy) writes.trySend(c.applicationContext to deck)
            refreshWidget(c)
        }
    }

    internal fun publish(c:Context,deck:Deck,force:Boolean=false) {
        val old=updates.value
        if(old.bookMix!=null && (old.bookMix!=deck.bookMix || old.currentId!=deck.currentId))
            AudioBooks.capture(c,old)
        updates.value=deck
        if(old.currentId!=deck.currentId || old.playing!=deck.playing || old.loading!=deck.loading ||
            old.index!=deck.index || old.ids!==deck.ids || old.songs!==deck.songs || old.error!=deck.error)refreshWidget(c)
        loaded=true
        val time=SystemClock.elapsedRealtime()
        if(force || old.ended!=deck.ended || old.loading!=deck.loading && deck.bookMix!=null ||
            old.index!=deck.index || old.songs!==deck.songs || old.shuffled != deck.shuffled ||
            old.playing!=deck.playing || old.mode!=deck.mode || time-lastSave>=15_000) {
            lastSave=time
            if(deck.bookMix!=null)AudioBooks.capture(c,deck)
            writes.trySend(c.applicationContext to deck)
        }
    }

    fun listen(c:Context,mix:Mix,episodes:List<Track>,episode:Int,ms:Long):QueueChange {
        if(!AudioBooks.enabled(c) || mix.id !in AudioBooks.ids(c))return QueueChange.DISABLED
        if(episodes.size>QueueIds.LIMIT)return QueueChange.FULL
        if(episode !in episodes.indices || episodes.size!=mix.size || episodes.any {!it.song})
            return QueueChange.INVALID
        val handoff=Deck(episodes,mode=QueueMode.ORDERED,stopAt=state.value.stopAt)
            .at(episode,ms.coerceAtLeast(0)).copy(bookMix=BookMix(mix.id,mix.version),loading=true)
        undoPoint(state.value.takeIf {it.track!=null})
        return activate(c,handoff)
    }
    fun play(c:Context,choices:List<Track>,start:Track?=null,offset:Long=0):QueueChange {
        if(!Part.MUSIC.enabled(c))return QueueChange.DISABLED
        val items=choices.filter {it.song}
        if(items.isEmpty())return QueueChange.EMPTY
        if(items.size>QueueIds.LIMIT)return QueueChange.FULL
        val i=items.indexOfFirst { it===start }.takeIf {it>=0}
            ?:items.indexOfFirst {it.key==start?.key}.coerceAtLeast(0)
        val duration=state.value.takeIf {it.track?.key==items[i].key && it.duration>0}?.duration
            ?:items[i].duration.coerceAtLeast(0)*1000L
        val deck=Deck(items,i,offset.coerceAtLeast(0),duration=duration,mode=state.value.mode,
            stopAt=state.value.stopAt,loading=true)
        undoPoint(state.value.takeIf {it.track!=null})
        return activate(c,deck)
    }
    private fun activate(c:Context,d:Deck):QueueChange {
        if(!Part.MUSIC.enabled(c))return QueueChange.DISABLED
        if(d.track==null)return QueueChange.EMPTY
        val deck=d.prepared().copy(error="",failure=PlaybackIssue.NONE,loading=true,playing=false,ended=false,dismissed=false)
        val active=service
        if(active!=null) {active.load(deck);return QueueChange.PLAY}
        pending=deck
        publish(c,deck)
        return try {
            c.startService(Intent(c,LitzPlaybackService::class.java).setAction("site.litzs.pulse.PLAY"))
            QueueChange.PLAY
        } catch (_:Exception) {
            pending=null
            publish(c,deck.copy(loading=false,error=QueueChange.FAILED.hint))
            QueueChange.FAILED
        }
    }
    fun toggle(c:Context) {
        val d=updates.value
        if(service==null) activate(c,d.copy(position=if(d.ended)0L else d.position))
        else service?.toggle()
    }
    fun next(c:Context,by:Int) {
        val d=state.value
        if(d.songs.isEmpty())return
        service?.skip(by) ?: activate(c,d.at(PlaybackWindow(d).skip(d.index,by)))
    }
    fun go(c:Context,index:Int) {
        val d=state.value
        if(index !in d.songs.indices)return
        service?.jump(index) ?: activate(c,d.at(index))
    }
    private fun applyEdit(c:Context,old:Deck,next:Deck,remember:Boolean=true) {
        if(old===next)return
        if(remember)undoPoint(old.takeIf {it.track!=null})
        if(next.track==null) {stop(c);publish(c,next,true)}
        else service?.replace(next) ?: editPaused(c,next.copy(playing=false,loading=false))
    }
    /** Re-label every occurrence, without seeking, touching the shuffle order or restarting a session. */
    suspend fun refreshLabels(c:Context,changed:List<Track>?=null) {
        if(state.value.songs.isEmpty())return
        val index=withContext(Dispatchers.IO) {
            (changed ?: ListeningLibrary.catalog(c).map {it.track}).associateBy {it.key}
        }
        withContext(Dispatchers.Main.immediate) {
            fun refresh(old:Deck):Deck {
                val titles=old.songs.map { t ->
                    index[t.key]?.takeIf { it.document==t.document && it.source==t.source }?.let {
                        t.copy(name=it.name,artist=it.artist,album=it.album,pressing=it.pressing)
                    } ?: t
                }
                return old.copy(songs=titles)
            }
            prior=prior?.let(::refresh)
            val d=state.value
            if (d.track!=null && d.bookMix==null) {
                val edited=refresh(d)
                if (d.songs!=edited.songs) {
                    service?.relabel(edited)
                    publish(c,edited,true)
                }
            }
        }
    }

    fun undo(c:Context) {
        val old=prior?:return
        val live=state.value
        undoPoint(null)
        applyEdit(c,live,old.undoAgainst(live),false)
    }
    fun queueNext(c:Context,t:Track)=append(c,listOf(t),true)
    fun append(c:Context,items:List<Track>,next:Boolean=false):QueueChange {
        if(!Part.MUSIC.enabled(c))return QueueChange.DISABLED
        if(items.isEmpty() || items.any {!it.song})return QueueChange.EMPTY
        val old=state.value
        val deck=old.insert(items,next)?:return QueueChange.FULL
        applyEdit(c,old,deck)
        return when {
            items.size==1 && old.songs.any {it.key==items.first().key}->QueueChange.REPEATED
            next && old.track!=null->QueueChange.NEXT
            else->QueueChange.ADDED
        }
    }
    fun relocate(c:Context,from:Int,to:Int) {
        val d=state.value
        applyEdit(c,d,d.moveVisible(from,to))
    }
    fun remove(c:Context,index:Int) {
        val d=state.value
        applyEdit(c,d,d.without(index))
    }
    fun replaceTrack(c:Context,t:Track,offset:Long) {
        val d=state.value
        if(d.track!=null && t.song)applyEdit(c,d,d.substitute(t,offset))
    }
    fun adopt(c:Context,deck:Deck) {
        val old=state.value
        stop(c)
        undoPoint(old.takeIf {it.track!=null})
        publish(c,deck.prepared().copy(playing=false,loading=false,stopAt=0L,stopAfter=false),true)
    }

    fun changeMode(c:Context) {
        val d=state.value
        val mode=QueueMode.entries[(d.mode.ordinal+1)%QueueMode.entries.size]
        service?.mode(mode) ?: editPaused(c,d.prepared(mode))
    }

    private fun editPaused(c: Context, d: Deck) {
        if (pending != null) pending = d
        publish(c,d,true)
    }

    fun seek(c: Context, ms: Long) {
        val d = state.value
        if (d.track == null || !Part.MUSIC.enabled(c)) return
        val target = ms.coerceIn(0, d.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        service?.seek(target) ?: editPaused(c,d.copy(position=target,ended=false))
    }
    fun sleep(minutes:Int) { service?.sleep(minutes) }
    fun routeChanged() { service?.reloadConnection() }

    /** An explicit stop cancels even a pending cold start, but never clears the queue. */
    fun closePlayer(c: Context, expected: Long?) {
        val before = state.value
        if (expected == null || before.currentId != expected || before.dismissed) return
        val position = service?.positionForClose(before) ?: before.position
        stop(c)
        val saved = state.value
        if (saved.currentId == expected) {
            publish(c, saved.copy(playing = false, loading = false, position = position,
                stopAt = 0L, stopAfter = false, dismissed = true), force = true)
        }
    }

    fun showPlayer(c: Context) {
        val deck = state.value
        if (deck.track != null && deck.dismissed && Part.MUSIC.enabled(c))
            publish(c, deck.copy(dismissed = false), force = true)
    }

    fun stop(c:Context,forget:Boolean=false) {
        deliveryEvidence.select(null, null, restart = true)
        pending=null
        CloudAudioRoute.forget()
        // A queued PLAY with no pending deck drains in onStartCommand. Stopping the
        // component externally can instead kill a Media3 foreground start in flight.
        service?.finishPlayback()
        if (forget) {undoPoint(null);publish(c,Deck(),true)}
    }
}

/** Restrict cold starts to real Play presses with something to resume. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ResumeButton : androidx.media3.session.MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean =
        Part.MUSIC.enabled(context) && LitzPlayer.hasQueue(context)
}

/** The same recording can be repeated with an explicit source in one slot and automatic
 * selection in another. A speculative load may only update its own occurrence. */
internal class PlaybackAttempts {
    private val routes = java.util.concurrent.ConcurrentHashMap<String, NasRoute>()
    private val local = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var override: Pair<String, NasRoute>? = null

    operator fun get(entry: String?) = entry?.let { routes[it] }
    fun offline(entry: String?) = entry != null && entry in local
    fun record(entry: String, route: NasRoute?) {
        if (route == null) routes.remove(entry) else routes[entry] = route
        if (route == null) local.add(entry) else local.remove(entry)
    }
    fun network(entry: String) { local.remove(entry) }
    fun forced(entry: String?) = override?.takeIf { it.first == entry }?.second
    fun force(entry: String, route: NasRoute) { override = entry to route }
    fun select(entry: String?) { if (override?.first != entry) override = null }
    fun clear() { routes.clear(); local.clear(); override = null }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class LitzPlaybackService : MediaSessionService(), Player.Listener {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var heardSong:Track?=null
    private val meter=ListeningMeter { ms ->
        if(MusicRoutes.prefs(this).getBoolean("record",true)) {
            ActivityTime.heard(applicationContext,ms)
            heardSong?.let {ListeningLibrary.heard(this,it,ms)}
        }
    }
    @Volatile private var playlist=emptyList<Track>()
    private var mode=QueueMode.ORDERED
    @Volatile private var occurrences=emptyList<Long>()
    @Volatile private var currentEntryId: String? = null
    @Volatile private var matchedWinner: Pair<String, Boolean>? = null
    @Volatile private var matchedFallback: Pair<String, Boolean>? = null
    private var bookMix:BookMix?=null
    private var frame=emptyList<Int>()
    private var page = PlaybackFrame(emptyList(), emptyList(), null)
    private var path=PlaybackWindow(0,QueueMode.ORDERED,0)
    private var rebuilding=false
    private var after=false
    private var failure=PlaybackIssue.NONE
    private val attempts = PlaybackAttempts()
    private val networkBuffer = NasReadBuffer()
    private val recovery = PlaybackRecovery()
    @Volatile private var audioRecovery: Pair<String, AudioRecording>? = null
    private var retryJob: Job? = null
    private var waitingNetwork: CompletableDeferred<Unit>? = null
    private var recovering: ResumePoint? = null

    private fun cancelReconnect() {
        retryJob?.cancel()
        retryJob = null
        waitingNetwork = null
        recovering = null
    }
    private var pendingPosition:ResumePoint?=null
    private var failedPosition:ResumePoint?=null
    private var lastNetworkCheck=0L
    private var transportJob:Job?=null
    private var onHomeNetwork:Boolean?=null
    private val network=object:android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            scope.launch { waitingNetwork?.complete(Unit) }
        }
        override fun onCapabilitiesChanged(network:android.net.Network,caps:android.net.NetworkCapabilities) {
            val home=PlaybackTransport.home(caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
            scope.launch {transportChanged(home)}
        }
    }

    /** A radio handoff should not wait for the old HTTP read to time out. Never
     * start a paused item, replace a different recording or drop a good buffer
     * until the destination can actually supply the recording. */
    fun transportChanged(home:Boolean) {
        val previous=onHomeNetwork
        onHomeNetwork=home
        if (!home && MusicRoutes.onlyWifi(this)) CloudAudioRoute.interruptTransfers()
        if(stopping || previous==home)return
        transportJob?.cancel()
        val before=LitzPlayer.state.value
        val t=before.track ?: return
        val token=before.currentId ?:return
        val entry = token.toString()
        if(t.phoneAudio || attempts.offline(entry))return
        if(!home && MusicRoutes.onlyWifi(this)) {
            if(player.playWhenReady || pendingPosition?.autoplay==true || recovering?.autoplay==true) {
                pendingPosition=pendingPosition?.copy(autoplay=false)
                cancelReconnect()
                player.pause()
                failure=PlaybackIssue.LIMITED
                notice="已切到移动网络，等待 Wi-Fi 后可继续"
                update()
            }
            return
        }
        if (previous==null || !t.onNas || !player.playWhenReady ||
            MusicRoutes.preference(this)!=RoutePreference.AUTO || failure!=PlaybackIssue.NONE)return
        val destination=if(home)NasRoute.HOME else NasRoute.RELAY
        if(attempts[entry]==destination || pendingPosition!=null)return
        transportJob=scope.launch {
            delay(750)
            val c=this@LitzPlaybackService
            if(!player.playWhenReady || player.currentMediaItem?.mediaId!=token.toString())return@launch
            val ok=try {
                withContext(Dispatchers.IO) {
                    if(!MusicRoutes.paired(c))return@withContext false
                    MusicRoutes.ensureNetwork(c)
                    val next=NasAccess.resolve(c,t,destination)
                    if(next.profile.mode!=destination)return@withContext false
                    next.confirmAudio(t)
                    MusicRoutes.paired(c) && NasAccess.read(c,destination)?.identity==next.profile.identity
                }
            } catch(e:CancellationException){throw e} catch(_:Exception){false}
            val latest=LitzPlayer.state.value
            if(!ok || stopping || !Part.MUSIC.enabled(c) || latest.currentId!=token || latest.track?.key!=t.key ||
                player.currentMediaItem?.mediaId!=token.toString() || pendingPosition!=null ||
                attempts[entry]==destination || !player.playWhenReady || failure!=PlaybackIssue.NONE ||
                MusicRoutes.preference(c)!=RoutePreference.AUTO || !player.isCurrentMediaItemSeekable)return@launch
            val position=player.currentPosition.coerceAtLeast(0)
            // Re-resolve and recheck in the data source after the preflight.
            transportJob=null
            load(latest.copy(position=position),autoplay=true)
        }
    }
    private var sampledFormat:androidx.media3.common.Format?=null
    private var sampledId:String?=null
    private var lyricsJob:Job?=null
    private var artJob:Job?=null
    private var artEntry:Pair<String,Track>?=null

    // Media3 can replace metadata on the same media item without reopening the
    // stream. Only the active occurrence carries bytes, never the whole queue.
    // NAS and identified NetEase online tracks use the same entry/late-result guards.
    private fun sessionArt(t:Track,entry:String?) {
        val next=if((t.onNas || t.routeOnlineAudio) && entry!=null)entry to t else null
        if(next==artEntry)return
        artJob?.cancel()
        val previous=artEntry?.first
        artEntry=next
        if(previous!=null) {
            val slot=frame.indexOfFirst { occurrences[it].toString()==previous }
            if(slot in 0 until player.mediaItemCount && player.getMediaItemAt(slot).mediaId==previous &&
                player.getMediaItemAt(slot).mediaMetadata.artworkData!=null) {
                rebuild {player.replaceMediaItem(slot,media(frame[slot]))}
            }
        }
        if(next==null)return
        artJob=scope.launch {
            combine(NasAccess.changes,PhoneAudio.cacheVersion,LitzPlayer.route) { revision,cache,route ->
                Triple(revision,cache,route)
            }.collectLatest { (revision,cache,route) ->
                val c=this@LitzPlaybackService
                fun current()= !stopping && next==artEntry && player.currentMediaItem?.mediaId==next.first &&
                    revision==NasAccess.changes.value && cache==PhoneAudio.cacheVersion.value &&
                    route==LitzPlayer.route.value && Part.MUSIC.enabled(c)
                if(!current())return@collectLatest
                val slot=player.currentMediaItemIndex
                if(player.currentMediaItem?.mediaMetadata?.artworkData!=null)
                    rebuild {player.replaceMediaItem(slot,media(frame[slot]))}
                val bytes=try {PhoneAudio.notificationArt(c,t)}
                    catch(e:CancellationException){throw e} catch(_:Exception){null}
                ensureActive()
                if(bytes==null || !current())return@collectLatest
                val item=player.currentMediaItem ?: return@collectLatest
                val metadata=item.mediaMetadata.buildUpon()
                    .setArtworkData(bytes,MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
                rebuild {player.replaceMediaItem(player.currentMediaItemIndex,
                    item.buildUpon().setMediaMetadata(metadata).build())}
            }
        }
    }
    private fun inspect(t:Track,entry:String?) {
        val format=MusicProbe.selected(player.currentTracks)
        if (sampledId!=entry || sampledFormat!==format) {
            sampledId=entry
            sampledFormat=format
            lyricsJob?.cancel()
            SongLyrics.embedded.value=null
            if(format?.metadata!=null) lyricsJob=scope.launch {
                val text=withContext(Dispatchers.Default) { runCatching {MusicProbe.embedded(format.metadata)}.getOrNull() }
                if(text!=null && sampledId==entry && sampledFormat===format && !stopping) SongLyrics.embedded.value=t.key to text
            }
        }
        LitzPlayer.format.value=format?.let { MusicProbe.describe(t,it,attempts[entry],attempts.offline(entry),
            player.isCurrentMediaItemSeekable, entry != null && matchedWinner == (entry to true)) }
    }
    fun reloadConnection() {
        val d=LitzPlayer.state.value
        if(d.track?.onNas==true && !stopping) {
            reloadAtPosition(d)
        }
    }
    fun reloadOnlineAudio() {
        val d = LitzPlayer.state.value
        val song = d.track ?: return
        if (!stopping && song.routeOnlineAudio && !attempts.offline(d.currentId?.toString()) &&
            player.currentMediaItem?.mediaId == d.currentId?.toString())
            reloadAtPosition(d)
    }
    fun reloadMatched() {
        val deck = LitzPlayer.state.value
        if (!stopping && deck.track?.matched != null && player.currentMediaItem?.mediaId == deck.currentId?.toString())
            reloadAtPosition(deck)
    }
    private fun reloadAtPosition(d: Deck) {
        val position=failedPosition?.position?:pendingPosition?.position?:player.currentPosition.coerceAtLeast(0)
        load(d.copy(position=position),recovering?.autoplay?:pendingPosition?.autoplay?:player.playWhenReady)
    }
    private var end=0L
    private var notice=""
    private var stopping=false
    private var sampler:Job?=null
    private var desktopLyrics: FloatingLyricsController? = null

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .build()
                .also { it.setSmallIcon(R.drawable.ic_litz_notification) }
        )
        val http=PlaybackTransport.use(NasMusic.playerHttp)
        fun source(calls: okhttp3.Call.Factory): DataSource {
            val networkSource = OkHttpDataSource.Factory(calls)
            val transport = DefaultDataSource.Factory(this, DataSource.Factory {
                DeliveryAudioSource(networkSource.createDataSource())
            })
            val source = RelayAudioSource(NasBufferSource(transport.createDataSource(), networkBuffer) {
                if (!Part.MUSIC.enabled(this)) throw StreamRestricted()
                MusicRoutes.ensureNetwork(this)
            })
            return CloudAudioSource(source) { CloudAudioRoute.session(this) }
        }
        val upstream=DataSource.Factory { MatchedAudioSource(source(http), http, ::source) }
        val resolver=ResolvingDataSource.Factory(upstream) { spec ->
            try { resolve(spec) }
            catch(e:IOException){throw e}
            catch(_:Exception){throw IOException("无法连接音乐服务")}
        }
        val audio=AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        player=ExoPlayer.Builder(this).setMediaSourceFactory(DefaultMediaSourceFactory(resolver).setLoadErrorHandlingPolicy(PlaybackRetry()))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMsForStreaming(
                55_000, 95_000, 500, 1_500).build())
            .setAudioAttributes(audio,true).setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK).build()
        player.addListener(this)
        val open=Intent(this,MainActivity::class.java).setAction("site.litzs.pulse.OPEN_MUSIC")
        val intent=PendingIntent.getActivity(this,88,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session=MediaSession.Builder(this,controls()).setSessionActivity(intent)
            .setCallback(object:MediaSession.Callback {
                override fun onPlaybackResumption(
                    mediaSession: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = fromSavedQueue(isForPlayback)
                override fun onConnect(session:MediaSession, controller:MediaSession.ControllerInfo):MediaSession.ConnectionResult {
                    val transport=MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .remove(Player.COMMAND_SET_MEDIA_ITEM).remove(Player.COMMAND_CHANGE_MEDIA_ITEMS).build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailablePlayerCommands(transport).build()
                }
            }).build()
        addSession(session)
        LitzPlayer.service=this
        desktopLyrics = FloatingLyricsController(applicationContext, scope) { occurrence ->
            if (stopping || rebuilding || !player.isPlaying || LitzPlayer.service !== this ||
                player.currentMediaItem?.mediaId != occurrence.toString()) null
            else player.currentPosition.coerceAtLeast(0L)
        }
        onHomeNetwork=PlaybackTransport.home(MusicRoutes.wifi(this))
        runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.registerDefaultNetworkCallback(network) }
    }

    private fun resolve(spec:DataSpec):DataSpec {
        require(Part.MUSIC.enabled(this))
        val entry = spec.key ?: throw AudioRouteChanged()
        if (spec.uri.scheme=="content") {
            val local=playlist.first {it.document==spec.uri.toString()}
            val copy=PhoneAudio.offline(this,local)
            if(copy.isFile){attempts.record(entry, null);return spec.withUri(Uri.fromFile(copy))}
            attempts.network(entry)
            return spec
        }
        require(spec.uri.scheme=="litz" && spec.uri.host=="station")
        val id=requireNotNull(spec.uri.lastPathSegment)
        val candidate = playlist.getOrNull(occurrences.indexOfFirst { it.toString() == entry })
            ?.takeIf { it.key == id } ?: throw AudioRouteChanged()
        audioRecovery?.takeIf { it.first == spec.key }?.let { (_, pin) ->
            if (pin.key != id || !candidate.routeOnlineAudio) throw AudioRouteChanged()
            return spec.buildUpon().setCustomData(pin).build()
        }
        if (candidate.onNas || candidate.routeOnlineAudio) {
            val copy = PhoneAudio.offline(this, candidate)
            if(copy.isFile){
                attempts.record(entry, null)
                return spec.withUri(Uri.fromFile(copy))
            }
            candidate.matched?.online?.let { cloud ->
                val local = PhoneAudio.offline(this, cloud)
                if (local.isFile) {
                    attempts.record(entry, null)
                    return spec.withUri(Uri.fromFile(local))
                }
            }
            attempts.network(entry)
        }
        MusicRoutes.ensureNetwork(this)
        if (id.startsWith("nas-")) {
            val song = requireNotNull(candidate.takeIf { it.onNas })
            val override = attempts.forced(entry)
            val client=NasAccess.resolve(this,song,override)
            attempts.record(entry, client.profile.mode)
            // ResolvingDataSource runs here on the loader, never on the main thread.
            val ticket = if (Part.DEVICES.enabled(this))
                deliveryEvidence.begin(Transfer.AUDIO, id, entry) else null
            val flac = song.pressing.sourceCodec == "FLAC"
            val match = song.matched
            if (entry == currentEntryId && match != null && override == null &&
                client.profile.mode == NasRoute.RELAY) {
                val check = try { runBlocking { match.permission(this@LitzPlaybackService, song) } }
                    catch (_: CloudAccountChanged) { null } catch (_: AudioRouteChanged) { null }
                if (check != null) {
                    val fallback = matchedFallback?.takeIf { it.first == entry }?.second
                    val receipt = ticket?.let { DeliveryStream(it, flac, hold = true) }
                    val plan = MatchedPlan(entry, true, fallback, check, { online, calls ->
                        if (currentEntryId != entry) throw AudioRouteChanged()
                        if (online) {
                            val request = CloudAudioRoute.session(this).original(match.online.key)
                            spec.buildUpon().setUri(Uri.parse(request.url.toString()))
                                .setHttpMethod(DataSpec.HTTP_METHOD_GET).setHttpBody(null)
                                .setHttpRequestHeaders(request.headers.toMap()).setCustomData(null).build()
                        } else nasStream(spec, song, client.withTransport(calls), match.online, receipt)
                    }, { online ->
                        receipt?.chooseRelay(!online && currentEntryId == entry)
                        if (currentEntryId == entry) matchedWinner = entry to online
                    })
                    return spec.buildUpon().setCustomData(plan).build()
                }
            }
            return nasStream(spec, song, client, null, ticket?.let { DeliveryStream(it, flac) })
        }
        require(id.matches(Regex("[a-f0-9]{24}")))
        if (candidate.routeOnlineAudio)
            return spec.buildUpon().setCustomData(OnlineAudio).build()
        val request=PhoneIdentity.request(PhoneIdentity.EDGE,"/music/preview/"+id)
        return spec.withUri(Uri.parse(request.url.toString()))
            .withRequestHeaders(request.headers.toMap())
    }

    private fun nasStream(
        spec: DataSpec, song: Track, client: NasMusic, online: Track?, receipt: DeliveryStream?,
    ): DataSpec {
        runBlocking { client.verifyRecording(song, online) }
        val request = client.stream(song)
        val body = okio.Buffer()
        requireNotNull(request.body).writeTo(body)
        return spec.buildUpon()
            .setUri(Uri.parse(request.url.toString()))
            .setKey(NasReadBuffer.key(client.profile.identity, song))
            .apply {
                if (client.profile.mode == NasRoute.RELAY) {
                    if (receipt != null) setCustomData(receipt)
                    else if (song.pressing.sourceCodec == "FLAC") setCustomData(FlacLead)
                }
            }
            .setHttpMethod(DataSpec.HTTP_METHOD_POST)
            .setHttpBody(body.readByteArray())
            .setHttpRequestHeaders(request.headers.toMap() +
                ("Content-Type" to "application/x-www-form-urlencoded"))
            .build()
    }

    // A non-exported service receives the fallback media-button caller with
    // UNKNOWN_UID. Accept it only inside Media3's synchronous intent dispatch.
    private var dispatchingButton = false
    override fun onGetSession(controllerInfo:MediaSession.ControllerInfo):MediaSession? =
        if (Part.MUSIC.enabled(this) && !stopping && (controllerInfo.uid == android.os.Process.myUid() ||
                controllerInfo.isTrusted || (dispatchingButton && controllerInfo.uid < 0 &&
                    controllerInfo.packageName == packageName))) session else null

    // The notification controller can still see the previous timeline during teardown.
    // Let Media3 remove its notification without starting another foreground service.
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean) =
        super.onUpdateNotificationAsync(session, startInForegroundRequired && !stopping)

    private fun announceRestore() {
        // The system's foreground deadline starts at the key press. Don't wait
        // for a slow NAS seek to complete. Media3 takes over this exact ID.
        val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(
            android.app.NotificationChannel(channel,
                getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID),
                android.app.NotificationManager.IMPORTANCE_LOW)
        )
        val restoring = android.app.Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_litz_notification)
            .setCategory(android.app.Notification.CATEGORY_TRANSPORT)
            .setContentTitle("正在恢复播放")
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
        androidx.core.app.ServiceCompat.startForeground(this,
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, restoring,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    override fun onStartCommand(intent:Intent?, flags:Int, startId:Int):Int {
        val button = intent?.action == Intent.ACTION_MEDIA_BUTTON
        if (button && !stopping && playlist.isEmpty() && Part.MUSIC.enabled(this)) {
            try {
                announceRestore()
            } catch (_: IllegalStateException) {
                finishPlayback()
                return START_NOT_STICKY
            }
        }
        // Media3 must also drain stale foreground requests from a previous
        // instance after the module is switched off (stopSelfSafely).
        dispatchingButton = button
        try { super.onStartCommand(intent, flags, startId) }
        finally { dispatchingButton = false }
        if (stopping || !Part.MUSIC.enabled(this)) { finishPlayback(); return START_NOT_STICKY }
        val desired=LitzPlayer.pending
        if (desired!=null) {
            LitzPlayer.pending=null
            load(desired)
        } else if (playlist.isEmpty() && intent?.action != Intent.ACTION_MEDIA_BUTTON) finishPlayback()
        return START_NOT_STICKY
    }

    private fun media(i:Int):MediaItem {
        val t=playlist[i]
        val uri=if (t.document.startsWith("content://")) Uri.parse(t.document)
            else Uri.Builder().scheme("litz").authority("station").appendPath(t.key).build()
        return MediaItem.Builder().setMediaId(occurrences[i].toString()).setUri(uri)
            // Distinguish repeated copies of a track when Media3 rebuilds after a network loss.
            .setCustomCacheKey(occurrences[i].toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(t.name)
                .setArtist(t.artist).setAlbumTitle(t.album).build()).build()
    }

    private fun repeat() {
        player.repeatMode=when {
            mode == QueueMode.ONE && page.continuation != frame.lastOrNull() -> Player.REPEAT_MODE_ONE
            page.continuation != null || mode == QueueMode.ORDERED -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
        player.shuffleModeEnabled=false // PlaybackWindow shuffles the entire library.
        player.setPauseAtEndOfMediaItems(after)
    }
    private fun replaceFrame(i:Int,keep:Boolean,position:Long=0L) {
        currentEntryId = occurrences[i].toString()
        if (!keep) deliveryEvidence.select(currentEntryId, playlist[i].key, restart = true)
        page = path.frame(i) { playlist[it].matched != null }
        val indices = page.visible
        val slot=indices.indexOf(i)
        check(slot>=0)
        frame=indices
        if(keep) {
            val current=player.currentMediaItemIndex
            player.removeMediaItems(current+1,player.mediaItemCount)
            if(current>0)player.removeMediaItems(0,current)
            if(slot>0)player.addMediaItems(0,indices.take(slot).map(::media))
            if(slot<indices.lastIndex)player.addMediaItems(indices.drop(slot+1).map(::media))
        } else player.setMediaItems(indices.map(::media),slot,position)
        repeat()
    }
    private inline fun rebuild(block:()->Unit) {
        rebuilding=true
        try {block()} finally {rebuilding=false}
    }
    fun load(d:Deck,autoplay:Boolean=true) {
        if(stopping || d.track==null)return
        meter.stop()
        artJob?.cancel()
        artEntry=null
        rebuild {
            transportJob?.cancel();cancelReconnect();attempts.clear()
            matchedWinner = null
            matchedFallback = null
            audioRecovery=null
            recovery.reset()
            playlist=d.songs
            occurrences=d.ids
            bookMix=d.bookMix
            mode=d.mode
            path=PlaybackWindow(d)
            end=d.stopAt
            after=d.stopAfter
            notice=""
            failure=PlaybackIssue.NONE
            failedPosition=null
            pendingPosition=if(d.track?.phoneAudio==false && d.position>0)
                ResumePoint(d.ids[d.index].toString(),d.position,autoplay) else null
            if(pendingPosition!=null)player.pause()
            replaceFrame(d.index,false,d.position)
            player.prepare()
            if(pendingPosition==null)player.playWhenReady=autoplay
        }
        update()
    }
    fun relabel(d:Deck) {
        if (d.ids!=occurrences || stopping)return
        artJob?.cancel()
        artEntry=null
        rebuild {
            playlist=d.songs
            for ((slot,i) in frame.withIndex()) {
                if (slot<player.mediaItemCount)player.replaceMediaItem(slot,media(i))
            }
        }
        d.track?.let {sessionArt(it,player.currentMediaItem?.mediaId)}
    }
    fun replace(d:Deck) {
        val current=player.currentMediaItem?.mediaId
        if (d.currentId?.toString()!=current) {
            load(d,player.playWhenReady && player.playbackState!=Player.STATE_ENDED)
            return
        }
        rebuild {
            playlist=d.songs
            occurrences=d.ids
            bookMix=d.bookMix
            path=PlaybackWindow(d)
            replaceFrame(d.index,true)
        }
        update()
    }
    fun mode(to:QueueMode) {
        val current=frame.getOrNull(player.currentMediaItemIndex)?:return
        rebuild {
            mode=to
            val sequence=if(mode==QueueMode.RANDOM)PlayerQueueOrder.restore(occurrences,current,emptyList()) else emptyList()
            path=PlaybackWindow(playlist.size,mode,current,PlayerQueueOrder.indices(occurrences,sequence),sequence)
            replaceFrame(current,true)
        }
        update()
    }

    fun toggle() {
        transportJob?.cancel()
        if (recovering != null) {
            pauseRecovery()
            return
        }
        cancelReconnect()
        val waiting=pendingPosition
        if(waiting!=null) {
            pendingPosition=waiting.copy(autoplay=!waiting.autoplay)
            update()
            return
        }
        recovery.reset()
        if(failure==PlaybackIssue.POSITION) {
            failedPosition=null
            player.seekTo(0L)
        } else if(failedPosition!=null && player.playbackState==Player.STATE_IDLE) {
            // User-initiated retry of a failed transfer must also re-check the offset.
            matchedWinner = null
            matchedFallback = null
            audioRecovery=null
            val attempt=checkNotNull(failedPosition).copy(autoplay=true)
            failedPosition=null
            pendingPosition=attempt
            failure=PlaybackIssue.NONE
            notice=""
            player.pause()
            val index = occurrences.indexOfFirst { it.toString() == attempt.entry }
            if (index < 0) { pendingPosition = null; return }
            // Drop any sticky source error. ResolvingDataSource will sign the next open again.
            rebuild { replaceFrame(index, false, attempt.position) }
            player.prepare()
            update()
            return
        }
        if (player.playWhenReady && player.playbackState !in listOf(Player.STATE_IDLE,Player.STATE_ENDED)) {
            player.pause()
        } else {
            notice=""
            failure=PlaybackIssue.NONE
            if (player.playbackState==Player.STATE_ENDED) {
                page.continuation?.let { jump(it); return }
                player.seekTo(0L)
            }
            if (player.playbackState==Player.STATE_IDLE) player.prepare()
            player.play()
        }
        update()
    }

    fun seek(ms:Long) {
        if(pendingPosition!=null || recovering!=null || failedPosition!=null || failure==PlaybackIssue.POSITION ||
            player.playbackState==Player.STATE_READY && !player.isCurrentMediaItemSeekable)return
        meter.stop()
        player.seekTo(ms.coerceAtLeast(0))
        // A paused session has no periodic sampler. Persist this explicit seek before restart.
        update(forceSave = true)
    }

    fun jump(index:Int) = switchTo(index, true)

    private fun switchTo(index: Int, autoplay: Boolean) {
        transportJob?.cancel()
        if(index !in playlist.indices)return
        currentEntryId = occurrences[index].toString()
        attempts.select(currentEntryId)
        matchedWinner = null
        matchedFallback = null
        cancelReconnect()
        audioRecovery=null
        recovery.reset()
        failedPosition=null
        pendingPosition=null
        meter.stop()
        notice=""
        failure=PlaybackIssue.NONE
        rebuild {
            val current=frame.indexOf(index)
            if(current>=0 && playlist[index].matched == null && page.continuation == null)
                player.seekToDefaultPosition(current)
            else replaceFrame(index,false)
            if(player.playbackState==Player.STATE_IDLE)player.prepare()
            if (autoplay) player.play() else player.pause()
        }
        update()
    }
    fun skip(by:Int) {
        val current=frame.getOrNull(player.currentMediaItemIndex)?:return
        jump(path.skip(current,by))
    }
    fun sleep(minutes:Int) {
        end=if(minutes in 1..720)SystemClock.elapsedRealtime()+minutes*60_000L else 0L
        after=minutes==-1
        player.setPauseAtEndOfMediaItems(after)
        update()
    }
    override fun onPlayWhenReadyChanged(playWhenReady:Boolean,reason:Int) {
        if(reason==Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && after) {
            after=false
            player.setPauseAtEndOfMediaItems(false)
        }
    }
    override fun onPlaybackStateChanged(playbackState:Int) {
        if (playbackState == Player.STATE_ENDED && !stopping && !rebuilding) {
            val next = page.continuation ?: return
            val completed = page
            val entry = player.currentMediaItem?.mediaId
            // Do not mutate Media3 during its end callback. A pause, timer, edit or manual
            // jump occurring before the next main-loop turn must cancel this transition.
            scope.launch {
                yield()
                if (stopping || page !== completed || player.playbackState != Player.STATE_ENDED ||
                    !player.playWhenReady || after || player.currentMediaItem?.mediaId != entry ||
                    player.currentMediaItemIndex != frame.lastIndex || !Part.MUSIC.enabled(this@LitzPlaybackService) ||
                    end > 0 && SystemClock.elapsedRealtime() >= end) return@launch
                jump(next)
            }
            return
        }
        if(stopping || playbackState!=Player.STATE_READY)return
        val point=pendingPosition?:return
        pendingPosition=null
        // The open source now owns the pin for its own subsequent range reads.
        audioRecovery=null
        if(point.entry!=player.currentMediaItem?.mediaId)return
        if(!point.confirmed(player.currentMediaItem?.mediaId,player.currentPosition,player.isCurrentMediaItemSeekable)) {
            player.pause()
            failedPosition=point
            failure=PlaybackIssue.POSITION
            notice="这条连接无法恢复原位置。可以从头播放，或换个版本"
        } else if(point.autoplay && Part.MUSIC.enabled(this) && (end<=0L || end>SystemClock.elapsedRealtime())) {
            player.play()
        }
        update()
    }

    override fun onPlayerError(error:PlaybackException) {
        deliveryEvidence.select(null, null, restart = true)
        if(stopping)return
        val waiting=pendingPosition
        pendingPosition=null
        val autoplay=waiting?.autoplay?:player.playWhenReady
        val position=waiting?.position ?: failedPosition?.position ?: player.currentPosition.coerceAtLeast(0)
        val http=generateSequence<Throwable>(error){it.cause}
            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        val actual=frame.getOrNull(player.currentMediaItemIndex)?.let {playlist.getOrNull(it)}
        val causes=generateSequence<Throwable>(error){it.cause}.toList()
        val upstream=causes.filterIsInstance<NasError>().firstOrNull()
        val mismatch=causes.any {it is RecordingConflict}
        val routeChanged=causes.any {it is AudioRouteChanged}
        val audio=causes.filterIsInstance<AudioInterrupted>().firstOrNull()?.recording
        val matched = causes.filterIsInstance<MatchedInterrupted>().firstOrNull()
        val unavailable = causes.any { it is MatchedUnavailable }
        val tls=causes.any {it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException}
        failure=when {
            routeChanged->PlaybackIssue.OTHER
            unavailable->PlaybackIssue.OTHER
            matched!=null->PlaybackIssue.NETWORK
            audio!=null->PlaybackIssue.NETWORK
            tls->PlaybackIssue.OTHER
            causes.any {it is StreamRestricted}->PlaybackIssue.LIMITED
            mismatch->PlaybackIssue.TRACK
            upstream?.hint?.let {it.contains("账号") || it.contains("拒绝") || it.contains("权限") || it.contains("重新选择")}==true->PlaybackIssue.ACCOUNT
            http in setOf(408,500,502,503,504) || upstream?.code in setOf(408,500,502,503,504) || causes.any {it is java.net.SocketTimeoutException || it is java.net.SocketException ||
                it is java.net.UnknownHostException || it is java.net.NoRouteToHostException} -> PlaybackIssue.NETWORK
            error.errorCode in setOf(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_DECODING_FAILED) -> PlaybackIssue.OTHER
            actual?.document?.startsWith("content://")==true -> PlaybackIssue.LOCAL
            http==401 || http==403 -> PlaybackIssue.ACCOUNT
            http==404 || http==410 -> PlaybackIssue.TRACK
            actual?.phoneAudio==false && causes.any { it is java.io.EOFException || it is java.net.ProtocolException } -> PlaybackIssue.NETWORK
            error.errorCode==PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode==PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> PlaybackIssue.NETWORK
            else -> PlaybackIssue.OTHER
        }
        notice=if(routeChanged)"播放线路或音频已变更，请重新播放"
        else if(unavailable)"同曲线路均不可用，请核对授权或手动选择音源"
        else if(tls)"无法验证 HTTPS 连接，请检查播放地址与证书"
        else if(mismatch)"另一条连接返回的歌曲不一致，未切换" else when(failure){
            PlaybackIssue.LIMITED->"仅限 Wi-Fi 或有线网络，已暂停"
            PlaybackIssue.ACCOUNT->"连接授权已失效，请重新连接"
            PlaybackIssue.LOCAL->"手机文件不可用，请重新授权或选择其他版本"
            PlaybackIssue.NETWORK->"网络连接中断，已为你保留进度"
            PlaybackIssue.TRACK->"音频已不可用，请换个版本"
            else -> when(error.errorCode) {
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> "设备不支持这条音轨，请换一个版本"
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "无法识别音频格式，请检查文件或换一个版本"
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_DECODING_FAILED -> "音频数据损坏或不完整，请核对原文件"
                else -> "暂时无法播放，可重试、切歌或换源"
            }
        }
        val token=player.currentMediaItem?.mediaId
        failedPosition = if (actual?.phoneAudio == false && token != null)
            ResumePoint(token, position, autoplay) else null
        meter.stop()
        // A transient failure must not be published as an unsupported seek. Persist
        // this point before rebuilding any source, including when only a relay exists.
        val last = attempts[token]
        val next = failedPosition
        val winner = matchedWinner?.takeIf { it.first == token }?.second
        val badFormat = error.errorCode in setOf(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_DECODING_FAILED)
        if (next != null && actual?.matched != null && winner != null && matchedFallback == null &&
            !unavailable && (matched != null || badFormat) && next.autoplay &&
            (end <= 0L || end > SystemClock.elapsedRealtime())) {
            // Rebuild the decoder at the time offset. Never splice bytes from another encoding.
            matchedFallback = next.entry to !winner
            reconnect(next, actual, null, 100, null)
        } else if (matched == null && next != null && actual != null && failure == PlaybackIssue.NETWORK &&
            !attempts.offline(next.entry) &&
            (next.autoplay || last != null && attempts.forced(next.entry) == null &&
                MusicRoutes.preference(this) == RoutePreference.AUTO) &&
            (end <= 0L || end > SystemClock.elapsedRealtime())) {
            val backoff = recovery.next(next.entry, SystemClock.elapsedRealtime())
            if (backoff != null) reconnect(next, actual, last, backoff, audio)
        }
        update(forceSave = true)
    }

    private fun reconnect(point: ResumePoint, track: Track, last: NasRoute?, delayMs: Long, audio: AudioRecording?) {
        cancelReconnect()
        recovering = point
        failure = PlaybackIssue.NONE
        notice = ""
        val revision = NasAccess.changes.value
        val ready = CompletableDeferred<Unit>()
        waitingNetwork = ready
        retryJob = scope.launch {
            val c = this@LitzPlaybackService
            val useOther = track.onNas && last != null && attempts.forced(point.entry) == null &&
                MusicRoutes.preference(c) == RoutePreference.AUTO && withContext(Dispatchers.IO) {
                    runCatching { MusicRoutes.paired(c) }.getOrDefault(false)
                }
            // Return from onPlayerError before rebuilding. The player's IDLE
            // transition happens after that callback, even for a quick failover.
            delay(100)
            if (!useOther && !point.autoplay) {
                if (recovering === point) {
                    failure = PlaybackIssue.NETWORK
                    notice = "网络连接中断，已为你保留进度"
                    pauseRecovery()
                }
                return@launch
            }
            if (!useOther && delayMs > 100L) withTimeoutOrNull(delayMs - 100) { ready.await() }
            if (stopping || !Part.MUSIC.enabled(c) || recovering !== point ||
                player.currentMediaItem?.mediaId != point.entry) return@launch
            if (track.onNas && NasAccess.changes.value != revision ||
                end > 0L && SystemClock.elapsedRealtime() >= end ||
                MusicRoutes.onlyWifi(c) && !MusicRoutes.wifi(c)) {
                pauseRecovery()
                return@launch
            }
            val index = occurrences.indexOfFirst { it.toString() == point.entry }
            if (index < 0 || playlist.getOrNull(index)?.key != track.key) {
                pauseRecovery()
                return@launch
            }
            if (useOther && last != null) attempts.force(point.entry, last.other)
            audioRecovery = audio?.let { point.entry to it }
            recovering = null
            waitingNetwork = null
            retryJob = null
            failedPosition = null
            pendingPosition = point
            player.pause()
            rebuild { replaceFrame(index, false, point.position) }
            player.prepare()
            update()
        }
    }

    private fun pauseRecovery() {
        cancelReconnect()
        failedPosition = failedPosition?.copy(autoplay = false)
        pendingPosition = pendingPosition?.copy(autoplay = false)
        player.pause()
        update(forceSave = true)
    }

    // Bluetooth, lock-screen and notification controls must change the same
    // intention as the app while an interrupted recording is being verified.
    private fun controls(): Player = object : ForwardingPlayer(player) {
        private fun hasBoundary() = page.continuation != null && playlist.size > 1
        private fun previousWrap() = hasBoundary() && (mode == QueueMode.ALL || mode == QueueMode.RANDOM)
        private fun managedPrevious() = previousWrap() ||
            frame.getOrNull(currentMediaItemIndex - 1)?.let { playlist[it].matched != null } == true
        override fun getAvailableCommands(): Player.Commands {
            val commands = super.getAvailableCommands()
            if (!hasBoundary()) return commands
            return commands.buildUpon().add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).apply {
                    if (previousWrap()) add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                }.build()
        }
        override fun isCommandAvailable(command: Int) = getAvailableCommands().contains(command)
        private fun move(by: Int) {
            val index = frame.getOrNull(currentMediaItemIndex) ?: return
            switchTo(path.skip(index, by), playWhenReady)
        }
        override fun seekToNextMediaItem() = if (hasBoundary()) move(1) else super.seekToNextMediaItem()
        override fun seekToNext() = if (hasBoundary()) move(1) else super.seekToNext()
        override fun seekToPreviousMediaItem() = if (managedPrevious()) move(-1) else super.seekToPreviousMediaItem()
        override fun seekToPrevious() {
            if (managedPrevious() && currentPosition <= maxSeekToPreviousPosition) move(-1) else super.seekToPrevious()
        }
        override fun pause() {
            if (recovering != null || pendingPosition != null) pauseRecovery() else super.pause()
        }
        override fun play() {
            if (stopping) return
            val pending = pendingPosition
            when {
                pending != null -> {
                    pendingPosition = pending.copy(autoplay = true)
                    update()
                }
                recovering != null -> Unit
                failedPosition != null && failure == PlaybackIssue.POSITION -> Unit
                failedPosition != null -> this@LitzPlaybackService.toggle()
                playbackState == Player.STATE_ENDED && page.continuation != null ->
                    this@LitzPlaybackService.toggle()
                else -> super.play()
            }
        }
        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }
        override fun prepare() {
            if (failedPosition == null && recovering == null) super.prepare()
        }
        override fun stop() {
            cancelReconnect()
            pendingPosition = pendingPosition?.copy(autoplay = false)
            super.stop()
        }
    }

    /** Only restore an explicit media-button request. Boot-time metadata queries
     * and disabled modules do not load a queue or start a network connection. */
    private fun fromSavedQueue(forPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val c = this
        val job = scope.launch {
            try {
                check(forPlayback && Part.MUSIC.enabled(c) && !stopping && playlist.isEmpty())
                LitzPlayer.restore(c)
                val d = LitzPlayer.state.value
                check(!stopping && Part.MUSIC.enabled(c) && !result.isCancelled &&
                    playlist.isEmpty() && d.track != null && LitzPlayer.pending == null)
                deliveryEvidence.select(d.ids[d.index].toString(), d.track?.key, restart = true)
                playlist = d.songs
                occurrences = d.ids
                mode = d.mode
                bookMix = d.bookMix
                path = PlaybackWindow(d)
                currentEntryId = d.ids[d.index].toString()
                page = path.frame(d.index) { playlist[it].matched != null }
                frame = page.visible
                repeat()
                val offset = if (d.ended) 0L else d.position
                if (d.track?.phoneAudio == false && offset > 0) {
                    pendingPosition = ResumePoint(d.ids[d.index].toString(), offset, true)
                }
                result.set(MediaSession.MediaItemsWithStartPosition(frame.map(::media), frame.indexOf(d.index), offset))
            } catch (e: CancellationException) {
                result.cancel(false)
                throw e
            } catch (_: Exception) {
                result.setException(IllegalStateException("No resumable entry"))
                if (forPlayback && !stopping && playlist.isEmpty() && LitzPlayer.pending == null)
                    finishPlayback()
            }
        }
        job.invokeOnCompletion { if (!result.isDone) result.cancel(false) }
        return result
    }

    override fun onPositionDiscontinuity(oldPosition:Player.PositionInfo,newPosition:Player.PositionInfo,reason:Int) {
        meter.stop()
    }

    override fun onEvents(player:Player,events:Player.Events) { update() }

    private fun update(forceSave: Boolean = false) {
        if (stopping || rebuilding || playlist.isEmpty()) return
        val now=SystemClock.elapsedRealtime()
        if (end>0 && now>=end) {
            end=0L
            pendingPosition=pendingPosition?.copy(autoplay=false)
            cancelReconnect()
            player.pause()
        }
        val currentEntry=player.currentMediaItem?.mediaId
        currentEntryId = currentEntry
        attempts.select(currentEntry)
        if (matchedWinner?.first != currentEntry) matchedWinner = null
        if (matchedFallback?.first != currentEntry) matchedFallback = null
        if(pendingPosition?.entry!=currentEntry)pendingPosition=null
        if(failedPosition?.entry!=currentEntry)failedPosition=null
        if (recovering != null && recovering?.entry != currentEntry) cancelReconnect()
        val pos=pendingPosition?.position?:failedPosition?.position?:player.currentPosition.coerceAtLeast(0)
        val index=frame.getOrNull(player.currentMediaItemIndex)?:return
        val track=playlist.getOrNull(index) ?: return
        deliveryEvidence.select(currentEntry, track.key)
        inspect(track,currentEntry)
        if(heardSong?.key!=track.key){meter.stop();heardSong=track}
        if(path.shouldExtend(page.original,player.currentMediaItemIndex))rebuild {replaceFrame(index,true)}
        LitzPlayer.route.value=if(track.onNas && matchedWinner?.second != true)attempts[currentEntry] else null
        sessionArt(track,currentEntry)
        if(player.isPlaying && !track.phoneAudio && !attempts.offline(currentEntry) && now-lastNetworkCheck>=2000L){
            lastNetworkCheck=now
            if(MusicRoutes.onlyWifi(this) && !MusicRoutes.wifi(this)) {
                notice="网络已切换，按仅 Wi-Fi 设置暂停"
                failure=PlaybackIssue.LIMITED
                player.pause()
            }
        }
        val duration=player.duration.takeIf { it>0 } ?: track.duration.coerceAtLeast(0)*1000L
        val loading=recovering?.autoplay==true ||
            player.playbackState==Player.STATE_BUFFERING && (player.playWhenReady || pendingPosition?.autoplay==true)
        meter.tick(now,pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),player.isPlaying)
        LitzPlayer.publish(this,Deck(playlist,index,pos,duration,
            player.bufferedPosition.coerceAtLeast(0),player.isPlaying,loading,mode,end,notice,
            player.playbackState==Player.STATE_ENDED,occurrences,after,
            failure==PlaybackIssue.NONE && pendingPosition==null && failedPosition==null && recovering==null &&
                (player.isCurrentMediaItemSeekable || player.playbackState==Player.STATE_IDLE && duration>0),failure,bookMix,path.shuffled), forceSave)
        val ticking=player.isPlaying || loading || end>0
        if (ticking && sampler?.isActive!=true) sampler=scope.launch {
            while (isActive) {
                delay(if (player.isPlaying) 500L else 1000L)
                if (Part.MUSIC.enabled(this@LitzPlaybackService)) update() else finishPlayback()
            }
        } else if (!ticking) { sampler?.cancel(); sampler=null }
    }

    // Capture the player's actual position before teardown. A pending network seek can
    // still report zero in ExoPlayer, so keep its target until the seek is acknowledged.
    fun positionForClose(deck: Deck): Long {
        val id = deck.currentId?.toString() ?: return deck.position
        if (stopping || rebuilding || playlist.isEmpty() || player.currentMediaItem?.mediaId != id)
            return deck.position
        return pendingPosition?.takeIf { it.entry == id }?.position
            ?: failedPosition?.takeIf { it.entry == id }?.position
            ?: if (deck.error.isNotEmpty() || player.playbackState == Player.STATE_IDLE) deck.position
            else player.currentPosition.coerceAtLeast(0L)
    }

    fun finishPlayback() {
        deliveryEvidence.select(null, null, restart = true)
        if(stopping) return
        stopping=true
        currentEntryId = null
        desktopLyrics?.close()
        desktopLyrics = null
        runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(network) }
        cancelReconnect()
        networkBuffer.release()
        scope.cancel()
        meter.stop()
        val state=LitzPlayer.state.value
        // A rejected button (disabled module, no loaded queue) must never
        // overwrite the last saved queue with the default empty in-memory Deck.
        if (playlist.isNotEmpty())
            LitzPlayer.publish(this,state.copy(playing=false,loading=false,stopAt=0,stopAfter=false),true)
        if (LitzPlayer.service===this){ LitzPlayer.service=null;LitzPlayer.route.value=null;LitzPlayer.format.value=null;SongLyrics.embedded.value=null }
        // The saved queue above outlives the decoder. Empty its timeline so Media3
        // removes the controls, then end its foreground grace period even if paused.
        player.clearMediaItems()
        player.stop()
        pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        if(!stopping) finishPlayback()
        player.removeListener(this)
        session.release()
        player.release()
        super.onDestroy()
    }
}
