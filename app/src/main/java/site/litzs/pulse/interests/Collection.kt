package site.litzs.pulse.interests

import java.time.LocalDate
import java.time.ZoneId
import java.time.Instant
import java.util.Locale

internal enum class Origin(val label: String) {
    GITHUB("GitHub"), BILI("B 站"), RED("小红书")
}

internal data class Edition(
    val tag: String,
    val label: String,
    val day: LocalDate?,
    val unseen: Boolean = false,
)

/** Saved day belongs to the source. Imported time never fills a missing saved day. */
internal data class Keepsake(
    val key: String,
    val origin: Origin,
    val title: String,
    val url: String,
    val imported: Long,
    val saved: LocalDate? = null,
    val by: String = "",
    val caption: String = "",
    val words: List<String> = emptyList(),
    val folders: Set<String> = emptySet(),
    val language: String = "",
    val stars: Long? = null,
    val license: String = "",
    val published: LocalDate? = null,
    val updated: LocalDate? = null,
    val remoteId: Long? = null,
    val unavailable: Boolean = false,
    val note: String = "",
    val topics: Set<String> = emptySet(),
    val tracking: Boolean = false,
    val edition: Edition? = null,
    val localTitle: String = "",
) {
    val displayTitle get() = localTitle.ifBlank { title }
    val identified get() = remoteId?.let { origin.name + "/" + it }
    val dayImported: LocalDate get() = Instant.ofEpochSecond(imported).atZone(ZoneId.systemDefault()).toLocalDate()
    val theme: String by lazy { Themes.classify(this) }
    val searchable: String by lazy {
        listOf(title, localTitle, by, caption, note, language, license, theme, words.joinToString(" "),
            topics.joinToString(" "), folders.joinToString(" "), key, origin.label).joinToString("\n")
    }
}

internal data class Capture(
    val label: String,
    val date: Long,
    val pages: Int,
    val rows: Int,
    val skipped: Int = 0,
    val gap: String = "",
    val lastFull: Long? = null,
) {
    val partial get() = gap.isNotBlank() || skipped > 0
}

internal data class Cabinet(
    val name: String = "本机",
    val github: String = "",
    val entries: List<Keepsake> = emptyList(),
    val imports: List<Capture> = emptyList(),
    val analyze: Boolean = true,
    val hidden: Set<String> = emptySet(),
    val lastChecked: Long? = null,
    val updateInfo: String = "",
) {
    val limited get() = imports.any { it.partial }
    fun report(summary: Capture): Cabinet {
        val before = imports.firstOrNull { it.label == summary.label }
        val row = summary.copy(lastFull = if (summary.partial) before?.lastFull else summary.date)
        return copy(imports = listOf(row) + imports.filterNot { it.label == row.label })
    }
}

internal data class Atlas(val spaces: List<Cabinet> = listOf(Cabinet()), val current: Int = 0) {
    val active get() = spaces[current]
    fun change(next: Cabinet) = copy(spaces = spaces.toMutableList().apply { set(current, next) })
    fun githubSpace(user: String): Atlas {
        val username = user.trim().lowercase(Locale.ROOT)
        require(validUser(username))
        val existing = spaces.indexOfFirst { it.github == username }
        if (existing >= 0) return copy(current = existing)
        if (active.github.isBlank()) return change(active.copy(name = username, github = username))
        return copy(spaces = spaces + Cabinet(username, username), current = spaces.size)
    }
}

internal fun validUser(user: String) =
    user.length in 1..39 && user.first() != '-' && user.last() != '-' && !user.contains("--") &&
        user.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

internal data class Union(val entries: List<Keepsake>, val added: Int, val merged: Int)

/** Platform IDs survive renames. Never collapse two different works just because titles match. */
internal fun unify(old: List<Keepsake>, incoming: List<Keepsake>): Union {
    val contents = LinkedHashMap<String, Keepsake>()
    val ids = HashMap<String, String>()
    old.forEach { row ->
        contents[row.key] = row
        row.identified?.let { ids[it] = row.key }
    }
    var added = 0
    for (item in incoming) {
        val matched = item.identified?.let { ids[it] } ?: item.key
        val prior = contents[matched]
        if (prior == null) {
            added++
            contents[item.key] = item
            item.identified?.let { ids[it] = item.key }
            continue
        }
        val differentWork = item.identified != null && prior.identified != null && item.identified != prior.identified
        if (differentWork) {
            // A name can be reused. An old note must never migrate to an unrelated owner.
            val archived = prior.copy(key = "past:" + prior.identified, unavailable = true)
            contents.remove(matched)
            contents[archived.key] = archived
            ids[checkNotNull(prior.identified)] = archived.key
            contents[item.key] = item
            ids[checkNotNull(item.identified)] = item.key
            added++
            continue
        }
        val generic = item.title == item.url || item.title.startsWith("小红书笔记 · ") ||
            item.title.startsWith("B 站分享 · ") || item.title == item.key.substringAfter(':')
        val rich = item.remoteId != null || prior.remoteId == null && !generic
        val next = if (rich) item else prior
        val other = if (rich) prior else item
        val combined = next.copy(
            imported = minOf(prior.imported, item.imported),
            saved = prior.saved ?: item.saved,
            title = if (next.title == next.url || next.title.isBlank()) other.title else next.title,
            by = next.by.ifBlank { other.by },
            words = next.words.ifEmpty { other.words },
            caption = next.caption.ifBlank { other.caption },
            folders = prior.folders + item.folders,
            note = prior.note,
            localTitle = prior.localTitle,
            topics = prior.topics,
            tracking = prior.tracking,
            edition = prior.edition,
            published = next.published ?: other.published,
            updated = next.updated ?: other.updated,
        )
        if (matched != combined.key) contents.remove(matched)
        contents[combined.key] = combined
        combined.identified?.let { ids[it] = combined.key }
    }
    return Union(contents.values.toList(), added, incoming.size - added)
}

internal data class Browse(
    val query: String = "",
    val origin: Origin? = null,
    val theme: String = "",
    val year: Int? = null, // 0 means missing source date.
    val month: Int? = null,
    val byImport: Boolean = false,
    val recentFirst: Boolean = true,
) {
    fun apply(all: List<Keepsake>): List<Keepsake> {
        val needle = query.trim()
        val filtered = all.filter {
            (origin == null || it.origin == origin) &&
                (year == null || (if (byImport) it.dayImported.year else it.saved?.year ?: 0) == year) &&
                (month == null || (if (byImport) it.dayImported.monthValue else it.saved?.monthValue) == month) &&
                (theme == "" || it.theme == theme || theme in it.topics || theme in it.folders) &&
                (needle.isEmpty() || it.searchable.contains(needle, ignoreCase = true))
        }
        val newest = compareByDescending<Keepsake> { it.saved }.thenByDescending { it.imported }
        val oldest = compareBy<Keepsake> { it.saved == null }.thenBy { it.saved }.thenBy { it.imported }
        return when {
            byImport && recentFirst -> filtered.sortedByDescending { it.imported }
            byImport -> filtered.sortedBy { it.imported }
            recentFirst -> filtered.sortedWith(newest)
            else -> filtered.sortedWith(oldest)
        }
    }
}
