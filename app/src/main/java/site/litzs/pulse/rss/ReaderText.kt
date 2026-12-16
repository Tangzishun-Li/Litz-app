package site.litzs.pulse.rss

import org.jsoup.Jsoup
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

internal data class ReaderRun(val text: String, val bold: Boolean, val italic: Boolean,
                              val code: Boolean, val strike: Boolean, val link: String = "")
internal data class ReaderBlock(
    val role: String, val depth: Int, val runs: List<ReaderRun>, val figure: ReaderFigure? = null,
)

/** Accumulate only unconsumed movement at an actual boundary. A reversal starts from zero. */
internal fun articlePull(current: Float, y: Float, previous: Boolean, next: Boolean) = when {
    previous && y > 0 -> current.coerceAtLeast(0f) + y
    next && y < 0 -> current.coerceAtMost(0f) + y
    else -> 0f
}

internal fun readerMatches(blocks: List<ReaderBlock>, query: String): List<Pair<Int, String>> {
    val term = query.trim().take(120)
    return blocks.asSequence().mapIndexedNotNull { index, block ->
        if (term.isEmpty() && !block.role.startsWith("h")) return@mapIndexedNotNull null
        val line = block.runs.joinToString("") { it.text }.trim()
        val at = line.indexOf(term, ignoreCase = true)
        if (at == -1 || line.isEmpty()) null else {
            val start = (at - 20).coerceAtLeast(0)
            index to ((if (start > 0) "…" else "") + line.substring(start).take(160))
        }
    }.take(200).toList()
}

/** Convert sanitized HTML or Markdown into native, selectable text. No WebView,
 * image loader, script or remote stylesheet runs when opening a story offline.
 */
internal fun readerText(content: String, markdown: Boolean): List<ReaderBlock> {
    val html = ArticleMarkdown.render(content, markdown)
    val root = Jsoup.parseBodyFragment(html).body()
    root.select("script,style,noscript,template,iframe,object,form,svg,canvas,[hidden],[aria-hidden=true]").remove()
    val blocks = mutableListOf<ReaderBlock>()
    val spans = mutableListOf<ReaderRun>()
    val stack = mutableListOf<String>()
    val counters = mutableMapOf<Int, Int>()
    val headings = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    val separate = headings + setOf("p", "div", "blockquote", "pre", "tr", "li", "hr", "ul", "ol", "figure", "figcaption")
    var figures = 0
    var marker = ""
    var link = ""
    var length = 0
    fun finish() {
        if (spans.any { it.text.isNotBlank() }) {
            val role = when {
                "pre" in stack -> "pre"
                "tr" in stack -> "table"
                "li" in stack -> "list"
                "blockquote" in stack -> "quote"
                "figcaption" in stack -> "caption"
                else -> stack.lastOrNull { it in headings } ?: "body"
            }
            val indent = stack.count { it == "ol" || it == "ul" }.coerceAtMost(4)
            blocks.add(ReaderBlock(role, indent, spans.toList()))
        }
        length = 0
        spans.clear()
    }
    fun append(text: String) {
        if (text.isEmpty() || spans.isEmpty() && text.isBlank() && "pre" !in stack) return
        val bold = "strong" in stack || "b" in stack || "th" in stack
        val italic = "em" in stack || "i" in stack
        val code = "code" in stack || "pre" in stack
        val strike = "del" in stack || "s" in stack
        val value = marker + text
        marker = ""
        var start = 0
        while (start < value.length) {
            var end = minOf(value.length, start + 3000 - length)
            if (end < value.length && value[end - 1].isHighSurrogate()) end--
            if (end == start) {
                finish()
                continue
            }
            spans.add(ReaderRun(value.substring(start, end), bold, italic, code, strike, link))
            length += end - start
            start = end
            if (length >= 3000) finish()
        }
    }
    NodeTraversor.traverse(object : NodeVisitor {
        override fun head(node: Node, depth: Int) {
            val tag = node.nodeName()
            if (tag in separate) finish()
            if (figures < 16 && (tag == "figure" || tag == "img" && html != content)) {
                val figure = if (tag == "img") readerFigure("image", node.attr("src"), node.attr("alt")) else
                    readerFigure(node.attr("data-media"), node.attr("data-url"), node.attr("data-label"))
                if (figure != null) {
                    finish()
                    blocks.add(ReaderBlock("figure", 0, emptyList(), figure))
                    figures++
                }
            }
            if (tag == "ol") counters[depth] = 0
            if (tag == "a") link = httpsSource(node.attr("href"))
            if (tag == "li") {
                val seq = counters[depth - 1]
                if (seq == null) marker = "•  " else {
                    counters[depth - 1] = seq + 1
                    marker = (seq + 1).toString() + ".  "
                }
            }
            stack.add(tag)
            when {
                node is TextNode -> append(node.wholeText)
                tag == "br" -> append("\n")
                (tag == "td" || tag == "th") && spans.isNotEmpty() -> append("  |  ")
            }
        }

        override fun tail(node: Node, depth: Int) {
            val tag = node.nodeName()
            if (tag in separate) finish()
            if (tag == "ol") counters.remove(depth)
            if (tag == "a") link = ""
            if (tag == "li") marker = ""
            stack.removeAt(stack.lastIndex)
        }
    }, root)
    finish()
    return blocks
}
