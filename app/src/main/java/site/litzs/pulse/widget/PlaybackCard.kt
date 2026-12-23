package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

internal data class PlaybackCardLayout(
    val compact: Boolean,
    val showDisk: Boolean,
    val showPrevious: Boolean,
    val showSub: Boolean,
    val titleSizeSp: Float,
    val subSizeSp: Float,
    val titleMaxLines: Int,
)

/**
 * Reflow against the actual slot, not the system font size. Common 4x1 keeps artwork,
 * title/artist and all three transport keys. Only a truly narrow slot swaps layout.
 * Text is capped just enough to keep both lines intact at large font sizes.
 */
internal fun playbackCardLayout(widthDp: Int, heightDp: Int, fontScale: Float): PlaybackCardLayout {
    val scale = fontScale.coerceIn(1f, 2f)
    val compact = widthDp < 236
    val showSub = !compact && heightDp >= 40
    val baseTitle = if (compact) 13f else 15f
    val baseSub = 11f
    val fit =
        when {
            showSub -> {
                val budget = (heightDp - 1f).coerceAtLeast(1f)
                val needed = (baseTitle + baseSub) * 1.48f * scale
                (budget / needed).coerceIn(.55f, 1f)
            }
            compact -> {
                // Two title lines stay visible in the width left by three 48dp keys.
                val budget = (heightDp - 1f).coerceAtLeast(1f)
                val needed = baseTitle * 2f * 1.6f * scale
                (budget / needed).coerceIn(.55f, 1f)
            }
            else -> 1f
        }
    return PlaybackCardLayout(
        compact = compact,
        showDisk = !compact && widthDp >= 272 && heightDp >= 46,
        showPrevious = true,
        showSub = showSub,
        titleSizeSp = baseTitle * fit,
        subSizeSp = baseSub * fit,
        titleMaxLines = if (compact) 2 else 1,
    )
}

