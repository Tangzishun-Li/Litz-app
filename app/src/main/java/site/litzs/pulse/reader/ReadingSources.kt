package site.litzs.pulse.reader

import android.content.Context
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.reader.BookFiles.readLimited

private const val HEX = "0123456789abcdef"

internal fun digest(s: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    return buildString(32) {
        for (i in 0 until 16) {
            val byte = bytes[i].toInt()
            append(HEX[(byte ushr 4) and 15])
            append(HEX[byte and 15])
        }
    }
}

internal fun JSONObject.field(key: String) = if (isNull(key)) "" else optString(key).trim()

internal fun JSONObject.obj(key: String): JSONObject {
    optJSONObject(key)?.let { return it }
    val value = field(key)
    if (!value.startsWith("{")) return JSONObject()
    return runCatching { JSONObject(value) }.getOrElse { JSONObject() }
}

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun absolute(base: String, href: String): String {
    if (href.isBlank()) return ""
    return base.toHttpUrlOrNull()?.resolve(href)?.toString().orEmpty()
}

internal class ReadingSource(val raw: JSONObject) {
    val name = raw.field("bookSourceName").take(100)
    val url = raw.field("bookSourceUrl")
    private val address = url.toHttpUrlOrNull()
    val host = address?.host.orEmpty()
    val groupingAddress by lazy {
        if (address==null || address.username.isNotEmpty() || address.password.isNotEmpty()) ""
        else url.substringBefore('?').substringBefore('#').take(2048)
    }
    val mode = raw.field("pulseType").ifBlank { "legado" }
    val id = raw.field("pulseId").takeIf { it.matches(idPattern) } ?: digest(mode + url)
    val enabled = raw.optBoolean("enabled", true)
    val comic = raw.optInt("bookSourceType") == 2
    val search = raw.field("searchUrl")
    val group = raw.field("bookSourceGroup").take(512)
    val groups by lazy { sourceGroupNames(group) }
    val ruleSearch = raw.obj("ruleSearch")
    val ruleToc = raw.obj("ruleToc")
    val ruleInfo = raw.obj("ruleBookInfo")
    val ruleContent = raw.obj("ruleContent")
    val discover = raw.field("exploreUrl")
    val needsScript by lazy { RuleAccess.needsScript(this) }
    val scriptedSteps by lazy { RuleAccess.steps(this) }
    val ruleVersion by lazy { RuleAccess.version(this) }
    val problem: String get() = structuralProblem.ifBlank {
        if (needsScript) "需单独授权隔离脚本" else ""
    }
    val structuralProblem: String by lazy {
        when {
            host.isEmpty() ||
                address?.let {
                    it.username.isNotEmpty() || it.password.isNotEmpty()
                } == true -> "地址无效或含登录信息"
            mode in setOf("opds", "guten") -> ""
            raw.optInt("bookSourceType") !in setOf(0, 2) -> "仅支持小说或漫画规则"
            search.isEmpty() && discover.isEmpty() -> "缺少搜索或发现入口"
            ruleSearch.field("bookList").isEmpty() && raw.obj("ruleExplore").length() == 0 ->
                "缺少搜索列表规则"
            ruleToc.field("chapterList").isBlank() -> "缺少目录规则"
            ruleContent.field("content").isBlank() -> "缺少正文规则"
            else -> ""
        }
    }
    val kind
        get() =
            if (mode == "guten") "公共书目"
            else if (mode == "opds") "OPDS" else if (comic) "漫画" else "小说"

    fun modified(block: JSONObject.() -> Unit) =
        ReadingSource(JSONObject(raw.toString()).put("pulseId", id).apply(block))

    companion object {
        private val idPattern = Regex("[0-9a-f]{32}")
        fun opds(name: String, url: String, search: String = "") =
            ReadingSource(
                JSONObject()
                    .put("bookSourceName", name)
                    .put("bookSourceUrl", url)
                    .put("searchUrl", search)
                    .put("pulseType", "opds")
            )
    }
}

internal object Sources {
    private val serial=kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revision:kotlinx.coroutines.flow.StateFlow<Long> = serial
    private fun file(c: Context) = File(c.filesDir, "reading-sites.json")

    // Each mutation writes a new snapshot. Chapter loads should not parse the entire library
    // again. Readers treat these JSON records as immutable and edit through modified().
    private class Snapshot(val file: File,val length: Long,val time: Long, val sources: List<ReadingSource>)
    @Volatile private var snapshot = java.lang.ref.SoftReference<Snapshot>(null)
    // Small, already-parsed collections can be drawn as soon as the sheet opens.
    // Revalidate file identity and version. Never wait on a large import's lock.
    fun warm(c:Context):List<ReadingSource>? {
        val saved=snapshot.get()?:return null
        val target=file(c)
        return saved.sources.takeIf {it.size<=48 && saved.file==target &&
            saved.length==target.length() && saved.time==target.lastModified() && !File(target.path+".bak").exists()}
    }
    private fun remember(file: File, sites: List<ReadingSource>) {
        snapshot = java.lang.ref.SoftReference(Snapshot(file,file.length(),file.lastModified(),sites))
    }

