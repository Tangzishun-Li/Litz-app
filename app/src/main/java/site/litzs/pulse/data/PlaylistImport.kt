package site.litzs.pulse.data

import java.io.InputStream

internal data class MixLine(val title: String, val candidates: List<Track>)
internal class MixImport(val lines: List<MixLine>) {
    val matches = lines.count { it.candidates.size == 1 }
    val ambiguous = lines.count { it.candidates.size > 1 }
    val missing = lines.size - matches - ambiguous
    fun resolve(picks: Map<Int, Track>) = lines.mapIndexedNotNull { i, line ->
        line.candidates.singleOrNull() ?: picks[i]?.takeIf { it in line.candidates }
    }
}

/** Read only the selected playlist. A reference is a hint to match the existing catalog.
 * URLs, paths and directives from a playlist are never opened. */
internal object PlaylistImport {
    private const val MAX = 4 * 1024 * 1024

    fun read(input: InputStream): String {
        val data = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            require(n > 0 && data.size() + n <= MAX)
            data.write(chunk, 0, n)
        }
        return data.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF")
    }

    fun preview(text: String, catalog: List<Track>): MixImport {
        require(text.length <= MAX && '\u0000' !in text)
        val title = catalog.groupBy { it.name.musicKey() }
        val description = catalog.groupBy { (it.artist + " - " + it.name).musicKey() }
        fun base(s: String) = s.substringBefore('?').substringBefore('#').substringAfterLast('/')
            .substringAfterLast('\\').substringAfterLast("%2F").substringBeforeLast('.').musicKey()
        val files = catalog.filter { it.phoneAudio }.groupBy { base(it.document) }
        var info = ""
        val lines = ArrayList<MixLine>()
        for (raw in text.lineSequence()) {
            val s = raw.trim()
            require(s.length <= 4096 && !s.startsWith("#EXT-X-", true))
            when {
                s.isBlank() -> continue
                s.startsWith("#EXTINF:", true) -> { info = s.substringAfter(',', "").trim(); continue }
                s.startsWith("#") -> continue
            }
            require(lines.size < QueueIds.LIMIT)
            val key = base(s)
            val byTag = if (info.isBlank()) null else description[info.musicKey()] ?: title[info.musicKey()]
            val byFile = files[key] ?: description[key] ?: title[key]
            val matches = when {
                byTag == null -> byFile.orEmpty()
                byFile == null || byTag === byFile -> byTag
                else -> byTag.intersect(byFile.toSet()).toList().ifEmpty { byTag }
            }
            // Do not surface a path, a query string or a signed URL from the imported file.
            val label = if (info.isNotBlank() && "://" !in info) info.substringBefore('?')
                else if ("://" in s) "曲目 " + (lines.size + 1) else key
            lines.add(MixLine(label.take(120), matches))
            info = ""
        }
        require(lines.isNotEmpty())
        return MixImport(lines)
    }
}
