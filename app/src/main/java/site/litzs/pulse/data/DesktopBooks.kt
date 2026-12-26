package site.litzs.pulse.data

import android.content.Context
import org.json.JSONObject

/** Used only while the owner has the single-original sheet open, on Dispatchers.IO. */
internal class DesktopBooks(
    private val c: Context, private val access: DesktopBookAccess,
    private val elapsedMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private suspend fun call(body: JSONObject): JSONObject {
        val raw = body.toString().toByteArray()
        val data = try {
            access.command(raw)
        } catch (e: LibraryHttp) {
            when (e.status) {
                404, 405 -> throw LibraryIssue("服务器尚未支持单本授权，仍可使用原有同步")
                403, 409 -> throw LibraryIssue("申请、设备或书库版本已变化，请刷新后重新核对")
                else -> throw e
            }
        }
        val reply = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
        require(reply.get("v") == 1)
        if (body.getString("action") != "list") require(reply.length() == 2)
        return reply
    }

    suspend fun requests(): List<BookRequest> {
        val started = elapsedMs()
        val reply = call(JSONObject().put("v", 1).put("action", "list"))
        if (!reply.has("serverTimeMs") || !reply.has("publication")) {
            throw LibraryIssue("请更新单本授权服务，原有书库同步仍可使用")
        }
        val serverTime = requireNotNull(strictInt(reply.get("serverTimeMs")))
        val publication = if (reply.isNull("publication")) null else reply.get("publication") as String
        val rows = reply.getJSONArray("devices")
        require(reply.length() == 4 && rows.length() <= 16 && serverTime in 1L..253402300799999L)
        require(publication == null || publication.matches(Regex("[a-f0-9]{32}")))
        return (0 until rows.length()).mapNotNull {
            BookRequest.parse(rows.getJSONObject(it), serverTime, started, publication)
        }.also { all ->
            require(all.distinctBy { it.device }.size == all.size)
            require(all.distinctBy { it.session }.size == all.size)
        }
    }

    suspend fun revoke(target: BookRequest) {
        check(call(target.command("revoke")).get("session") == target.session)
    }

    private suspend fun index(pass: String, expected: String? = null): Pair<String, JSONObject> {
        require(pass.length in 10..256)
        val data = access.status()
        val status = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
        require(status.get("block") == DesktopBookAccess.BLOCK)
        val versions = status.getJSONArray("versions")
        if (versions.length() == 0) throw LibraryIssue("请先上传一本书")
        require(versions.length() <= 5)
        val current = versions.getJSONObject(0)
        val ref = BlobId(current.get("head") as String, requireNotNull(strictInt(current.get("size"))))
        require(ref.size <= DesktopBookFiles.INDEX_CAP && status.get("head") == ref.id)
        if (expected != null && ref.id != expected) throw LibraryHttp(409)
        return DesktopBookFiles.temporary(c.cacheDir, ".index") { sealed ->
            access.download(ref, sealed)
            check(BlobId.identify(sealed) == ref)
            val password = pass.toCharArray()
            try {
                val root = DesktopBookFiles.readIndex(sealed, password)
                access.checkOwner()
                ref.id to root
            } finally { password.fill('\u0000') }
        }
    }

    private fun candidate(head: String, row: JSONObject, v: Volume): DesktopOriginal? {
        if (!eligible(v) || row.getString("id") != v.id || row.getString("kind") != v.kind) return null
        val obj = row.optJSONObject("file") ?: return null
        val file = BlobId(obj.get("id") as String, requireNotNull(strictInt(obj.get("size"))))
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
        require(confirmed && target.pending(elapsedMs()))
        suspend fun latest() = requests().singleOrNull { it.device == target.device }
        var pending = target.reconfirm(latest(), elapsedMs())
        val (head, root) = index(pass, book.head)
        val row = LibraryBooks.validate(root).single { it.getString("id") == book.id }
        suspend fun verifySelection() {
            access.checkOwner()
            if (!pending.pending(elapsedMs())) throw LibraryIssue("申请已临期，请刷新核对")
            if (candidate(head, row, ReaderStore.load(c, book.id)) != book) {
                throw LibraryIssue("书籍已变更或停止同步，请重新选书")
            }
        }
        verifySelection()
        val source = ReaderStore.file(c, book.id)
        val hash = DesktopBookFiles.localHash(source, book)
        val proposal = DesktopBookFiles.temporary(c.cacheDir, ".blob") { file ->
            access.download(book.file, file)
            val encoded = root.get("key") as String
            require(encoded.length == 44)
            val master = DesktopBookBox.decode(encoded)
            val key = try {
                DesktopBookFiles.verifiedKey(file, book, hash, master)
            } finally { master.fill(0) }
            try {
                check(DesktopBookFiles.localHash(source, book) == hash)
                pending = pending.reconfirm(latest(), elapsedMs())
                verifySelection()
                DesktopBookBox.seal(pending, book, hash, key, confirmed, elapsedMs())
            } finally { key.fill(0) }
        }
        verifySelection()
        check(call(proposal).get("session") == target.session)
    }

    companion object {
        const val CAP = 130L * 1024 * 1024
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
