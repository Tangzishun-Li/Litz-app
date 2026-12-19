package site.litzs.pulse.sync

import android.content.Context
import java.time.LocalDate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import site.litzs.pulse.data.Part
import site.litzs.pulse.interests.Cabinet
import site.litzs.pulse.interests.InterestVault
import site.litzs.pulse.interests.Keepsake
import site.litzs.pulse.interests.MAX_ROWS
import site.litzs.pulse.interests.ShareLinks
import site.litzs.pulse.interests.StaleInterestSnapshot

private fun linkId(space: String, key: String) = "interest-" + syncDigest("$space\n$key")

private fun canonical(url: String): Keepsake? {
    val parsed = ShareLinks.parse(url, 0L) ?: return null
    // Only platform path identifiers, never opaque shorteners or query strings.
    return parsed.takeIf { !it.key.startsWith("s:") && it.url == url && '?' !in url && '#' !in url }
}

internal fun publicInterest(space: String, entry: Keepsake): SyncItem? {
    val url = entry.url.substringBefore('?').substringBefore('#')
    val parsed = canonical(url) ?: return null
    if (entry.key != parsed.key || entry.origin != parsed.origin || entry.unavailable ||
        entry.title.isBlank() || !entry.title.syncText(256) || !entry.by.syncText(160) ||
        entry.saved?.year?.let { it !in 2000..2100 } == true) return null
    val row = syncValue().put("scope", syncDigest(space)).put("title", entry.title).put("url", url)
    if (entry.by.isNotBlank()) row.put("by", entry.by)
    entry.saved?.let { row.put("saved", it.toString()) }
    return SyncItem(linkId(space, entry.key), entry.imported.coerceIn(1L, 253402300799L) * 1000L, row)
}

private fun decode(space: String, item: SyncItem, before: Keepsake?): Keepsake? {
    val row = item.value ?: return null
    if (!row.allowed("scope", "title", "url", "saved", "by") || row.opt("scope") != syncDigest(space)) return null
    val title = row.text("title", 256)?.takeIf { it.isNotBlank() } ?: return null
    val parsed = canonical(row.opt("url") as? String ?: return null) ?: return null
    if (linkId(space, parsed.key) != item.id || before != null && before.key != parsed.key) return null
    val author = if (row.has("by")) row.text("by", 160) ?: return null else before?.by.orEmpty()
    val saved = if (row.has("saved")) {
        val date = row.text("saved", 10) ?: return null
        runCatching { LocalDate.parse(date) }.getOrNull()?.takeIf { it.year in 2000..2100 } ?: return null
    } else before?.saved
    // Preserve the private URL, notes, topics, local title and tracking history.
    val record = before ?: parsed.copy(imported = System.currentTimeMillis() / 1000)
    return record.copy(title = title, by = author, saved = saved)
}

internal class InterestMapping(app: Context) {
    private val context = app.applicationContext
    private val vault = InterestVault(context)
    private var observed = -1L
    suspend fun scope(): String {
        observed = InterestVault.spaceRevision.value
        return syncDigest(vault.activeSpace())
    }

    fun active() = Part.INTERESTS.enabled(context) && observed == InterestVault.spaceRevision.value

    suspend fun scan(scope: String): List<SyncItem> {
        val cabinet = vault.load().active
        check(syncDigest(cabinet.github) == scope)
        val records = cabinet.entries.mapNotNull { publicInterest(cabinet.github, it) }.toMutableList()
        val present = cabinet.entries.mapTo(HashSet()) { it.key }
        for ((key, at) in cabinet.removed) {
            if (key !in present) records.add(SyncItem(linkId(cabinet.github, key), at, null))
        }
        return records
    }

    private fun existing(cabinet: Cabinet, item: SyncItem): SyncItem? {
        val deleted = cabinet.removed.entries.firstOrNull { linkId(cabinet.github, it.key) == item.id }
        return deleted?.let { SyncItem(item.id, it.value, null) }
    }

    suspend fun apply(scope: String, item: SyncItem, expected: SyncItem?): SyncItem? {
        val atlas = vault.load()
        val cabinet = atlas.active
        val space = cabinet.github
        if (syncDigest(space) != scope) return null
        val before = cabinet.entries.firstOrNull { linkId(space, it.key) == item.id }
        val actual = if (before != null) publicInterest(space, before) ?: return null else existing(cabinet, item)
        if (!matchesSnapshot(actual, expected)) return null
        val updated: Cabinet
        val result: SyncItem
        if (item.value == null) {
            if (before == null) return item
            // A desktop removing a bare public link cannot discard an Android-only annotation.
            if (before.note.isNotBlank() || before.topics.isNotEmpty() || before.localTitle.isNotBlank() ||
                before.tracking || '?' in before.url || before.edition != null) return null
            updated = cabinet.removeKey(before.key, item.modifiedMs)
            result = item
        } else {
            val entry = decode(space, item, before) ?: return null
            if (before == null && cabinet.entries.size >= MAX_ROWS) return null
            val rows = if (before == null) cabinet.entries + entry
                else cabinet.entries.map { if (it.key == before.key) entry else it }
            updated = cabinet.copy(entries = rows, removed = cabinet.removed - entry.key)
            result = publicInterest(space, entry) ?: return null
        }
        currentCoroutineContext().ensureActive()
        if (!Part.INTERESTS.enabled(context)) return null
        return try {
            vault.saveIncoming(atlas.change(updated))
            result
        } catch (_: StaleInterestSnapshot) {
            null
        }
    }
}
