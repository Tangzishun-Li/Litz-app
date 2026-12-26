package site.litzs.pulse.data

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import org.json.JSONObject

/** Used only while the owner has the single-original sheet open, on Dispatchers.IO. */
internal class DesktopBooks(private val c: Context) {
    private val service = ServiceProfile.routes
    private val origin = service.edge
    private val net = LibraryNet(origin, notice = { checkScope() })
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()

    private fun checkScope() {
        if (service != ServiceProfile.routes || !inScope(Part.READER.enabled(c), origin, service)) {
            throw LibraryIssue("请启用书房并核对绑定的服务器")
        }
    }

    private suspend fun call(body: JSONObject): JSONObject {
        currentCoroutineContext().ensureActive()
        checkScope()
        val raw = body.toString().toByteArray()
        require(raw.size in 1..4096)
        val request = PhoneIdentity.request(origin, "/library/desktop-books", raw)
        val reply = http.newCall(request).execute().use { response ->
            when (response.code) {
                200 -> Unit
                404, 405 -> throw LibraryIssue("服务器尚未支持单本授权，仍可使用原有同步")
                403, 409 -> throw LibraryIssue("申请、设备或书库版本已变化，请刷新后重新核对")
                else -> throw LibraryHttp(response.code)
            }
            val data = response.peekBody(16385).bytes()
            require(data.size in 1..16384)
            JSONObject(data.decodeToString(throwOnInvalidSequence = true))
        }
        currentCoroutineContext().ensureActive()
        checkScope()
        require(reply.get("v") == 1 && reply.length() == 2)
        return reply
    }

    suspend fun requests(): List<BookRequest> {
        val rows = call(JSONObject().put("v", 1).put("action", "list")).getJSONArray("devices")
        require(rows.length() <= 16)
        val now = System.currentTimeMillis() / 1000
        return List(rows.length()) { BookRequest.parse(rows.getJSONObject(it)) }.also { all ->
            require(all.distinctBy { it.device }.size == all.size)
            require(all.all { it.expires <= now + 1800 })
        }.filter { it.expires > now }
    }

    suspend fun revoke(target: BookRequest) {
        check(call(target.command("revoke")).get("session") == target.session)
    }

    private suspend fun index(pass: String, expected: String? = null): Pair<String, JSONObject> {
        checkScope()
        val current = net.status().editions.firstOrNull() ?: throw LibraryIssue("请先上传一本书")
        if (expected != null && current.head != expected) throw LibraryHttp(409)
        val password = pass.toCharArray()
        val sealed = File.createTempFile("approval-", ".index", c.cacheDir)
        try {
            val plain = File.createTempFile("approval-", ".clear", c.cacheDir)
            try {
                checkScope()
                net.download(BlobId(current.head, current.size), sealed, "核对目录")
                sealed.inputStream().use { ArchiveCipher.open(it, plain, password, limit = 26L shl 20) }
                checkScope()
                return current.head to LibraryBooks.readIndex(plain)
            } finally { plain.delete() }
        } finally {
            password.fill('\u0000')
            sealed.delete()
        }
    }

    private fun candidate(head: String, row: JSONObject, v: Volume): DesktopOriginal? {
        if (!eligible(v) || row.getString("id") != v.id || row.getString("kind") != v.kind) return null
        val file = BlobId.read(row.optJSONObject("file") ?: return null)
        val ext = v.kind.lowercase()
        val length = ReaderStore.file(c, v.id).length()
        val title = row.getString("title").filterNot {
            it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
        }.trim().take(150)
        if (file.size > CAP || length !in 1..limit(ext) || title.isBlank()) return null
        return DesktopOriginal(head, file, v.id, ext, title, length)
    }

    suspend fun books(password: String): List<DesktopOriginal> {
        val (head, root) = index(password)
        val local = ReaderStore.books(c).associateBy { it.id }
        return LibraryBooks.validate(root).mapNotNull { row ->
            local[row.getString("id")]?.let { candidate(head, row, it) }
        }.sortedBy { it.title }
    }

    suspend fun allow(target: BookRequest, book: DesktopOriginal, pass: String, confirmed: Boolean) {
        require(confirmed && target.pending(System.currentTimeMillis() / 1000))
        check(requests().singleOrNull { it.device == target.device } == target)
        val (head, root) = index(pass, book.head)
        val row = LibraryBooks.validate(root).single { it.getString("id") == book.id }
        fun verifySelection() {
            checkScope()
            if (candidate(head, row, ReaderStore.load(c, book.id)) != book) {
                throw LibraryIssue("书籍已变更或停止同步，请重新选书")
            }
        }
        verifySelection()
        val hash = BlobId.identify(ReaderStore.file(c, book.id))
        require(hash.id.startsWith(book.id) && hash.size == book.length)
        val file = File.createTempFile("approval-", ".blob", c.cacheDir)
        try {
            net.download(book.file, file, "核对原件")
            currentCoroutineContext().ensureActive()
            verifySelection()
            val master = DesktopBookBox.decode(root.getString("key"))
            val key = try { DesktopBookBox.objectKey(file, book.file, master) } finally { master.fill(0) }
            val proposal = try {
                DesktopBookBox.seal(target, book, hash.id, key, confirmed, System.currentTimeMillis() / 1000)
            } finally { key.fill(0) }
            verifySelection()
            check(call(proposal).get("session") == target.session)
        } finally { file.delete() }
    }

    companion object {
        const val CAP = 130L * 1024 * 1024
        fun inScope(enabled: Boolean, origin: String, service: ServiceRoutes) =
            enabled && service.ready && origin == service.edge
        fun limit(ext: String): Long = when (ext) {
            "txt", "md", "markdown" -> 24L shl 20
            "html", "htm", "fb2" -> 8L shl 20
            "epub", "cbz", "zip" -> 128L shl 20
            else -> 0L
        }
        fun eligible(book: Volume) = ProgressReview.enabled(book) && !book.online &&
            limit(book.kind.lowercase()) > 0
    }
}
