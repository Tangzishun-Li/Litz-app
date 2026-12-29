package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

class AlbumCard: RecordCard()
class LyricCard: RecordCard()

open class RecordCard: AppWidgetProvider() {
    override fun onUpdate(context:Context,manager:AppWidgetManager,ids:IntArray) {
        val pending=goAsync()
        val app=context.applicationContext
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                if(Part.MUSIC.enabled(app)) LitzPlayer.restore(app)
                RecordCards.refresh(app)
                WidgetListChanges.invalidate()
            } finally {pending?.finish()}
        }
    }
    override fun onAppWidgetOptionsChanged(c:Context,m:AppWidgetManager,id:Int,b:Bundle) = RecordCards.redrawCached(c)
    override fun onDeleted(c:Context,ids:IntArray) {
        ids.forEach {MusicRoutes.prefs(c).edit().remove("hide-record-$it").apply()}
        RecordCards.redrawCached(c)
        WidgetListChanges.invalidate()
    }
    override fun onDisabled(context:Context)=RecordCards.redrawCached(context)
}

internal enum class RecordStyle(val label:String,val component:Class<out RecordCard>,val layout:Int) {
    ALBUM("唱片封面", AlbumCard::class.java,R.layout.card_sleeve),
    LYRICS("同步歌词",LyricCard::class.java,R.layout.card_words);
    fun ids(c:Context)=AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c,component))
    fun pin(c:Context):Boolean {
        val manager=AppWidgetManager.getInstance(c)
        return manager.isRequestPinAppWidgetSupported && manager.requestPinAppWidget(ComponentName(c,component),null,null)
    }
}

internal data class RecordCardPlan(
    val compact: Boolean,
    val showSub: Boolean,
    val showBadge: Boolean,
    val showPrevious: Boolean,
    val showDetail: Boolean,
    val titleMaxLines: Int,
    val titleSizeSp: Float,
    val subSizeSp: Float,
    val badgeSizeSp: Float,
    val detailSizeSp: Float,
)

/** Reserve the complete transport row before fitting either style's text. */
internal fun recordCardPlan(
    style: RecordStyle,
    widthDp: Int,
    heightDp: Int,
    fontScale: Float,
    detail: Boolean = false,
): RecordCardPlan {
    if (style == RecordStyle.ALBUM) return sleevePlan(widthDp, heightDp, fontScale, detail)
    val scale = fontScale.coerceIn(1f, 2f)
    val textBudget = heightDp - 58f
    val showSub = textBudget >= 20f
    val titleMaxLines = if (textBudget >= 72f) 2 else 1
    val showDetail = detail && textBudget >= 72f
    val baseTitle = 19f
    val baseSub = 14f
    val baseBadge = 12f
    val baseDetail = 11f
    val baseRows = baseTitle * titleMaxLines + baseSub
    val needed = (baseRows + if (showDetail) baseDetail else 0f) * 1.48f
    val safeBudget = (textBudget - 1.5f).coerceAtLeast(12f)
    val fit = (safeBudget / (needed * scale)).coerceIn(.45f, 1f)
    return RecordCardPlan(
        compact = widthDp < 236,
        showSub = showSub,
        showBadge = true,
        showPrevious = true,
        showDetail = showDetail,
        titleMaxLines = titleMaxLines,
        titleSizeSp = baseTitle * fit,
        subSizeSp = baseSub * fit,
        badgeSizeSp = baseBadge * fit,
        detailSizeSp = baseDetail * fit,
    )
}

internal fun recordDetail(c: Context, id: Int): Boolean =
    id > 0 && MusicRoutes.prefs(c).getBoolean("detail-record-$id", false)

