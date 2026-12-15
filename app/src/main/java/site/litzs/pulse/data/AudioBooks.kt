package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import site.litzs.pulse.reader.digest

/** This local association is deliberately absent from portable queues and shared lists. */
internal data class BookMix(val id:String,val version:Long)
internal data class AudioPoint(
    val episode:Int,val position:Long,val token:String,val version:Long,val unique:Boolean,val finished:Boolean,
) {
    fun resolve(mix:Mix,tracks:List<Track>):Int? {
        if(version==mix.version) return episode.takeIf { i->
            i in tracks.indices && digest(tracks[i].key)==token
        }
        // After a list edit an index or a title alone cannot distinguish two copies.
        if(!unique)return null
        return tracks.indices.singleOrNull {digest(tracks[it].key)==token}
    }

    val elapsed:String get() {
        val sec=position/1000
        return if(sec>=3600)"%d:%02d:%02d".format(sec/3600,sec/60%60,sec%60)
        else "%d:%02d".format(sec/60,sec%60)
    }
}

internal object AudioBooks {
    val revision=MutableStateFlow(0L)
    private fun prefs(c:Context)=c.getSharedPreferences("spoken_books_v1",0)
    fun ids(c:Context):Set<String> = prefs(c).getStringSet("books",emptySet()).orEmpty().toSet()
    fun enabled(c:Context)=Part.READER.enabled(c) && Part.MUSIC.enabled(c)
    @Synchronized fun mark(c:Context,id:String,add:Boolean) {
        val old=ids(c)
        if(id.isEmpty() || (id in old)==add || (add && !enabled(c)))return
        val editor=prefs(c).edit().putStringSet("books",if(add)old+id else old-id)
        if(!add)editor.remove("point-$id")
        editor.apply()
        revision.update {it+1}
    }
    fun point(c:Context,id:String):AudioPoint? {
        val saved=prefs(c).getString("point-$id",null)?:return null
        return runCatching {
            val j=JSONObject(saved)
            AudioPoint(j.getInt("index"),j.getLong("ms").coerceAtLeast(0),j.getString("token"),
                j.getLong("version"),j.getBoolean("unique"),j.getBoolean("finished"))
        }.getOrNull()
    }
    @Synchronized fun capture(c:Context,d:Deck) {
        val book=d.bookMix?:return
        val t=d.track?:return
        if(d.loading || d.failure!=PlaybackIssue.NONE || d.error.isNotBlank() ||
            !enabled(c) || book.id !in ids(c))return
        val old=point(c,book.id)
        val unchanged=old?.let {it.episode==d.index && it.version==book.version}==true
        val unique=if(unchanged && old!=null)old.unique else d.songs.count {it.key==t.key}==1
        val data=JSONObject().put("index",d.index).put("ms",d.position.coerceAtLeast(0))
            .put("token",digest(t.key)).put("version",book.version)
            .put("unique",unique).put("finished",d.ended)
        prefs(c).edit().putString("point-"+book.id,data.toString()).apply()
    }
}
