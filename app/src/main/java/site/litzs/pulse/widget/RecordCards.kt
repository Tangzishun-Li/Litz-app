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

/**
 * Keep the original card hierarchy at every legal 4x2 size: artwork, title, sub,
 * badge and all visible keys. Font growth is absorbed by fitting the text column,
 * not by deleting artist/song/previous. Narrow artwork cards use a vertical
 * cover + text / full-width transport reflow so all three 48dp keys stay usable.
 */
internal fun recordCardPlan(
    style: RecordStyle,
    widthDp: Int,
    heightDp: Int,
    fontScale: Float,
    detail: Boolean = false,
): RecordCardPlan {
    val scale = fontScale.coerceIn(1f, 2f)
    val lyrics = style == RecordStyle.LYRICS
    // Reserve the 48dp transport row (and lyric card vertical padding) before text.
    val textBudget = heightDp - if (lyrics) 58f else 48f
    val showSub = textBudget >= 20f
    val titleMaxLines = if (lyrics) (if (textBudget >= 72f) 2 else 1) else 1
    val showDetail = detail && textBudget >= 72f
    val baseTitle = if (lyrics) 19f else 18f
    val baseSub = if (lyrics) 14f else 12f
    val baseBadge = if (lyrics) 12f else 11f
    val baseDetail = if (lyrics) 11f else 10f
    val baseRows =
        if (lyrics) baseTitle * titleMaxLines + baseSub
        else baseTitle + baseSub + baseBadge
    val needed = (baseRows + if (showDetail) baseDetail else 0f) * 1.48f
    val safeBudget = (textBudget - 1.5f).coerceAtLeast(12f)
    val fit = (safeBudget / (needed * scale)).coerceIn(.45f, 1f)
    return RecordCardPlan(
        compact = if (lyrics) widthDp < 236 else widthDp < 308,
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
    private data class Cache(val trackKey:String?,val art:Bitmap?,val lines:List<LyricLine>)
    private val cacheLock=Any()
    @Volatile private var cache=Cache(null,null,emptyList())
    private fun cacheSnapshot():Cache=synchronized(cacheLock){cache}
    private fun cacheUpdate(value:Cache){synchronized(cacheLock){cache=value}}
    private data class Source(val t:Track?,val active:Boolean,val embedded:String?,val revision:Long,val profile:Long)
    private data class Line(val id:Long?,val action:Boolean,val index:Int,val status:String,val art:Bitmap?,val words:List<LyricLine>)
    private data class Frame(val deck:Deck,val art:Bitmap?,val lines:List<LyricLine>)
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
    /** Resize/privacy/transport redraws only reuse the last rendered session cache; no network path. */
    @Synchronized fun redrawCached(c:Context) {
        val app=c.applicationContext
        val manager=AppWidgetManager.getInstance(app)
        val widgets=runCatching {RecordStyle.entries.flatMap {style->style.ids(app).map {it to style} }}.getOrNull().orEmpty()
        if(widgets.isEmpty())return
        val enabled=Part.MUSIC.enabled(app)
        val deck=if(enabled)LitzPlayer.state.value else Deck()
        val saved=cacheSnapshot().takeIf {enabled && it.trackKey==deck.track?.key}
        val lines=saved?.lines.orEmpty()
        val art=saved?.art
        val index=if(lines.isEmpty())-1 else {
            val offset=deck.track?.key?.let {SongLyrics.prefs(app).getInt(it,0)} ?: 0
            LyricTimeline.index(lines,(deck.position+offset).coerceIn(-1,Int.MAX_VALUE.toLong()).toInt())
        }
        for((id,style) in widgets) {
            runCatching {
                val view=sizedLayouts(app,manager.getAppWidgetOptions(id)) { size,_ ->
                    content(app,style,id,size.width.roundToInt().coerceAtLeast(1),deck,lines,index,art,size.height.roundToInt().coerceAtLeast(1))
                }
                manager.updateAppWidget(id,view)
            }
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
            fun render(d:Deck,lines:List<LyricLine>,i:Int,art:Bitmap?,lyricsOnly:Boolean=false) {
                for ((id,style) in widgets) {
                    if(token!=generation.get())return
                    if(lyricsOnly && style!=RecordStyle.LYRICS)continue
                    runCatching {
                        val view=sizedLayouts(app,manager.getAppWidgetOptions(id)) { size,_ ->
                            content(
                                app,style,id,
                                size.width.roundToInt().coerceAtLeast(1),
                                d,lines,i,art,
                                size.height.roundToInt().coerceAtLeast(1),
                            )
                        }
                        if(token==generation.get())manager.updateAppWidget(id,view)
                    }
                }
            }
            if(!Part.MUSIC.enabled(app)) {
                cacheUpdate(Cache(null,null,emptyList()))
                render(Deck(),emptyList(),-1,null)
                return@launch
            }
            val needsWords=widgets.any {it.second==RecordStyle.LYRICS && !hidden(app,it.first)}
            val needsAlbum=widgets.any {it.second==RecordStyle.ALBUM && !hidden(app,it.first)}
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
                    val art=MutableStateFlow<Bitmap?>(null)
                    val words=MutableStateFlow(emptyList<LyricLine>())
                    if(needsAlbum)launch {
                        try {
                            val file=if(source.active)PhoneAudio.playingArt(app,track) else PhoneAudio.artwork(app,track)
                            ensureActive()
                            art.value=file?.let(::thumbnail)
                        } catch(e:CancellationException){throw e} catch(_:Exception){ }
                    }
                    if(needsWords)launch {
                        try {
                            val page=SongLyrics.page(app,track,allowNetwork=source.active)
                            val preferred=SongLyrics.preferred(app,track,page.versions)
                            words.value=page.versions.getOrNull(preferred)?.lines.orEmpty()
                        } catch(e:CancellationException){throw e} catch(_:Exception){ }
                    }
                    var last:Line?=null
                    combine(LitzPlayer.state,art,words,::Frame).collect { (deck,cover,lines)->
                        if(deck.track!=track)return@collect
                        val offset=SongLyrics.prefs(app).getInt(track.key,0)
                        val current=LyricTimeline.index(lines,(deck.position+offset).coerceIn(-1,Int.MAX_VALUE.toLong()).toInt())
                        val updated=Line(deck.currentId,deck.playing || deck.loading,current,deck.error,cover,lines)
                        val old=last
                        if(old!=updated) {
                            cacheUpdate(Cache(track.key,cover,lines))
                            render(deck,lines,current,cover,old!=null && old.copy(index=current,words=lines)==updated)
                            last=updated
                        }
                    }
                }
            }
        }
    }

    private fun thumbnail(f:File):Bitmap? {
        val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(f.path,opts)
        val edge=maxOf(opts.outWidth,opts.outHeight)
        if(edge !in 1..8000)return null
        opts.inJustDecodeBounds=false
        while(edge/opts.inSampleSize.coerceAtLeast(1)>320)opts.inSampleSize=opts.inSampleSize.coerceAtLeast(1)*2
        return BitmapFactory.decodeFile(f.path,opts)
    }

    internal fun content(c:Context,style:RecordStyle,id:Int,width:Int,deck:Deck,lines:List<LyricLine>,
                         index:Int,art:Bitmap?,height:Int=150):RemoteViews {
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
            else -> song.name
        }
        val sub=when {
            !enabled -> "前往设置"
            song==null -> "从音乐库选一首歌"
            masked -> if(active)"正在播放" else "已暂停"
            deck.error.isNotBlank() -> "播放中断，点按重试"
            lyrics -> lines.getOrNull(index+1)?.text?.substringBefore('\n') ?: song.artist.ifBlank {song.provider}
            else -> listOf(song.artist,song.album).filter(String::isNotBlank).joinToString(" · ").ifEmpty {song.provider}
        }
        val detail=recordDetail(c,id)
        val detailText=recordDetailText(style,song,deck,masked,enabled)
        val plan=recordCardPlan(style,width,height,c.resources.configuration.fontScale,detail)
        val layout=if(style==RecordStyle.ALBUM && plan.compact) R.layout.card_sleeve_compact else style.layout
        return RemoteViews(c.packageName,layout).apply {
            setOnClickPendingIntent(R.id.playback_panel,open)
            setTextViewText(R.id.playback_title,title.take(180))
            setTextViewTextSize(R.id.playback_title,TypedValue.COMPLEX_UNIT_SP,plan.titleSizeSp)
            setInt(R.id.playback_title,"setMaxLines",plan.titleMaxLines)
            setTextViewText(R.id.playback_sub,sub.take(180))
            setTextViewTextSize(R.id.playback_sub,TypedValue.COMPLEX_UNIT_SP,plan.subSizeSp)
            setTextViewTextSize(R.id.music_badge,TypedValue.COMPLEX_UNIT_SP,plan.badgeSizeSp)
            setTextViewText(R.id.music_badge,when {
                masked || song==null -> "LITZ"
                lyrics -> if(index>=0) song.name else "LITZ  /  随身听"
                else -> "LP    "+(deck.index+1).toString().padStart(2,'0')+"    /    "+deck.songs.size
            })
            setTextViewTextSize(R.id.record_extra,TypedValue.COMPLEX_UNIT_SP,plan.detailSizeSp)
            setTextViewText(R.id.record_extra,detailText.take(60))
            setViewVisibility(R.id.record_extra,
                if(plan.showDetail && detailText.isNotEmpty())View.VISIBLE else View.GONE)
            // Budget content after reserving the transport row. Keep the primary
            // text and controls usable when a launcher shrinks the card or fonts grow.
            setViewVisibility(R.id.playback_sub,if(plan.showSub)View.VISIBLE else View.GONE)
            setViewVisibility(R.id.music_badge,if(plan.showBadge)View.VISIBLE else View.GONE)
            setViewVisibility(R.id.playback_prev,if(plan.showPrevious)View.VISIBLE else View.GONE)
            if(!lyrics) {
                if(!masked && song!=null && art!=null)setImageViewBitmap(R.id.album_window,art)
                else setImageViewResource(R.id.album_window,R.drawable.player_disk)
            }
            setImageViewResource(R.id.playback_toggle,if(active)R.drawable.transport_pause else R.drawable.transport_play)
            setContentDescription(R.id.playback_toggle,if(active)"暂停" else if(song==null)"打开音乐库" else "继续播放")
            PlaybackCard.bind(c,this,song==null,open)
        }
    }
}
