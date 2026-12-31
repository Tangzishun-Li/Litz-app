package site.litzs.pulse.ui

import java.net.URI
import java.net.URLDecoder
import java.time.LocalDate
import java.util.Locale

internal enum class HomeUpdateKind { Radar, Digest, Repository, Bilibili, YouTube }

internal sealed interface HomeUpdateTarget {
    data class Article(val account: String, val feedId: Long, val entryId: String) : HomeUpdateTarget {
        override fun toString() = "Article(private)"
    }

    data class Repository(val space: String, val key: String, val tag: String) : HomeUpdateTarget {
        override fun toString() = "Repository(private)"
    }
}

internal data class HomeUpdate(
    val kind: HomeUpdateKind,
    val title: String,
    val source: String,
    val published: Long, // Epoch seconds or zero. A tracked release only has a local calendar date.
    val thumbnail: String?,
    val avatar: String?,
    val target: HomeUpdateTarget,
    val unread: Boolean = false,
) {
    override fun toString() = "HomeUpdate($kind)"
}

private val dailySources = setOf("每日邮件汇总", "每日邮件摘要", "每日简报", "每日摘要", "每日简要摘要")
internal fun isDailyReaderSource(title: String) = title.label() in dailySources
private val bilibiliHosts = setOf("www.bilibili.com", "m.bilibili.com", "bilibili.com")
private val youtubeHosts = setOf("www.youtube.com", "m.youtube.com", "youtube.com", "youtu.be")
private val youtubeId = Regex("[A-Za-z0-9_-]{11}")
private val channelId = Regex("UC[A-Za-z0-9_-]{22}")
private val youtubeName = Regex("""^YouTube\s*[·:：-]|[-·]\s*YouTube$""", RegexOption.IGNORE_CASE)
private val biliName = Regex("""^(?:B\s*站|Bilibili)\s*[·:：-]|哔哩哔哩""", RegexOption.IGNORE_CASE)
private val biliId = Regex("BV[A-Za-z0-9]{10}|av[1-9][0-9]{0,18}")
private val commitId = Regex("[a-fA-F0-9]{40}")
private val repository = Regex("[a-z0-9][a-z0-9-]{0,38}/[a-z0-9_.-]{1,100}")
private val spaces = Regex("[\\s\\p{Z}]+")
private fun String.label() = replace(spaces, " ").trim().filterNot(Char::isISOControl)

private class UpdateCandidate(val row: HomeUpdate, val author: String, val identity: String)

// Source names in the RSS library are user-editable. An article linking to GitHub is
// insufficient. Require the same repository in both the subscription and the event URL.
private fun repositoryEvent(source: String, path: List<String>): Pair<String, String>? {
    if (path.size < 4) return null
    val repo = (path[0] + "/" + path[1]).lowercase(Locale.ROOT)
    if (!repository.matches(repo) || path[1] in setOf(".", "..") || '-' == path[0].last() || "--" in path[0]) return null
    val name = source.lowercase(Locale.ROOT).removePrefix("github · ").removePrefix("github ")
    val commit = path[2] == "commit"
    val prefixes = if (commit) listOf("recent commits to ", "commits to ", "commits · ", "commits: ")
        else listOf("release notes from ", "releases from ", "releases of ", "releases · ", "releases: ")
    val standard = prefixes.firstOrNull { name.startsWith(it) }?.let { name.removePrefix(it) } ?: name
    if ((if (commit) standard.substringBefore(':') else standard).trim() != repo) return null
    val project = path[0] + "/" + path[1]
    if (commit && path.size == 4 && commitId.matches(path[3]))
        return project to ("commit:" + path[3].lowercase(Locale.ROOT))
    if (path.size < 5 || path[2] != "releases" || path[3] != "tag") return null
    val tag = URLDecoder.decode(path.drop(4).joinToString("/").replace("+", "%2B"), "UTF-8")
    if (tag.isBlank() || tag.length > 256 || tag.any { it.isISOControl() || it.isWhitespace() || it == '\uFFFD' }) return null
    return project to "release:$tag"
}

private fun videoId(host: String, url: URI, path: List<String>): Pair<HomeUpdateKind, String>? {
    if (host in bilibiliHosts && path.size == 2 && path[0] == "video" && biliId.matches(path[1]))
        return HomeUpdateKind.Bilibili to path[1]
    if (host !in youtubeHosts) return null
    val id = when {
        host == "youtu.be" -> path.singleOrNull()
        path.size == 2 && path[0] in setOf("shorts", "live") -> path[1]
        path.singleOrNull() == "watch" -> url.rawQuery.orEmpty().split('&')
            .singleOrNull { it.startsWith("v=") }?.removePrefix("v=")
        else -> null
    }
    return id?.takeIf(youtubeId::matches)?.let { HomeUpdateKind.YouTube to it }
}

/** One in-memory pass over subscribed stories and tracked releases. Only daily issues use read state. */
internal class HomeUpdates(private val today: LocalDate = LocalDate.now()) {
    private val candidates = mutableListOf<UpdateCandidate>()
    private val untyped = mutableMapOf<Pair<String, Long>, MutableList<UpdateCandidate>>()

