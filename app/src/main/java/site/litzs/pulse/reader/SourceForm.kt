package site.litzs.pulse.reader

import org.json.JSONObject

/** Preserve unrecognised fields and string-encoded rule blocks exactly if not edited. */
internal object SourceForm {
    private val top=mapOf("name" to "bookSourceName","url" to "bookSourceUrl","group" to "bookSourceGroup",
        "search" to "searchUrl","login" to "loginUrl","discover" to "exploreUrl")
    private val blocks=mapOf(
        "search" to ("ruleSearch" to listOf("bookList","name","author","bookUrl","coverUrl","intro","lastChapter","wordCount")),
        "info" to ("ruleBookInfo" to listOf("init","name","author","intro","coverUrl","lastChapter","wordCount","tocUrl")),
        "toc" to ("ruleToc" to listOf("chapterList","chapterName","chapterUrl","nextTocUrl")),
        "body" to ("ruleContent" to listOf("content","nextContentUrl","replaceRegex")),
    )
    fun fields(site:ReadingSource?):Map<String,String> = buildMap {
        if(site!=null) {
            for((name,field) in top) put(name,site.raw.field(field))
            for((prefix,pair) in blocks) {
                val rule=site.raw.obj(pair.first)
                pair.second.forEach {k->put(prefix+"."+k,rule.field(k))}
            }
        }
    }

    fun merge(site:ReadingSource?,keys:Map<String,String>,opds:Boolean,comic:Boolean):ReadingSource {
        val original=fields(site)
        val out=site?.let {JSONObject(it.raw.toString()).put("pulseId",it.id)}?:JSONObject()
        if(site==null)out.put("pulseType",if(opds)"opds" else "legado")
        fun changed(key:String)=keys.containsKey(key) && keys[key].orEmpty().trim()!=original[key].orEmpty()
        for((name,field) in top)if(changed(name) && (!opds || name !in setOf("login","discover")))
            out.put(field,keys.getValue(name).trim())
        if(!opds) {
            for((prefix,pair) in blocks){
                val edits=pair.second.filter {changed("$prefix.$it")}
                if(edits.isEmpty())continue
                val block=out.obj(pair.first)
                edits.forEach {k->block.put(k,keys.getValue("$prefix.$k").trim())}
                out.put(pair.first,block)
            }
            if(site==null || site.comic!=comic)out.put("bookSourceType",if(comic)2 else 0)
        }
        return ReadingSource(out)
    }
    fun suggestions(id:String,input:String,hint:String):List<String>{
        val parts=when {
            id=="url" && "https://".startsWith(input,true) -> listOf("https://")
            id=="search" -> listOf("{{key}}","{{page}}","{{baseUrl}}")
            id=="login" -> listOf("/login")
            id=="discover" -> listOf("::","{{page}}")
            id=="body.replaceRegex" -> listOf("##")
            id.contains('.') -> listOf("@text","@href","@src","@html","@css:","@xpath:","$.","##","||")
            else -> emptyList()
        }
        if(parts.isEmpty())return emptyList()
        val prefix=input.takeLast(9)
        return buildList {
            if(input.isBlank() && hint.isNotBlank() && id!="body.replaceRegex")add(hint)
            for(part in parts){
                val overlap=(minOf(prefix.length,part.length) downTo 1).firstOrNull {prefix.endsWith(part.take(it),true)}?:0
                if(overlap<part.length)add(input.dropLast(overlap)+part)
            }
        }.distinct().sortedBy {it.length-input.length}
    }
}
