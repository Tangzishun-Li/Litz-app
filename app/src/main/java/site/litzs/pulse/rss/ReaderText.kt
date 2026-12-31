package site.litzs.pulse.rss

import org.jsoup.Jsoup
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import site.litzs.pulse.data.RssEntry

internal data class ReaderRun(val text: String, val bold: Boolean, val italic: Boolean,
                              val code: Boolean, val strike: Boolean, val link: String = "")
internal data class ReaderBlock(
    val role: String, val depth: Int, val runs: List<ReaderRun>, val figure: ReaderFigure? = null,
)

/** A view of a supplied section. Keep the original block numbers for search, speech and saved positions. */
internal data class ReaderSummarySection(val heading: Int, val body: IntRange, val ai: Boolean)

private val articleStarts = setOf("正文", "中文译文", "译文", "原文", "全文", "article", "full text", "original")

internal fun readerSummarySection(blocks: List<ReaderBlock>): ReaderSummarySection? {
    val start = blocks.indexOfFirst { it.figure == null }
    if (start < 0) return null
    val first = blocks[start]
    if ((!first.role.startsWith("h") && first.role != "body") || first.runs.any { it.link.isNotBlank() || it.code })
        return null
    val title = first.runs.joinToString("") { it.text }.trim().trimEnd('：', ':').trim()
    val ai = isAiSummaryHeading(title)
    if (!ai && title != "摘要" && title != "来源摘要" && !title.equals("Summary", true)) return null
    // Never fold an unbounded prefix, media, code, or an ambiguous continuation into the summary.
    var length = 0
    for (i in start + 1 until minOf(blocks.lastIndex, start + 14)) {
        val block = blocks[i]
        val heading = block.role.startsWith("h")
        if (!heading && block.role != "body" && block.role != "list") return null
        val line = block.runs.joinToString("") { it.text }.trim().trimEnd('：', ':').trim()
        val boundary = heading || (block.role == "body" && first.role == "body")
        if (boundary && articleStarts.any { it.equals(line, ignoreCase = true) }) {
            if (length == 0 || blocks[i + 1].role.startsWith("h")) return null
            return ReaderSummarySection(start, start + 1 until i, ai)
        }
        length += line.length
        if (heading || length > 2400) return null
    }
    return null
}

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

/** Older articles and image enclosures may have a cover without inline figure placeholders. */
internal fun articleBlocks(
    entry: RssEntry, saved: ReaderContent?, markdown: Boolean, gateway: Boolean = false,
): List<ReaderBlock> {
    val text = readerText(saved?.html ?: entry.content.orEmpty(), markdown, gateway && saved == null)
    val pictures = if (text.any { it.figure?.type == "image" }) emptyList() else {
        val candidates = saved?.images.orEmpty().ifEmpty { listOfNotNull(entry.thumbnail) }
        candidates.distinct().take(16).mapNotNull { url ->
            readerFigure("image", url, "", gateway && url == entry.thumbnail)?.let {
                ReaderBlock("figure", 0, emptyList(), it)
            }
        }
    }
    if (text.isNotEmpty()) return pictures + text
    if (pictures.isNotEmpty() && entry.summary.isBlank()) return pictures
    val summary = entry.summary.ifBlank { "来源未提供正文，可在更多操作中查看原文。" }
    return pictures + ReaderBlock("body", 0, listOf(ReaderRun(summary, false, false, false, false)))
}

/** Convert sanitized HTML or Markdown into native, selectable text. No WebView, scripts or remote styles. */
internal fun readerText(content: String, markdown: Boolean, gateway: Boolean = false): List<ReaderBlock> {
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
                    readerFigure(node.attr("data-media"), node.attr("data-url"), node.attr("data-label"), gateway)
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
                node is TextNode -> append(GatewayImages.visible(node.wholeText))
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
