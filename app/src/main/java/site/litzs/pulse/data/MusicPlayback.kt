package site.litzs.pulse.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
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
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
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
            .copy(ids=ids,bookMix=book,shuffled=j.optJSONArray("shuffleIds")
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
            old.index!=deck.index || old.songs!==deck.songs ||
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
        val deck=d.prepared().copy(error="",failure=PlaybackIssue.NONE,loading=true,playing=false,ended=false)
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

    fun stop(c:Context,forget:Boolean=false) {
        pending=null
        service?.finishPlayback()
        c.stopService(Intent(c,LitzPlaybackService::class.java))
        if (forget) {undoPoint(null);publish(c,Deck(),true)}
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class LitzPlaybackService : MediaSessionService(), Player.Listener {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var heardSong:Track?=null
    private val offlinePlaying=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val meter=ListeningMeter { ms ->
        if(MusicRoutes.prefs(this).getBoolean("record",true)) {
            ActivityTime.heard(applicationContext,ms)
            heardSong?.let {ListeningLibrary.heard(this,it,ms)}
        }
    }
    @Volatile private var playlist=emptyList<Track>()
    private var mode=QueueMode.ORDERED
    private var occurrences=emptyList<Long>()
    private var bookMix:BookMix?=null
    private var frame=emptyList<Int>()
    private var path=PlaybackWindow(0,QueueMode.ORDERED,0)
    private var rebuilding=false
    private var after=false
    private var failure=PlaybackIssue.NONE
    @Volatile private var overrideRoute:Pair<String,NasRoute>?=null
    private val attempts=java.util.concurrent.ConcurrentHashMap<String,NasRoute>()
    private var retryJob:Job?=null
    private var pendingPosition:ResumePoint?=null
    private var failedPosition:ResumePoint?=null
    private var lastNetworkCheck=0L
    private var transportJob:Job?=null
    private var onHomeNetwork:Boolean?=null
    private val network=object:android.net.ConnectivityManager.NetworkCallback() {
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
        if(stopping || previous==home)return
        transportJob?.cancel()
        val before=LitzPlayer.state.value
        val t=before.track ?: return
        val token=before.currentId ?:return
        if(t.phoneAudio || offlinePlaying.contains(t.key))return
        if(!home && MusicRoutes.onlyWifi(this)) {
            if(player.playWhenReady || pendingPosition?.autoplay==true) {
                pendingPosition=pendingPosition?.copy(autoplay=false)
                retryJob?.cancel()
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
        if(attempts[t.key]==destination || pendingPosition!=null)return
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
                attempts[t.key]==destination || !player.playWhenReady || failure!=PlaybackIssue.NONE ||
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
        LitzPlayer.format.value=format?.let { MusicProbe.describe(t,it,attempts[t.key],offlinePlaying.contains(t.key),player.isCurrentMediaItemSeekable) }
    }
    fun reloadConnection() {
        val d=LitzPlayer.state.value
        if(d.track?.onNas==true && !stopping) {
            val position=failedPosition?.position?:pendingPosition?.position?:player.currentPosition.coerceAtLeast(0)
            load(d.copy(position=position),pendingPosition?.autoplay?:player.playWhenReady)
        }
    }
    private var end=0L
    private var notice=""
    private var stopping=false
    private var sampler:Job?=null

    override fun onCreate() {
        super.onCreate()
        val http = OkHttpClient.Builder().connectionPool(NasMusic.pool).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(35,TimeUnit.SECONDS).connectTimeout(10,TimeUnit.SECONDS).build()
        val transport=DefaultDataSource.Factory(this,OkHttpDataSource.Factory(PlaybackTransport.use(http)))
        val upstream=DataSource.Factory { RelayAudioSource(transport.createDataSource()) }
        val resolver=ResolvingDataSource.Factory(upstream) { spec ->
            try { resolve(spec) }
            catch(e:IOException){throw e}
            catch(_:Exception){throw IOException("无法连接音乐服务")}
        }
        val audio=AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        player=ExoPlayer.Builder(this).setMediaSourceFactory(DefaultMediaSourceFactory(resolver).setLoadErrorHandlingPolicy(PlaybackRetry()))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMsForStreaming(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                500, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS).build())
            .setAudioAttributes(audio,true).setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK).build()
        player.addListener(this)
        val open=Intent(this,MainActivity::class.java).setAction("site.litzs.pulse.OPEN_MUSIC")
        val intent=PendingIntent.getActivity(this,88,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session=MediaSession.Builder(this,player).setSessionActivity(intent)
            .setCallback(object:MediaSession.Callback {
                override fun onConnect(session:MediaSession, controller:MediaSession.ControllerInfo):MediaSession.ConnectionResult {
                    val transport=MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .remove(Player.COMMAND_SET_MEDIA_ITEM).remove(Player.COMMAND_CHANGE_MEDIA_ITEMS).build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailablePlayerCommands(transport).build()
                }
            }).build()
        addSession(session)
        LitzPlayer.service=this
        onHomeNetwork=PlaybackTransport.home(MusicRoutes.wifi(this))
        runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.registerDefaultNetworkCallback(network) }
    }

    private fun resolve(spec:DataSpec):DataSpec {
        require(Part.MUSIC.enabled(this))
        if (spec.uri.scheme=="content") {
            val local=playlist.first {it.document==spec.uri.toString()}
            val copy=PhoneAudio.offline(this,local)
            if(copy.isFile){offlinePlaying.add(local.key);return spec.withUri(Uri.fromFile(copy))}
            offlinePlaying.remove(local.key)
            return spec
        }
        require(spec.uri.scheme=="litz" && spec.uri.host=="station")
        val id=requireNotNull(spec.uri.lastPathSegment)
        if(id.startsWith("nas-")){
            val copy=PhoneAudio.offline(this,playlist.first {it.key==id && it.onNas})
            if(copy.isFile){
                offlinePlaying.add(id);attempts.remove(id)
                return spec.withUri(Uri.fromFile(copy))
            }
            offlinePlaying.remove(id)
        }
        MusicRoutes.ensureNetwork(this)
        if (id.startsWith("nas-")) {
            val song = playlist.first { it.key == id && it.onNas }
            val client=NasAccess.resolve(this,song,overrideRoute?.takeIf {it.first==song.key}?.second)
            attempts[song.key]=client.profile.mode
            // ResolvingDataSource runs here on the loader, never on the main thread.
            runBlocking {client.verifyRecording(song)}
            val request=client.stream(song)
            val body = okio.Buffer()
            requireNotNull(request.body).writeTo(body)
            return spec.buildUpon()
                .setUri(Uri.parse(request.url.toString()))
                .apply {
                    if(client.profile.mode==NasRoute.RELAY && song.pressing.sourceCodec=="FLAC")
                        setCustomData(FlacLead)
                }
                .setHttpMethod(DataSpec.HTTP_METHOD_POST)
                .setHttpBody(body.readByteArray())
                .setHttpRequestHeaders(request.headers.toMap() +
                    ("Content-Type" to "application/x-www-form-urlencoded"))
                .build()
        }
        require(id.matches(Regex("[a-f0-9]{24}")))
        val request=PhoneIdentity.request(PhoneIdentity.EDGE,"/music/preview/"+id)
        return spec.withUri(Uri.parse(request.url.toString()))
            .withRequestHeaders(request.headers.toMap())
    }

    override fun onGetSession(controllerInfo:MediaSession.ControllerInfo):MediaSession? =
        if (controllerInfo.uid==android.os.Process.myUid() || controllerInfo.isTrusted) session else null

    override fun onStartCommand(intent:Intent?, flags:Int, startId:Int):Int {
        super.onStartCommand(intent,flags,startId)
        if (!Part.MUSIC.enabled(this)) { finishPlayback(); return START_NOT_STICKY }
        val desired=LitzPlayer.pending
        if (desired!=null) {
            LitzPlayer.pending=null
            load(desired)
        } else if (playlist.isEmpty()) finishPlayback()
        return START_NOT_STICKY
    }

    private fun media(i:Int):MediaItem {
        val t=playlist[i]
        val uri=if (t.document.startsWith("content://")) Uri.parse(t.document)
            else Uri.Builder().scheme("litz").authority("station").appendPath(t.key).build()
        return MediaItem.Builder().setMediaId(occurrences[i].toString()).setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(t.name)
                .setArtist(t.artist).setAlbumTitle(t.album).build()).build()
    }

    private fun repeat() {
        player.repeatMode=when(mode) {
            QueueMode.ORDERED -> Player.REPEAT_MODE_OFF
            QueueMode.ONE -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_ALL
        }
        player.shuffleModeEnabled=false // PlaybackWindow shuffles the entire library.
        player.setPauseAtEndOfMediaItems(after)
    }
    private fun replaceFrame(i:Int,keep:Boolean,position:Long=0L) {
        val indices=path.around(i)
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
    }
    private inline fun rebuild(block:()->Unit) {
        rebuilding=true
        try {block()} finally {rebuilding=false}
    }
    fun load(d:Deck,autoplay:Boolean=true) {
        if(stopping || d.track==null)return
        meter.stop()
        rebuild {
            transportJob?.cancel();retryJob?.cancel();overrideRoute=null;attempts.clear()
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
            pendingPosition=if(d.track?.onNas==true && d.position>0)
                ResumePoint(d.ids[d.index].toString(),d.position,autoplay) else null
            if(pendingPosition!=null)player.pause()
            replaceFrame(d.index,false,d.position)
            repeat()
            player.prepare()
            if(pendingPosition==null)player.playWhenReady=autoplay
        }
        update()
    }
    fun relabel(d:Deck) {
        if (d.ids!=occurrences || stopping)return
        rebuild {
            playlist=d.songs
            for ((slot,i) in frame.withIndex()) {
                if (slot<player.mediaItemCount)player.replaceMediaItem(slot,media(i))
            }
        }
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
            repeat()
        }
        update()
    }

    fun toggle() {
        transportJob?.cancel()
        retryJob?.cancel()
        val waiting=pendingPosition
        if(waiting!=null) {
            pendingPosition=waiting.copy(autoplay=!waiting.autoplay)
            update()
            return
        }
        if(failure==PlaybackIssue.POSITION) {
            failedPosition=null
            player.seekTo(0L)
        } else if(failedPosition!=null && player.playbackState==Player.STATE_IDLE) {
            // User-initiated retry of a failed transfer must also re-check the offset.
            val attempt=checkNotNull(failedPosition).copy(autoplay=true)
            failedPosition=null
            pendingPosition=attempt
            failure=PlaybackIssue.NONE
            notice=""
            player.pause()
            player.seekTo(attempt.position)
            player.prepare()
            update()
            return
        }
        if (player.playWhenReady && player.playbackState !in listOf(Player.STATE_IDLE,Player.STATE_ENDED)) {
            player.pause()
        } else {
            notice=""
            failure=PlaybackIssue.NONE
            if (player.playbackState==Player.STATE_ENDED) player.seekTo(0L)
            if (player.playbackState==Player.STATE_IDLE) player.prepare()
            player.play()
        }
        update()
    }

    fun seek(ms:Long) {
        if(pendingPosition!=null || failure==PlaybackIssue.POSITION ||
            player.playbackState==Player.STATE_READY && !player.isCurrentMediaItemSeekable)return
        meter.stop()
        player.seekTo(ms.coerceAtLeast(0))
        update()
    }

    fun jump(index:Int) {
        transportJob?.cancel()
        if(index !in playlist.indices)return
        retryJob?.cancel()
        failedPosition=null
        pendingPosition=null
        meter.stop()
        notice=""
        failure=PlaybackIssue.NONE
        rebuild {
            val current=frame.indexOf(index)
            if(current>=0)player.seekToDefaultPosition(current)
            else replaceFrame(index,false)
            if(player.playbackState==Player.STATE_IDLE)player.prepare()
            player.play()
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
        if(stopping || playbackState!=Player.STATE_READY)return
        val point=pendingPosition?:return
        pendingPosition=null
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
        if(stopping)return
        val waiting=pendingPosition
        pendingPosition=null
        val autoplay=waiting?.autoplay?:player.playWhenReady
        val position=waiting?.position?:player.currentPosition.coerceAtLeast(0)
        val http=generateSequence<Throwable>(error){it.cause}
            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        val actual=frame.getOrNull(player.currentMediaItemIndex)?.let {playlist.getOrNull(it)}
        val causes=generateSequence<Throwable>(error){it.cause}.toList()
        val upstream=causes.filterIsInstance<NasError>().firstOrNull()
        val mismatch=causes.any {it is RecordingConflict}
        val tls=causes.any {it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException}
        failure=when {
            tls->PlaybackIssue.OTHER
            causes.any {it is StreamRestricted}->PlaybackIssue.LIMITED
            mismatch->PlaybackIssue.TRACK
            upstream?.hint?.let {it.contains("账号") || it.contains("拒绝") || it.contains("权限") || it.contains("重新选择")}==true->PlaybackIssue.ACCOUNT
            http in setOf(502,503,504) || upstream?.code in setOf(502,503,504) || causes.any {it is java.net.SocketTimeoutException || it is java.net.ConnectException ||
                it is java.net.UnknownHostException || it is java.net.NoRouteToHostException} -> PlaybackIssue.NETWORK
            error.errorCode in setOf(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_DECODING_FAILED) -> PlaybackIssue.OTHER
            actual?.document?.startsWith("content://")==true -> PlaybackIssue.LOCAL
            http==401 || http==403 -> PlaybackIssue.ACCOUNT
            http==404 || http==410 -> PlaybackIssue.TRACK
            error.errorCode==PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode==PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> PlaybackIssue.NETWORK
            else -> PlaybackIssue.OTHER
        }
        notice=if(tls)"无法验证 HTTPS 连接，请检查播放地址与证书"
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
        failedPosition=if(actual?.onNas==true && token!=null && position>0L) ResumePoint(token,position,autoplay) else null
        meter.stop()
        update()
        val last=actual?.let {attempts[it.key]}
        if(actual!=null && last!=null && actual.onNas && overrideRoute?.first!=actual.key &&
            failure==PlaybackIssue.NETWORK && MusicRoutes.preference(this)==RoutePreference.AUTO) {
            val entry=token?:return
            retryJob?.cancel()
            retryJob=scope.launch {
                val linked=withContext(Dispatchers.IO){runCatching {MusicRoutes.paired(this@LitzPlaybackService)}.getOrDefault(false)}
                if(!linked || stopping || player.currentMediaItem?.mediaId!=entry || failure!=PlaybackIssue.NETWORK ||
                    !Part.MUSIC.enabled(this@LitzPlaybackService))return@launch
                if(MusicRoutes.preference(this@LitzPlaybackService)!=RoutePreference.AUTO)return@launch
                overrideRoute=actual.key to last.other
                failure=PlaybackIssue.NONE
                notice=""
                failedPosition=null
                pendingPosition=ResumePoint(entry,position,autoplay && player.playWhenReady || waiting?.autoplay==true)
                player.pause()
                // Recreate the media source so no part of the old connection remains buffered.
                val index=occurrences.indexOfFirst {it.toString()==entry}
                if(index<0){pendingPosition=null;return@launch}
                rebuild {replaceFrame(index,false,position)}
                player.prepare()
                update()
            }
        }
    }
    override fun onPositionDiscontinuity(oldPosition:Player.PositionInfo,newPosition:Player.PositionInfo,reason:Int) {
        meter.stop()
    }

    override fun onEvents(player:Player,events:Player.Events) { update() }

    private fun update() {
        if (stopping || rebuilding || playlist.isEmpty()) return
        val now=SystemClock.elapsedRealtime()
        if (end>0 && now>=end) {
            end=0L
            pendingPosition=pendingPosition?.copy(autoplay=false)
            retryJob?.cancel()
            player.pause()
        }
        val currentEntry=player.currentMediaItem?.mediaId
        if(pendingPosition?.entry!=currentEntry)pendingPosition=null
        if(failedPosition?.entry!=currentEntry)failedPosition=null
        val pos=pendingPosition?.position?:failedPosition?.position?:player.currentPosition.coerceAtLeast(0)
        val index=frame.getOrNull(player.currentMediaItemIndex)?:return
        val track=playlist.getOrNull(index) ?: return
        inspect(track,currentEntry)
        if(heardSong?.key!=track.key){meter.stop();heardSong=track}
        if(path.shouldExtend(frame,player.currentMediaItemIndex))rebuild {replaceFrame(index,true)}
        LitzPlayer.route.value=if(track.onNas)attempts[track.key] else null
        if(player.isPlaying && !track.phoneAudio && !offlinePlaying.contains(track.key) && now-lastNetworkCheck>=2000L){
            lastNetworkCheck=now
            if(MusicRoutes.onlyWifi(this) && !MusicRoutes.wifi(this)) {
                notice="网络已切换，按仅 Wi-Fi 设置暂停"
                failure=PlaybackIssue.LIMITED
                player.pause()
            }
        }
        val duration=player.duration.takeIf { it>0 } ?: track.duration.coerceAtLeast(0)*1000L
        val loading=player.playbackState==Player.STATE_BUFFERING && (player.playWhenReady || pendingPosition?.autoplay==true)
        meter.tick(now,pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),player.isPlaying)
        LitzPlayer.publish(this,Deck(playlist,index,pos,duration,
            player.bufferedPosition.coerceAtLeast(0),player.isPlaying,loading,mode,end,notice,
            player.playbackState==Player.STATE_ENDED,occurrences,after,
            failure==PlaybackIssue.NONE && pendingPosition==null &&
                (player.isCurrentMediaItemSeekable || player.playbackState==Player.STATE_IDLE && duration>0),failure,bookMix,path.shuffled))
        val ticking=player.isPlaying || loading || end>0
        if (ticking && sampler?.isActive!=true) sampler=scope.launch {
            while (isActive) {
                delay(if (player.isPlaying) 500L else 1000L)
                if (Part.MUSIC.enabled(this@LitzPlaybackService)) update() else finishPlayback()
            }
        } else if (!ticking) { sampler?.cancel(); sampler=null }
    }

    fun finishPlayback() {
        if(stopping) return
        stopping=true
        runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(network) }
        scope.cancel()
        meter.stop()
        val state=LitzPlayer.state.value
        LitzPlayer.publish(this,state.copy(playing=false,loading=false,stopAt=0,stopAfter=false),true)
        if (LitzPlayer.service===this){ LitzPlayer.service=null;LitzPlayer.route.value=null;LitzPlayer.format.value=null;SongLyrics.embedded.value=null }
        player.stop()
        stopSelf()
    }

    override fun onDestroy() {
        if(!stopping) finishPlayback()
        player.removeListener(this)
        session.release()
        player.release()
        super.onDestroy()
    }
}
