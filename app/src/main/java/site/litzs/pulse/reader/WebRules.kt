package site.litzs.pulse.reader

import android.content.Context
import com.google.re2j.Pattern
import io.legado.app.model.analyzeRule.AnalyzeByJSoup
import io.legado.app.model.analyzeRule.RuleAnalyzer
import java.net.URLEncoder
import kotlinx.coroutines.*
import org.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** Legado selectors remain native. Only explicit script blocks in an approved source
 * are passed to an isolated, bounded interpreter. Never evaluate page text as code. */
internal object WebRules {
    private fun check(rule: String) {
        require(
            rule.length <= 12000 &&
                listOf("@js:", "<js>", "java.", "javascript:", ":matches(", ":matchesown(").none {
                    rule.contains(it, true)
                }
        ) {
            "本书源需要脚本或动态规则"
        }
    }

    private fun parse(page: DocumentPage): Any {
        val text = page.text.trimStart()
        return when {
            text.startsWith("{") -> JSONObject(text)
            text.startsWith("[") -> JSONArray(text)
            else -> Jsoup.parse(page.text, page.url)
        }
    }

    private val numberIndex=Regex("\\[(-?\\d+|\\*)\\]")
    private fun json(root: Any, key: String): List<Any> {
        val query=JsonSelectors.path(key)
        JsonSelectors.compound(root,query)?.let { return it }
        val trimmed=query.removePrefix("$").trim('.')
        if(root is JSONObject && '.' !in trimmed && '[' !in trimmed && trimmed.isNotEmpty()){
            return sequenceOfValues(root.opt(trimmed))
        }
        val path = if ('[' in trimmed) numberIndex.replace(trimmed,".$1").trim('.') else trimmed
        var nodes = listOf(root)
        for (k in path.split('.').filter { it.isNotEmpty() }) {
            val next = mutableListOf<Any>()
            for (o in nodes) when (o) {
                is JSONArray -> {
                    if (k == "*") for (i in 0 until o.length()) next.add(o.get(i))
                    else if (k.toIntOrNull() != null) {
                        val ix = k.toInt()
                        o.opt(if (ix < 0) o.length() + ix else ix)?.let { next.add(it) }
                    } else o.objects().forEach { j -> j.opt(k)?.let { next.add(it) } }
                }
                is JSONObject -> o.opt(k)?.let { next.add(it) }
            }
            require(next.size<=30000) { "书源返回的条目过多" }
            nodes = next.filterNot { it == JSONObject.NULL }
        }
        return nodes.flatMap { v ->
            if (v is JSONArray) List(v.length()) { v.get(it) } else listOf(v)
        }
    }

    private fun String.parts(separator: String): List<String> =
        if (separator !in this) listOf(this)
        else RuleAnalyzer(this).splitRule(separator).also { require(it.size <= 128) { "书源规则组合过长" } }

    private fun <T> interleave(rows: List<List<T>>): List<T> {
        if (rows.size<=1) return rows.firstOrNull().orEmpty()
        return buildList {
            for (i in 0 until (rows.maxOfOrNull { it.size } ?: 0))
                rows.forEach { row -> if (i<row.size) add(row[i]) }
        }
    }

    private fun elements(parent: Element, parts: List<String>): List<Element> {
        var found = listOf(parent)
        for (part in parts) {
            val key = part.trim()
            if (key.isBlank() || key == "." || key == "this") continue
            val next = ArrayList<Element>()
            for (node in found) {
                val matches=AnalyzeByJSoup.ElementsSingle().getElementsSingle(node,key)
                require(matches.size+next.size<=30_000) { "书源返回的条目过多" }
                next.addAll(matches)
            }
            found=next
        }
        return found
    }

    private val cssPrefix=Regex("(?i)^@?css:")
    private val xpathPrefix=Regex("(?i)^@xpath:")
    private fun String.isPath()=startsWith('/') || startsWith("./") || startsWith("@xpath:",true)

