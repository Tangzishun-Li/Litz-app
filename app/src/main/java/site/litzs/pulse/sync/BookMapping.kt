package site.litzs.pulse.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ProgressReview
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.ReadingLocation
import site.litzs.pulse.data.SectionKey
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.Serials
import site.litzs.pulse.reader.ShelfFolders

/** Only a completed local removal creates a tombstone. A failed read, a
 * private shelf, archiving or disabling sync must never be interpreted as one. */
internal fun bookRemoved(context: Context, id: String) {
    context.getSharedPreferences("removed-public-books-v1", 0)
        .edit().putLong(id, System.currentTimeMillis()).apply()
}

private fun safeSection(name: String) = name.syncText(1024) && name.none { it in "?#:" } &&
    name.split('/').none { it == ".." || it == "." }

private fun metadata(v: Volume): JSONObject? {
    if (v.title.isBlank() || !v.title.syncText(256) || !v.author.syncText(256) ||
        v.kind.lowercase() !in BookFiles.formats) return null
    return syncValue().put("title", v.title).put("author", v.author)
        .put("kind", v.kind).put("favorite", v.favorite)
}

private fun position(v: Volume): JSONObject? {
    val section = SectionKey.stable(v, v.page)
    if (!safeSection(section) || v.offset !in 0..50_000_000 || v.percent !in -1..100) return null
    return syncValue().put("page", v.page).put("section", section).put("offset", v.offset)
        .put("percent", v.percent).put("finished", v.finished)
}

private fun JSONObject.location(book: Volume, at: Long): ReadingLocation? {
    if (!allowed("page", "section", "offset", "percent", "finished")) return null
    val page = number("page", 0, 5_000_000)?.toInt() ?: return null
    val section = text("section", 1024)?.takeIf(::safeSection) ?: return null
    val offset = number("offset", 0, 50_000_000)?.toInt() ?: return null
    val percent = number("percent", -1, 100)?.toInt() ?: return null
    val finished = opt("finished") as? Boolean ?: return null
    val aligned = page in book.pages.indices && section.isNotEmpty() && section == SectionKey.stable(book, page)
    if (!aligned && percent < 0) return null
    val target = if (aligned) page else (percent * book.pages.size / 100).coerceIn(book.pages.indices)
    // A different split or layout cannot use the sender's offset or local CFI.
    return ReadingLocation(target, SectionKey.stable(book, target), if (aligned) offset else 0,
        "", percent, finished, at)
}

internal suspend fun pendingBookTitles(context: Context, items: List<SyncItem>): List<String> =
    withContext(Dispatchers.IO) {
        if (!Part.READER.enabled(context)) return@withContext emptyList()
        val prefs = ReaderStore.prefs(context)
        val pattern = syncId("book")
        items.mapNotNull { row ->
            if (!pattern.matches(row.id)) return@mapNotNull null
            val id = row.id.removePrefix("book-")
            if (ReaderStore.folder(context, id).exists() || ShelfFolders.hidden(context, id) ||
                prefs.getBoolean(id + "noSync", false)) return@mapNotNull null
            row.value?.text("title", 256)?.takeIf { it.isNotBlank() }
        }
    }

internal class BookMapping(private val app: Context) {
    private val removed get() = app.getSharedPreferences("removed-public-books-v1", 0)

    fun canSend(item: SyncItem): Boolean {
        val id = item.id.substringAfter('-')
        if (!Part.READER.enabled(app) || !id.matches(Regex("[a-f0-9]{32}"))) return false
        val prefs = ReaderStore.prefs(app)
        if (ShelfFolders.isPrivate(app, id) || prefs.getBoolean(id + "archived", false) ||
            prefs.getBoolean(id + "noSync", false)) return false
        return if (item.value == null) removed.contains(id) && !ReaderStore.folder(app, id).exists()
            else ReaderStore.meta(app, id).isFile && ReaderStore.file(app, id).isFile
    }

    private fun eligible(book: Volume) = !book.online && ProgressReview.enabled(book) &&
        ReaderStore.file(app, book.id).isFile

