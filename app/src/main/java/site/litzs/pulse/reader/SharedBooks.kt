package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import com.google.re2j.Pattern
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.*
import org.jsoup.Jsoup
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.BookFiles.readLimited

/** Interoperable with Legado BookshelfViewModel's name, author, intro JSON.
 * A list is a bibliography. Neither sources nor the local shelf are restored by parsing it. */
internal data class BookCard(val name:String,val author:String,val intro:String) {
    val key get()=name.searchText()+"\u0000"+author.searchText()
    fun json()=JSONObject().put("name",name).put("author",author).put("intro",intro)
}
internal class BookChecklist(val books:List<BookCard>,val total:Int,val invalid:Int,val duplicates:Int)
internal data class LinkReview(val address:String,val matched:List<ReadingSource>,val problem:String="") {
    val host get()=address.toHttpUrlOrNull()?.host.orEmpty()
}
internal data class BookProfile(val hit:ShelfHit,val toc:String)
internal data class SourcePackage(val data:String,val accepted:Int,val skipped:Int,val stripped:Int)

internal object SharedBooks {
    private const val CAP=8 shl 20
    private val url=Regex("""(?i)(?:https?://|content://|file://|www\.)\S+""")
    private val credential=Regex("""(?i)(?:^|[?&{,'";/\s])(?:api[-_]?key|[a-z]*token|pass(?:word|wd)?|secret|auth(?:orization)?|session(?:id)?|cookie|user(?:name)?|sign(?:ature)?|bearer|key|access_key|credential|jwt|salt|ticket|csrf)\s*["']?\s*(?:=|:|\s)""")
    private val safeFields=setOf("id","bid","book","bookid","book_id","chapter","chapterid","aid","cid","tid","novelid","page","p")
    private val longId=Regex("""[a-zA-Z0-9_-]{28,}""")
    private fun clean(s:String,len:Int):String {
        val text=if('<' in s) Jsoup.parseBodyFragment(s.take(32768)).text() else s
        return text.lineSequence().filterNot {credential.containsMatchIn(it)}
            .joinToString("\n").replace(url,"").trim().take(len)
    }
    fun card(v:Volume)=BookCard(clean(v.title,180),clean(v.author,160),clean(v.summary,8192))
    fun parse(text:String):BookChecklist {
        require(text.toByteArray().size<=CAP){"书单限 8 MB"}
        val payload=text.trim().removePrefix("\uFEFF").trim()
        require(payload.startsWith("[")){"请选择「阅读」的书单 JSON 数组"}
        val list=JSONArray(payload)
        require(list.length()<=10000){"单份书单最多 10,000 项"}
        var invalid=0
        var duplicates=0
        val rows=linkedMapOf<String,BookCard>()
        for(i in 0 until list.length()) {
            val obj=list.optJSONObject(i)
            if(obj==null || obj.opt("name") !is String){invalid++;continue}
            fun value(k:String,n:Int)=clean(obj.opt(k) as? String ?:"",n)
            val row=BookCard(value("name",180),value("author",160),value("intro",8192))
            if(row.name.isBlank()){invalid++;continue}
            if(row.key !in rows)rows[row.key]=row else duplicates++
        }
        require(rows.isNotEmpty()){"未找到含书名的书目，请检查文件类型"}
        return BookChecklist(rows.values.toList(),list.length(),invalid,duplicates)
    }
    fun export(books:List<BookCard>):String {
        val result=JSONArray().apply {
            books.forEach {row->
                val safe=BookCard(clean(row.name,180),clean(row.author,160),clean(row.intro,8192))
                require(safe.name.isNotBlank()){"有书名包含私人网址，请先改名"}
                put(safe.json())
            }
        }.toString(2)
        require(books.size in 1..10000 && result.toByteArray().size<=CAP){"书单过大，请分批导出"}
        return result
    }
    suspend fun from(c:Context,raw:String="",file:Uri?=null)=withContext(Dispatchers.IO) {
        val content=when {
            file!=null->requireNotNull(c.contentResolver.openInputStream(file)).use { ReaderStore.decodeText(it.readLimited(CAP)) }
            raw.trim().startsWith("http",true)-> {
                val address=RuleLinks.parse(raw).url
                val site=ReadingSource(JSONObject().put("bookSourceUrl",address).put("bookSourceName","书单"))
                BookNet.document(c,site,address,cap=CAP).text
            }
            else->raw
        }
        parse(content)
    }
    fun previewLinks(raw:String,sites:List<ReadingSource>):List<LinkReview>{
        val seen=hashSetOf<String>()
        val enabled=sites.filter {it.enabled && it.mode=="legado"}
        val matchers=enabled.mapNotNull { site->
            site.raw.field("bookUrlPattern").takeIf {it.length in 1..2048}
                ?.let {pattern->runCatching {site to Pattern.compile(pattern)}.getOrNull()}
        }
        val lines=raw.lineSequence().map {it.trim()}.filter {it.isNotBlank()}.take(501).toList()
        require(lines.isNotEmpty() && lines.size<=500){"每行一个详情地址，最多 500 条"}
        return lines.map {line->
            val parsed=line.takeIf {it.length<=8192 && it.none(Char::isISOControl)}?.toHttpUrlOrNull()
            when {
                parsed==null || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ->
                    LinkReview("", emptyList(),"地址无效或包含登录信息")
                !seen.add(parsed.toString())->LinkReview(parsed.toString(),emptyList(),"重复地址")
                else-> {
                    val primary=matchers.filter {it.second.matcher(line).matches()}.map {it.first}
                    val candidates=(primary+enabled.filter {it.host==parsed.host}).distinctBy {it.id}
                    LinkReview(parsed.toString(),candidates)
                }
            }
        }
    }

