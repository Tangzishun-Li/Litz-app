package site.litzs.pulse.rss

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import site.litzs.pulse.data.RssEntry

/** Only the signed inbox can issue an opaque image reference. It is never a publisher URL. */
internal object GatewayImages {
    private const val prefix = "litz-rss:"
    private val identifier = Regex("[0-9a-f]{64}")
    private val embedded = Regex("litz-rss:[a-zA-Z0-9_-]+", RegexOption.IGNORE_CASE)

    fun id(reference: String?): String? {
        if (reference == null || reference.length != prefix.length + 64 || !reference.startsWith(prefix)) return null
        return reference.substring(prefix.length).takeIf { identifier.matches(it) }
    }

    fun image(raw: String?, gateway: Boolean): String? =
        if (gateway && id(raw) != null) raw else ReaderWeb.address(raw, image = true)

    fun visible(value: String) = if (value.contains(prefix, ignoreCase = true)) embedded.replace(value, "") else value

    fun embeddedIn(url: okhttp3.HttpUrl) = url.pathSegments.any { it.contains(prefix, true) } ||
        url.query.orEmpty().contains(prefix, true) || url.fragment.orEmpty().contains(prefix, true)
}

/** Links found inside articles are untrusted, even when the feed was fetched from our own server. */
internal object ReaderWeb {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val beacon = Regex(
        """(?:^|[./_-])(?:1x1|pixel|beacon|track(?:ing|er)?|analytics|spacer|webbug|clear\.gif|open\.gif)(?:[./_-]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val secret = Regex(
        """(?:^|[/?&;._-])(?:(?:api[_-]?)?key|auth|access[_-]?token|token|session|password|passwd|sig|signature|credential|secret|unsubscribe|optout|login|logout|redirect)(?:[=/:;._-]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val queryValue = Regex("[a-zA-Z0-9.,~_:+/-]{1,112}")
    private val doubleEscaped = Regex("%[0-9a-fA-F]{2}")
    // Some image CDNs put a resize instruction directly after the original extension.
    private val resize = Regex("""\.(?:png|jpe?g|webp|avif|gif)@\d{1,4}[wh](?:_\d{1,4}[a-z]){0,6}\.(?:png|jpe?g|webp|avif)$""",
        RegexOption.IGNORE_CASE)
    private val transforms = setOf("w", "h", "width", "height", "q", "quality", "fit", "crop", "auto", "format",
        "fm", "dpr", "resize", "size", "ver", "v", "id", "x-oss-process", "imageview2", "type", "name",
        "wx_fmt", "wx_lazy", "webp")
    private val articles = setOf("id", "p", "page", "article", "article_id", "articleid", "post", "postid",
        "v", "lang", "item", "story", "mid", "aid", "tid", "sid", "idx", "no")
    private val campaigns = setOf("fbclid", "gclid", "ref", "referrer", "mc_cid", "mc_eid")
    // These publishers only use their image transform grammars on their own CDN hosts.
    private val gcoresProcess = Regex("image/[A-Za-z0-9_,/!-]{1,156}")
    private val tinyGcores = Regex("(?:^|[,/])(?:w|h|width|height)_0*[012](?:$|[,/])")
    private val sspaiProcess = Regex("(?:imageView2|imageMogr2)(?:/[A-Za-z0-9_!,-]{1,64})+")
    private val genericTiny = Regex("""(?:^|[,/_])(?:w|h|width|height)[_/]0*[012](?:$|[,/_])""")
    private val freshIcon = Regex("(?:[0-9a-fA-F]{6,64}|h=(?:[0-9a-fA-F]{6,64}|[A-Za-z0-9_-]{11})(?:&t=[0-9]{1,12})?)")

    private fun campaign(name: String) = name.startsWith("utm_") || name in campaigns

    private fun gcoresProcessOk(value: String) =
        gcoresProcess.matches(value) && !tinyGcores.containsMatchIn(value)

    private fun genericProcessOk(key: String, value: String): Boolean =
        if (key == "x-oss-process" || key == "imageview2")
            ".." !in value && !genericTiny.containsMatchIn(value)
        else true

    private fun sspaiProcessOk(query: String): Boolean {
        if (query.length > 200 || !sspaiProcess.matches(query)) return false
        val parts = query.split('/')
        for (index in parts.indices) {
            val part = parts[index]
            if ((part == "w" || part == "h") && index + 1 < parts.size &&
                Regex("0*[012]").matches(parts[index + 1])) return false
            if (part == "thumbnail" && index + 1 < parts.size) {
                val size = Regex("!([0-9]{1,5})x(?:([0-9]{1,5})r?)?").matchEntire(parts[index + 1])
                if (size != null) {
                    val width = size.groupValues[1].toIntOrNull() ?: 3
                    val height = size.groupValues[2].toIntOrNull()
                    if (width in 0..2 || size.groupValues[2].isNotEmpty() && height != null && height in 0..2)
                        return false
                }
            }
        }
        return true
    }

    fun address(raw: String?, image: Boolean): String? {
        if (raw.isNullOrBlank() || raw.length > 2048 || raw.any { it == '\\' || it.isWhitespace() || it.isISOControl() })
            return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            GatewayImages.embeddedIn(url)) return null
        val host = url.host
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { !label.matches(it) } || labels.last().first() !in 'a'..'z' ||
            host.startsWith("0x") || labels.last() in setOf("lan", "home", "local", "localhost", "internal", "onion", "arpa"))
            return null
        val path = url.pathSegments.joinToString("/")
        if (beacon.containsMatchIn(host) || beacon.containsMatchIn(path) || secret.containsMatchIn(path) ||
            path.any { it == '\\' || it.isISOControl() } || doubleEscaped.containsMatchIn(path) ||
            '@' in path && (!image || path.count { it == '@' } != 1 || !resize.containsMatchIn(path)))
            return null
        val decodedPath = "/" + path.trimStart('/')
        val noisePath = decodedPath.lowercase()
        if ("/beian/" in noisePath || noisePath.endsWith("/beian.png") || host == "icon.zhiding.cn" ||
            host == "icon.solidot.org" && (noisePath.startsWith("/images/btn/") || noisePath == "/images/a7c7.png"))
            return null
        val clean = url.newBuilder().fragment(null)
        // FreshRSS's h is a digest, not the height transform allowed on ordinary images.
        if (path.split('/').any { it.equals("f.php", ignoreCase = true) })
            return if (image && url.encodedPath.endsWith("/f.php") && freshIcon.matches(url.encodedQuery.orEmpty()))
                clean.build().toString() else null
        if (image && host == "image.gcores.com") {
            var counted = 0
            for (name in url.queryParameterNames) {
                val count = url.queryParameterValues(name).size
                if (name == "x-oss-process") {
                    if (count != 1) return null
                    val value = url.queryParameter(name) ?: return null
                    if (!gcoresProcessOk(value) || secret.containsMatchIn(value) || "://" in value) return null
                    counted += count
                } else if (campaign(name.lowercase())) {
                    counted += count
                } else {
                    return null
                }
            }
            if (counted != url.querySize) return null
            // Preserve the provider's percent encoding; only campaign parameters are dropped.
            if (url.queryParameterNames.all { it == "x-oss-process" }) return raw.substringBefore('#')
            val kept = raw.substringAfter('?', "").substringBefore('#').split('&').filter { part ->
                val name = try {
                    java.net.URLDecoder.decode(part.substringBefore('='), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    ""
                }.lowercase()
                name == "x-oss-process"
            }
            val base = raw.substringBefore('?').substringBefore('#')
            return if (kept.isEmpty()) base else base + "?" + kept.joinToString("&")
        }
        if (image && host == "cdnfile.sspai.com") {
            val query = url.encodedQuery
            if (!query.isNullOrEmpty()) {
                if (!sspaiProcessOk(query)) return null
                return clean.build().toString()
            }
        }
        if (url.querySize > 12) return null
        for (name in url.queryParameterNames) {
            val key = name.lowercase()
            if (campaign(key)) {
                clean.removeAllQueryParameters(name)
                continue
            }
            if (key !in (if (image) transforms else articles)) return null
            if (image && (key == "x-oss-process" || key == "imageview2") &&
                url.queryParameterValues(name).size != 1) return null
            for (rawValue in url.queryParameterValues(name)) {
                val value = rawValue ?: return null
                if (!queryValue.matches(value) || "://" in value || secret.containsMatchIn(value) ||
                    !genericProcessOk(key, value)) return null
                if (image && key in setOf("w", "h", "width", "height", "size") && (value.toIntOrNull() ?: 3) in 0..2)
                    return null
            }
        }
        return clean.build().toString()
    }

    fun icon(raw: String?, page: String?, service: String? = null): String? {
        val supplied = if (raw != null && raw.startsWith("/f.php?") && service != null)
            service.toHttpUrlOrNull()?.resolve(raw)?.toString() else raw
        address(supplied, image = true)?.let {
            val parsed = it.toHttpUrlOrNull()
            if (parsed?.host == "sspai.com" && parsed.encodedPath == "/favicon.ico")
                return address("https://cdn-static.sspai.com/favicon/sspai.ico", image = true) ?: it
            return it
        }
        val origin = page?.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
        if (origin != null && (origin.host == "sspai.com" || origin.host.endsWith(".sspai.com")))
            address("https://cdn-static.sspai.com/favicon/sspai.ico", image = true)?.let { return it }
        return address(origin?.resolve("/favicon.ico")?.toString(), image = true)
    }

    // Check the exact records returned to OkHttp, not a preliminary DNS lookup followed by another resolution.
    internal fun routable(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val b = ip.address.map { it.toInt() and 255 }
        return when (b.size) {
            4 -> b[0] in 1..223 && !(b[0] == 100 && b[1] in 64..127) &&
                !(b[0] == 192 && (b[1] == 0 || b[1] == 88 && b[2] == 99)) &&
                !(b[0] == 198 && (b[1] in 18..19 || b[1] == 51 && b[2] == 100)) &&
                !(b[0] == 203 && b[1] == 0 && b[2] == 113)
            16 -> b[0] in 0x20..0x3f && !(b[0] == 0x20 && (b[1] == 2 ||
                b[1] == 1 && (b[2] < 2 || b[2] == 13 && b[3] == 184))) &&
                !(b[0] == 0x3f && b[1] == 0xff && b[2] < 16)
            else -> false
        }
    }

    fun publicDns(resolver: Dns = Dns.SYSTEM) = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val answers = resolver.lookup(hostname)
            if (answers.isEmpty() || !answers.all { routable(it) }) throw UnknownHostException("文章资源须来自公网")
            return answers
        }
    }
}

