package site.litzs.pulse.reader.cast

import android.content.Context
import android.util.Base64
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.ReadingLocation
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.ChapterPace
import site.litzs.pulse.reader.ShelfFolders

/**
 * Only version numbers survive a web session, in this process. A paused Android
 * reader must not save an older layout over a browser's newer reading position.
 */
internal object BrowserProgress {
    private val edited = mutableMapOf<String, Long>()
    val changes = MutableStateFlow(0L)
    @Synchronized fun revision(id: String) = edited[id] ?: 0L
    @Synchronized fun changed(id: String) {
        val next = changes.value + 1
        edited[id] = next
        changes.value = next
    }
}

/** Per-session directory. No key from the client ever becomes a path or a URL. */
internal class WebShelf(private val context: Context) : ShelfEndpoint {
    private val handles = linkedMapOf<String, String>()
    private var directory: List<String> = emptyList()
    private var lease: Lease? = null

    private data class Lease(
        val id: String, val token: String, val chapter: Int, val source: String,
        val count: Int, val passage: WebPassage, var expected: ReadingLocation
    )

    private fun visible(id: String) = Part.READER.enabled(context) &&
        !ShelfFolders.hidden(context, id) && ReaderStore.meta(context, id).isFile

    private fun load(id: String): Volume? {
        if (!visible(id)) return null
        return runCatching { ReaderStore.load(context, id) }.getOrNull()?.takeUnless {
            it.archived || it.secret || it.quiet || it.pages.isEmpty()
        }
    }

    private fun limit(v: Volume) = if (v.kind in listOf("TXT", "连载"))
        ChapterPace.load(context, v.id).limit(v.pages.size, v.page) else v.pages.size

    private fun Volume.stamp() = ReadingLocation.of(this).copy(at = 0L)
    private fun token() = UUID.randomUUID().toString().replace("-", "")
    private fun success(json: JSONObject) = ShelfReply(200, json.toString())

    @Synchronized override fun handle(request: ShelfRequest, commit: (() -> Unit) -> Boolean): ShelfReply {
        if (!Part.READER.enabled(context)) return ShelfReply(403)
        val page = request.page.ifEmpty { "0" }.toIntOrNull()?.takeIf { it in 0..100_000 }
            ?: return ShelfReply(400)
        if (request.route == "GET /shelf") return shelf(page)
        if (request.route == "POST /position") return save(request, commit)
        val id = handles[request.book] ?: return ShelfReply(404)
        val book = load(id) ?: return ShelfReply(404)
        return when (request.route) {
            "GET /cover" -> cover(book)
            "GET /contents" -> contents(book, page)
            "GET /chapter" -> chapter(book, request, commit)
            else -> ShelfReply(404)
        }
    }

    // Reuse the stripped widget image. If missing, allow only a local poster or
    // an embedded resource. Never fetch a publisher cover or return an original file.
    private fun thumbnail(id: String) = File(ReaderStore.folder(context, id), "widget-cover")

    private fun hasCover(book: Volume) = thumbnail(book.id).length() in 3L..240_000L ||
        File(ReaderStore.folder(context, book.id), "poster").isFile ||
        (!book.online && book.cover.isNotBlank()) || book.plate >= 0

    private fun cover(book: Volume): ShelfReply {
        val file = thumbnail(book.id)
        if (!file.exists() && hasCover(book)) {
            runBlocking { BookFiles.thumbnail(context, if (book.online) book.copy(cover = "") else book) }
        }
        if (file.length() !in 3L..240_000L) return ShelfReply(404)
        val bytes = file.readBytes()
        if (!visible(book.id) || bytes.size < 3 || bytes[0].toInt() != -1 || bytes[1].toInt() != -40)
            return ShelfReply(404)
        return success(JSONObject().put("image", Base64.encodeToString(bytes, Base64.NO_WRAP)))
    }

    private fun shelf(page: Int): ShelfReply {
        if (page == 0) {
            val reverse = handles.entries.associate { it.value to it.key }
            handles.clear()
            directory = runBlocking { ReaderStore.books(context) }.filterNot { it.quiet }.map {
                val key = reverse[it.id] ?: token()
                handles[key] = it.id
                key
            }
            // Leaving the public shelf also retires the previous chapter save ticket.
            lease = lease?.takeIf { it.id in handles.values }
        }
        val start = page * 128
        if (start > directory.size) return ShelfReply(400)
        val current = lease?.id ?: ReaderStore.last(context)
        val rows = JSONArray()
        val end = minOf(start + 128, directory.size)
        for (i in start until end) {
            val key = directory[i]
            val book = load(handles.getValue(key)) ?: continue
            rows.put(JSONObject().put("id", key).put("title", book.title.take(180))
                .put("cover", hasCover(book))
                .put("author", book.author.take(120)).put("format", book.kind.take(12))
                .put("progress", book.progress).put("chapter", book.pages[book.page].title.take(140))
                .put("opened", book.opened != 0L || book.progress > 0).put("current", book.id == current)
                .put("groups", JSONArray(book.groups.take(24))).put("favorite", book.favorite)
                .put("readable", book.fixed || book.kind in setOf("TXT", "EPUB", "连载", "MD", "HTML")))
        }
        return success(JSONObject().put("books", rows).put("more", end < directory.size))
    }

