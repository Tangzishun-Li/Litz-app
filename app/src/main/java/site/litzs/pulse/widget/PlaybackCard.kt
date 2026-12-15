package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.*
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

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
        internal fun view(c:Context,d:Deck,width:Int):RemoteViews {
            val on=Part.MUSIC.enabled(c)
            val hide=MusicRoutes.prefs(c).getBoolean("hide-song",false)
            val target=if(on)Destination.MUSIC else Destination.SETTINGS
            val playing=on && (d.playing || d.loading)
            val t=d.track.takeIf {on}
            val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open=PendingIntent.getActivity(c,305,Intent(c,MainActivity::class.java).setAction(target.action),flags)
            return RemoteViews(c.packageName,R.layout.now_listening).apply {
                setOnClickPendingIntent(R.id.playback_panel,open)
                setTextViewText(R.id.playback_title,when{
                    !on -> "音乐已关闭"
                    t==null || hide -> "随身听"
                    else ->t.name
                })
                setTextViewText(R.id.playback_sub,when {
                    !on -> "前往设置"
                    t==null -> "从音乐库选歌"
                    d.error.isNotBlank() ->"点按重试"
                    d.loading->"正在缓冲"
                    hide -> if(d.playing)"正在播放" else "已暂停"
                    else -> t.artist.ifBlank {t.provider}+"  ·  "+(d.index+1)+" / "+d.songs.size
                })
                setViewVisibility(R.id.playback_disk,if(width>=272)View.VISIBLE else View.GONE)
                setViewVisibility(R.id.playback_prev,if(width>=218)View.VISIBLE else View.GONE)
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
            if(includeRecordCards)RecordCards.refresh(c)
            runCatching {
                val manager=AppWidgetManager.getInstance(c)
                for(id in manager.getAppWidgetIds(name(c))) {
                    val width=manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,270)
                    manager.updateAppWidget(id,view(c,LitzPlayer.state.value,width))
                }
            }
        }
    }
}
