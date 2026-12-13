package site.litzs.pulse.reader

import android.content.Context
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.Volume

/** Folder names live beside the existing per-book "shelf" field. Keep an empty
 * folder even when the last book is moved. One preference edit per batch. */
internal object ShelfFolders {
    private const val KEY = "named_folders"
    fun names(c: Context) = ReaderStore.prefs(c).getStringSet(KEY, emptySet()).orEmpty().toSet()
    fun list(c: Context, books: List<Volume>) =
        (names(c) + books.map { it.shelf }).filter(String::isNotBlank).sorted()

    fun save(c: Context, names: Set<String>) {
        val clean = names.map { it.trim().take(40) }.filter { it.isNotBlank() }.toSet()
        ReaderStore.prefs(c).edit().putStringSet(KEY, clean).apply()
        ReaderStore.rev.value++
    }

    fun move(c: Context, books: List<Volume>, destination: String, replace: String? = null) {
        val target = destination.trim().take(40)
        val folders = (names(c) + books.map { it.shelf } + target)
            .filter { it.isNotBlank() && it != replace }.toSet()
        val change = ReaderStore.prefs(c).edit().putStringSet(KEY, folders)
        books.forEach { change.putString(it.id + "shelf", target) }
        change.apply()
        ReaderStore.rev.value++
    }
}