    private fun contents(v: Volume, page: Int): ShelfReply {
        val size = limit(v)
        val first = page * 600
        if (first >= size) return ShelfReply(400)
        val end = minOf(first + 600, size)
        val download = if (v.online) ReaderStore.folder(context, v.id).list().orEmpty().toHashSet() else emptySet()
        val entries = JSONArray()
        for (index in first until end) {
            val leaf = v.pages[index]
            entries.put(JSONArray().put(leaf.title.take(200)).put(!v.online || leaf.src in download))
        }
        if (!visible(v.id)) return ShelfReply(404)
        return success(JSONObject().put("entries", entries).put("first", first)
            .put("more", end < size).put("count", size).put("current", v.page))
    }

    private fun chapter(v: Volume, request: ShelfRequest, commit: (() -> Unit) -> Boolean): ShelfReply {
        val index = if (request.chapter.isEmpty()) v.page else request.chapter.toIntOrNull() ?: return ShelfReply(400)
        val size = limit(v)
        if (index !in 0 until size) return ShelfReply(404)
        if (request.ticket.isNotEmpty()) {
            val old = lease
            if (old == null || old.token != request.ticket || old.id != v.id || old.expected != v.stamp())
                return ShelfReply(409)
        }
        if (!WebPassage.cached(context, v, index)) return ShelfReply(424)
        val passage = WebPassage.read(context, v, index)
        val next = Lease(v.id, token(), index, v.pages[index].src, v.pages.size, passage, v.stamp())
        val offset = if (index == v.page && request.chapter.isEmpty()) passage.start(v.location) else 0
        val result = success(JSONObject().put("title", v.title.take(180))
            .put("chapter", v.pages[index].title.take(200)).put("index", index).put("count", size)
            .put("text", passage.text).put("image", passage.image).put("ticket", next.token)
            .put("offset", offset.coerceIn(0, passage.text.length)).put("headings", JSONArray().apply {
                passage.headings.forEach { put(JSONArray().put(it.first).put(it.second)) }
            }))
        if (!visible(v.id)) return ShelfReply(404)
        if (!commit { lease = next }) return ShelfReply(403)
        return result
    }

    private fun save(request: ShelfRequest, commit: (() -> Unit) -> Boolean): ShelfReply {
        val mark = lease?.takeIf { request.ticket == it.token } ?: return ShelfReply(409)
        val offset = request.offset.toIntOrNull()?.takeIf { it in 0..mark.passage.text.length }
            ?: return ShelfReply(400)
        val book = load(mark.id) ?: run { lease = null; return ShelfReply(404) }
        if (book.pages.size != mark.count || mark.chapter !in 0 until limit(book) ||
            book.pages[mark.chapter].src != mark.source || !WebPassage.cached(context, book, mark.chapter))
            return ShelfReply(409)

        val text = mark.passage.text
        val part = if (text.isEmpty()) 1.0 else offset.toDouble() / text.length
        val percent = ((mark.chapter + part) * 100 / mark.count).toInt().coerceIn(0, 100)
        val cfi = mark.passage.anchor(offset)
        var saved = false
        if (!commit {
            synchronized(BrowserProgress) {
                val now = ReaderStore.progress(context, book)
                if (visible(book.id) && now.stamp() == mark.expected) {
                    ReaderStore.rememberAt(context, now, mark.chapter, 0, notify = true,
                        location = cfi, percent = percent, opened = true)
                    mark.expected = ReaderStore.progress(context, now).stamp()
                    BrowserProgress.changed(book.id)
                    // Only one use of a ticket. Out-of-order saves cannot rewind progress.
                    lease = mark.copy(token = token())
                    saved = true
                }
            }
        }) return ShelfReply(403)
        if (!saved) return ShelfReply(409)
        return success(JSONObject().put("ticket", checkNotNull(lease).token).put("progress", percent))
    }
}
