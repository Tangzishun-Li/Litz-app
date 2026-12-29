package site.litzs.pulse.interests

import java.net.URI
import java.util.Locale

/** The picker can seed a validated repository and an explicit local score. Never copy captions, saved notes or feed URLs. */
internal enum class TopicSource(val key: String, val label: String) {
    STARS("stars", "星标收藏"),
    RADAR("radar", "GitHub 仓库发现"),
    MANUAL("manual", "手动添加"),
}

internal object TopicSources {
    private val tokens = Regex("""[^\s<>"'，。、；：【】（）,;]+""")
    private val root = Regex("""(?i)https://github\.com/([^/?#]+/[^/?#]+)/?""")

    fun repo(input: String): String? {
        val text = input.trim()
        if (text.length !in 3..2048) return null
        val name = if (text.startsWith("https://", true)) {
            val url = runCatching { URI(text) }.getOrNull() ?: return null
            if (url.rawUserInfo != null || url.port != -1 || !url.host.equals("github.com", true)) return null
            root.matchEntire(text.substringBefore('?').substringBefore('#'))?.groupValues?.get(1) ?: return null
        } else text
        // Canonical names must survive a second parse when opening the editor or a saved draft.
        val canonical = if (name.endsWith(".git", ignoreCase = true)) name.dropLast(4) else name
        if (canonical.endsWith(".git", ignoreCase = true)) return null
        return canonical.takeIf(ShareLinks::repo)
    }

    private fun Sequence<String>.repositories() =
        mapNotNull(::repo).distinctBy { it.lowercase(Locale.ROOT) }.toList()

    fun stars(cabinet: Cabinet): List<String> = cabinet.entries.asSequence()
        .filter { it.origin == Origin.GITHUB && !it.key.startsWith("past:") }
        .sortedWith(compareByDescending<Keepsake> { it.saved }.thenByDescending { it.imported })
        .map { it.url }.repositories()

    fun savedBrief(cabinet: Cabinet): List<String> = cabinet.brief.saved.asSequence()
        .filter { it.startsWith("g:") }.map { it.removePrefix("g:") }.repositories()

    fun issue(digest: BriefDigest): List<String> = digest.items.asSequence()
        .filter { it.kind == BriefItemKind.REPOSITORY }.map { it.repo }.repositories()

    /** Local-only preview of pasted radar links, Markdown links or plain owner/name pairs. */
    fun pasted(raw: String): List<String> {
        require(raw.length <= 65_536)
        return tokens.findAll(raw).flatMap { match ->
            match.value.split('(', ')', '[', ']', '|').asSequence()
        }.map { it.trim('*', '«', '»', '“', '”').trimEnd('.', '!', '。') }.repositories()
    }
}
