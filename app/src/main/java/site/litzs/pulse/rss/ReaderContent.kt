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

// A feed item can be a multi-project digest. These are inert references, not a fetch budget.
internal const val INLINE_FEED_IMAGE_LIMIT = 32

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

/** A reference is inert. Only a gateway image ID can select a resource at the fixed signed endpoint. */
internal data class ReaderFigure(val type: String, val url: String, val label: String) {
    fun element(): Element = Element("figure").attr("data-media", type)
        .attr("data-url", url).attr("data-label", label)
    override fun toString() = "ReaderFigure(private)"
}

internal fun readerFigure(type: String, raw: String, alt: String, gateway: Boolean = false): ReaderFigure? {
    if (type !in setOf("image", "video", "audio")) return null
    val label = GatewayImages.visible(alt).take(160).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }.trim()
    if (gateway && type == "image" && GatewayImages.id(raw) != null) return ReaderFigure(type, raw, label)
    val url = if (type == "image") ReaderWeb.address(raw, true) ?: return null else httpsSource(raw)
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (GatewayImages.embeddedIn(parsed)) return null
    val host = parsed.host.trimEnd('.')
    if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
        host.contains(':') || host.all { it.isDigit() || it == '.' } || host.startsWith("0x")) return null
    return ReaderFigure(type, url, label)
}

private val tinyImage = Regex("""(?:width|height):0*[012](?:px)?(?:[;!]|$)""")
private fun headingLabel(value: String) = value.trim().trimEnd('：', ':').trim()
internal fun isAiSummaryHeading(value: String): Boolean {
    val label = headingLabel(value)
    return label.equals("AI 摘要", true) || label.equals("AI摘要", true) || label.equals("AI Summary", true)
}

private fun isSummaryStart(value: String): Boolean {
    val label = headingLabel(value)
    return label == "摘要" || label.startsWith("摘要：") || label.startsWith("摘要:") || isAiSummaryHeading(label)
}

internal fun hasStructuredSource(value: String): Boolean {
    if (value.isBlank()) return false
    val doc = Jsoup.parseBodyFragment(value)
    val heading = doc.select("h1,h2,h3,h4,h5,h6").asSequence()
        .map { headingLabel(it.text()) }.firstOrNull { it.isNotEmpty() }
    if (heading != null) {
        if (isSummaryStart(heading)) return true
    } else {
        val lines = value.replace(Regex("(?i)<br\\s*/?>|</p>|</div>"), "\n")
            .replace(Regex("<[^>]+>"), "")
            .lineSequence().map(::headingLabel).filter { it.isNotEmpty() }.take(2).toList()
        if (lines.size == 2 && isSummaryStart(lines.first())) return true
    }
    // A plain summary label may precede the first HTML heading, or be supplied as Markdown.
    // Use the reader's exact section boundary before allowing automatic replacement.
    val prefix = doc.body().text().take(96)
    if (!prefix.contains("摘要") && !prefix.contains("summary", ignoreCase = true)) return false
    return readerSummarySection(readerText(value, markdown = true)) != null
}

internal fun isSolidotHost(host: String): Boolean {
    val value = host.lowercase()
    return value == "solidot.org" || value.endsWith(".solidot.org")
}

private fun hostOf(url: String): String = url.toHttpUrlOrNull()?.host.orEmpty().lowercase()

private fun isGcoresHost(host: String): Boolean {
    val value = host.lowercase()
    return value == "gcores.com" || value.endsWith(".gcores.com")
}

private fun isSspaiHost(host: String): Boolean {
    val value = host.lowercase()
    return value == "sspai.com" || value.endsWith(".sspai.com")
}

private fun isNoiseImage(raw: String): Boolean {
    val url = raw.toHttpUrlOrNull() ?: return false
    val host = url.host.lowercase()
    val path = ("/" + url.pathSegments.joinToString("/").trimStart('/')).lowercase()
    return host == "icon.zhiding.cn" || "/beian/" in path || path.endsWith("/beian.png") ||
        (isSolidotHost(host) && (path.startsWith("/images/btn/") || path == "/images/a7c7.png")) ||
        (isSspaiHost(host) && path.endsWith("/img-placeholder.png"))
}

private fun articleBody(doc: Document, host: String): Element? {
    val preferred = when {
        isSolidotHost(host) -> listOf("div.p_mainnew")
        isGcoresHost(host) -> listOf(".story-show .public-DraftEditor-content", ".story-show", ".md-RichEditor-editor")
        isSspaiHost(host) -> listOf(".article__main__content", ".article-body", "article")
        else -> emptyList()
    }
    for (selector in preferred)
        doc.select(selector).maxByOrNull { it.text().length }?.let { return it }
    return doc.select("article,[itemprop=articleBody],main,[role=main]").maxByOrNull { it.text().length }
}