    private val marker = Regex("(?i)@js:|<js>")
    private val expression = Regex("\\{\\{([^{}]+)\\}\\}")
    private data class Code(val prefix:String, val body:String, val suffix:String)
    private fun script(rule:String):Code? {
        val match=marker.find(rule) ?: return null
        val prefix=rule.take(match.range.first).trim()
        val text=rule.drop(match.range.last+1)
        if (match.value.startsWith("@")) return Code(prefix,text,"")
        val end=text.indexOf("</js>",ignoreCase=true)
        require(end>=0) { "脚本缺少结束标签" }
        return Code(prefix,text.take(end),text.drop(end+5).trim())
    }

    private fun fragment(root:Any):String = (root as? Element)?.outerHtml() ?: root.toString()
    private fun engine(js:RuleScript?) = requireNotNull(js) { "请在书源管理中授权隔离脚本" }
    private fun sequenceOfValues(value:Any?):List<Any> = when(value) {
        null,JSONObject.NULL -> emptyList()
        is JSONArray -> {
            require(value.length() <= 30_000) { "脚本结果过多" }
            List(value.length()) { value.get(it) }.filter { it != JSONObject.NULL }
        }
        else -> listOf(value)
    }

    private fun nodes(root: Any, rule: String, js:RuleScript?=null): List<Any> {
        script(rule)?.let { block ->
            val input = if (block.prefix.isEmpty()) fragment(root)
                else JSONArray(nodes(root,block.prefix).map(::fragment)).toString()
            val out=engine(js).run(block.body,input)
            val list = if(out is String && out.trimStart().startsWith("[")) JSONArray(out) else out
            val converted = sequenceOfValues(list).map { row ->
                if (row is String && row.trimStart().startsWith("<")) Jsoup.parseBodyFragment(row)
                else row
            }
            if (block.suffix.isBlank()) return converted
            require(marker.find(block.suffix)==null) { "列表只支持一个脚本步骤" }
            return converted.flatMap { nodes(it,block.suffix) }
        }
        check(rule)
        if (rule.startsWith(":")) return CaptureRules.rows(fragment(root),rule)
        for (alt in rule.parts("||")) {
            val results=alt.parts("&&").flatMap { block ->
                interleave(block.parts("%%").map { item ->
                    val r=item.trim().removePrefix("@@").replace(cssPrefix, "")
                    when {
                        r.isEmpty() -> emptyList()
                        root !is Element -> json(root,r)
                        r.isPath() ->
                            root.selectXpath(r.replace(xpathPrefix,"")).toList()
                        else -> elements(root,r.parts("@"))
                    }
                })
            }
            require(results.size<=30_000) { "书源返回的条目过多" }
            if (results.isNotEmpty()) return results
        }
        return emptyList()
    }

    private fun replaced(value: String, pattern: String): String {
        if (pattern.isEmpty()) return value
        val items = pattern.removePrefix("##").split("##")
        var text = value
        for (i in items.indices step 2) {
            val re = items[i]
            val replacement = items.getOrNull(i + 1).orEmpty()
            if (re.isBlank()) continue
            require(re.length <= 1024 && replacement.length <= 2048) { "替换规则过长" }
            val matcher = Pattern.compile(re).matcher(text)
            val buffer = StringBuffer()
            while (matcher.find()) {
                matcher.appendReplacement(buffer, replacement)
                require(buffer.length <= 4 shl 20) { "替换结果过长" }
            }
            matcher.appendTail(buffer)
            text = buffer.toString()
        }
        return text
    }

