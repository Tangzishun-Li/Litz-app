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
    private val freshIcon = Regex("(?:[0-9a-fA-F]{6,64}|h=(?:[0-9a-fA-F]{6,64}|[A-Za-z0-9_-]{11})(?:&t=[0-9]{1,12})?)")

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
        val clean = url.newBuilder().fragment(null)
        // FreshRSS's h is a digest, not the height transform allowed on ordinary images.
        if (path.split('/').any { it.equals("f.php", ignoreCase = true) })
            return if (image && url.encodedPath.endsWith("/f.php") && freshIcon.matches(url.encodedQuery.orEmpty()))
                clean.build().toString() else null
        if (url.querySize > 12) return null
        for (name in url.queryParameterNames) {
            val key = name.lowercase()
            if (key.startsWith("utm_") || key in setOf("fbclid", "gclid", "ref", "referrer", "mc_cid", "mc_eid")) {
                clean.removeAllQueryParameters(name)
                continue
            }
            if (key !in (if (image) transforms else articles)) return null
            for (rawValue in url.queryParameterValues(name)) {
                val value = rawValue ?: return null
                if (!queryValue.matches(value) || "://" in value || secret.containsMatchIn(value)) return null
                if (image && key in setOf("w", "h", "width", "height", "size") && (value.toIntOrNull() ?: 3) in 0..2)
                    return null
            }
        }
        return clean.build().toString()
    }

    fun icon(raw: String?, page: String?, service: String? = null): String? {
        val supplied = if (raw != null && raw.startsWith("/f.php?") && service != null)
            service.toHttpUrlOrNull()?.resolve(raw)?.toString() else raw
        address(supplied, image = true)?.let { return it }
        val origin = page?.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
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
    if (ReaderWeb.address(entry.link, image = false) == null) return false
    if (entry.truncated) return true
    val text = Jsoup.parseBodyFragment(entry.content.orEmpty()).text().ifBlank { entry.summary }.trim()
    return text.length < 420 || text.endsWith('…') || text.endsWith("...") ||
        listOf("阅读全文", "继续阅读", "查看原文", "Read more", "Continue reading").any { text.endsWith(it, true) }
}

internal fun improvesArticle(entry: RssEntry, content: ReaderContent): Boolean {
    val before = Jsoup.parseBodyFragment(entry.content.orEmpty()).text().ifBlank { entry.summary }.trim()
    val after = Jsoup.parseBodyFragment(content.html).text().trim()
    if (after.isEmpty()) return before.isEmpty() && content.images.isNotEmpty()
    if (after.length <= before.length + minOf(24, before.length / 3) ||
        after.count { it == '\uFFFD' } > maxOf(2, after.length / 100)) return false
    val first = after.take(160).lowercase()
    return listOf("请先登录", "登录后查看", "访问验证", "验证码", "access denied", "just a moment",
        "enable javascript", "sign in to continue", "verify you are human").none { it in first }
}
