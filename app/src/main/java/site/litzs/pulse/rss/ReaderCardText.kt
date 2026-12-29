package site.litzs.pulse.rss

import org.jsoup.Jsoup

private val spaces = Regex("""[\s\p{Z}\u200B\uFEFF]+""")
private val markup = Regex("""(?i)</?(?:[ph][1-6]?|br|div|span|strong|b|li|a|script|style)\b[^>]*>""")
private val heading = Regex(
    """(?i)^(?:[\[【(（]?community[\]】)）]?(?:[\s·•/|｜—:：-]+|(?=[\[【(（]))""" +
        """[\[【(（]?unconfirmed[\]】)）]?(?=$|[\s·•/|｜—:：-])|(?:摘要|summary)(?=$|[:：]))""",
)
private const val separators = " ·•/|｜—:：-"

private fun singleLine(value: String): String =
    GatewayImages.visible(value).replace(spaces, " ")
        .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }.trim()

private fun String.limited(limit: Int): String =
    if (length <= limit) this else take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit).trimEnd()

/** Use only the local feed extract. Strip duplicate headings at the front, never inside the story. */
internal fun readerCardExcerpt(summary: String, title: String, source: String): String {
    val raw = summary.take(1_200)
    val plain = if (markup.containsMatchIn(raw)) {
        Jsoup.parseBodyFragment(raw).apply {
            select("script,style,noscript,template,figure,[hidden],[aria-hidden=true]").remove()
        }.text()
    } else raw
    var text = singleLine(plain)
    val labels = listOf(title, source).map(::singleLine).filter { it.isNotBlank() }.sortedByDescending { it.length }
    repeat(6) {
        val repeated = labels.firstOrNull {
            text.startsWith(it, ignoreCase = true) && (text.length == it.length || text[it.length] in separators)
        }
        val skip = repeated?.length ?: heading.find(text)?.value?.length ?: return text.limited(240)
        text = text.drop(skip).trimStart { it in separators }
    }
    return text.limited(240)
}

internal fun Story.readerCardLine(excerpts: Boolean) = ReaderCardLine(
    title = singleLine(articleLabel).limited(240),
    source = singleLine(sourceLabel).limited(48),
    unread = entry.unread,
    published = entry.published,
    id = entry.id,
    excerpt = if (excerpts) readerCardExcerpt(entry.summary, entry.title, source) else "",
)