    internal fun values(root: Any, rule: String, html: Boolean = false, js:RuleScript?=null, fields:RuleFields?=null): List<String> {
        if (rule.isBlank()) return emptyList()
        script(rule)?.let { block ->
            val input = if (block.prefix.isEmpty()) fragment(root)
                else values(root,block.prefix,html,js,fields).joinToString("\n")
            var output=sequenceOfValues(engine(js).run(block.body,input)).map { it.toString() }
            var suffix=block.suffix
            var limit=4
            while (suffix.isNotBlank()) {
                require(--limit>=0) { "脚本步骤过多" }
                if (suffix.startsWith("##")) {
                    output=output.map { replaced(it,suffix) }
                    break
                }
                val rest=script(suffix)
                if (rest!=null && rest.prefix.isEmpty()) {
                    output=sequenceOfValues(engine(js).run(rest.body,output.joinToString("\n"))).map { it.toString() }
                    suffix=rest.suffix
                } else {
                    require(rest==null) { "请拆分脚本后的选择器" }
                    return output.flatMap { text -> values(parse(DocumentPage("",text)), suffix, html) }
                }
            }
            return output.map { it.trim() }.filter { it.isNotBlank() }
        }
        check(rule)
        for (alt in rule.parts("||")) {
            val output = interleave(alt.parts("%%").map { group ->
                group.parts("&&").flatMap { item ->
                    val core = item.substringBefore("##").trim()
                    val re = item.substringAfter("##", "")
                    val expanded=fields?.expand(core)
                    val values =
                        when {
                            expanded!=null -> listOf(expanded)
                            root is CaptureRow -> listOf(CaptureRules.expand(root,core))
                            core.startsWith("http://") || core.startsWith("https://") -> listOf(core)
                            root !is Element -> json(root, core).map { it.toString() }
                            else -> {
                                var simple = core.removePrefix("@@").replace(cssPrefix, "")
                                val xpath =
                                    simple.isPath()
                                val attr: String
                                val nodes: List<Element>
                                if (xpath) {
                                    simple = simple.replace(xpathPrefix, "")
                                    val suffix = Regex("/(?:text\\(\\)|@([\\w-]+))$").find(simple)
                                    attr = suffix?.groupValues?.get(1).orEmpty().ifEmpty { "text" }
                                    nodes =
                                        root.selectXpath(
                                            if (suffix == null) simple
                                            else simple.take(suffix.range.first)
                                        )
                                } else {
                                    val parts = simple.parts("@")
                                    val tail = parts.last()
                                    val explicit =
                                        tail in
                                            listOf(
                                                "text",
                                                "textNodes",
                                                "ownText",
                                                "html",
                                                "all",
                                                "outerHtml",
                                                "href",
                                                "src",
                                                "data-src",
                                                "title",
                                                "value",
                                                "content",
                                                "alt",
                                                "data-original",
                                            ) ||
                                            (parts.size > 1 &&
                                                tail.matches(Regex("[a-zA-Z][\\w:-]*")))
                                    attr = if (explicit) tail else "text"
                                    nodes =
                                        elements(root, if (explicit) parts.dropLast(1) else parts)
                                }
                                nodes.map { el ->
                                    when (attr) {
                                        "text" -> if (html) el.wholeText() else el.text()
                                        "ownText" -> el.ownText()
                                        "textNodes" ->
                                            el.textNodes().joinToString("\n") { it.text() }
                                        "html" -> el.html()
                                        "outerHtml",
                                        "all" -> el.outerHtml()
                                        else -> el.attr(attr)
                                    }
                                }
                            }
                        }
                    values
                        .map { replaced(it, re).trim() }
                        .filter { it.isNotBlank() && it != "null" }
                }
            })
            if (output.isNotEmpty()) return output
        }
        return emptyList()
    }

