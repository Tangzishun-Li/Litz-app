package site.litzs.pulse.interests

import java.net.URI
import java.security.MessageDigest
import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import site.litzs.pulse.rss.GatewayImages
import site.litzs.pulse.rss.readerFigure

internal enum class BriefSectionKind { RISING, EARLY, CHINA, OTHER }
internal enum class BriefItemKind { REPOSITORY, ARTICLE }

/** One parsed row from a locally supplied daily briefing. No URL is fetched by this module. */
internal data class BriefItem(
    val key: String,
    val kind: BriefItemKind,
    val section: String,
    val sectionKind: BriefSectionKind,
    val order: Int,
    val serial: Int? = null,
    val title: String,
    val repo: String = "",
    val tagline: String = "",
    val summary: String = "",
    val image: String = "",
    val caption: String = "",
    val url: String = "",
    val day: LocalDate? = null,
    val issueKey: String = "",
)

internal data class BriefSection(
    val title: String,
    val kind: BriefSectionKind,
    val items: List<BriefItem>,
)

internal data class BriefDigest(
    val issueKey: String,
    val day: LocalDate?,
    val title: String,
    val sections: List<BriefSection>,
) {
    val items: List<BriefItem> get() = sections.flatMap { it.items }
}

private const val MAX_BRIEF_INPUT = 2 * 1024 * 1024
private const val MAX_BRIEF_ITEMS = 600
private const val MAX_SECTIONS = 80
private const val MAX_BRIEF_SUMMARY = 48_000 // Same ceiling as the cached RSS article.

internal fun briefSectionKind(title: String): BriefSectionKind {
    val normal = cleanBriefText(title, 120).lowercase(Locale.ROOT)
    val words = normal.split(Regex("[^a-z0-9]+")).filter(String::isNotBlank).toSet()
    return when {
        "中国大陆" in normal || "中国" in normal || "国内" in normal || "国产" in normal ||
            "中文" in normal || "华人" in normal || "china" in words || "chinese" in words ||
            "made in china" in normal -> BriefSectionKind.CHINA
        "升温" in normal || "趋势" in normal || "热度" in normal || "热门" in normal ||
            "热点" in normal || "上升" in normal || "增长" in normal || "走红" in normal ||
            "热议" in normal || "飙升" in normal || "trending" in words || "trend" in words ||
            "rising" in words || "popular" in words || "hot" in words || "hottest" in words ->
            BriefSectionKind.RISING
        "早发现" in normal || "新发现" in normal || "发现" in normal || "早期" in normal ||
            "值得" in normal || "新鲜" in normal || "新锐" in normal || "小众" in normal ||
            "独立开发" in normal || "探索" in normal || "discovery" in words ||
            "discover" in words || "early" in words || "new" in words || "fresh" in words ||
            "worth" in words -> BriefSectionKind.EARLY
        else -> BriefSectionKind.OTHER
    }
}

/**
 * Parse an HTML email-style daily digest (h2 categories, p/strong numbered rows,
 * GitHub repo anchors, paragraphs, images/captions), gateway-stripped anchors/plain
 * owner/repo with full-width serials and punctuation, and legacy plain-text copies.
 * All work is local and bounded; raw content is not retained.
 */
internal object BriefParser {
    fun parse(input: String, day: LocalDate? = null, issueKey: String? = null): BriefDigest {
        if (input.length > MAX_BRIEF_INPUT) throw InterestProblem("简报内容过大，最多约 2 MiB。")
        val raw = input.removePrefix("\uFEFF").trim()
        if (raw.isEmpty()) throw InterestProblem("没有可解析的简报内容。")
        val html = looksLikeHtml(raw)
        val parsed = if (html) parseHtml(raw) else Parsed("", parseText(raw))
        val sections = parsed.sections.ifEmpty {
            if (html) parseText(Jsoup.parse(raw).body().text()) else emptyList()
        }
        if (sections.sumOf { it.items.size } == 0) throw InterestProblem("没有找到编号简报条目，原文未保存。")
        val canonical = sections.joinToString("\n") { section ->
            section.title + "\n" + section.items.joinToString("\n") {
                listOf(it.key, it.title, it.tagline, it.summary).joinToString("\t")
            }
        }
        val issue = issueKey?.trim()?.take(80)?.takeIf(String::isNotBlank)
            ?: day?.let { "day:$it" }
            ?: "brief:" + sha256(canonical).take(24)
        val stamped = sections.map { section ->
            section.copy(items = section.items.map { it.copy(day = it.day ?: day, issueKey = issue) })
        }
        return BriefDigest(issue, day, parsed.title, stamped)
    }
}

