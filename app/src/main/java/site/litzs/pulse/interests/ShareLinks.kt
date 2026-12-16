package site.litzs.pulse.interests

import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal fun sourceDay(raw: String?, zone: ZoneId = ZoneId.systemDefault()): LocalDate? {
    val value = raw?.trim()?.takeIf { it.length in 8..48 } ?: return null
    val time = value.toLongOrNull()
    return runCatching {
        when {
            time != null && value.length == 13 -> Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
            time != null && value.length in 9..10 -> Instant.ofEpochSecond(time).atZone(zone).toLocalDate()
            'T' in value && (value.endsWith('Z') || '+' in value || value.count { it == '-' } > 2) ->
                Instant.parse(value).atZone(zone).toLocalDate()
            else -> LocalDate.parse(value.take(10).replace('/', '-'))
        }
    }.getOrNull()?.takeIf { it.year in 2000..2100 }
}

/** Parse locally. Short links remain opaque until the user explicitly opens the original. */
internal object ShareLinks {
    private val candidate = Regex("""https?://[^\s<>"'，。？！、；：【】（）《》]{1,2048}""", RegexOption.IGNORE_CASE)
    private val slug = Regex("""[a-zA-Z0-9_-]{1,128}""")
    private val repoName = Regex("""[A-Za-z0-9_.-]{1,100}""")
    private val video = Regex("""BV[0-9A-Za-z]{10}""")
    private val numeric = Regex("""[1-9][0-9]{0,18}""")
    private val hosts = setOf("bilibili.com", "www.bilibili.com", "m.bilibili.com", "space.bilibili.com")

    fun repo(name: String): Boolean {
        val parts = name.split('/')
        return parts.size == 2 && validUser(parts[0]) && parts[1] != "." && parts[1] != ".." &&
            repoName.matches(parts[1])
    }

    private fun address(url: String): URI? {
        if (url.length !in 8..2056) return null
        return runCatching { URI(url) }.getOrNull()?.takeIf {
            it.scheme?.lowercase(Locale.ROOT) in listOf("https", "http") &&
                it.rawUserInfo == null && it.port == -1 && it.host != null
        }
    }

    fun folder(input: String): String? {
        val raw = input.trim()
        if (raw.matches(numeric)) return raw
        if (raw.startsWith("ml") && raw.drop(2).matches(numeric)) return raw.drop(2)
        val link = address(raw) ?: return null
        if (link.host.lowercase(Locale.ROOT) !in hosts) return null
        val path = link.rawPath.trim('/').split('/')
        if (path.firstOrNull() == "medialist" && path.getOrNull(1) == "play")
            return path.getOrNull(2)?.removePrefix("ml")?.takeIf { it.matches(numeric) }
        return link.rawQuery?.split('&')?.firstNotNullOfOrNull {
            if (it.substringBefore('=') in listOf("fid","media_id")) it.substringAfter('=').takeIf(numeric::matches)
            else null
        }
    }

    fun fromVideo(id: String, now: Long): Keepsake? {
        val normal = when {
            id.matches(video) -> id
            id.startsWith("av") && id.drop(2).matches(numeric) -> id
            else -> return null
        }
        return Keepsake("b:$normal", Origin.BILI, normal, "https://www.bilibili.com/video/$normal",
            now, remoteId = normal.removePrefix("av").toLongOrNull())
    }

    fun parse(url: String, now: Long): Keepsake? {
        val uri = address(url) ?: return null
        val path = uri.rawPath.trim('/').split('/')
        val host = uri.host.lowercase(Locale.ROOT)
        val first = path.first()
        return when (host) {
            "github.com", "www.github.com" -> {
                val name = path.take(2).joinToString("/").removeSuffix(".git")
                if (!repo(name)) return null
                Keepsake("g:" + name.lowercase(Locale.ROOT), Origin.GITHUB, name,
                    "https://github.com/$name", now, by = first)
            }
            in hosts -> if (first == "video") fromVideo(path.getOrNull(1).orEmpty(), now) else null
            "xiaohongshu.com", "www.xiaohongshu.com", "xhslink.cn" -> {
                val id = when {
                    first == "explore" -> path.getOrNull(1)
                    path.take(2) == listOf("discovery", "item") -> path.getOrNull(2)
                    path.take(2) == listOf("user", "profile") -> path.getOrNull(3)
                    else -> null
                }?.takeIf(slug::matches) ?: return null
                val base = "https://www.xiaohongshu.com/explore/$id"
                val token = uri.rawQuery?.split('&')?.filter {
                    it.substringBefore('=') in listOf("xsec_token","xsec_source") && it.length < 512
                }?.joinToString("&").orEmpty()
                Keepsake("x:$id", Origin.RED, "小红书笔记 · " + id.takeLast(6),
                    if (token.isEmpty()) base else "$base?$token", now)
            }
            "xhslink.com", "www.xhslink.com", "b23.tv" -> {
                if (path.size !in 1..3 || !path.all(slug::matches)) return null
                val red = host != "b23.tv"
                val text = if (red) "小红书笔记" else "B 站分享"
                val ref = path.joinToString("/")
                Keepsake("s:" + host.removePrefix("www.") + "/" + ref,
                    if (red) Origin.RED else Origin.BILI, "$text · " + path.last().takeLast(6),
                    "https://$host/$ref", now)
            }
            else -> null
        }
    }

    fun scan(line: String, now: Long): List<Keepsake> {
        val matches = candidate.findAll(line).take(MAX_ROWS + 1).toList()
        if (matches.size > MAX_ROWS) throw InterestProblem("单行链接超过一万条，请分批导入。")
        if (matches.isEmpty()) return listOfNotNull(fromVideo(line.trim(), now))
        val name = if (matches.size == 1) line.substringBefore(matches[0].value).trim()
            .removeSuffix("。").trim(' ', '【','】','-','|').take(160) else ""
        return matches.mapNotNull {
            val row = parse(it.value.trimEnd('.', ',', '!', ')', ']'), now) ?: return@mapNotNull null
            if (name.isNotBlank() && row.origin != Origin.GITHUB) row.copy(title = name) else row
        }
    }
}
