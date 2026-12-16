package site.litzs.pulse.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.NasGroup
import site.litzs.pulse.data.NasList
import site.litzs.pulse.data.NasPage
import site.litzs.pulse.reader.digest

/** The navigation state lives with the music tab. No credentials, artwork, streams or media
 * lists are placed in saved instance state. Do not replay a search against another account. */
internal data class NasRoutePage(
    val section:NasList=NasList.TRACKS,val group:NasGroup?=null,val artist:NasGroup?=null,
    val page:Int=0,val parent:Int=0,val term:String=""
) {
    fun key()=digest(listOf(section.name,group?.id.orEmpty(),group?.album,group?.performer,page,
        if(section==NasList.SEARCH) term else "").joinToString("|"))
}

internal class NasTrail {
    private var account=""
    var last=NasRoutePage()
        private set
    private data class Place(val id:String,val index:Int,val offset:Int)
    private val places=linkedMapOf<String,Place>()

    // A short-lived preview for Back and revisits. Never part of the saved trail.
    private class Preview(val version:Long,val expires:Long,val rows:NasPage)
    private val pages=linkedMapOf<String,Preview>()
    fun preview(identity:String,address:NasRoutePage,version:Long,now:Long):NasPage? {
        if(account!=identity)return null
        val entry=pages[address.key()] ?: return null
        return entry.rows.takeIf { entry.version==version && now<entry.expires }
    }
    fun rememberPage(identity:String,address:NasRoutePage,version:Long,now:Long,rows:NasPage?) {
        if(identity!=account)return
        val key=address.key()
        pages.remove(key)
        val limit = if (address.section == NasList.TRACKS && address.group == null) 1200 else 160
        if(rows==null || rows.groups.size+rows.tracks.size>limit)return
        pages[key]=Preview(version,now+90000L,rows)
        if(pages.size>10)pages.remove(pages.keys.first())
    }

    fun read(identity:String):NasRoutePage {
        if(account!=identity){account=identity;places.clear();pages.clear();last=NasRoutePage()}
        return last
    }
    fun visit(identity:String,address:NasRoutePage) {
        if(identity==account)last=address
    }
    private fun key(rows:NasPage,index:Int):String {
        rows.groups.getOrNull(index)?.let {return digest(it.id+it.album+it.performer)}
        return rows.tracks.getOrNull(index-rows.groups.size)?.key.orEmpty()
    }
    fun keep(identity:String,address:NasRoutePage,rows:NasPage,i:Int,offset:Int) {
        if(identity!=account || rows.groups.isEmpty() && rows.tracks.isEmpty())return
        val k=address.key()
        places.remove(k)
        places[k]=Place(key(rows,i),i,offset)
        if(places.size>32)places.remove(places.keys.first())
    }
    fun place(address:NasRoutePage,rows:NasPage):Pair<Int,Int> {
        val spot=places[address.key()]?:return 0 to 0
        val size=rows.groups.size+rows.tracks.size
        if(size==0)return 0 to 0
        val at=spot.index.coerceIn(0,size-1)
        if(spot.id==key(rows,at))return at to spot.offset
        // Preserve the nearest occurrence if the list was edited on the server.
        val near=(0 until size).asSequence().filter {key(rows,it)==spot.id}
            .minByOrNull {kotlin.math.abs(at-it)}
        return if(near!=null)near to spot.offset else at to 0
    }
    private fun pack():String {
        fun NasGroup.info()=JSONArray().put(id).put(title).put(by).put(count).put(album).put(performer)
        val trail=JSONArray()
        places.forEach { (k,p)->trail.put(JSONArray().put(k).put(p.id).put(p.index).put(p.offset)) }
        return JSONObject().put("profile",account).put("section",last.section.name)
            .put("album",last.group?.info()).put("artist",last.artist?.info()).put("page",last.page)
            .put("parent",last.parent).put("term",last.term).put("positions",trail).toString()
    }
    companion object {
        private fun unpack(data:String):NasTrail {
            fun JSONArray.record()=NasGroup(getString(0),getString(1),getString(2),getInt(3),getBoolean(4),getBoolean(5))
            val o=JSONObject(data)
            return NasTrail().apply {
                account=o.getString("profile")
                last=NasRoutePage(NasList.valueOf(o.getString("section")),o.optJSONArray("album")?.record(),
                    o.optJSONArray("artist")?.record(),o.optInt("page"),o.optInt("parent"),o.optString("term"))
                val list=o.getJSONArray("positions")
                repeat(minOf(32,list.length())) {i->
                    val p=list.getJSONArray(i)
                    places[p.getString(0)]=Place(p.getString(1),p.getInt(2),p.getInt(3))
                }
            }
        }
        val session=Saver<NasTrail,String>(save={it.pack()},restore={runCatching {unpack(it)}.getOrNull()})
    }
}
@Composable internal fun rememberNasTrail()=rememberSaveable(saver=NasTrail.session){NasTrail()}