    /** Only keep common public numeric IDs. Never restore removed query pairs on copy/share. */
    fun shareLink(value:String):String {
        val u=value.toHttpUrlOrNull()?:return ""
        if(u.pathSegments.any {longId.containsMatchIn(it) || credential.containsMatchIn(it) ||
            it.lowercase() in setOf("token","api_key","session","auth","user","secret","private","login","password")})return ""
        val out=u.newBuilder().username("").password("").query(null).fragment(null)
        for(k in u.queryParameterNames) if(k.lowercase() in safeFields)
            u.queryParameter(k)?.takeIf {it.matches(Regex("[0-9]{1,20}"))}?.let {out.addQueryParameter(k,it)}
        return out.build().toString()
    }

    // Export a small, auditable subset. Embedded request bodies, login state, JS and
    // credentials are intentionally never copied to a shareable rules file.
    private val scalar=setOf("bookSourceName","bookSourceUrl","bookSourceType","bookSourceGroup",
        "pulseType","enabled","enabledExplore","weight","customOrder","searchUrl","exploreUrl","bookUrlPattern")
    private val blocks=setOf("ruleSearch","ruleExplore","ruleBookInfo","ruleToc","ruleContent")
    private val selectors=setOf("bookList","bookUrl","name","author","intro","kind","coverUrl","lastChapter",
        "wordCount","tocUrl","chapterList","chapterName","chapterUrl","nextTocUrl","content","nextContentUrl",
        "replaceRegex","isVolume","isVip","updateTime","init","imageStyle")
    private val code=Regex("""(?i)@js:|</?js>|java\.|javascript:|(?:cookie|bearer|secret|password|token|authorization|credential|sessionid|api_?key)|(?:https?://)[^\s/]+@|,\s*\{""")
    private fun safeField(v:Any?):Boolean {
        if(v is Number || v is Boolean)return true
        if(v !is String || v.length>16384)return false
        if(credential.containsMatchIn(v) || code.containsMatchIn(v) || longId.containsMatchIn(v))return false
        if(v.contains('?') && v.contains('=')) {
            val args=v.substringAfter('?').split('&')
            if(args.any {arg->
                val value=arg.substringAfter('=',"")
                value.isNotBlank() && !value.matches(Regex("""(?:\{\{(?:key|page)\}\}|\d{1,9}|utf-?8|gbk|gb2312|search|book)""",RegexOption.IGNORE_CASE))
            })return false
        }
        return true
    }
    fun sources(sites:List<ReadingSource>):SourcePackage {
        val result=JSONArray()
        var stripped=0
        for(site in sites.distinctBy {it.id}){
            val address=site.url.toHttpUrlOrNull()?:continue
            if(address.username.isNotBlank() || address.password.isNotBlank() || address.query!=null ||
                address.fragment!=null || shareLink(site.url).isBlank() || !safeField(site.url) || !safeField(site.name))continue
            var modified=site.raw.keys().asSequence().any {it !in scalar && it !in blocks}
            val safe=JSONObject()
            for(k in scalar)if(site.raw.has(k)){
                val v=site.raw.opt(k)
                if(safeField(v))safe.put(k,v) else modified=true
            }
            for(k in blocks)if(site.raw.has(k)){
                val dest=JSONObject()
                val rule=site.raw.obj(k)
                for(field in rule.keys()) {
                    val x=rule.opt(field)
                    if(field in selectors && safeField(x))dest.put(field,x) else modified=true
                }
                safe.put(k,dest)
            }
            if(site.mode=="legado" && ReadingSource(safe).structuralProblem.isNotEmpty())continue
            result.put(safe)
            if(modified)stripped++
        }
        return SourcePackage(result.toString(2),result.length(),sites.size-result.length(),stripped)
    }
}