    private fun current(kind: String, book: Volume): SyncItem? {
        val value = if (kind == "book") metadata(book) else {
            // Importing a file sets a timestamp but is not a user change to page zero.
            if (!book.finished && book.page == 0 && book.offset == 0 &&
                book.percent < 0 && !ReaderStore.prefs(app).contains(book.id + "page")) return null
            position(book)
        }
        return value?.let { SyncItem(kind + "-" + book.id, book.at.coerceIn(1, 253402300799L) * 1000, it) }
    }

    suspend fun scan(kind: String): List<SyncItem> {
        val snapshot = ReaderStore.books(app).filter(::eligible).mapNotNull { current(kind, it) }
        return mergeRemovals(kind, snapshot)
    }

    // A local removal can finish after the shelf snapshot but before we read
    // its marker. Emit exactly one row per id, even across that boundary.
    internal suspend fun mergeRemovals(kind: String, snapshot: List<SyncItem>): List<SyncItem> {
        val result = snapshot.associateByTo(linkedMapOf()) { it.id }
        val markers = removed
        for ((id, at) in markers.all) {
            if (at !is Long || !id.matches(Regex("[a-f0-9]{32}"))) continue
            val folder = ReaderStore.folder(app, id)
            // Only stale markers need a lock. Serialize cleanup with ReaderStore.remove
            // so a second deletion cannot be erased by a concurrent reimport check.
            val time = if (!folder.exists()) at else Serials.exclusive(id) {
                if (folder.exists()) {
                    markers.edit().remove(id).apply()
                    null
                } else markers.getLong(id, 0L)
            }
            if (time == null || time <= 0L) continue
            val key = "$kind-$id"
            result[key] = SyncItem(key, time, null)
        }
        return result.values.toList()
    }

    suspend fun apply(kind: String, item: SyncItem, expected: SyncItem?): SyncItem? {
        val id = item.id.substringAfter('-')
        val result = Serials.exclusive(id) {
            currentCoroutineContext().ensureActive()
            if (!ReaderStore.meta(app, id).isFile) return@exclusive item.takeIf { it.value == null }
            synchronized(ShelfFolders) {
                synchronized(ReaderStore) {
                    applyLocked(kind, ReaderStore.load(app, id), item, expected)
                }
            }
        }
        if (result != null && Part.READER.enabled(app)) ReaderStore.updated(app)
        return result
    }

    private fun applyLocked(kind: String, v: Volume, item: SyncItem, expected: SyncItem?): SyncItem? {
        if (!eligible(v) || !Part.READER.enabled(app) || !matchesSnapshot(current(kind, v), expected)) return null
        if (kind == "book" && metadata(v) == null || kind == "position" && position(v) == null) return null
        val row = item.value
        if (row == null) {
            if (kind == "book") {
                // The file, annotations and preferences survive a remote removal.
                ReaderStore.prefs(app).edit().putBoolean(v.id + "archived", true).apply()
            } else {
                ReaderStore.prefs(app).edit().remove(v.id + "page").remove(v.id + "offset")
                    .remove(v.id + "location").remove(v.id + "percent").remove(v.id + "tiny")
                    .remove(v.id + "finished").apply()
            }
            return item
        }
        if (kind == "book") {
            if (!row.allowed("kind", "title", "author", "favorite") || row.opt("kind") != v.kind) return null
            val title = row.text("title", 256)?.takeIf { it.isNotBlank() } ?: return null
            val author = row.text("author", 256) ?: return null
            val favorite = row.opt("favorite") as? Boolean ?: return null
            if (title != v.title || author != v.author) ReaderStore.write(app, v.copy(title = title, author = author))
            ReaderStore.prefs(app).edit().putBoolean(v.id + "favorite", favorite).apply()
            return item
        }
        val loc = row.location(v, (item.modifiedMs / 1000).coerceAtLeast(1)) ?: return null
        val next = v.copy(page = loc.page, offset = loc.offset, percent = loc.percent, finished = loc.finished)
        val actual = position(next) ?: return null
        loc.restore(app, v.id, loc.at)
        return SyncItem(item.id, item.modifiedMs, actual)
    }
}
