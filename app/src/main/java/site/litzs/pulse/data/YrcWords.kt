// SPDX-License-Identifier: Apache-2.0
// Adapted from NeteaseYrcParser.kt in cwuom/accompanist-lyrics-core
// 825661a10101b6b17cdcf8f39e0d5a12ff8d21fd. Copyright 2025 6xingyv and contributors.
// Litz changes: bounded input, validated offsets, direct UTF-16 cue mapping. See assets/licenses.
package site.litzs.pulse.data

internal object YrcWords {
    private val row = Regex("""^\[(\d{1,8}),\s*(\d{1,8})](.*)$""")
    private val syllable = Regex("""\((\d{1,8}),\s*(\d{1,8}),\s*-?\d+\)""")
    private fun Char.isWord() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    fun parse(raw: String): LyricLine? {
        val match = row.matchEntire(raw) ?: return null
        val start = match.groupValues[1].toInt()
        val end = start + match.groupValues[2].toInt()
        val content = match.groupValues[3]
        val marks = syllable.findAll(content).take(640).toList()
        if (marks.isEmpty()) return content.trim().takeIf { it.isNotEmpty() }?.let { LyricLine(start,it.take(640),end=end) }
        val base = if (marks.first().groupValues[1].toInt() < start) start else 0
        val text = StringBuilder()
        val cues = mutableListOf<LyricCue>()
        marks.forEachIndexed { i, tag ->
            val word = content.substring(tag.range.last+1,marks.getOrNull(i+1)?.range?.first ?: content.length)
            if (word.isEmpty() || text.length >= 640) return@forEachIndexed
            if (text.lastOrNull()?.isWord() == true && word.first().isWord()) text.append(' ')
            val from = text.length
            text.append(word.take(640))
            val at = tag.groupValues[1].toInt() + base
            if (at >= (cues.lastOrNull()?.start ?: 0)) {
                cues += LyricCue(from,text.length,at,at + tag.groupValues[2].toInt())
            }
        }
        if (text.isBlank()) return null
        return LyricLine(start, text.toString(), cues, end=maxOf(end, cues.lastOrNull()?.end ?: 0))
    }
}
