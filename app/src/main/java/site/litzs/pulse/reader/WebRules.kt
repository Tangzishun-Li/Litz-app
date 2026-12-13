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

/** Declarative subset of Legado rules. Unknown scripting is rejected instead of being evaluated. */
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

    private fun json(root: Any, key: String): List<Any> {
        val path =
            key.replace(Regex("(?i)^@?json:"), "")
                .removePrefix("$")
                .replace(Regex("\\[['\"]([^'\"]+)['\"]\\]"), ".$1")
                .replace(Regex("\\[(-?\\d+|\\*)\\]"), ".$1")
                .trim('.')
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

    private fun nodes(root: Any, rule: String): List<Any> {
        check(rule)
        for (alt in rule.parts("||")) {
            val results=alt.parts("&&").flatMap { block ->
                interleave(block.parts("%%").map { item ->
                    val r=item.trim().replace(Regex("(?i)^@?css:"), "")
                    when {
                        r.isEmpty() -> emptyList()
                        root !is Element -> json(root,r)
                        r.startsWith("//") || r.startsWith("@xpath:",true) ->
                            root.selectXpath(r.replace(Regex("(?i)^@xpath:"),"")).toList()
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

    private fun values(root: Any, rule: String, html: Boolean = false): List<String> {
        if (rule.isBlank()) return emptyList()
        check(rule)
        for (alt in rule.parts("||")) {
            val output = interleave(alt.parts("%%").map { group ->
                group.parts("&&").flatMap { item ->
                    val core = item.substringBefore("##").trim()
                    val re = item.substringAfter("##", "")
                    val values =
                        when {
                            root !is Element -> json(root, core).map { it.toString() }
                            core.startsWith("http://") || core.startsWith("https://") ->
                                listOf(core)
                            else -> {
                                var simple = core.replace(Regex("(?i)^@?css:"), "")
                                val xpath =
                                    simple.startsWith("@xpath:", true) || simple.startsWith("//")
                                val attr: String
                                val nodes: List<Element>
                                if (xpath) {
                                    simple = simple.replace(Regex("(?i)^@xpath:"), "")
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
    ): List<ShelfHit> {
        val rules =
            if (explore && site.raw.obj("ruleExplore").length() > 0) site.raw.obj("ruleExplore")
            else site.ruleSearch
        val r = rules.field("bookList")
        require(r.isNotBlank()) { "找不到列表规则" }
        val list = nodes(parse(page), r.removePrefix("-"))
        return (if (r.startsWith('-')) list.reversed() else list)
            .take(350)
            .mapNotNull { row ->
                fun read(key: String) = values(row, rules.field(key)).firstOrNull().orEmpty()
                val title = read("name")
                val ref =
                    absolute(
                        page.url,
                        read("bookUrl").ifBlank {
                            (row as? Element)?.selectFirst("a[href]")?.attr("href").orEmpty()
                        },
                    )
                if (title.isEmpty() || ref.isEmpty()) return@mapNotNull null
                ShelfHit(
                    title.take(120),
                    read("author").take(90),
                    ref,
                    read("intro").take(500),
                    cover = absolute(page.url, read("coverUrl")),
                    latest = read("lastChapter").take(140),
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
            .take(80)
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
        val template = choice.ifEmpty { site.search }
        require(template.isNotEmpty()) { "请先选择发现分类，或添加搜索入口" }
        check(template)
        val split =
            Regex(
                    ",\\s*\\{(?=\\s*['\"]?(?:method|headers|body|charset|webView|type))",
                    RegexOption.IGNORE_CASE,
                )
                .find(template)
        val request =
            if (split != null) JSONObject(template.substring(split.range.last)) else JSONObject()
        require(!request.optBoolean("webView")) { "本书源需要网页脚本" }
        val charset = request.field("charset").ifBlank { "UTF-8" }
        require(charset.uppercase() in setOf("UTF-8", "UTF8", "GBK", "GB18030", "GB2312")) {
            "搜索编码暂不支持"
        }
        fun apply(s: String): String = expand(s,key,page,charset,site.url)
        val link = apply(if (split == null) template else template.take(split.range.first))
        require(!link.contains("{{")) { "此搜索模板需要动态规则" }
        val data=if (request.field("method").equals("POST",true)) apply(request.field("body")) else null
        require(data?.contains("{{")!=true) { "此搜索模板需要动态规则" }
        val result =
            BookNet.document(
                c,
                site,
                absolute(site.url, link),
                data,
            )
        val found = searchResults(result, site, choice.isNotEmpty())
        return Listing(
            found,
            next = if (found.isNotEmpty() && (template.contains("{{page}}") ||
                pagePattern.findAll(template).any { it.groupValues[1].count { ch -> ch==',' } >= page })) "page" else "",
            caption = site.name,
        )
    }

    fun toc(page: DocumentPage, site: ReadingSource): Pair<List<WebChapter>, String> {
        val root = parse(page)
        val rule = site.ruleToc
        val list = nodes(root, rule.field("chapterList").removePrefix("-"))
        val chapters =
            list.mapNotNull { row ->
                val title =
                    values(row, rule.field("chapterName")).firstOrNull() ?: return@mapNotNull null
                val path =
                    values(row, rule.field("chapterUrl")).firstOrNull() ?: return@mapNotNull null
                val url = absolute(page.url, path)
                if (url.isBlank()) null else WebChapter(title.take(160), url)
            }
        return chapters to
            absolute(page.url, values(root, rule.field("nextTocUrl")).firstOrNull().orEmpty())
    }

    suspend fun chapters(c: Context, site: ReadingSource, book: String): List<WebChapter> = withContext(Dispatchers.IO) {
        val info = BookNet.document(c, site, book)
        val from = values(parse(info), site.ruleInfo.field("tocUrl")).firstOrNull()
        var page =
            if (from.isNullOrBlank() || absolute(info.url, from) == info.url) info
            else BookNet.document(c, site, absolute(info.url, from))
        val visited = mutableSetOf<String>()
        val output = mutableListOf<WebChapter>()
        while (visited.add(page.url)) {
            require(visited.size <= 100 && output.size < 30000) { "目录过长，请缩小书源返回范围" }
            val (items, next) = toc(page, site)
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

    fun segment(page: DocumentPage, site: ReadingSource): Segment {
        val root = parse(page)
        val rule = site.ruleContent
        val raw = values(root, rule.field("content"), true)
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
            absolute(page.url, values(root, rule.field("nextContentUrl")).firstOrNull().orEmpty()),
        )
    }

    suspend fun read(
        c: Context,
        site: ReadingSource,
        chapter: WebChapter,
        stop: Set<String>,
    ): Segment = withContext(Dispatchers.IO) {
        val visited = mutableSetOf<String>()
        val text = StringBuilder()
        val images = mutableListOf<String>()
        var next = chapter.url
        while (next.isNotBlank() && visited.add(next)) {
            require(visited.size <= 60 && text.length <= 2000000 && images.size < 4000) { "单章分页过多" }
            val part = segment(BookNet.document(c, site, next), site)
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