internal fun imageReferer(imageUrl: String, source: String?): String? {
    if (source == null) return null
    val article = source.toHttpUrlOrNull() ?: return null
    if (!article.isHttps || article.port != 443 || article.username.isNotEmpty() || article.password.isNotEmpty()) return null
    if (article.host != "sspai.com" && article.host != "www.sspai.com") return null
    if (!article.encodedPath.startsWith("/post/") && !article.encodedPath.startsWith("/prime/")) return null
    if (!article.encodedQuery.isNullOrEmpty() || article.fragment != null) return null
    val image = imageUrl.toHttpUrlOrNull() ?: return null
    if (!image.isHttps || image.port != 443 || image.username.isNotEmpty() || image.password.isNotEmpty()) return null
    return if (image.host == "cdnfile.sspai.com") "https://sspai.com/" else null
}

internal fun enclosureImage(item: JSONObject, base: String): String? {
    fun image(raw: String?) = raw?.let { ReaderWeb.address(resolveHttpsSource(base, it), true) }
    val thumbnail = item.opt("thumbnail")
    image(if (thumbnail is JSONObject) thumbnail.optString("url") else thumbnail as? String)?.let { return it }
    val files = item.optJSONArray("enclosure") ?: return null
    for (i in 0 until minOf(files.length(), 16)) {
        val file = files.optJSONObject(i) ?: continue
        if (!file.optString("type").startsWith("image/")) continue
        image(file.opt("href") as? String)?.let { return it }
    }
    return null
}

