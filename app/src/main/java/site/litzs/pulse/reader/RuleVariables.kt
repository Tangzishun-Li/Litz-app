package site.litzs.pulse.reader

import android.content.Context
import org.json.JSONObject
import site.litzs.pulse.data.LocalSecret

internal data class RuleValues(val source:String="",val book:String="")

/** Only explicit, non-secret hints for this exact revision. The isolate never gets
 * a reference to the store. Script writes expire when the current document closes. */
internal object RuleVariables {
    private val idPattern=Regex("[0-9a-f]{32}")
    private fun storage(c:Context,siteId:String):LocalSecret {
        require(idPattern.matches(siteId))
        return LocalSecret(c,"source-vars-"+siteId)
    }
    private fun read(c:Context,site:ReadingSource):JSONObject {
        val old=storage(c,site.id).load()?.let { JSONObject(it) }
        if(old!=null && old.optString("revision")==site.ruleVersion) return old
        return JSONObject().put("revision",site.ruleVersion)
    }
    @Synchronized fun load(c:Context,site:ReadingSource,id:String=""):RuleValues {
        val obj=read(c,site)
        return RuleValues(obj.optString("source"),if(idPattern.matches(id))obj.optString(id) else "")
    }
    @Synchronized fun save(c:Context,site:ReadingSource,id:String,value:RuleValues) {
        require(id.isEmpty() || idPattern.matches(id))
        val obj=read(c,site)
        fun set(k:String,s:String) {
            require(s.toByteArray().size<=8192) { "每个变量最多 8 KB" }
            if(s.isEmpty())obj.remove(k) else obj.put(k,s)
        }
        set("source",value.source)
        if(id.isNotEmpty())set(id,value.book)
        val data=if(obj.length()>1)obj.toString() else null
        require(data==null || data.toByteArray().size<=65536) { "此来源的变量总量已达上限，请先清理旧值" }
        storage(c,site.id).save(data)
    }
    @Synchronized fun forget(c:Context,siteId:String) = storage(c,siteId).save(null)
    @Synchronized fun removed(c:Context,bookId:String) {
        if(!idPattern.matches(bookId))return
        c.noBackupFilesDir.list()?.forEach { name ->
            if(!name.startsWith("litz-private-source-vars-"))return@forEach
            val key=name.removePrefix("litz-private-source-vars-").removeSuffix(".bin")
            if(!idPattern.matches(key))return@forEach
            runCatching {
                val vault=storage(c,key)
                val data=JSONObject(vault.load()?:return@runCatching)
                if(data.remove(bookId)!=null)vault.save(if(data.length()>1)data.toString() else null)
            }
        }
    }

    fun prelude(v:RuleValues):String {
        val literals=JSONObject().put("s",v.source).put("b",v.book).toString()
        return """
        (function(hints){
          function bag(raw){
            const values=new Map();
            try {
                const data=JSON.parse(raw);
                if(data && typeof data==='object' && !Array.isArray(data))
                  for(const [k,v] of Object.entries(data))values.set(k,String(v));
            }catch(e){}
            const getVariable=k=>k==null ? raw : (values.get(String(k)) || '');
            const putVariable=(k,v)=>{
              if(k==null || String(k).length>256 || String(v).length>8192 || values.size>=256)return false;
              if(v==null)values.delete(String(k));else values.set(String(k),String(v));return true;
            };
            return Object.freeze({getVariable,putVariable,variable:raw});
          }
          const source=bag(hints.s), book=bag(hints.b);
          const java=Object.freeze({
            encodeURI:s=>encodeURIComponent(String(s)), decodeURI:s=>decodeURIComponent(String(s)),
            get:k=>book.getVariable(k)||source.getVariable(k),
            put:(k,v)=>book.putVariable(k,v)?String(v):''
          });
          Object.defineProperties(globalThis,{source:{value:source},book:{value:book},java:{value:java}});
        })(JSON.parse("""+JSONObject.quote(literals)+"""));void 0
        """.trimIndent()
    }
}