    fun searchResults(
        page: DocumentPage,
        site: ReadingSource,
        explore: Boolean = false,
        js: RuleScript? = null,
        keyword:String="",
        pageNumber:Int=1,
    ): List<ShelfHit> {
        val rules =
            if (explore && site.raw.obj("ruleExplore").length() > 0) site.raw.obj("ruleExplore")
            else site.ruleSearch
        val r = rules.field("bookList")
        require(r.isNotBlank()) { "找不到列表规则" }
        val source=r.removePrefix("-")
        val root=if(source.startsWith(":")) page.text else parse(page)
        val scope=RuleFields(root,page.url,js,keyword,pageNumber)
        val selector=scope.declare(source)
        val list = if(selector.startsWith(":")) CaptureRules.rows(page.text,selector)
            else nodes(root,selector,js)
        return (if (r.startsWith('-')) list.reversed() else list)
            .mapNotNull { row ->
                val fields=scope.row(row)
                fun read(key:String) = fields.first(rules.field(key))
                val title = read("name")
                if(title.isBlank()) return@mapNotNull null
                val author=read("author")
                val ref =
                    absolute(
                        page.url,
                        read("bookUrl").ifBlank {
                            (row as? Element)?.selectFirst("a[href]")?.attr("href").orEmpty()
                        },
                    )
                if (ref.isEmpty()) return@mapNotNull null
                ShelfHit(
                    title.take(120),
                    author.take(90),
                    ref,
                    read("intro").take(500),
                    cover = absolute(page.url, read("coverUrl")),
                    latest = read("lastChapter").take(140),
                    words = read("wordCount").take(50),
                )
            }
            .distinctBy { it.url }
    }

    fun explore(site: ReadingSource): List<Pair<String, String>> {
        val text = site.discover
        if (text.startsWith("["))
            return runCatching {
                    JSONArray(text).objects().map { it.field("title") to it.field("url") }
                }
                .getOrDefault(emptyList())
        return text
            .split(Regex("&&|\\n"))
            .mapNotNull { line ->
                if ("::" in line)
                    line.substringBefore("::").trim() to line.substringAfter("::").trim()
                else if (line.startsWith("http") || line.startsWith('/')) "发现" to line else null
            }
            .distinct()
    }

    // GPL-3.0-only. Adapted 2026-12-14 from AnalyzeUrl.kt in HapeLee/legado-with-MD3
    // c42f954830ab2c36ca411dc75d88ccf590ab8ce1. Handle static per-page alternatives after expansion.
    private val pagePattern=Regex("<([^<>]*,[^<>]*)>")
    internal fun expand(template:String,key:String,page:Int,charset:String,base:String):String {
        require(page>=1)
        val material=template.replace("{{key}}",URLEncoder.encode(key,charset).replace("+","%20"))
            .replace("{{page}}",page.toString()).replace("{{baseUrl}}",base.trimEnd('/'))
        return pagePattern.replace(material) { match ->
            val choices=match.groupValues[1].split(',')
            choices[minOf(choices.lastIndex,page-1)].trim()
        }
    }

    suspend fun search(
        c: Context,
        site: ReadingSource,
        key: String,
        page: Int,
        choice: String,
    ): Listing {
        val step = if (choice.isEmpty()) ReadingStep.SEARCH else ReadingStep.DISCOVER
        step.requireReady(c,site)
        val source = choice.ifEmpty { site.search }
        require(source.isNotEmpty()) { "请先选择发现分类，或添加搜索入口" }
        // A next-page URL may come from a website. Only the original, saved template
        // or a saved discovery entry can contain executable instructions.
        val template = RuleScript.use(c,site,site.url,key,page,step) { js ->
            if (js==null) source else {
                require(choice.isBlank() || explore(site).any { it.second==choice } ||
                    (!marker.containsMatchIn(choice) && "{{" !in choice)) { "页面地址不能包含脚本" }
                val code=script(source)
                if (code!=null) {
                    val input=expand(code.prefix,key,page,"UTF-8",site.url)
                    js.run(code.body,input)?.toString().orEmpty()+code.suffix
                } else expression.replace(source) { token ->
                    val body=token.groupValues[1].trim()
                    if (body in setOf("key","page","baseUrl")) "{{"+body+"}}"
                    else js.run(body,"")?.toString().orEmpty()
                }
            }
        }
        check(template)
        val request=RuleRequests.prepare(site,template,key,page)
        val result=BookNet.document(c,site,request.url,request.body,
            headers=request.headers,encoding=request.charset)
        val found = RuleScript.use(c,site,result.url,key,page,step) { js ->
            searchResults(result, site, choice.isNotEmpty(),js,key,page)
        }
        return Listing(
            found,
            next = if (found.isNotEmpty() && (source.contains("{{page}}") || (site.needsScript && source.contains("page")) ||
                pagePattern.findAll(template).any { it.groupValues[1].count { ch -> ch==',' } >= page })) "page" else "",
            caption = site.name,
        )
    }

