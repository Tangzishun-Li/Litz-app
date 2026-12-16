package site.litzs.pulse.reader.cast

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.ReaderStore.data
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.ChapterText

/**
 * A browser gets text or a rendered page, never an EPUB document, path or script.
 * Offsets count UTF-16 code units like browser ranges and the Android reader.
 */
internal class WebPassage(
    val text: String,
    val image: String = "",
    val start: (String) -> Int = { 0 },
    val anchor: (Int) -> String = { "" },
    val headings: List<Pair<String, Int>> = emptyList(),
) {
    companion object {
        private const val MAX_TEXT = 900_000
        private val cacheName = Regex("web-[a-f0-9]{32}")

        fun cached(c: Context, v: Volume, index: Int): Boolean {
            if (!v.online) return true
            val name = v.pages[index].src
            return cacheName.matches(name) && File(ReaderStore.folder(c, v.id), name).isFile
        }

        fun read(c: Context, v: Volume, index: Int): WebPassage {
            val page = v.pages[index]
            require(cached(c, v, index))
            if (v.fixed || page.picture) return picture(c, v, page.src)
            return when (v.kind) {
                "TXT", "连载" -> {
                    val native = ChapterText.read(c, v, index)
                    require(native.body.length <= MAX_TEXT)
                    WebPassage(native.body, start = { native.range(it)?.first ?: 0 }, anchor = { native.cfi(it) })
                }
                "MD", "HTML" -> {
                    val article = File(ReaderStore.folder(c, v.id), "article")
                    require(article.length() in 1L..4_194_304L)
                    markup(Jsoup.parse(article.readText()).body(), index)
                }
                "EPUB" -> {
                    val bytes = ReaderStore.archive(ReaderStore.file(c, v.id)).use { it.data(page.src) }
                    val body = Jsoup.parse(bytes.inputStream(), null, "").body()
                    val passage = markup(body, index)
                    if (passage.text.isNotBlank()) return passage
                    // A cover may occupy an entire HTML spine entry. Resolve only within this ZIP.
                    val img = body.selectFirst("img[src],image")
                    val resource = img?.let {
                        it.attr("src").ifBlank { it.attr("href") }.ifBlank { it.attr("xlink:href") }
                    }.orEmpty()
                    if (resource.isBlank()) return passage
                    val path = runCatching {
                        val relative = URI(resource.replace(" ", "%20"))
                        require(!relative.isAbsolute && relative.authority == null)
                        val name = URI(null, null, "/" + page.src, null).resolve(relative).normalize().path.removePrefix("/")
                        require(!name.contains('\\') && ".." !in name.split('/') && ReaderStore.picture(name))
                        name
                    }.getOrNull() ?: return passage
                    picture(c, v, path)
                }
                else -> throw IllegalArgumentException("format")
            }
        }

        private fun picture(c: Context, v: Volume, path: String): WebPassage {
            if (v.online) require(cacheName.matches(path))
            val image = requireNotNull(runBlocking { ReaderStore.image(c, v, path, 1300) })
            try {
                val bytes = ByteArrayOutputStream()
                require(image.compress(Bitmap.CompressFormat.JPEG, 84, bytes) && bytes.size() in 1..1_900_000)
                return WebPassage("", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
            } finally { image.recycle() }
        }

        private data class Span(val path: String, val begin: Int, val length: Int, val trim: Int)

        // Text nodes share a CFI path until the next element. Whitespace is removed
        // only at paragraph edges so offsets within the selected node remain reversible.
        internal fun markup(body: Element, index: Int): WebPassage {
            val text = StringBuilder()
            val spans = ArrayList<Span>()
            val headings = mutableListOf<Pair<String, Int>>()
            var count = 0
            var line = true
            fun walk(parent: Element, path: String, depth: Int) {
                require(depth <= 64)
                var element = 0
                var preceding = 0
                for (node in parent.childNodes()) {
                    require(++count <= 90_000)
                    when (node) {
                        is Element -> {
                            ++element
                            preceding = 0
                            val name = node.normalName()
                            if (name in listOf("script", "style", "form", "object", "iframe", "noscript", "template") ||
                                node.hasAttr("hidden") || node.attr("aria-hidden") == "true") continue
                            val block = node.isBlock || name == "br"
                            if (block) line = true
                            if (name in listOf("h1", "h2", "h3", "h4") && headings.size < 512) {
                                val caption = node.text().trim().take(160)
                                if (caption.isNotBlank()) headings.add(caption to text.length)
                            }
                            walk(node, path + "/" + element * 2, depth + 1)
                            if (block) line = true
                        }
                        is TextNode -> {
                            val raw = node.wholeText
                            val value = if (line) raw.trimStart() else raw
                            if (value.isNotEmpty()) {
                                if (line && text.isNotEmpty()) text.append('\n')
                                line = false
                                require(text.length + value.length <= MAX_TEXT)
                                spans.add(Span(path + "/" + (element * 2 + 1), text.length,
                                    value.length, preceding + raw.length - value.length))
                                text.append(value)
                            }
                            preceding += raw.length
                        }
                    }
                }
            }
            walk(body, "/4", 0)
            val plain = text.toString()
            fun locate(cfi: String): Int {
                if (!cfi.startsWith("epubcfi(") || '!' !in cfi) return 0
                val parts = cfi.substringAfter('!').removeSuffix(")").replace(Regex("""\[[^\]]*]"""), "").split(',')
                val point = parts[0] + parts.getOrNull(1).orEmpty()
                val path = point.substringBefore(':')
                val offset = point.substringAfter(':', "0").toIntOrNull() ?: 0
                val span = spans.firstOrNull { it.path == path && offset < it.trim + it.length } ?:
                    spans.firstOrNull { it.path == path || it.path.startsWith("$path/") } ?: return 0
                return span.begin + (offset - span.trim).coerceIn(0, span.length)
            }
            fun point(offset: Int): String {
                val span = spans.firstOrNull { it.begin + it.length > offset } ?: spans.lastOrNull() ?: return ""
                val at = span.trim + (offset - span.begin).coerceIn(0, span.length)
                return "epubcfi(/6/" + 2 * (index + 1) + "!" + span.path + ":" + at + ")"
            }
            return WebPassage(plain, start = ::locate, anchor = ::point, headings = headings)
        }
    }
}
