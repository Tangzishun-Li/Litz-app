package site.litzs.pulse.data

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/** Parse a TTML document as data, with no resource resolution. Both Apple and inline roles. */
internal object TtmlWords {
    private val clock = Regex("""(?:(\d{1,2}):)?(\d{1,3}):([0-5]\d)(?:\.(\d{1,6}))?""")
    private val offset = Regex("""(\d{1,8}(?:\.\d{1,6})?)(ms|s)""")
    private fun time(s: String): Int? {
        val m = clock.matchEntire(s)
        if (m != null) return ((m.groupValues[1].toIntOrNull() ?: 0) * 3600 + m.groupValues[2].toInt() * 60 +
            m.groupValues[3].toInt()) * 1000 + m.groupValues[4].take(3).padEnd(3,'0').toInt()
        val n = offset.matchEntire(s) ?: return null
        return (n.groupValues[1].toDouble() * (if (n.groupValues[2] == "s") 1000 else 1))
            .takeIf { it < 500_000_000 }?.toInt()
    }
    private fun Element.xmlName() = tagName().substringAfterLast(':')
    private fun Element.value(key: String) = attributes().firstOrNull { it.key.substringAfterLast(':') == key }?.value.orEmpty()
    fun read(raw: String): List<LyricLine> {
        if (raw.contains("<!",true) && Regex("""(?i)<!\s*(DOCTYPE|ENTITY)""").containsMatchIn(raw)) return emptyList()
        if (raw.count { it=='<' } > 46000) return emptyList()
        val tree = Jsoup.parse(raw,"",Parser.xmlParser())
        val nodes = tree.getAllElements()
        val translations = mutableMapOf<String,String>()
        val phonetics = mutableMapOf<String,String>()
        nodes.asSequence().filter { it.hasAttr("for") }.take(4000).forEach { e ->
            val table = if (e.parents().any { it.xmlName().startsWith("transliteration") }) phonetics else translations
            table[e.attr("for").removePrefix("#")] = e.text().take(640)
        }
        return nodes.asSequence().filter { it.xmlName()=="p" && it.parents().any { parent -> parent.xmlName()=="body" } }
            .take(1600).mapNotNull { p ->
                val key = p.value("key").ifEmpty { p.value("id") }
                var translation = translations[key].orEmpty()
                var phonetic = phonetics[key].orEmpty()
                val text = StringBuilder()
                val cues = mutableListOf<LyricCue>()
                fun append(e: Element, depth: Int) {
                    if (depth>16 || text.length>=640) return
                    when (e.value("role")) {
                        "x-translation", "translation" -> { translation=e.text().take(640); return }
                        "x-roman", "x-romanization", "x-transliteration" -> { phonetic=e.text().take(640); return }
                        "x-bg" -> return
                    }
                    val begin = if (depth > 0) time(e.attr("begin")) else null
                    val from = text.length
                    val count = cues.size
                    for (child in e.childNodes()) {
                        if (text.length>=640) break
                        when (child) {
                            is Element -> if (child.xmlName()=="br") text.append('\n') else append(child,depth+1)
                            is TextNode -> {
                                val part = child.wholeText
                                if (!part.isBlank() || ('\n' !in part && text.isNotEmpty())) text.append(part.take(640))
                            }
                        }
                    }
                    if (begin != null && cues.size==count && text.length>from && begin >= (cues.lastOrNull()?.start ?: 0)) {
                        val end = time(e.attr("end")) ?: time(e.attr("dur"))?.plus(begin)
                        cues += LyricCue(from,text.length,begin,end?.takeIf { it>begin })
                    }
                }
                append(p,0)
                val start = time(p.attr("begin")) ?: cues.firstOrNull()?.start ?: return@mapNotNull null
                val end = time(p.attr("end")) ?: time(p.attr("dur"))?.plus(start)
                if (text.isBlank()) null else LyricLine(start,text.toString(),cues,translation,phonetic,end)
            }.toList()
    }
}