private data class Parsed(val title: String, val sections: List<BriefSection>)
private data class DraftSection(val title: String, val kind: BriefSectionKind, val items: MutableList<BriefItem> = mutableListOf())
private data class Extra(val image: String, val caption: String, val summary: String)
private data class Header(val serial: Int?, val repo: String?, val title: String, val tagline: String)
private data class SerialLine(val serial: Int?, val text: String)
private data class RepoHit(val repo: String, val start: Int, val end: Int)

private val htmlLike = Regex("""<\s*/?\s*(?:html|body|h2|p|strong|br|img|a|div|table|figure|figcaption)\b""", RegexOption.IGNORE_CASE)
private val numberedLine = Regex("""^(\d{1,3})(?:\s*[.、,，:：\-–—]\s*|\s+)(.+)$""")
private val parenthesizedNumber = Regex("""^[（(](\d{1,3})[)）]\s*(.+)$""")
private val serialPrefix = Regex("""^(?:\d{1,3}|\(\d{1,3}\))\s*[.、,:–—-]?$""")
private val rawUrl = Regex("""(?i)\b[A-Za-z][A-Za-z0-9+.-]*://[^\s<>"'，。；：、）】]+""")
private val bareGithubUrl = Regex(
    """(?i)(?<![A-Za-z0-9._/@?&#=%:+-])(?:www\.)?github\.com/([A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?)/([A-Za-z0-9_.-]{1,100})(?![A-Za-z0-9_./?#:%&=-])""",
)
private val repoPair = Regex(
    """(?<![A-Za-z0-9_.\-/@?&#=%:+])([A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?)/([A-Za-z0-9_.-]{1,100})(?![A-Za-z0-9_./?#:%&=-])""",
)
private val markdownImage = Regex("""!\[([^\]]{0,300})]\((https?://[^)\s]{1,2048})\)""", RegexOption.IGNORE_CASE)
private val titleSeparator = Regex("""\s+(?:[·•|｜—–]|-)\s+""")
private val trailingPunctuation = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '。', '，', '；', '：', '！', '？', '）', '】')

private fun looksLikeHtml(text: String): Boolean = htmlLike.containsMatchIn(text)

private fun cleanBriefText(raw: String, max: Int): String {
    val normalized = Normalizer.normalize(GatewayImages.visible(raw), Normalizer.Form.NFKC)
        .replace('\u00A0', ' ').replace('\u3000', ' ')
        .replace("\u200B", "").replace("\u200C", "").replace("\u200D", "").replace("\uFEFF", "")
    return normalized.trim().replace(Regex("""\s+"""), " ").take(max)
}

// Keep the publisher's punctuation and line boundaries in content. Header matching
// deliberately applies stronger normalization for full-width numbers and repo names.
private val bodySpace = Regex("""[\s\u00a0\u3000]+""")
private fun briefBody(raw: String): String = GatewayImages.visible(raw)
    .replace("\u200B", "").replace("\uFEFF", "")
    .lineSequence().map { it.trim().replace(bodySpace, " ") }
    .filter(String::isNotEmpty).joinToString("\n").take(MAX_BRIEF_SUMMARY)

private fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

internal fun repoBriefKey(repo: String): String = "g:" + repo.lowercase(Locale.ROOT)
private fun articleBriefKey(title: String): String =
    "a:" + sha256(cleanBriefText(title, 240).lowercase(Locale.ROOT)).take(24)

/** Same image validation/canonicalization as the reader, so cache keys match ReaderImageCache. */
private fun safeImageUrl(raw: String, alt: String = ""): String {
    val ref = raw.trim()
    val normalized = if (ref.startsWith("./")) {
        val candidate = ref.removePrefix("./")
        if (GatewayImages.id(candidate) != null) candidate else raw
    } else raw
    return readerFigure("image", normalized, alt, gateway = true)?.url.orEmpty()
}

