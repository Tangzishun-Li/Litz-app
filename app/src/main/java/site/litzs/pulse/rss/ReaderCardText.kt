package site.litzs.pulse.rss

import org.jsoup.Jsoup

private val spaces = Regex("""[\s\p{Z}\u200B\uFEFF]+""")
private val markup = Regex("""(?i)</?(?:[ph][1-6]?|br|div|span|strong|b|li|a|script|style)\b[^>]*>""")
private val heading = Regex(
    """(?i)^(?:[\[【(（]?community[\]】)）]?(?:[\s·•/|｜—:：-]+|(?=[\[【(（]))""" +
        """[\[【(（]?unconfirmed[\]】)）]?(?=$|[\s·•/|｜—:：-])|(?:摘要|summary)(?=$|[:：]))""",
)
private const val separators = " ·•/|｜—:：-"
private val emptySummary = Regex(
    """(?i)^(?:community|unconfirmed|read more|continue reading|阅读全文|查看原文|阅读原文)[.。…›»]*$""",
)
private const val nonText = "script,style,noscript,template,figure,[hidden],[aria-hidden=true]"

private fun singleLine(value: String): String =
    GatewayImages.visible(value).replace(spaces, " ")
        .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }.trim()

private fun String.limited(limit: Int): String =
    if (length <= limit) this else take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit).trimEnd()

/** Strip duplicate headings at the front of local text, never inside the story. */
internal fun readerCardExcerpt(summary: String, title: String, source: String, query: String = ""): String {
    val raw = summary.take(1_200)
    val plain = if (markup.containsMatchIn(raw)) {
        Jsoup.parseBodyFragment(raw).apply {
            select(nonText).remove()
        }.text()
    } else raw
    var text = singleLine(plain)
    val labels = listOf(title, source).map(::singleLine).filter { it.isNotBlank() }.sortedByDescending { it.length }
    for (pass in 1..6) {
        val repeated = labels.firstOrNull {
            text.startsWith(it, ignoreCase = true) && (text.length == it.length || text[it.length] in separators)
        }
        val skip = repeated?.length ?: heading.find(text)?.value?.length ?: break
        text = text.drop(skip).trimStart { it in separators }
    }
    if (text.none(Char::isLetterOrDigit) || emptySummary.matches(text)) return ""
    // Centre a search hit near the first visible line, after removing markup and headings.
    val hit = if (query.isBlank()) -1 else text.indexOf(query, ignoreCase = true)
    if (hit > 16) {
        var start = hit - 10
        if (text[start].isLowSurrogate()) start--
        text = "…" + text.substring(start).trimStart()
    }
    return text.limited(240)
}

internal fun Story.readerCardBody(html: String): String {
    if (html.isBlank()) return ""
    val text = Jsoup.parseBodyFragment(html.take(4096)).apply {
        select("$nonText,h1,h2,h3,h4,h5,h6,nav,footer").remove()
    }.text()
    return readerCardExcerpt(text, entry.title, source)
}

internal fun Story.readerCardLine(excerpts: Boolean) = ReaderCardLine(
    title = singleLine(articleLabel).limited(240),
    source = singleLine(sourceLabel).limited(48),
    unread = entry.unread,
    published = entry.published,
    id = entry.id,
    excerpt = if (!excerpts) "" else readerCardExcerpt(entry.summary, entry.title, source)
        .ifBlank { readerCardBody(entry.content.orEmpty()) },
)
