package site.litzs.pulse.rss

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import org.jsoup.safety.Safelist
import site.litzs.pulse.data.PulseServiceError
import site.litzs.pulse.data.RssEntry

internal data class ReaderContent(
    val html: String, val summary: String, val images: List<String>, val truncated: Boolean,
) {
    override fun toString() = "ReaderContent(private)"
}

private val allowedText = Safelist.none().addTags(
    "p","div","br","hr","h1","h2","h3","h4","h5","h6","ol","ul","li","blockquote",
    "pre","code","b","strong","em","i","s","del","table","tr","th","td","tbody","thead","a",
    "figure","figcaption",
).addAttributes("a", "href").addProtocols("a", "href", "https")
    .addAttributes("figure", "data-media", "data-url", "data-label")

/** A reference is inert even when stored offline. It is never a URL for the signed transport. */
internal data class ReaderFigure(val type: String, val url: String, val label: String) {
    fun element(): Element = Element("figure").attr("data-media", type)
        .attr("data-url", url).attr("data-label", label)
    override fun toString() = "ReaderFigure(private)"
}

internal fun readerFigure(type: String, raw: String, alt: String): ReaderFigure? {
    if (type !in setOf("image", "video", "audio")) return null
    val url = httpsSource(raw)
    val host = url.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return null
    if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
        host.contains(':') || host.all { it.isDigit() || it == '.' } || host.startsWith("0x")) return null
    val label = alt.take(160).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }.trim()
    return ReaderFigure(type, url, label)
}

internal fun readerContent(original: String, base: String, fullPage: Boolean = false): ReaderContent {
    val cap = if (fullPage) 360_000 else 48_000
    val doc = Jsoup.parse(original.take(cap * 2), base)
    doc.select("script,style,noscript,template,iframe,object,form,svg,canvas,[hidden],[aria-hidden=true]").remove()
    doc.select("[style]").asSequence().filter { node ->
        val style = node.attr("style").lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
        "display:none" in style || "visibility:hidden" in style || "opacity:0;" in style || style.endsWith("opacity:0")
    }.forEach { it.remove() }
    if (fullPage) doc.select("header,footer,nav,aside,button,[role=banner],[role=navigation],[role=dialog]").remove()
    val body = if (fullPage) doc.select("article,[itemprop=articleBody],main,[role=main]")
        .maxByOrNull { it.text().length } ?: doc.body() else doc.body()
    // Only our own inert placeholders survive. Keep surrounding captions and paragraph order.
    body.select("figure").forEach { it.unwrap() }
    val images = linkedSetOf<String>()
    var references = 0
    for (node in body.select("img,video,audio")) {
        if (references >= 16) break
        val image = node.tagName() == "img"
        if (image && listOf("width", "height").any {
                (node.attr(it).trim().removeSuffix("px").toIntOrNull() ?: 3) in 0..2
            }) continue
        val raw = node.attr("data-src").ifBlank { node.attr("src") }.ifBlank {
            node.selectFirst("source[src]")?.attr("src").orEmpty()
        }
        val ref = readerFigure(if (image) "image" else node.tagName(), resolveHttpsSource(base, raw),
            node.attr("alt").ifBlank { node.attr("title") }) ?: continue
        node.replaceWith(ref.element())
        if (image) images.add(ref.url)
        references++
    }
    for (node in body.select("a[href]")) {
        val url = resolveHttpsSource(base, node.attr("href"))
        if (url.isEmpty()) node.removeAttr("href") else node.attr("href", url)
    }
    doc.outputSettings().prettyPrint(false)
    val safe = Jsoup.clean(body.html(), "", allowedText, Document.OutputSettings().prettyPrint(false))
    return ReaderContent(safe.take(cap), body.text().take(480), images.toList(), original.length > cap * 2 || safe.length > cap)
}

internal fun articleAuthor(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return Jsoup.parseBodyFragment(raw.take(512)).text().take(120)
        .takeUnless { '@' in it || "://" in it }.orEmpty()
}

internal data class ParsedFeed(val name: String, val rows: List<RssEntry>)

