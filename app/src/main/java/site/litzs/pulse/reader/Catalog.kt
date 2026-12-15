package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import site.litzs.pulse.data.*

internal object Catalog {
    val guten =
        ReadingSource(
            JSONObject()
                .put("bookSourceUrl", "https://gutendex.com/books/?languages=zh")
                .put("bookSourceName", "中文公共书目")
                .put("pulseType", "guten")
        )
    private val mime =
        mapOf(
            "application/epub+zip" to "epub",
            "application/pdf" to "pdf",
            "text/plain" to "txt",
            "application/x-mobipocket-ebook" to "mobi",
            "application/x-cbr" to "",
            "application/vnd.comicbook+zip" to "cbz",
            "application/x-cbz" to "cbz",
            "application/x-fictionbook+xml" to "fb2",
            "text/markdown" to "md",
        )

    private fun format(type: String, url: String) =
        mime[type.substringBefore(';')]
            ?: url.substringBefore('?')
                .substringAfterLast('.')
                .lowercase()
                .takeIf { it in BookFiles.formats }
                .orEmpty()

    private fun clean(value: String) = Jsoup.parse(value).text().take(400)

    private fun resolve(base: String, href: String): String {
        val tokens =
            href
                .replace("{?searchTerms}", "?search={searchTerms}")
                .replace("{searchTerms}", "PULSESEARCH")
        return absolute(base, tokens).replace("PULSESEARCH", "{searchTerms}")
    }

    fun query(page: String, words: String, num: Int = 1): String =
        page
            .replace("{{key}}", encode(words))
            .replace("{searchTerms}", encode(words))
            .replace("{{page}}", num.toString())
            .replace("{?query}", "?query=" + encode(words))

    fun parseOPDS(page: DocumentPage): Listing {
        val text = page.text.trim()
        if (text.startsWith('{')) return parseJson(page)
        val doc = Jsoup.parse(text, page.url, Parser.xmlParser())
        fun Element.part(tag: String) =
            children().firstOrNull { it.tagName().substringAfter(':') == tag }
        fun Element.links() = children().filter { it.tagName().substringAfter(':') == "link" }
        fun Element.target() = resolve(page.url, attr("href"))
        val feed =
            doc.children().firstOrNull {
                it.tagName().substringAfter(':') in setOf("feed", "entry", "OpenSearchDescription")
            } ?: error("没有找到 OPDS 目录")
        if (feed.tagName().endsWith("OpenSearchDescription")) {
            val pattern =
                feed
                    .select("Url[template]")
                    .firstOrNull {
                        it.attr("type").contains("atom") || it.attr("type").contains("opds")
                    }
                    ?.attr("template")
                    .orEmpty()
            return Listing(emptyList(), search = resolve(page.url, pattern))
        }
        val entries =
            if (feed.tagName().endsWith("entry")) listOf(feed)
            else feed.children().filter { it.tagName().substringAfter(':') == "entry" }
        val list =
            entries.mapNotNull { el ->
                val title = el.part("title")?.text().orEmpty()
                val links = el.links()
                val file =
                    links
                        .filter {
                            it.attr("rel").let { r ->
                                r.isEmpty() ||
                                    r.endsWith("/acquisition") ||
                                    r.endsWith("/open-access") ||
                                    r == "enclosure"
                            }
                        }
                        .firstOrNull { format(it.attr("type"), it.attr("href")).isNotEmpty() }
                val link =
                    file
                        ?: links.firstOrNull {
                            it.attr("type").contains("atom") || it.attr("type").contains("opds")
                        }
                        ?: return@mapNotNull null
                ShelfHit(
                    title,
                    el.part("author")?.part("name")?.text().orEmpty(),
                    link.target(),
                    clean(el.part("summary")?.text() ?: el.part("content")?.text().orEmpty()),
                    if (file != null) format(link.attr("type"), link.attr("href")) else "",
                    links.firstOrNull { it.attr("rel").contains("/image") }?.target().orEmpty(),
                    file == null,
                )
            }
        val top = feed.links()
        val search = top.firstOrNull { it.attr("rel") == "search" }
        val pattern = search?.target().orEmpty()
        return Listing(
            list,
            top.firstOrNull { it.attr("rel") == "next" }?.target().orEmpty(),
            pattern,
            feed.part("title")?.text().orEmpty(),
        )
    }

    private fun parseJson(page: DocumentPage): Listing {
        val j = JSONObject(page.text)
        fun JSONObject.links(key: String = "links") = optJSONArray(key)?.objects().orEmpty()
        fun JSONObject.rel(needle: String) =
            field("rel") == needle ||
                optJSONArray("rel")?.let { a ->
                    (0 until a.length()).any { a.optString(it) == needle }
                } == true
        fun JSONObject.url() = resolve(page.url, field("href"))
        val hits = mutableListOf<ShelfHit>()
        fun add(feed: JSONObject) {
            feed.links("navigation").forEach { item ->
                if (item.field("href").isNotBlank())
                    hits.add(ShelfHit(item.field("title"), url = item.url(), sub = true))
            }
            val pubs =
                if (feed.has("publications")) feed.links("publications")
                else if (feed.has("metadata")) listOf(feed) else emptyList()
            for (pub in pubs) {
                val meta = pub.obj("metadata")
                val name = meta.field("title")
                val author =
                    when (val a = meta.opt("author")) {
                        is JSONArray ->
                            (0 until a.length()).joinToString("、") {
                                a.optJSONObject(it)?.field("name") ?: a.optString(it)
                            }
                        is JSONObject -> a.field("name")
                        else -> meta.field("author")
                    }
                val link =
                    pub.links().firstOrNull { l ->
                        listOf(
                                "http://opds-spec.org/acquisition",
                                "http://opds-spec.org/acquisition/open-access",
                                "https://opds-spec.org/acquisition",
                                "https://opds-spec.org/acquisition/open-access",
                            )
                            .any { l.rel(it) } &&
                            format(l.field("type"), l.field("href")).isNotEmpty()
                    } ?: continue
                hits.add(
                    ShelfHit(
                        name,
                        author,
                        link.url(),
                        clean(meta.field("description")),
                        format(link.field("type"), link.field("href")),
                        pub.links("images").firstOrNull()?.url().orEmpty(),
                    )
                )
            }
        }
        add(j)
        j.links("groups").forEach { add(it) }
        return Listing(
            hits,
            j.links().firstOrNull { it.rel("next") }?.url().orEmpty(),
            j.links().firstOrNull { it.rel("search") }?.url().orEmpty(),
            j.obj("metadata").field("title"),
        )
    }

