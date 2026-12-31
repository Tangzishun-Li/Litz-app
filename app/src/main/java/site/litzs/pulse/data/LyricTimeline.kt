package site.litzs.pulse.data

/** Offsets are UTF-16 offsets used directly by Compose. No synthetic word times. */
internal data class LyricCue(val from: Int, val until: Int, val start: Int, val end: Int?)
internal data class LyricLine(
    val at: Int, val text: String, val cues: List<LyricCue> = emptyList(),
    val translation: String = "", val phonetic: String = "", val end: Int? = null,
    // Same-time LRC rows are also kept together in text for the compact queue preview.
    // Word offsets refer only to the original main row, including any explicit line breaks.
    val mainText: String = text
) {
    fun wordAt(position: Int): Int {
        val match = cues.binarySearchBy(position) { it.start }
        val i = if (match < 0) -match - 2 else match
        return if (i < 0 || (cues[i].end ?: end ?: Int.MAX_VALUE) <= position) -1 else i
    }
}

internal object LyricTimeline {
    private val stamp = Regex("""\[(\d{1,3}):([0-5]\d)(?:[.:](\d{1,3}))?]""")
    private val words = Regex("""<(\d{1,3}):([0-5]\d)(?:[.:](\d{1,3}))?>""")
    private val adjust = Regex("""(?i)\[offset:([+-]?\d{1,6})]""")
    const val LIMIT = 768 * 1024
    private fun millis(m: MatchResult) = (m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()) * 1000 +
        m.groupValues[3].padEnd(3, '0').toInt()

    fun parse(raw: String): List<LyricLine> {
        if (raw.isBlank() || raw.length > LIMIT) return emptyList()
        if (raw.trimStart('\uFEFF',' ','\t','\n','\r').startsWith("<") && raw.contains("<tt",true)) {
            return try { TtmlWords.read(raw).sortedBy { it.at } } catch (_: Exception) { emptyList() }
        }
        val offset = adjust.find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val lines = mutableListOf<LyricLine>()
        for (input in raw.lineSequence().take(5000)) {
            if (lines.size >= 1600) break
            val line = input.trim().removePrefix("\uFEFF")
            if (line.length !in 4..12288 || !line.startsWith('[')) continue
            val times = stamp.findAll(line).take(10).map { millis(it) }.toList()
            if (times.isEmpty()) {
                YrcWords.parse(line)?.let { lines += it }
                continue
            }
            val body = line.substring(stamp.find(line)!!.range.last + 1).trim()
            val inner = stamp.find(body)
            // Consecutive leading timestamps repeat a line. Interleaved stamps time its words.
            val inline = inner != null && inner.range.first > 0 && !words.containsMatchIn(body)
            val fragment = if (inline) stamp.replace(line) { "<" + it.value.drop(1).dropLast(1) + ">" }
                else stamp.replace(line, "").trim()
            val text = fragment.replace(words,"").trimEnd().take(640)
            if (text.isBlank()) continue
            val markers = words.findAll(fragment).take(640).toList()
            val base = times.min()
            for (time in if (inline) times.take(1) else times) {
                val delta = time - base - offset
                val start = (time - offset).coerceAtLeast(0)
                val cues = ArrayList<LyricCue>()
                var removed = 0
                for ((i,m) in markers.withIndex()) {
                    val here = millis(m) + delta
                    val next = markers.getOrNull(i+1)
                    val from = m.range.first - removed
                    removed += m.value.length
                    val until = ((next?.range?.first ?: fragment.length) - removed).coerceAtMost(text.length)
                    if (until <= from) continue
                    val end = next?.let { millis(it) + delta }
                    if (here < (cues.lastOrNull()?.start ?: Int.MIN_VALUE) || (end != null && end < here)) {
                        cues.clear()
                        break
                    }
                    cues += LyricCue(from,until,here.coerceAtLeast(0),end?.coerceAtLeast(0))
                }
                lines += LyricLine(start,text,cues)
            }
        }
        return lines.groupBy { it.at }.map { (_,same) ->
            val unique = same.distinctBy { it.text }
            val main = unique.maxBy { it.cues.size }
            val rest = unique.filterNot { it === main }.take(2)
            if (rest.isEmpty()) main else main.copy(
                text = (listOf(main.text)+rest.map { it.text }).joinToString("\n"),
                mainText = main.text,
                translation = rest.first().text, phonetic = rest.getOrNull(1)?.text.orEmpty()
            )
        }.sortedBy { it.at }
    }

    /** Only pair lines at matching timecodes. A missing translation cannot shift later lines. */
    fun pair(lines: List<LyricLine>, other: List<LyricLine>): Map<Int,String> {
        if (lines.isEmpty() || other.isEmpty()) return emptyMap()
        val available = java.util.TreeMap<Int,LyricLine>()
        other.forEach { available[it.at] = it }
        val result = mutableMapOf<Int,String>()
        fun match(line: LyricLine, candidate: LyricLine) {
            // A bilingual file can contain the same original again. Pick one companion,
            // never its joined queue-preview text. Reserve exact matches before nearby ones.
            val original = line.mainText.trim()
            result[line.at] = listOf(candidate.mainText, candidate.translation, candidate.phonetic)
                .firstOrNull { it.isNotBlank() && it.trim() != original }.orEmpty()
        }
        for (line in lines) available.remove(line.at)?.let { match(line, it) }
        for (line in lines) {
            if (line.at in result) continue
            val near = listOfNotNull(available.floorKey(line.at), available.ceilingKey(line.at))
                .minByOrNull { kotlin.math.abs(it-line.at) } ?: continue
            if (kotlin.math.abs(near-line.at) <= 180) match(line, available.remove(near)!!)
        }
        return result.filterValues { it.isNotBlank() }
    }

    fun index(lines: List<LyricLine>, position: Int): Int {
        val found = lines.binarySearchBy(position) { it.at }
        return if (found >= 0) found else -found - 2
    }
}