private fun githubRepo(raw: String): String? {
    val value = raw.trim().takeIf { it.length in 8..600 } ?: return null
    if (value.any { it == '\\' || it.isISOControl() || it.isWhitespace() }) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("https", "http")) return null
    if (uri.rawUserInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return null
    if (uri.host?.lowercase(Locale.ROOT) !in setOf("github.com", "www.github.com")) return null
    val path = uri.rawPath.orEmpty()
    if (!path.startsWith("/") || "//" in path) return null
    val segments = path.trim('/').split('/')
    if (segments.size != 2 || segments.any { it.isBlank() || '%' in it }) return null
    val name = segments[0] + "/" + segments[1].removeSuffix(".git")
    return name.takeIf { ShareLinks.repo(it) }
}

private fun repoHitInText(text: String): RepoHit? {
    val blocked = mutableListOf<IntRange>()
    for (match in rawUrl.findAll(text)) {
        val token = match.value.trimEnd(*trailingPunctuation)
        if (token.isEmpty()) continue
        val end = match.range.first + token.length
        val repo = githubRepo(token)
        if (repo != null) return RepoHit(repo, match.range.first, end)
        blocked += match.range.first until end
    }
    fun allowed(range: IntRange) =
        blocked.none { range.first <= it.last && it.first <= range.last }
    for (match in bareGithubUrl.findAll(text)) {
        if (!allowed(match.range)) continue
        val name = match.groupValues[1] + "/" + match.groupValues[2].removeSuffix(".git")
        if (!ShareLinks.repo(name)) continue
        return RepoHit(name, match.range.first, match.range.last + 1)
    }
    for (match in repoPair.findAll(text)) {
        if (!allowed(match.range)) continue
        var value = match.value
        var end = match.range.last + 1
        while (value.isNotEmpty() && value.last() in trailingPunctuation) {
            value = value.dropLast(1)
            end--
        }
        val name = value.removeSuffix(".git")
        if (!ShareLinks.repo(name)) continue
        return RepoHit(name, match.range.first, end)
    }
    return null
}

private fun repoRange(text: String, repo: String): IntRange? {
    repoHitInText(text)?.takeIf { it.repo.equals(repo, ignoreCase = true) }?.let {
        return it.start until it.end
    }
    val at = text.indexOf(repo, ignoreCase = true)
    if (at >= 0) return at until (at + repo.length)
    for (match in repoPair.findAll(text)) {
        val name = match.value.trimEnd(*trailingPunctuation).removeSuffix(".git")
        if (name.equals(repo, ignoreCase = true)) return match.range
    }
    return null
}

private fun stripSerial(text: String): SerialLine {
    val trimmed = text.trimStart()
    if (trimmed.isEmpty()) return SerialLine(null, "")
    val first = trimmed.first()
    if (first in '①'..'⑳') {
        val rest = trimmed.drop(1).trimStart()
            .trimStart('.', '、', ':', '：', '-', '–', '—').trimStart()
        if (rest.isNotEmpty()) return SerialLine(first.code - '①'.code + 1, rest)
    }
    numberedLine.matchEntire(trimmed)?.let {
        val rest = it.groupValues[2].trim()
        if (rest.isNotEmpty()) return SerialLine(it.groupValues[1].toIntOrNull(), rest)
    }
    parenthesizedNumber.matchEntire(trimmed)?.let {
        val rest = it.groupValues[2].trim()
        if (rest.isNotEmpty()) return SerialLine(it.groupValues[1].toIntOrNull(), rest)
    }
    return SerialLine(null, trimmed)
}

private fun cleanTagline(raw: String): String {
    var value = raw.trim()
    value = value.trimStart('·', '•', '|', '｜', '-', '–', '—', ':', '：', ',', '，', ';', '；', '/', ' ')
    value = value.trimEnd('·', '•', '|', '｜', '-', '–', '—', ':', '：', ',', '，', ';', '；', ' ')
    return cleanBriefText(value, 240)
}

private fun parseHeader(rawText: String, anchorHrefs: List<String>): Header? {
    val clean = cleanBriefText(rawText, 1600)
    if (clean.isEmpty()) return null
    val split = stripSerial(clean)
    val repo = anchorHrefs.firstNotNullOfOrNull { githubRepo(it) } ?: repoHitInText(split.text)?.repo
    if (repo != null) {
        val range = repoRange(split.text, repo)
        val remainder = if (range == null) split.text
        else split.text.removeRange(range) + " "
        return Header(split.serial, repo, repo, cleanTagline(remainder).take(240))
    }
    if (split.text.isBlank()) return null
    val boundary = titleSeparator.find(split.text)
    val title = (if (boundary == null) split.text else split.text.substring(0, boundary.range.first))
        .trim().trimStart('·', '•', '|', '｜', '-', '–', '—', ' ', '，', ',', '；', ';')
        .take(200)
    if (title.isBlank()) return null
    val tagline = if (boundary == null) "" else cleanTagline(split.text.substring(boundary.range.last + 1))
    return Header(split.serial, null, title, tagline)
}

