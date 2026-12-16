// Adapted from Read You · Litz ArticleMarkdown.kt by the Read You and Litz contributors.
// https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53
// GPL-3.0-only. Modified 2026-12-16 for Litz: isolate parsing from display and prevent external resource loads.
package site.litzs.pulse.rss

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.jsoup.Jsoup

/** Render plain Markdown only. Preserve actual RSS HTML, including preformatted code examples. */
internal object ArticleMarkdown {
    private val extensions = listOf(TablesExtension.create(), StrikethroughExtension.create())
    private val parser by lazy { Parser.builder().extensions(extensions).build() }
    private val renderer by lazy {
        HtmlRenderer.builder().extensions(extensions).escapeHtml(true).sanitizeUrls(true).build()
    }
    private val structure = Regex("""(?m)^ {0,3}(?:#{1,6}\s+.+|~{3,}|```|>\s+.+|\|?\s*:?-{3,}:?\s*\|)""")
    private val lists = Regex("""(?m)^[ \t]*(?:[-+*]|\d+\.)[ \t]+\S""")
    private val inline = Regex("""(\*\*[^*\n]+\*\*|!?\[[^]\n]+]\(https?://[^)\n]+\))""")
    private val actualHtml = Regex("""(?i)</?(?!br\b|p\b|div\b)[a-z][a-z0-9-]*(?:\s[^<>]*)?/?>""")
    private val wrapper = Regex("""(?i)<(?:br\b|/?p\b|/?div\b)[^>]*>""")
    private val paragraphEnd = Regex("""(?i)</p\s*>""")
    private val lineEnd = Regex("""(?i)</div\s*>|<br\b[^>]*>""")

    fun render(content: String, enabled: Boolean): String {
        if (!enabled || content.length !in 3..400_000 || actualHtml.containsMatchIn(content)) return content
        val plain = if (wrapper.containsMatchIn(content)) {
            // wholeText preserves spaces, but adjacent block elements don't imply a newline.
            val separated = lineEnd.replace(paragraphEnd.replace(content, "\n\n"), "\n")
            Jsoup.parseBodyFragment(separated).body().wholeText().replace('\u00a0', ' ')
        } else content
        if (!structure.containsMatchIn(plain) && lists.findAll(plain).take(2).count()<2 &&
            !inline.containsMatchIn(plain)) return content
        return runCatching { renderer.render(parser.parse(plain)) }.getOrDefault(content)
    }
}
