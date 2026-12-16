package site.litzs.pulse.rss

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import site.litzs.pulse.data.PulseServiceError

internal data class ReaderSource(
    val title: String, val address: String, val folder: String = "",
    val notify: Boolean = false, val fullContent: Boolean = false, val browser: Boolean = false,
    val id: Long = 0, val stream: String = "", val category: String = "",
    val sourceIcon: String? = null,
) {
    override fun toString() = "ReaderSource(private)"
}

internal interface ReaderSubscriptions {
    val editable: Boolean
    suspend fun sources(): List<ReaderSource>
    suspend fun subscribe(rows: List<ReaderSource>)
    suspend fun edit(before: ReaderSource, after: ReaderSource?)
}

internal fun httpsSource(url: String): String {
    val address = articleUrl(url.trim())
    return address.takeIf { it.startsWith("https://") }.orEmpty()
}

// Jsoup's absUrl can drop user information before our credential check.
// Resolve the original attribute against the requested page, never an HTML <base>.
internal fun resolveHttpsSource(base: String, raw: String): String {
    val value = raw.trim()
    if (value.length !in 1..2048 || value.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return ""
    val url = value.toHttpUrlOrNull() ?: base.toHttpUrlOrNull()?.resolve(value) ?: return ""
    return httpsSource(url.toString())
}

internal fun sourceId(account: String, key: String) =
    readerScope("source", account, key).take(13).toLong(16) + 1

internal data class SourceImport(val entries: List<ReaderSource>, val skipped: Int)

/** Read You-compatible OPML is a private interchange document, not a sync job.
 * Parsing never resolves referenced sites or external entities.
 */
internal object ReaderOpml {
    fun read(text: String): SourceImport {
        require(text.length in 1..2_097_152 && !Regex("<!\\s*(?:DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(text))
        val doc = Jsoup.parse(text, "", Parser.xmlParser())
        val body = requireNotNull(doc.selectFirst("opml > body"))
        val found = linkedMapOf<String, ReaderSource>()
        var skipped = 0
        for (item in body.select("outline")) {
            val address = item.attr("xmlUrl").ifBlank { item.attr("url") }
            if (address.isBlank()) continue
            require(found.size + skipped < 2000)
            val url = httpsSource(address)
            if (url.isBlank() || url in found) {
                skipped++
                continue
            }
            val group = item.parent()?.takeIf { it.tagName().equals("outline", true) && !it.attr("isDefault").toBoolean() }
            found[url] = ReaderSource(item.nameOrHost(url), url, group?.nameOrHost("").orEmpty(),
                item.attr("isNotification").toBoolean(), item.attr("isFullContent").toBoolean(),
                item.attr("isBrowser").toBoolean())
        }
        return SourceImport(found.values.toList(), skipped)
    }

    private fun Element.nameOrHost(address: String) = attr("title").ifBlank { attr("text") }
        .ifBlank { address.toHttpUrlOrNull()?.host.orEmpty() }.trim().take(256)

    private fun xml(text: String) = text.filterNot(Char::isISOControl)
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    fun write(chosen: List<ReaderSource>, includeRules: Boolean): String = buildString {
        val rows = chosen.filter { httpsSource(it.address).isNotEmpty() }.distinctBy { it.address }
        if (rows.isEmpty()) throw PulseServiceError("没有可安全导出的订阅地址")
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<opml version=\"2.0\"><head><title>Litz</title></head><body>\n")
        for ((name, sources) in rows.groupBy { it.folder }) {
            if (name.isNotBlank()) append("<outline text=\"").append(xml(name)).append("\">\n")
            for (row in sources) {
                append("<outline type=\"rss\" text=\"").append(xml(row.title)).append("\" xmlUrl=\"")
                    .append(xml(row.address)).append("\"")
                if (includeRules) {
                    append(" isNotification=\"").append(row.notify).append("\"")
                    append(" isFullContent=\"").append(row.fullContent).append("\"")
                    append(" isBrowser=\"").append(row.browser).append("\"")
                }
                append("/>\n")
            }
            if (name.isNotBlank()) append("</outline>\n")
        }
        append("</body></opml>\n")
    }
}

internal fun githubFeed(input: String, releases: Boolean): String {
    val value = input.trim().removePrefix("https://github.com/").trimEnd('/').removeSuffix(".git")
    require(value.matches(Regex("[a-zA-Z0-9-]{1,39}/[a-zA-Z0-9_.-]{1,100}")) &&
        value.substringAfter('/') !in setOf(".", ".."))
    return "https://github.com/" + value + if (releases) "/releases.atom" else "/commits.atom"
}

internal fun youtubeFeed(channel: String): String {
    require(channel.matches(Regex("UC[A-Za-z0-9_-]{22}")))
    return "https://www.youtube.com/feeds/videos.xml?channel_id=" + channel
}

internal fun youtubeChannelId(html: String): String? {
    val document = Jsoup.parse(html)
    val ids = document.select("link[rel=canonical],link[type=application/rss+xml],meta[itemprop=channelId]")
        .mapNotNull { node ->
            val value = if (node.tagName() == "meta") node.attr("content") else node.attr("href")
                .substringAfterLast("/channel/").substringAfter("channel_id=").substringBefore('&').trimEnd('/')
            value.takeIf { it.matches(Regex("UC[A-Za-z0-9_-]{22}")) }
        }.distinct()
    return ids.singleOrNull()
}

internal fun discoverFeeds(page: String, address: String): List<ReaderSource> {
    val html = Jsoup.parse(page, address)
    return html.select("link[rel~=^(?i:alternate)$][href]").mapNotNull { link ->
        if (link.attr("type").lowercase() !in setOf("application/rss+xml", "application/atom+xml",
                "application/feed+json", "application/xml", "text/xml")) return@mapNotNull null
        val url = resolveHttpsSource(address, link.attr("href"))
        if (url.isEmpty()) null else ReaderSource(link.attr("title").ifBlank { html.title() }
            .ifBlank { "订阅源" }.take(256), url)
    }.distinctBy { it.address }.take(16)
}
