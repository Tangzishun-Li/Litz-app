package site.litzs.pulse.reader

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException

/** The provider may offer a stream without a display name or even a MIME query. */
internal object IncomingBook {
    fun mime(raw: String?) = raw.orEmpty().substringBefore(';').trim().lowercase().take(128)

    private fun suffix(type: String?) = when (mime(type)) {
        "application/epub+zip" -> "epub"
        "application/pdf" -> "pdf"
        "text/markdown" -> "md"
        "text/html" -> "html"
        "text/plain" -> "txt"
        "application/vnd.amazon.ebook", "application/x-mobipocket-ebook" -> "mobi"
        "application/x-fictionbook+xml" -> "fb2"
        "application/x-cbz", "application/vnd.comicbook+zip" -> "cbz"
        else -> null
    }

    fun name(display: String?, offered: String?, declared: String?): String? {
        val label = display.orEmpty().substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
            .trim().takeLast(240)
        val ext = label.substringAfterLast('.', "").lowercase()
        val known = suffix(offered) ?: suffix(declared)
        // Several file managers present EPUB archives as .zip files. Use the advertised
        // publication type in that case, then verify the actual package while importing.
        if (ext in BookFiles.formats && !(ext == "zip" && known == "epub")) return label
        if (known == null) return null
        val stem = (if (ext == "zip" || ext == "bin") label.substringBeforeLast('.') else label)
            .trimEnd('.').ifBlank { "收到的书籍" }
        return "$stem.$known"
    }

    private inline fun metadata(read: () -> String?): String? =
        try { read() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Call off the main thread. Metadata failures need not prevent opening the stream. */
    fun resolve(resolver: ContentResolver, uri: Uri, declared: String? = null): String? {
        val display = metadata {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && it.moveToFirst()) it.getString(index) else null
            }
        }?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.takeIf {
            it.substringAfterLast('.', "").lowercase() in BookFiles.formats
        }
        return name(display, metadata { resolver.getType(uri) }, declared)
    }
}