private fun imageUrl(node: Element, base: String): String? {
    fun checked(raw: String) = ReaderWeb.address(resolveHttpsSource(base, raw), image = true)
    val preferred = sequenceOf("data-src", "data-original", "data-lazy-src", "src")
        .map { node.attr(it) }.firstOrNull { it.isNotBlank() }
    if (preferred != null) checked(preferred)?.let { return it }
    val candidates = node.attr("data-srcset").ifBlank { node.attr("srcset") }
        .ifBlank { node.parent()?.takeIf { it.tagName() == "picture" }?.selectFirst("source[srcset]")?.attr("srcset").orEmpty() }
    if (candidates.trimStart().startsWith("data:", true)) return null
    return candidates.splitToSequence(',').take(8).firstNotNullOfOrNull { checked(it.trim().substringBefore(' ')) }
}

internal fun readerContent(original: String, base: String, fullPage: Boolean = false): ReaderContent {
    val cap = if (fullPage) 360_000 else 48_000
    val doc = Jsoup.parse(original.take(cap * 2), base)
    doc.select("script,style,noscript,template,iframe,object,form,svg,canvas,[hidden],[aria-hidden=true]").remove()
    doc.select("[style]").asSequence().filter { node ->
        val style = node.attr("style").lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
        "display:none" in style || "visibility:hidden" in style || "opacity:0;" in style ||
            "opacity:0!" in style || style.endsWith("opacity:0") || tinyImage.containsMatchIn(style)
    }.forEach { it.remove() }
    val host = hostOf(base)
    val solidot = isSolidotHost(host)
    if (fullPage || solidot)
        doc.select("header,footer,nav,aside,button,[role=banner],[role=navigation],[role=dialog]").remove()
    if (solidot) {
        doc.select("#footer,#right,.btmnav,.combined_log,.nav-secondary,.headWraningBox,.pageGoBox,.e_reply,.icon_float,.ct_tittle")
            .remove()
    }
    val solidotBody = if (solidot) doc.select("div.p_mainnew").maxByOrNull { it.text().length } else null
    val body = solidotBody ?: if (fullPage) (articleBody(doc, host) ?: doc.body()) else doc.body()
    // Only our own inert placeholders survive. Keep surrounding captions and paragraph order.
    body.select("figure").forEach { it.unwrap() }
    val images = linkedSetOf<String>()
    var references = 0
    val referenceLimit = if (fullPage) 16 else INLINE_FEED_IMAGE_LIMIT
    for (node in body.select("img,video,audio")) {
        if (references >= referenceLimit) break
        val image = node.tagName() == "img"
        if (!image && references >= 16) continue
        if (image && listOf("width", "height").any {
                (node.attr(it).trim().lowercase(Locale.ROOT).removeSuffix("px").toIntOrNull() ?: 3) in 0..2
            }) continue
        val raw = if (image) imageUrl(node, base) ?: continue else node.attr("src").ifBlank {
            node.selectFirst("source[src]")?.attr("src").orEmpty()
        }
        if (image && isNoiseImage(raw)) continue
        val ref = readerFigure(if (image) "image" else node.tagName(), resolveHttpsSource(base, raw),
            node.attr("alt").ifBlank { node.attr("title") }) ?: continue
        node.replaceWith(ref.element())
        if (image) images.add(ref.url)
        references++
    }
    if (fullPage && images.isEmpty() && !solidot) {
        val raw = doc.selectFirst("meta[property=og:image],meta[name=twitter:image]")?.attr("content")
        if (!raw.isNullOrBlank()) ReaderWeb.address(resolveHttpsSource(base, raw), image = true)
            ?.takeUnless(::isNoiseImage)?.let(images::add)
    }
    for (node in body.select("a[href]")) {
        val url = resolveHttpsSource(base, node.attr("href"))
        if (url.isEmpty()) node.removeAttr("href") else node.attr("href", url)
    }
    doc.outputSettings().prettyPrint(false)
    fun cleanBody() = Jsoup.clean(body.html(), "", allowedText, Document.OutputSettings().prettyPrint(false))
    var safe = cleanBody()
    if (safe.length > cap && references > 16) {
        // Extra feed references must fit the existing cache budget without displacing text.
        var excess = safe.length - cap
        for (figure in body.select("figure").drop(16).asReversed()) {
            excess -= figure.outerHtml().length
            figure.remove()
            if (excess <= 0) break
        }
        images.clear()
        body.select("figure[data-media=image]").mapTo(images) { it.attr("data-url") }
        safe = cleanBody()
    }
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
        base: String, image: String, author: String?, icon: String?,
    ): RssEntry {
        val url = articleUrl(link)
        val text = readerContent(body, url.ifBlank { base })
        val cleanTitle = Jsoup.parseBodyFragment(title.take(2048)).text().take(240)
        val id = rawId.trim().ifBlank { url }.ifBlank { cleanTitle + "\n" + date }
            .ifBlank { text.summary }.ifBlank { "untitled" }
        return RssEntry(readerScope("local-item", source.toString(), id), source, cleanTitle.ifBlank { "无标题" },
            url, timestamp(date).coerceIn(0, 253402300799L), text.summary, true, false, text.html,
            ReaderWeb.address(resolveHttpsSource(url.ifBlank { base }, image), true) ?: text.images.firstOrNull(),
            text.truncated, articleAuthor(author), icon)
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
            val icon = ReaderWeb.icon(feed.optString("icon").ifBlank { feed.optString("favicon") },
                feed.optString("home_page_url"))
            val entries = List(minOf(items.length(), 200)) { i ->
                val item = items.getJSONObject(i)
                val files = item.optJSONArray("attachments")
                val cover = item.optString("image").ifBlank { item.optString("banner_image") }.ifBlank {
                    (0 until minOf(16, files?.length() ?: 0)).firstNotNullOfOrNull { index ->
                        val file = files?.optJSONObject(index)
                        if (file == null || !file.optString("mime_type").startsWith("image/")) null
                        else ReaderWeb.address(resolveHttpsSource(source.address, file.optString("url")), true)
                    }.orEmpty()
                }
                entry(source.id, item.optString("id"), item.optString("title"), item.optString("url"),
                    item.optString("date_published"), item.optString("content_html")
                        .ifBlank { item.optString("content_text") }.ifBlank { item.optString("summary") },
                    source.address, cover,
                    (item.optJSONArray("authors")?.optJSONObject(0) ?: item.optJSONObject("author"))?.optString("name"), icon)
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
        val logo = channel.part("icon", "logo", "image")?.let { it.part("url")?.text() ?: it.text() }.orEmpty()
        val site = channel.children().firstOrNull { it.tagName() == "link" && it.attr("rel") in setOf("", "alternate") }
        val icon = ReaderWeb.icon(resolveHttpsSource(source.address, logo), site?.let { it.attr("href").ifBlank { it.text() } })
        val rows = items.asSequence().filter { it.tagName().lowercase(Locale.ROOT) in setOf("item", "entry") }
            .take(200).map { item ->
                val link = item.children().firstOrNull { it.tagName() == "link" &&
                    it.attr("rel").lowercase(Locale.ROOT) in setOf("", "alternate") }
                val href = link?.attr("href")?.ifBlank { link.text() }.orEmpty()
                val url = if (href.isBlank()) "" else source.address.toHttpUrlOrNull()?.resolve(href)?.toString().orEmpty()
                val node = item.part("content:encoded", "content", "description", "summary")
                val body = if (node == null) "" else if (node.children().isEmpty()) node.wholeText() else node.html()
                val group = item.part("media:group")
                val image = (item.children().asSequence() + group?.children().orEmpty().asSequence()).firstNotNullOfOrNull { file ->
                    val rawImage = when (file.tagName()) {
                        "media:thumbnail" -> file.attr("url")
                        "media:content", "enclosure" -> file.attr("url").takeIf {
                            file.attr("medium") == "image" || file.attr("type").startsWith("image/")
                        }
                        "link" -> file.attr("href").takeIf {
                            file.attr("rel") == "enclosure" && file.attr("type").startsWith("image/")
                        }
                        else -> null
                    }
                    rawImage?.let { ReaderWeb.address(resolveHttpsSource(source.address, it), true) }
                }.orEmpty()
                entry(source.id, item.part("guid", "id")?.text().orEmpty(), item.part("title")?.text().orEmpty(),
                    url, item.part("published", "pubDate", "dc:date", "updated")?.text().orEmpty(),
                    body, source.address, image,
                    item.part("dc:creator", "author")?.let { it.part("name")?.text() ?: it.text() }, icon)
            }.distinctBy { it.id }.toList()
        return ParsedFeed(channel.part("title")?.text().orEmpty().take(256), rows)
    }
}