    fun fromText(text: String): List<ReadingSource> {
        val json = text.trim().removePrefix("\uFEFF").trim()
        require(json.toByteArray().size <= 16 shl 20) { "单次导入限 16 MB" }
        val arr = if (json.startsWith("[")) JSONArray(json) else JSONArray().put(JSONObject(json))
        val list =
            arr.objects()
                .map { ReadingSource(it) }
                .filter { it.name.isNotEmpty() && it.url.isNotEmpty() && (it.mode=="legado" || it.host.isNotEmpty()) }
                .distinctBy { it.id }
        require(list.isNotEmpty()) { "没有找到有效的阅读书源" }
        return list
    }

    @Synchronized
    fun list(c: Context): List<ReadingSource> {
        val f = file(c)
        val backup = File(f.path+".bak")
        val saved = snapshot.get()
        if (saved!=null && saved.file==f && saved.time==f.lastModified() &&
            saved.length==f.length() && !backup.exists()) return saved.sources
        if (!f.isFile && !backup.exists()) return emptyList()
        return JSONArray(android.util.AtomicFile(f).readFully().toString(Charsets.UTF_8))
            .objects()
            .map { ReadingSource(it) }.also { remember(f,it) }
    }

    @Synchronized fun replace(c:Context,original:ReadingSource,edited:ReadingSource):List<ReadingSource> {
        require(original.id==edited.id && original.mode==edited.mode)
        val all=list(c)
        val current=all.firstOrNull {it.id==original.id}
        require(current===original || current?.raw?.toString()==original.raw.toString()){"书源已变更，请重新打开后编辑"}
        return change(c,all.map { if(it.id==original.id)edited else it })
    }

    @Synchronized
    fun change(
        c: Context,
        add: List<ReadingSource>,
        remove: Set<String> = emptySet(),
    ): List<ReadingSource> {
        val previous = list(c)
        val all = (add + previous.filterNot { it.id in remove }).distinctBy { it.id }
        val arr = JSONArray()
        all.forEach { arr.put(it.raw) }
        BookFiles.atomic(file(c), arr.toString().toByteArray())
        remember(file(c),all)
        val byId = all.associateBy { it.id }
        previous.forEach { site ->
            val next = byId[site.id]
            if(next!=null && next!==site && site.raw.field("loginUrl")!=next.raw.field("loginUrl"))
                SourceSession.revoke(c,site.id)
            if (next == null || next !== site && site.ruleVersion != next.ruleVersion) {
                RuleAccess.revoke(c,site.id)
                runCatching { RuleVariables.forget(c,site.id) }
                SourceSession.revoke(c,site.id)
            }
        }
        val keep = all.filter { it.mode == "opds" }.associateBy { it.id }
        previous
            .filter { it.mode == "opds" && keep[it.id]?.url != it.url }
            .forEach { CatalogAccess.clear(c, it) }
        serial.value++
        return all
    }
}

internal data class DocumentPage(val url: String, val text: String)

internal data class ShelfHit(
    val title: String,
    val author: String = "",
    val url: String = "",
    val info: String = "",
    val file: String = "",
    val cover: String = "",
    val sub: Boolean = false,
    val latest: String = "",
    val words:String="",
)

internal data class Listing(
    val items: List<ShelfHit>,
    val next: String = "",
    val search: String = "",
    val caption: String = "",
)

internal data class WebChapter(val name: String, val url: String)

internal data class Segment(val body: String, val images: List<String>, val next: String = "")

/** Separate cookie-free client. A remote redirect never receives another service's credentials. */
internal object BookNet {
    private val active = ConcurrentHashMap.newKeySet<Call>()
    private val client by lazy {
        OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                val request=chain.request()
                chain.proceed(if (request.header("User-Agent")=="null")
                    request.newBuilder().removeHeader("User-Agent").build() else request)
            }
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(9, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
            .build()
    }
    private val publicClient by lazy {
        client.newBuilder().dns(RuleAccess.publicDns).proxy(java.net.Proxy.NO_PROXY)
            .connectionPool(ConnectionPool()).build()
    }

    fun cancel() {
        active.forEach { it.cancel() }
    }

    fun mayUse(site: ReadingSource?, href: String): Boolean {
        val u = href.toHttpUrlOrNull() ?: return false
        if (u.username.isNotEmpty() || u.password.isNotEmpty()) return false
        val home = site?.url?.toHttpUrlOrNull()
        return u.isHttps ||
            (home != null && !home.isHttps && home.host == u.host && home.port == u.port)
    }