/** Projection additive to the lyrics/record style; absent key keeps the original card. */
internal fun recordDetailText(
    style: RecordStyle,
    song: Track?,
    deck: Deck,
    masked: Boolean,
    enabled: Boolean,
): String {
    if (!enabled || song == null || masked) return ""
    return if (style == RecordStyle.LYRICS)
        listOf(song.artist.ifBlank { song.provider }, song.album)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" · ")
            .take(60)
    else {
        val next = deck.songs.getOrNull(deck.index + 1)?.name?.takeIf { it.isNotBlank() }
        when {
            next != null -> "下一首 · ${next.take(28)}"
            deck.songs.isNotEmpty() ->
                "队列末尾 · ${(deck.index + 1).coerceIn(1, deck.songs.size)} / ${deck.songs.size}"
            else -> "LP · 第 ${(deck.index + 1).coerceAtLeast(1)} 首"
        }
    }
}

internal object RecordCards {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var watcher:Job?=null
    private val generation=java.util.concurrent.atomic.AtomicLong()
    private val albumVisible = MutableStateFlow(false)
    private class CoverIdentity(val track: Track) {
        private val profile = NasAccess.changes.value
        private val binding = ServiceProfile.bindingRevision.value
        private val version = PhoneAudio.cacheVersion.value
        fun current() = track == LitzPlayer.state.value.track && profile == NasAccess.changes.value &&
            binding == ServiceProfile.bindingRevision.value && version == PhoneAudio.cacheVersion.value
    }
    private class Cover(val identity: CoverIdentity, val bitmap: Bitmap)
    private data class Cache(val track:Track?,val art:Cover?,val lines:List<LyricLine>)
    private val cacheLock=Any()
    @Volatile private var cache=Cache(null,null,emptyList())
    private fun cacheSnapshot():Cache=synchronized(cacheLock){cache}
    private fun cacheUpdate(value:Cache){synchronized(cacheLock){cache=value}}
    private data class Source(val t:Track?,val active:Boolean,val embedded:String?,val revision:Long,val profile:Long)
    private data class Line(
        val id: Long?, val playing: Boolean, val loading: Boolean, val status: String,
        val position: Int, val count: Int, val next: String?,
        val index: Int, val art: Cover?, val words: List<LyricLine>,
    )
    private data class Frame(val deck:Deck,val art:Cover?,val lines:List<LyricLine>,val visible:Boolean=true)
    fun hidden(c:Context,id:Int)=MusicRoutes.prefs(c).getBoolean("hide-song",false) ||
        MusicRoutes.prefs(c).getBoolean("hide-record-$id",false)

    internal fun setRecordDetail(c: Context, id: Int, detail: Boolean) {
        if (id <= 0) return
        MusicRoutes.prefs(c).edit().putBoolean("detail-record-$id", detail).apply()
        redrawCached(c)
    }

    @Synchronized fun ensure(c:Context) {
        if(watcher==null)refresh(c)
    }
    internal fun refreshCount():Long=generation.get()

    @Synchronized private fun updateVisibility(
        app: Context, widgets: List<Pair<Int, RecordStyle>>, token: Long,
    ): Boolean {
        if (token != generation.get()) return false
        albumVisible.value = Part.MUSIC.enabled(app) &&
            widgets.any { it.second == RecordStyle.ALBUM && !hidden(app, it.first) }
        return albumVisible.value
    }