internal object FeedDocument {
    private fun timestamp(value: String): Long {
        val input = value.trim().take(96)
        return runCatching { Instant.parse(input).epochSecond }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(input).toEpochSecond() }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(input, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() }
                .getOrDefault(0L)
    }

    private fun entry(
        source: Long, rawId: String, title: String, link: String, date: String, body: String,
        base: String, image: String, author: String?,
    ): RssEntry {
        val url = articleUrl(link)
        val text = readerContent(body, url.ifBlank { base })
        val cleanTitle = Jsoup.parseBodyFragment(title.take(2048)).text().take(240)
        val id = rawId.trim().ifBlank { url }.ifBlank { cleanTitle + "\n" + date }
            .ifBlank { text.summary }.ifBlank { "untitled" }
        return RssEntry(readerScope("local-item", source.toString(), id), source, cleanTitle.ifBlank { "无标题" },
            url, timestamp(date).coerceIn(0, 253402300799L), text.summary, true, false, text.html,
            httpsSource(image).ifBlank { text.images.firstOrNull().orEmpty() }.ifBlank { null }, text.truncated,
            articleAuthor(author))
    }

    private fun Element.part(vararg names: String): Element? =
        names.firstNotNullOfOrNull { name -> children().firstOrNull { it.tagName().equals(name, true) } }

    fun parse(raw: String, source: ReaderSource): ParsedFeed {
        require(source.id > 0 && raw.length in 1..4_194_304)
        val input = raw.trimStart('\uFEFF', ' ', '\n', '\t', '\r')
        if (input.startsWith("{")) {
            val feed = JSONObject(input)
            require(feed.optString("version").startsWith("https://jsonfeed.org/version/"))
            val items = feed.getJSONArray("items")
            val entries = List(minOf(items.length(), 200)) { i ->
                val item = items.getJSONObject(i)
                entry(source.id, item.optString("id"), item.optString("title"), item.optString("url"),
                    item.optString("date_published"), item.optString("content_html")
                        .ifBlank { item.optString("content_text") }.ifBlank { item.optString("summary") },
                    source.address, item.optString("image"),
                    (item.optJSONArray("authors")?.optJSONObject(0) ?: item.optJSONObject("author"))?.optString("name"))
            }
            return ParsedFeed(feed.optString("title").take(256), entries.distinctBy { it.id })
        }
        require(!Regex("<!\\s*(?:DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(input))
        val doc = Jsoup.parse(input, source.address, Parser.xmlParser())
        val root = doc.children().firstOrNull() ?: throw PulseServiceError("未发现可用的 RSS 或 Atom 内容")
        val channel = when (root.tagName().lowercase(Locale.ROOT)) {
            "feed" -> root
            "rss", "rdf:rdf" -> root.part("channel")
            else -> null
        } ?: throw PulseServiceError("未发现可用的 RSS 或 Atom 内容")
        val items = if (root.tagName().equals("rdf:rdf", true)) root.children() else channel.children()
        val rows = items.asSequence().filter { it.tagName().lowercase(Locale.ROOT) in setOf("item", "entry") }
            .take(200).map { item ->
                val link = item.children().firstOrNull { it.tagName() == "link" &&
                    it.attr("rel").lowercase(Locale.ROOT) in setOf("", "alternate") }
                val href = link?.attr("href")?.ifBlank { link.text() }.orEmpty()
                val url = if (href.isBlank()) "" else source.address.toHttpUrlOrNull()?.resolve(href)?.toString().orEmpty()
                val node = item.part("content:encoded", "content", "description", "summary")
                val body = if (node == null) "" else if (node.children().isEmpty()) node.wholeText() else node.html()
                val thumb = item.part("media:thumbnail", "media:content", "enclosure")
                val image = thumb?.takeIf { it.tagName() == "media:thumbnail" || it.attr("type").startsWith("image/") }
                    ?.let { resolveHttpsSource(source.address, it.attr("url")) }.orEmpty()
                entry(source.id, item.part("guid", "id")?.text().orEmpty(), item.part("title")?.text().orEmpty(),
                    url, item.part("published", "pubDate", "dc:date", "updated")?.text().orEmpty(),
                    body, source.address, image,
                    item.part("dc:creator", "author")?.let { it.part("name")?.text() ?: it.text() })
            }.distinctBy { it.id }.toList()
        return ParsedFeed(channel.part("title")?.text().orEmpty().take(256), rows)
    }
}