/** Transport events only. No repeating worker, network request or personal URI in the widget. */
class PlaybackCard:AppWidgetProvider() {
    override fun onReceive(c:Context,intent:Intent) {
        val action=intent.action
        if(action !in commands && action!=AppWidgetManager.ACTION_APPWIDGET_UPDATE){
            super.onReceive(c,intent)
            return
        }
        val pending=goAsync()
        val app=c.applicationContext
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                if(action==AppWidgetManager.ACTION_APPWIDGET_UPDATE)WidgetListChanges.invalidate()
                if(Part.MUSIC.enabled(app)) {
                    LitzPlayer.restore(app)
                    if(Part.MUSIC.enabled(app))when(action) {
                        PREVIOUS->LitzPlayer.next(app,-1)
                        NEXT->LitzPlayer.next(app,1)
                        PLAY->LitzPlayer.toggle(app)
                    }
                }
                redraw(app)
            } finally {pending.finish()}
        }
    }
    override fun onDeleted(c:Context,ids:IntArray) { WidgetListChanges.invalidate() }
    override fun onDisabled(c:Context) { WidgetListChanges.invalidate() }
    override fun onAppWidgetOptionsChanged(c:Context,m:AppWidgetManager,id:Int,b:Bundle)=redraw(c)

    companion object {
        private const val PLAY="site.litzs.pulse.TRANSPORT_TOGGLE"
        private const val NEXT="site.litzs.pulse.TRANSPORT_NEXT"
        private const val PREVIOUS="site.litzs.pulse.TRANSPORT_PREVIOUS"
        private val commands=listOf(PREVIOUS,PLAY,NEXT)
        private val buttons=listOf(R.id.playback_prev,R.id.playback_toggle,R.id.playback_next)
        private fun name(c:Context)=ComponentName(c,PlaybackCard::class.java)
        fun pin(c:Context):Boolean {
            val m=AppWidgetManager.getInstance(c)
            return m.isRequestPinAppWidgetSupported && m.requestPinAppWidget(name(c),null,null)
        }
        /** Optional per-instance incremental style. Missing key keeps the original appearance. */
        internal fun playbackDetail(c:Context,id:Int):Boolean =
            id > 0 && MusicRoutes.prefs(c).getBoolean("detail-playback-$id", false)

        internal fun setPlaybackDetail(c:Context,id:Int,detail:Boolean) {
            if (id <= 0) return
            MusicRoutes.prefs(c).edit().putBoolean("detail-playback-$id", detail).apply()
            redraw(c)
        }

        internal fun view(c:Context,d:Deck,width:Int,height:Int=52,id:Int=-1):RemoteViews {
            val on=Part.MUSIC.enabled(c)
            val hide=MusicRoutes.prefs(c).getBoolean("hide-song",false)
            val target=if(on)Destination.MUSIC else Destination.SETTINGS
            val playing=on && (d.playing || d.loading)
            val t=d.track.takeIf {on}
            val detail=playbackDetail(c,id)
            val layout=playbackCardLayout(width,height,c.resources.configuration.fontScale)
            val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open=PendingIntent.getActivity(c,305,Intent(c,MainActivity::class.java).setAction(target.action),flags)
            return RemoteViews(c.packageName,if(layout.compact)R.layout.now_listening_compact else R.layout.now_listening).apply {
                setOnClickPendingIntent(R.id.playback_panel,open)
                setTextViewText(R.id.playback_title,when{
                    !on -> "音乐已关闭"
                    t==null || hide -> "随身听"
                    else ->t.name
                })
                val baseSub=when {
                    !on -> "前往设置"
                    t==null -> "从音乐库选歌"
                    d.error.isNotBlank() ->"点按重试"
                    d.loading->"正在缓冲"
                    hide -> if(d.playing)"正在播放" else "已暂停"
                    else -> t.artist.ifBlank {t.provider}+"  ·  "+(d.index+1)+" / "+d.songs.size
                }
                val detailSub = if(detail && on && t!=null && !hide && d.error.isBlank() && !d.loading) {
                    buildList {
                        add(t.artist.ifBlank {t.provider}.take(24))
                        if(t.album.isNotBlank())add(t.album.take(24))
                        add("${d.index+1} / ${d.songs.size}")
                    }.joinToString("  ·  ")
                } else null
                val sub=detailSub ?: baseSub
                setTextViewText(R.id.playback_sub,sub)
                setViewVisibility(R.id.playback_disk,if(layout.showDisk)View.VISIBLE else View.GONE)
                setViewVisibility(R.id.playback_prev,if(layout.showPrevious)View.VISIBLE else View.GONE)
                setViewVisibility(R.id.playback_sub,if(layout.showSub)View.VISIBLE else View.GONE)
                setInt(R.id.playback_title,"setMaxLines",layout.titleMaxLines)
                setTextViewTextSize(R.id.playback_title,TypedValue.COMPLEX_UNIT_SP,layout.titleSizeSp)
                setTextViewTextSize(R.id.playback_sub,TypedValue.COMPLEX_UNIT_SP,layout.subSizeSp)
                setImageViewResource(R.id.playback_toggle,if(playing)R.drawable.transport_pause else R.drawable.transport_play)
                setContentDescription(R.id.playback_toggle,if(playing)"暂停" else if(t==null)"打开音乐库" else "继续播放")
                bind(c,this,t==null,open)
            }
        }
        internal fun bind(c:Context,view:RemoteViews,empty:Boolean,open:PendingIntent) {
            val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            buttons.forEachIndexed {i,button->
                val command=PendingIntent.getBroadcast(c,306+i,
                    Intent(c,PlaybackCard::class.java).setAction(commands[i]),flags)
                view.setOnClickPendingIntent(button,if(empty)open else command)
            }
        }
        fun redraw(c:Context,includeRecordCards:Boolean=true) {
            if(includeRecordCards)RecordCards.redrawCached(c)
            runCatching {
                val manager=AppWidgetManager.getInstance(c)
                for(id in manager.getAppWidgetIds(name(c))) {
                    val view=runCatching {
                        sizedLayouts(c,manager.getAppWidgetOptions(id)) { size,_ ->
                            view(c,LitzPlayer.state.value,size.width.roundToInt().coerceAtLeast(1),
                                size.height.roundToInt().coerceAtLeast(1),id)
                        }
                    }.getOrNull() ?: view(c,LitzPlayer.state.value,214,52,id)
                    runCatching { manager.updateAppWidget(id,view) }
                }
            }
        }
    }
}