    private suspend fun loadCover(track: Track, app: Context, file: suspend () -> File?): Cover? {
        val identity = CoverIdentity(track)
        fun current() = albumVisible.value && Part.MUSIC.enabled(app) && identity.current()
        return try {
            if (!current()) return null
            val cached = file() ?: return null
            currentCoroutineContext().ensureActive()
            if (!current()) return null
            val image = thumbnail(cached)?.let { albumSleeve(app, it) } ?: return null
            currentCoroutineContext().ensureActive()
            if (current()) Cover(identity, image) else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // Serialize publishing with privacy redraws. A background frame composed before a
    // hide action must never replace the redacted frame after that action returns.
    @Synchronized private fun updateCard(
        app: Context, manager: AppWidgetManager, id: Int, style: RecordStyle,
        frame: Frame, index: Int, token: Long,
    ) {
        if (token != generation.get() ||
            Part.MUSIC.enabled(app) && frame.deck.track != LitzPlayer.state.value.track) return
        val view = sizedLayouts(app, manager.getAppWidgetOptions(id)) { size, _ ->
            panel(
                app, style, id, size.width.roundToInt().coerceAtLeast(1),
                frame.deck, frame.lines, index, size.height.roundToInt().coerceAtLeast(1),
            ) { frame.art?.takeIf { it.identity.current() && it.identity.track == frame.deck.track }?.bitmap }
        }
        manager.updateAppWidget(id, view)
    }

    /** Unhiding can request a disk cache lookup from the current session. No network or new watcher. */
    @Synchronized fun redrawCached(c:Context) {
        val app=c.applicationContext
        val manager=AppWidgetManager.getInstance(app)
        val widgets=runCatching {RecordStyle.entries.flatMap {style->style.ids(app).map {it to style} }}.getOrNull().orEmpty()
        updateVisibility(app, widgets, generation.get())
        if(widgets.isEmpty())return
        val enabled=Part.MUSIC.enabled(app)
        val deck=if(enabled)LitzPlayer.state.value else Deck()
        val saved=cacheSnapshot().takeIf {enabled && it.track==deck.track}
        val lines=saved?.lines.orEmpty()
        val art=saved?.art
        val index=if(lines.isEmpty())-1 else {
            val offset=deck.track?.key?.let {SongLyrics.prefs(app).getInt(it,0)} ?: 0
            LyricTimeline.index(lines,(deck.position+offset).coerceIn(-1,Int.MAX_VALUE.toLong()).toInt())
        }
        val frame = Frame(deck, art, lines)
        for((id,style) in widgets) {
            runCatching { updateCard(app, manager, id, style, frame, index, generation.get()) }
        }
    }
    /** Widget-triggered changes include binding, resize and privacy. Position updates
     * arrive only through the existing session. No alarm, timer or polling job. */
    @Synchronized fun refresh(c:Context) {
        val app=c.applicationContext
        val token=generation.incrementAndGet()
        watcher?.cancel()
        watcher=scope.launch {
            val manager=AppWidgetManager.getInstance(app)
            val widgets=runCatching {RecordStyle.entries.flatMap {style->style.ids(app).map {it to style} }}.getOrNull().orEmpty()
            if(widgets.isEmpty())return@launch
            fun render(d:Deck,lines:List<LyricLine>,i:Int,art:Cover?,lyricsOnly:Boolean=false) {
                val frame = Frame(d, art, lines)
                for ((id,style) in widgets) {
                    if(token!=generation.get())return
                    if(lyricsOnly && style!=RecordStyle.LYRICS)continue
                    runCatching { updateCard(app, manager, id, style, frame, i, token) }
                }
            }
            if(!Part.MUSIC.enabled(app)) {
                cacheUpdate(Cache(null,null,emptyList()))
                render(Deck(),emptyList(),-1,null)
                return@launch
            }
            val needsWords=widgets.any {it.second==RecordStyle.LYRICS && !hidden(app,it.first)}
            val session=LitzPlayer.state.map {it.track to (it.playing || it.loading)}.distinctUntilChanged()
            combine(session,SongLyrics.embedded,SongLyrics.revision,NasAccess.changes) {
                now,inside,rev,profile -> Source(now.first,now.second,inside?.takeIf { it.first==now.first?.key }?.second,rev,profile)
            }.distinctUntilChanged().collectLatest { source ->
                val track=source.t
                if(track==null) {
                    cacheUpdate(Cache(null,null,emptyList()))
                    render(LitzPlayer.state.value,emptyList(),-1,null)
                    return@collectLatest
                }
                coroutineScope {
                    val art=MutableStateFlow<Cover?>(null)
                    val words=MutableStateFlow(emptyList<LyricLine>())
                    val needsAlbum = updateVisibility(app, widgets, token)
                    if(needsAlbum)launch {
                        loadCover(track, app) {
                            if(source.active)PhoneAudio.playingArt(app,track) else PhoneAudio.artwork(app,track)
                        }?.let { art.value = it }
                    }
                    if(needsWords)launch {
                        try {
                            val page=SongLyrics.page(app,track,allowNetwork=source.active)
                            val preferred=SongLyrics.preferred(app,track,page.versions)
                            words.value=page.versions.getOrNull(preferred)?.lines.orEmpty()
                        } catch(e:CancellationException){throw e} catch(_:Exception){ }
                    }
                    var last:Line?=null
                    var wasVisible = needsAlbum
                    combine(LitzPlayer.state,art,words,albumVisible,::Frame).collect { (deck,cover,lines,visible)->
                        if(deck.track!=track || source.profile != NasAccess.changes.value)return@collect
                        val revealed = visible && !wasVisible
                        wasVisible = visible
                        // Keep this inside the existing IO collector. A visibility change
                        // must not restart the normal artwork or lyrics fetch paths above.
                        if (revealed && cover?.identity?.current() != true) {
                            val saved = loadCover(track, app) { PhoneAudio.cachedArtwork(app, track) }
                            if (LitzPlayer.state.value.track != track || token != generation.get()) return@collect
                            if (saved != null) {
                                art.compareAndSet(cover, saved)
                                return@collect
                            }
                        }
                        val offset=SongLyrics.prefs(app).getInt(track.key,0)
                        val current=LyricTimeline.index(lines,(deck.position+offset).coerceIn(-1,Int.MAX_VALUE.toLong()).toInt())
                        val updated = Line(
                            deck.currentId, deck.playing, deck.loading, deck.error,
                            deck.index, deck.songs.size, deck.songs.getOrNull(deck.index + 1)?.name,
                            current, cover, lines,
                        )
                        val old=last
                        if(old!=updated) {
                            cacheUpdate(Cache(track,cover,lines))
                            render(deck,lines,current,cover,old!=null && old.copy(index=current,words=lines)==updated)
                            last=updated
                        }
                    }
                }
            }
        }
    }

    private fun thumbnail(f:File):Bitmap? {
        if (f.length() !in 1L..(6L shl 20)) return null
        val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(f.path,opts)
        val edge=maxOf(opts.outWidth,opts.outHeight)
        if(edge !in 1..8000)return null
        opts.inJustDecodeBounds=false
        opts.inSampleSize = 1
        while (edge > SLEEVE_MAX_EDGE * opts.inSampleSize) opts.inSampleSize *= 2
        return BitmapFactory.decodeFile(f.path,opts)
    }

    /** Synthetic gallery and standalone views supply the original, unframed cover. */
    internal fun content(c:Context,style:RecordStyle,id:Int,width:Int,deck:Deck,lines:List<LyricLine>,
                         index:Int,art:Bitmap?,height:Int=150):RemoteViews =
        panel(c,style,id,width,deck,lines,index,height) { art?.let { albumSleeve(c, it) } }

    private fun panel(c:Context,style:RecordStyle,id:Int,width:Int,deck:Deck,lines:List<LyricLine>,
                      index:Int,height:Int,cover:()->Bitmap?):RemoteViews {
        val enabled=Part.MUSIC.enabled(c)
        val song=deck.track.takeIf { enabled }
        val masked=hidden(c,id)
        val active=enabled && (deck.playing || deck.loading)
        val lyrics=style==RecordStyle.LYRICS
        val command=if(enabled)Destination.MUSIC else Destination.SETTINGS
        val open=PendingIntent.getActivity(c,if(enabled)317 else 318,
            Intent(c,MainActivity::class.java).setAction(command.action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title=when {
            !enabled -> "音乐已关闭"
            song==null || masked -> style.label
            lyrics -> lines.getOrNull(index)?.text?.substringBefore('\n') ?: song.name
            else -> song.name.ifBlank { style.label }
        }
        val sub=when {
            !enabled -> "前往设置"
            song==null -> "从音乐库选一首歌"
            masked -> if(active)"正在播放" else "已暂停"
            deck.error.isNotBlank() -> "播放中断，点按重试"
            lyrics -> lines.getOrNull(index+1)?.text?.substringBefore('\n') ?: song.artist.ifBlank {song.provider}
            deck.loading -> "正在缓冲"
            else -> listOf(song.artist,song.album).filter(String::isNotBlank).distinct()
                .joinToString(" · ").ifEmpty {song.provider}
        }
        val detail=recordDetail(c,id)
        val detailText=recordDetailText(style,song,deck,masked,enabled)
        val plan=recordCardPlan(style,width,height,c.resources.configuration.fontScale,
            detail && (lyrics || detailText.isNotBlank()))
        val layout=if(style==RecordStyle.ALBUM && plan.compact) R.layout.card_sleeve_compact else style.layout
        return RemoteViews(c.packageName,layout).apply {
            setOnClickPendingIntent(R.id.playback_panel,open)
            setTextViewText(R.id.playback_title,title.take(180))
            applyRecordType(plan)
            setTextViewText(R.id.playback_sub,sub.take(180))
            setTextViewText(R.id.music_badge,when {
                masked || song==null -> "LITZ"
                lyrics -> if(index>=0) song.name else "LITZ  /  随身听"
                else -> sleeveBadge(plan,deck.index+1,deck.songs.size)
            })
            setTextViewText(R.id.record_extra,detailText.take(60))
            setViewVisibility(R.id.record_extra,
                if(plan.showDetail && detailText.isNotEmpty())View.VISIBLE else View.GONE)
            // Budget content after reserving the transport row. Keep the primary
            // text and controls usable when a launcher shrinks the card or fonts grow.
            setViewVisibility(R.id.playback_sub,if(plan.showSub)View.VISIBLE else View.GONE)
            setViewVisibility(R.id.music_badge,if(plan.showBadge)View.VISIBLE else View.GONE)
            setViewVisibility(R.id.playback_prev,if(plan.showPrevious)View.VISIBLE else View.GONE)
            if (!lyrics) {
                val image = if (!masked && song != null) cover() else null
                if (image != null) setImageViewBitmap(R.id.album_window, image)
                else setImageViewResource(R.id.album_window, R.drawable.sleeve_art)
                val fallback = if (!enabled) "打开设置" else "打开音乐库"
                setContentDescription(R.id.playback_prev, if (song == null) fallback else c.getString(R.string.player_prev))
                setContentDescription(R.id.playback_next, if (song == null) fallback else c.getString(R.string.player_next))
                setContentDescription(R.id.playback_toggle, when {
                    song == null -> fallback
                    masked -> "播放或暂停"
                    active -> "暂停"
                    else -> "继续播放"
                })
            } else {
                setContentDescription(R.id.playback_toggle,if(active)"暂停" else if(song==null)"打开音乐库" else "继续播放")
            }
            setImageViewResource(R.id.playback_toggle,if(active)R.drawable.transport_pause else R.drawable.transport_play)
            PlaybackCard.bind(c,this,song==null,open)
        }
    }
}

internal fun RemoteViews.applyRecordType(plan: RecordCardPlan) {
    setTextViewTextSize(R.id.playback_title, TypedValue.COMPLEX_UNIT_SP, plan.titleSizeSp)
    setInt(R.id.playback_title, "setMaxLines", plan.titleMaxLines)
    setTextViewTextSize(R.id.playback_sub, TypedValue.COMPLEX_UNIT_SP, plan.subSizeSp)
    setTextViewTextSize(R.id.music_badge, TypedValue.COMPLEX_UNIT_SP, plan.badgeSizeSp)
    setTextViewTextSize(R.id.record_extra, TypedValue.COMPLEX_UNIT_SP, plan.detailSizeSp)
}