    fun gutenberg(page: DocumentPage): Listing {
        val j = JSONObject(page.text)
        val items =
            j.getJSONArray("results").objects().mapNotNull { record ->
                if (record.optBoolean("copyright", true)) return@mapNotNull null
                val files = record.obj("formats")
                val pair =
                    listOf(
                            "application/epub+zip",
                            "text/plain; charset=utf-8",
                            "application/x-mobipocket-ebook",
                        )
                        .firstNotNullOfOrNull { type ->
                            files
                                .field(type)
                                .takeIf { it.startsWith("https://") }
                                ?.let { it to format(type, it) }
                        } ?: return@mapNotNull null
                ShelfHit(
                    record.field("title"),
                    record
                        .optJSONArray("authors")
                        ?.objects()
                        ?.joinToString("、") { it.field("name") }
                        .orEmpty(),
                    pair.first,
                    record.optJSONArray("summaries")?.optString(0).orEmpty().take(400),
                    pair.second,
                )
            }
        return Listing(
            items,
            next = j.field("next").replaceFirst("http://", "https://"),
            caption = "Gutendex · 中文书目",
        )
    }

    suspend fun find(
        c: Context,
        site: ReadingSource,
        words: String = "",
        page: String = "",
        num: Int = 1,
    ): Listing = ReadingJournal.measure(
        if(site.mode=="legado" && page.isNotEmpty())ReadingStep.DISCOVER else ReadingStep.SEARCH, site
    ) {
        withContext(Dispatchers.IO) {
            require(site.enabled) { "书源未启用" }
            if (site.mode == "guten") {
                val url =
                    page.ifBlank {
                        site.url + if (words.isNotBlank()) "&search=" + encode(words) else ""
                    }
                return@withContext gutenberg(BookNet.document(c, site, url))
            }
            if (site.mode == "legado") return@withContext WebRules.search(c, site, words, num, page)
            var url =
                page.ifBlank {
                    if (words.isNotEmpty() && site.search.isNotEmpty())
                        absolute(site.url, query(site.search, words))
                    else site.url
                }
            var result = parseOPDS(BookNet.document(c, site, url))
            if (words.isNotBlank() && page.isEmpty() && site.search.isBlank()) {
                var template = result.search
                if (template.isNotBlank() && !template.contains("{"))
                    template = parseOPDS(BookNet.document(c, site, template)).search
                if (template.isNotBlank()) {
                    url = query(template, words)
                    result = parseOPDS(BookNet.document(c, site, url))
                } else
                    result =
                        result.copy(
                            items =
                                result.items.filter {
                                    (it.title + " " + it.author).contains(words, true)
                                },
                            caption = "当前目录筛选",
                        )
            }
            result
        }
    }

    /**
     * The caller supplies a set of explicitly checked sources. One offline catalog cannot hold up
     * the others.
     */
    suspend fun federated(
        c: Context,
        sites: List<ReadingSource>,
        term: String,
        onResult: (ReadingSource, Listing?, Exception?) -> Unit,
    ) = coroutineScope {
        val use = withContext(Dispatchers.Default) {
            sites.distinctBy { it.id }.filter {
                it.participation(c)==Participation.READY
            }
        }
        require(term.isNotBlank() && use.isNotEmpty()) { "请填写关键词并选择可搜索的书源" }
        // A full subscription can contain thousands of sources. Keep only three live jobs,
        // including queued work, and serialize result delivery on the caller's dispatcher.
        val next = java.util.concurrent.atomic.AtomicInteger(0)
        val deliver = kotlinx.coroutines.sync.Mutex()
        repeat(minOf(3,use.size)) {
            launch {
                while (isActive) {
                    val site = use.getOrNull(next.getAndIncrement()) ?: break
                    val outcome = try {
                        find(c,site,term) to null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null to e
                    }
                    ensureActive()
                    deliver.withLock { onResult(site,outcome.first,outcome.second) }
                }
            }
        }
        Unit
    }

    suspend fun download(c: Context, site: ReadingSource, hit: ShelfHit): String =
        withContext(Dispatchers.IO) {
            require(hit.file in BookFiles.formats)
            val tmp = File.createTempFile("remote-", "." + hit.file, c.cacheDir)
            try {
                BookNet.download(c, site, hit.url, tmp)
                val status =
                    ReaderStore.importBook(c, Uri.fromFile(tmp), hit.title + "." + hit.file)
                if (status.startsWith("已导入") && hit.author.isNotBlank()) {
                    val v = ReaderStore.current(c)
                    if (v != null && v.author.isBlank()) {
                        ReaderStore.write(c, v.copy(author = hit.author.take(110)))
                        ReaderStore.updated(c)
                    }
                }
                status
            } finally {
                tmp.delete()
            }
        }
}
