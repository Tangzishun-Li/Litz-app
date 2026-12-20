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
    val placeholder get() = title.isBlank() || title == url || title.startsWith("小红书笔记 · ") ||
        title.startsWith("B 站分享 · ") || (origin == Origin.BILI && title == key.substringAfter(':'))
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
    // A missing import row is not a delete. Only an explicit local removal
    // leaves an identifier in this cabinet's encrypted storage.
    val removed: Map<String, Long> = emptyMap(),
    // Separate local daily-briefing preferences; existing collection and removal semantics stay unchanged.
    val brief: BriefState = BriefState(),
) {
    fun removeKey(key: String, at: Long): Cabinet {
        val rest = entries.filterNot { it.key == key }
        val ids = if (key.startsWith("g:") || key.startsWith("b:") || key.startsWith("x:"))
            (removed + (key to at)).entries.toList().takeLast(MAX_ROWS).associate { it.key to it.value }
        else removed
        return copy(entries = rest, removed = ids)
    }
    val limited get() = imports.any { it.partial }
    fun report(summary: Capture): Cabinet {
        val before = imports.firstOrNull { it.label == summary.label }
        val row = summary.copy(lastFull = if (summary.partial) before?.lastFull else summary.date)
        return copy(imports = listOf(row) + imports.filterNot { it.label == row.label })
    }
}

internal data class Atlas(
    val spaces: List<Cabinet> = listOf(Cabinet()),
    val current: Int = 0,
    val revision: Long = 0L,
) {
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

internal fun Keepsake.conflictsWith(other: Keepsake) =
    identified != null && other.identified != null && identified != other.identified

/** A matching path is only a fallback for a link that has no platform ID yet. */
internal class EntryIndex(rows: List<Keepsake>) {
    private val byKey = rows.associateBy { it.key }
    private val byId = rows.mapNotNull { row -> row.identified?.let { it to row } }.toMap()
    fun find(item: Keepsake): Keepsake? =
        item.identified?.let(byId::get) ?: byKey[item.key]?.takeUnless { it.conflictsWith(item) }
}

private fun Keepsake.refreshed(item: Keepsake): Keepsake {
    val useIncoming = when {
        origin == Origin.GITHUB -> item.remoteId != null || remoteId == null
        origin == Origin.BILI && key.startsWith("b:BV") && !item.key.startsWith("b:BV") -> false
        origin == Origin.BILI && item.key.startsWith("b:BV") && !key.startsWith("b:BV") -> true
        item.remoteId == null && remoteId != null -> false
        else -> !item.placeholder || placeholder
    }
    val next = if (useIncoming) item else this
    val other = if (useIncoming) this else item
    val title = if ((next.placeholder || next.unavailable && origin == Origin.BILI) && !other.placeholder)
        other.title else next.title
    return next.copy(
        imported = minOf(imported, item.imported),
        saved = listOfNotNull(saved, item.saved).minOrNull(),
        title = title,
        by = next.by.ifBlank { other.by },
        words = next.words.ifEmpty { other.words },
        caption = next.caption.ifBlank { other.caption },
        remoteId = next.remoteId ?: other.remoteId,
        folders = folders + item.folders,
        note = note,
        localTitle = localTitle,
        topics = topics,
        tracking = tracking,
        edition = edition,
        published = next.published ?: other.published,
        updated = next.updated ?: other.updated,
    )
}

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
        // Check the destination even when the same ID is already known under another name.
        val owner = contents[item.key]
        if (owner != null && owner.conflictsWith(item)) {
            val archive = owner.copy(key = "past:" + owner.identified, unavailable = true)
            contents.remove(owner.key)
            contents[archive.key] = archive
            ids[checkNotNull(owner.identified)] = archive.key
        }
        val matched = item.identified?.let { ids[it] } ?: item.key
        val prior = contents[matched]
        if (prior == null) {
            added++
            contents[item.key] = item
            item.identified?.let { ids[it] = item.key }
            continue
        }
        var combined = prior.refreshed(item)
        if (matched != combined.key) {
            contents.remove(matched)
            // The same video may be saved first as av and BV, then resolved by a dated export.
            contents[combined.key]?.let { second ->
                combined = combined.refreshed(second).copy(
                    note = listOf(combined.note, second.note).filter(String::isNotBlank).distinct().joinToString("\n"),
                    localTitle = combined.localTitle.ifBlank { second.localTitle },
                    topics = combined.topics + second.topics,
                    tracking = combined.tracking || second.tracking,
                    edition = combined.edition ?: second.edition,
                )
            }
        }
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
    val excludedThemes: Set<String> = emptySet(),
    val unavailableOnly: Boolean = false,
) {
    fun apply(all: List<Keepsake>): List<Keepsake> {
        val needle = query.trim()
        val filtered = all.filter {
            (origin == null || it.origin == origin) &&
                (!unavailableOnly || it.unavailable) &&
                (excludedThemes.isEmpty() || it.theme !in excludedThemes) &&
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