/** Short summaries are useful immediately. They stay visible until a substantially richer page is ready. */
internal fun needsArticleText(entry: RssEntry): Boolean {
    val link = ReaderWeb.address(entry.link, image = false) ?: return false
    val source = entry.content.orEmpty().ifBlank { entry.summary }
    if (hasStructuredSource(source)) return false
    val text = Jsoup.parseBodyFragment(entry.content.orEmpty()).text().ifBlank { entry.summary }.trim()
    if (entry.truncated) return true
    if (completeSolidotSource(link, text)) return false
    return text.length < 420 || text.endsWith('…') || text.endsWith("...") ||
        listOf("阅读全文", "继续阅读", "查看原文", "Read more", "Continue reading").any { text.endsWith(it, true) }
}

private fun completeSolidotSource(link: String, text: String): Boolean {
    val host = link.toHttpUrlOrNull()?.host.orEmpty().lowercase()
    if (!isSolidotHost(host) || text.isBlank()) return false
    if (listOf("阅读全文", "继续阅读", "查看原文", "Read more", "Continue reading").any { text.endsWith(it, true) })
        return false
    return !text.endsWith('…') && !text.endsWith("...")
}

internal fun improvesArticle(entry: RssEntry, content: ReaderContent): Boolean {
    val before = Jsoup.parseBodyFragment(entry.content.orEmpty()).text().ifBlank { entry.summary }.trim()
    if (hasStructuredSource(entry.content.orEmpty().ifBlank { entry.summary })) return false
    if (!entry.truncated && completeSolidotSource(entry.link, before)) return false
    val sourcePictures = Regex("(?i)data-media\\s*=\\s*[\"']image[\"']")
        .findAll(entry.content.orEmpty()).count()
    if (sourcePictures > 0 && content.images.size < sourcePictures) return false
    val after = Jsoup.parseBodyFragment(content.html).text().trim()
    if (after.isEmpty()) return before.isEmpty() && content.images.isNotEmpty()
    if (after.length <= before.length + minOf(24, before.length / 3) ||
        after.count { it == '\uFFFD' } > maxOf(2, after.length / 100)) return false
    val first = after.take(160).lowercase()
    return listOf("请先登录", "登录后查看", "访问验证", "验证码", "access denied", "just a moment",
        "enable javascript", "sign in to continue", "verify you are human").none { it in first }
}