    fun toc(page: DocumentPage, site: ReadingSource, js:RuleScript?=null): Pair<List<WebChapter>, String> {
        val root = parse(page)
        val rule = site.ruleToc
        val scope=RuleFields(root,page.url,js)
        val selector=scope.declare(rule.field("chapterList").removePrefix("-"))
        val list=if(selector.startsWith(":")) CaptureRules.rows(page.text,selector) else nodes(root,selector,js)
        val chapters =
            list.mapNotNull { row ->
                val fields=scope.row(row)
                val title=fields.first(rule.field("chapterName"))
                val path=fields.first(rule.field("chapterUrl"))
                if(title.isBlank() || path.isBlank()) return@mapNotNull null
                val url = absolute(page.url, path)
                if (url.isBlank()) null else WebChapter(title.take(160), url)
            }
        return chapters to
            absolute(page.url, scope.first(rule.field("nextTocUrl")))
    }

    private fun detailFields(page:DocumentPage,all:Any,rules:JSONObject,js:RuleScript?):RuleFields {
        val scope=RuleFields(all,page.url,js)
        val init=scope.declare(rules.field("init"))
        if(init.isBlank()) return scope
        return nodes(all,init,js).firstOrNull()?.let { scope.row(it) } ?: scope
    }

    internal fun profile(page:DocumentPage,site:ReadingSource,js:RuleScript?=null):BookProfile {
        val all=parse(page)
        val rules=site.ruleInfo
        val scope=detailFields(page,all,rules,js)
        fun field(name:String)=scope.first(rules.field(name)).trim()
        val name=field("name").ifEmpty {
            (all as? Element)?.let {it.selectFirst("h1")?.text()?:it.selectFirst("title")?.text()}.orEmpty()
        }
        require(name.isNotBlank()){"书源没有解析到书名，请切换书源或补充详情规则"}
        val hit=ShelfHit(name.take(180),field("author").take(160),page.url,field("intro").take(8192),
            cover=absolute(page.url,field("coverUrl")),latest=field("lastChapter").take(180),words=field("wordCount").take(50))
        val link=field("tocUrl")
        return BookProfile(hit,if(link.isBlank())page.url else absolute(page.url,link).ifBlank {page.url})
    }

    suspend fun details(c:Context,site:ReadingSource,url:String,bookId:String=""):BookProfile=ReadingJournal.measure(ReadingStep.INFO,site,bookId) {
        withContext(Dispatchers.IO) {
            ReadingStep.INFO.requireReady(c,site)
            val page=BookNet.document(c,site,url)
            RuleScript.use(c,site,page.url,step=ReadingStep.INFO,bookId=bookId){js->profile(page,site,js)}
        }
    }

