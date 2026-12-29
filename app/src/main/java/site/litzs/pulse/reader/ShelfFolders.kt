package site.litzs.pulse.reader

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*

internal enum class Membership(val title:String) { ADD("加入"), REMOVE("移出"), MOVE("移动") }

internal data class FolderStyle(
    val visible:Boolean=true, val watch:Boolean=true, val sort:Int=-1,
    val reverse:Boolean=false, val cover:String="", val ids:List<String> = emptyList(),
) {
    fun json()=JSONObject().put("visible",visible).put("watch",watch).put("sort",sort).put("reverse",reverse)
        .put("cover",cover).put("ids",JSONArray(ids))
    companion object {
        private val bookId=Regex("[a-f0-9]{32}")
        fun read(j:JSONObject)=FolderStyle(j.optBoolean("visible",true),j.optBoolean("watch",true),
            j.optInt("sort",-1).coerceIn(-1,8),j.optBoolean("reverse"),j.field("cover").take(32),
            j.optJSONArray("ids").strings(32000,32).filter { it.matches(bookId) })
    }
}

internal fun JSONArray?.strings(cap:Int=1000,width:Int=40):List<String> {
    val a=this ?: return emptyList()
    return (0 until a.length().coerceAtMost(cap)).mapNotNull {
        (a.opt(it) as? String)?.trim()?.take(width)?.takeIf(String::isNotEmpty)
    }.distinct()
}

internal object PrivateShelf {
    val unlocked=MutableStateFlow(false)
    fun lock() { unlocked.value=false }
    fun open() { unlocked.value=true }
}

/** Keep the 5.1 primary shelf as a valid projection. Secondary relationships live beside it.
 * No bulk rewrite: a 5.1 book is readable without running a migration or visiting a settings page. */
internal object ShelfFolders {
    private const val KEY="named_folders"
    private const val ORDER="shelf_tabs_v2"
    private const val PRIVATE="shelf_private_v2"
    private fun prefs(c:Context)=ReaderStore.prefs(c)
    private fun key(name:String)="group_v2_"+digest(name)
    fun names(c:Context)=prefs(c).getStringSet(KEY,emptySet()).orEmpty().toSet()
    fun confidential(c:Context)=prefs(c).getStringSet(PRIVATE,emptySet()).orEmpty().toSet()
    fun groups(p:SharedPreferences,id:String):List<String> {
        val primary=p.getString(id+"shelf","").orEmpty()
        val raw=p.getString(id+"groups",null)
        if(raw==null) return listOfNotNull(primary.takeIf(String::isNotBlank))
        val more=runCatching { JSONArray(raw).strings() }.getOrDefault(emptyList())
        return (listOf(primary)+more).filter(String::isNotBlank).distinct()
    }
    fun put(e:SharedPreferences.Editor,id:String,values:Collection<String>) {
        val list=values.map {it.trim().take(40)}.filter(String::isNotEmpty).distinct()
        e.putString(id+"shelf",list.firstOrNull().orEmpty()).putString(id+"groups",JSONArray(list).toString())
    }

    @Synchronized fun snapshotLegacy(c:Context) {
        val p=prefs(c)
        if(p.getInt("group_schema",1)>=2) return
        val first=File(c.noBackupFilesDir,"shelf-before-groups-v2.json")
        val primary=JSONObject()
        p.all.forEach { (k,v) ->
            if(k.endsWith("shelf") && k.length==37 && v is String && v.isNotBlank()) primary.put(k.take(32),v)
        }
        if (!first.exists()) BookFiles.atomic(first,JSONObject().put("version",1)
            .put("folders",JSONArray(names(c).toList())).put("primary",primary).toString().toByteArray())
        p.edit().putInt("group_schema",2).commit()
    }

    fun list(c:Context,books:List<Volume>,includePrivate:Boolean=false):List<String> {
        val names=names(c)+books.flatMap { it.groups }
        val hidden=if(includePrivate) emptySet() else confidential(c)
        val ordered=runCatching {JSONArray(prefs(c).getString(ORDER,"[]")!!).strings(5000)}.getOrDefault(emptyList())
        return (ordered+names.sorted()).distinct().filter {it in names && it.isNotBlank() && it !in hidden}
    }
    fun style(c:Context,name:String):FolderStyle {
        val raw=prefs(c).getString(key(name),null) ?: return FolderStyle()
        return runCatching { FolderStyle.read(JSONObject(raw)) }.getOrDefault(FolderStyle())
    }
    fun customize(c:Context,name:String,style:FolderStyle) {
        val visibilityChanged = this.style(c, name).visible != style.visible
        prefs(c).edit().putString(key(name),style.json().toString()).apply()
        ReaderStore.rev.value++
        if (visibilityChanged) site.litzs.pulse.widget.ShelfCards.redrawReadingUpdates(c)
    }
    fun reorder(c:Context,names:List<String>) {
        prefs(c).edit().putString(ORDER,JSONArray(names.distinct()).toString()).apply()
        ReaderStore.rev.value++
    }
    fun save(c:Context,names:Set<String>) {
        val clean=names.map { it.trim().take(40) }.filter { it.isNotBlank() }.toSet()
        prefs(c).edit().putStringSet(KEY,clean).apply()
        ReaderStore.rev.value++
    }

