package site.litzs.pulse.data

internal data class LyricLine(val at: Int, val text: String)

internal object LyricTimeline {
    private val stamp = Regex("""\[(\d{1,3}):([0-5]\d)(?:[.:](\d{1,3}))?]""")
    private val words = Regex("""<\d{1,3}:[0-5]\d(?:[.:]\d{1,3})?>""")
    private val adjust = Regex("""(?i)\[offset:([+-]?\d{1,6})]""")

    fun parse(raw: String): List<LyricLine> {
        val offset = adjust.find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val lines = mutableListOf<LyricLine>()
        for (line in raw.lineSequence()) {
            if (lines.size >= 1600) break
            val clean = line.replace(stamp, "").replace(words, "").trim().take(500)
            if (clean.isEmpty()) continue
            for (m in stamp.findAll(line).take(10)) {
                val min = m.groupValues[1].toInt()
                val sec = m.groupValues[2].toInt()
                val ms = m.groupValues[3].padEnd(3, '0').toInt()
                lines += LyricLine(((min * 60 + sec) * 1000 + ms - offset).coerceAtLeast(0), clean)
            }
        }
        return lines
            .groupBy { it.at }
            .map { (ms, same) ->
                LyricLine(ms, same.map { it.text }.distinct().take(3).joinToString("\n"))
            }
            .sortedBy { it.at }
    }

    fun index(lines: List<LyricLine>, position: Int): Int {
        val found = lines.binarySearchBy(position) { it.at }
        return if (found >= 0) found else -found - 2
    }
}