private fun Node.adjacentContent(before: Boolean, skipBreaks: Boolean = false): Node? {
    var node = if (before) previousSibling() else nextSibling()
    while ((node is TextNode && node.isBlank) || (skipBreaks && node is Element && node.tagName() == "br")) {
        node = if (before) node.previousSibling() else node.nextSibling()
    }
    return node
}

private fun extractExtra(element: Element, stripHeader: Boolean = false): Extra {
    val image = element.selectFirst("img")
    val figure = element.select("figure").firstOrNull {
        it.attr("data-media").ifBlank { "image" } == "image"
    }
    val rawImage = image?.let { it.attr("src").ifBlank { it.attr("data-src") } }
        ?.takeIf { it.isNotBlank() } ?: figure?.attr("data-url").orEmpty()
    val alt = image?.attr("alt").orEmpty()
    // An italic phrase inside a sentence belongs to the story. Older digests
    // sometimes kept a standalone caption line even when the image was stripped.
    val media = figure ?: image
    val em = element.select("em, i").firstOrNull { node ->
        val before = node.adjacentContent(before = true, skipBreaks = media != null)
        val after = node.adjacentContent(before = false)
        (if (media != null) before === media else before == null || before.nodeName() == "br") &&
            (after == null || after.nodeName() == "br") && node.parent() === element
    }
    val figureLabel = figure?.attr("data-label").orEmpty()
        .ifBlank { figure?.selectFirst("figcaption")?.text().orEmpty() }
    val caption = briefBody(em?.text().orEmpty().ifBlank { figureLabel }.ifBlank { alt }).take(240)
    // The header and its anchors have already been read. Drop its first line
    // without deleting bold or italic text from subsequent lines.
    em?.remove()
    element.select("img, figure, figcaption").remove()
    if (stripHeader) {
        var start: Node = element.selectFirst("br")
            ?: return Extra(safeImageUrl(rawImage, alt), caption, "")
        while (start !== element) {
            while (start.previousSibling() != null) start.previousSibling()?.remove()
            start = start.parent() ?: break
        }
    }
    return Extra(safeImageUrl(rawImage, alt), caption, briefBody(element.wholeText()))
}

/** Header text before the first line break; some legacy rows put the tagline after the strong element. */
private fun headerText(element: Element): String {
    val copy = element.clone()
    val br = copy.selectFirst("br")
    if (br != null) {
        var node: Node = br
        var drop = true
        while (true) {
            val parent = node.parent() ?: break
            var following = node.nextSibling()
            while (following != null) {
                val after = following.nextSibling()
                following.remove()
                following = after
            }
            if (drop) {
                node.remove()
                drop = false
            }
            if (parent === copy) break
            node = parent
        }
    }
    copy.select("img, em, i, figure, figcaption, script, style, noscript").remove()
    return copy.text()
}

/** A bold phrase in a continuation paragraph is not a new row. */
private fun rowHeader(paragraph: Element): Element? {
    val strong = paragraph.selectFirst("strong, b") ?: return null
    var node: Node = strong
    while (node !== paragraph) {
        val previous = node.adjacentContent(before = true)
        if (previous != null && (previous !is TextNode || !serialPrefix.matches(cleanBriefText(previous.text(), 20))))
            return null
        node = node.parent() ?: return null
    }
    return strong
}

/**
 * HTML parsing closes an open paragraph before a gateway <figure>, leaving its
 * caption and description as siblings. Reattach those continuation nodes to the
 * strong row paragraph so the existing row extractor sees the complete item.
 */
