package site.litzs.pulse.rss

import org.jsoup.Jsoup
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

internal data class ReaderRun(val text: String, val bold: Boolean, val italic: Boolean,
                              val code: Boolean, val strike: Boolean)
internal data class ReaderBlock(val role: String, val depth: Int, val runs: List<ReaderRun>)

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
    val separate = headings + setOf("p", "div", "blockquote", "pre", "tr", "li", "hr", "ul", "ol")
    var marker = ""
    var length = 0
    fun finish() {
        if (spans.any { it.text.isNotBlank() }) {
            val role = when {
                "pre" in stack -> "pre"
                "tr" in stack -> "table"
                "li" in stack -> "list"
                "blockquote" in stack -> "quote"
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
        var remaining = marker + text
        marker = ""
        while (remaining.isNotEmpty()) {
            var end = minOf(remaining.length, 3000 - length)
            if (end in 1 until remaining.length && remaining[end - 1].isHighSurrogate()) end--
            if (end == 0) {
                finish()
                continue
            }
            spans.add(ReaderRun(remaining.take(end), bold, italic, code, strike))
            remaining = remaining.drop(end)
            length += end
            if (length >= 3000) finish()
        }
    }
    NodeTraversor.traverse(object : NodeVisitor {
        override fun head(node: Node, depth: Int) {
            val tag = node.nodeName()
            if (tag in separate) finish()
            if (tag == "ol") counters[depth] = 0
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
            if (tag == "li") marker = ""
            stack.removeAt(stack.lastIndex)
        }
    }, root)
    finish()
    return blocks
}
