package site.litzs.pulse.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Volume
import java.util.UUID

internal data class TypePreset(val id:String,val label:String,val kind:String,val style:ReadingStyle) {
    fun json()=JSONObject().put("id",id).put("name",label).put("type",kind)
        .put("layout",style.copy(clean="").json())
    fun matches(v:Volume)=kind==TypePresets.kind(v)
}

/** Transfer typography and gestures, never a source filename, a title, or search/replace text. */
internal object TypePresets {
    private const val key="typography-v1"
    private const val capacity=48
    private fun prefs(c:Context)=c.getSharedPreferences("reader_settings",0)
    fun kind(v:Volume)=when {
        v.kind=="PDF"->"PDF"
        v.comic->"图漫"
        else->"文字"
    }
    fun read(c:Context,rows:JSONArray):List<TypePreset>{
        require(rows.length()<=capacity)
        return rows.objects().map { row->
            val id=UUID.fromString(row.getString("id")).toString()
            val label=row.field("name")
            val kind=row.field("type")
            require(kind in setOf("图漫","PDF","文字") && label.length in 1..40)
            val layout=ReadingStyle.load(c,"",row.getJSONObject("layout"))
            val style=layout.copy(clean="",tapZones=gridValues(layout.tapZones).joinToString(","),
                paperColor=layout.paperColor.take(7),inkColor=layout.inkColor.take(7))
            TypePreset(id,label,kind,style)
        }.distinctBy {it.id}
    }
    fun all(c:Context):List<TypePreset> = runCatching {
        read(c,JSONArray(prefs(c).getString(key,"[]")?:"[]"))
    }.getOrDefault(emptyList())
    fun archive(c:Context)=JSONArray(all(c).map {it.json()})
    private fun save(c:Context,items:List<TypePreset>){
        require(items.size<=capacity){"最多保留 48 套自定义方案"}
        prefs(c).edit().putString(key,JSONArray(items.map {it.json()}).toString()).apply()
    }
    @Synchronized fun copy(c:Context,v:Volume,name:String,style:ReadingStyle):TypePreset {
        val label=name.trim()
        require(label.length in 1..40){"请填写方案名"}
        val list=all(c)
        require(list.none {it.matches(v) && it.label==label}){"已有同名方案，请换个名字"}
        val item=TypePreset(UUID.randomUUID().toString(),label,kind(v),style.copy(clean=""))
        save(c,listOf(item)+list)
        return item
    }
    @Synchronized fun remove(c:Context,id:String) {save(c,all(c).filterNot {it.id==id})}
    @Synchronized fun merge(c:Context,rows:JSONArray) {
        val list=all(c).toMutableList()
        for(item in read(c,rows)) {
            if(list.size>=capacity || list.any {it.id==item.id || it.label==item.label && it.kind==item.kind && it.style==item.style})continue
            var name=item.label
            var n=1
            while(list.any {it.label==name && it.kind==item.kind})name=item.label.take(34)+" ("+(++n)+")"
            list+=item.copy(label=name)
        }
        save(c,list)
    }
}