    suspend fun chapters(c: Context, site: ReadingSource, book: String,bookId:String=""): List<WebChapter> = ReadingJournal.measure(ReadingStep.TOC,site,bookId) {
        withContext(Dispatchers.IO) {
            ReadingStep.INFO.requireReady(c,site)
            ReadingStep.TOC.requireReady(c,site)
            val info = BookNet.document(c, site, book)
            val from = RuleScript.use(c,site,info.url,step=ReadingStep.INFO,bookId=bookId) { js ->
                val rule=site.ruleInfo
                val target=rule.field("tocUrl")
                if(target.isBlank()) "" else {
                    val fields=detailFields(info,parse(info),rule,js)
                    // Some sources set ID variables as a side effect of extracting the name.
                    if(target.contains("@get:",true)) {
                        for(key in listOf("name","author","intro","lastChapter","coverUrl","wordCount"))
                            rule.field(key).takeIf { it.contains("@put:",true) }?.let { fields.declare(it) }
                    }
                    fields.first(target)
                }
            }
            var page =
                if (from.isNullOrBlank() || absolute(info.url, from) == info.url) info
                else BookNet.document(c, site, absolute(info.url, from))
            val visited = mutableSetOf<String>()
            val output = mutableListOf<WebChapter>()
            while (visited.add(page.url)) {
                require(visited.size <= 100 && output.size < 30000) { "目录过长，请缩小书源返回范围" }
                val (items, next) = RuleScript.use(c,site,page.url,step=ReadingStep.TOC,bookId=bookId) { js -> toc(page, site, js) }
                output.addAll(items)
                if (next.isEmpty() || next in visited) break
                delay(420)
                page = BookNet.document(c, site, next)
            }
            require(output.isNotEmpty()) { "未能解析章节，请检查目录规则" }
            output
                .distinctBy { it.url }
                .let { if (site.ruleToc.field("chapterList").startsWith("-")) it.reversed() else it }
        }
    }

    fun segment(page: DocumentPage, site: ReadingSource, js:RuleScript?=null): Segment {
        val root = parse(page)
        val rule = site.ruleContent
        val fields=RuleFields(root,page.url,js)
        val raw = fields.read(rule.field("content"),true)
        var text = raw.joinToString("\n")
        if (text.contains(Regex("<(?:p|div|br|span|body)\\b", RegexOption.IGNORE_CASE))) {
            val doc = Jsoup.parse(text)
            doc.select("script,style,noscript").remove()
            doc.select("p,div").forEach { it.appendText("\n") }
            text = doc.body().wholeText()
        }
        text =
            replaced(text, rule.field("replaceRegex"))
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
        val images =
            if (site.comic)
                raw.flatMap { value ->
                        if (value.contains("<img", true))
                            Jsoup.parse(value).select("img").map { im ->
                                im.attr("data-original")
                                    .ifBlank { im.attr("data-src") }
                                    .ifBlank { im.attr("src") }
                            }
                        else value.split('\n')
                    }
                    .map { absolute(page.url, it.trim()) }
                    .filter { it.isNotEmpty() }
                    .distinct()
            else emptyList()
        return Segment(
            text,
            images,
            absolute(page.url, fields.first(rule.field("nextContentUrl"))),
        )
    }

    suspend fun read(
        c: Context,
        site: ReadingSource,
        chapter: WebChapter,
        stop: Set<String>,
        bookId:String="",
    ): Segment = ReadingJournal.measure(ReadingStep.BODY,site,bookId) {
        withContext(Dispatchers.IO) {
            val visited = mutableSetOf<String>()
            val text = StringBuilder()
            val images = mutableListOf<String>()
            var next = chapter.url
            while (next.isNotBlank() && visited.add(next)) {
                require(visited.size <= 60 && text.length <= 2000000 && images.size < 4000) { "单章分页过多" }
                ReadingStep.BODY.requireReady(c,site)
                val document = BookNet.document(c, site, next)
                val part = RuleScript.use(c,site,document.url,step=ReadingStep.BODY,bookId=bookId) { js -> segment(document,site,js) }
                if (site.comic) images += part.images else text.appendLine(part.body)
                next = part.next
                if (next in stop || next.isBlank()) break
                delay(420)
            }
            require(if (site.comic) images.isNotEmpty() else text.isNotBlank()) {
                "未解析到正文。请检查书源，或确认本章是否需要登录。"
            }
            Segment(text.toString().trim(), images.distinct())
        }
    }
}
