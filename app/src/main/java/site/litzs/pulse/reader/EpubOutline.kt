package site.litzs.pulse.reader

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.ReaderStore.data

/** Supplement an empty or single-entry EPUB navigation document without touching its XHTML.
 * Runs while building the cached Readium map, never on the page-turn path.
 */
internal object EpubOutline {
    private const val BUDGET = 24L * 1024 * 1024
    private const val DOCUMENT = 4 * 1024 * 1024
    private const val MAX_ROWS = 4000
    private val heading = Regex("""^第\s*[〇○零一二三四五六七八九十百千萬万两兩壹贰貳叁參肆伍陆陸柒捌玖拾佰仟0-9０-９]{1,12}\s*[回章节節卷篇部集幕話话](?:$|[\s:：、.．·—-])""")
    private val western = Regex("""^(?:chapter|part|book)\s+(?:[0-9]{1,6}|[ivxlcdm]{1,12})(?:$|[\s.:—-])""", RegexOption.IGNORE_CASE)
    private val space = Regex("""[\s\p{Zs}]+""")
    private val idValue = Regex("""[a-zA-Z_0-9.:-]{1,120}""")
    private val tags = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6")
    private val hidden = setOf("script", "style", "nav", "head", "aside", "footer", "template")

    private data class Hit(val order: Int, val path: String, val tag: String, val ordinal: Int,
        val id: String, val label: String, val numbered: Boolean)

    private fun scan(bytes: ByteArray, index: Int, path: String, room: Int): List<Hit> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(bytes.inputStream(), null)
        val result = ArrayList<Hit>()
        val ordinals = mutableMapOf<String, Int>()
        var skip = -1
        var depth = -1
        var tag = ""
        var id = ""
        var ordinal = 0
        val text = StringBuilder()
        var events = 0
        while (true) {
            if (++events > 200000 || parser.depth > 128) return emptyList()
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> return result
                XmlPullParser.START_TAG -> {
                    val name = parser.name.lowercase()
                    val count = ordinals[name] ?: 0
                    if (name in tags) ordinals[name] = count + 1
                    if (skip >= 0) continue
                    if (name in hidden || parser.getAttributeValue(null, "hidden") != null ||
                        parser.getAttributeValue(null, "aria-hidden") == "true") {
                        skip = parser.depth
                    } else if (name in tags && depth < 0) {
                        depth = parser.depth
                        text.clear()
                        tag = name
                        ordinal = count
                        id = parser.getAttributeValue(null, "id").orEmpty().takeIf { idValue.matches(it) }.orEmpty()
                    } else if (name == "br" && text.length < 128) text.append(' ')
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                    if (depth < 0 || skip >= 0 || text.length >= 128) continue
                    val token = parser.text ?: " "
                    text.append(token, 0, minOf(token.length, 128 - text.length))
                }
                XmlPullParser.END_TAG -> {
                    if (parser.depth == skip) skip = -1
                    if (parser.depth != depth) continue
                    depth = -1
                    if (text.isEmpty() || text.length >= 128) continue
                    val label = space.replace(text, " ").trim()
                    if (label.isEmpty() || label.length > 90) continue
                    val numbered = (heading.containsMatchIn(label) || western.containsMatchIn(label)) &&
                        (tag != "p" || label.none { it in "。？！；" })
                    if (!numbered && tag == "p") continue
                    result.add(Hit(index, path, tag, ordinal, id, label, numbered))
                    if (result.size > room) return result
                }
            }
        }
    }

    fun supplement(file: java.io.File, nav: JSONObject) {
        val original = nav.getJSONArray("toc")
        if (original.length() > 1 || nav.optString("layout").equals("fixed", true)) return
        val single = original.optJSONObject(0)
        if ((single?.optJSONArray("subitems")?.length() ?: 0) > 0) return
        val order = nav.getJSONArray("readingOrder")
        if (order.length() !in 1..512) return
        val all = ArrayList<Hit>()
        val existing = single?.optString("href").orEmpty()
        var existingAt = order.length()
        var budget = BUDGET
        ReaderStore.archive(file).use { zip ->
            for (i in 0 until order.length()) {
                val ref = order.getJSONObject(i)
                val path = ref.optString("href").substringBefore('#')
                if (path == existing.substringBefore('#')) existingAt = i
                if (path.isBlank() || path.length > 1024) continue
                val type = ref.optString("type")
                if (type.isNotEmpty() && "html" !in type) continue
                val e = zip.getEntry(path) ?: continue
                if (e.size !in 1..DOCUMENT.toLong()) return
                budget -= e.size
                if (budget < 0) return
                // One malformed document must not hide the publisher's navigation.
                val items = try { scan(zip.data(path, DOCUMENT), i, path, MAX_ROWS - all.size) }
                    catch (_: Exception) { return }
                all.addAll(items)
                if (all.size > MAX_ROWS) return
            }
        }
        val numbered = all.filter { it.numbered }
        val hits = if (numbered.size >= 2) numbered else all.filter { it.tag != "p" }
        if (hits.size < 2 || hits.all { it.label == hits.first().label }) return
        val result = JSONArray()
        var attached = single == null
        val urls = mutableSetOf<String>()
        for ((n, hit) in hits.withIndex()) {
            if (!attached && existingAt <= hit.order) {
                result.put(single)
                attached = true
            }
            val real = hit.id.isNotBlank() && urls.add(hit.path + "#" + hit.id)
            val fragment = if (real) hit.id else "litz-auto-" + n
            val href = hit.path + "#" + fragment
            if (existing == href || (existingAt == hit.order && single?.optString("label") == hit.label)) continue
            val item = JSONObject().put("label", hit.label).put("href", href).put("subitems", JSONArray())
                .put("derived", true)
            if (!real) item.put("tag", hit.tag).put("ordinal", hit.ordinal)
            result.put(item)
        }
        if (!attached) result.put(single)
        if (result.length() > original.length()) nav.put("toc", result)
    }
}