    private suspend fun <T> request(
        c: Context,
        site: ReadingSource?,
        href: String,
        post: String? = null,
        overrides: Map<String,String> = emptyMap(),
        encoding:String? = null,
        block: suspend (Response) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            var current = href
            var body = post
        var sameChain=true
            var useAccount = site != null && CatalogAccess.allowed(site, href) && post == null
            repeat(6) {
                ensureActive()
                require(Part.READER.enabled(c)) { "阅读模块已关闭" }
                val publicOnly = RuleAccess.check(c,site,current)
                val headers = site?.raw?.obj("header")
                val agent =
                    headers?.field("User-Agent").orEmpty().takeIf {
                        it.isNotBlank() && it.all { ch -> ch.code in 32..126 }
                    } ?: "Pulse-Reader/4.0 (Android; on-demand)"
                val req = Request.Builder().url(current).header("User-Agent", agent)
                val base = site?.url?.toHttpUrlOrNull()
                val dest = current.toHttpUrlOrNull()!!
                if (
                    base != null &&
                        base.host == dest.host &&
                        base.port == dest.port &&
                        base.scheme == dest.scheme
                ) {
                    req.header(
                        "Referer",
                        base.newBuilder().query(null).fragment(null).build().toString(),
                    )
                }
                sameChain=sameChain && base!=null && RuleAccess.origin(base)==RuleAccess.origin(dest)
            if (sameChain && site!=null && site.mode=="legado") {
                val fields=RuleRequests.safeHeaders(headers ?: JSONObject()) + overrides
                fields.forEach { (key,value) -> if(key!="content-type") req.header(key,value) }
                SourceSession.header(c,site,current)?.let { req.header("Cookie",it) }
            }
            if (useAccount && site != null) {
                    useAccount = CatalogAccess.allowed(site, current)
                    if (useAccount)
                        CatalogAccess.header(c, site, current)?.let {
                            req.header("Authorization", it)
                        }
                }
                body?.let {
                    req.post(
                        it.toByteArray(charset(encoding ?: "UTF-8")).toRequestBody(
                        (overrides["content-type"] ?:
                            if (it.trimStart().startsWith("{") || it.trimStart().startsWith("[")) "application/json"
                            else "application/x-www-form-urlencoded").toMediaType()
                        )
                    )
                }
                val call = (if (publicOnly) publicClient else client).newCall(req.build())
                active.add(call)
                // A child waiting for cancellation is signalled immediately even while the parent
                // is blocked in OkHttp.
                val stop =
                    launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            call.cancel()
                        }
                    }
                try {
                    val response = call.execute()
                    response.use { res ->
                        ensureActive()
                        if (sameChain && site!=null && site.mode=="legado") {
                            SourceSession.update(c,site,current,res.headers("Set-Cookie"))
                        }
                        if (res.code in setOf(301, 302, 303, 307, 308)) {
                            val next = absolute(current, res.header("Location").orEmpty())
                            if (res.code in setOf(301, 302, 303)) body = null
                            require(
                                body == null ||
                                next.toHttpUrlOrNull()?.let { target ->
                                    RuleAccess.origin(target) == RuleAccess.origin(dest)
                                } == true
                            ) {
                                "跨站重定向已停止"
                            }
                            current = next
                        } else {
                            if (res.code == 401 && site?.mode == "opds")
                                error("书库需要登录或账号已失效，请在书源管理中设置账号")
                            if (res.code==401 || res.code==403) {
                                error("站点拒绝访问，可能需要登录或重新验证。HTTP "+res.code)
                            }
                            require(res.isSuccessful) { "书源返回 HTTP " + res.code }
                            return@withContext block(res)
                        }
                    }
                } finally {
                    stop.cancel()
                    active.remove(call)
                }
            }
            error("书源重定向过多")
        }

    suspend fun document(
        c: Context,
        site: ReadingSource?,
        url: String,
        post: String? = null,
        cap: Int = 6 shl 20,
        headers: Map<String,String> = emptyMap(),
        encoding:String? = null,
    ): DocumentPage =
        request(c, site, url, post, headers,encoding) { r ->
            val bytes = r.body.byteStream().readLimited(cap)
            val charset = runCatching { r.body.contentType()?.charset() }.getOrNull()
            val text =
                if (charset != null) bytes.toString(charset) else if (encoding!=null) bytes.toString(java.nio.charset.Charset.forName(encoding)) else ReaderStore.decodeText(bytes)
            currentCoroutineContext()[ResponseWindow]?.take(site,text,r.code)
            DocumentPage(r.request.url.toString(), text.removePrefix("\uFEFF"))
        }

    suspend fun download(
        c: Context,
        site: ReadingSource,
        url: String,
        to: File,
        image: Boolean = false,
    ) =
        request(c, site, url) { res ->
            val tmp = File.createTempFile("publication-", ".part", to.parentFile)
            try {
                val max = if (image) 32L shl 20 else 640L shl 20
                require(res.body.contentLength() <= max) { "文件过大" }
                val stream = res.body.byteStream()
                tmp.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buf)
                        if (read < 0) break
                        total += read
                        require(total <= max) { "文件过大" }
                        out.write(buf, 0, read)
                    }
                    require(total > 0) { "书源没有返回内容" }
                }
                if (image) require(BookFiles.bitmap(tmp, 120) != null) { "书源没有返回可读图片" }
                require(tmp.renameTo(to)) { "无法保存文件" }
                Unit
            } finally {
                tmp.delete()
            }
        }
}