private fun mergeGatewayRowSiblings(doc: Document) {
    val inlineContinuation = setOf("figure", "figcaption", "em", "i", "br", "img", "span", "strong", "b", "a", "code")
    val stop = setOf("h1", "h2", "h3", "h4", "h5", "h6", "div", "section", "article", "table", "ul", "ol")
    for (paragraph in doc.select("p").toList()) {
        if (rowHeader(paragraph) == null) continue
        var next = paragraph.nextSibling()
        var detail = false
        while (next != null) {
            val node = next ?: break
            next = node.nextSibling()
            when (node) {
                is TextNode -> {
                    if (detail) {
                        paragraph.appendChild(node)
                    } else if (node.text().isBlank()) {
                        node.remove()
                    } else {
                        break
                    }
                }
                is Element -> {
                    val tag = node.tagName()
                    if (tag in stop) break
                    if (tag == "p") {
                        if (rowHeader(node) != null) break
                        paragraph.appendElement("br")
                        while (node.childNodes().isNotEmpty()) paragraph.appendChild(node.childNodes().first())
                        node.remove()
                        detail = true
                    } else if (tag in inlineContinuation) {
                        paragraph.appendChild(node)
                        detail = true
                    } else {
                        break
                    }
                }
                else -> break
            }
        }
    }
}

private fun buildItem(
    header: Header, extra: Extra, section: DraftSection, order: Int, imageUrl: String = extra.image,
    caption: String = extra.caption, summary: String = extra.summary,
): BriefItem {
    val repo = header.repo
    return if (repo != null) {
        BriefItem(
            key = repoBriefKey(repo), kind = BriefItemKind.REPOSITORY,
            section = section.title, sectionKind = section.kind, order = order, serial = header.serial,
            title = header.title, repo = repo, tagline = header.tagline, summary = summary,
            image = imageUrl, caption = caption.take(240), url = "https://github.com/$repo",
        )
    } else {
        // Ordinary article fallback never fabricates or trusts an arbitrary link.
        BriefItem(
            key = articleBriefKey(header.title), kind = BriefItemKind.ARTICLE,
            section = section.title, sectionKind = section.kind, order = order, serial = header.serial,
            title = header.title, tagline = header.tagline, summary = summary,
            image = imageUrl, caption = caption.take(240), url = "",
        )
    }
}

private fun parseHtml(raw: String): Parsed {
    val doc = Jsoup.parse(raw)
    doc.select("script, style, noscript").remove()
    mergeGatewayRowSiblings(doc)
    val documentTitle = cleanBriefText(doc.title(), 200)
    val sections = mutableListOf<DraftSection>()
    var current: DraftSection? = null
    var count = 0

    fun section(): DraftSection {
        current?.let { return it }
        if (sections.size >= MAX_SECTIONS) throw InterestProblem("简报分类过多，最多解析 $MAX_SECTIONS 个分类。")
        val created = DraftSection("简报", BriefSectionKind.OTHER)
        sections.add(created)
        current = created
        return created
    }

    for (element in doc.select("h2, p")) {
        if (element.tagName() == "h2") {
            val heading = cleanBriefText(element.text(), 120)
            if (heading.isNotEmpty()) {
                if (sections.size >= MAX_SECTIONS) throw InterestProblem("简报分类过多，最多解析 $MAX_SECTIONS 个分类。")
                current = DraftSection(heading, briefSectionKind(heading))
                sections.add(current)
            }
            continue
        }
        val strong = rowHeader(element)
        if (strong == null) {
            val lastSection = current ?: sections.lastOrNull()
            val last = lastSection?.items?.lastOrNull()
            if (last != null) {
                val extra = extractExtra(element)
                if (extra.image.isNotEmpty() || extra.caption.isNotEmpty() || extra.summary.isNotEmpty()) {
                    val summary = listOf(last.summary, extra.summary).filter(String::isNotBlank)
                        .joinToString("\n").take(MAX_BRIEF_SUMMARY)
                    lastSection.items[lastSection.items.lastIndex] = last.copy(
                        image = last.image.ifBlank { extra.image },
                        caption = last.caption.ifBlank { extra.caption },
                        summary = summary,
                    )
                }
            }
            continue
        }
        if (count >= MAX_BRIEF_ITEMS) throw InterestProblem("简报条目过多，最多解析 $MAX_BRIEF_ITEMS 条。")
        val anchors = strong.select("a[href]").map { it.attr("href") }
        val header = parseHeader(headerText(element), anchors) ?: continue
        val extra = extractExtra(element, stripHeader = true)
        val target = section()
        target.items.add(buildItem(header, extra, target, count + 1))
        count++
    }
    return Parsed(documentTitle, sections.filter { it.items.isNotEmpty() }.map { BriefSection(it.title, it.kind, it.items) })
}