    @Synchronized fun privateGroup(c:Context,name:String,enable:Boolean) {
        require(name.isNotBlank() && PrivateShelf.unlocked.value)
        val before=confidential(c)
        prefs(c).edit().putStringSet(PRIVATE,if(enable)before+name else before-name).apply()
        mask(c)
    }
    fun isPrivate(c:Context,id:String):Boolean {
        if(id.isBlank())return false
        val p=prefs(c)
        if(p.getBoolean(id+"private",false))return true
        val hidden=p.getStringSet(PRIVATE,null)
        return !hidden.isNullOrEmpty() && groups(p,id).any { it in hidden }
    }
    fun hidden(c:Context,id:String)=id.isNotBlank() && (isPrivate(c,id) || prefs(c).getBoolean(id+"archived",false) ||
        prefs(c).getBoolean(id+"quiet",false))
    fun mask(c:Context) {
        val id=ReaderStore.last(c)
        if(hidden(c,id)) Highlights.put(c,Part.READER,Glimpse())
        else site.litzs.pulse.widget.ShelfCards.redraw(c,Part.READER)
        ReaderStore.rev.value++
    }
    @Synchronized fun flags(c:Context,books:List<Volume>,key:String,on:Boolean) {
        require(key in setOf("private","archived","quiet","noRecord","noSync","noWatch","favorite","finished","pinned"))
        if(key=="private") require(PrivateShelf.unlocked.value)
        val e=prefs(c).edit()
        books.forEach { e.putBoolean(it.id+key,on) }
        e.apply()
        mask(c)
    }
    fun series(c:Context,books:List<Volume>,name:String) {
        val e=prefs(c).edit()
        books.forEachIndexed { i,v ->
            e.putString(v.id+"series",name.trim().take(60)).putInt(v.id+"volume",i+1)
        }
        e.apply()
        ReaderStore.rev.value++
    }
    fun assign(c:Context,books:List<Volume>,destination:String,how:Membership) =
        assign(c,books,listOf(destination),how)

    /** Write all selected groups together. Re-read membership so ADD/REMOVE preserve other edits. */
    @Synchronized fun assign(c:Context,books:List<Volume>,destinations:List<String>,how:Membership) {
        val targets=destinations.map {it.trim().take(40)}.filter(String::isNotBlank).toCollection(linkedSetOf())
        if(targets.isEmpty() && how!=Membership.MOVE) return
        val p=prefs(c)
        val e=p.edit()
        val folders=names(c).toMutableSet()
        val hidden=confidential(c)
        val unlocked=PrivateShelf.unlocked.value
        require(unlocked || targets.none {it in hidden}) {"无法使用这个分组，请重新选择"}
        if (how!=Membership.REMOVE) folders.addAll(targets)
        for(book in books.distinctBy { it.id }) {
            val old=groups(p,book.id)
            require(unlocked || (!p.getBoolean(book.id+"private",false) && old.none {it in hidden})) {
                "书架已锁定，请重新选择"
            }
            folders.addAll(old)
            val result=when(how) {
                Membership.MOVE -> targets.toList()
                Membership.ADD -> (old+targets).distinct()
                Membership.REMOVE -> old.filterNot {it in targets}
            }
            require(result.size<=1000) {"单本书最多可加入 1000 个分组"}
            if(result!=old) put(e,book.id,result)
        }
        e.putStringSet(KEY,folders).apply()
        mask(c)
    }

    /** Public 5.1 method descriptor is also used by the direct-install fixture. */
    @Synchronized fun move(c:Context,books:List<Volume>,destination:String,replace:String?=null) {
        if(replace.isNullOrBlank()) {assign(c,books,destination,Membership.MOVE);return}
        val name=destination.trim().take(40)
        val p=prefs(c)
        val e=p.edit()
        val folders=(names(c)+books.flatMap { it.groups }+name-replace).filter { it.isNotBlank() }.toSet()
        val order=list(c,books,true).map { if(it==replace)name else it }.filter { it.isNotBlank() }.distinct()
        val private=confidential(c)
        if(replace in private) {
            require(PrivateShelf.unlocked.value)
            e.putStringSet(PRIVATE,(private-replace)+listOfNotNull(name.takeIf(String::isNotBlank)))
        }
        // Include archived and private members when renaming a public folder.
        val ids=books.mapTo(mutableSetOf()) { it.id }
        p.all.keys.filter { it.length==37 && it.endsWith("shelf") }.forEach { ids+=it.take(32) }
        ids.forEach { id ->
            val current=groups(p,id)
            if (replace in current) {
                put(e,id,current.map { if(it==replace)name else it })
                if(replace in private && name.isEmpty()) e.putBoolean(id+"private",true)
            }
        }
        if(name.isNotEmpty()) e.putString(key(name),p.getString(key(replace),null))
        e.remove(key(replace)).putStringSet(KEY,folders).putString(ORDER,JSONArray(order).toString()).apply()
        mask(c)
    }

    fun transfer(c:Context):JSONObject {
        val entries=list(c,emptyList())
        return JSONObject().put("order",JSONArray(entries)).put("styles",JSONArray().apply {
            entries.forEach { name->put(style(c,name).json().put("name",name)) }
        })
    }
    @Synchronized fun restore(c:Context,block:JSONObject) {
        val known=names(c)
        val names=block.optJSONArray("order").strings(5000)
        val e=prefs(c).edit()
        val order=list(c,emptyList(),true)
        block.optJSONArray("styles")?.objects()?.take(5000)?.forEach { row ->
            val name=row.field("name").take(40)
            if(name in names && name !in known)
                e.putString(key(name),FolderStyle.read(row).json().toString())
        }
        e.putStringSet(KEY,known+names).putString(ORDER,JSONArray((order+names).distinct()).toString()).apply()
        ReaderStore.rev.value++
    }
}