    // Old or proxied subscriptions can have only a generic kind. Require distinct posts
    // from the same account, subscription, platform and creator before inferring a channel.
    private fun supported(): List<UpdateCandidate> = candidates + untyped.values.filter { group ->
        val first = group.first()
        group.all { it.row.kind == first.row.kind && it.author == first.author } &&
            group.any { it.identity != first.identity && it.row.target != first.row.target }
    }.flatten()

    fun article(
        target: HomeUpdateTarget.Article, title: String, source: String, published: Long,
        kind: String, link: String, author: String = "", thumbnail: String? = null, avatar: String? = null,
        radar: Boolean = false, unread: Boolean = false,
    ) {
        if (target.feedId <= 0 || target.entryId.isBlank() || target.account.isBlank()) return
        val name = source.label()
        val heading = title.label().take(300)
        if (name.isBlank() || heading.isBlank()) return
        if (radar || name in dailySources) {
            // Delivery checks can share the radar subscription and the issue's date and time.
            if (radar && heading.endsWith("未通过送达检查")) return
            val type = if (radar) HomeUpdateKind.Radar else HomeUpdateKind.Digest
            val row = HomeUpdate(type, heading, name, published, null, null, target, unread)
            candidates += UpdateCandidate(row, name, target.entryId)
            return
        }
        fun add(type: HomeUpdateKind, label: String, key: String, confirmed: Boolean = true) {
            val row = HomeUpdate(type, heading, label, published, thumbnail, avatar, target)
            val candidate = UpdateCandidate(row, label.lowercase(Locale.ROOT), key)
            if (confirmed) candidates += candidate
            else untyped.getOrPut(target.account to target.feedId) { mutableListOf() }.add(candidate)
        }
        if (link.length !in 8..2048 || !link.contains("youtu", true) &&
            !link.contains("bilibili", true) && !link.contains("github", true)) return
        val youtube = kind == "youtube" || channelId.matches(name) || youtubeName.containsMatchIn(name)
        val bili = kind == "bili" || biliName.containsMatchIn(name)
        val url = runCatching { URI(link) }.getOrNull() ?: return
        if (url.scheme != "https" || url.rawUserInfo != null || url.port !in setOf(-1, 443)) return
        val host = url.host?.lowercase(Locale.ROOT) ?: return
        val path = url.rawPath.removePrefix("/").removeSuffix("/").split('/')
        if (host == "github.com" || host == "www.github.com") {
            if (youtube || bili || kind == "video") return
            val (repo, event) = repositoryEvent(name, path) ?: return
            return add(HomeUpdateKind.Repository, repo, repo.lowercase(Locale.ROOT) + ":" + event)
        }
        val (type, id) = videoId(host, url, path) ?: return
        if (youtube && type != HomeUpdateKind.YouTube || bili && type != HomeUpdateKind.Bilibili) return
        val by = author.label().takeIf { it.isNotBlank() && "://" !in it && '@' !in it }
        val explicit = kind == "video" || youtube || bili
        if (!explicit && kind !in setOf("rss", "article", "")) return
        add(type, by ?: name, id, explicit || by?.equals(name, ignoreCase = true) == true)
    }

    fun tracked(target: HomeUpdateTarget.Repository, title: String, label: String, published: Long) {
        val repo = title.lowercase(Locale.ROOT)
        if (!repository.matches(repo) || target.key != "g:$repo" || target.tag.isBlank()) return
        val name = label.label()
        val heading = when {
            name.isBlank() -> target.tag
            target.tag in name -> name
            else -> target.tag + " · " + name
        }
        val row = HomeUpdate(HomeUpdateKind.Repository, heading, title, published, null, null, target)
        candidates += UpdateCandidate(row, repo, "$repo:release:" + target.tag)
    }

    // Retain just the selected rows on the home screen. Each source can refresh independently.
    fun snapshot(exact: HomeUpdateTarget.Article? = null, media: (String?) -> String? = { it }): HomeUpdates {
        val result = HomeUpdates(today)
        val all = supported()
        for (candidate in selected(if (exact == null) all else all.filter { it.row.target == exact })) {
            val item = candidate.row
            val row = item.copy(thumbnail = media(item.thumbnail), avatar = media(item.avatar))
            result.candidates += UpdateCandidate(row, candidate.author, candidate.identity)
        }
        return result
    }

    fun rows(other: HomeUpdates? = null): List<HomeUpdate> =
        selected(supported() + other?.supported().orEmpty()).map { it.row }

    private fun selected(items: List<UpdateCandidate>) = HomeUpdateKind.entries.flatMap { kind ->
        val group = items.filter { it.row.kind == kind }
        if (kind == HomeUpdateKind.Radar || kind == HomeUpdateKind.Digest) {
            return@flatMap homeEditions(group.map { it.row }, kind, today).map { edition ->
                group.first { it.row === edition.item }
            }
        }
        val sorted = group
            .sortedByDescending { it.row.published }.distinctBy { it.identity }.distinctBy { it.row.target }
        // Kotlin's stable sort preserves newest-first order within each round.
        val counts = mutableMapOf<String, Int>()
        sorted.map { candidate ->
            val round = counts[candidate.author] ?: 0
            counts[candidate.author] = round + 1
            round to candidate
        }.sortedBy { it.first }.take(8).map { it.second }
    }
}