private fun plainHeading(line: String): Pair<String, BriefSectionKind>? {
    val original = line.trim()
    var value = original
    val markdown = value.startsWith("#")
    val bracketed = value.startsWith("【")
    val symbolStart = original.firstOrNull()?.let { it.code > 127 && !it.isLetter() && !it.isDigit() } == true
    if (markdown) value = value.trimStart('#').trim()
    if (value.startsWith("**") && value.endsWith("**") && value.length > 4)
        value = value.substring(2, value.length - 2).trim()
    if (value.startsWith("【") && value.endsWith("】") && value.length > 2)
        value = value.substring(1, value.length - 1).trim()
    value = cleanBriefText(value.trimEnd(':', '：'), 80)
    if (value.isEmpty() || value.length > 64) return null
    if (stripSerial(value).serial != null) return null
    if (repoHitInText(value) != null) return null
    val kind = briefSectionKind(value)
    if (kind == BriefSectionKind.OTHER && !markdown) return null
    if (!markdown && !bracketed && !symbolStart) {
        val canonical = value.length <= 36 &&
            listOf("最近在升温", "仓库正在升温", "值得早发现", "中国大陆实用项目").any { it in value } &&
            value.none { it in "。！？.?!" }
        if (!canonical) return null
    }
    if (kind != BriefSectionKind.OTHER && value.length > 48) return null
    return value to kind
}

private fun parseTextItem(
    headerText: String, bodyLines: List<String>, section: DraftSection, order: Int, serial: Int?,
): BriefItem? {
    val parsed = parseHeader(headerText, emptyList()) ?: return null
    val header = if (serial == null) parsed else parsed.copy(serial = serial)
    val body = bodyLines.joinToString("\n")
    var image = ""
    var caption = ""
    val imageMatches = markdownImage.findAll(body).toList()
    if (imageMatches.isNotEmpty()) {
        val first = imageMatches.first()
        image = safeImageUrl(first.groupValues[2])
        caption = briefBody(first.groupValues[1]).take(240)
    }
    val summary = briefBody(if (imageMatches.isEmpty()) body else markdownImage.replace(body, " "))
    return buildItem(header, Extra(image, caption, summary), section, order)
}

private fun parseText(raw: String): List<BriefSection> {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val sections = mutableListOf<DraftSection>()
    var current: DraftSection? = null
    var header: String? = null
    var headerSerial: Int? = null
    var body = mutableListOf<String>()
    var count = 0

    fun section(): DraftSection {
        current?.let { return it }
        if (sections.size >= MAX_SECTIONS) throw InterestProblem("简报分类过多，最多解析 $MAX_SECTIONS 个分类。")
        val created = DraftSection("简报", BriefSectionKind.OTHER)
        sections.add(created)
        current = created
        return created
    }

    fun flush() {
        val head = header ?: return
        header = null
        val serial = headerSerial
        headerSerial = null
        if (count >= MAX_BRIEF_ITEMS) throw InterestProblem("简报条目过多，最多解析 $MAX_BRIEF_ITEMS 条。")
        val item = parseTextItem(head, body, section(), count + 1, serial)
        body = mutableListOf()
        if (item == null) return
        section().items.add(item)
        count++
    }

    for (rawLine in lines) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        val heading = plainHeading(line)
        if (heading != null) {
            flush()
            if (sections.size >= MAX_SECTIONS) throw InterestProblem("简报分类过多，最多解析 $MAX_SECTIONS 个分类。")
            current = DraftSection(heading.first, heading.second)
            sections.add(current)
            continue
        }
        val split = stripSerial(cleanBriefText(line, 2000))
        if (split.serial != null) {
            flush()
            header = split.text
            headerSerial = split.serial
            body = mutableListOf()
        } else if (header != null) {
            body.add(line)
        }
    }
    flush()
    if (count > 0) return sections.filter { it.items.isNotEmpty() }.map { BriefSection(it.title, it.kind, it.items) }

    val plain = lines.map { it.trim() }.filter(String::isNotBlank)
        .filter { plainHeading(it) == null }
    if (plain.isEmpty()) return emptyList()
    val first = cleanBriefText(plain.first(), 1600)
    val fallbackHeader = parseHeader(first, emptyList()) ?: return emptyList()
    val summary = briefBody(plain.drop(1).joinToString("\n"))
    val fallbackSection = DraftSection("简报", BriefSectionKind.OTHER)
    return listOf(BriefSection(
        fallbackSection.title, fallbackSection.kind,
        listOf(buildItem(fallbackHeader, Extra("", "", summary), fallbackSection, 1)),
    ))
}
