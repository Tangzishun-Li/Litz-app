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

internal enum class QueueMode(val label: String) {
    ORDERED("顺序"), ALL("列表循环"), ONE("单曲循环"), RANDOM("随机")
}

internal data class Deck(
    val songs: List<Track> = emptyList(), val index: Int = 0, val position: Long = 0,
    val duration: Long = 0, val buffered: Long = 0, val playing: Boolean = false,
    val loading: Boolean = false, val mode: QueueMode = QueueMode.ORDERED,
    val stopAt: Long = 0, val error: String = "", val ended: Boolean = false,
) {
    val track get() = songs.getOrNull(index)
    fun withNext(t: Track): List<Track> {
        val selected = track ?: return listOf(t)
        if (selected.key == t.key) return songs
        val list = songs.filterNot { it.key == t.key }.toMutableList()
        list.add(list.indexOf(selected) + 1,t)
        return list
    }
}

/** Keep the unsigned IDs and labels only. Every open and every range seek gets
 * a fresh short-lived proof on the media loader thread, never in a playlist URI. */
internal object LitzPlayer {
    private val updates = MutableStateFlow(Deck())
    val state = updates.asStateFlow()
    @Volatile internal var service: LitzPlaybackService? = null
    internal var pending: Deck? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = kotlinx.coroutines.channels.Channel<Pair<Context, Deck>>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var loaded = false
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
        deck.songs.forEach { t ->
            tracks.put(JSONObject().put("key",t.key).put("name",t.name.take(240))
                .put("artist",t.artist.take(200)).put("album",t.album.take(160))
                .put("source",t.source.take(50)).put("duration",t.duration)
                .put("kind","song").put("cover",t.cover.take(800)).put("document",t.document)
                .put("nasCover",t.nasCover))
        }
        return JSONObject().put("items",tracks).put("mode",deck.mode.name)
            .put("index",deck.index).put("position",if (deck.ended) 0L else deck.position)
            .put("durationMs", deck.duration)
    }

    internal fun readQueue(j: JSONObject): Deck {
        val items = j.getJSONArray("items")
        require(items.length() in 1..1000)
        val songs = Track.parse(j).mapIndexed { i,t ->
            t.copy(document = items.getJSONObject(i).optString("document"),
                nasCover = items.getJSONObject(i).optString("nasCover"))
        }
        val selected = j.getInt("index").coerceIn(songs.indices)
        val duration = j.optLong("durationMs").takeIf { it > 0 }
            ?: songs[selected].duration.coerceAtLeast(0) * 1000L
        val position = j.optLong("position").coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        return Deck(songs,selected,position,duration, mode=QueueMode.valueOf(j.getString("mode")))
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
        val saved=withContext(Dispatchers.IO) {
            runCatching { readQueue(JSONObject(queue(c).readFully().toString(Charsets.UTF_8))) }.getOrNull()
        }
        if (!loaded && saved!=null && Part.MUSIC.enabled(c)) updates.value=saved
        loaded=true
    }

    internal fun publish(c:Context,deck:Deck,force:Boolean=false) {
        val old=updates.value
        updates.value=deck
        loaded=true
        val time=SystemClock.elapsedRealtime()
        if(force || old.index!=deck.index || old.songs!==deck.songs ||
            old.playing!=deck.playing || old.mode!=deck.mode || time-lastSave>=15_000) {
            lastSave=time
            writes.trySend(c.applicationContext to deck)
        }
    }

    fun play(c:Context, choices:List<Track>, start:Track?=null, offset:Long=0) {
        if (!Part.MUSIC.enabled(c)) return
        val items=choices.filter { it.song }.distinctBy { it.key }.take(1000)
        if (items.isEmpty()) return
        val position=items.indexOfFirst { it.key==start?.key }.coerceAtLeast(0)
        val duration = state.value.takeIf { it.track?.key == items[position].key && it.duration > 0 }?.duration
            ?: items[position].duration.coerceAtLeast(0) * 1000L
        val deck=Deck(items,position,offset.coerceAtLeast(0),duration=duration,mode=state.value.mode,
            stopAt=state.value.stopAt,loading=true)
        val active=service
        if (active!=null) { active.load(deck); return }
        pending=deck
        publish(c,deck)
        try {
            c.startService(Intent(c,LitzPlaybackService::class.java).setAction("site.litzs.pulse.PLAY"))
        } catch (_:Exception) {
            pending=null
            publish(c,deck.copy(loading=false,error="请在前台点播放重试"))
        }
    }

    fun toggle(c:Context) {
        val d=updates.value
        if (service==null) play(c,d.songs,d.track,if (d.ended) 0 else d.position)
        else service?.toggle()
    }

    fun next(c:Context,by:Int) {
        val d=state.value
        if (d.songs.isEmpty()) return
        service?.skip(by) ?: play(c,d.songs,d.songs[Math.floorMod(d.index+by,d.songs.size)])
    }

    fun go(c:Context,index:Int) {
        val d=state.value
        val item=d.songs.getOrNull(index) ?: return
        service?.jump(index) ?: play(c,d.songs,item)
    }

    fun queueNext(c:Context,t:Track) {
        if(!Part.MUSIC.enabled(c)) return
        val d=state.value
        if (d.track==null) { play(c,listOf(t));return }
        val songs=d.withNext(t)
        if(songs.size>1000) return
        val next=d.copy(songs=songs,index=songs.indexOfFirst { it.key==d.track?.key })
        service?.replace(next) ?: editPaused(c,next)
    }

    fun remove(c:Context,index:Int) {
        val d=state.value
        if (index !in d.songs.indices) return
        if (d.songs.size==1) { stop(c,true);return }
        val songs=d.songs.toMutableList().apply { removeAt(index) }
        val next=songs.indexOfFirst { it.key==d.track?.key }.takeIf { it>=0 } ?: index.coerceAtMost(songs.lastIndex)
        val updated = if (index == d.index) d.copy(songs=songs,index=next,position=0,buffered=0,
            duration = songs[next].duration.coerceAtLeast(0) * 1000L, ended=false,error="")
            else d.copy(songs=songs,index=next)
        service?.replace(updated) ?: editPaused(c,updated)
    }

    fun changeMode(c:Context) {
        val d=state.value
        val mode=QueueMode.entries[(d.mode.ordinal+1)%QueueMode.entries.size]
        service?.mode(mode) ?: editPaused(c,d.copy(mode=mode))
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

    fun stop(c:Context,forget:Boolean=false) {
        pending=null
        service?.finishPlayback()
        c.stopService(Intent(c,LitzPlaybackService::class.java))
        if (forget) publish(c,Deck(),true)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class LitzPlaybackService : MediaSessionService(), Player.Listener {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val meter=ListeningMeter { ms -> ActivityTime.heard(applicationContext,ms) }
    @Volatile private var playlist=emptyList<Track>()
    private var mode=QueueMode.ORDERED
    private var end=0L
    private var notice=""
    private var stopping=false
    private var sampler:Job?=null

    override fun onCreate() {
        super.onCreate()
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(35,TimeUnit.SECONDS).connectTimeout(10,TimeUnit.SECONDS).build()
        val upstream=DefaultDataSource.Factory(this,OkHttpDataSource.Factory(http))
        val resolver=ResolvingDataSource.Factory(upstream) { spec ->
            try { resolve(spec) } catch (_:Exception) { throw IOException("无法连接音乐服务") }
        }
        val audio=AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        player=ExoPlayer.Builder(this).setMediaSourceFactory(DefaultMediaSourceFactory(resolver))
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
    }

    private fun resolve(spec:DataSpec):DataSpec {
        require(Part.MUSIC.enabled(this))
        if (spec.uri.scheme=="content") {
            require(playlist.any { it.document == spec.uri.toString() })
            return spec
        }
        require(spec.uri.scheme=="litz" && spec.uri.host=="station")
        val id=requireNotNull(spec.uri.lastPathSegment)
        if (id.startsWith("nas-")) {
            val song = playlist.first { it.key == id && it.onNas }
            val request = NasAccess.resolve(this,song).stream(song)
            val body = okio.Buffer()
            requireNotNull(request.body).writeTo(body)
            return spec.buildUpon()
                .setUri(Uri.parse(request.url.toString()))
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

    private fun media(t:Track):MediaItem {
        val uri=if (t.document.startsWith("content://")) Uri.parse(t.document)
            else Uri.Builder().scheme("litz").authority("station").appendPath(t.key).build()
        return MediaItem.Builder().setMediaId(t.key).setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(t.name)
                .setArtist(t.artist).setAlbumTitle(t.album).build()).build()
    }

    fun load(d:Deck) {
        if(stopping) return
        meter.stop()
        playlist=d.songs
        end=d.stopAt
        notice=""
        player.setMediaItems(playlist.map(::media),d.index,d.position)
        mode(d.mode)
        player.prepare()
        player.play()
        update()
    }

    fun replace(d:Deck) {
        val current=player.currentMediaItem?.mediaId
        if (d.track?.key!=current) {
            val keep=player.playWhenReady
            load(d)
            if(!keep) player.pause()
            return
        }
        playlist=d.songs
        val before=player.currentMediaItemIndex
        player.removeMediaItems(before+1,player.mediaItemCount)
        player.removeMediaItems(0,before)
        if (d.index>0) player.addMediaItems(0,playlist.take(d.index).map(::media))
        player.addMediaItems(playlist.drop(d.index+1).map(::media))
        update()
    }

    fun mode(to:QueueMode) {
        mode=to
        player.repeatMode=when(to) {
            QueueMode.ORDERED -> Player.REPEAT_MODE_OFF
            QueueMode.ONE -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_ALL
        }
        player.shuffleModeEnabled=to==QueueMode.RANDOM
        update()
    }

    fun toggle() {
        if (player.playWhenReady && player.playbackState !in listOf(Player.STATE_IDLE,Player.STATE_ENDED)) {
            player.pause()
        } else {
            notice=""
            if (player.playbackState==Player.STATE_ENDED) player.seekTo(0L)
            if (player.playbackState==Player.STATE_IDLE) player.prepare()
            player.play()
        }
        update()
    }

    fun seek(ms:Long) {
        meter.stop()
        player.seekTo(ms.coerceAtLeast(0))
        update()
    }

    fun jump(index:Int) {
        if (index !in playlist.indices) return
        meter.stop()
        notice=""
        player.seekToDefaultPosition(index)
        if(player.playbackState==Player.STATE_IDLE) player.prepare()
        player.play()
        update()
    }

    fun skip(by:Int) {
        if(playlist.isEmpty()) return
        val next=if (by<0) player.previousMediaItemIndex else player.nextMediaItemIndex
        jump(if (next==C.INDEX_UNSET) Math.floorMod(player.currentMediaItemIndex+by,playlist.size) else next)
    }

    fun sleep(minutes:Int) {
        end=if (minutes in 1..240) SystemClock.elapsedRealtime()+minutes*60_000L else 0L
        update()
    }

    override fun onPlayerError(error:PlaybackException) {
        notice="暂时无法播放，可重试、切歌或换源"
        meter.stop()
        update()
    }

    override fun onPositionDiscontinuity(oldPosition:Player.PositionInfo,newPosition:Player.PositionInfo,reason:Int) {
        meter.stop()
    }

    override fun onEvents(player:Player,events:Player.Events) { update() }

    private fun update() {
        if (stopping || playlist.isEmpty()) return
        val now=SystemClock.elapsedRealtime()
        if (end>0 && now>=end) { end=0L; player.pause() }
        val pos=player.currentPosition.coerceAtLeast(0)
        val track=playlist.getOrNull(player.currentMediaItemIndex) ?: return
        val duration=player.duration.takeIf { it>0 } ?: track.duration.coerceAtLeast(0)*1000L
        val loading=player.playbackState==Player.STATE_BUFFERING && player.playWhenReady
        meter.tick(now,pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),player.isPlaying)
        LitzPlayer.publish(this,Deck(playlist,player.currentMediaItemIndex,pos,duration,
            player.bufferedPosition.coerceAtLeast(0),player.isPlaying,loading,mode,end,notice,
            player.playbackState==Player.STATE_ENDED))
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
        scope.cancel()
        meter.stop()
        val state=LitzPlayer.state.value
        LitzPlayer.publish(this,state.copy(playing=false,loading=false,stopAt=0),true)
        if (LitzPlayer.service===this) LitzPlayer.service=null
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
